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
import java.util.concurrent.TimeUnit;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientResponseObserver;

/**
 * gRPC transport：支持 unary 与 streaming。调用方通过 StubFactory / StreamStub
 * 使用 FQN 与接口方法，transport 按方法名反射调用已注册的 gRPC stub。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class GrpcTransport implements StreamingTransport, AutoCloseable {

    private static final long DEFAULT_DEADLINE_MS = 30_000L;

    private final String target;
    private final ManagedChannel channel;
    /** FQN → blocking stub（unary 调用） */
    private final Map<String, Object> stubs = new ConcurrentHashMap<>();
    /** FQN → async stub（streaming 调用） */
    private final Map<String, Object> asyncStubs = new ConcurrentHashMap<>();
    /** 方法名映射：Java 接口方法名 ≠ grpc 生成方法名时使用 */
    private final Map<String, String> methodAliases = new ConcurrentHashMap<>();
    /** 调用超时（毫秒）；<= 0 表示不设置 deadline */
    private volatile long deadlineMs;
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

    /** 注入自定义 channel（便于测试用 in-process / 直连端口） */
    public GrpcTransport(String target, ManagedChannel channel) {
        this(target, channel, DEFAULT_DEADLINE_MS);
    }

    /** 注入自定义 channel 与 deadline */
    public GrpcTransport(String target, ManagedChannel channel, long deadlineMs) {
        this.target = Objects.requireNonNull(target, "target");
        this.channel = Objects.requireNonNull(channel, "channel");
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

    /** 给生成的 stub 附加 deadline；自定义 stub 没有该方法时原样使用 */
    private Object withDeadlineApplied(Object stub) {
        if (deadlineMs <= 0) {
            return stub;
        }
        try {
            Method method = stub.getClass().getMethod("withDeadlineAfter", long.class, TimeUnit.class);
            return method.invoke(stub, deadlineMs, TimeUnit.MILLISECONDS);
        } catch (NoSuchMethodException ignored) {
            return stub;
        } catch (ReflectiveOperationException e) {
            throw new CordisException("Failed to apply grpc deadline", e);
        }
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

    /** 注册某 FQN 服务对应的 gRPC async stub（streaming 用） */
    public GrpcTransport registerAsyncStub(String fqn, Object grpcAsyncStub) {
        asyncStubs.put(Objects.requireNonNull(fqn, "fqn"),
                Objects.requireNonNull(grpcAsyncStub, "grpcAsyncStub"));
        return this;
    }

    /** 注册方法别名：本地 Java 方法名 → gRPC stub 方法名 */
    public GrpcTransport alias(String javaMethod, String grpcMethod) {
        methodAliases.put(javaMethod, grpcMethod);
        return this;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <R> R invoke(String fqn, String methodName, Object[] args, Class<R> returnType) {
        checkOpen();
        Object registered = stubs.get(fqn);
        if (registered == null) {
            throw new CordisException("No grpc stub registered for service: " + fqn);
        }
        Object stub = withDeadlineApplied(registered);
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
        Object stub = withDeadlineApplied(asyncStub(fqn));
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
        Object stub = withDeadlineApplied(asyncStub(fqn));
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

    private Object asyncStub(String fqn) {
        Object stub = asyncStubs.get(fqn);
        if (stub == null) {
            throw new CordisException("No grpc async stub registered for service: " + fqn);
        }
        return stub;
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

    @Override
    public void close() {
        closed = true;
        // 先取消活跃流再关闭 channel
        for (Runnable canceller : cancellers) {
            try {
                canceller.run();
            } catch (Throwable ignored) {

            }
        }
        cancellers.clear();
        channel.shutdown();
        try {
            if (!channel.awaitTermination(5, TimeUnit.SECONDS)) {
                channel.shutdownNow();
                // 给一次收尾窗口，超时后交由 gRPC 内部线程收尾
                channel.awaitTermination(5, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            channel.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
