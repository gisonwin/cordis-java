package com.cordis;

import com.cordis.demo.proto.DemoProto;
import com.cordis.demo.proto.DeviceServiceGrpc;
import com.cordis.proto.BidiStreaming;
import com.cordis.proto.ClientStreaming;
import com.cordis.proto.ProtoService;
import com.cordis.proto.ServerStreaming;
import com.cordis.proto.StreamStub;
import com.cordis.stream.StreamObserver;
import com.cordis.transport.GrpcTransport;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** streaming gRPC 端到端（server / client / bidi 三种模式，经 StreamStub 透明调用）。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class StreamingGrpcTest {

    /** 与 proto 流契约一致的 Java 接口：调用方只认这个接口 */
    @ProtoService("cordis.demo.v1.DeviceService")
    interface TelemetryContract {
        @ServerStreaming
        void streamTelemetry(DemoProto.TelemetryRequest req, StreamObserver<DemoProto.TelemetryFrame> observer);

        @ClientStreaming
        StreamObserver<DemoProto.TelemetryFrame> collectTelemetry(
                StreamObserver<DemoProto.TelemetrySummary> observer);

        @BidiStreaming
        StreamObserver<DemoProto.TelemetryFrame> chatTelemetry(
                StreamObserver<DemoProto.TelemetryFrame> observer);
    }

    /** 收集型 observer：把收到的元素累积到 list，流结束/异常时放行 latch */
    static class Collecting<T> implements StreamObserver<T> {
        final List<T> values = new ArrayList<>();
        final CountDownLatch done = new CountDownLatch(1);
        volatile Throwable error;

        @Override
        public void onNext(T value) {
            values.add(value);
        }

        @Override
        public void onError(Throwable t) {
            error = t;
            done.countDown();
        }

        @Override
        public void onCompleted() {
            done.countDown();
        }

        void await() throws InterruptedException {
            assertTrue(done.await(15, TimeUnit.SECONDS));
        }
    }

    /** 真实 gRPC 服务端：实现三种流 RPC */
    static class StreamingServer extends DeviceServiceGrpc.DeviceServiceImplBase {
        @Override
        public void streamTelemetry(DemoProto.TelemetryRequest req,
                                    io.grpc.stub.StreamObserver<DemoProto.TelemetryFrame> obs) {
            for (int i = 1; i <= req.getFrames(); i++) {
                obs.onNext(DemoProto.TelemetryFrame.newBuilder()
                        .setDeviceName(req.getDeviceName()).setSeq(i).setValue("v" + i).build());
            }
            obs.onCompleted();
        }

        @Override
        public io.grpc.stub.StreamObserver<DemoProto.TelemetryFrame> collectTelemetry(
                io.grpc.stub.StreamObserver<DemoProto.TelemetrySummary> obs) {
            final int[] count = {0};
            return new io.grpc.stub.StreamObserver<DemoProto.TelemetryFrame>() {
                public void onNext(DemoProto.TelemetryFrame f) {
                    count[0]++;
                }

                public void onError(Throwable t) {
                    obs.onError(t);
                }

                public void onCompleted() {
                    obs.onNext(DemoProto.TelemetrySummary.newBuilder().setReceived(count[0]).build());
                    obs.onCompleted();
                }
            };
        }

        @Override
        public io.grpc.stub.StreamObserver<DemoProto.TelemetryFrame> chatTelemetry(
                io.grpc.stub.StreamObserver<DemoProto.TelemetryFrame> obs) {
            return new io.grpc.stub.StreamObserver<DemoProto.TelemetryFrame>() {
                public void onNext(DemoProto.TelemetryFrame f) {
                    obs.onNext(f); // 原样回显
                }

                public void onError(Throwable t) {
                    obs.onError(t);
                }

                public void onCompleted() {
                    obs.onCompleted();
                }
            };
        }
    }

    private static final String FQN = "cordis.demo.v1.DeviceService";

    @Test
    void streamStubRoutesAllThreeModes() throws Exception {
        Server server = null;
        ManagedChannel channel = null;
        try {
            server = ServerBuilder.forPort(0).addService(new StreamingServer()).build().start();
            channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.getPort())
                    .usePlaintext().build();
            try (GrpcTransport transport = new GrpcTransport("127.0.0.1:" + server.getPort(), channel)) {
                transport.registerAsyncStub(FQN, DeviceServiceGrpc.newStub(channel));
                TelemetryContract contract = new StreamStub(transport).stub(TelemetryContract.class);

                // 1) server streaming
                Collecting<DemoProto.TelemetryFrame> serverFrames = new Collecting<>();
                contract.streamTelemetry(
                        DemoProto.TelemetryRequest.newBuilder().setDeviceName("d1").setFrames(3).build(),
                        serverFrames);
                serverFrames.await();
                assertEquals(3, serverFrames.values.size());
                assertEquals(3, serverFrames.values.get(2).getSeq());

                // 2) client streaming
                Collecting<DemoProto.TelemetrySummary> summary = new Collecting<>();
                StreamObserver<DemoProto.TelemetryFrame> reqObserver = contract.collectTelemetry(summary);
                for (int i = 0; i < 4; i++) {
                    reqObserver.onNext(DemoProto.TelemetryFrame.newBuilder().setSeq(i).build());
                }
                reqObserver.onCompleted();
                summary.await();
                assertEquals(4, summary.values.get(0).getReceived());

                // 3) bidi streaming
                Collecting<DemoProto.TelemetryFrame> echoed = new Collecting<>();
                StreamObserver<DemoProto.TelemetryFrame> bidiReq = contract.chatTelemetry(echoed);
                bidiReq.onNext(DemoProto.TelemetryFrame.newBuilder().setSeq(10).build());
                bidiReq.onNext(DemoProto.TelemetryFrame.newBuilder().setSeq(11).build());
                bidiReq.onCompleted();
                echoed.await();
                assertEquals(List.of(10, 11),
                        echoed.values.stream().map(DemoProto.TelemetryFrame::getSeq).toList());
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
    void transportInvokesStreamModesDirectly() throws Exception {
        Server server = null;
        ManagedChannel channel = null;
        try {
            server = ServerBuilder.forPort(0).addService(new StreamingServer()).build().start();
            channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.getPort())
                    .usePlaintext().build();
            try (GrpcTransport transport = new GrpcTransport("127.0.0.1:" + server.getPort(), channel)) {
                transport.registerAsyncStub(FQN, DeviceServiceGrpc.newStub(channel));

                // server streaming 直调
                Collecting<DemoProto.TelemetryFrame> frames = new Collecting<>();
                transport.serverStream(FQN, "streamTelemetry",
                        DemoProto.TelemetryRequest.newBuilder().setDeviceName("d").setFrames(2).build(),
                        frames);
                frames.await();
                assertEquals(2, frames.values.size());

                // bidi 直调（别名映射）
                transport.alias("echo", "chatTelemetry");
                Collecting<DemoProto.TelemetryFrame> echoed = new Collecting<>();
                StreamObserver<DemoProto.TelemetryFrame> req = transport.bidiStream(FQN, "echo", echoed);
                req.onNext(DemoProto.TelemetryFrame.newBuilder().setSeq(7).build());
                req.onCompleted();
                echoed.await();
                assertEquals(7, echoed.values.get(0).getSeq());
            }
        } finally {
            shutdownQuietly(channel, server);
        }
    }

    @Test
    void missingAsyncStubFailsFast() {
        ManagedChannel channel = ManagedChannelBuilder.forAddress("127.0.0.1", 1).usePlaintext().build();
        try (GrpcTransport transport = new GrpcTransport("127.0.0.1:1", channel)) {
            Collecting<DemoProto.TelemetryFrame> frames = new Collecting<>();
            try {
                transport.serverStream(FQN, "streamTelemetry",
                        DemoProto.TelemetryRequest.getDefaultInstance(), frames);
                org.junit.jupiter.api.Assertions.fail("expected CordisException");
            } catch (com.cordis.exception.CordisException expected) {
                assertTrue(expected.getMessage().contains("async stub"));
            }
        }
    }
}
