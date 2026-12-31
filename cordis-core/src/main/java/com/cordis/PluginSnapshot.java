package com.cordis;

/**
 * 插件生命周期快照（状态、当前实现、Context 与失败原因）。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public record PluginSnapshot(String name, PluginState state, Plugin plugin,
                             Context context, Throwable failure) {
}
