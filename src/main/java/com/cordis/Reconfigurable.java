package com.cordis;

import java.util.Map;

/**
 * 支持原地响应配置更新的插件钩子。
 *
 * <p>由 {@link PluginResolver#updateConfig(String, Map)} 在配置通过 schema 校验后调用，
 * 入参为规范化后的配置深拷贝。返回 true 表示已原地生效（不重启 Context/保留状态）；
 * 返回 false 表示需要走 withConfig + replaceOrRollback 重启回退。
 * 钩子应在失败时抛异常且尽量保持自事务性（抛异常后由调用方决定状态）。</p>
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
@FunctionalInterface
public interface Reconfigurable {

    boolean onConfigUpdate(Map<String, Object> validatedOptions);
}
