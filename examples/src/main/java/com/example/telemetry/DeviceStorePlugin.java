package com.example.telemetry;

import com.cordis.Context;
import com.cordis.ServicePlugin;
import com.cordis.config.CordisConfigLoader.ConfigAware;

import java.util.List;
import java.util.Map;

/**
 * 设备存储插件：演示 ServicePlugin 生命周期、ConfigAware 和 provides。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class DeviceStorePlugin extends ServicePlugin implements ConfigAware {

    private String prefix = "dev";
    private int seedCount = 2;
    private InMemoryDeviceStore store;

    public DeviceStorePlugin() {
        super("deviceStore");
    }

    @Override
    public List<String> provides() {
        return List.of("deviceStore");
    }

    @Override
    public void configure(Map<String, Object> options) {
        Object configuredPrefix = options.get("prefix");
        if (configuredPrefix != null) {
            prefix = String.valueOf(configuredPrefix);
        }
        Object configuredSeedCount = options.get("seedCount");
        if (configuredSeedCount instanceof Number number) {
            seedCount = number.intValue();
        } else if (configuredSeedCount != null) {
            seedCount = Integer.parseInt(String.valueOf(configuredSeedCount));
        }
    }

    @Override
    protected void setup(Context ctx) {
        InMemoryDeviceStore created = new InMemoryDeviceStore();
        for (int i = 1; i <= seedCount; i++) {
            created.register(prefix + "-" + i);
        }
        store = created;
        ctx.provide("deviceStore", created);
    }

    @Override
    public void stop(Context ctx) {
        if (store != null) {
            store.close();
        }
    }
}
