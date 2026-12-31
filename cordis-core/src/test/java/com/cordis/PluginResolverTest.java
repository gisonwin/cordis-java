package com.cordis;

import com.cordis.exception.CircularDependencyException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class PluginResolverTest {

    @Test
    void resolvesByTopologicalOrder() {
        Context root = new Context();
        List<String> order = new ArrayList<>();

        Plugin db = new Plugin() {
            public String name() { return "db"; }
            public List<String> provides() { return List.of("database"); }
            public void apply(Context ctx) {
                order.add("db");
                ctx.provide("database", "DB");
            }
        };
        Plugin cache = new Plugin() {
            public String name() { return "cache"; }
            public List<String> inject() { return List.of("database"); }
            public List<String> provides() { return List.of("cache"); }
            public void apply(Context ctx) {
                order.add("cache");
                ctx.provide("cache", "CACHE");
            }
        };

        // 故意反序注册，验证内核自动按依赖排序
        new PluginResolver(root).register(cache).register(db).resolve();

        assertEquals(List.of("db", "cache"), order);
    }

    @Test
    void pendingActivatesOnServiceAppear() {
        Context root = new Context();
        List<String> order = new ArrayList<>();

        Plugin consumer = new Plugin() {
            public String name() { return "consumer"; }
            public List<String> inject() { return List.of("later"); }
            public void apply(Context ctx) { order.add("consumer"); }
        };

        PluginResolver resolver = new PluginResolver(root).register(consumer).resolve();

        assertTrue(resolver.pending().contains("consumer"));
        assertTrue(order.isEmpty());

        // 外部提供服务 → 触发重新评估
        root.provide("later", "NOW");
        resolver.onServiceAvailable("later");

        assertEquals(List.of("consumer"), order);
        assertTrue(resolver.isActivated("consumer"));
    }

    @Test
    void detectsCircularDependency() {
        Context root = new Context();
        Plugin a = new Plugin() {
            public String name() { return "a"; }
            public List<String> inject() { return List.of("bSvc"); }
            public List<String> provides() { return List.of("aSvc"); }
            public void apply(Context ctx) { }
        };
        Plugin b = new Plugin() {
            public String name() { return "b"; }
            public List<String> inject() { return List.of("aSvc"); }
            public List<String> provides() { return List.of("bSvc"); }
            public void apply(Context ctx) { }
        };

        PluginResolver resolver = new PluginResolver(root).register(a).register(b);
        assertThrows(CircularDependencyException.class, resolver::resolve);
    }

    @Test
    void unloadPluginRevertsOnlyItsEffects() {
        Context root = new Context();
        List<String> log = new ArrayList<>();

        Plugin p = new Plugin() {
            public String name() { return "timers"; }
            public void apply(Context ctx) {
                ctx.effect("timer1", () -> log.add("timer1"));
                ctx.effect("timer2", () -> log.add("timer2"));
            }
        };
        Plugin other = new Plugin() {
            public String name() { return "other"; }
            public void apply(Context ctx) {
                ctx.effect("other", () -> log.add("other"));
            }
        };

        new PluginResolver(root).register(p).register(other).resolve();

        root.unload("timers");
        assertEquals(List.of("timer2", "timer1"), log);

        root.dispose();
        assertEquals(List.of("timer2", "timer1", "other"), log);
    }

    /** 长依赖链在小栈线程中完成拓扑激活 */
    @Test
    void resolvesLongChainIteratively() throws Exception {
        int count = 600;
        Context root = new Context();
        List<String> activated = new ArrayList<>();
        java.util.concurrent.atomic.AtomicReference<Throwable> failure =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread smallStack = new Thread(null, () -> {
            try {
                PluginResolver resolver = new PluginResolver(root);
                for (int i = 0; i < count; i++) {
                    final int idx = i;
                    String provides = "svc-" + idx;
                    List<String> inject = idx == 0 ? List.of() : List.of("svc-" + (idx - 1));
                    resolver.register(new Plugin() {
                        public String name() { return "p-" + idx; }
                        public List<String> provides() { return List.of(provides); }
                        public List<String> inject() { return inject; }
                        public void apply(Context ctx) {
                            ctx.provide(provides, idx);
                            activated.add(provides);
                        }
                    });
                }
                resolver.resolve();
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "small-stack-resolve", 256 * 1024);
        smallStack.start();
        smallStack.join(30_000);
        assertFalse(smallStack.isAlive(), "长链解析不应超时");
        assertTrue(failure.get() == null, "长链解析不应失败: " + failure.get());
        assertEquals(count, activated.size());
        assertEquals(count, activated.stream().distinct().count(), "每个插件只应激活一次");
        root.dispose();
    }

    /** 长链尾部的环在小栈线程中检测 */
    @Test
    void detectsLongChainCycleIteratively() throws Exception {
        int count = 600;
        Context root = new Context();
        java.util.concurrent.atomic.AtomicReference<Throwable> failure =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread smallStack = new Thread(null, () -> {
            try {
                PluginResolver resolver = new PluginResolver(root);
                for (int i = 0; i < count; i++) {
                    final int idx = i;
                    String provides = "svc-" + idx;
                    String dep = idx == 0 ? "svc-" + (count - 1) : "svc-" + (idx - 1);
                    resolver.register(new Plugin() {
                        public String name() { return "p-" + idx; }
                        public List<String> provides() { return List.of(provides); }
                        public List<String> inject() { return List.of(dep); }
                        public void apply(Context ctx) { }
                    });
                }
                resolver.resolve();
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "small-stack-cycle", 256 * 1024);
        smallStack.start();
        smallStack.join(30_000);
        assertFalse(smallStack.isAlive(), "长链环检测不应超时");
        assertTrue(failure.get() instanceof CircularDependencyException,
                "应抛 CircularDependencyException 而非栈溢出: " + failure.get());
        root.dispose();
    }

    /** 撤销 declared provides 时复核下游依赖 */
    @Test
    void declaredProvidesCascadeOnUnload() {
        Context root = new Context();
        java.util.concurrent.atomic.AtomicBoolean providerAlive =
                new java.util.concurrent.atomic.AtomicBoolean(true);
        root.useServiceLocator(name -> "x".equals(name) && providerAlive.get() ? "X" : null);

        java.util.concurrent.atomic.AtomicInteger consumerApplied = new java.util.concurrent.atomic.AtomicInteger();
        Plugin provider = new Plugin() {
            public String name() { return "declared-x"; }
            public List<String> provides() { return List.of("x"); }
            public void apply(Context ctx) {
                ctx.effect("release-locator-service", () -> providerAlive.set(false));
            }
        };
        Plugin consumer = new Plugin() {
            public String name() { return "consumer"; }
            public List<String> inject() { return List.of("x"); }
            public void apply(Context ctx) { consumerApplied.incrementAndGet(); }
        };

        PluginResolver resolver = new PluginResolver(root)
                .register(provider).register(consumer).resolve();
        assertTrue(resolver.isActivated("declared-x"));
        assertTrue(resolver.isActivated("consumer"));
        assertEquals(1, consumerApplied.get());

        // provider 撤销后定位器服务消失，按声明的 provides 级联复核下游
        resolver.unload("declared-x");
        assertFalse(resolver.isActivated("consumer"), "声明能力的撤销应级联复核下游依赖者");
        assertEquals(1, consumerApplied.get());
        root.dispose();
    }
}
