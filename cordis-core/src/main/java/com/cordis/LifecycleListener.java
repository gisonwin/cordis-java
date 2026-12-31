package com.cordis;

/**
 * 插件生命周期与错误观察者。回调中的异常会被转发到统一错误通道（忽略以免递归），
 * 不影响插件状态变更。
 *
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public interface LifecycleListener {

    /** 插件注册（含首次加载与覆盖注册） */
    default void onRegistered(String pluginName, Plugin plugin) {
    }

    /** 插件生命周期状态变化 */
    default void onStateChanged(String pluginName, PluginState from, PluginState to) {
    }

    /** 插件实现被成功替换（replace / replaceOrRollback / updateConfig 提交时） */
    default void onReplaced(String pluginName, Plugin previous, Plugin replacement) {
    }

    /** 插件配置在线更新成功（原地 reconfigure 或回退重启） */
    default void onUpdated(String pluginName, Plugin plugin) {
    }

    /** 插件被 restart（重启当前实现） */
    default void onRestarted(String pluginName) {
    }

    /** 插件被卸载并移出注册表 */
    default void onUnloaded(String pluginName, Plugin previous) {
    }

    /** 统一错误通道：激活/替换/配置校验/卸载失败与监听器异常 */
    default void onError(String pluginName, Throwable error) {
    }
}
