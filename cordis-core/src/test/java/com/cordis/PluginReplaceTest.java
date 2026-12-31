package com.cordis;

import com.cordis.exception.CordisException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 组件级热替换（PluginResolver.replace）测试。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class PluginReplaceTest {

    @Test
    void replaceRestartsProviderAndDependentsInPlaceAndLeavesOthersUntouched() {
        Context root = new Context();
        List<String> log = new ArrayList<>();
        PluginResolver resolver = new PluginResolver(root);

        Plugin dbV1 = new Plugin() {
            public String name() {
                return "db";
            }

            public List<String> provides() {
                return List.of("database");
            }

            public void apply(Context ctx) {
                log.add("db1:apply");
                ctx.provide("database", "DB-V1");
                ctx.effect("db1:close", () -> log.add("db1:undo"));
            }
        };
        Plugin cache = new Plugin() {
            public String name() {
                return "cache";
            }

            public List<String> inject() {
                return List.of("database");
            }

            public List<String> provides() {
                return List.of("cacheSvc");
            }

            public void apply(Context ctx) {
                String db = ctx.resolve("database");
                log.add("cache:apply:" + db);
                ctx.provide("cacheSvc", "CACHE:" + db);
                ctx.effect("cache:close", () -> log.add("cache:undo"));
            }
        };
        Plugin api = new Plugin() {
            public String name() {
                return "api";
            }

            public List<String> inject() {
                return List.of("cacheSvc");
            }

            public void apply(Context ctx) {
                log.add("api:apply:" + ctx.resolve("cacheSvc"));
                ctx.effect("api:close", () -> log.add("api:undo"));
            }
        };
        Plugin unrelated = new Plugin() {
            public String name() {
                return "other";
            }

            public void apply(Context ctx) {
                log.add("other:apply");
                ctx.effect("other:close", () -> log.add("other:undo"));
            }
        };

        resolver.register(dbV1).register(cache).register(api).register(unrelated).resolve();
        Context dbCtx = resolver.contextOf("db");
        Context cacheCtx = resolver.contextOf("cache");
        log.clear();

        Plugin dbV2 = new Plugin() {
            public String name() {
                return "db";
            }

            public List<String> provides() {
                return List.of("database");
            }

            public void apply(Context ctx) {
                log.add("db2:apply");
                ctx.provide("database", "DB-V2");
                ctx.effect("db2:close", () -> log.add("db2:undo"));
            }
        };

        resolver.replace(dbV2);

        assertSame(dbCtx, resolver.contextOf("db"), "被替换插件应保留原 Context 身份");
        assertSame(cacheCtx, resolver.contextOf("cache"), "下游依赖者应保留原 Context 身份");
        assertFalse(dbCtx.isDisposed());
        assertTrue(resolver.isActivated("db"));
        assertTrue(resolver.isActivated("cache"));
        assertTrue(resolver.isActivated("api"));
        assertEquals("DB-V2", root.resolve("database"));
        assertEquals("CACHE:DB-V2", root.resolve("cacheSvc"));
        assertEquals("DB-V2", dbCtx.resolve("database"));
        assertEquals(List.of(
                "db1:undo",
                "db2:apply",
                "cache:undo",
                "cache:apply:DB-V2",
                "api:undo",
                "api:apply:CACHE:DB-V2"), log,
                "应仅重启被替换插件与下游依赖者，且按层序绑定新服务实例");
        assertFalse(log.stream().anyMatch(entry -> entry.startsWith("other")),
                "无关插件不应重建");
        assertEquals(4, root.children().size(), "不应残留或新增插件作用域");
        root.dispose();
        assertTrue(log.contains("db2:undo"));
    }

    @Test
    void replaceWithMissingDependenciesFallsBackToPendingThenRecovers() {
        Context root = new Context();
        List<String> log = new ArrayList<>();
        PluginResolver resolver = new PluginResolver(root);

        Plugin provider = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> provides() {
                return List.of("pSvc");
            }

            public void apply(Context ctx) {
                ctx.provide("pSvc", "P1");
                ctx.effect("p-close", () -> log.add("p:undo"));
            }
        };
        Plugin consumer = new Plugin() {
            public String name() {
                return "consumer";
            }

            public List<String> inject() {
                return List.of("pSvc");
            }

            public void apply(Context ctx) {
                log.add("consumer:apply:" + ctx.resolve("pSvc"));
                ctx.effect("consumer-close", () -> log.add("consumer:undo"));
            }
        };
        resolver.register(provider).register(consumer).resolve();
        log.clear();

        Plugin needsLater = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> inject() {
                return List.of("later");
            }

            public List<String> provides() {
                return List.of("pSvc");
            }

            public void apply(Context ctx) {
                log.add("p2:apply");
                ctx.provide("pSvc", "P2");
            }
        };

        resolver.replace(needsLater);

        assertFalse(resolver.isActivated("p"));
        assertTrue(resolver.pending().contains("p"), "依赖不满足的新实现应回落 pending");
        assertNull(resolver.contextOf("p"));
        assertFalse(resolver.isActivated("consumer"), "旧服务消失后下游依赖者应撤销");
        assertTrue(root.resolveOptional("pSvc").isEmpty());
        assertTrue(root.children().isEmpty(), "旧作用域应被回收");
        assertEquals(List.of("p:undo", "consumer:undo"), log);

        resolver.resolve();
        assertFalse(resolver.isActivated("p"), "依赖仍缺失时 resolve 不应激活");

        root.provide("later", "L");
        assertTrue(resolver.isActivated("p"));
        assertTrue(resolver.isActivated("consumer"));
        assertEquals("P2", root.resolve("pSvc"));
        assertEquals(List.of("p:undo", "consumer:undo", "p2:apply", "consumer:apply:P2"), log);
        root.dispose();
    }

    @Test
    void replacePendingPluginActivatesWhenDependenciesReady() {
        Context root = new Context();
        root.provide("dep", "D");
        List<String> applied = new ArrayList<>();
        PluginResolver resolver = new PluginResolver(root);

        Plugin pending = new Plugin() {
            public String name() {
                return "lazy";
            }

            public List<String> inject() {
                return List.of("missing");
            }

            public List<String> provides() {
                return List.of("lazySvc");
            }

            public void apply(Context ctx) {
                applied.add("old");
            }
        };
        resolver.register(pending).resolve();
        assertTrue(resolver.pending().contains("lazy"));

        Plugin ready = new Plugin() {
            public String name() {
                return "lazy";
            }

            public List<String> inject() {
                return List.of("dep");
            }

            public List<String> provides() {
                return List.of("lazySvc");
            }

            public void apply(Context ctx) {
                applied.add("new");
                ctx.provide("lazySvc", "NEW");
            }
        };
        resolver.replace(ready);

        assertEquals(List.of("new"), applied);
        assertTrue(resolver.isActivated("lazy"));
        assertEquals("NEW", root.resolve("lazySvc"));
        root.dispose();
    }

    @Test
    void replaceRejectsUnknownPluginAndNameMismatch() {
        Context root = new Context();
        PluginResolver resolver = new PluginResolver(root);

        Plugin mismatch = new Plugin() {
            public String name() {
                return "b";
            }

            public void apply(Context ctx) {
            }
        };
        Plugin absent = new Plugin() {
            public String name() {
                return "nope";
            }

            public void apply(Context ctx) {
            }
        };
        Plugin registered = new Plugin() {
            public String name() {
                return "a";
            }

            public void apply(Context ctx) {
            }
        };
        resolver.register(registered).resolve();

        CordisException missing = assertThrows(CordisException.class,
                () -> resolver.replace("nope", absent));
        assertTrue(missing.getMessage().contains("Plugin not registered"));
        assertThrows(IllegalArgumentException.class, () -> resolver.replace("a", mismatch));
        assertTrue(resolver.isActivated("a"));
        root.dispose();
    }

    @Test
    void replaceApplyFailureRollsBackAndCascadesDependents() {
        Context root = new Context();
        List<String> log = new ArrayList<>();
        PluginResolver resolver = new PluginResolver(root);

        Plugin provider = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> provides() {
                return List.of("svc");
            }

            public void apply(Context ctx) {
                ctx.provide("svc", "OLD");
                ctx.effect("p-close", () -> log.add("p:undo"));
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
                log.add("consumer:apply:" + ctx.resolve("svc"));
                ctx.effect("consumer-close", () -> log.add("consumer:undo"));
            }
        };
        Plugin unrelated = new Plugin() {
            public String name() {
                return "other";
            }

            public void apply(Context ctx) {
                log.add("other:apply");
            }
        };
        resolver.register(provider).register(consumer).register(unrelated).resolve();
        log.clear();

        Plugin broken = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> provides() {
                return List.of("svc");
            }

            public void apply(Context ctx) {
                log.add("broken:apply");
                ctx.provide("svc", "BROKEN");
                ctx.effect("broken-close", () -> log.add("broken:undo"));
                throw new IllegalStateException("boom");
            }
        };

        CordisException thrown = assertThrows(CordisException.class, () -> resolver.replace(broken));
        assertTrue(thrown.getMessage().contains("Plugin replace failed"), thrown.getMessage());
        assertTrue(thrown.getCause() instanceof CordisException, "应保留 Failed to apply plugin 错误链");
        assertTrue(thrown.getCause().getMessage().contains("Failed to apply plugin"),
                thrown.getCause().getMessage());
        assertFalse(resolver.isActivated("p"));
        assertTrue(resolver.pending().contains("p"));
        assertFalse(resolver.isActivated("consumer"), "服务不可用后下游应级联撤销");
        assertTrue(resolver.isActivated("other"), "无关插件不应受影响");
        assertTrue(root.resolveOptional("svc").isEmpty());
        assertEquals(1, root.children().size(), "失败作用域与下游作用域应被回收，只剩无关插件");
        assertEquals(List.of("p:undo", "broken:apply", "broken:undo", "consumer:undo"), log,
                "新实现的部分 effect 必须撤销后再释放作用域");

        Plugin fixed = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> provides() {
                return List.of("svc");
            }

            public void apply(Context ctx) {
                log.add("fixed:apply");
                ctx.provide("svc", "FIXED");
            }
        };
        resolver.replace(fixed);
        assertTrue(resolver.isActivated("p"));
        assertTrue(resolver.isActivated("consumer"));
        assertEquals("FIXED", root.resolve("svc"));
        assertEquals(3, root.children().size(), "重试后应恢复 p、consumer 与无关插件 3 个作用域");
        root.dispose();
    }

    @Test
    void replaceReadyFailureCleansPartialStateAndSupportsRetry() {
        Context root = new Context();
        PluginResolver resolver = new PluginResolver(root);
        Plugin initial = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> provides() {
                return List.of("svc");
            }

            public void apply(Context ctx) {
                ctx.provide("svc", "OLD");
            }
        };
        resolver.register(initial).resolve();

        Plugin explodingStart = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> provides() {
                return List.of("svc");
            }

            public void apply(Context ctx) {
                ctx.provide("svc", "PARTIAL");
                ctx.onReady(() -> {
                    throw new IllegalStateException("start-boom");
                });
            }
        };

        CordisException thrown = assertThrows(CordisException.class,
                () -> resolver.replace(explodingStart));
        assertTrue(thrown.getMessage().contains("Plugin replace failed"), thrown.getMessage());
        assertTrue(thrown.getCause().getMessage().contains("Plugin ready failed"),
                thrown.getCause().getMessage());
        assertTrue(thrown.getCause().getCause().getMessage().contains("start-boom"));
        assertFalse(resolver.isActivated("p"));
        assertNull(resolver.contextOf("p"));
        assertTrue(root.resolveOptional("svc").isEmpty(), "ready 失败应撤销已提供的服务");
        assertTrue(root.children().isEmpty(), "失败作用域应被回收");

        Plugin healthy = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> provides() {
                return List.of("svc");
            }

            public void apply(Context ctx) {
                ctx.provide("svc", "RETRY");
            }
        };
        resolver.replace(healthy);
        assertTrue(resolver.isActivated("p"));
        assertEquals("RETRY", root.resolve("svc"));
        assertEquals(1, root.children().size());
        root.dispose();
    }

    @Test
    void replaceDependentFailureKeepsProviderRunningAndCascades() {
        Context root = new Context();
        AtomicBoolean consumerBroken = new AtomicBoolean(false);
        List<String> log = new ArrayList<>();
        PluginResolver resolver = new PluginResolver(root);

        Plugin providerV1 = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> provides() {
                return List.of("svc");
            }

            public void apply(Context ctx) {
                ctx.provide("svc", "V1");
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
                if (consumerBroken.get()) {
                    throw new IllegalStateException("consumer-boom");
                }
                log.add("consumer:apply:" + ctx.resolve("svc"));
            }
        };
        resolver.register(providerV1).register(consumer).resolve();
        log.clear();
        consumerBroken.set(true);

        Plugin providerV2 = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> provides() {
                return List.of("svc");
            }

            public void apply(Context ctx) {
                log.add("p2:apply");
                ctx.provide("svc", "V2");
            }
        };

        CordisException thrown = assertThrows(CordisException.class, () -> resolver.replace(providerV2));
        assertTrue(thrown.getMessage().contains("Plugin activation failed"), thrown.getMessage());
        assertTrue(thrown.getCause().getMessage().contains("Failed to apply plugin: consumer"),
                thrown.getCause().getMessage());
        assertTrue(resolver.isActivated("p"), "提供者替换成功应保持激活");
        assertEquals("V2", root.resolve("svc"));
        assertFalse(resolver.isActivated("consumer"), "重启失败的下游应回落 pending");
        assertNull(resolver.contextOf("consumer"));
        assertEquals(List.of("p2:apply"), log, "日志应仅包含提供者重启");
        assertEquals(1, root.children().size(), "失败下游作用域应被回收");

        consumerBroken.set(false);
        resolver.resolve();
        assertTrue(resolver.isActivated("consumer"));
        assertEquals(List.of("p2:apply", "consumer:apply:V2"), log);
        root.dispose();
    }

    @Test
    void replaceOrRollbackRestoresOldPluginAndDependentsInSameContexts() {
        Context root = new Context();
        List<String> log = new ArrayList<>();
        PluginResolver resolver = new PluginResolver(root);

        Plugin provider = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> provides() {
                return List.of("svc");
            }

            public void apply(Context ctx) {
                log.add("p1:apply");
                ctx.provide("svc", "OLD");
                ctx.effect("p1-close", () -> log.add("p1:undo"));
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
                log.add("consumer:apply:" + ctx.resolve("svc"));
                ctx.effect("consumer-close", () -> log.add("consumer:undo"));
            }
        };
        resolver.register(provider).register(consumer).resolve();
        Context providerCtx = resolver.contextOf("p");
        Context consumerCtx = resolver.contextOf("consumer");
        log.clear();

        Plugin broken = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> provides() {
                return List.of("svc");
            }

            public void apply(Context ctx) {
                log.add("broken:apply");
                ctx.provide("svc", "BROKEN");
                throw new IllegalStateException("boom");
            }
        };

        CordisException thrown = assertThrows(CordisException.class,
                () -> resolver.replaceOrRollback(broken));
        assertTrue(thrown.getMessage().contains("Plugin replace failed"), thrown.getMessage());
        assertTrue(resolver.isActivated("p"));
        assertTrue(resolver.isActivated("consumer"));
        assertSame(providerCtx, resolver.contextOf("p"), "回滚应保留原插件 Context");
        assertSame(consumerCtx, resolver.contextOf("consumer"), "下游也应保留原 Context");
        assertEquals("OLD", root.resolve("svc"));
        assertEquals(List.of(
                "p1:undo",
                "broken:apply",
                "p1:apply",
                "consumer:undo",
                "consumer:apply:OLD"), log);
        assertEquals(2, root.children().size());
        root.dispose();
    }

    @Test
    void replaceOrRollbackReportsRestoreFailureWhenOldCannotReapply() {
        Context root = new Context();
        PluginResolver resolver = new PluginResolver(root);
        java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger();
        Plugin fragile = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> provides() {
                return List.of("svc");
            }

            public void apply(Context ctx) {
                if (attempts.incrementAndGet() > 1) {
                    throw new IllegalStateException("restore-boom");
                }
                ctx.provide("svc", "OLD");
            }
        };
        resolver.register(fragile).resolve();

        Plugin broken = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> provides() {
                return List.of("svc");
            }

            public void apply(Context ctx) {
                throw new IllegalStateException("new-boom");
            }
        };

        CordisException thrown = assertThrows(CordisException.class,
                () -> resolver.replaceOrRollback(broken));
        assertTrue(thrown.getCause().getSuppressed().length > 0,
                "恢复旧实现失败应作为 suppressed 保留");
        assertFalse(resolver.isActivated("p"));
        assertTrue(root.resolveOptional("svc").isEmpty());
        assertTrue(root.children().isEmpty(), "无法恢复的作用域必须被回收");
        root.dispose();
    }
}
