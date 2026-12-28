package com.cordis;

import com.cordis.config.CordisConfigLoader;
import com.cordis.exception.ConfigValidationException;
import com.cordis.exception.CordisException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 配置校验（ConfigSchema）与单插件在线配置更新（updateConfig）测试。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class ConfigValidationAndUpdateTest {

    public static class LimiterPlugin implements Plugin, ConfigSchema, CordisConfigLoader.ConfigAware {
        static final List<String> APPLIED = new CopyOnWriteArrayList<>();
        static final List<String> UNDONE = new CopyOnWriteArrayList<>();

        private int limit;

        @Override
        public List<String> inject() {
            return List.of();
        }

        @Override
        public Map<String, Object> validate(Map<String, Object> options) {
            Object raw = options.getOrDefault("limit", 3);
            int value;
            try {
                value = Integer.parseInt(String.valueOf(raw));
            } catch (NumberFormatException e) {
                throw new ConfigValidationException("limit must be int: " + raw);
            }
            if (value <= 0) {
                throw new ConfigValidationException("limit must be positive: " + value);
            }
            Map<String, Object> normalized = new LinkedHashMap<>();
            normalized.put("limit", value);
            return normalized;
        }

        @Override
        public void configure(Map<String, Object> options) {
            this.limit = ((Number) options.get("limit")).intValue();
        }

        @Override
        public void apply(Context ctx) {
            APPLIED.add("limiter:" + limit);
            if (limit == 99) {
                throw new IllegalStateException("apply-boom-99");
            }
            ctx.provide("limiter", limit);
            ctx.effect("limiter-close", () -> UNDONE.add("limiter:" + limit));
        }
    }

    public static class LimiterConsumerPlugin implements Plugin {
        static final List<String> SEEN = new CopyOnWriteArrayList<>();
        static final List<String> UNDONE = new CopyOnWriteArrayList<>();

        @Override
        public List<String> inject() {
            return List.of("limiter");
        }

        @Override
        public void apply(Context ctx) {
            Object value = ctx.resolve("limiter");
            SEEN.add(String.valueOf(value));
            ctx.effect("consumer-close", () -> UNDONE.add("consumer:" + value));
        }
    }

    public static class UnrelatedPlugin implements Plugin {
        static final AtomicInteger APPLIED = new AtomicInteger();

        @Override
        public List<String> provides() {
            return List.of("otherSvc");
        }

        @Override
        public void apply(Context ctx) {
            APPLIED.incrementAndGet();
            ctx.provide("otherSvc", "OTHER");
        }
    }

    @BeforeEach
    void reset() {
        LimiterPlugin.APPLIED.clear();
        LimiterPlugin.UNDONE.clear();
        LimiterConsumerPlugin.SEEN.clear();
        LimiterConsumerPlugin.UNDONE.clear();
        UnrelatedPlugin.APPLIED.set(0);
    }

    @Test
    void schemaValidatesAndNormalizesOptionsBeforeActivate() {
        Context root = new Context();
        PluginResolver resolver = CordisConfigLoader.load(root, """
                plugins:
                  limiter:
                    className: com.cordis.ConfigValidationAndUpdateTest$LimiterPlugin
                    provides: [limiter]
                    options: { limit: "5" }
                """);
        assertEquals(Integer.valueOf(5), root.resolve("limiter"));
        assertEquals(List.of("limiter:5"), LimiterPlugin.APPLIED);
        ConfigurablePlugin configured = assertInstanceOf(ConfigurablePlugin.class,
                resolver.pluginOf("limiter"));
        assertEquals(Integer.valueOf(5), configured.config().get("limit"));

        Context root2 = new Context();
        ConfigValidationException invalid = assertThrows(ConfigValidationException.class,
                () -> CordisConfigLoader.load(root2, """
                        plugins:
                          limiter:
                            className: com.cordis.ConfigValidationAndUpdateTest$LimiterPlugin
                            provides: [limiter]
                            options: { limit: -1 }
                        """));
        assertTrue(invalid.getMessage().contains("positive"), invalid.getMessage());
        assertTrue(root2.children().isEmpty(), "校验失败不得激活或泄漏作用域");
        assertTrue(root2.resolveOptional("limiter").isEmpty());

        Context root3 = new Context();
        assertThrows(ConfigValidationException.class,
                () -> CordisConfigLoader.load(root3, """
                        plugins:
                          limiter:
                            className: com.cordis.ConfigValidationAndUpdateTest$LimiterPlugin
                            provides: [limiter]
                            options: { limit: abc }
                        """));
        root.dispose();
        root2.dispose();
        root3.dispose();
    }

    public static class NullSchemaPlugin implements Plugin, ConfigSchema, CordisConfigLoader.ConfigAware {
        @Override
        public Map<String, Object> validate(Map<String, Object> options) {
            return null;
        }

        @Override
        public void configure(Map<String, Object> options) {
        }

        @Override
        public void apply(Context ctx) {
        }
    }

    public static class InPlaceYamlPlugin implements Plugin, ConfigurablePlugin, ConfigSchema {
        static final AtomicInteger APPLIES = new AtomicInteger();
        private volatile int limit = 3;

        @Override
        public Map<String, Object> validate(Map<String, Object> options) {
            Object raw = options.getOrDefault("limit", 3);
            int value;
            try {
                value = ((Number) raw).intValue();
            } catch (RuntimeException e) {
                throw new ConfigValidationException("limit must be number", e);
            }
            if (value <= 0) {
                throw new ConfigValidationException("limit must be positive: " + value);
            }
            return Map.of("limit", value);
        }

        @Override
        public Map<String, Object> config() {
            return Map.of("limit", limit);
        }

        @Override
        public Plugin withConfig(Map<String, Object> options) {
            InPlaceYamlPlugin next = new InPlaceYamlPlugin();
            next.limit = ((Number) validate(options).get("limit")).intValue();
            return next;
        }

        @Override
        public boolean reconfigure(Map<String, Object> validatedOptions) {
            this.limit = ((Number) validatedOptions.get("limit")).intValue();
            return true;
        }

        @Override
        public List<String> provides() {
            return List.of("inplaceSvc");
        }

        @Override
        public void apply(Context ctx) {
            APPLIES.incrementAndGet();
            ctx.provide("inplaceSvc", (java.util.function.IntSupplier) () -> limit);
        }
    }

    @Test
    void yamlLoadedConfigurablePluginSupportsInPlaceReconfigure() {
        InPlaceYamlPlugin.APPLIES.set(0);
        Context root = new Context();
        PluginResolver resolver = CordisConfigLoader.load(root, """
                plugins:
                  inplace:
                    className: com.cordis.ConfigValidationAndUpdateTest$InPlaceYamlPlugin
                    provides: [inplaceSvc]
                    options: { limit: 3 }
                """);
        assertEquals(1, InPlaceYamlPlugin.APPLIES.get());
        assertEquals(3, ((java.util.function.IntSupplier) root.resolve("inplaceSvc")).getAsInt());

        resolver.updateConfig("inplace", Map.of("limit", 9));
        assertEquals(1, InPlaceYamlPlugin.APPLIES.get(),
                "YAML 包装插件应委托 delegate 的 ConfigurablePlugin.reconfigure 原地生效");
        assertEquals(9, ((java.util.function.IntSupplier) root.resolve("inplaceSvc")).getAsInt());
        ConfigurablePlugin current = assertInstanceOf(ConfigurablePlugin.class,
                resolver.pluginOf("inplace"));
        assertEquals(Integer.valueOf(9), current.config().get("limit"));
        resolver.close();
        root.dispose();
    }

    @Test
    void nullSchemaResultIsRejected() {
        Context root = new Context();
        assertThrows(ConfigValidationException.class,
                () -> CordisConfigLoader.load(root, """
                        plugins:
                          nullSchema:
                            className: com.cordis.ConfigValidationAndUpdateTest$NullSchemaPlugin
                            options: {}
                        """));
        assertTrue(root.children().isEmpty());

        PluginResolver resolver = new PluginResolver(root);
        Plugin plain = new Plugin() {
            public String name() {
                return "plain";
            }

            public void apply(Context ctx) {
            }
        };
        resolver.register(plain).resolve();
        assertThrows(CordisException.class, () -> resolver.updateConfig("plain", Map.of("x", 1)));
        assertThrows(CordisException.class, () -> resolver.updateConfig("missing", Map.of("limit", 1)));
        resolver.close();
        root.dispose();
    }

    @Test
    void updateConfigRestartsOnlyChangedPluginAndKeepsContexts() {
        Context root = new Context();
        PluginResolver resolver = CordisConfigLoader.load(root, """
                plugins:
                  limiter:
                    className: com.cordis.ConfigValidationAndUpdateTest$LimiterPlugin
                    provides: [limiter]
                    options: { limit: 3 }
                  consumer:
                    className: com.cordis.ConfigValidationAndUpdateTest$LimiterConsumerPlugin
                    inject: [limiter]
                  other:
                    className: com.cordis.ConfigValidationAndUpdateTest$UnrelatedPlugin
                    provides: [otherSvc]
                """);

        Context limiterCtx = resolver.contextOf("limiter");
        Context consumerCtx = resolver.contextOf("consumer");
        Context otherCtx = resolver.contextOf("other");
        assertEquals(Integer.valueOf(3), root.resolve("limiter"));
        assertEquals(List.of("3"), LimiterConsumerPlugin.SEEN);
        assertEquals(1, UnrelatedPlugin.APPLIED.get());

        List<String> errors = new CopyOnWriteArrayList<>();
        resolver.onLifecycle(new LifecycleListener() {
            @Override
            public void onError(String pluginName, Throwable error) {
                errors.add(pluginName + ":" + error.getClass().getSimpleName());
            }
        });

        resolver.updateConfig("limiter", Map.of("limit", 8));

        assertSame(limiterCtx, resolver.contextOf("limiter"), "updateConfig 应保留插件 Context");
        assertSame(consumerCtx, resolver.contextOf("consumer"), "下游应原地重启并保留 Context");
        assertSame(otherCtx, resolver.contextOf("other"));
        assertEquals(Integer.valueOf(8), root.resolve("limiter"));
        assertEquals(List.of("3", "8"), LimiterConsumerPlugin.SEEN);
        assertEquals(1, LimiterConsumerPlugin.UNDONE.size());
        assertEquals(1, UnrelatedPlugin.APPLIED.get(), "无关插件不应重建");
        assertEquals(PluginState.ACTIVE, resolver.stateOf("limiter"));
        ConfigurablePlugin current = assertInstanceOf(ConfigurablePlugin.class,
                resolver.pluginOf("limiter"));
        assertEquals(Integer.valueOf(8), current.config().get("limit"));
        assertThrows(UnsupportedOperationException.class,
                () -> current.config().put("limit", 999), "config() 应返回只读快照");
        assertTrue(errors.isEmpty(), errors.toString());

        // 校验失败：旧配置与实现保持不变，错误进入统一通道
        assertThrows(ConfigValidationException.class,
                () -> resolver.updateConfig("limiter", Map.of("limit", -5)));
        assertEquals(Integer.valueOf(8), root.resolve("limiter"));
        assertEquals(PluginState.ACTIVE, resolver.stateOf("limiter"));
        assertTrue(errors.contains("limiter:ConfigValidationException"), errors.toString());
        assertEquals(1, UnrelatedPlugin.APPLIED.get());

        // apply 失败：replaceOrRollback 恢复旧实现，旧配置继续运行
        CordisException applyFailure = assertThrows(CordisException.class,
                () -> resolver.updateConfig("limiter", Map.of("limit", 99)));
        assertTrue(applyFailure.getMessage().contains("Plugin replace failed"),
                applyFailure.getMessage());
        assertEquals(Integer.valueOf(8), root.resolve("limiter"), "apply 失败应恢复旧配置实例");
        assertEquals(PluginState.ACTIVE, resolver.stateOf("limiter"));
        assertSame(limiterCtx, resolver.contextOf("limiter"));
        assertSame(consumerCtx, resolver.contextOf("consumer"));
        assertEquals(List.of("3", "8", "8"), LimiterConsumerPlugin.SEEN,
                "失败回滚后下游应重新绑定恢复的旧服务");
        assertEquals(1, UnrelatedPlugin.APPLIED.get());

        // 非 ConfigurablePlugin 插件不支持 updateConfig
        resolver.register(new Plugin() {
            public String name() {
                return "plain";
            }

            public void apply(Context ctx) {
            }
        });
        resolver.resolve();
        CordisException unsupported = assertThrows(CordisException.class,
                () -> resolver.updateConfig("plain", Map.of("x", 1)));
        assertTrue(unsupported.getMessage().contains("does not support config update"));

        resolver.close();
        root.dispose();
    }

    @Test
    void configurablePluginCanBeUsedProgrammatically() {
        Context root = new Context();
        PluginResolver resolver = new PluginResolver(root);
        AtomicInteger applied = new AtomicInteger();
        class ProgrammaticPlugin implements ConfigurablePlugin {
            private final int value;

            ProgrammaticPlugin(int value) {
                this.value = value;
            }

            public String name() {
                return "programmatic";
            }

            public List<String> provides() {
                return List.of("progSvc");
            }

            public Map<String, Object> config() {
                return Map.of("value", value);
            }

            public Plugin withConfig(Map<String, Object> options) {
                Object raw = options.get("value");
                if (raw == null) {
                    throw new ConfigValidationException("value required");
                }
                return new ProgrammaticPlugin(((Number) raw).intValue());
            }

            public void apply(Context ctx) {
                applied.incrementAndGet();
                ctx.provide("progSvc", value);
            }
        }
        ConfigurablePlugin plugin = new ProgrammaticPlugin(1);
        resolver.register(plugin).resolve();
        assertEquals(Integer.valueOf(1), root.resolve("progSvc"));
        resolver.updateConfig("programmatic", Map.of("value", 42));
        assertEquals(Integer.valueOf(42), root.resolve("progSvc"));
        assertNotNull(resolver.contextOf("programmatic"));
        assertEquals(2, applied.get());
        resolver.close();
        root.dispose();
    }
}
