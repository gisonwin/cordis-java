package com.cordis;

import com.cordis.config.CordisConfigLoader;
import com.cordis.config.IncrementalConfigReloader;
import com.cordis.exception.CordisException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 增量配置热重载（按插件 diff + WatchService/轮询）测试。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class IncrementalConfigReloadTest {

    /** 配置驱动的受控插件：记录 apply/undo 次数与日志，可配置 service/tag/explode */
    public static class TrackedPlugin implements Plugin, CordisConfigLoader.ConfigAware {
        static final Map<String, AtomicInteger> APPLY = new ConcurrentHashMap<>();
        static final Map<String, AtomicInteger> UNDO = new ConcurrentHashMap<>();
        static final List<String> LOG = new CopyOnWriteArrayList<>();

        private Map<String, Object> options = Map.of();

        @Override
        public void configure(Map<String, Object> options) {
            this.options = Map.copyOf(options);
        }

        @Override
        public void apply(Context ctx) {
            String name = ctx.name();
            APPLY.computeIfAbsent(name, k -> new AtomicInteger()).incrementAndGet();
            String tag = String.valueOf(options.get("tag"));
            LOG.add("apply:" + name + ":" + tag);
            if (Boolean.parseBoolean(String.valueOf(options.getOrDefault("explode", false)))) {
                throw new IllegalStateException("apply-boom-" + name);
            }
            String service = String.valueOf(options.get("service"));
            ctx.provide(service, tag);
            ctx.effect("tracked-close", () -> {
                UNDO.computeIfAbsent(name, k -> new AtomicInteger()).incrementAndGet();
                LOG.add("undo:" + name + ":" + tag);
            });
        }
    }

    @BeforeEach
    void resetStatic() {
        TrackedPlugin.APPLY.clear();
        TrackedPlugin.UNDO.clear();
        TrackedPlugin.LOG.clear();
    }

    private static String pluginYaml(String aTag, String bTag) {
        return """
                plugins:
                  a:
                    className: com.cordis.IncrementalConfigReloadTest$TrackedPlugin
                    provides: [svcA]
                    options: { service: svcA, tag: %s }
                  b:
                    className: com.cordis.IncrementalConfigReloadTest$TrackedPlugin
                    provides: [svcB]
                    options: { service: svcB, tag: %s }
                """.formatted(aTag, bTag);
    }

    private static String singlePluginYaml(String name, String tag, boolean explode) {
        String service = "svc" + name.toUpperCase();
        return """
                plugins:
                  %s:
                    className: com.cordis.IncrementalConfigReloadTest$TrackedPlugin
                    provides: [%s]
                    options: { service: %s, tag: %s, explode: %s }
                """.formatted(name, service, service, tag, explode);
    }

    @Test
    void reloadOnlyReplacesChangedPluginAndPreservesOthers(@TempDir Path dir) throws Exception {
        Path yml = dir.resolve("cordis.yml");
        Files.writeString(yml, pluginYaml("A1", "B1"), StandardCharsets.UTF_8);
        Context root = new Context();
        AtomicInteger reloads = new AtomicInteger();
        try (IncrementalConfigReloader reloader = new IncrementalConfigReloader(root, yml, 50_000L)) {
            reloader.onReload(r -> reloads.incrementAndGet());
            assertTrue(reloader.reloadNow());
            assertFalse(reloader.reloadNow(), "指纹未变化不应重复重载");
            PluginResolver resolver = reloader.resolver();
            Context scope = reloader.scope();
            Context aCtx = resolver.contextOf("a");
            Context bCtx = resolver.contextOf("b");
            assertEquals("A1", scope.resolve("svcA"));
            assertEquals("B1", scope.resolve("svcB"));
            assertEquals(1, reloader.generation());

            Files.writeString(yml, pluginYaml("A2", "B1"), StandardCharsets.UTF_8);
            assertTrue(reloader.reloadNow());
            assertEquals("A2", scope.resolve("svcA"));
            assertEquals("B1", scope.resolve("svcB"));
            assertSame(aCtx, resolver.contextOf("a"));
            assertSame(bCtx, resolver.contextOf("b"), "未变更插件应保留 Context 与实例");
            assertEquals(2, TrackedPlugin.APPLY.get("a").get());
            assertEquals(1, TrackedPlugin.UNDO.get("a").get());
            assertEquals(1, TrackedPlugin.APPLY.get("b").get(), "未变更插件不应重启");
            assertEquals(0, TrackedPlugin.UNDO.getOrDefault("b", new AtomicInteger()).get());
            assertEquals(2, reloads.get());
            assertEquals(2, reloader.generation());
        }
        assertTrue(root.resolveOptional("svcA").isEmpty());
        assertTrue(root.children().isEmpty());
        root.dispose();
    }

    @Test
    void reloadAddsRemovesAndDisablesPluginsIncrementally(@TempDir Path dir) throws Exception {
        Path yml = dir.resolve("cordis.yml");
        Files.writeString(yml, pluginYaml("A1", "B1"), StandardCharsets.UTF_8);
        Context root = new Context();
        try (IncrementalConfigReloader reloader = new IncrementalConfigReloader(root, yml, 50_000L)) {
            assertTrue(reloader.reloadNow());
            PluginResolver resolver = reloader.resolver();
            Context scope = reloader.scope();
            Context aCtx = resolver.contextOf("a");

            Files.writeString(yml, """
                    plugins:
                      a:
                        className: com.cordis.IncrementalConfigReloadTest$TrackedPlugin
                        provides: [svcA]
                        options: { service: svcA, tag: A1 }
                      c:
                        className: com.cordis.IncrementalConfigReloadTest$TrackedPlugin
                        provides: [svcC]
                        options: { service: svcC, tag: C1 }
                    """, StandardCharsets.UTF_8);
            assertTrue(reloader.reloadNow());
            assertFalse(resolver.isRegistered("b"), "删除的插件应被卸载并移出注册表");
            assertTrue(resolver.isRegistered("c"));
            assertTrue(scope.resolveOptional("svcB").isEmpty());
            assertEquals("C1", scope.resolve("svcC"));
            assertEquals("A1", scope.resolve("svcA"));
            assertSame(aCtx, resolver.contextOf("a"));
            assertEquals(1, TrackedPlugin.APPLY.get("a").get());

            Files.writeString(yml, """
                    plugins:
                      a:
                        className: com.cordis.IncrementalConfigReloadTest$TrackedPlugin
                        provides: [svcA]
                        options: { service: svcA, tag: A1 }
                      c:
                        className: com.cordis.IncrementalConfigReloadTest$TrackedPlugin
                        provides: [svcC]
                        enabled: false
                        options: { service: svcC, tag: C1 }
                    """, StandardCharsets.UTF_8);
            assertTrue(reloader.reloadNow());
            assertFalse(resolver.isRegistered("c"), "enabled:false 等价于移除插件");
            assertTrue(scope.resolveOptional("svcC").isEmpty());
            assertEquals("A1", scope.resolve("svcA"));
        }
        root.dispose();
    }

    @Test
    void invalidOrFailingConfigKeepsPreviousPluginsAndReportsError(@TempDir Path dir) throws Exception {
        Path yml = dir.resolve("cordis.yml");
        Files.writeString(yml, pluginYaml("A1", "B1"), StandardCharsets.UTF_8);
        Context root = new Context();
        AtomicInteger errors = new AtomicInteger();
        try (IncrementalConfigReloader reloader = new IncrementalConfigReloader(root, yml, 50_000L)) {
            reloader.onError(t -> errors.incrementAndGet());
            assertTrue(reloader.reloadNow());
            PluginResolver resolver = reloader.resolver();
            Context scope = reloader.scope();
            Context aCtx = resolver.contextOf("a");
            Context bCtx = resolver.contextOf("b");

            // 1. YAML 语法错误：不触碰运行状态
            Files.writeString(yml, "plugins: [\n", StandardCharsets.UTF_8);
            assertFalse(reloader.reloadNow());
            assertTrue(errors.get() >= 1);
            assertNotNull(reloader.lastError());
            assertEquals("A1", scope.resolve("svcA"));
            assertEquals("B1", scope.resolve("svcB"));
            assertEquals(1, reloader.generation());

            // 2. 未知类：预校验/实例化阶段失败，不做任何变更
            Files.writeString(yml, """
                    plugins:
                      a:
                        className: com.cordis.IncrementalConfigReloadTest$TrackedPlugin
                        provides: [svcA]
                        options: { service: svcA, tag: A2 }
                      b:
                        className: com.no.such.Plugin
                        provides: [svcB]
                        options: { service: svcB, tag: B1 }
                    """, StandardCharsets.UTF_8);
            assertFalse(reloader.reloadNow());
            assertEquals("A1", scope.resolve("svcA"), "预校验失败不得应用半截配置");
            assertEquals(1, TrackedPlugin.APPLY.get("a").get());
            assertEquals(1, reloader.generation());

            // 3. 变更期 apply 失败：整体回滚到旧配置，保留原 Context
            Files.writeString(yml, pluginYaml("A2", "B2").replace(
                    "options: { service: svcB, tag: B2 }",
                    "options: { service: svcB, tag: B2, explode: true }"), StandardCharsets.UTF_8);
            assertFalse(reloader.reloadNow());
            assertEquals("A1", scope.resolve("svcA"), "变更失败应整体回滚");
            assertEquals("B1", scope.resolve("svcB"));
            assertSame(aCtx, resolver.contextOf("a"));
            assertSame(bCtx, resolver.contextOf("b"));
            assertEquals(1, reloader.generation());
            assertNotNull(reloader.lastError());

            // 4. 修复后重试成功
            Files.writeString(yml, pluginYaml("A2", "B2"), StandardCharsets.UTF_8);
            assertTrue(reloader.reloadNow());
            assertEquals("A2", scope.resolve("svcA"));
            assertEquals("B2", scope.resolve("svcB"));
            assertEquals(2, reloader.generation());
            assertTrue(resolver.isActivated("a"));
            assertTrue(resolver.isActivated("b"));
        }
        root.dispose();
    }

    @Test
    void failedFirstLoadLeavesNoRuntimeAndRecovers(@TempDir Path dir) throws Exception {
        Path yml = dir.resolve("cordis.yml");
        Files.writeString(yml, """
                plugins:
                  bad:
                    className: com.no.such.Plugin
                """, StandardCharsets.UTF_8);
        Context root = new Context();
        AtomicInteger errors = new AtomicInteger();
        try (IncrementalConfigReloader reloader = new IncrementalConfigReloader(root, yml, 50_000L)) {
            reloader.onError(t -> errors.incrementAndGet());
            assertFalse(reloader.reloadNow(), "首轮坏配置应失败返回 false");
            assertTrue(errors.get() >= 1);
            assertNull(reloader.resolver());
            assertNull(reloader.scope());
            assertEquals(0, reloader.generation());
            assertTrue(root.children().isEmpty(), "首次加载失败不得泄漏 scope");

            Files.writeString(yml, singlePluginYaml("a", "A1", false), StandardCharsets.UTF_8);
            assertTrue(reloader.reloadNow());
            assertNotNull(reloader.resolver());
            assertNotNull(reloader.scope());
            assertEquals("A1", reloader.scope().resolve("svcA"));
            assertEquals(1, reloader.generation());
        }
        assertTrue(root.children().isEmpty());
        IncrementalConfigReloader closed = new IncrementalConfigReloader(root, yml, 1000L);
        closed.close();
        assertThrows(CordisException.class, closed::reloadNow);
        root.dispose();
    }

    @Test
    void watchServiceTriggersReloadWithoutPolling(@TempDir Path dir) throws Exception {
        Path yml = dir.resolve("cordis.yml");
        Files.writeString(yml, pluginYaml("A1", "B1"), StandardCharsets.UTF_8);
        Context root = new Context();
        try (IncrementalConfigReloader reloader = new IncrementalConfigReloader(root, yml, 60_000L)) {
            reloader.start();
            assertEquals("A1", reloader.scope().resolve("svcA"));

            Files.writeString(yml, pluginYaml("A2", "B1"), StandardCharsets.UTF_8);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!"A2".equals(reloader.scope().resolveOptional("svcA").orElse(null))
                    && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertEquals("A2", reloader.scope().resolve("svcA"),
                    "WatchService 文件事件应触发重载，不依赖轮询周期");
            assertEquals(2, reloader.generation());
        }
        root.dispose();
    }

    @Test
    void pollingAppliesIncrementalChange(@TempDir Path dir) throws Exception {
        Path yml = dir.resolve("cordis.yml");
        Files.writeString(yml, pluginYaml("A1", "B1"), StandardCharsets.UTF_8);
        Context root = new Context();
        try (IncrementalConfigReloader reloader = new IncrementalConfigReloader(root, yml, 60L)) {
            reloader.start();
            assertEquals("A1", reloader.scope().resolve("svcA"));
            Context aCtx = reloader.resolver().contextOf("a");

            Files.writeString(yml, pluginYaml("A2", "B1"), StandardCharsets.UTF_8);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!"A2".equals(reloader.scope().resolveOptional("svcA").orElse(null))
                    && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertEquals("A2", reloader.scope().resolve("svcA"));
            assertEquals("B1", reloader.scope().resolve("svcB"));
            assertSame(aCtx, reloader.resolver().contextOf("a"));
        }
        root.dispose();
    }
}
