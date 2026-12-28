package com.cordis;

import java.util.Map;

/**
 * 支持在线配置更新的插件形态。
 *
 * <p>通过 {@link PluginResolver#updateConfig(String, Map)} 触发：先校验并基于新配置构造
 * 新插件实例（{@link #withConfig(Map)} 不应修改当前实例），再经热替换原地重启；
 * 校验或应用失败时旧实例保持/恢复运行。</p>
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public interface ConfigurablePlugin extends Plugin {

    /** 当前生效配置的只读快照 */
    Map<String, Object> config();

    /**
     * 基于新配置校验并构造新插件实例，不修改当前实例。
     *
     * @throws com.cordis.exception.CordisException 配置校验或实例化失败
     */
    Plugin withConfig(Map<String, Object> options);

    /**
     * 尝试原地应用已校验配置（默认委托给 {@link Reconfigurable#onConfigUpdate(Map)}）；
     * 返回 true 表示已原地生效无需重启，返回 false 走 {@link #withConfig(Map)} + replaceOrRollback。
     */
    default boolean reconfigure(Map<String, Object> validatedOptions) {
        return this instanceof Reconfigurable reconfigurable
                && reconfigurable.onConfigUpdate(validatedOptions);
    }
}
