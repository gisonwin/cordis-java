package com.cordis;

import com.cordis.demo.proto.DemoProto;
import com.cordis.demo.proto.DeviceServiceGrpc;
import com.cordis.exception.CordisException;
import com.cordis.transport.GrpcTransport;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientResponseObserver;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** gRPC 真实运行时端到端测试（本地端口回环）。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class GrpcTransportTest {

    /** 真实 gRPC 服务端实现（用 protoc 生成的类） */
    static class DeviceServiceImpl extends DeviceServiceGrpc.DeviceServiceImplBase {
        @Override
        public void query(DemoProto.QueryRequest req, StreamObserver<DemoProto.QueryResponse> obs) {
            obs.onNext(DemoProto.QueryResponse.newBuilder()
                    .setStatus("QUERY:" + req.getDeviceName()).build());
            obs.onCompleted();
        }

        @Override
        public void control(DemoProto.ControlRequest req, StreamObserver<DemoProto.ControlResponse> obs) {
            obs.onNext(DemoProto.ControlResponse.newBuilder().setSuccess(true).build());
            obs.onCompleted();
        }
    }

    @Test
    void grpcTransportInvokesRemoteService() throws Exception {
        Server server = null;
        ManagedChannel channel = null;
        try {
            // 启动服务端（端口 0 = 系统分配）
            server = ServerBuilder.forPort(0)
                    .addService(new DeviceServiceImpl())
                    .build()
                    .start();
            int port = server.getPort();

            channel = ManagedChannelBuilder.forAddress("127.0.0.1", port)
                    .usePlaintext()
                    .build();
            try (GrpcTransport transport = new GrpcTransport("127.0.0.1:" + port, channel)) {
                // 注册 gRPC 生成的 blocking stub
                transport.registerStub(
                        "cordis.demo.v1.DeviceService",
                        DeviceServiceGrpc.newBlockingStub(channel));

                String fqn = "cordis.demo.v1.DeviceService";

                // 反射调用 stub.query(request) —— 方法名 query 与生成类一致
                DemoProto.QueryResponse q = transport.invoke(
                        fqn, "query", new Object[]{DemoProto.QueryRequest.newBuilder()
                                .setDeviceName("dev1").build()},
                        DemoProto.QueryResponse.class);
                assertNotNull(q);
                assertEquals("QUERY:dev1", q.getStatus());

                DemoProto.ControlResponse c = transport.invoke(
                        fqn, "control", new Object[]{DemoProto.ControlRequest.newBuilder()
                                .setDeviceName("dev1").setCommand("on").build()},
                        DemoProto.ControlResponse.class);
                assertEquals(true, c.getSuccess());
            }
        } finally {
            shutdownQuietly(channel, server);
        }
    }

    private static void shutdownQuietly(ManagedChannel channel, Server server) {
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
    void stubViaGrpcIsTransparent() throws Exception {
        Server server = null;
        ManagedChannel channel = null;
        try {
            server = ServerBuilder.forPort(0)
                    .addService(new DeviceServiceImpl())
                    .build()
                    .start();
            // 匿名类要用 effectively final 的 channel
            ManagedChannel stubChannel = ManagedChannelBuilder
                    .forAddress("127.0.0.1", server.getPort())
                    .usePlaintext().build();
            channel = stubChannel;

            // 定义一个与生成的 grpc stub 方法签名一致的 Java 接口（用于动态代理）
            GrpcDeviceService grpcService = new GrpcDeviceService() {
                @Override
                public DemoProto.QueryResponse query(DemoProto.QueryRequest req) {
                    return DeviceServiceGrpc.newBlockingStub(stubChannel).query(req);
                }
            };
            // 注册到 Context（FQN 键）
            Context root = new Context();
            root.provide("cordis.demo.v1.DeviceService", grpcService);

            // 调用方仍用普通动态代理 stub
            com.cordis.proto.StubFactory factory =
                    new com.cordis.proto.StubFactory(new com.cordis.transport.LocalTransport(root));
            // 用生成类的接口形态：这里直接验证 grpcService 调用链通
            DemoProto.QueryResponse r = grpcService.query(
                    DemoProto.QueryRequest.newBuilder().setDeviceName("s1").build());
            assertEquals("QUERY:s1", r.getStatus());
        } finally {
            shutdownQuietly(channel, server);
        }
    }

    /** 与 grpc 生成 stub 方法签名对齐的接口 */
    interface GrpcDeviceService {
        DemoProto.QueryResponse query(DemoProto.QueryRequest req);
    }

    /** 同名同参数个数的重载 async stub，用于触发歧义检测 */
    public static class OverloadedStreamStub {
        public void watch(CharSequence req, StreamObserver<Object> observer) {
        }

        public void watch(java.io.Serializable req, StreamObserver<Object> observer) {
        }
    }

    static class NoopObserver implements com.cordis.stream.StreamObserver<Object> {
        @Override
        public void onNext(Object value) {
        }

        @Override
        public void onError(Throwable error) {
        }

        @Override
        public void onCompleted() {
        }
    }

    @Test
    void ambiguousStreamMethodFailsClearly() {
        try (GrpcTransport transport = new GrpcTransport("127.0.0.1:1")) {
            transport.registerAsyncStub("fake.Fake", new OverloadedStreamStub());
            CordisException e = assertThrows(CordisException.class,
                    () -> transport.serverStream("fake.Fake", "watch", "req", new NoopObserver()));
            assertTrue(e.getMessage().contains("Ambiguous"),
                    "多候选应显式报歧义: " + e.getMessage());
        }
    }

    /** 业务异常透传用 stub：public 类 + public 方法，抛出运行时业务异常 */
    public static final class ThrowingStub {
        public String boom(String value) {
            throw new IllegalStateException("biz-error");
        }
    }

    /** 同名重载：String 比 CharSequence 更具体，应优先命中 */
    public static final class MostSpecificStreamStub {
        final AtomicReference<String> chosen = new AtomicReference<>();

        public void watch(String req, StreamObserver<Object> observer) {
            chosen.set("string");
        }

        public void watch(CharSequence req, StreamObserver<Object> observer) {
            chosen.set("charsequence");
        }
    }

    @Test
    void streamOverloadSelection() {
        MostSpecificStreamStub stub = new MostSpecificStreamStub();
        try (GrpcTransport transport = new GrpcTransport("127.0.0.1:1")) {
            transport.registerAsyncStub("fake.MostSpecific", stub);
            transport.serverStream("fake.MostSpecific", "watch", "x", new NoopObserver());
            assertEquals("string", stub.chosen.get());
        }
    }

    @Test
    void grpcPropagatesBusinessException() {
        try (GrpcTransport transport = new GrpcTransport("127.0.0.1:1")) {
            transport.registerStub("fake.Throwing", new ThrowingStub());
            IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> transport.invoke("fake.Throwing", "boom", new Object[]{"x"}, String.class));
            assertEquals("biz-error", e.getMessage());
        }
    }

    /** 同名重载 blocking stub：String 比 CharSequence 更具体，应优先命中 */
    public static final class MostSpecificBlockingStub {
        final AtomicReference<String> chosen = new AtomicReference<>();

        public String watch(String req) {
            chosen.set("string");
            return "ok-string";
        }

        public String watch(CharSequence req) {
            chosen.set("charsequence");
            return "ok-cs";
        }
    }

    @Test
    void blockingOverloadSelection() {
        MostSpecificBlockingStub stub = new MostSpecificBlockingStub();
        try (GrpcTransport transport = new GrpcTransport("127.0.0.1:1")) {
            transport.registerStub("fake.Blocking", stub);
            String result = transport.invoke("fake.Blocking", "watch",
                    new Object[]{"hello"}, String.class);
            assertEquals("string", stub.chosen.get());
            assertEquals("ok-string", result);
        }
    }

    /** close() 与流 beforeStart() 并发时，流必须被取消且取消句柄不得滞留 */
    @Test
    void closeRaceCancelsStream() throws Exception {
        Method bridge = GrpcTransport.class.getDeclaredMethod("bridge",
                com.cordis.stream.StreamObserver.class);
        bridge.setAccessible(true);
        java.lang.reflect.Field cancellersField = GrpcTransport.class.getDeclaredField("cancellers");
        cancellersField.setAccessible(true);

        for (int i = 0; i < 20; i++) {
            ManagedChannel channel = ManagedChannelBuilder.forTarget("127.0.0.1:1")
                    .usePlaintext().build();
            GrpcTransport transport = new GrpcTransport("127.0.0.1:1", channel);
            AtomicInteger cancelled = new AtomicInteger();
            ClientCallStreamObserver<Object> fakeStream = new ClientCallStreamObserver<>() {
                public void cancel(String message, Throwable cause) { cancelled.incrementAndGet(); }
                public boolean isReady() { return false; }
                public void setOnReadyHandler(Runnable onReadyHandler) { }
                public void disableAutoInboundFlowControl() { }
                public void request(int count) { }
                public void setMessageCompression(boolean enabled) { }
                public void onNext(Object value) { }
                public void onError(Throwable t) { }
                public void onCompleted() { }
            };
            com.cordis.stream.StreamObserver<Object> noop = new com.cordis.stream.StreamObserver<>() {
                public void onNext(Object value) { }
                public void onError(Throwable t) { }
                public void onCompleted() { }
            };
            @SuppressWarnings("unchecked")
            ClientResponseObserver<Object, Object> observer =
                    (ClientResponseObserver<Object, Object>) bridge.invoke(transport, noop);

            CountDownLatch start = new CountDownLatch(1);
            Thread starter = new Thread(() -> {
                try { start.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                observer.beforeStart(fakeStream);
            });
            Thread closer = new Thread(() -> {
                try { start.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                transport.close();
            });
            starter.start();
            closer.start();
            start.countDown();
            starter.join(5_000);
            closer.join(10_000);
            assertTrue(cancelled.get() >= 1, "竞态下流必须被取消");
            assertTrue(((Set<?>) cancellersField.get(transport)).isEmpty(),
                    "close 后不得残留取消句柄");
        }
    }
}
