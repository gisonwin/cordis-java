package com.example.telemetry;

import com.cordis.Context;
import com.cordis.Plugin;

import java.util.List;

/**
 * 网关插件：注册契约服务，供调用方通过 StubFactory 访问。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class GatewayPlugin implements Plugin {

    public static final String SERVICE = "example.telemetry.v1.DeviceGateway";

    @Override
    public String name() {
        return "gateway";
    }

    @Override
    public List<String> inject() {
        return List.of("telemetryService", "deviceStore");
    }

    @Override
    public List<String> provides() {
        return List.of(SERVICE);
    }

    @Override
    public void apply(Context ctx) {
        DeviceStore store = ctx.resolve("deviceStore");
        TelemetryService telemetry = ctx.resolve("telemetryService");
        ctx.provide(SERVICE, new DeviceGatewayImpl(store, telemetry, ctx));
    }
}
