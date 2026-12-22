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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * L3：高并发下的动态热插拔冲击（核心层）。
 *
 * <p>在 80% 稳态拐点并发下持续压测，周期性触发三类动态变更：
 * <ol>
 *   <li>{@code PluginResolver.unload + onAvailable}：级联撤销与 pending 激活；</li>
 *   <li>{@code CordisConfigLoader.load}：整链重建与旧代回收；</li>
 *   <li>{@code ConfigReloader.reloadNow}：指纹变化触发的新代 Context 原子切换。</li>
 * </ol>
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
        int loadThreads = Math.max(1, (int) Math.ceil(L2Steady.findKneeThreads(opt) * 0.8));
        System.out.println("  >> L3 热插拔负载并发 = " + loadThreads + " (80% 拐点)");

        reports.add(measureResolverUnload(opt, loadThreads));
        reports.add(measureConfigReloader(opt, loadThreads));
        reports.add(measureBurstHotSwap(opt, loadThreads));
        return reports;
    }

    /**
     * 场景 C3：毫秒级突发热插拔（对外发布级冲击）。
     * 每 50ms 触发一次 ConfigReloader 代际切换，压测期间持续满载，
     * 用 HdrHistogram 捕获毫秒级长尾尖刺分布。
     */
    private static L1Baseline.Report measureBurstHotSwap(BenchOptions opt, int threads) {
        String label = "L3 burst hot-swap (50ms interval)";
        try (Context root = new Context()) {
            Path dir = Files.createTempDirectory("cordis-bench-burst-");
            Path yml = dir.resolve("cordis.yml");
            Files.writeString(yml, Fixtures.simpleYaml("burst-0", 64), StandardCharsets.UTF_8);
            AtomicBoolean running = new AtomicBoolean(true);
            AtomicLong gen = new AtomicLong();
            List<SwapEvent> events = new ArrayList<>();
            Metrics.SecondSeries series = new Metrics.SecondSeries();
            try (ConfigReloader reloader = new ConfigReloader(root, yml, 10_000L)) {
                reloader.start();
                Thread burst = new Thread(() -> {
                    long sec = 0;
                    long lastSec = System.nanoTime();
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
                        events.add(new SwapEvent(sec, "burst-generation", (System.nanoTime() - t0) / 1e6, ok));
                        if (System.nanoTime() - lastSec >= 1_000_000_000L) {
                            sec++;
                            lastSec = System.nanoTime();
                        }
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
                        if (scope == null || scope.resolve("bench.chain.0") == null) {
                            throw new IllegalStateException("current generation unavailable");
                        }
                    }, series::add);
                    r.snapshot.print(label);
                    System.out.println("    burst swaps=" + events.size()
                            + " generations=" + reloader.generation()
                            + " hist=" + r.snapshot.histogramJson());
                    return new L1Baseline.Report(label, r.snapshot, seriesWithSwaps(series, events));
                } finally {
                    running.set(false);
                    try {
                        burst.join(3_000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    Files.deleteIfExists(yml);
                    Files.deleteIfExists(dir);
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("L3 burst hot-swap failed", e);
        }
    }

    /** 场景 C1：压测中反复 unload + onAvailable 级联撤销/激活。 */
    private static L1Baseline.Report measureResolverUnload(BenchOptions opt, int threads) {
        String label = "L3 resolver unload/onAvailable";
        try (Context root = new Context()) {
            PluginResolver resolver = new PluginResolver(root);
            Fixtures.chainPlugins(6, 64).forEach(resolver::register);
            resolver.resolve();
            LocalTransport local = new LocalTransport(root);
            String service = "bench.chain.5";
            AtomicBoolean running = new AtomicBoolean(true);
            AtomicLong swaps = new AtomicLong();
            AtomicReference<String> lastSwap = new AtomicReference<>("none");
            List<SwapEvent> events = new ArrayList<>();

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
                    events.add(new SwapEvent(sec++, type, ms, ok));
                    lastSwap.set(type);
                }
            }, "bench-swapper-unload");
            swapper.setDaemon(true);
            swapper.start();

            Metrics.SecondSeries series = new Metrics.SecondSeries();
            try {
                Harness.Result r = Harness.run(label, threads, opt.warmupSec, opt.measureSec,
                        () -> local.invoke(service, "echo", new Object[]{"x".repeat(64)}, String.class),
                        series::add);
                r.snapshot.print(label);
                System.out.println("    swaps=" + events.size() + " last=" + lastSwap.get());
                return new L1Baseline.Report(label, r.snapshot, seriesWithSwaps(series, events));
            } finally {
                running.set(false);
                try {
                    swapper.join(3_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                resolver.close();
            }
        }
    }

    /** 场景 C2：压测中写配置文件触发 ConfigReloader 代际切换。 */
    private static L1Baseline.Report measureConfigReloader(BenchOptions opt, int threads) {
        String label = "L3 ConfigReloader generation switch";
        try (Context root = new Context()) {
            Path dir = Files.createTempDirectory("cordis-bench-reload-");
            Path yml = dir.resolve("cordis.yml");
            Files.writeString(yml, Fixtures.simpleYaml("v0", 64), StandardCharsets.UTF_8);
            AtomicBoolean running = new AtomicBoolean(true);
            AtomicLong gen = new AtomicLong();
            List<SwapEvent> events = new ArrayList<>();

            try (ConfigReloader reloader = new ConfigReloader(root, yml)) {
                reloader.start();
                // 新代 Context 在 root 下派生，服务经 resolver 定位器对 root.resolve 可见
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
                                    Fixtures.simpleYaml("v" + gen.incrementAndGet(), 64),
                                    StandardCharsets.UTF_8);
                            ok = reloader.reloadNow();
                        } catch (Throwable t) {
                            ok = false;
                        }
                        double ms = (System.nanoTime() - t0) / 1e6;
                        events.add(new SwapEvent(sec++, "generation-switch", ms, ok));
                    }
                }, "bench-swapper-reload");
                swapper.setDaemon(true);
                swapper.start();
                Metrics.SecondSeries series = new Metrics.SecondSeries();
                try {
                    // 每代服务注册在新代 Context（root 的子作用域）中，需从当前代解析
                    Harness.Result r = Harness.run(label, threads, opt.warmupSec, opt.measureSec, () -> {
                        Context scope = reloader.currentScope();
                        if (scope == null || scope.resolve("bench.chain.0") == null) {
                            throw new IllegalStateException("current generation unavailable");
                        }
                    }, series::add);
                    r.snapshot.print(label);
                    System.out.println("    generations=" + reloader.generation()
                            + " switches=" + events.size());
                    return new L1Baseline.Report(label, r.snapshot, seriesWithSwaps(series, events));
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
            throw new IllegalStateException("L3 ConfigReloader scenario failed", e);
        }
    }

    /** 把秒级窗口序列与切换事件合并进同一 JSON（时间戳对齐）。 */
    private static String seriesWithSwaps(Metrics.SecondSeries series, List<SwapEvent> events) {
        String s = series.toJson();
        String e = events.stream().map(SwapEvent::toJson)
                .collect(java.util.stream.Collectors.joining(","));
        return "{\"seconds\":" + s + ",\"swaps\":[" + e + "]}";
    }
}
