package com.cordis.bench;

import com.cordis.Context;
import com.cordis.config.ConfigReloader;
import com.cordis.config.CordisConfigLoader;
import com.cordis.demo.proto.DemoProto;
import com.cordis.demo.proto.DeviceServiceGrpc;
import com.cordis.transport.GrpcTransport;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 真实跨进程网络压测视角（对外发布级补充）。
 *
 * <p>被测 Java 侧通过 {@link GrpcTransport} 连到独立进程的 gRPC 后端（TCP 回环/跨机），
 * 同时周期性触发 ConfigReloader 代际切换，量化真实网络栈下的吞吐与热插拔抖动。</p>
 */
final class GrpcRemoteView {

    private GrpcRemoteView() {
    }

    /** @param backendTarget host:port（独立进程 gRPC 后端） */
    static List<L1Baseline.Report> run(BenchOptions opt, String backendTarget) {
        CordisConfigLoader.allowPackages("com.cordis.bench");
        List<L1Baseline.Report> reports = new ArrayList<>();
        ManagedChannel channel = ManagedChannelBuilder.forTarget(backendTarget)
                .usePlaintext().build();
        try (Context root = new Context();
             GrpcTransport transport = new GrpcTransport(backendTarget, channel)) {
            transport.registerStub("cordis.demo.v1.DeviceService",
                    DeviceServiceGrpc.newBlockingStub(channel));

            // 稳态跨进程 gRPC 吞吐
            DemoProto.QueryRequest req = DemoProto.QueryRequest.newBuilder()
                    .setDeviceName("dev-1").build();
            String steadyLabel = "REMOTE grpc unary steady (cross-process)";
            Harness.Result steady = Harness.run(steadyLabel, opt.threads, opt.warmupSec, opt.measureSec,
                    () -> transport.invoke("cordis.demo.v1.DeviceService", "query",
                            new Object[]{req}, DemoProto.QueryResponse.class));
            steady.snapshot.print(steadyLabel);
            reports.add(new L1Baseline.Report(steadyLabel, steady.snapshot, null));

            // 叠加 ConfigReloader 热插拔的跨进程抖动
            Path dir = Files.createTempDirectory("cordis-bench-remote-");
            Path yml = dir.resolve("cordis.yml");
            Files.writeString(yml, Fixtures.simpleYaml("r0", 64), StandardCharsets.UTF_8);
            AtomicBoolean running = new AtomicBoolean(true);
            AtomicLong gen = new AtomicLong();
            List<String> swaps = new ArrayList<>();
            Metrics.SecondSeries series = new Metrics.SecondSeries();
            try (ConfigReloader reloader = new ConfigReloader(root, yml, 10_000L)) {
                reloader.start();
                Thread swapper = new Thread(() -> {
                    long sec = 0;
                    while (running.get()) {
                        try {
                            Thread.sleep(1000);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                        long t0 = System.nanoTime();
                        boolean ok = true;
                        try {
                            Files.writeString(yml,
                                    Fixtures.simpleYaml("r" + gen.incrementAndGet(), 64),
                                    StandardCharsets.UTF_8);
                            ok = reloader.reloadNow();
                        } catch (Throwable t) {
                            ok = false;
                        }
                        swaps.add(String.format(java.util.Locale.ROOT,
                                "{\"sec\":%d,\"type\":\"remote-generation\",\"durationMs\":%.3f,\"ok\":%s}",
                                sec++, (System.nanoTime() - t0) / 1e6, ok));
                    }
                }, "bench-remote-swapper");
                swapper.setDaemon(true);
                swapper.start();
                try {
                    String label = "REMOTE grpc unary + hot-swap";
                    Harness.Result r = Harness.run(label, opt.threads, opt.warmupSec, opt.measureSec, () -> {
                        DemoProto.QueryResponse resp = transport.invoke("cordis.demo.v1.DeviceService",
                                "query", new Object[]{req}, DemoProto.QueryResponse.class);
                        if (!resp.getStatus().startsWith("ok:")) {
                            throw new IllegalStateException("unexpected response");
                        }
                    }, series::add);
                    r.snapshot.print(label);
                    reports.add(new L1Baseline.Report(label, r.snapshot,
                            "{\"seconds\":" + series.toJson() + ",\"swaps\":[" + String.join(",", swaps) + "]}"));
                } finally {
                    running.set(false);
                    try {
                        swapper.join(3_000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    Files.deleteIfExists(yml);
                    Files.deleteIfExists(dir);
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("remote gRPC view failed", e);
        } finally {
            channel.shutdownNow();
        }
        return reports;
    }
}
