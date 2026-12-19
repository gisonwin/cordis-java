package com.example.telemetry;

import com.cordis.Context;
import com.cordis.Plugin;
import com.cordis.config.CordisConfigLoader.ConfigAware;

import java.util.List;
import java.util.Map;

/**
 * 遥测插件：演示 Plugin、inject/provides、effect 清理与配置注入。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class TelemetryPlugin implements Plugin, ConfigAware {

    private String label = "telemetry";
    private int threshold = 50;

    @Override
    public String name() {
        return "telemetry";
    }

    @Override
    public List<String> inject() {
        return List.of("deviceStore");
    }

    @Override
    public List<String> provides() {
        return List.of("telemetryService");
    }

    @Override
    public void configure(Map<String, Object> options) {
        Object configuredLabel = options.get("label");
        if (configuredLabel != null) {
            label = String.valueOf(configuredLabel);
        }
        Object configuredThreshold = options.get("threshold");
        if (configuredThreshold instanceof Number number) {
            threshold = number.intValue();
        } else if (configuredThreshold != null) {
            threshold = Integer.parseInt(String.valueOf(configuredThreshold));
        }
    }

    @Override
    public void apply(Context ctx) {
        DeviceStore store = ctx.resolve("deviceStore");
        TelemetryService telemetry = new TelemetryService(store, label, threshold);
        ctx.provide("telemetryService", telemetry);
        ctx.effect("telemetry-session", telemetry::close);
    }
}
