package com.cordis.bench;

import com.cordis.Context;
import com.cordis.demo.proto.DemoProto;
import com.cordis.demo.proto.DeviceServiceGrpc;
import com.cordis.effect.Effect;
import com.cordis.proto.StubFactory;
import com.cordis.transport.GrpcTransport;
import com.cordis.transport.LocalTransport;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.stub.StreamObserver;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * L1：零插件裸内核基线。
 *
 * <p>不加载任何插件，只测 Context 原语、Effect、事件分发与 FQN stub 调用的基础开销，
 * 作为 L2-L4 的对照基线（净成本 = 实测 − 基线）。</p>
 */
final class L1Baseline {

    private L1Baseline() {
    }

    static List<Report> run(int threads, int warmupSec, int measureSec) {
        List<Report> reports = new ArrayList<>();
        try (Context root = new Context()) {
            root.provide(Fixtures.FQN, new Fixtures.EchoServiceImpl(64));
            LocalTransport local = new LocalTransport(root);
            Fixtures.EchoService stub = new StubFactory(local).stub(Fixtures.EchoService.class);
            String payload = "x".repeat(64);
            AtomicLong seq = new AtomicLong();

            // 1) 服务解析（无锁读）
            reports.add(capture("L1 resolve", threads, warmupSec, measureSec,
                    () -> root.resolve(Fixtures.FQN)));

            // 2) 事件发射 + 监听（无 handler）
            reports.add(capture("L1 emit(no handler)", threads, warmupSec, measureSec,
                    () -> root.emit("noop", payload)));

            // 3) Effect 压栈与撤销（直接操作 EffectStack，避免无界增长）
            reports.add(capture("L1 effect push+remove", threads, warmupSec, measureSec, () -> {
                Effect e = root.effects().push("l1", "noop", () -> { });
                root.effects().remove(e);
            }));

            // 4) 子 Context 派生与回收
            reports.add(capture("L1 derive+dispose", threads, warmupSec, measureSec, () -> {
                Context child = root.derive("tmp-" + seq.incrementAndGet());
                child.dispose();
            }));

            // 5) LocalTransport + StubFactory 动态代理 + 反射调用
            reports.add(capture("L1 local stub echo(64B)", threads, warmupSec, measureSec,
                    () -> Fixtures.blackhole(stub.echo(payload))));

            // 6) 事件分发 serial（1 handler）
            root.onReduce("reduce", p -> p);
            reports.add(capture("L1 dispatchSerial(1)", threads, warmupSec, measureSec,
                    () -> root.dispatchSerial("reduce", payload)));

            // 7) GrpcTransport in-process unary（契约层 + 网络栈下限）
            reports.add(grpcBaseline(threads, warmupSec, measureSec, payload));
        }
        return reports;
    }

    private static Report capture(String label, int threads, int warmupSec, int measureSec,
                                  Harness.Operation op) {
        Harness.Result r = Harness.run(label, threads, warmupSec, measureSec, op);
        r.snapshot.print(label);
        return new Report(label, r.snapshot, null);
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
                        .setDeviceName("dev-1").build();
                String label = "L1 grpc unary query(64B)";
                Harness.Result r = Harness.run(label, threads, warmupSec, measureSec, () ->
                        transport.invoke("cordis.demo.v1.DeviceService", "query",
                                new Object[]{req}, DemoProto.QueryResponse.class));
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
                server.shutdownNow();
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
