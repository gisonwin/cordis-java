package com.example.telemetry;

import com.cordis.Context;
import com.cordis.PluginResolver;
import com.cordis.config.CordisConfigLoader;
import com.cordis.proto.StubFactory;
import com.cordis.transport.LocalTransport;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 示例应用入口：从配置加载插件，通过公开 Stub API 调用契约，再演示卸载和资源回收。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class TelemetryApplication {

    public static void main(String[] args) {
        System.out.print(run(args));
    }

    public static String run(String[] args) {
        CordisConfigLoader.allowPackages("com.example");
        Context root = new Context();
        PluginResolver resolver;
        try {
            resolver = args.length > 0
                    ? CordisConfigLoader.load(root, Path.of(args[0]))
                    : CordisConfigLoader.loadFromClasspath(root, "cordis.yml");
        } catch (RuntimeException e) {
            root.dispose();
            throw e;
        }

        StringBuilder out = new StringBuilder();
        DeviceStore store = null;
        TelemetryService telemetry = null;
        try {
            store = root.resolve("deviceStore");
            telemetry = root.resolve("telemetryService");
            List<String> events = new ArrayList<>();
            root.on("telemetry.reading", payload -> events.add(String.valueOf(payload)));

            DeviceGateway gateway = new StubFactory(new LocalTransport(root)).stub(DeviceGateway.class);
            boolean loaded = resolver.isActivated("deviceStore")
                    && resolver.isActivated("telemetry")
                    && resolver.isActivated("gateway");
            out.append("pluginsActivated=").append(loaded).append('\n');
            out.append("devices=").append(store.devices()).append('\n');
            out.append("statusBefore=").append(gateway.status("dev-1")).append('\n');
            out.append("setReadingAccepted=").append(gateway.setReading("dev-1", 72)).append('\n');
            out.append("statusAfter=").append(gateway.status("dev-1")).append('\n');
            out.append("telemetryRecords=").append(telemetry.records()).append('\n');
            out.append("events=").append(events).append('\n');

            resolver.unload("gateway");
            out.append("gatewayUnloaded=").append(!resolver.isActivated("gateway")).append('\n');
        } finally {
            try {
                resolver.close();
            } catch (Throwable t) {
                out.append("resolverCloseError=").append(t).append('\n');
            }
            try {
                root.dispose();
            } catch (Throwable t) {
                out.append("disposeError=").append(t).append('\n');
            }
        }
        if (store != null) {
            out.append("storeClosed=").append(store.isClosed()).append('\n');
        }
        if (telemetry != null) {
            out.append("telemetryClosed=").append(telemetry.isClosed()).append('\n');
        }
        return out.toString();
    }
}
