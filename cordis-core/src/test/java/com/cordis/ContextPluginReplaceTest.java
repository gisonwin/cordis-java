package com.cordis;

import com.cordis.exception.CordisException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Context 直接加载插件的原地热替换测试。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class ContextPluginReplaceTest {

    @Test
    void replacePluginReusesContextAndRollsBackOnFailure() {
        Context root = new Context();
        List<String> log = new ArrayList<>();

        Plugin v1 = new Plugin() {
            public String name() {
                return "greeter";
            }

            public void apply(Context ctx) {
                log.add("v1:apply");
                ctx.provide("greeting", "V1");
                ctx.effect("v1-close", () -> log.add("v1:undo"));
            }
        };
        Context pluginCtx = root.plugin(v1);
        assertEquals("V1", pluginCtx.resolve("greeting"));

        Plugin v2 = new Plugin() {
            public String name() {
                return "greeter";
            }

            public void apply(Context ctx) {
                log.add("v2:apply");
                ctx.provide("greeting", "V2");
                ctx.effect("v2-close", () -> log.add("v2:undo"));
            }
        };
        assertSame(root, root.replacePlugin(v2), "replacePlugin 返回发起替换的 Context");
        assertSame(pluginCtx, root.children().get(0), "应复用同一插件子 Context");
        assertFalse(pluginCtx.isDisposed());
        assertEquals("V2", pluginCtx.resolve("greeting"));
        assertEquals(List.of("v1:apply", "v1:undo", "v2:apply"), log);

        Plugin broken = new Plugin() {
            public String name() {
                return "greeter";
            }

            public void apply(Context ctx) {
                log.add("broken:apply");
                ctx.provide("greeting", "BROKEN");
                throw new IllegalStateException("boom");
            }
        };
        CordisException thrown = assertThrows(CordisException.class,
                () -> root.replacePlugin(broken));
        assertTrue(thrown.getMessage().contains("Failed to apply plugin"));
        assertSame(pluginCtx, root.children().get(0), "失败回滚后仍应保留同一子 Context");
        assertEquals("V2", pluginCtx.resolve("greeting"));
        assertTrue(log.contains("v2:apply"));
        assertEquals(List.of(
                "v1:apply",
                "v1:undo",
                "v2:apply",
                "v2:undo",
                "broken:apply",
                "v2:apply"), log);

        root.unload("greeter");
        assertTrue(pluginCtx.isDisposed());
        assertTrue(root.children().isEmpty());
        assertThrows(CordisException.class, () -> root.replacePlugin(v2));
        root.dispose();
    }

    @Test
    void replacePluginValidatesNamesAndResolverPlugins() {
        Context root = new Context();
        Plugin plugin = new Plugin() {
            public String name() {
                return "direct";
            }

            public void apply(Context ctx) {
            }
        };
        root.plugin(plugin);

        Plugin mismatch = new Plugin() {
            public String name() {
                return "other";
            }

            public void apply(Context ctx) {
            }
        };
        Plugin absent = new Plugin() {
            public String name() {
                return "missing";
            }

            public void apply(Context ctx) {
            }
        };
        assertThrows(IllegalArgumentException.class, () -> root.replacePlugin("direct", mismatch));
        assertThrows(CordisException.class, () -> root.replacePlugin("missing", absent));

        // Resolver 管理的插件不登记直接替换槽位，避免绕过依赖图状态
        PluginResolver resolver = new PluginResolver(root);
        Plugin managed = new Plugin() {
            public String name() {
                return "managed";
            }

            public void apply(Context ctx) {
            }
        };
        resolver.register(managed).resolve();
        assertThrows(CordisException.class, () -> root.replacePlugin("managed", managed));
        resolver.close();
        root.dispose();
    }
}
