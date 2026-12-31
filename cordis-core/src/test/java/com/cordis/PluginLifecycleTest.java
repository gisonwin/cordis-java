package com.cordis;

import com.cordis.exception.CircularDependencyException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 插件依赖解析、激活撤销、回滚与卸载测试。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class PluginLifecycleTest {

    @Test
    void dependentActivatesOnProvider() {
        Context root = new Context();
        Plugin provider = new Plugin() {
            public String name() {
                return "provider";
            }

            public List<String> inject() {
                return List.of("extSvc");
            }

            public List<String> provides() {
                return List.of("derivedSvc");
            }

            public void apply(Context ctx) {
                ctx.provide("derivedSvc", "D");
            }
        };
        Plugin dependent = new Plugin() {
            public String name() {
                return "dependent";
            }

            public List<String> inject() {
                return List.of("derivedSvc");
            }

            public void apply(Context ctx) {
            }
        };

        PluginResolver resolver = new PluginResolver(root)
                .register(dependent).register(provider).resolve();
        assertTrue(resolver.pending().contains("provider"));

        // 外部服务出现 → provider 激活 → 其 derivedSvc 应继续激活 dependent
        root.provide("extSvc", "EXT");

        assertTrue(resolver.isActivated("provider"));
        assertTrue(resolver.isActivated("dependent"),
                "动态激活的提供者所提供的服务，应级联激活其下游依赖");
    }

    @Test
    void childWithdrawKeepsRootDependency() {
        Context root = new Context();
        Plugin consumer = new Plugin() {
            public String name() {
                return "consumer";
            }

            public List<String> inject() {
                return List.of("dbSvc");
            }

            public List<String> provides() {
                return List.of("consumerSvc");
            }

            public void apply(Context ctx) {
                ctx.provide("consumerSvc", "C");
            }
        };
        root.provide("dbSvc", "ROOT-DB");
        PluginResolver resolver = new PluginResolver(root).register(consumer).resolve();
        assertTrue(resolver.isActivated("consumer"));

        // 子作用域提供并撤销同名私有服务：根上的 dbSvc 仍然可用
        Context child = root.derive("child");
        child.provide("dbSvc", "CHILD-DB");
        child.withdraw("dbSvc");
        assertTrue(resolver.isActivated("consumer"));

        // 真正的根服务消失时，依赖仍应被级联撤销
        root.withdraw("dbSvc");
        assertFalse(resolver.isActivated("consumer"));
    }

    @Test
    void unloadIsFinalEvenIfServiceReappears() {
        Context root = new Context();
        Plugin p = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> inject() {
                return List.of("ext");
            }

            public List<String> provides() {
                return List.of("pSvc");
            }

            public void apply(Context ctx) {
                ctx.provide("pSvc", "P");
            }
        };
        PluginResolver resolver = new PluginResolver(root).register(p);
        root.provide("ext", "E1");
        resolver.resolve();
        assertTrue(resolver.isActivated("p"));

        resolver.unload("p");
        assertFalse(resolver.isActivated("p"));
        assertTrue(resolver.pending().isEmpty(), "已卸载插件不应回落到 pending");

        root.withdraw("ext");
        root.provide("ext", "E2");
        assertFalse(resolver.isActivated("p"));
    }

    @Test
    void readyFailureRollsBackAndIsolates() {
        Context root = new Context();
        List<String> applied = new ArrayList<>();
        Plugin bad = new Plugin() {
            public String name() {
                return "bad";
            }

            public List<String> provides() {
                return List.of("badSvc");
            }

            public void apply(Context ctx) {
                applied.add("bad");
                ctx.provide("badSvc", "B");
                ctx.onReady(() -> {
                    throw new IllegalStateException("start failed");
                });
            }
        };
        Plugin good = new Plugin() {
            public String name() {
                return "good";
            }

            public List<String> provides() {
                return List.of("goodSvc");
            }

            public void apply(Context ctx) {
                applied.add("good");
                ctx.provide("goodSvc", "G");
            }
        };

        PluginResolver resolver = new PluginResolver(root).register(bad).register(good);
        assertThrows(com.cordis.exception.CordisException.class, resolver::resolve);

        assertTrue(applied.containsAll(List.of("bad", "good")));
        assertFalse(resolver.isActivated("bad"), "ready 失败的插件必须回滚激活状态");
        assertNull(resolver.contextOf("bad"));
        assertTrue(root.resolveOptional("badSvc").isEmpty(), "回滚应释放插件已提供的服务");
        assertTrue(resolver.isActivated("good"));
        assertEquals(1, root.children().size());
    }

    @Test
    void dependentResolvesProviderAtRuntime() {
        Context root = new Context();
        List<String> seen = new ArrayList<>();
        Plugin db = new Plugin() {
            public String name() {
                return "db";
            }

            public List<String> provides() {
                return List.of("database");
            }

            public void apply(Context ctx) {
                ctx.provide("database", "DB");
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
                seen.add(ctx.resolve("database"));
                ctx.provide("cacheSvc", "C");
            }
        };

        PluginResolver resolver = new PluginResolver(root).register(cache).register(db).resolve();

        assertTrue(resolver.isActivated("cache"));
        assertEquals(List.of("DB"), seen);
        assertEquals("DB", root.resolve("database"));
        assertEquals("C", root.resolve("cacheSvc"));
    }

    @Test
    void privatePluginServiceStaysInvisible() {
        Context root = new Context();
        Plugin p = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> provides() {
                return List.of("declared");
            }

            public void apply(Context ctx) {
                ctx.provide("hidden", "H");
                ctx.provide("declared", "D");
            }
        };
        new PluginResolver(root).register(p).resolve();

        assertEquals("D", root.resolve("declared"));
        assertTrue(root.resolveOptional("hidden").isEmpty(),
                "未声明 provides 的服务不应被定位器暴露");
        assertTrue(root.isolate("iso").resolveOptional("declared").isEmpty(),
                "isolate 边界仍阻断定位器");
    }

    @Test
    void repeatedActivationLeaksNoEffects() {
        Context root = new Context();
        Plugin p = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> inject() {
                return List.of("ext");
            }

            public List<String> provides() {
                return List.of("pSvc");
            }

            public void apply(Context ctx) {
                ctx.provide("pSvc", "P");
            }
        };
        PluginResolver resolver = new PluginResolver(root).register(p);
        root.provide("ext", "E");
        resolver.resolve();
        assertTrue(resolver.isActivated("p"));

        for (int i = 0; i < 3; i++) {
            root.withdraw("ext");
            assertEquals(0, root.effects().size());
            root.provide("ext", "E" + i);
            assertEquals(2, root.effects().size());
            assertTrue(resolver.isActivated("p"));
        }
    }

    @Test
    void readyRollbackKeepsStartFailure() {
        Context root = new Context();
        Plugin bad = new Plugin() {
            public String name() {
                return "bad";
            }

            public List<String> provides() {
                return List.of("badSvc");
            }

            public void apply(Context ctx) {
                ctx.provide("badSvc", "B");
                ctx.effect("boom", () -> {
                    throw new IllegalStateException("cleanup boom");
                });
                ctx.onReady(() -> {
                    throw new IllegalStateException("start failed");
                });
            }
        };
        PluginResolver resolver = new PluginResolver(root).register(bad);

        com.cordis.exception.CordisException aggregated =
                assertThrows(com.cordis.exception.CordisException.class, resolver::resolve);
        com.cordis.exception.CordisException readyFailure =
                (com.cordis.exception.CordisException) aggregated.getCause();
        assertTrue(readyFailure.getMessage().contains("Plugin ready failed"));
        assertEquals("start failed", readyFailure.getCause().getMessage());
        assertTrue(readyFailure.getSuppressed().length > 0,
                "回滚失败应作为 suppressed 保留，而不是顶替原始启动失败");
        assertFalse(resolver.isActivated("bad"));
    }

    /** apply 失败保留 "Failed to apply plugin" 语义 */
    @Test
    void applyFailureKeepsApplyMessage() {
        Context root = new Context();
        Plugin bad = new Plugin() {
            public String name() {
                return "apply-bad";
            }

            public List<String> provides() {
                return List.of("badSvc");
            }

            public void apply(Context ctx) {
                ctx.provide("badSvc", "B");
                throw new IllegalStateException("apply failed");
            }
        };
        PluginResolver resolver = new PluginResolver(root).register(bad);

        com.cordis.exception.CordisException aggregated =
                assertThrows(com.cordis.exception.CordisException.class, resolver::resolve);
        com.cordis.exception.CordisException applyFailure =
                (com.cordis.exception.CordisException) aggregated.getCause();
        assertTrue(applyFailure.getMessage().contains("Failed to apply plugin"),
                applyFailure.getMessage());
        assertFalse(applyFailure.getMessage().contains("Plugin ready failed"),
                applyFailure.getMessage());
        assertEquals("apply failed", applyFailure.getCause().getMessage());
        assertFalse(resolver.isActivated("apply-bad"));
        assertTrue(root.children().isEmpty(), "apply 失败后不得残留子 Context");
        assertTrue(root.resolveOptional("badSvc").isEmpty(), "失败插件的服务不应残留");
    }

    @Test
    void closedResolverUnregistersFromRoot() {
        Context root = new Context();
        Plugin pending = new Plugin() {
            public String name() {
                return "pending";
            }

            public List<String> inject() {
                return List.of("ext");
            }

            public void apply(Context ctx) {
                ctx.provide("pendingSvc", "P");
            }
        };
        PluginResolver first = new PluginResolver(root).register(pending);
        PluginResolver second = new PluginResolver(root);
        first.close();
        first.close(); // 幂等

        root.provide("ext", "E");
        assertFalse(first.isActivated("pending"));

        Plugin provider = new Plugin() {
            public String name() {
                return "provider";
            }

            public List<String> provides() {
                return List.of("qSvc");
            }

            public void apply(Context ctx) {
                ctx.provide("qSvc", "Q");
            }
        };
        second.register(provider).resolve();
        assertEquals("Q", root.resolve("qSvc"),
                "关闭旧 Resolver 不应清除新 Resolver 安装的定位器");
    }

    @Test
    void cascadeSurvivesFailedDeactivation() {
        Context root = new Context();
        PluginResolver resolver = new PluginResolver(root);
        Plugin bad = new Plugin() {
            public String name() {
                return "bad";
            }

            public List<String> inject() {
                return List.of("shared");
            }

            public void apply(Context ctx) {
                ctx.effect("bad-undo", () -> {
                    throw new IllegalStateException("stop-boom");
                });
            }
        };
        AtomicInteger goodUndone = new AtomicInteger();
        Plugin good = new Plugin() {
            public String name() {
                return "good";
            }

            public List<String> inject() {
                return List.of("shared");
            }

            public void apply(Context ctx) {
                ctx.effect("good-undo", goodUndone::incrementAndGet);
            }
        };
        resolver.register(bad).register(good);
        root.provide("shared", "S");
        resolver.resolve();
        assertTrue(resolver.isActivated("bad"));
        assertTrue(resolver.isActivated("good"));

        assertThrows(RuntimeException.class, () -> root.withdraw("shared"));
        assertFalse(resolver.isActivated("good"));
        assertEquals(1, goodUndone.get());
    }

    @Test
    void stopRunsBeforeStartEffects() {
        List<String> log = new ArrayList<>();
        ServicePlugin svc = new ServicePlugin("ordered") {
            @Override
            protected void setup(Context ctx) {
            }

            @Override
            public void start(Context ctx) {
                log.add("start");
                ctx.effect("resource", () -> log.add("resource-close"));
            }

            @Override
            public void stop(Context ctx) {
                log.add("stop");
            }
        };
        Context root = new Context();
        new PluginResolver(root).register(svc).resolve();
        assertEquals(List.of("start"), log);

        root.dispose();
        assertEquals(List.of("start", "stop", "resource-close"), log);
    }

    @Test
    void stopStillRunsWhenStartFails() {
        List<String> log = new ArrayList<>();
        ServicePlugin svc = new ServicePlugin("exploding-start") {
            @Override
            protected void setup(Context ctx) {
            }

            @Override
            public void start(Context ctx) {
                log.add("start");
                throw new IllegalStateException("start-boom");
            }

            @Override
            public void stop(Context ctx) {
                log.add("stop");
            }
        };
        Context root = new Context();
        assertThrows(com.cordis.exception.CordisException.class,
                () -> new PluginResolver(root).register(svc).resolve());
        assertEquals(List.of("start", "stop"), log, "start 失败回滚时 stop 仍应作为兜底清理执行");
    }

    @Test
    void locatorSnapshotTracksActivation() {
        Context root = new Context();
        Plugin lazy = new Plugin() {
            public String name() {
                return "lazy";
            }

            public List<String> inject() {
                return List.of("extSvc");
            }

            public List<String> provides() {
                return List.of("lazySvc");
            }

            public void apply(Context ctx) {
                ctx.provide("lazySvc", "L");
            }
        };
        PluginResolver resolver = new PluginResolver(root).register(lazy).resolve();
        assertTrue(root.resolveOptional("lazySvc").isEmpty());

        root.provide("extSvc", "E");
        assertEquals("L", root.resolve("lazySvc"));

        root.withdraw("extSvc");
        assertTrue(root.resolveOptional("lazySvc").isEmpty(), "撤销后定位器快照必须同步");

        root.provide("extSvc", "E2");
        assertEquals("L", root.resolve("lazySvc"));

        resolver.unload("lazy");
        assertTrue(root.resolveOptional("lazySvc").isEmpty(), "unload 后定位器快照必须同步");
    }

    @Test
    void isolatedScopeResolvesOwnPlugins() {
        Context root = new Context();
        Context isolated = root.isolate("iso");
        Plugin provider = new Plugin() {
            public String name() {
                return "isoProvider";
            }

            public List<String> provides() {
                return List.of("isoSvc");
            }

            public void apply(Context ctx) {
                ctx.provide("isoSvc", "I");
            }
        };
        Plugin consumer = new Plugin() {
            public String name() {
                return "isoConsumer";
            }

            public List<String> inject() {
                return List.of("isoSvc");
            }

            public void apply(Context ctx) {
                assertEquals("I", ctx.resolve("isoSvc"));
            }
        };
        PluginResolver resolver = new PluginResolver(isolated).register(provider).register(consumer).resolve();

        assertTrue(resolver.isActivated("isoConsumer"));
        assertEquals("I", isolated.resolve("isoSvc"));
        assertTrue(root.resolveOptional("isoSvc").isEmpty());
        root.dispose();
    }

    @Test
    void longChainDisposeDoesNotOverflow() {
        Context root = new Context();
        PluginResolver resolver = new PluginResolver(root);
        int count = 1200;
        for (int i = 0; i < count; i++) {
            final int index = i;
            resolver.register(new Plugin() {
                @Override
                public String name() {
                    return "chain-" + index;
                }

                @Override
                public List<String> inject() {
                    return List.of(index == 0 ? "ext" : "chain-svc-" + (index - 1));
                }

                @Override
                public List<String> provides() {
                    return List.of("chain-svc-" + index);
                }

                @Override
                public void apply(Context ctx) {
                    ctx.provide("chain-svc-" + index, index);
                }
            });
        }
        root.provide("ext", "E");

        assertDoesNotThrow(root::dispose, "长链级联撤销不能触发 StackOverflowError");
        for (int i = 0; i < count; i++) {
            assertFalse(resolver.isActivated("chain-" + i));
        }
    }

    @Test
    void startErrorStillRegistersStop() {
        AtomicBoolean stopped = new AtomicBoolean();
        ServicePlugin plugin = new ServicePlugin("exploding") {
            @Override
            protected void setup(Context ctx) {
            }

            @Override
            public void start(Context ctx) {
                throw new AssertionError("start-boom");
            }

            @Override
            public void stop(Context ctx) {
                stopped.set(true);
            }
        };
        Context root = new Context();
        assertThrows(AssertionError.class, () -> root.plugin(plugin));
        assertTrue(stopped.get(), "start 抛 Error 时仍须注册 stop 兜底清理");
    }

    @Test
    void cycleViaNonFirstProviderDetected() {
        Context root = new Context();
        PluginResolver resolver = new PluginResolver(root)
                .register(plugin("consumer", List.of("svc"), List.of()))
                .register(plugin("first", List.of(), List.of("svc")))
                .register(plugin("second", List.of("svc"), List.of("other")))
                .register(plugin("third", List.of("other"), List.of("svc")));
        assertThrows(CircularDependencyException.class, resolver::resolve);
    }

    private static Plugin plugin(String name, List<String> inject, List<String> provides) {
        return new Plugin() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public List<String> inject() {
                return inject;
            }

            @Override
            public List<String> provides() {
                return provides;
            }

            @Override
            public void apply(Context ctx) {
            }
        };
    }
}
