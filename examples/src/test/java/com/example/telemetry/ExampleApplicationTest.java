package com.example.telemetry;

import com.cordis.Context;
import com.cordis.PluginResolver;
import com.cordis.config.ConfigReloader;
import com.cordis.config.CordisConfigLoader;
import com.cordis.exception.CordisException;
import com.cordis.proto.StubFactory;
import com.cordis.transport.LocalTransport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 示例应用集成测试：验证外部包通过公开 API 加载插件、调用 stub、级联卸载与热重载。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class ExampleApplicationTest {

    @BeforeEach
    void allowExamplePackage() {
        CordisConfigLoader.allowPackages("com.example");
    }

    @Test
    void applicationRunsReferencePluginsThroughPublicApi() {
        String output = TelemetryApplication.run(new String[0]);

        assertTrue(output.contains("pluginsActivated=true"));
        assertTrue(output.contains("devices=[dev-1, dev-2]"));
        assertTrue(output.contains("statusBefore=telemetry:dev-1:-1:ok"));
        assertTrue(output.contains("setReadingAccepted=true"));
        assertTrue(output.contains("statusAfter=telemetry:dev-1:72:alert"));
        assertTrue(output.contains("telemetryRecords=1"));
        assertTrue(output.contains("events=[TelemetryReading[deviceId=dev-1, value=72]]"));
        assertTrue(output.contains("gatewayUnloaded=true"));
        assertTrue(output.contains("storeClosed=true"));
        assertTrue(output.contains("telemetryClosed=true"));
    }

    @Test
    void unloadingTelemetryCascadesToGatewayAndPreservesStore() {
        Context root = new Context();
        PluginResolver resolver = CordisConfigLoader.loadFromClasspath(root, "cordis.yml");
        DeviceStore store = root.resolve("deviceStore");
        TelemetryService telemetry = root.resolve("telemetryService");
        DeviceGateway gateway = new StubFactory(new LocalTransport(root)).stub(DeviceGateway.class);
        try {
            assertTrue(resolver.isActivated("deviceStore"));
            assertTrue(resolver.isActivated("telemetry"));
            assertTrue(resolver.isActivated("gateway"));
            assertTrue(gateway.setReading("dev-2", 65));
            assertEquals(1, telemetry.records());
            assertEquals("telemetry:dev-2:65:alert", gateway.status("dev-2"));

            resolver.unload("telemetry");
            assertFalse(resolver.isActivated("telemetry"));
            assertFalse(resolver.isActivated("gateway"));
            assertTrue(telemetry.isClosed());
            assertTrue(resolver.isActivated("deviceStore"));
            assertFalse(store.isClosed());
            assertThrows(CordisException.class, () -> gateway.status("dev-2"));
        } finally {
            resolver.close();
            root.dispose();
        }
        assertTrue(store.isClosed());
    }

    @Test
    void reloadRebuildsGenerationAndClosesPreviousResources(@TempDir Path dir) throws Exception {
        Path yml = dir.resolve("cordis.yml");
        Files.writeString(yml, yaml("old", 1), StandardCharsets.UTF_8);
        Context root = new Context();
        ConfigReloader reloader = new ConfigReloader(root, yml, 60_000);
        DeviceStore firstStore = null;
        DeviceStore secondStore = null;
        try {
            assertTrue(reloader.reloadNow());
            assertEquals(1, reloader.generation());
            Context firstScope = reloader.currentScope();
            assertNotNull(firstScope);
            firstStore = (DeviceStore) firstScope.resolve("deviceStore");
            assertEquals(List.of("old-1"), firstStore.devices());

            Files.writeString(yml, yaml("new", 2), StandardCharsets.UTF_8);
            assertTrue(reloader.reloadNow());
            assertEquals(2, reloader.generation());
            assertTrue(firstStore.isClosed());

            Context secondScope = reloader.currentScope();
            assertNotNull(secondScope);
            secondStore = (DeviceStore) secondScope.resolve("deviceStore");
            assertEquals(List.of("new-1", "new-2"), secondStore.devices());
            assertFalse(secondStore.isClosed());
            DeviceGateway gateway = new StubFactory(new LocalTransport(secondScope)).stub(DeviceGateway.class);
            assertTrue(gateway.setReading("new-1", 88));
            assertEquals("telemetry:new-1:88:alert", gateway.status("new-1"));
        } finally {
            reloader.close();
            root.dispose();
        }
        assertTrue(firstStore != null && firstStore.isClosed());
        assertTrue(secondStore != null && secondStore.isClosed());
    }

    private static String yaml(String prefix, int seedCount) {
        return """
                plugins:
                  deviceStore:
                    className: com.example.telemetry.DeviceStorePlugin
                    provides: [deviceStore]
                    options:
                      prefix: %s
                      seedCount: %d
                  telemetry:
                    className: com.example.telemetry.TelemetryPlugin
                    inject: [deviceStore]
                    provides: [telemetryService]
                    options:
                      label: telemetry
                      threshold: 50
                  gateway:
                    className: com.example.telemetry.GatewayPlugin
                    inject: [telemetryService, deviceStore]
                    provides: [example.telemetry.v1.DeviceGateway]
                """.formatted(prefix, seedCount);
    }
}
