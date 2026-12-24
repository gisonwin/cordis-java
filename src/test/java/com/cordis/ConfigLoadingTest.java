package com.cordis;

import com.cordis.config.CordisConfigLoader;
import com.cordis.exception.CordisException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * YAML 配置校验、白名单与加载失败清理测试。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class ConfigLoadingTest {

    @Test
    void invalidConfigFailsClearly() {
        Context root = new Context();
        assertThrows(com.cordis.exception.CordisException.class,
                () -> CordisConfigLoader.load(root, "plugins: not-a-map"));
        assertThrows(com.cordis.exception.CordisException.class,
                () -> CordisConfigLoader.load(root, "plugins:\n  bad:\n    enabled: true"));
        assertThrows(com.cordis.exception.CordisException.class,
                () -> CordisConfigLoader.load(root, """
                        plugins:
                          notPlugin:
                            className: java.lang.String
                        """));
    }

    public static class CountingPlugin implements Plugin {
        static final AtomicInteger applied = new AtomicInteger();

        public List<String> inject() {
            return List.of("lateSvc");
        }

        public void apply(Context ctx) {
            applied.incrementAndGet();
        }
    }

    private static final String BAD_YAML = """
            plugins:
              late:
                className: com.cordis.ConfigLoadingTest$CountingPlugin
                inject: [lateSvc]
              bad:
                className: com.no.such.Plugin
            """;

    @Test
    void failedLoadLeaksNoResolver() {
        CountingPlugin.applied.set(0);
        Context root = new Context();
        assertThrows(com.cordis.exception.CordisException.class,
                () -> CordisConfigLoader.load(root, BAD_YAML));

        root.provide("lateSvc", "now");
        assertEquals(0, CountingPlugin.applied.get(),
                "加载失败必须关闭 Resolver，否则残留监听器会在服务出现时激活半初始化插件");

        Plugin keeper = new Plugin() {
            public String name() {
                return "keeper";
            }

            public List<String> provides() {
                return List.of("keptSvc");
            }

            public void apply(Context ctx) {
                ctx.provide("keptSvc", "K");
            }
        };
        PluginResolver live = new PluginResolver(root);
        live.register(keeper).resolve();
        try {
            assertEquals("K", root.resolve("keptSvc"));
            assertThrows(com.cordis.exception.CordisException.class,
                    () -> CordisConfigLoader.load(root, BAD_YAML));
            assertEquals("K", root.resolve("keptSvc"),
                    "失败的加载不得覆盖已有 Resolver 安装的定位器");
        } finally {
            live.close();
        }
    }

    public static class GoodPartialPlugin implements Plugin {
        static final AtomicInteger alive = new AtomicInteger();

        public List<String> provides() {
            return List.of("gSvc");
        }

        public void apply(Context ctx) {
            alive.incrementAndGet();
            ctx.provide("gSvc", "G");
            ctx.effect("g-release", alive::decrementAndGet);
        }
    }

    public static class BadDependentPlugin implements Plugin {
        public List<String> inject() {
            return List.of("gSvc");
        }

        public void apply(Context ctx) {
            throw new IllegalStateException("bad-apply");
        }
    }

    @Test
    void failedLoadRollsBackPlugins() {
        GoodPartialPlugin.alive.set(0);
        Context root = new Context();
        assertThrows(com.cordis.exception.CordisException.class,
                () -> CordisConfigLoader.load(root, """
                        plugins:
                          good:
                            className: com.cordis.ConfigLoadingTest$GoodPartialPlugin
                            provides: [gSvc]
                          bad:
                            className: com.cordis.ConfigLoadingTest$BadDependentPlugin
                            inject: [gSvc]
                        """));

        assertEquals(0, GoodPartialPlugin.alive.get(), "加载失败必须回滚已激活插件，不能留下僵尸");
        assertTrue(root.children().isEmpty(), "回滚后不应残留插件 Context");
        assertTrue(root.resolveOptional("gSvc").isEmpty(), "回滚后服务不应再可解析");
    }

    @Test
    void configClassOutsideWhitelistIsRejected() {
        Context root = new Context();
        CordisException e = assertThrows(CordisException.class,
                () -> CordisConfigLoader.load(root, """
plugins:
  p:
    className: java.lang.String
"""));
        assertTrue(e.getMessage().contains("whitelist"), e.getMessage());
        assertTrue(CordisConfigLoader.allowedPackages().contains("com.cordis"));
    }

    @Test
    void yamlAliasBombIsRejected() {
        StringBuilder yaml = new StringBuilder("plugins:\n");
        for (int i = 0; i < 25; i++) {
            yaml.append("  a").append(i).append(": &a").append(i).append("\n")
                    .append("    className: com.cordis.Context\n");
        }
        for (int i = 0; i < 25; i++) {
            yaml.append("  b").append(i).append(": *a").append(i).append("\n");
        }
        assertThrows(RuntimeException.class,
                () -> CordisConfigLoader.load(new Context(), yaml.toString()));
    }

    @Test
    void whitelistAllowAndDisallow() {
        String pkg = "com.cordis.testwhitelist";
        String className = pkg + ".Fake";
        try {
            CordisConfigLoader.allowPackages(pkg + ".");
            assertTrue(CordisConfigLoader.allowedPackages().contains(pkg),
                    "末尾点号应被归一化，重复放行应幂等");
            CordisConfigLoader.allowPackages(pkg);
            assertEquals(1, CordisConfigLoader.allowedPackages().stream()
                    .filter(pkg::equals).count());

            String yaml = "plugins:\n  p:\n    className: " + className + "\n";
            CordisException allowed = assertThrows(CordisException.class,
                    () -> CordisConfigLoader.load(new Context(), yaml));
            assertTrue(allowed.getMessage().contains("Failed to instantiate"),
                    "放行后应进入实例化阶段而非被白名单拦截: " + allowed.getMessage());

            CordisConfigLoader.disallowPackages(pkg + ".");
            assertFalse(CordisConfigLoader.allowedPackages().contains(pkg));
            CordisException blocked = assertThrows(CordisException.class,
                    () -> CordisConfigLoader.load(new Context(), yaml));
            assertTrue(blocked.getMessage().contains("whitelist"), blocked.getMessage());
            assertThrows(IllegalArgumentException.class,
                    () -> CordisConfigLoader.disallowPackages(" "));
        } finally {
            CordisConfigLoader.disallowPackages(pkg);
        }
    }
}
