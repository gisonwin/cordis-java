package com.cordis;

import com.cordis.config.ConfigLoader;
import com.cordis.config.CordisConfigLoader;
import com.cordis.exception.CordisException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigLoaderTest {

    private static final String YAML = """
            plugins:
              fixture:
                className: com.example.fixture.FixturePlugin
                provides: [fixture]
            """;

    @Test
    void instanceLoaderWhitelistIsIsolatedFromProcessGlobal() {
        // 确保进程级白名单不含外部测试包
        assertFalse(CordisConfigLoader.allowedPackages().contains("com.example.fixture"));

        ConfigLoader loader = new ConfigLoader();
        assertFalse(loader.allowedPackages().contains("com.example.fixture"));

        Context root = new Context();
        assertThrows(CordisException.class, () -> loader.load(root, YAML));
        assertTrue(root.children().isEmpty());

        // 放行仅作用于本实例，不影响进程级默认加载器
        loader.allowPackages("com.example.fixture");
        assertTrue(loader.allowedPackages().contains("com.example.fixture"));
        assertFalse(CordisConfigLoader.allowedPackages().contains("com.example.fixture"));

        Context loaded = new Context();
        try (PluginResolver resolver = loader.load(loaded, YAML)) {
            assertTrue(loaded.resolveOptional("fixture").isPresent());
            assertTrue(resolver.isActivated("fixture"));
        }
        assertFalse(CordisConfigLoader.allowedPackages().contains("com.example.fixture"));

        // 进程级静态加载器仍然拒绝该外部包
        Context global = new Context();
        assertThrows(CordisException.class, () -> CordisConfigLoader.load(global, YAML));
        assertTrue(global.children().isEmpty());

        // 内核包始终允许
        assertTrue(loader.allowedPackages().contains("com.cordis"));
        assertTrue(CordisConfigLoader.allowedPackages().contains("com.cordis"));
    }

    @Test
    void independentLoadersDoNotShareWhitelist() {
        ConfigLoader first = new ConfigLoader();
        ConfigLoader second = new ConfigLoader();
        first.allowPackages("com.example.fixture");

        assertTrue(first.allowedPackages().contains("com.example.fixture"));
        assertFalse(second.allowedPackages().contains("com.example.fixture"));

        assertThrows(CordisException.class,
                () -> second.load(new Context(), YAML));
        assertTrue(first.allowedPackages().contains("com.example.fixture"));
    }

    @Test
    void disallowPackagesKeepsKernelPackage() {
        ConfigLoader loader = new ConfigLoader();
        loader.allowPackages("com.example.fixture");
        loader.disallowPackages("com.example.fixture", "com.cordis");

        assertFalse(loader.allowedPackages().contains("com.example.fixture"));
        assertTrue(loader.allowedPackages().contains("com.cordis"));
    }
}
