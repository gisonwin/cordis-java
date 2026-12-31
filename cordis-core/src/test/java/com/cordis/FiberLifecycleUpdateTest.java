package com.cordis;

import com.cordis.exception.ConfigValidationException;
import com.cordis.exception.CordisException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 完整生命周期状态、原地配置更新、restart 与 awaitSettled/snapshot 测试。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class FiberLifecycleUpdateTest {

    /** 可原地更新配置的插件 */
    static class LivePlugin implements Plugin, ConfigurablePlugin, Reconfigurable, ConfigSchema {
        static final AtomicInteger APPLIES = new AtomicInteger();

        private volatile int value;
        private volatile boolean restartMode;

        LivePlugin(int value, boolean restartMode) {
            this.value = value;
            this.restartMode = restartMode;
        }

        @Override
        public String name() {
            return "live";
        }

        @Override
        public List<String> provides() {
            return List.of("liveSvc");
        }

        @Override
        public ConfigSchema configSchema() {
            return this;
        }

        @Override
        public Map<String, Object> validate(Map<String, Object> options) {
            Object raw = options.get("value");
            if (raw == null) {
                throw new ConfigValidationException("value required");
            }
            int parsed;
            try {
                parsed = ((Number) raw).intValue();
            } catch (RuntimeException e) {
                throw new ConfigValidationException("value must be a number", e);
            }
            if (parsed <= 0) {
                throw new ConfigValidationException("value must be positive: " + parsed);
            }
            Map<String, Object> normalized = new LinkedHashMap<>();
            normalized.put("value", parsed);
            normalized.put("restart",
                    Boolean.parseBoolean(String.valueOf(options.getOrDefault("restart", "false"))));
            return normalized;
        }

        @Override
        public Map<String, Object> config() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("value", value);
            map.put("restart", restartMode);
            return Collections.unmodifiableMap(map);
        }

        @Override
        public Plugin withConfig(Map<String, Object> options) {
            Map<String, Object> validated = validate(options);
            return new LivePlugin(((Number) validated.get("value")).intValue(),
                    Boolean.TRUE.equals(validated.get("restart")));
        }

        @Override
        public boolean onConfigUpdate(Map<String, Object> validated) {
            if (Boolean.TRUE.equals(validated.get("restart"))) {
                return false;
            }
            value = ((Number) validated.get("value")).intValue();
            restartMode = false;
            return true;
        }

        @Override
        public void apply(Context ctx) {
            APPLIES.incrementAndGet();
            ctx.provide("liveSvc", (IntSupplier) () -> value);
        }
    }

    @Test
    void inPlaceUpdateKeepsContextAndStateWithoutReapply() {
        LivePlugin.APPLIES.set(0);
        Context root = new Context();
        PluginResolver resolver = new PluginResolver(root);
        List<String> events = new CopyOnWriteArrayList<>();
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        resolver.onLifecycle(new LifecycleListener() {
            @Override
            public void onStateChanged(String pluginName, PluginState from, PluginState to) {
                events.add("state:" + pluginName + ":" + from + "->" + to);
            }

            @Override
            public void onReplaced(String pluginName, Plugin previous, Plugin replacement) {
                events.add("replaced:" + pluginName + ":" + previous.name() + "->"
                        + replacement.name());
            }

            @Override
            public void onUpdated(String pluginName, Plugin plugin) {
                events.add("updated:" + pluginName);
            }

            @Override
            public void onError(String pluginName, Throwable error) {
                errors.add(error);
            }
        });

        resolver.register(new LivePlugin(1, false)).resolve();
        Context ctx = resolver.contextOf("live");
        assertEquals(1, LivePlugin.APPLIES.get());
        assertEquals(1, ((IntSupplier) root.resolve("liveSvc")).getAsInt());

        resolver.updateConfig("live", Map.of("value", 5));
        assertEquals(1, LivePlugin.APPLIES.get(), "原地 reconfigure 不应重新 apply");
        assertSame(ctx, resolver.contextOf("live"));
        assertEquals(5, ((IntSupplier) root.resolve("liveSvc")).getAsInt());
        ConfigurablePlugin current = assertInstanceOf(ConfigurablePlugin.class,
                resolver.pluginOf("live"));
        assertEquals(5, current.config().get("value"));
        assertTrue(events.contains("state:live:ACTIVE->VALIDATING"), events.toString());
        assertTrue(events.contains("state:live:VALIDATING->ACTIVE"), events.toString());
        assertTrue(events.contains("state:live:ACTIVE->UPDATING"), events.toString());
        assertTrue(events.contains("state:live:UPDATING->ACTIVE"), events.toString());
        assertTrue(events.contains("updated:live"), events.toString());
        assertFalse(events.stream().anyMatch(e -> e.startsWith("replaced:")), events.toString());

        // 校验失败：状态与值保持不变，错误进入通道
        assertThrows(ConfigValidationException.class,
                () -> resolver.updateConfig("live", Map.of("value", -1)));
        assertEquals(PluginState.ACTIVE, resolver.stateOf("live"));
        assertEquals(5, ((IntSupplier) root.resolve("liveSvc")).getAsInt());
        assertEquals(1, LivePlugin.APPLIES.get());
        assertTrue(errors.stream().anyMatch(e -> e instanceof ConfigValidationException),
                errors.toString());

        // reconfigure 返回 false：回退 withConfig + replaceOrRollback 重启，Context 身份保留
        resolver.updateConfig("live", Map.of("value", 7, "restart", true));
        assertEquals(2, LivePlugin.APPLIES.get(), "reconfigure false 时应回退重启");
        assertSame(ctx, resolver.contextOf("live"));
        assertEquals(7, ((IntSupplier) root.resolve("liveSvc")).getAsInt());
        assertTrue(events.stream().anyMatch(e -> e.startsWith("replaced:live:")),
                events.toString());
        assertEquals(2, events.stream().filter("updated:live"::equals).count());
        assertEquals(PluginState.ACTIVE, resolver.stateOf("live"));

        resolver.close();
        root.dispose();
    }

    @Test
    void restartReusesContextAndRestartsDependents() {
        Context root = new Context();
        PluginResolver resolver = new PluginResolver(root);
        List<String> events = new CopyOnWriteArrayList<>();
        resolver.onLifecycle(new LifecycleListener() {
            @Override
            public void onRestarted(String pluginName) {
                events.add("restarted:" + pluginName);
            }
        });

        AtomicInteger providerApply = new AtomicInteger();
        AtomicInteger consumerApply = new AtomicInteger();
        Plugin provider = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> provides() {
                return List.of("svc");
            }

            public void apply(Context ctx) {
                int seq = providerApply.incrementAndGet();
                ctx.provide("svc", "S" + seq);
                ctx.effect("p-close", () -> {
                });
            }
        };
        Plugin consumer = new Plugin() {
            public String name() {
                return "c";
            }

            public List<String> inject() {
                return List.of("svc");
            }

            public void apply(Context ctx) {
                consumerApply.incrementAndGet();
                ctx.resolve("svc");
                ctx.effect("c-close", () -> {
                });
            }
        };
        resolver.register(provider).register(consumer).resolve();
        Context pCtx = resolver.contextOf("p");
        Context cCtx = resolver.contextOf("c");
        assertEquals("S1", root.resolve("svc"));
        assertEquals(1, providerApply.get());
        assertEquals(1, consumerApply.get());

        resolver.restart("p");
        assertSame(pCtx, resolver.contextOf("p"));
        assertSame(cCtx, resolver.contextOf("c"));
        assertEquals(2, providerApply.get());
        assertEquals(2, consumerApply.get(), "restart 应重启下游依赖者");
        assertEquals("S2", root.resolve("svc"));
        assertEquals(PluginState.ACTIVE, resolver.stateOf("p"));
        assertTrue(events.contains("restarted:p"), events.toString());

        // FAILED 插件 restart：清除失败原因并重新激活
        AtomicBoolean fail = new AtomicBoolean(true);
        AtomicInteger attempts = new AtomicInteger();
        Plugin flaky = new Plugin() {
            public String name() {
                return "flaky";
            }

            public void apply(Context ctx) {
                attempts.incrementAndGet();
                if (fail.get()) {
                    throw new IllegalStateException("boom");
                }
            }
        };
        resolver.register(flaky);
        assertThrows(CordisException.class, resolver::resolve);
        assertEquals(PluginState.FAILED, resolver.stateOf("flaky"));
        fail.set(false);
        resolver.restart("flaky");
        assertEquals(PluginState.ACTIVE, resolver.stateOf("flaky"));
        assertNull(resolver.failureOf("flaky"));
        assertTrue(events.contains("restarted:flaky"), events.toString());
        assertEquals(2, attempts.get());

        assertThrows(CordisException.class, () -> resolver.restart("missing"));
        resolver.close();
        root.dispose();
    }

    @Test
    void awaitSettledWaitsForTransitionAndSnapshotReflectsState() throws Exception {
        Context root = new Context();
        PluginResolver resolver = new PluginResolver(root);
        assertEquals(PluginState.UNREGISTERED, resolver.awaitSettled("missing", 100));

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Plugin slow = new Plugin() {
            public String name() {
                return "slow";
            }

            public void apply(Context ctx) {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        resolver.register(slow);
        assertEquals(PluginState.PENDING, resolver.snapshot("slow").state());
        assertEquals(PluginState.PENDING, resolver.awaitSettled("slow", 100));

        Thread activating = new Thread(() -> {
            try {
                resolver.resolve();
            } catch (Throwable ignored) {
                // 仅验证状态等待
            }
        });
        activating.start();
        assertTrue(entered.await(2, TimeUnit.SECONDS));

        // 激活线程持有锁并停在甚至尚未完成 apply：短超时应超时
        assertThrows(CordisException.class, () -> resolver.awaitSettled("slow", 50));
        CompletableFuture<PluginState> settled =
                CompletableFuture.supplyAsync(() -> resolver.awaitSettled("slow", 3000));
        Thread.sleep(50);
        assertFalse(settled.isDone(), "过渡态期间 awaitSettled 应阻塞");
        release.countDown();
        activating.join(2000);
        assertEquals(PluginState.ACTIVE, settled.get(2, TimeUnit.SECONDS));

        PluginSnapshot snapshot = resolver.snapshot("slow");
        assertEquals(PluginState.ACTIVE, snapshot.state());
        assertEquals("slow", snapshot.plugin().name());
        assertSame(resolver.contextOf("slow"), snapshot.context());
        assertNull(snapshot.failure());

        resolver.close();
        root.dispose();
        assertEquals(PluginState.DISPOSED, resolver.stateOf("slow"));
        assertEquals(PluginState.DISPOSED, resolver.snapshot("slow").state());
        assertThrows(CordisException.class, () -> resolver.restart("slow"));
    }
}
