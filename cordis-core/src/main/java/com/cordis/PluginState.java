package com.cordis;

/**
 * 插件生命周期状态（同步简化版 Cordis Fiber 状态机）。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public enum PluginState {
    /** 未注册 */
    UNREGISTERED,
    /** 已注册但未激活（依赖未满足） */
    PENDING,
    /** 正在校验配置（更新/待激活插件） */
    VALIDATING,
    /** 正在执行 apply/ready */
    LOADING,
    /** 已激活并对外提供服务 */
    ACTIVE,
    /** 正在应用在线配置更新 */
    UPDATING,
    /** 正在撤销 effect/释放作用域 */
    UNLOADING,
    /** 已注册但激活/替换失败，可重试 */
    FAILED,
    /** 所属根作用域已释放 */
    DISPOSED
}
