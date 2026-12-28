package com.cordis;

import com.cordis.config.CordisConfigLoader;
import com.cordis.exception.CordisException;
import com.cordis.exception.DuplicateServiceException;
import com.cordis.exception.ServiceAccessException;
import com.cordis.exception.ServiceNotFoundException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 服务访问契约（inject 强制校验、严格重复 provide）测试。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class ServiceAccessContractTest {

    @Test
    void pluginMustDeclareInjectToResolveServices() {
        Context root = new Context();
        root.provide("dbSvc", "DB");

        Plugin declared = new Plugin() {
            public String name() {
                return "declared";
            }

            public List<String> inject() {
                return List.of("dbSvc");
            }

            public void apply(Context ctx) {
                assertEquals("DB", ctx.resolve("dbSvc"));
                assertEquals("DB", ctx.resolveOptional("dbSvc").orElseThrow());
                assertEquals("DB", ctx.derive("sub").resolve("dbSvc"));
            }
        };
        PluginResolver resolver = new PluginResolver(root);
        resolver.register(declared).resolve();
        assertTrue(resolver.isActivated("declared"));

        List<String> errors = new CopyOnWriteArrayList<>();
        resolver.onLifecycle(new LifecycleListener() {
            @Override
            public void onError(String pluginName, Throwable error) {
                errors.add(pluginName + ":" + error.getMessage());
            }
        });
        Plugin undeclared = new Plugin() {
            public String name() {
                return "undeclared";
            }

            public void apply(Context ctx) {
                ctx.resolve("dbSvc");
            }
        };
        resolver.register(undeclared);
        CordisException thrown = assertThrows(CordisException.class, resolver::resolve);
        assertTrue(thrown.getMessage().contains("Plugin activation failed"));
        assertEquals(PluginState.FAILED, resolver.stateOf("undeclared"));
        assertInstanceOf(ServiceAccessException.class, rootCause(resolver.failureOf("undeclared")));
        assertTrue(resolver.failureOf("undeclared").getMessage().contains("dbSvc")
                || rootCause(resolver.failureOf("undeclared")) != null);
        assertTrue(errors.stream().anyMatch(e -> e.startsWith("undeclared:")), errors.toString());
        assertFalse(resolver.isActivated("undeclared"));
        assertTrue(root.children().size() == 1, "失败插件 Context 应被回收");

        // resolveOptional 同样受 inject 约束，不能绕过
        Context directRoot = new Context();
        directRoot.provide("dbSvc", "DB");
        Plugin optionalBypass = new Plugin() {
            public String name() {
                return "optionalBypass";
            }

            public void apply(Context ctx) {
                ctx.resolveOptional("dbSvc");
            }
        };
        CordisException direct = assertThrows(CordisException.class,
                () -> directRoot.plugin(optionalBypass));
        assertInstanceOf(ServiceAccessException.class, direct.getCause());
        assertTrue(directRoot.resolveOptional("dbSvc").isPresent(), "根作用域解析不受限");
        directRoot.dispose();
        resolver.close();
        root.dispose();
    }

    @Test
    void ownProvidedServicesAndLocalShadowsAreAllowed() {
        Context root = new Context();
        root.provide("parentSvc", "PARENT");

        Plugin plugin = new Plugin() {
            public String name() {
                return "own";
            }

            public void apply(Context ctx) {
                ctx.provide("ownSvc", "OWN");
                assertEquals("OWN", ctx.resolve("ownSvc"));
                assertEquals("OWN", ctx.resolveOptional("ownSvc").orElseThrow());

                Context derived = ctx.derive("derived");
                assertEquals("OWN", derived.resolve("ownSvc"), "派生作用域可访问插件自身服务");
                derived.provide("derivedOwn", "D");
                assertEquals("D", derived.resolve("derivedOwn"));

                // 未声明的父级服务在插件与派生子作用域均被拒绝
                assertThrows(ServiceAccessException.class, () -> ctx.resolve("parentSvc"));
                assertThrows(ServiceAccessException.class, () -> derived.resolve("parentSvc"));
                assertThrows(ServiceAccessException.class,
                        () -> derived.resolveOptional("parentSvc"));

                // 本地遮蔽同名父服务被视为自身服务
                ctx.provide("parentSvc", "SHADOW");
                assertEquals("SHADOW", ctx.resolve("parentSvc"));
                assertEquals("SHADOW", derived.resolve("parentSvc"));
            }
        };
        Context pluginCtx = root.plugin(plugin);
        assertFalse(pluginCtx.isDisposed());
        root.dispose();
    }

    @Test
    void rootDerivedAndIsolatedNonPluginScopesRemainUnrestricted() {
        Context root = new Context();
        root.provide("svc", "R");
        Context derived = root.derive("d");
        Context isolated = root.isolate("iso");
        Context grouped = root.group("g", "tag");
        assertEquals("R", derived.resolve("svc"));
        assertTrue(isolated.resolveOptional("svc").isEmpty());
        assertEquals("R", grouped.resolve("svc"));

        // isolate 内部派生仍不受 inject 限制
        Context isolatedChild = isolated.derive("inside");
        assertTrue(isolatedChild.resolveOptional("svc").isEmpty());
        isolated.provide("isoSvc", "I");
        assertEquals("I", isolatedChild.resolve("isoSvc"));
        root.dispose();
    }

    @Test
    void injectPolicyUpdatesAcrossReplaceAndRollback() {
        Context root = new Context();
        root.provide("svcA", "A");
        root.provide("svcB", "B");
        PluginResolver resolver = new PluginResolver(root);

        List<String> seen = new ArrayList<>();
        Plugin original = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> inject() {
                return List.of("svcA");
            }

            public List<String> provides() {
                return List.of("out");
            }

            public void apply(Context ctx) {
                seen.add("v1:" + ctx.resolve("svcA"));
                ctx.provide("out", "V1");
            }
        };
        resolver.register(original).resolve();
        Context pluginCtx = resolver.contextOf("p");
        assertThrows(ServiceAccessException.class, () -> pluginCtx.resolve("svcB"));
        assertEquals("A", pluginCtx.resolve("svcA"));

        Plugin replacement = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> inject() {
                return List.of("svcB");
            }

            public List<String> provides() {
                return List.of("out");
            }

            public void apply(Context ctx) {
                seen.add("v2:" + ctx.resolve("svcB"));
                ctx.provide("out", "V2");
            }
        };
        resolver.replace("p", replacement);
        assertSame(pluginCtx, resolver.contextOf("p"));
        assertEquals("B", pluginCtx.resolve("svcB"), "替换后应按新 inject 策略放行");
        assertThrows(ServiceAccessException.class, () -> pluginCtx.resolve("svcA"),
                "替换后旧依赖访问应被拒绝");
        assertEquals("V2", root.resolve("out"));

        Plugin invalid = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> inject() {
                return List.of("svcB");
            }

            public List<String> provides() {
                return List.of("out");
            }

            public void apply(Context ctx) {
                ctx.resolve("svcA");
            }
        };
        assertThrows(CordisException.class, () -> resolver.replaceOrRollback("p", invalid));
        assertSame(pluginCtx, resolver.contextOf("p"));
        assertEquals("V2", root.resolve("out"));
        assertEquals("B", pluginCtx.resolve("svcB"), "回滚后应恢复旧实现的 inject 策略");
        assertThrows(ServiceAccessException.class, () -> pluginCtx.resolve("svcA"));

        Plugin switchedBack = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> inject() {
                return List.of("svcA");
            }

            public List<String> provides() {
                return List.of("out");
            }

            public void apply(Context ctx) {
                seen.add("v3:" + ctx.resolve("svcA"));
                ctx.provide("out", "V3");
            }
        };
        resolver.replace("p", switchedBack);
        assertEquals("A", pluginCtx.resolve("svcA"));
        assertThrows(ServiceAccessException.class, () -> pluginCtx.resolve("svcB"));
        assertEquals(List.of("v1:A", "v2:B", "v2:B", "v3:A"), seen,
                "失败回滚会重新应用旧实现，访问策略随之恢复");
        resolver.close();
        root.dispose();
    }

    @Test
    void declaredButMissingServiceStillReportsNotFound() {
        Context root = new Context();
        Plugin plugin = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> inject() {
                return List.of("missing");
            }

            public void apply(Context ctx) {
                ctx.resolve("missing");
            }
        };
        CordisException thrown = assertThrows(CordisException.class, () -> root.plugin(plugin));
        assertInstanceOf(ServiceNotFoundException.class, rootCause(thrown));
        assertTrue(root.children().isEmpty());
        root.dispose();
    }

    @Test
    void strictDuplicateProvideRejectsSameContextAndInherits() {
        Context root = new Context(DuplicateServicePolicy.REJECT);
        assertEquals(DuplicateServicePolicy.REJECT, root.duplicateProvidePolicy());
        root.provide("svc", "A");
        DuplicateServiceException duplicate = assertThrows(DuplicateServiceException.class,
                () -> root.provide("svc", "B"));
        assertTrue(duplicate.getMessage().contains("svc"), duplicate.getMessage());
        assertEquals("A", root.resolve("svc"), "失败后原注册保持");
        root.withdraw("svc");
        root.provide("svc", "C");
        assertEquals("C", root.resolve("svc"));

        Context child = root.derive("child");
        assertEquals(DuplicateServicePolicy.REJECT, child.duplicateProvidePolicy(), "策略应继承");
        child.provide("svc", "CHILD");
        assertThrows(DuplicateServiceException.class, () -> child.provide("svc", "CHILD2"),
                "子作用域本地重复提供应拒绝");
        child.withdraw("svc");

        // 子作用域可单独覆盖策略回 REPLACE
        child.strictDuplicateProvide(false);
        assertEquals(DuplicateServicePolicy.REPLACE, child.duplicateProvidePolicy());
        child.provide("svc", "1");
        child.provide("svc", "2");
        assertEquals("2", child.resolve("svc"));

        // 默认根仍为 REPLACE
        Context defaultRoot = new Context();
        assertEquals(DuplicateServicePolicy.REPLACE, defaultRoot.duplicateProvidePolicy());
        defaultRoot.provide("x", "1");
        defaultRoot.provide("x", "2");
        assertEquals("2", defaultRoot.resolve("x"));
        root.dispose();
        defaultRoot.dispose();
    }

    @Test
    void strictDuplicateProvideRejectsConflictingPluginsAndReplacements() {
        Context root = new Context(DuplicateServicePolicy.REJECT);
        PluginResolver resolver = new PluginResolver(root);
        Plugin p1 = new Plugin() {
            public String name() {
                return "p1";
            }

            public List<String> provides() {
                return List.of("svc");
            }

            public void apply(Context ctx) {
                ctx.provide("svc", "V1");
            }
        };
        Plugin p2 = new Plugin() {
            public String name() {
                return "p2";
            }

            public List<String> provides() {
                return List.of("svc");
            }

            public void apply(Context ctx) {
                ctx.provide("svc", "V2");
            }
        };
        resolver.register(p1).resolve();
        resolver.register(p2);
        CordisException conflict = assertThrows(CordisException.class, resolver::resolve);
        assertEquals(PluginState.FAILED, resolver.stateOf("p2"));
        assertInstanceOf(DuplicateServiceException.class, rootCause(resolver.failureOf("p2")));
        assertTrue(resolver.isActivated("p1"));
        assertEquals("V1", root.resolve("svc"));
        assertTrue(conflict.getMessage().contains("Plugin activation failed"));

        // 严格模式下插件自身 Context 内重复 provide 也会失败并回滚
        Plugin p3 = new Plugin() {
            public String name() {
                return "p3";
            }

            public void apply(Context ctx) {
                ctx.provide("dup", "A");
                ctx.provide("dup", "B");
            }
        };
        resolver.register(p3);
        assertThrows(CordisException.class, resolver::resolve);
        assertEquals(PluginState.FAILED, resolver.stateOf("p3"));
        assertInstanceOf(DuplicateServiceException.class, rootCause(resolver.failureOf("p3")));
        assertTrue(root.resolveOptional("dup").isEmpty());

        // 替换插件时 declared provides 冲突应触发回滚并保留旧实现
        resolver.unload("p2");
        resolver.unload("p3");
        Plugin other = new Plugin() {
            public String name() {
                return "p4";
            }

            public List<String> provides() {
                return List.of("otherSvc");
            }

            public void apply(Context ctx) {
                ctx.provide("otherSvc", "OTHER");
            }
        };
        resolver.register(other).resolve();
        Plugin collidingReplacement = new Plugin() {
            public String name() {
                return "p4";
            }

            public List<String> provides() {
                return List.of("svc");
            }

            public void apply(Context ctx) {
                ctx.provide("svc", "BAD");
            }
        };
        CordisException replaceFailure = assertThrows(CordisException.class,
                () -> resolver.replaceOrRollback("p4", collidingReplacement));
        assertTrue(replaceFailure.getMessage().contains("Plugin replace failed"),
                replaceFailure.getMessage());
        assertEquals(PluginState.ACTIVE, resolver.stateOf("p4"));
        assertEquals("OTHER", root.resolve("otherSvc"));
        assertEquals("V1", root.resolve("svc"));
        resolver.close();
        root.dispose();
    }

    @Test
    void yamlConfiguredPluginInjectsAreEnforced() {
        Context root = new Context();
        root.provide("extSvc", "EXT");
        PluginResolver resolver = CordisConfigLoader.load(root, """
                plugins:
                  reader:
                    className: com.cordis.ServiceAccessContractTest$ReaderPlugin
                    options: { service: extSvc }
                """);
        assertTrue(resolver.isActivated("reader"), "YAML inject 声明应放行");
        resolver.unload("reader");
        resolver.close();

        Context sneakyRoot = new Context();
        sneakyRoot.provide("extSvc", "EXT");
        CordisException failed = assertThrows(CordisException.class,
                () -> CordisConfigLoader.load(sneakyRoot, """
                        plugins:
                          sneaky:
                            className: com.cordis.ServiceAccessContractTest$SneakyPlugin
                        """));
        assertInstanceOf(ServiceAccessException.class, rootCause(failed));
        assertTrue(sneakyRoot.children().isEmpty(), "加载失败应回滚并清理作用域");
        sneakyRoot.dispose();
        root.dispose();
    }

    public static class ReaderPlugin implements Plugin, CordisConfigLoader.ConfigAware {
        private String service = "missing";

        public void configure(Map<String, Object> options) {
            service = String.valueOf(options.get("service"));
        }

        public List<String> inject() {
            return List.of(service);
        }

        public void apply(Context ctx) {
            ctx.resolve(service);
        }
    }

    public static class SneakyPlugin implements Plugin {
        public void apply(Context ctx) {
            ctx.resolve("extSvc");
        }
    }

    private static Throwable rootCause(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof ServiceAccessException
                    || current instanceof DuplicateServiceException
                    || current instanceof ServiceNotFoundException) {
                return current;
            }
            current = current.getCause();
        }
        return null;
    }
}
