package com.cordis;

import com.cordis.demo.proto.DemoProto;
import com.cordis.demo.proto.DeviceServiceGrpc;
import com.cordis.exception.CordisException;
import com.cordis.transport.GrpcTransport;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * gRPC 增强能力测试：重试、单调用 deadline、熔断器、连接池与 stub 工厂、鉴权头与拦截器。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class GrpcTransportEnhancementTest {

    static final String FQN = "cordis.demo.v1.DeviceService";
    static final Metadata.Key<String> AUTH_KEY =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
    static final Metadata.Key<String> TRACE_KEY =
            Metadata.Key.of("x-trace", Metadata.ASCII_STRING_MARSHALLER);

    static class EnhancedService extends DeviceServiceGrpc.DeviceServiceImplBase {
        final AtomicInteger attempts = new AtomicInteger();
        volatile int flakyFailures = 0;

        @Override
        public void query(DemoProto.QueryRequest req,
                          StreamObserver<DemoProto.QueryResponse> obs) {
            int attempt = attempts.incrementAndGet();
            String name = req.getDeviceName();
            if ("fail".equals(name)) {
                obs.onError(Status.UNAVAILABLE.withDescription("fail").asRuntimeException());
                return;
            }
            if ("flaky".equals(name) && attempt <= flakyFailures) {
                obs.onError(Status.UNAVAILABLE.withDescription("flaky-" + attempt)
                        .asRuntimeException());
                return;
            }
            if ("slowflaky".equals(name)) {
                try {
                    Thread.sleep(70);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    obs.onError(Status.CANCELLED.withDescription("interrupted")
                            .asRuntimeException());
                    return;
                }
                obs.onError(Status.UNAVAILABLE.withDescription("slowflaky")
                        .asRuntimeException());
                return;
            }
            if ("slow".equals(name)) {
                try {
                    Thread.sleep(400);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    obs.onError(Status.CANCELLED.withDescription("interrupted")
                            .asRuntimeException());
                    return;
                }
            }
            obs.onNext(DemoProto.QueryResponse.newBuilder()
                    .setStatus("OK:" + name).build());
            obs.onCompleted();
        }
    }

    public static class ErroringStub {
        public DemoProto.QueryResponse query(DemoProto.QueryRequest request) {
            throw new AssertionError("stub-error");
        }
    }

    private static Object[] args(String device) {
        return new Object[]{DemoProto.QueryRequest.newBuilder().setDeviceName(device).build()};
    }

    private static ManagedChannel channel(int port) {
        return ManagedChannelBuilder.forAddress("127.0.0.1", port).usePlaintext().build();
    }

    private static void shutdown(ManagedChannel channel, Server server) {
        if (channel != null) {
            channel.shutdownNow();
        }
        if (server != null) {
            server.shutdown();
            try {
                if (!server.awaitTermination(10, TimeUnit.SECONDS)) {
                    server.shutdownNow();
                }
            } catch (InterruptedException e) {
                server.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    @Test
    void retrySucceedsAfterRetryableStatusAndExhaustsAttempts() throws Exception {
        EnhancedService service = new EnhancedService();
        service.flakyFailures = 2;
        Server server = null;
        ManagedChannel channel = null;
        try {
            server = ServerBuilder.forPort(0).addService(service).build().start();
            channel = channel(server.getPort());
            try (GrpcTransport transport = new GrpcTransport(
                    "127.0.0.1:" + server.getPort(), channel, 5000)
                    .withRetry(3, 5)) {
                transport.registerStub(FQN, DeviceServiceGrpc.newBlockingStub(channel));
                DemoProto.QueryResponse response = transport.invoke(
                        FQN, "query", args("flaky"), DemoProto.QueryResponse.class);
                assertEquals("OK:flaky", response.getStatus());
                assertEquals(3, service.attempts.get(), "前两次失败后第三次应重试成功");

                service.flakyFailures = 100;
                int before = service.attempts.get();
                RuntimeException exhausted = assertThrows(RuntimeException.class,
                        () -> transport.invoke(FQN, "query", args("flaky"),
                                DemoProto.QueryResponse.class));
                assertTrue(exhausted instanceof StatusRuntimeException,
                        "重试耗尽应透传最终的 gRPC 异常");
                assertEquals(before + 3, service.attempts.get(),
                        "最多执行 maxAttempts 次");
            }
        } finally {
            shutdown(channel, server);
        }
    }

    @Test
    void perCallDeadlineOverridesDefaultAndCancelsSlowCall() throws Exception {
        EnhancedService service = new EnhancedService();
        Server server = null;
        ManagedChannel channel = null;
        try {
            server = ServerBuilder.forPort(0).addService(service).build().start();
            channel = channel(server.getPort());
            try (GrpcTransport transport = new GrpcTransport(
                    "127.0.0.1:" + server.getPort(), channel, 5000)) {
                transport.registerStub(FQN, DeviceServiceGrpc.newBlockingStub(channel));
                long begin = System.nanoTime();
                RuntimeException failure = assertThrows(RuntimeException.class,
                        () -> transport.invoke(FQN, "query", args("slow"),
                                DemoProto.QueryResponse.class, 80L));
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
                assertTrue(failure instanceof StatusRuntimeException);
                assertTrue(elapsedMs < 1_000, "单调用 deadline 应及时生效，实际 " + elapsedMs + "ms");

                // 默认 deadline 仍足够覆盖慢调用
                DemoProto.QueryResponse ok = transport.invoke(
                        FQN, "query", args("ok"), DemoProto.QueryResponse.class);
                assertEquals("OK:ok", ok.getStatus());
            }
        } finally {
            shutdown(channel, server);
        }
    }

    @Test
    void circuitBreakerOpensAndRecoversAfterCooldown() throws Exception {
        EnhancedService service = new EnhancedService();
        Server server = null;
        ManagedChannel channel = null;
        try {
            server = ServerBuilder.forPort(0).addService(service).build().start();
            channel = channel(server.getPort());
            try (GrpcTransport transport = new GrpcTransport(
                    "127.0.0.1:" + server.getPort(), channel, 5000)
                    .withRetry(1, 0)
                    .withCircuitBreaker(1, 60)) {
                transport.registerStub(FQN, DeviceServiceGrpc.newBlockingStub(channel));

                assertThrows(StatusRuntimeException.class,
                        () -> transport.invoke(FQN, "query", args("fail"),
                                DemoProto.QueryResponse.class));
                assertEquals(1, service.attempts.get());

                CordisException open = assertThrows(CordisException.class,
                        () -> transport.invoke(FQN, "query", args("ok"),
                                DemoProto.QueryResponse.class));
                assertTrue(open.getMessage().contains("Circuit breaker is open"),
                        open.getMessage());
                assertEquals(1, service.attempts.get(), "熔断打开后不得再打后端");

                Thread.sleep(90);
                DemoProto.QueryResponse probe = transport.invoke(
                        FQN, "query", args("ok"), DemoProto.QueryResponse.class);
                assertEquals("OK:ok", probe.getStatus());
                assertEquals(2, service.attempts.get(), "冷却后半开探测成功并关闭熔断");

                RuntimeException failure = assertThrows(RuntimeException.class,
                        () -> transport.invoke(FQN, "query", args("fail"),
                                DemoProto.QueryResponse.class));
                assertFalse(failure.getMessage() != null
                                && failure.getMessage().contains("Circuit breaker is open"),
                        "熔断关闭后请求应重新到达后端: " + failure.getMessage());
                assertEquals(3, service.attempts.get());
            }
        } finally {
            shutdown(channel, server);
        }
    }

    @Test
    void pooledChannelsRoundRobinAndCacheStubFactories() throws Exception {
        EnhancedService service = new EnhancedService();
        Server server = null;
        List<ManagedChannel> channels = new ArrayList<>();
        try {
            server = ServerBuilder.forPort(0).addService(service).build().start();
            channels.add(channel(server.getPort()));
            channels.add(channel(server.getPort()));
            try (GrpcTransport transport = new GrpcTransport(
                    "127.0.0.1:" + server.getPort(), channels, 5000)) {
                assertEquals(2, transport.channels().size());
                AtomicInteger factoryCalls = new AtomicInteger();
                transport.registerStubFactory(FQN, ch -> {
                    factoryCalls.incrementAndGet();
                    return DeviceServiceGrpc.newBlockingStub(ch);
                });

                assertEquals("OK:a", transport.invoke(FQN, "query", args("a"),
                        DemoProto.QueryResponse.class).getStatus());
                assertEquals("OK:b", transport.invoke(FQN, "query", args("b"),
                        DemoProto.QueryResponse.class).getStatus());
                assertEquals(2, factoryCalls.get(),
                        "两个 channel 应各自通过工厂创建并缓存 stub");
                assertEquals("OK:c", transport.invoke(FQN, "query", args("c"),
                        DemoProto.QueryResponse.class).getStatus());
                assertEquals(2, factoryCalls.get(), "轮询应复用已缓存 stub");
            }
        } finally {
            for (ManagedChannel ch : channels) {
                ch.shutdownNow();
            }
            shutdown(null, server);
        }
    }

    @Test
    void bearerTokenAndClientInterceptorAttachHeaders() throws Exception {
        EnhancedService service = new EnhancedService();
        List<String> authSeen = new CopyOnWriteArrayList<>();
        List<String> traceSeen = new CopyOnWriteArrayList<>();
        ServerInterceptor capturing = new ServerInterceptor() {
            @Override
            public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
                    ServerCall<ReqT, RespT> call, Metadata headers,
                    ServerCallHandler<ReqT, RespT> next) {
                authSeen.add(headers.get(AUTH_KEY));
                traceSeen.add(headers.get(TRACE_KEY));
                return next.startCall(call, headers);
            }
        };
        Server server = null;
        ManagedChannel channel = null;
        try {
            server = ServerBuilder.forPort(0).addService(service).intercept(capturing)
                    .build().start();
            channel = channel(server.getPort());
            try (GrpcTransport transport = new GrpcTransport(
                    "127.0.0.1:" + server.getPort(), channel, 5000)
                    .withBearerToken("secret")) {
                Metadata extra = new Metadata();
                extra.put(TRACE_KEY, "trace-1");
                transport.withInterceptor(MetadataUtils.newAttachHeadersInterceptor(extra));
                transport.registerStub(FQN, DeviceServiceGrpc.newBlockingStub(channel));

                DemoProto.QueryResponse response = transport.invoke(
                        FQN, "query", args("ok"), DemoProto.QueryResponse.class);
                assertEquals("OK:ok", response.getStatus());
                assertEquals("Bearer secret", authSeen.get(0));
                assertEquals("trace-1", traceSeen.get(0));
            }
        } finally {
            shutdown(channel, server);
        }
    }

    @Test
    void authTokenSupplierNormalizesBearerPrefix() throws Exception {
        EnhancedService service = new EnhancedService();
        List<String> authSeen = new CopyOnWriteArrayList<>();
        ServerInterceptor capturing = new ServerInterceptor() {
            @Override
            public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
                    ServerCall<ReqT, RespT> call, Metadata headers,
                    ServerCallHandler<ReqT, RespT> next) {
                authSeen.add(headers.get(AUTH_KEY));
                return next.startCall(call, headers);
            }
        };
        Server server = null;
        ManagedChannel channel = null;
        try {
            server = ServerBuilder.forPort(0).addService(service).intercept(capturing)
                    .build().start();
            channel = channel(server.getPort());
            try (GrpcTransport transport = new GrpcTransport(
                    "127.0.0.1:" + server.getPort(), channel, 5000)
                    .withAuthToken(() -> "raw-token")) {
                transport.registerStub(FQN, DeviceServiceGrpc.newBlockingStub(channel));
                transport.invoke(FQN, "query", args("ok"), DemoProto.QueryResponse.class);
                assertEquals("Bearer raw-token", authSeen.get(0),
                        "withAuthToken 供应商返回裸 token 时应自动补 Bearer 前缀");
            }
        } finally {
            shutdown(channel, server);
        }
    }

    @Test
    void retryAttemptsShareCallDeadlineBudget() throws Exception {
        EnhancedService service = new EnhancedService();
        Server server = null;
        ManagedChannel channel = null;
        try {
            server = ServerBuilder.forPort(0).addService(service).build().start();
            channel = channel(server.getPort());
            try (GrpcTransport transport = new GrpcTransport(
                    "127.0.0.1:" + server.getPort(), channel, 5000)
                    .withRetry(5, 10)) {
                transport.registerStub(FQN, DeviceServiceGrpc.newBlockingStub(channel));
                long begin = System.nanoTime();
                RuntimeException failure = assertThrows(RuntimeException.class,
                        () -> transport.invoke(FQN, "query", args("slowflaky"),
                                DemoProto.QueryResponse.class, 150L));
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
                assertTrue(failure instanceof RuntimeException);
                assertTrue(elapsedMs < 320,
                        "所有重试应共享单调用 deadline 预算，实际 " + elapsedMs + "ms");
            }
        } finally {
            shutdown(channel, server);
        }
    }

    @Test
    void circuitBreakerHalfOpenProbeReleasedAfterError() throws Exception {
        ManagedChannel channel = channel(1);
        try (GrpcTransport transport = new GrpcTransport("127.0.0.1:1", channel, 1000)
                .withCircuitBreaker(1, 50)) {
            transport.registerStub(FQN, new ErroringStub());

            assertThrows(AssertionError.class,
                    () -> transport.invoke(FQN, "query", args("x"),
                            DemoProto.QueryResponse.class));
            CordisException open = assertThrows(CordisException.class,
                    () -> transport.invoke(FQN, "query", args("x"),
                            DemoProto.QueryResponse.class));
            assertTrue(open.getMessage().contains("Circuit breaker is open"), open.getMessage());

            Thread.sleep(70);
            assertThrows(AssertionError.class,
                    () -> transport.invoke(FQN, "query", args("x"),
                            DemoProto.QueryResponse.class));
            CordisException reopened = assertThrows(CordisException.class,
                    () -> transport.invoke(FQN, "query", args("x"),
                            DemoProto.QueryResponse.class));
            assertTrue(reopened.getMessage().contains("Circuit breaker is open"),
                    reopened.getMessage());
            assertFalse(reopened.getMessage().contains("probe in flight"),
                    "Error 也应释放半开探测并重新打开熔断: " + reopened.getMessage());
        } finally {
            channel.shutdownNow();
        }
    }
}
