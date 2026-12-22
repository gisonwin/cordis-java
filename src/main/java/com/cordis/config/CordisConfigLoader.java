package com.cordis.config;

import com.cordis.Context;
import com.cordis.Plugin;
import com.cordis.PluginResolver;
import com.cordis.exception.CordisException;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * cordis.yml 加载器：从配置组合插件，交给 PluginResolver 激活。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class CordisConfigLoader {

    /**
     * 允许被配置实例化的插件包前缀。默认只放行 com.cordis，
     * 其他包须由部署方通过 {@link #allowPackages(String...)} 显式放行。
     */
    private static final String KERNEL_PACKAGE = "com.cordis";

    private static final CopyOnWriteArrayList<String> ALLOWED_PACKAGES =
            new CopyOnWriteArrayList<>(List.of(KERNEL_PACKAGE));

    /** 追加允许的包前缀（末尾的点号会被归一化）；影响后续所有 load */
    public static void allowPackages(String... prefixes) {
        for (String prefix : prefixes) {
            if (prefix == null || prefix.isBlank()) {
                throw new IllegalArgumentException("package prefix must not be blank");
            }
            String normalized = prefix.endsWith(".") ? prefix.substring(0, prefix.length() - 1) : prefix;
            if (!ALLOWED_PACKAGES.contains(normalized)) {
                ALLOWED_PACKAGES.add(normalized);
            }
        }
    }

    /**
     * 移除已放行的包前缀（末尾的点号会被归一化）；不存在时忽略。
     * 内核包 {@code com.cordis} 始终保留。
     */
    public static void disallowPackages(String... prefixes) {
        for (String prefix : prefixes) {
            if (prefix == null || prefix.isBlank()) {
                throw new IllegalArgumentException("package prefix must not be blank");
            }
            String normalized = prefix.endsWith(".") ? prefix.substring(0, prefix.length() - 1) : prefix;
            if (!KERNEL_PACKAGE.equals(normalized)) {
                ALLOWED_PACKAGES.remove(normalized);
            }
        }
    }

    /** 当前允许的包前缀快照 */
    public static List<String> allowedPackages() {
        return List.copyOf(ALLOWED_PACKAGES);
    }

    /** 从文件加载并应用到 Context */
    public static PluginResolver load(Context root, Path ymlPath) {
        try {
            String content = Files.readString(ymlPath, StandardCharsets.UTF_8);
            return load(root, content);
        } catch (Exception e) {
            throw new CordisException("Failed to load cordis config: " + ymlPath, e);
        }
    }

    /** 从 classpath 加载 */
    public static PluginResolver loadFromClasspath(Context root, String resource) {
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new CordisException("Config resource not found: " + resource);
            }
            return load(root, new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new CordisException("Failed to load config resource: " + resource, e);
        }
    }

    /** 从 YAML 字符串加载并应用；结构非法时抛 CordisException（带具体配置路径） */
    public static PluginResolver load(Context root, String yaml) {
        org.yaml.snakeyaml.LoaderOptions options = new org.yaml.snakeyaml.LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setAllowRecursiveKeys(false);
        options.setMaxAliasesForCollections(20);
        options.setNestingDepthLimit(50);
        options.setCodePointLimit(1_000_000);
        Object loaded = new Yaml(options).load(yaml);
        if (loaded == null) {
            return new PluginResolver(root);
        }
        Map<String, Object> doc = asMap(loaded, "cordis config root");
        Map<String, Object> pluginsMap = asMap(doc.get("plugins"), "'plugins'");
        // 成功路径将活跃 resolver 的所有权交给调用方，失败路径在 catch 中关闭。
        @SuppressWarnings("resource")
        PluginResolver resolver = new PluginResolver(root);
        try {
            for (Map.Entry<String, Object> entry : pluginsMap.entrySet()) {
                String name = String.valueOf(entry.getKey());
                Map<String, Object> def = asMap(entry.getValue(), "plugins." + name);
                if (!enabled(def)) {
                    continue;
                }
                Object className = def.get("className");
                if (className == null || String.valueOf(className).isBlank()) {
                    throw new CordisException("plugins." + name + " is missing 'className'");
                }
                resolver.register(instantiate(String.valueOf(className), name, def));
            }
            return resolver.resolve();
        } catch (Throwable failure) {
            // 失败时回滚已激活插件并注销 resolver；catch Throwable 以覆盖 Error 路径。
            try {
                resolver.rollback();
            } catch (Throwable rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
            }
            try {
                resolver.close();
            } catch (Throwable closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    /** 配置节点必须为映射；null 视为空映射 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value, String what) {
        if (value == null) {
            return Map.of();
        }
        if (!(value instanceof Map)) {
            throw new CordisException(what + " must be a mapping, but was "
                    + value.getClass().getSimpleName());
        }
        return (Map<String, Object>) value;
    }

    private static boolean enabled(Map<String, Object> def) {
        Object value = def.getOrDefault("enabled", Boolean.TRUE);
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }

    private static Plugin instantiate(String className, String configName, Map<String, Object> def) {
        boolean allowed = false;
        for (String prefix : ALLOWED_PACKAGES) {
            if (className.equals(prefix) || className.startsWith(prefix + ".")) {
                allowed = true;
                break;
            }
        }
        if (!allowed) {
            throw new CordisException("Plugin class is not allowed by configuration whitelist: "
                    + className + " (allowed packages: " + ALLOWED_PACKAGES + ")");
        }
        try {
            Class<?> clazz = Class.forName(className, true,
                    Thread.currentThread().getContextClassLoader());
            if (!Plugin.class.isAssignableFrom(clazz)) {
                throw new CordisException("Configured class is not a Plugin: " + className);
            }
            // 只实例化 public 无参构造器
            Constructor<?> ctor = clazz.getConstructor();
            Plugin plugin = (Plugin) ctor.newInstance();
            // 以配置覆盖名称、依赖、提供，并向 ConfigAware 注入 options
            List<String> inject = toStrings(def.get("inject"));
            List<String> provides = toStrings(def.get("provides"));
            Map<String, Object> options = asMap(def.get("options"), "plugins." + configName + ".options");
            return new ConfiguredPlugin(plugin, configName, inject, provides, options);
        } catch (CordisException e) {
            throw e;
        } catch (Exception e) {
            throw new CordisException("Failed to instantiate plugin: " + className, e);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> toStrings(Object value) {
        if (value == null) {
            return List.of();
        }
        if (value instanceof List) {
            List<String> result = new ArrayList<>();
            for (Object o : (List<Object>) value) {
                result.add(String.valueOf(o));
            }
            return result;
        }
        return List.of(String.valueOf(value));
    }

    /** 配置感知插件：可读取 options */
    public interface ConfigAware {
        void configure(Map<String, Object> options);
    }

    /** 包装插件：以配置覆盖 name/inject/provides，并注入 options */
    private static final class ConfiguredPlugin implements Plugin {
        private final Plugin delegate;
        private final String name;
        private final List<String> inject;
        private final List<String> provides;

        ConfiguredPlugin(Plugin delegate, String name, List<String> inject,
                         List<String> provides, Map<String, Object> options) {
            this.delegate = delegate;
            this.name = name;
            this.inject = inject.isEmpty() ? delegate.inject() : inject;
            this.provides = provides.isEmpty() ? delegate.provides() : provides;
            if (delegate instanceof ConfigAware) {
                ((ConfigAware) delegate).configure(options);
            }
        }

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
            delegate.apply(ctx);
        }
    }
}
