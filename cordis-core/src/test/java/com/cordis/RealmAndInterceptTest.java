package com.cordis;

import com.cordis.exception.DuplicateServiceException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 按服务名 realm 隔离（isolate(name,label)）与 intercept 元数据测试。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class RealmAndInterceptTest {

    @Test
    void perServiceRealmIsolatesSelectedServiceAndSharesSameLabel() {
        Context root = new Context();
        root.provide("svc", "ROOT");
        root.provide("other", "OTHER");

        Context blue = root.isolate("svc", "blue");
        blue.provide("svc", "BLUE");
        Context bluePeer = root.isolate("svc", "blue");
        Context red = root.isolate("svc", "red");

        assertEquals("ROOT", root.resolve("svc"));
        assertEquals("BLUE", blue.resolve("svc"));
        assertEquals("BLUE", bluePeer.resolve("svc"), "同 label 的 isolate 应共享 realm");
        assertEquals("OTHER", bluePeer.resolve("other"), "未隔离的服务仍按父链解析");
        assertTrue(red.resolveOptional("svc").isEmpty(), "不同 label realm 互相不可见");
        red.provide("svc", "RED");
        assertEquals("RED", red.resolve("svc"));
        assertEquals("BLUE", blue.resolve("svc"));
        assertEquals("ROOT", root.resolve("svc"));

        // 派生 Context 继承服务 realm 映射
        Context blueChild = blue.derive("child");
        assertEquals("BLUE", blueChild.resolve("svc"));
        assertEquals("OTHER", blueChild.resolve("other"));

        // 在已隔离的 scope 上再隔离另一个服务
        Context multi = blue.isolate("other", "other-realm");
        assertTrue(multi.resolveOptional("other").isEmpty());
        assertEquals("BLUE", multi.resolve("svc"), "已隔离的 svc realm 继续生效");
        multi.provide("other", "MULTI-OTHER");
        assertEquals("MULTI-OTHER", multi.resolve("other"));
        assertEquals("OTHER", blue.resolve("other"));
        Context multiPeer = root.isolate("svc", "blue").isolate("other", "other-realm");
        assertEquals("MULTI-OTHER", multiPeer.resolve("other"));
        assertEquals("BLUE", multiPeer.resolve("svc"));
        root.dispose();
    }

    @Test
    void anonymousRealmIsUniqueAndDisposeRemovesBinding() {
        Context root = new Context();
        root.provide("svc", "ROOT");
        Context anonymous1 = root.isolate("svc");
        Context anonymous2 = root.isolate("svc");
        anonymous1.provide("svc", "A");
        assertEquals("A", anonymous1.resolve("svc"));
        assertTrue(anonymous2.resolveOptional("svc").isEmpty(), "匿名 realm 每次独立");
        assertEquals("ROOT", root.resolve("svc"));

        Context consumer = root.isolate("svc", "temp");
        Context provider = root.isolate("svc", "temp");
        provider.provide("svc", "TMP");
        assertEquals("TMP", consumer.resolve("svc"));
        assertThrows(DuplicateServiceException.class,
                () -> root.isolate("svc", "temp").provide("svc", "DUP"));
        provider.withdraw("svc");
        assertTrue(consumer.resolveOptional("svc").isEmpty(), "withdraw 应移除 realm 绑定");

        provider.provide("svc", "TMP2");
        assertEquals("TMP2", consumer.resolve("svc"));
        provider.dispose();
        assertTrue(consumer.resolveOptional("svc").isEmpty(), "provider 释放后 realm 绑定应移除");
        root.dispose();
    }

    @Test
    void pluginsInsideRealmUseRealmRegistryAndStrictDifferentRealmsAllowed() {
        Context root = new Context(DuplicateServicePolicy.REJECT);
        root.provide("svc", "ROOT");
        Context iso = root.isolate("svc", "green");
        PluginResolver resolver = new PluginResolver(iso);
        List<String> seen = new ArrayList<>();
        Plugin provider = new Plugin() {
            public String name() {
                return "provider";
            }

            public List<String> provides() {
                return List.of("svc");
            }

            public void apply(Context ctx) {
                ctx.provide("svc", "GREEN");
            }
        };
        Plugin consumer = new Plugin() {
            public String name() {
                return "consumer";
            }

            public List<String> inject() {
                return List.of("svc");
            }

            public void apply(Context ctx) {
                seen.add(ctx.resolve("svc"));
            }
        };
        resolver.register(provider).register(consumer).resolve();
        assertTrue(resolver.isActivated("provider"));
        assertTrue(resolver.isActivated("consumer"));
        assertEquals(List.of("GREEN"), seen);
        assertEquals("GREEN", iso.resolve("svc"));
        assertEquals("ROOT", root.resolve("svc"));

        // 严格重复模式下不同 realm 的插件提供同名服务互不冲突
        Context blue = root.isolate("svc", "blue");
        Context red = root.isolate("svc", "red");
        PluginResolver blueResolver = new PluginResolver(blue);
        PluginResolver redResolver = new PluginResolver(red);
        blueResolver.register(pluginProviding("blue-p", "svc", "BLUE")).resolve();
        redResolver.register(pluginProviding("red-p", "svc", "RED")).resolve();
        assertEquals("BLUE", blue.resolve("svc"));
        assertEquals("RED", red.resolve("svc"));
        blueResolver.close();
        redResolver.close();
        resolver.close();
        root.dispose();
    }

    private static Plugin pluginProviding(String name, String service, String value) {
        return new Plugin() {
            public String name() {
                return name;
            }

            public List<String> provides() {
                return List.of(service);
            }

            public void apply(Context ctx) {
                ctx.provide(service, value);
            }
        };
    }

    @Test
    void interceptMetadataMergesAcrossScopesAndPluginInjectMetadataHasPriority() {
        Context originalRoot = new Context();
        Context root = originalRoot.intercept("db", Map.of("timeout", 100, "auth", false));
        assertTrue(originalRoot.resolveIntercept("db") instanceof Map
                && ((Map<?, ?>) originalRoot.resolveIntercept("db")).isEmpty(),
                "intercept 返回子 Context，不修改父 Context");

        Context child = root.intercept("db", Map.of("timeout", 200, "trace", true));
        Object merged = child.resolveIntercept("db");
        Map<?, ?> map = assertInstanceOf(Map.class, merged);
        assertEquals(200, ((Number) map.get("timeout")).intValue());
        assertEquals(Boolean.FALSE, map.get("auth"));
        assertEquals(Boolean.TRUE, map.get("trace"));
        Context derived = child.derive("derived");
        assertEquals(merged, derived.resolveIntercept("db"), "派生 Context 继承拦截元数据");

        Map<?, ?> rootMap = assertInstanceOf(Map.class, root.resolveIntercept("db"));
        assertEquals(100, ((Number) rootMap.get("timeout")).intValue());
        assertEquals(Boolean.FALSE, rootMap.get("auth"));
        assertTrue(!rootMap.containsKey("trace"));

        // 非 Map 配置按最近优先
        Context scalar = root.intercept("cfg", "A").intercept("cfg", "B");
        assertEquals("B", scalar.resolveIntercept("cfg"));
        assertEquals("A", root.intercept("cfg", "A").resolveIntercept("cfg"));

        // 插件 injectMetadata 参与合并且优先级最高
        AtomicReference<Object> insidePlugin = new AtomicReference<>();
        Plugin backed = new Plugin() {
            public String name() {
                return "backed";
            }

            public Object injectMetadata(String serviceName) {
                return "db".equals(serviceName)
                        ? Map.of("timeout", 300, "plugin", true) : null;
            }

            public void apply(Context ctx) {
                insidePlugin.set(ctx.resolveIntercept("db"));
            }
        };
        Context pluginCtx = root.plugin(backed);
        Map<?, ?> pluginMap = assertInstanceOf(Map.class, insidePlugin.get());
        assertEquals(300, ((Number) pluginMap.get("timeout")).intValue());
        assertEquals(Boolean.FALSE, pluginMap.get("auth"));
        assertEquals(Boolean.TRUE, pluginMap.get("plugin"));
        Map<?, ?> external = assertInstanceOf(Map.class, pluginCtx.resolveIntercept("db"));
        assertEquals(300, ((Number) external.get("timeout")).intValue());

        Plugin replacement = new Plugin() {
            public String name() {
                return "backed";
            }

            public Object injectMetadata(String serviceName) {
                return "db".equals(serviceName) ? Map.of("timeout", 400) : null;
            }

            public void apply(Context ctx) {
            }
        };
        root.replacePlugin(replacement);
        Map<?, ?> replaced = assertInstanceOf(Map.class, pluginCtx.resolveIntercept("db"));
        assertEquals(400, ((Number) replaced.get("timeout")).intValue(),
                "替换插件后应在同一 Context 使用新 injectMetadata");
        Map<?, ?> derivedPlugin = assertInstanceOf(Map.class,
                pluginCtx.derive("sub").resolveIntercept("db"));
        assertEquals(400, ((Number) derivedPlugin.get("timeout")).intValue(),
                "插件派生 Context 应继承 boundPlugin 的 injectMetadata");
        Map<?, ?> interceptedPlugin = assertInstanceOf(Map.class,
                pluginCtx.intercept("db", Map.of("timeout", 500, "extra", true))
                        .resolveIntercept("db"));
        assertEquals(400, ((Number) interceptedPlugin.get("timeout")).intValue(),
                "插件 injectMetadata 优先级最高");
        assertEquals(Boolean.TRUE, interceptedPlugin.get("extra"));
        root.dispose();
        originalRoot.dispose();
    }
}
