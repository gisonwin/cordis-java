package com.cordis;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Context 服务注册、事件、ready 与回收生命周期测试。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class ContextLifecycleTest {

    @Test
    void reprovideSameServiceDoesNotLeakEffect() {
        Context root = new Context();
        root.provide("svc", "A");
        root.provide("svc", "B");
        assertEquals(1, root.effects().size());
        assertEquals("B", root.resolve("svc"));
        root.withdraw("svc");
        assertEquals(0, root.effects().size());
        assertTrue(root.resolveOptional("svc").isEmpty());
    }

    @Test
    void fireReadyRunsHooksOnce() {
        Context root = new Context();
        AtomicInteger ok = new AtomicInteger();
        root.onReady(() -> {
            throw new IllegalStateException("boom");
        });
        root.onReady(ok::incrementAndGet);

        try {
            root.fireReady();
        } catch (RuntimeException ignored) {
        }
        try {
            root.fireReady();
        } catch (RuntimeException ignored) {
        }
        assertEquals(1, ok.get(), "ready hook 失败后重触发不得重复执行已跑过的 hook");
    }

    @Test
    void onceFiresOnceConcurrently() throws Exception {
        Context root = new Context();
        AtomicInteger calls = new AtomicInteger();
        root.once("ping", p -> calls.incrementAndGet());

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        root.emit("ping", "x");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, calls.get(), "once 监听器在并发 emit 下也应只触发一次");
    }

    @Test
    void unloadedScopeDetached() {
        Context root = new Context();
        Plugin p = new Plugin() {
            public String name() {
                return "temp";
            }

            public void apply(Context ctx) {
            }
        };
        PluginResolver resolver = new PluginResolver(root).register(p).resolve();
        assertEquals(1, root.children().size());
        resolver.unload("temp");
        assertTrue(root.children().isEmpty());
    }

    @Test
    void reprovideSameInstanceKeepsService() {
        Context root = new Context();
        Object impl = new Object();
        root.provide("svc", impl);
        root.provide("svc", impl);

        assertTrue(root.resolveOptional("svc").isPresent());
        assertEquals(impl, root.resolve("svc"));
        assertEquals(1, root.effects().size());

        root.withdraw("svc");
        assertTrue(root.resolveOptional("svc").isEmpty());
        assertEquals(0, root.effects().size());
    }

    @Test
    void onceReleasesEffectAfterFiring() {
        Context root = new Context();
        AtomicInteger calls = new AtomicInteger();
        root.once("ping", p -> calls.incrementAndGet());
        assertEquals(1, root.effects().size());

        root.emit("ping", "1");
        assertEquals(1, calls.get());
        assertEquals(0, root.effects().size(), "一次性监听触发后不应残留 effect");

        root.emit("ping", "2");
        assertEquals(1, calls.get());
    }

    @Test
    void disposeContinuesAfterChildUndoFails() {
        Context root = new Context();
        Context failing = root.derive("failing");
        failing.effect("failing-undo", () -> {
            throw new IllegalStateException("boom");
        });
        Context sibling = root.derive("sibling");
        AtomicInteger siblingUndone = new AtomicInteger();
        sibling.effect("sibling-mark", siblingUndone::incrementAndGet);
        AtomicInteger rootUndone = new AtomicInteger();
        root.effect("root-mark", rootUndone::incrementAndGet);

        assertThrows(RuntimeException.class, root::dispose, "失败应聚合后在 dispose 末尾抛出");
        assertEquals(1, siblingUndone.get());
        assertEquals(1, rootUndone.get());
        assertTrue(sibling.isDisposed());
    }

    @Test
    void failingListenerDoesNotBlockParent() {
        Context root = new Context();
        AtomicInteger parentNotifications = new AtomicInteger();
        root.onServiceChange(new Context.ServiceListener() {
            public void onAvailable(String serviceName) {
                parentNotifications.incrementAndGet();
            }
        });
        Context child = root.derive("child");
        child.onServiceChange(new Context.ServiceListener() {
            public void onAvailable(String serviceName) {
                throw new IllegalStateException("listener-boom");
            }
        });

        assertThrows(RuntimeException.class, () -> child.provide("svc", "V"));
        assertEquals(1, parentNotifications.get(), "坏监听器不能阻断父作用域收到可用通知");
        assertEquals("V", child.resolve("svc"));
    }

    @Test
    void directPluginFiresReady() {
        List<String> log = new ArrayList<>();
        ServicePlugin svc = new ServicePlugin("direct") {
            @Override
            protected void setup(Context ctx) {
                log.add("setup");
            }

            @Override
            public void start(Context ctx) {
                log.add("start");
            }

            @Override
            public void stop(Context ctx) {
                log.add("stop");
            }
        };
        Context root = new Context();
        root.plugin(svc);
        assertEquals(List.of("setup", "start"), log, "直接 plugin() 应触发 ready（start）");

        root.dispose();
        assertEquals(List.of("setup", "start", "stop"), log, "dispose 应触发 stop");
    }

    @Test
    void readyHooksSkippedWhenDisposed() {
        Context root = new Context();
        AtomicInteger readyCalls = new AtomicInteger();
        Plugin plugin = new Plugin() {
            @Override
            public String name() {
                return "disposed-before-ready";
            }

            @Override
            public void apply(Context ctx) {
                ctx.onReady(readyCalls::incrementAndGet);
                ctx.dispose();
            }
        };

        assertThrows(com.cordis.exception.CordisException.class, () -> root.plugin(plugin),
                "ready 阶段发现 Context 已失效应终止插件加载");
        assertEquals(0, readyCalls.get(), "dispose 后不得执行 ready/start hook");
        assertTrue(root.children().isEmpty());
    }

    @Test
    void unloadCancelsActivation() throws Exception {
        Context root = new Context();
        CountDownLatch applyEntered = new CountDownLatch(1);
        CountDownLatch releaseApply = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Plugin plugin = new Plugin() {
            @Override
            public String name() {
                return "loading";
            }

            @Override
            public void apply(Context ctx) {
                applyEntered.countDown();
                try {
                    releaseApply.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                ctx.provide("loadingSvc", "L");
            }
        };
        Thread loader = new Thread(() -> {
            try {
                root.plugin(plugin);
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        loader.start();
        try {
            assertTrue(applyEntered.await(10, TimeUnit.SECONDS));
            root.unload("loading");
            releaseApply.countDown();
            loader.join(10000);

            assertFalse(loader.isAlive());
            assertTrue(failure.get() instanceof com.cordis.exception.CordisException,
                    "unload 后进行中的加载必须失败，而不是在 unload 返回后重新激活: " + failure.get());
            assertTrue(root.children().isEmpty(), "被取消的加载不得残留子 Context");
            assertEquals(0, root.effects().size(), "被取消的加载不得残留 plugin effect");
        } finally {
            releaseApply.countDown();
            loader.join(10000);
            root.dispose();
        }
    }

    @Test
    void nullPluginNameDoesNotLeakChildContext() {
        Context root = new Context();
        Plugin plugin = new Plugin() {
            @Override
            public String name() {
                return null;
            }

            @Override
            public void apply(Context ctx) {
            }
        };

        assertThrows(NullPointerException.class, () -> root.plugin(plugin));
        assertTrue(root.children().isEmpty());
        assertEquals(0, root.effects().size());
        root.dispose();
    }

    @Test
    void disposeContinuesPastChildError() {
        Context root = new Context();
        AtomicBoolean siblingDisposed = new AtomicBoolean();
        AtomicBoolean parentDisposed = new AtomicBoolean();
        Context bad = root.derive("bad");
        bad.effect("boom", () -> {
            throw new AssertionError("undo-boom");
        });
        Context sibling = root.derive("sibling");
        sibling.effect("sibling", () -> siblingDisposed.set(true));
        root.effect("parent", () -> parentDisposed.set(true));
        assertThrows(AssertionError.class, root::dispose);
        assertTrue(siblingDisposed.get(), "子树 undo 抛 Error 不能阻断兄弟子树回收");
        assertTrue(parentDisposed.get(), "子树 undo 抛 Error 不能阻断父资源回收");
    }

    @Test
    void emitContinuesAfterListenerError() {
        Context root = new Context();
        Context child = root.derive("child");
        AtomicInteger calls = new AtomicInteger();
        root.on("evt", payload -> calls.incrementAndGet());
        child.on("evt", payload -> {
            calls.incrementAndGet();
            throw new AssertionError("listener-boom");
        });
        child.on("evt", payload -> calls.incrementAndGet());
        assertThrows(AssertionError.class, () -> child.emit("evt", null));
        assertEquals(3, calls.get(), "单个监听器失败不能截断同层与父链监听");
    }

    @Test
    void failingLocatorDoesNotBreakResolve() {
        Context root = new Context();
        root.useServiceLocator(name -> "svc".equals(name) ? "from-locator" : null);
        root.useServiceLocator(name -> {
            throw new IllegalStateException("locator-boom");
        });
        Context child = root.derive("child");
        assertEquals("from-locator", child.resolve("svc"));
    }

    @Test
    void intersectNullReturnsEmptyInsteadOfNpe() {
        Context root = new Context();
        root.group("g", "tag");
        assertTrue(root.intersect(null).isEmpty());
    }

    @Test
    void onceConcurrentEmitDoesNotLeakListener() throws Exception {
        for (int round = 0; round < 50; round++) {
            Context root = new Context();
            AtomicInteger fired = new AtomicInteger();
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                for (int i = 0; i < 3; i++) {
                    pool.submit(() -> {
                        start.await();
                        root.emit("once", "payload");
                        return null;
                    });
                }
                root.once("once", payload -> fired.incrementAndGet());
                start.countDown();
                pool.shutdown();
                assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
                assertEquals(1, fired.get());
                assertEquals(0, listenerCount(root));
            } finally {
                pool.shutdownNow();
                root.dispose();
            }
        }
    }

    @Test
    void sameNamePluginKeepsParentEffects() {
        Context root = new Context();
        List<String> log = new ArrayList<>();
        root.effect("root-effect", () -> log.add("root"));
        Plugin sameName = new Plugin() {
            public String name() { return root.name(); }
            public void apply(Context ctx) {
                ctx.effect("plugin-effect", () -> log.add("plugin"));
            }
        };
        PluginResolver resolver = new PluginResolver(root).register(sameName).resolve();
        assertTrue(resolver.isActivated("root"));

        root.unload("root");
        assertEquals(List.of("plugin"), log, "卸载与父 Context 同名的插件不得撤销父 effect");
        root.dispose();
        assertEquals(List.of("plugin", "root"), log);
    }

    private static int listenerCount(Context root) throws Exception {
        Field field = Context.class.getDeclaredField("serviceListeners");
        field.setAccessible(true);
        return ((Collection<?>) field.get(root)).size();
    }
}
