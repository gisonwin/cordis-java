package com.cordis;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 响应式 Coeffect 测试：服务可用/不可用双向驱动插件激活与撤销。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class CoeffectTest {

    @Test
    void serviceUnavailableCascadesDeactivateDependents() {
        Context root = new Context();
        List<String> log = new ArrayList<>();

        Plugin db = new Plugin() {
            public String name() { return "db"; }
            public List<String> provides() { return List.of("dbSvc"); }
            public void apply(Context ctx) {
                ctx.provide("dbSvc", "DB");
                ctx.effect("db conn", () -> log.add("db conn closed"));
            }
        };
        Plugin cache = new Plugin() {
            public String name() { return "cache"; }
            public List<String> inject() { return List.of("dbSvc"); }
            public List<String> provides() { return List.of("cacheSvc"); }
            public void apply(Context ctx) {
                ctx.provide("cacheSvc", "CACHE");
                ctx.effect("cache timer", () -> log.add("cache timer stopped"));
            }
        };

        PluginResolver resolver = new PluginResolver(root)
                .register(cache).register(db).resolve();

        assertTrue(resolver.isActivated("db"));
        assertTrue(resolver.isActivated("cache"));

        // 撤销 db 插件 → dbSvc 消失 → cache 应被级联撤销
        resolver.unload("db");

        assertFalse(resolver.isActivated("db"));
        assertFalse(resolver.isActivated("cache"), "依赖 dbSvc 的 cache 应被级联撤销");
        assertTrue(log.contains("db conn closed"));
        assertTrue(log.contains("cache timer stopped"));
    }

    @Test
    void serviceReappearingReactivatesDependents() {
        Context root = new Context();
        AtomicInteger cacheActivations = new AtomicInteger();

        Plugin cache = new Plugin() {
            public String name() { return "cache"; }
            public List<String> inject() { return List.of("dbSvc"); }
            public void apply(Context ctx) {
                cacheActivations.incrementAndGet();
                ctx.provide("cacheSvc", "CACHE");
            }
        };
        PluginResolver resolver = new PluginResolver(root).register(cache).resolve();

        // 初始 pending
        assertTrue(resolver.pending().contains("cache"));
        assertEquals(0, cacheActivations.get());

        // 服务出现（在根提供，对 resolver 可见）→ 自动激活
        root.provide("dbSvc", "EXT-DB");
        assertTrue(resolver.isActivated("cache"));
        assertEquals(1, cacheActivations.get());

        // 服务消失（withdraw 触发 unavailable 通知）→ 撤销
        root.withdraw("dbSvc");
        assertFalse(resolver.isActivated("cache"));

        // 服务重新出现 → 重激活
        root.provide("dbSvc", "EXT-DB-2");
        assertTrue(resolver.isActivated("cache"));
        assertEquals(2, cacheActivations.get());
    }

    @Test
    void notificationDoesNotDuplicate() {
        Context root = new Context();
        AtomicInteger notifications = new AtomicInteger();
        root.onServiceChange(new Context.ServiceListener() {
            public void onAvailable(String s) { notifications.incrementAndGet(); }
        });

        Context child = root.derive("child");
        Context grandchild = child.derive("grandchild");
        grandchild.provide("svc", "x");

        assertEquals(1, notifications.get());
    }
}
