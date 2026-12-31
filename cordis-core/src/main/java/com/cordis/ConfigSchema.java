package com.cordis;

import java.util.Map;

/**
 * 插件配置校验器（类似 Standard Schema 的简化 Java 形态）。
 *
 * <p>在插件激活前校验并规范化 YAML/Map 配置；校验失败应抛出
 * {@link com.cordis.exception.ConfigValidationException} 或 {@link com.cordis.exception.CordisException}。</p>
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
@FunctionalInterface
public interface ConfigSchema {

    /**
     * 校验并返回规范化后的配置映射。
     *
     * @param options 原始配置，永不为 null
     * @return 规范化后的配置，不能为 null
     */
    Map<String, Object> validate(Map<String, Object> options);
}
