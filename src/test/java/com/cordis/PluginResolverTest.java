package com.cordis;

import com.cordis.exception.CircularDependencyException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
    void pendingPluginActivatesWhenServiceAppears() {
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
}
