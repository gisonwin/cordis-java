package com.cordis.transport;

import com.cordis.exception.CordisException;
import com.cordis.stream.StreamObserver;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

import io.grpc.ClientInterceptor;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusException;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.AbstractStub;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientResponseObserver;
import io.grpc.stub.MetadataUtils;

/**
 * gRPC transport：支持 unary 与 streaming。调用方通过 StubFactory / StreamStub
 * 使用 FQN 与接口方法，transport 按方法名反射调用已注册的 gRPC stub。
 *
 * <p>增强能力：多 channel 连接池与 stub 工厂、单调用 deadline、可重试状态码退避重试、
 * 熔断器（closed/open/half-open）、ClientInterceptor 与 Bearer Token 鉴权头。</p>
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class GrpcTransport implements StreamingTransport, AutoCloseable {

    private static final long DEFAULT_DEADLINE_MS = 30_000L;
    private static final Metadata.Key<String> AUTH_KEY =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    private final String target;
    private final ManagedChannel channel;
    private final List<ManagedChannel> channels;
    /** FQN → blocking stub（unary 调用） */
    private final Map<String, Object> stubs = new ConcurrentHashMap<>();
    /** FQN → async stub（streaming 调用） */
    private final Map<String, Object> asyncStubs = new ConcurrentHashMap<>();
    /** FQN → 按 channel 构造 blocking stub 的工厂（连接池场景） */
    private final Map<String, Function<ManagedChannel, Object>> blockingStubFactories =
            new ConcurrentHashMap<>();
    private final Map<String, Function<ManagedChannel, Object>> asyncStubFactories =
            new ConcurrentHashMap<>();
    /** channel → (FQN → stub) 池化 stub 缓存 */
    private final Map<ManagedChannel, Map<String, Object>> pooledBlockingStubs =
            new ConcurrentHashMap<>();
    private final Map<ManagedChannel, Map<String, Object>> pooledAsyncStubs =
            new ConcurrentHashMap<>();
    private final AtomicInteger channelCursor = new AtomicInteger();
    /** 方法名映射：Java 接口方法名 ≠ grpc 生成方法名时使用 */
    private final Map<String, String> methodAliases = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<ClientInterceptor> interceptors = new CopyOnWriteArrayList<>();
    private volatile Supplier<String> authTokenSupplier;
    /** 调用超时（毫秒）；<= 0 表示不设置 deadline */
    private volatile long deadlineMs;
    /** 重试配置：默认不重试 */
    private volatile int maxAttempts = 1;
    private volatile long retryBackoffMs = 0L;
    /** 熔断器配置：failureThreshold <= 0 表示关闭 */
    private final Object circuitLock = new Object();
    private volatile int circuitFailureThreshold = 0;
    private volatile long circuitOpenMs = 0L;
    private CircuitState circuitState = CircuitState.CLOSED;
    private int circuitFailures;
    private long circuitOpenUntilNanos;
    private boolean circuitProbeInFlight;

    private enum CircuitState {
        CLOSED, OPEN, HALF_OPEN
    }

    /** 活跃流的取消句柄：close() 时统一取消，避免流挂起 */
    private final Set<Runnable> cancellers = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    /** 默认 30s deadline，且默认使用 TLS；明文连接请用 {@link #plaintext(String)} 显式声明 */
    public GrpcTransport(String target) {
        this(target, secureChannel(target), DEFAULT_DEADLINE_MS);
    }

    /** 显式明文通道（仅限可信网络/本地回环） */
    public static GrpcTransport plaintext(String target) {
        return new GrpcTransport(target,
                ManagedChannelBuilder.forTarget(target).usePlaintext().build(), DEFAULT_DEADLINE_MS);
    }

    /** 自定义 deadline 的明文通道 */
    public static GrpcTransport plaintext(String target, long deadlineMs) {
        return new GrpcTransport(target,
                ManagedChannelBuilder.forTarget(target).usePlaintext().build(), deadlineMs);
    }

    /** 默认 deadline 的安全通道 */
    public static GrpcTransport secure(String target) {
        return new GrpcTransport(target);
    }

    /** 明文连接池：按 poolSize 创建多个 ManagedChannel 轮询使用 */
    public static GrpcTransport plaintextPool(String target, int poolSize) {
        return plaintextPool(target, poolSize, DEFAULT_DEADLINE_MS);
    }

    public static GrpcTransport plaintextPool(String target, int poolSize, long deadlineMs) {
        return new GrpcTransport(target, buildPool(target, poolSize, true), deadlineMs);
    }

    /** TLS 连接池 */
    public static GrpcTransport securePool(String target, int poolSize, long deadlineMs) {
        return new GrpcTransport(target, buildPool(target, poolSize, false), deadlineMs);
    }

    private static List<ManagedChannel> buildPool(String target, int poolSize, boolean plaintext) {
        if (poolSize < 1) {
            throw new IllegalArgumentException("poolSize must be >= 1");
        }
        Objects.requireNonNull(target, "target");
        List<ManagedChannel> pool = new ArrayList<>(poolSize);
        for (int i = 0; i < poolSize; i++) {
            ManagedChannelBuilder<?> builder = ManagedChannelBuilder.forTarget(target);
            pool.add(plaintext ? builder.usePlaintext().build() : builder.useTransportSecurity().build());
        }
        return pool;
    }

    /** 注入自定义 channel（便于测试用 in-process / 直连端口） */
    public GrpcTransport(String target, ManagedChannel channel) {
        this(target, channel, DEFAULT_DEADLINE_MS);
    }

    /** 注入自定义 channel 与 deadline */
    public GrpcTransport(String target, ManagedChannel channel, long deadlineMs) {
        this(target, List.of(Objects.requireNonNull(channel, "channel")), deadlineMs);
    }

    /** 注入自定义 channel 列表（连接池）与 deadline */
    public GrpcTransport(String target, List<ManagedChannel> channels, long deadlineMs) {
        this.target = Objects.requireNonNull(target, "target");
        Objects.requireNonNull(channels, "channels");
        if (channels.isEmpty()) {
            throw new IllegalArgumentException("channels must not be empty");
        }
        List<ManagedChannel> copy = new ArrayList<>(channels.size());
        for (ManagedChannel entry : channels) {
            copy.add(Objects.requireNonNull(entry, "channel"));
        }
        this.channels = List.copyOf(copy);
        this.channel = this.channels.get(0);
        withDeadline(deadlineMs);
    }

    private static ManagedChannel secureChannel(String target) {
        return ManagedChannelBuilder.forTarget(target).useTransportSecurity().build();
    }

    /** 调整后续调用的 deadline（毫秒）；<= 0 关闭 deadline */
    public GrpcTransport withDeadline(long deadlineMs) {
        this.deadlineMs = deadlineMs;
        return this;
    }

    public long deadlineMs() {
        return deadlineMs;
    }

    /** 配置重试次数与退避毫秒；maxAttempts &lt;= 1 关闭重试 */
    public GrpcTransport withRetry(int maxAttempts, long backoffMs) {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be >= 1");
        }
        if (backoffMs < 0) {
            throw new IllegalArgumentException("backoffMs must be >= 0");
        }
        this.maxAttempts = maxAttempts;
        this.retryBackoffMs = backoffMs;
        return this;
    }

    /** 配置熔断器：连续失败达到阈值后打开 openMs，冷却后半开探测 */
    public GrpcTransport withCircuitBreaker(int failureThreshold, long openMs) {
        if (failureThreshold < 1) {
            throw new IllegalArgumentException("failureThreshold must be >= 1");
        }
        if (openMs <= 0) {
            throw new IllegalArgumentException("openMs must be > 0");
        }
        synchronized (circuitLock) {
            this.circuitFailureThreshold = failureThreshold;
            this.circuitOpenMs = openMs;
            this.circuitState = CircuitState.CLOSED;
            this.circuitFailures = 0;
            this.circuitOpenUntilNanos = 0L;
            this.circuitProbeInFlight = false;
        }
        return this;
    }

    /** 追加客户端拦截器（应用到支持 withInterceptors 的 gRPC stub） */
    public GrpcTransport withInterceptor(ClientInterceptor... extraInterceptors) {
        Objects.requireNonNull(extraInterceptors, "interceptors");
        for (ClientInterceptor interceptor : extraInterceptors) {
            interceptors.add(Objects.requireNonNull(interceptor, "interceptor"));
        }
        return this;
    }

    /** 动态提供鉴权 token，自动附加 Authorization: Bearer 头 */
    public GrpcTransport withAuthToken(Supplier<String> tokenSupplier) {
        this.authTokenSupplier = Objects.requireNonNull(tokenSupplier, "tokenSupplier");
        return this;
    }

    /** 固定 Bearer Token 鉴权 */
    public GrpcTransport withBearerToken(String token) {
        Objects.requireNonNull(token, "token");
        return withAuthToken(() -> token);
    }

    /** 给生成的 stub 附加 deadline；自定义 stub 没有该方法时原样使用 */
    private Object withDeadlineApplied(Object stub, long callDeadlineMs) {
        if (callDeadlineMs <= 0) {
            return stub;
        }
        try {
            Method method = stub.getClass().getMethod("withDeadlineAfter", long.class, TimeUnit.class);
            return method.invoke(stub, callDeadlineMs, TimeUnit.MILLISECONDS);
        } catch (NoSuchMethodException ignored) {
            return stub;
        } catch (ReflectiveOperationException e) {
            throw new CordisException("Failed to apply grpc deadline", e);
        }
    }

    /** 应用拦截器/鉴权头与 deadline；stub 非 AbstractStub 且配置了拦截器时报错 */
    private Object prepareStub(Object stub, long callDeadlineMs) {
        Object current = stub;
        if (!interceptors.isEmpty() || authTokenSupplier != null) {
            if (!(current instanceof AbstractStub<?> abstractStub)) {
                throw new CordisException("gRPC stub does not support interceptors: "
                        + current.getClass().getName());
            }
            List<ClientInterceptor> all = new ArrayList<>(interceptors);
            if (authTokenSupplier != null) {
                Metadata headers = new Metadata();
                String token = authTokenSupplier.get();
                if (token != null && !token.isBlank()) {
                    headers.put(AUTH_KEY,
                            token.startsWith("Bearer ") ? token : "Bearer " + token);
                }
                all.add(MetadataUtils.newAttachHeadersInterceptor(headers));
            }
            current = abstractStub.withInterceptors(all.toArray(new ClientInterceptor[0]));
        }
        return withDeadlineApplied(current, callDeadlineMs);
    }

    private void checkOpen() {
        if (closed) {
            throw new CordisException("GrpcTransport is closed: " + target);
        }
    }

    /** 注册某 FQN 服务对应的 gRPC blocking stub */
    public GrpcTransport registerStub(String fqn, Object grpcStub) {
        stubs.put(Objects.requireNonNull(fqn, "fqn"), Objects.requireNonNull(grpcStub, "grpcStub"));
        return this;
    }

    /** 注册某 FQN 的 blocking stub 工厂（按 channel 缓存；用于连接池） */
    public GrpcTransport registerStubFactory(String fqn, Function<ManagedChannel, Object> factory) {
        blockingStubFactories.put(Objects.requireNonNull(fqn, "fqn"),
                Objects.requireNonNull(factory, "factory"));
        return this;
    }

    /** 注册某 FQN 服务对应的 gRPC async stub（streaming 用） */
    public GrpcTransport registerAsyncStub(String fqn, Object grpcAsyncStub) {
        asyncStubs.put(Objects.requireNonNull(fqn, "fqn"),
                Objects.requireNonNull(grpcAsyncStub, "grpcAsyncStub"));
        return this;
    }

    /** 注册某 FQN 的 async stub 工厂（按 channel 缓存；用于连接池） */
    public GrpcTransport registerAsyncStubFactory(String fqn,
                                                  Function<ManagedChannel, Object> factory) {
        asyncStubFactories.put(Objects.requireNonNull(fqn, "fqn"),
                Objects.requireNonNull(factory, "factory"));
        return this;
    }

    /** 注册方法别名：本地 Java 方法名 → gRPC stub 方法名 */
    public GrpcTransport alias(String javaMethod, String grpcMethod) {
        methodAliases.put(javaMethod, grpcMethod);
        return this;
    }

    private ManagedChannel nextChannel() {
        if (channels.size() == 1) {
            return channel;
        }
        int index = Math.floorMod(channelCursor.getAndIncrement(), channels.size());
        return channels.get(index);
    }

    private Object blockingStub(String fqn) {
        Function<ManagedChannel, Object> factory = blockingStubFactories.get(fqn);
        if (factory != null) {
            ManagedChannel selected = nextChannel();
            Map<String, Object> perChannel =
                    pooledBlockingStubs.computeIfAbsent(selected, k -> new ConcurrentHashMap<>());
            return perChannel.computeIfAbsent(fqn, key -> factory.apply(selected));
        }
        Object stub = stubs.get(fqn);
        if (stub == null) {
            throw new CordisException("No grpc stub registered for service: " + fqn);
        }
        return stub;
    }

    private Object asyncStub(String fqn) {
        Function<ManagedChannel, Object> factory = asyncStubFactories.get(fqn);
        if (factory != null) {
            ManagedChannel selected = nextChannel();
            Map<String, Object> perChannel =
                    pooledAsyncStubs.computeIfAbsent(selected, k -> new ConcurrentHashMap<>());
            return perChannel.computeIfAbsent(fqn, key -> factory.apply(selected));
        }
        Object stub = asyncStubs.get(fqn);
        if (stub == null) {
            throw new CordisException("No grpc async stub registered for service: " + fqn);
        }
        return stub;
    }

    @Override
    public <R> R invoke(String fqn, String methodName, Object[] args, Class<R> returnType) {
        return invoke(fqn, methodName, args, returnType, -1L);
    }

    @Override
    public <R> R invoke(String fqn, String methodName, Object[] args, Class<R> returnType,
                        long timeoutMs) {
        checkOpen();
        long callDeadlineMs = timeoutMs > 0L ? timeoutMs : deadlineMs;
        long deadlineNanos = callDeadlineMs > 0L
                ? System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(callDeadlineMs)
                : Long.MAX_VALUE;
        acquireCircuitPermit();
        try {
            R result = invokeWithRetry(fqn, methodName, args, returnType,
                    deadlineNanos, callDeadlineMs);
            recordCircuitSuccess();
            return result;
        } catch (RuntimeException e) {
            recordCircuitFailure();
            throw e;
        } catch (Error err) {
            recordCircuitFailure();
            throw err;
        }
    }

    private <R> R invokeWithRetry(String fqn, String methodName, Object[] args,
                                  Class<R> returnType, long deadlineNanos, long callDeadlineMs) {
        int attempts = Math.max(1, maxAttempts);
        RuntimeException lastFailure = null;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            checkOpen();
            long attemptDeadlineMs = remainingDeadlineMs(fqn, deadlineNanos, callDeadlineMs);
            try {
                return invokeOnce(fqn, methodName, args, returnType, attemptDeadlineMs);
            } catch (RuntimeException e) {
                lastFailure = e;
                if (attempt >= attempts || closed || !isRetryable(e)) {
                    throw e;
                }
                long backoff = retryBackoffMs;
                if (deadlineNanos != Long.MAX_VALUE) {
                    long remainingNanos = deadlineNanos - System.nanoTime();
                    if (remainingNanos <= 0) {
                        throw new CordisException("Grpc call timed out after "
                                + callDeadlineMs + " ms: " + fqn, e);
                    }
                    backoff = Math.min(backoff,
                            TimeUnit.NANOSECONDS.toMillis(remainingNanos));
                }
                if (backoff > 0L) {
                    try {
                        Thread.sleep(backoff);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new CordisException("Grpc retry interrupted: " + fqn, e);
                    }
                }
            }
        }
        throw lastFailure == null ? new CordisException("Grpc invoke failed: " + fqn) : lastFailure;
    }

    private static long remainingDeadlineMs(String fqn, long deadlineNanos, long callDeadlineMs) {
        if (deadlineNanos == Long.MAX_VALUE) {
            return 0L;
        }
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
            throw new CordisException("Grpc call timed out after " + callDeadlineMs
                    + " ms: " + fqn);
        }
        long ms = (remainingNanos + 999_999L) / 1_000_000L;
        return ms < 1L ? 1L : ms;
    }

    private <R> R invokeOnce(String fqn, String methodName, Object[] args,
                             Class<R> returnType, long callDeadlineMs) {
        Object stub = prepareStub(blockingStub(fqn), callDeadlineMs);
        String grpcMethod = methodAliases.getOrDefault(methodName, methodName);
        try {
            Method m = findBlockingMethod(stub.getClass(), grpcMethod, args);
            return TransportReflect.castResult(m.invoke(stub, args), returnType,
                    fqn + "." + grpcMethod);
        } catch (InvocationTargetException e) {
            // 与 LocalTransport 一致：stub 抛出的业务异常原样透传
            throw propagate(e, "Grpc invoke failed: " + fqn + "." + grpcMethod);
        } catch (ReflectiveOperationException | IllegalArgumentException e) {
            throw new CordisException("Grpc invoke failed: " + fqn + "." + grpcMethod, e);
        }
    }

    private static boolean isRetryable(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof StatusRuntimeException runtime) {
                return isRetryableCode(runtime.getStatus().getCode());
            }
            if (current instanceof StatusException statusException) {
                return isRetryableCode(statusException.getStatus().getCode());
            }
        }
        return false;
    }

    private static boolean isRetryableCode(Status.Code code) {
        return code == Status.Code.UNAVAILABLE
                || code == Status.Code.DEADLINE_EXCEEDED
                || code == Status.Code.RESOURCE_EXHAUSTED;
    }

    private void acquireCircuitPermit() {
        if (circuitFailureThreshold <= 0) {
            return;
        }
        synchronized (circuitLock) {
            if (circuitState == CircuitState.OPEN) {
                if (System.nanoTime() < circuitOpenUntilNanos) {
                    throw new CordisException("Circuit breaker is open: " + target);
                }
                circuitState = CircuitState.HALF_OPEN;
                circuitProbeInFlight = false;
            }
            if (circuitState == CircuitState.HALF_OPEN) {
                if (circuitProbeInFlight) {
                    throw new CordisException("Circuit breaker is half-open (probe in flight): "
                            + target);
                }
                circuitProbeInFlight = true;
            }
        }
    }

    private void recordCircuitSuccess() {
        if (circuitFailureThreshold <= 0) {
            return;
        }
        synchronized (circuitLock) {
            circuitState = CircuitState.CLOSED;
            circuitFailures = 0;
            circuitOpenUntilNanos = 0L;
            circuitProbeInFlight = false;
        }
    }

    private void recordCircuitFailure() {
        if (circuitFailureThreshold <= 0) {
            return;
        }
        synchronized (circuitLock) {
            if (circuitState == CircuitState.HALF_OPEN) {
                circuitState = CircuitState.OPEN;
                circuitOpenUntilNanos = System.nanoTime()
                        + TimeUnit.MILLISECONDS.toNanos(circuitOpenMs);
                circuitProbeInFlight = false;
                circuitFailures = circuitFailureThreshold;
                return;
            }
            if (circuitState == CircuitState.OPEN) {
                return;
            }
            circuitFailures++;
            if (circuitFailures >= circuitFailureThreshold) {
                circuitState = CircuitState.OPEN;
                circuitOpenUntilNanos = System.nanoTime()
                        + TimeUnit.MILLISECONDS.toNanos(circuitOpenMs);
            }
        }
    }

    /** 精确签名优先，否则按参数可赋值选择最具体重载。 */
    private static Method findBlockingMethod(Class<?> clazz, String name, Object[] args)
            throws NoSuchMethodException {
        try {
            Method exact = clazz.getMethod(name, TransportReflect.paramTypes(args));
            if (TransportMethods.isObjectMethod(exact)) {
                throw new NoSuchMethodException(name + " is an Object method");
            }
            return exact;
        } catch (NoSuchMethodException exactMiss) {
            List<Method> matches = new ArrayList<>();
            for (Method m : clazz.getMethods()) {
                if (m.getName().equals(name) && !m.isBridge() && !m.isSynthetic()
                        && !TransportMethods.isObjectMethod(m)
                        && TransportReflect.paramsMatch(m, args)) {
                    matches.add(m);
                }
            }
            if (matches.size() > 1) {
                matches = TransportReflect.filterMostSpecific(matches);
            }
            if (matches.size() == 1) {
                return matches.get(0);
            }
            if (matches.isEmpty()) {
                throw exactMiss;
            }
            throw new CordisException("Ambiguous grpc method: " + clazz.getName() + "." + name
                    + ", candidates=" + matches);
        }
    }



    @Override
    public <Req, Resp> void serverStream(String fqn, String methodName, Req request,
                                         StreamObserver<Resp> observer) {
        checkOpen();
        Object stub = prepareStub(asyncStub(fqn), deadlineMs);
        String grpcMethod = methodAliases.getOrDefault(methodName, methodName);

        io.grpc.stub.StreamObserver<Object> grpcObserver = bridge(observer);
        Method m = findStreamMethod(stub.getClass(), grpcMethod, new Object[]{request, grpcObserver});
        try {
            m.invoke(stub, request, grpcObserver);
        } catch (InvocationTargetException e) {
            throw propagate(e, "Grpc serverStream failed: " + fqn + "." + grpcMethod);
        } catch (ReflectiveOperationException | IllegalArgumentException e) {
            throw new CordisException("Grpc serverStream failed: " + fqn + "." + grpcMethod, e);
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public <Req, Resp> StreamObserver<Req> clientStream(String fqn, String methodName,
                                                        StreamObserver<Resp> responseObserver) {
        checkOpen();
        Object stub = prepareStub(asyncStub(fqn), deadlineMs);
        String grpcMethod = methodAliases.getOrDefault(methodName, methodName);

        io.grpc.stub.StreamObserver<Object> grpcObserver = bridge(responseObserver);
        Method m = findStreamMethod(stub.getClass(), grpcMethod, new Object[]{grpcObserver});
        try {
            Object grpcReqObserver = m.invoke(stub, grpcObserver);
            return (StreamObserver<Req>) reverseBridge((io.grpc.stub.StreamObserver<Object>) grpcReqObserver);
        } catch (InvocationTargetException e) {
            throw propagate(e, "Grpc clientStream failed: " + fqn + "." + grpcMethod);
        } catch (ReflectiveOperationException | IllegalArgumentException e) {
            throw new CordisException("Grpc clientStream failed: " + fqn + "." + grpcMethod, e);
        }
    }

    @Override
    public <Req, Resp> StreamObserver<Req> bidiStream(String fqn, String methodName,
                                                      StreamObserver<Resp> responseObserver) {

        return clientStream(fqn, methodName, responseObserver);
    }

    /** 把内核的 StreamObserver 桥接为 gRPC 的 StreamObserver，并登记流的取消句柄 */
    @SuppressWarnings("unchecked")
    private io.grpc.stub.StreamObserver<Object> bridge(StreamObserver<?> observer) {
        Objects.requireNonNull(observer, "observer");
        StreamObserver<Object> target = (StreamObserver<Object>) observer;
        Runnable[] cancelHandle = new Runnable[1];
        return new ClientResponseObserver<Object, Object>() {
            @Override
            public void beforeStart(ClientCallStreamObserver<Object> requestStream) {
                cancelHandle[0] = () -> requestStream.cancel("GrpcTransport closed", null);
                // 先登记 canceller，再检查 closed
                cancellers.add(cancelHandle[0]);
                if (closed) {
                    cancellers.remove(cancelHandle[0]);
                    cancelHandle[0].run();
                }
            }

            @Override
            public void onNext(Object value) {
                target.onNext(value);
            }

            @Override
            public void onError(Throwable error) {
                if (cancelHandle[0] != null) {
                    cancellers.remove(cancelHandle[0]);
                }
                target.onError(error);
            }

            @Override
            public void onCompleted() {
                if (cancelHandle[0] != null) {
                    cancellers.remove(cancelHandle[0]);
                }
                target.onCompleted();
            }
        };
    }

    /** 把 gRPC 返回的请求流 observer 反向桥接为内核 StreamObserver */
    private static <T> StreamObserver<T> reverseBridge(io.grpc.stub.StreamObserver<T> grpcObserver) {
        Objects.requireNonNull(grpcObserver, "grpcObserver");
        return new StreamObserver<T>() {
            @Override
            public void onNext(T value) {
                grpcObserver.onNext(value);
            }

            @Override
            public void onError(Throwable error) {
                grpcObserver.onError(error);
            }

            @Override
            public void onCompleted() {
                grpcObserver.onCompleted();
            }
        };
    }

    /** 按方法名与参数可赋值定位 stream 方法，多候选报歧义。 */
    private static Method findStreamMethod(Class<?> clazz, String name, Object[] args) {
        List<Method> matches = new ArrayList<>();
        for (Method m : clazz.getMethods()) {
            if (m.getName().equals(name) && !m.isBridge() && !m.isSynthetic()
                    && !TransportMethods.isObjectMethod(m)
                    && TransportReflect.paramsMatch(m, args)) {
                matches.add(m);
            }
        }
        if (matches.size() > 1) {
            matches = TransportReflect.filterMostSpecific(matches);
        }
        if (matches.size() == 1) {
            return matches.get(0);
        }
        if (matches.isEmpty()) {
            throw new CordisException("Stream method not found on stub: " + name
                    + "(" + args.length + " args)");
        }
        throw new CordisException("Ambiguous stream method on stub: " + name
                + ", candidates=" + matches);
    }

    /** stub 抛出的运行时异常/错误原样抛出，受检异常包装为 CordisException。 */
    private static RuntimeException propagate(InvocationTargetException e, String message) {
        Throwable cause = e.getCause() == null ? e : e.getCause();
        if (cause instanceof RuntimeException runtime) {
            return runtime;
        }
        if (cause instanceof Error error) {
            throw error;
        }
        return new CordisException(message, cause);
    }

    @Override
    public String name() {
        return "grpc";
    }

    public String target() {
        return target;
    }

    public ManagedChannel channel() {
        return channel;
    }

    /** 全部底层 channel（连接池） */
    public List<ManagedChannel> channels() {
        return channels;
    }

    @Override
    public void close() {
        closed = true;
        // 先取消活跃流再关闭全部 channel
        for (Runnable canceller : cancellers) {
            try {
                canceller.run();
            } catch (Throwable ignored) {

            }
        }
        cancellers.clear();
        boolean interrupted = false;
        for (ManagedChannel entry : channels) {
            entry.shutdown();
        }
        try {
            for (ManagedChannel entry : channels) {
                if (!entry.awaitTermination(5, TimeUnit.SECONDS)) {
                    entry.shutdownNow();
                    // 给一次收尾窗口，超时后交由 gRPC 内部线程收尾
                    entry.awaitTermination(5, TimeUnit.SECONDS);
                }
            }
        } catch (InterruptedException e) {
            for (ManagedChannel entry : channels) {
                entry.shutdownNow();
            }
            interrupted = true;
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
