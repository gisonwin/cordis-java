package com.cordis.bench;

import com.cordis.Context;
import com.cordis.PluginResolver;
import com.cordis.config.ConfigReloader;
import com.cordis.config.CordisConfigLoader;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * L4：长稳与高频插拔疲劳测试。
 *
 * <p>反复执行插件卸载/重载、ConfigReloader 代际切换，以及坏配置失败回退与恢复，
 * 核查资源回收是否回到基线，并验证异常路径不破坏旧代可用性：
 * <ul>
 *   <li>{@code Context.children()} / {@code EffectStack.size()}；</li>
 *   <li>根 Context 的 {@code serviceListeners} / {@code serviceLocators}（反射读取，仅诊断）；</li>
 *   <li>{@code cordis-*} 存活线程、FD、GC 后存活堆与 Metaspace；</li>
 *   <li>夹具 {@code ACTIVE_SERVICES} 计数归零。</li>
 * </ul>
 * 资源回收和失败回退的问题收集到 {@link #violations()}，由入口写入报告并返回非零退出码。</p>
 */
final class L4Fatigue {

    private static final String BAD_YAML = "plugins:\n"
            + "  broken:\n"
            + "    className: com.cordis.bench.NoSuchPlugin\n"
            + "    provides: [broken]\n";

    private static final List<String> VIOLATIONS = new CopyOnWriteArrayList<>();

    private L4Fatigue() {
    }

    static List<String> violations() {
        return List.copyOf(VIOLATIONS);
    }

    /** 取出并清空当前违规快照。 */
    static List<String> takeViolations() {
        List<String> copy = List.copyOf(VIOLATIONS);
        VIOLATIONS.clear();
        return copy;
    }

    static List<L1Baseline.Report> run(BenchOptions opt) {
        List<L1Baseline.Report> reports = new ArrayList<>();
        CordisConfigLoader.allowPackages("com.cordis.bench");
        try {
            reports.add(resolverCycles(opt));
            reports.add(reloaderCycles(opt));
            reports.add(failureFallbackCycles(opt));
        } catch (Exception e) {
            VIOLATIONS.add("L4 执行失败: " + e);
            throw new IllegalStateException("L4 fatigue failed", e);
        }
        return reports;
    }

    private static L1Baseline.Report resolverCycles(BenchOptions opt) throws Exception {
        String label = "L4 resolver unload/reload x" + opt.cycles;
        try (Context root = new Context()) {
            Metrics metrics = new Metrics();
            ResourceBaseline before = ResourceBaseline.capture(root);
            long start = System.nanoTime();
            List<String> cycleRows = new ArrayList<>();
            for (int i = 0; i < opt.cycles; i++) {
                long t0 = System.nanoTime();
                PluginResolver resolver = new PluginResolver(root);
                Fixtures.chainPlugins(6, 64).forEach(resolver::register);
                resolver.resolve();
                Object svc = root.resolve("bench.chain.5");
                if (svc == null) {
                    throw new AssertionError("service missing at cycle " + i);
                }
                // 通过 root.unload 撤销父栈 plugin effect（undo 释放子 Context），而非直接 dispose child
                for (int p = 0; p < 6; p++) {
                    root.unload("chain-" + p);
                }
                resolver.close();
                long ns = System.nanoTime() - t0;
                metrics.record(ns, true);
                cycleRows.add(String.format(java.util.Locale.ROOT,
                        "{\"cycle\":%d,\"durationMs\":%.4f,\"children\":%d,\"effects\":%d,\"listeners\":%d,\"cordisThreads\":%d,\"fd\":%d,\"metaspaceMb\":%d}",
                        i, ns / 1e6, root.children().size(), root.effects().size(),
                        ResourceBaseline.collectionSize(root, "serviceListeners"),
                        Metrics.countCordisThreads(), Metrics.fdCountStatic(),
                        Metrics.metaspaceUsedMbStatic()));
            }
            double elapsed = (System.nanoTime() - start) / 1e9;
            ResourceBaseline after = ResourceBaseline.capture(root);
            ResourceBaseline.check(label, before, after);
            Metrics.Snapshot snap = metrics.snapshot();
            System.out.printf(java.util.Locale.ROOT,
                    "  %-44s cycles=%d elapsed=%.2fs avg=%.3fms%n",
                    label, opt.cycles, elapsed, snap.meanMs());
            return new L1Baseline.Report(label, snap, "{\"cycles\":[" + String.join(",", cycleRows) + "]}");
        }
    }

    private static L1Baseline.Report reloaderCycles(BenchOptions opt) throws Exception {
        String label = "L4 ConfigReloader generation x" + opt.cycles;
        Path dir = Files.createTempDirectory("cordis-bench-fatigue-");
        Path yml = dir.resolve("cordis.yml");
        Files.writeString(yml, Fixtures.simpleYaml("v0", 64), StandardCharsets.UTF_8);
        try (Context root = new Context();
             ConfigReloader reloader = new ConfigReloader(root, yml, 50_000L)) {
            Metrics metrics = new Metrics();
            reloader.start();
            // 基线取「首代已激活」状态：热重载始终保有 1 个活跃代，不应误判为泄漏
            ResourceBaseline before = ResourceBaseline.capture(root);
            List<String> cycleRows = new ArrayList<>();
            for (int i = 0; i < opt.cycles; i++) {
                long t0 = System.nanoTime();
                Files.writeString(yml, Fixtures.simpleYaml("v" + (i + 1), 64), StandardCharsets.UTF_8);
                boolean ok = reloader.reloadNow();
                long ns = System.nanoTime() - t0;
                metrics.record(ns, ok);
                if (!ok) {
                    throw new AssertionError("reload failed at cycle " + i + ": " + reloader.lastError());
                }
                cycleRows.add(String.format(java.util.Locale.ROOT,
                        "{\"cycle\":%d,\"durationMs\":%.4f,\"children\":%d,\"effects\":%d,\"listeners\":%d,\"cordisThreads\":%d,\"fd\":%d,\"metaspaceMb\":%d}",
                        i, ns / 1e6, root.children().size(), root.effects().size(),
                        ResourceBaseline.collectionSize(root, "serviceListeners"),
                        Metrics.countCordisThreads(), Metrics.fdCountStatic(),
                        Metrics.metaspaceUsedMbStatic()));
            }
            ResourceBaseline after = ResourceBaseline.capture(root);
            ResourceBaseline.check(label, before, after);
            Metrics.Snapshot snap = metrics.snapshot();
            System.out.printf(java.util.Locale.ROOT,
                    "  %-44s generations=%d avg=%.3fms%n",
                    label, reloader.generation(), snap.meanMs());
            return new L1Baseline.Report(label, snap, "{\"cycles\":[" + String.join(",", cycleRows) + "]}");
        } finally {
            Files.deleteIfExists(yml);
            Files.deleteIfExists(dir);
        }
    }

    /** 坏配置失败回退与恢复：重载失败时旧代必须继续可用，修复配置后必须能切到新代。 */
    private static L1Baseline.Report failureFallbackCycles(BenchOptions opt) throws Exception {
        String label = "L4 ConfigReloader failure fallback x" + opt.cycles;
        Path dir = Files.createTempDirectory("cordis-bench-fallback-");
        Path yml = dir.resolve("cordis.yml");
        Files.writeString(yml, Fixtures.simpleYaml("v0", 64), StandardCharsets.UTF_8);
        try (Context root = new Context();
             ConfigReloader reloader = new ConfigReloader(root, yml, 50_000L)) {
            Metrics metrics = new Metrics();
            reloader.start();
            ResourceBaseline before = ResourceBaseline.capture(root);
            List<String> cycleRows = new ArrayList<>();
            for (int i = 0; i < opt.cycles; i++) {
                long t0 = System.nanoTime();
                long genBefore = reloader.generation();
                Files.writeString(yml, BAD_YAML, StandardCharsets.UTF_8);
                boolean badAccepted = reloader.reloadNow();
                Context afterBad = reloader.currentScope();
                boolean fallbackOk = !badAccepted && reloader.lastError() != null
                        && reloader.generation() == genBefore
                        && afterBad != null && afterBad.resolve("bench.chain.0") != null;
                Files.writeString(yml, Fixtures.simpleYaml("fb-" + (i + 1), 64), StandardCharsets.UTF_8);
                boolean recovered = reloader.reloadNow();
                Context afterGood = reloader.currentScope();
                boolean recoveryOk = recovered && reloader.lastError() == null
                        && reloader.generation() == genBefore + 1
                        && afterGood != null && afterGood.resolve("bench.chain.0") != null;
                boolean ok = fallbackOk && recoveryOk;
                long ns = System.nanoTime() - t0;
                metrics.record(ns, ok);
                if (!ok) {
                    VIOLATIONS.add(label + " cycle=" + i + " fallbackOk=" + fallbackOk
                            + " recoveryOk=" + recoveryOk);
                }
                cycleRows.add(String.format(java.util.Locale.ROOT,
                        "{\"cycle\":%d,\"durationMs\":%.4f,\"ok\":%s,\"children\":%d,\"effects\":%d,\"listeners\":%d}",
                        i, ns / 1e6, ok, root.children().size(), root.effects().size(),
                        ResourceBaseline.collectionSize(root, "serviceListeners")));
            }
            ResourceBaseline after = ResourceBaseline.capture(root);
            ResourceBaseline.check(label, before, after);
            Metrics.Snapshot snap = metrics.snapshot();
            System.out.printf(java.util.Locale.ROOT,
                    "  %-44s cycles=%d generation=%d avg=%.3fms errors=%d%n",
                    label, opt.cycles, reloader.generation(), snap.meanMs(), snap.errors());
            return new L1Baseline.Report(label, snap, "{\"cycles\":[" + String.join(",", cycleRows) + "]}");
        } finally {
            Files.deleteIfExists(yml);
            Files.deleteIfExists(dir);
        }
    }

    /** 资源基线快照与回收检查。 */
    private record ResourceBaseline(
            int children, int effects, int listeners, int locators,
            int cordisThreads, int fdCount, long metaspaceMb, long heapMb, long activeServices) {

        static ResourceBaseline capture(Context root) throws Exception {
            System.gc();
            Thread.sleep(20);
            return new ResourceBaseline(
                    root.children().size(),
                    root.effects().size(),
                    collectionSize(root, "serviceListeners"),
                    collectionSize(root, "serviceLocators"),
                    Metrics.countCordisThreads(),
                    Metrics.fdCountStatic(),
                    Metrics.metaspaceUsedMbStatic(),
                    Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory() >> 20,
                    Fixtures.ACTIVE_SERVICES.get());
        }

        static int collectionSize(Context root, String fieldName) throws Exception {
            Field f = Context.class.getDeclaredField(fieldName);
            f.setAccessible(true);
            return ((Collection<?>) f.get(root)).size();
        }

        static void check(String label, ResourceBaseline before, ResourceBaseline after) {
            List<String> leaks = new ArrayList<>();
            if (after.children > before.children) {
                leaks.add("children " + before.children + "->" + after.children);
            }
            if (after.effects > before.effects) {
                leaks.add("effects " + before.effects + "->" + after.effects);
            }
            if (after.listeners > before.listeners) {
                leaks.add("listeners " + before.listeners + "->" + after.listeners);
            }
            if (after.locators > before.locators) {
                leaks.add("locators " + before.locators + "->" + after.locators);
            }
            if (after.cordisThreads > before.cordisThreads) {
                leaks.add("cordis-threads " + before.cordisThreads + "->" + after.cordisThreads);
            }
            if (before.fdCount > 0 && after.fdCount > before.fdCount + 5) {
                leaks.add("fd " + before.fdCount + "->" + after.fdCount);
            }
            if (after.activeServices > before.activeServices) {
                leaks.add("activeServices " + before.activeServices + "->" + after.activeServices);
            }
            long metaDelta = after.metaspaceMb - before.metaspaceMb;
            if (metaDelta > 64) {
                leaks.add("metaspace +" + metaDelta + "MB");
            }
            long heapDelta = after.heapMb - before.heapMb;
            if (heapDelta > 32) {
                leaks.add("heapAfterGc +" + heapDelta + "MB");
            }
            if (!leaks.isEmpty()) {
                System.err.println("  [LEAK?] " + label + ": " + String.join(", ", leaks));
                VIOLATIONS.add(label + ": " + String.join(", ", leaks));
            } else {
                System.out.println("  [OK] " + label + " 资源回收干净 (children/effects/listeners/threads/fd/heap 均回到基线)");
            }
        }
    }
}
