package com.example.plugin;

import com.cordis.Context;
import com.cordis.PluginResolver;
import com.cordis.config.CordisConfigLoader;
import com.cordis.exception.CordisException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 模板插件测试：通过 YAML 加载并验证服务解析与卸载清理。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class EchoPluginTest {

    @BeforeEach
    void allowTemplatePackage() {
        CordisConfigLoader.allowPackages("com.example.plugin");
    }

    @Test
    void loadsFromYamlAndCleansUpOnUnload() {
        Context root = new Context();
        PluginResolver resolver = CordisConfigLoader.loadFromClasspath(root, "cordis.yml");
        try {
            EchoService service = root.resolve("echo");
            EchoPlugin plugin = (EchoPlugin) service;
            assertEquals("hi:world", service.echo("world"));
            assertTrue(resolver.isActivated("echo"));

            resolver.unload("echo");
            assertTrue(plugin.isClosed());
            assertThrows(IllegalStateException.class, () -> service.echo("again"));
            assertThrows(CordisException.class, () -> root.resolve("echo"));
        } finally {
            resolver.close();
            root.dispose();
        }
        assertTrue(root.children().isEmpty());
    }
}
