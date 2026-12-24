package com.cordis.bench;

import com.cordis.demo.proto.DemoProto;
import com.cordis.demo.proto.DeviceServiceGrpc;
import com.cordis.transport.GrpcTransport;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.stub.StreamObserver;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * L1：零插件基线（Harness 侧）。
 *
 * <p>只包含 in-process {@link GrpcTransport} unary 场景；内核原语由 {@link JmhL1} 度量。</p>
 */
final class L1Baseline {

    private L1Baseline() {
    }

    static List<Report> run(int threads, int warmupSec, int measureSec) {
        List<Report> reports = new ArrayList<>();
        reports.add(grpcBaseline(threads, warmupSec, measureSec, "x".repeat(64)));
        return reports;
    }

    private static Report grpcBaseline(int threads, int warmupSec, int measureSec, String payload) {
        Server server = null;
        ManagedChannel channel = null;
        try {
            server = ServerBuilder.forPort(0)
                    .addService(new DeviceServiceGrpc.DeviceServiceImplBase() {
                        @Override
                        public void query(DemoProto.QueryRequest req,
                                          StreamObserver<DemoProto.QueryResponse> obs) {
                            obs.onNext(DemoProto.QueryResponse.newBuilder()
                                    .setStatus("ok:" + req.getDeviceName()).build());
                            obs.onCompleted();
                        }
                    }).build().start();
            channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.getPort())
                    .usePlaintext().build();
            try (GrpcTransport transport = new GrpcTransport("127.0.0.1:" + server.getPort(), channel)) {
                transport.registerStub("cordis.demo.v1.DeviceService",
                        DeviceServiceGrpc.newBlockingStub(channel));
                DemoProto.QueryRequest req = DemoProto.QueryRequest.newBuilder()
                        .setDeviceName(payload).build();
                String label = "L1 grpc unary query(64B)";
                Harness.Result r = Harness.run(label, threads, warmupSec, measureSec, () ->
                        Fixtures.blackhole(transport.invoke("cordis.demo.v1.DeviceService", "query",
                                new Object[]{req}, DemoProto.QueryResponse.class)));
                r.snapshot.print(label);
                return new Report(label, r.snapshot, null);
            }
        } catch (Exception e) {
            throw new IllegalStateException("L1 grpc baseline failed", e);
        } finally {
            if (channel != null) {
                channel.shutdownNow();
            }
            if (server != null) {
                server.shutdown();
                try {
                    if (!server.awaitTermination(5, TimeUnit.SECONDS)) {
                        server.shutdownNow();
                    }
                } catch (InterruptedException e) {
                    server.shutdownNow();
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    record Report(String label, Metrics.Snapshot snapshot, String seriesJson) {
        String toJson() {
            return "{\"label\":\"" + label + "\",\"metrics\":" + snapshot.toJson()
                    + ",\"series\":" + (seriesJson == null ? "[]" : seriesJson) + "}";
        }
    }
}
