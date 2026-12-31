package com.cordis.config;

import com.cordis.Context;
import com.cordis.Plugin;
import com.cordis.PluginResolver;
import com.cordis.exception.CordisException;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 实例级配置加载器：每个实例维护独立的插件包白名单，避免进程级全局可变状态。
 *
 * <p>推荐新代码使用本类（可同时存在多个相互隔离的加载器，分别用于测试/多租户/不同部署）；
 * {@link CordisConfigLoader} 的静态方法保留为进程级默认实例，仅用于向后兼容。</p>
 */
public final class ConfigLoader {

    private static final String KERNEL_PACKAGE = "com.cordis";

    private final CopyOnWriteArrayList<String> allowedPackages =
            new CopyOnWriteArrayList<>(List.of(KERNEL_PACKAGE));

    /** 追加允许的包前缀（末尾点号归一化）；只影响本实例 */
    public ConfigLoader allowPackages(String... prefixes) {
        for (String prefix : prefixes) {
            if (prefix == null || prefix.isBlank()) {
                throw new IllegalArgumentException("package prefix must not be blank");
            }
            String normalized = prefix.endsWith(".")
                    ? prefix.substring(0, prefix.length() - 1) : prefix;
            if (!allowedPackages.contains(normalized)) {
                allowedPackages.add(normalized);
            }
        }
        return this;
    }

    /** 移除已放行包前缀；内核包 {@code com.cordis} 始终保留 */
    public ConfigLoader disallowPackages(String... prefixes) {
        for (String prefix : prefixes) {
            if (prefix == null || prefix.isBlank()) {
                throw new IllegalArgumentException("package prefix must not be blank");
            }
            String normalized = prefix.endsWith(".")
                    ? prefix.substring(0, prefix.length() - 1) : prefix;
            if (!KERNEL_PACKAGE.equals(normalized)) {
                allowedPackages.remove(normalized);
            }
        }
        return this;
    }

    /** 当前实例允许的包前缀快照 */
    public List<String> allowedPackages() {
        return List.copyOf(allowedPackages);
    }

    /** 从文件加载并应用到 Context */
    public PluginResolver load(Context root, Path ymlPath) {
        try {
            String content = Files.readString(ymlPath, StandardCharsets.UTF_8);
            return load(root, content);
        } catch (CordisException e) {
            throw e;
        } catch (Exception e) {
            throw new CordisException("Failed to load cordis config: " + ymlPath, e);
        }
    }

    /** 从 classpath 加载 */
    public PluginResolver loadFromClasspath(Context root, String resource) {
        try (InputStream in = Thread.currentThread().getContextClassLoader()
                .getResourceAsStream(resource)) {
            if (in == null) {
                throw new CordisException("Config resource not found: " + resource);
            }
            return load(root, new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (CordisException e) {
            throw e;
        } catch (Exception e) {
            throw new CordisException("Failed to load config resource: " + resource, e);
        }
    }

    /** 从 YAML 字符串加载并应用；结构非法时抛 CordisException（带具体配置路径） */
    public PluginResolver load(Context root, String yaml) {
        Map<String, Map<String, Object>> pluginsMap = CordisConfigLoader.parsePlugins(yaml);
        @SuppressWarnings("resource")
        PluginResolver resolver = new PluginResolver(root);
        try {
            for (Map.Entry<String, Map<String, Object>> entry : pluginsMap.entrySet()) {
                String name = entry.getKey();
                Map<String, Object> def = entry.getValue();
                if (!CordisConfigLoader.enabled(def)) {
                    continue;
                }
                resolver.register(
                        CordisConfigLoader.instantiateFromDef(name, def, allowedPackages));
            }
            return resolver.resolve();
        } catch (Throwable failure) {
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
}
