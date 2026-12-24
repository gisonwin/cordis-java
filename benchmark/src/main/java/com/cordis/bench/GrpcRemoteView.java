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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 跨进程 gRPC 压测视角。
 *
 * <p>被测 Java 侧通过 {@link GrpcTransport} 连到独立进程的 gRPC 后端（TCP 回环/跨机），
 * 同时周期性触发 ConfigReloader 代际切换，量化真实网络栈下的吞吐与热插拔抖动。
 * 稳态测量前先预热 2 秒。</p>
 */
final class GrpcRemoteView {

    private GrpcRemoteView() {
    }

    /** @param backendTarget host:port（独立进程 gRPC 后端） */
    static List<L1Baseline.Report> run(BenchOptions opt, String backendTarget) {
        CordisConfigLoader.allowPackages("com.cordis.bench");
        List<L1Baseline.Report> reports = new ArrayList<>();
        int warmupSec = Math.max(opt.warmupSec, 2);
        int measureSec = Math.max(opt.measureSec, 5);
        ManagedChannel channel = ManagedChannelBuilder.forTarget(backendTarget)
                .usePlaintext().build();
        try (Context root = new Context();
             GrpcTransport transport = new GrpcTransport(backendTarget, channel)) {
            transport.registerStub("cordis.demo.v1.DeviceService",
                    DeviceServiceGrpc.newBlockingStub(channel));
            DemoProto.QueryRequest req = DemoProto.QueryRequest.newBuilder()
                    .setDeviceName("dev-1").build();

            // 固定 2s 预热：完成类加载、JIT 与 HTTP/2 连接建立，再进入稳态测量
            prewarm(transport, req, 2_000L);

            // 稳态跨进程 gRPC 吞吐
            String steadyLabel = "REMOTE grpc unary steady (cross-process)";
            Harness.Result steady = Harness.run(steadyLabel, opt.threads, warmupSec, measureSec,
                    () -> Fixtures.blackhole(transport.invoke("cordis.demo.v1.DeviceService", "query",
                            new Object[]{req}, DemoProto.QueryResponse.class)));
            steady.snapshot.print(steadyLabel);
            reports.add(new L1Baseline.Report(steadyLabel, steady.snapshot, null));

            // 叠加 ConfigReloader 热插拔的跨进程抖动
            Path dir = Files.createTempDirectory("cordis-bench-remote-");
            Path yml = dir.resolve("cordis.yml");
            Files.writeString(yml, Fixtures.simpleYaml("r0", 64), StandardCharsets.UTF_8);
            AtomicBoolean running = new AtomicBoolean(true);
            AtomicLong gen = new AtomicLong();
            AtomicLong startNs = new AtomicLong();
            List<String> swaps = new java.util.concurrent.CopyOnWriteArrayList<>();
            Metrics.SecondSeries series = new Metrics.SecondSeries();
            CountDownLatch swapStart = new CountDownLatch(1);
            try (ConfigReloader reloader = new ConfigReloader(root, yml, 10_000L)) {
                reloader.start();
                Thread swapper = new Thread(() -> {
                    try {
                        swapStart.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    startNs.set(System.nanoTime());
                    while (running.get()) {
                        try {
                            Thread.sleep(1000);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                        if (!running.get()) {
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
                        long sec = (System.nanoTime() - startNs.get()) / 1_000_000_000L;
                        swaps.add(String.format(java.util.Locale.ROOT,
                                "{\"sec\":%d,\"type\":\"remote-generation\",\"durationMs\":%.3f,\"ok\":%s}",
                                sec, (System.nanoTime() - t0) / 1e6, ok));
                    }
                }, "bench-remote-swapper");
                swapper.setDaemon(true);
                swapper.start();
                try {
                    String label = "REMOTE grpc unary + hot-swap";
                    Harness.Result r = Harness.run(label, opt.threads, warmupSec, measureSec, () -> {
                        DemoProto.QueryResponse resp = transport.invoke("cordis.demo.v1.DeviceService",
                                "query", new Object[]{req}, DemoProto.QueryResponse.class);
                        if (!resp.getStatus().startsWith("ok:")) {
                            throw new IllegalStateException("unexpected response");
                        }
                        Fixtures.blackhole(resp);
                    }, series::add, swapStart::countDown);
                    r.snapshot.print(label);
                    stopSwapper(swapper, running);
                    reports.add(new L1Baseline.Report(label, r.snapshot,
                            "{\"seconds\":" + series.toJson() + ",\"swaps\":[" + String.join(",", swaps) + "]}"));
                } finally {
                    stopSwapper(swapper, running);
                }
            } finally {
                // try-with-resources 先关闭 ConfigReloader，再清理临时配置目录
                Files.deleteIfExists(yml);
                Files.deleteIfExists(dir);
            }
        } catch (Exception e) {
            throw new IllegalStateException("remote gRPC view failed", e);
        } finally {
            channel.shutdownNow();
        }
        return reports;
    }

    private static void stopSwapper(Thread swapper, AtomicBoolean running) {
        running.set(false);
        if (!swapper.isAlive()) {
            return;
        }
        swapper.interrupt();
        try {
            swapper.join(3_000);
            if (swapper.isAlive()) {
                System.err.println("  [WARN] 切换线程 " + swapper.getName() + " 未在 3s 内退出");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void prewarm(GrpcTransport transport, DemoProto.QueryRequest req, long millis) {
        long deadline = System.nanoTime() + millis * 1_000_000L;
        while (System.nanoTime() < deadline) {
            try {
                transport.invoke("cordis.demo.v1.DeviceService", "query",
                        new Object[]{req}, DemoProto.QueryResponse.class);
            } catch (Throwable ignored) {
                // 预热阶段忽略错误，测量阶段再计入
            }
        }
    }
}
