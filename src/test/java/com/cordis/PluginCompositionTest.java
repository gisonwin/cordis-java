package com.cordis;

import com.cordis.config.CordisConfigLoader.ConfigAware;
import com.cordis.config.CordisConfigLoader;
import com.cordis.transport.LocalTransport;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 配置加载、ServicePlugin、作用域隔离与 once 事件测试。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class PluginCompositionTest {

    // ===== 配置层测试用的 public 插件 =====
    public static class DbPlugin implements Plugin, ConfigAware {
        static String configuredTtl;

        @Override
        public List<String> provides() {
            return List.of("dbSvc");
        }

        @Override
        public void apply(Context ctx) {
            ctx.provide("dbSvc", "DB");
        }

        @Override
        public void configure(Map<String, Object> options) {
            configuredTtl = String.valueOf(options.get("ttl"));
        }
    }

    public static class CachePlugin implements Plugin {
        @Override
        public List<String> inject() {
            return List.of("dbSvc");
        }

        @Override
        public void apply(Context ctx) {
            ctx.provide("cacheSvc", "CACHE");
        }
    }

    @Test
    void configComposesPluginsByYaml() {
        Context root = new Context();
        String yaml = """
                plugins:
                  db:
                    className: com.cordis.PluginCompositionTest$DbPlugin
                    provides: [dbSvc]
                    options:
                      ttl: 60
                  cache:
                    className: com.cordis.PluginCompositionTest$CachePlugin
                    inject: [dbSvc]
                  disabledOne:
                    className: com.cordis.PluginCompositionTest$CachePlugin
                    enabled: false
                """;

        var resolver = CordisConfigLoader.load(root, yaml);

        assertTrue(resolver.isActivated("db"));
        assertTrue(resolver.isActivated("cache"));
        assertFalse(resolver.pending().contains("cache"));
        assertEquals("60", DbPlugin.configuredTtl);
        assertFalse(resolver.isActivated("disabledOne"));
    }

    @Test
    void servicePluginRunsLifecycle() {
        Context root = new Context();
        List<String> log = new ArrayList<>();

        ServicePlugin svc = new ServicePlugin("worker") {
            @Override
            protected void setup(Context ctx) {
                log.add("setup");
                ctx.provide("workerSvc", "WORKER");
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

        PluginResolver resolver = new PluginResolver(root).register(svc).resolve();
        assertTrue(resolver.isActivated("worker"));
        assertEquals(List.of("setup", "start"), log, "ready 阶段应触发 start");

        root.dispose();
        assertEquals(List.of("setup", "start", "stop"), log, "dispose 应触发 stop");
    }

    @Test
    void isolateBlocksParentServices() {
        Context root = new Context();
        root.provide("shared", "ROOT");

        Context isolated = root.isolate("isolated");
        assertTrue(isolated.resolveOptional("shared").isEmpty());

        // 经 children() 观察到的隔离子作用域同样阻断父服务（volatile 可见性）
        Context viaChildren = root.children().stream()
                .filter(c -> "isolated".equals(c.name()))
                .findFirst().orElseThrow();
        assertTrue(viaChildren.resolveOptional("shared").isEmpty());

        Context normal = root.derive("normal");
        assertTrue(normal.resolveOptional("shared").isPresent());
    }

    @Test
    void groupAndIntersectSelectScopes() {
        Context root = new Context();
        Context g1 = root.group("g1", "alpha");
        Context g2 = root.group("g2", "beta");
        Context g3 = root.group("g3", "alpha");

        assertEquals(2, root.intersect("alpha").size());
        assertTrue(root.intersect("alpha").contains(g1));
        assertTrue(root.intersect("alpha").contains(g3));
        assertFalse(root.intersect("alpha").contains(g2));
    }

    @Test
    void onceUnsubscribesAfterFirstEvent() {
        Context root = new Context();
        AtomicInteger count = new AtomicInteger();
        root.once("ping", p -> count.incrementAndGet());

        root.emit("ping", "1");
        root.emit("ping", "2");
        root.emit("ping", "3");

        assertEquals(1, count.get(), "once 监听只触发一次");
    }

    /** LocalTransport 反射应优先最具体重载（String 比 CharSequence 更具体），而不是误报歧义 */
    static class OverloadedService {
        final AtomicReference<String> chosen = new AtomicReference<>();

        public String handle(String s) {
            chosen.set("string");
            return "ok-string";
        }

        public String handle(CharSequence cs) {
            chosen.set("charsequence");
            return "ok-cs";
        }
    }

    @Test
    void localTransportPrefersMostSpecificOverload() {
        Context root = new Context();
        OverloadedService svc = new OverloadedService();
        root.provide("test.Overloaded", svc);
        try {
            LocalTransport transport = new LocalTransport(root);
            String result = transport.invoke("test.Overloaded", "handle",
                    new Object[]{"hello"}, String.class);
            assertEquals("string", svc.chosen.get());
            assertEquals("ok-string", result);
        } finally {
            root.dispose();
        }
    }
}
