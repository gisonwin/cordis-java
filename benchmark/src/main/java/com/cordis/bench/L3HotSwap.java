package com.cordis.bench;

import com.cordis.Context;
import com.cordis.PluginResolver;
import com.cordis.config.ConfigReloader;
import com.cordis.config.CordisConfigLoader;
import com.cordis.transport.LocalTransport;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * L3：高并发下的动态热插拔冲击（核心层）。
 *
 * <p>在 80% 稳态拐点并发下持续压测，周期性触发动态变更：
 * <ol>
 *   <li>{@code PluginResolver.unload + onAvailable}：级联撤销与 pending 激活（稳态 1s / 突发 50ms）；</li>
 *   <li>{@code ConfigReloader.reloadNow}：指纹变化触发的新代 Context 原子切换（稳态 1s / 突发 50ms）。</li>
 * </ol>
 * 切换线程在预热结束后才启动，切换事件的时间与秒级采样窗口对应；
 * 采集秒级窗口 QPS、P99/P999 尖刺、请求失败率与切换耗时。</p>
 */
final class L3HotSwap {

    private record SwapEvent(long sec, String type, double durationMs, boolean ok) {
        String toJson() {
            return String.format(java.util.Locale.ROOT,
                    "{\"sec\":%d,\"type\":\"%s\",\"durationMs\":%.3f,\"ok\":%s}",
                    sec, type, durationMs, ok);
        }
    }

    private L3HotSwap() {
    }

    static List<L1Baseline.Report> run(BenchOptions opt) {
        List<L1Baseline.Report> reports = new ArrayList<>();
        CordisConfigLoader.allowPackages("com.cordis.bench");
        // 负载按拐点估算，最小并发 4
        int loadThreads = Math.max(4, (int) Math.ceil(L2Steady.findKneeThreads(opt) * 0.8));
        System.out.println("  >> L3 热插拔负载并发 = " + loadThreads + " (按拐点估算，下限 4)");

        reports.add(measureResolver(opt, loadThreads, 1000L, "L3 resolver unload/onAvailable"));
        reports.add(measureResolver(opt, loadThreads, 50L, "L3 resolver burst hot-swap (50ms interval)"));
        reports.add(measureConfigReloader(opt, loadThreads));
        reports.add(measureBurstHotSwap(opt, loadThreads));
        return reports;
    }

    /** 压测中周期性 unload + onAvailable 级联撤销/激活；intervalMs 控制稳态或毫秒级突发。 */
    private static L1Baseline.Report measureResolver(BenchOptions opt, int threads,
                                                     long intervalMs, String label) {
        try (Context root = new Context()) {
            PluginResolver resolver = new PluginResolver(root);
            Fixtures.chainPlugins(6, 64).forEach(resolver::register);
            resolver.resolve();
            LocalTransport local = new LocalTransport(root);
            String service = "bench.chain.5";
            String payload = "x".repeat(64);
            AtomicBoolean running = new AtomicBoolean(true);
            AtomicLong swaps = new AtomicLong();
            List<SwapEvent> events = new java.util.concurrent.CopyOnWriteArrayList<>();
            CountDownLatch swapStart = new CountDownLatch(1);
            AtomicLong startNs = new AtomicLong();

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
                        Thread.sleep(intervalMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    if (!running.get()) {
                        break;
                    }
                    long t0 = System.nanoTime();
                    boolean ok = true;
                    String type = (swaps.getAndIncrement() & 1) == 0 ? "unload+onAvailable" : "re-resolve";
                    try {
                        if (type.equals("unload+onAvailable")) {
                            resolver.unload("chain-5");
                            // 重新注册并激活
                            resolver.register(Fixtures.chainPlugins(6, 64).get(5));
                            resolver.onAvailable("bench.chain.4");
                        } else {
                            resolver.resolve();
                        }
                    } catch (Throwable t) {
                        ok = false;
                    }
                    double ms = (System.nanoTime() - t0) / 1e6;
                    long sec = (System.nanoTime() - startNs.get()) / 1_000_000_000L;
                    events.add(new SwapEvent(sec, type, ms, ok));
                }
            }, "bench-swapper-unload");
            swapper.setDaemon(true);
            swapper.start();

            Metrics.SecondSeries series = new Metrics.SecondSeries();
            try {
                Harness.Result r = Harness.run(label, threads, opt.warmupSec, opt.measureSec,
                        () -> Fixtures.blackhole(
                                local.invoke(service, "echo", new Object[]{payload}, String.class)),
                        series::add, swapStart::countDown);
                r.snapshot.print(label);
                stopSwapper(swapper, running);
                System.out.println("    swaps=" + events.size());
                return new L1Baseline.Report(label, r.snapshot, seriesWithSwaps(series, events));
            } finally {
                stopSwapper(swapper, running);
                resolver.close();
            }
        }
    }

    /** 毫秒级突发热插拔：每 50ms 触发一次 ConfigReloader 代际切换，捕获毫秒级长尾尖刺分布。 */
    private static L1Baseline.Report measureBurstHotSwap(BenchOptions opt, int threads) {
        String label = "L3 burst hot-swap (50ms interval)";
        String payload = "x".repeat(64);
        try (Context root = new Context()) {
            Path dir = Files.createTempDirectory("cordis-bench-burst-");
            Path yml = dir.resolve("cordis.yml");
            Files.writeString(yml, Fixtures.simpleYaml("burst-0", 64), StandardCharsets.UTF_8);
            AtomicBoolean running = new AtomicBoolean(true);
            AtomicLong gen = new AtomicLong();
            AtomicLong startNs = new AtomicLong();
            List<SwapEvent> events = new java.util.concurrent.CopyOnWriteArrayList<>();
            Metrics.SecondSeries series = new Metrics.SecondSeries();
            CountDownLatch swapStart = new CountDownLatch(1);
            try (ConfigReloader reloader = new ConfigReloader(root, yml, 10_000L)) {
                reloader.start();
                Thread burst = new Thread(() -> {
                    try {
                        swapStart.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    startNs.set(System.nanoTime());
                    while (running.get()) {
                        long t0 = System.nanoTime();
                        boolean ok = true;
                        try {
                            Files.writeString(yml,
                                    Fixtures.simpleYaml("burst-" + gen.incrementAndGet(), 64),
                                    StandardCharsets.UTF_8);
                            ok = reloader.reloadNow();
                        } catch (Throwable t) {
                            ok = false;
                        }
                        long sec = (System.nanoTime() - startNs.get()) / 1_000_000_000L;
                        events.add(new SwapEvent(sec, "burst-generation", (System.nanoTime() - t0) / 1e6, ok));
                        try {
                            Thread.sleep(50);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }, "bench-burst-swapper");
                burst.setDaemon(true);
                burst.start();
                try {
                    Harness.Result r = Harness.run(label, threads, opt.warmupSec, opt.measureSec, () -> {
                        Context scope = reloader.currentScope();
                        if (scope == null) {
                            throw new IllegalStateException("current generation unavailable");
                        }
                        Object impl = scope.resolve("bench.chain.0");
                        if (impl == null) {
                            throw new IllegalStateException("current generation unavailable");
                        }
                        Fixtures.blackhole(((Fixtures.EchoService) impl).echo(payload));
                    }, series::add, swapStart::countDown);
                    r.snapshot.print(label);
                    stopSwapper(burst, running);
                    System.out.println("    burst swaps=" + events.size()
                            + " generations=" + reloader.generation()
                            + " hist=" + r.snapshot.histogramJson());
                    return new L1Baseline.Report(label, r.snapshot, seriesWithSwaps(series, events));
                } finally {
                    stopSwapper(burst, running);
                    Files.deleteIfExists(yml);
                    Files.deleteIfExists(dir);
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("L3 burst hot-swap failed", e);
        }
    }

    /** 场景 C2：压测中写配置文件触发 ConfigReloader 代际切换。 */
    private static L1Baseline.Report measureConfigReloader(BenchOptions opt, int threads) {
        String label = "L3 ConfigReloader generation switch";
        String payload = "x".repeat(64);
        try (Context root = new Context()) {
            Path dir = Files.createTempDirectory("cordis-bench-reload-");
            Path yml = dir.resolve("cordis.yml");
            Files.writeString(yml, Fixtures.simpleYaml("v0", 64), StandardCharsets.UTF_8);
            AtomicBoolean running = new AtomicBoolean(true);
            AtomicLong gen = new AtomicLong();
            AtomicLong startNs = new AtomicLong();
            List<SwapEvent> events = new java.util.concurrent.CopyOnWriteArrayList<>();
            CountDownLatch swapStart = new CountDownLatch(1);

            try (ConfigReloader reloader = new ConfigReloader(root, yml)) {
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
                                    Fixtures.simpleYaml("v" + gen.incrementAndGet(), 64),
                                    StandardCharsets.UTF_8);
                            ok = reloader.reloadNow();
                        } catch (Throwable t) {
                            ok = false;
                        }
                        double ms = (System.nanoTime() - t0) / 1e6;
                        long sec = (System.nanoTime() - startNs.get()) / 1_000_000_000L;
                        events.add(new SwapEvent(sec, "generation-switch", ms, ok));
                    }
                }, "bench-swapper-reload");
                swapper.setDaemon(true);
                swapper.start();
                Metrics.SecondSeries series = new Metrics.SecondSeries();
                try {
                    // 每代服务注册在新代 Context（root 的子作用域）中，需从当前代解析
                    Harness.Result r = Harness.run(label, threads, opt.warmupSec, opt.measureSec, () -> {
                        Context scope = reloader.currentScope();
                        if (scope == null) {
                            throw new IllegalStateException("current generation unavailable");
                        }
                        Object impl = scope.resolve("bench.chain.0");
                        if (impl == null) {
                            throw new IllegalStateException("current generation unavailable");
                        }
                        Fixtures.blackhole(((Fixtures.EchoService) impl).echo(payload));
                    }, series::add, swapStart::countDown);
                    r.snapshot.print(label);
                    stopSwapper(swapper, running);
                    System.out.println("    generations=" + reloader.generation()
                            + " switches=" + events.size());
                    return new L1Baseline.Report(label, r.snapshot, seriesWithSwaps(series, events));
                } finally {
                    stopSwapper(swapper, running);
                    Files.deleteIfExists(yml);
                    Files.deleteIfExists(dir);
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("L3 ConfigReloader scenario failed", e);
        }
    }

    /** 停止切换线程并等待其退出；超时返回 false（事件列表为写时复制，读侧仍安全）。 */
    private static boolean stopSwapper(Thread swapper, AtomicBoolean running) {
        running.set(false);
        if (!swapper.isAlive()) {
            return true;
        }
        swapper.interrupt();
        try {
            swapper.join(3_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        if (swapper.isAlive()) {
            System.err.println("  [WARN] 切换线程 " + swapper.getName() + " 未在 3s 内退出");
            return false;
        }
        return true;
    }

    /** 把秒级窗口序列与切换事件合并进同一 JSON（用秒序号对应）。 */
    private static String seriesWithSwaps(Metrics.SecondSeries series, List<SwapEvent> events) {
        String s = series.toJson();
        String e = events.stream().map(SwapEvent::toJson)
                .collect(java.util.stream.Collectors.joining(","));
        return "{\"seconds\":" + s + ",\"swaps\":[" + e + "]}";
    }
}
