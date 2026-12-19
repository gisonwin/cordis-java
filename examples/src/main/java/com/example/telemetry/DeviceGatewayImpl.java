package com.example.telemetry;

import com.cordis.Context;

/**
 * 网关契约实现。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class DeviceGatewayImpl implements DeviceGateway {

    private final DeviceStore store;
    private final TelemetryService telemetry;
    private final Context ctx;

    public DeviceGatewayImpl(DeviceStore store, TelemetryService telemetry, Context ctx) {
        this.store = store;
        this.telemetry = telemetry;
        this.ctx = ctx;
    }

    @Override
    public String status(String deviceId) {
        if (!store.exists(deviceId)) {
            return "unknown:" + deviceId;
        }
        int value = telemetry.latest(deviceId);
        String level = value >= telemetry.threshold() ? "alert" : "ok";
        return telemetry.label() + ":" + deviceId + ":" + value + ":" + level;
    }

    @Override
    public boolean setReading(String deviceId, int value) {
        if (!store.exists(deviceId)) {
            return false;
        }
        telemetry.record(deviceId, value);
        ctx.emit("telemetry.reading", new TelemetryReading(deviceId, value));
        return true;
    }
}
