package com.cordis;

import com.cordis.exception.CordisException;
import com.cordis.hot.PluginClassLoader;
import com.cordis.hot.PluginHotReloader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 插件级 ClassLoader 与代码热重载测试。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class PluginHotReloaderTest {

    @Test
    void reloadReplacesChangedPluginClassAndFailureKeepsOldRunning(@TempDir Path dir) throws Exception {
        Path sourceDir = dir.resolve("src");
        Path classesDir = Files.createDirectories(dir.resolve("classes"));
        compilePlugin(classesDir, sourceDir, "V1", false);

        Context root = new Context();
        PluginResolver resolver = new PluginResolver(root);
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        try (PluginHotReloader reloader = new PluginHotReloader(root, resolver, 50_000L)) {
            reloader.onError(errors::add);
            reloader.add("greeter", "hotplugin.GreeterPlugin", classesDir);
            reloader.start();

            assertTrue(resolver.isActivated("greeter"));
            assertEquals("V1", root.resolve("greeting"));
            assertEquals(1, reloader.openLoaderCount());
            Context originalCtx = resolver.contextOf("greeter");

            compilePlugin(classesDir, sourceDir, "V2", false);
            assertTrue(reloader.reloadNow("greeter"));
            assertEquals("V2", root.resolve("greeting"));
            assertSame(originalCtx, resolver.contextOf("greeter"),
                    "代码热替换应复用原插件 Context");
            assertTrue(resolver.isActivated("greeter"));
            assertEquals(1, reloader.openLoaderCount(), "替换后旧类加载器应关闭，仅保留新加载器");
            assertFalse(reloader.reloadNow("greeter"), "指纹未变化不应重复重载");

            compilePlugin(classesDir, sourceDir, "V3", true);
            assertFalse(reloader.reloadNow("greeter"), "新版本 apply 失败应返回 false");
            assertEquals("V2", root.resolve("greeting"), "失败时应恢复旧版本继续运行");
            assertTrue(resolver.isActivated("greeter"));
            assertSame(originalCtx, resolver.contextOf("greeter"),
                    "失败回滚应保留原插件 Context");
            assertEquals(1, reloader.openLoaderCount(), "失败的新加载器应被关闭，旧加载器保留");
            assertEquals(1, errors.size());
            assertNotNull(reloader.lastError());

            compilePlugin(classesDir, sourceDir, "V4", false);
            assertTrue(reloader.reloadNow("greeter"));
            assertEquals("V4", root.resolve("greeting"));
            assertEquals(1, reloader.openLoaderCount());
        }
        assertFalse(resolver.isActivated("greeter"));
        assertNull(resolver.contextOf("greeter"));
        root.dispose();
    }

    @Test
    void pollingDetectsClassChangeAndAppliesNewVersion(@TempDir Path dir) throws Exception {
        Path sourceDir = dir.resolve("src");
        Path classesDir = Files.createDirectories(dir.resolve("classes"));
        compilePlugin(classesDir, sourceDir, "V1", false);

        Context root = new Context();
        PluginResolver resolver = new PluginResolver(root);
        try (PluginHotReloader reloader = new PluginHotReloader(root, resolver, 60L)) {
            reloader.add("greeter", "hotplugin.GreeterPlugin", classesDir);
            reloader.start();
            assertEquals("V1", root.resolve("greeting"));

            compilePlugin(classesDir, sourceDir, "V2", false);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!"V2".equals(root.resolveOptional("greeting").orElse(null))
                    && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertEquals("V2", root.resolve("greeting"), "轮询应自动加载并应用新类");
            assertNull(reloader.lastError());
        }
        root.dispose();
    }

    @Test
    void validatesSourcesAndRejectsUseAfterClose(@TempDir Path dir) {
        Context root = new Context();
        PluginResolver resolver = new PluginResolver(root);
        Path classesDir = dir.resolve("classes");
        PluginHotReloader reloader = new PluginHotReloader(root, resolver, 1000L);
        reloader.add("p", "x.Y", classesDir);

        assertThrows(IllegalArgumentException.class, () -> reloader.add("p", "x.Z", classesDir));
        assertThrows(IllegalArgumentException.class,
                () -> reloader.add("q", "x.Z"));
        assertThrows(CordisException.class, () -> reloader.reloadNow("nope"));

        reloader.close();
        assertThrows(CordisException.class, () -> reloader.reloadNow("p"));
        assertThrows(CordisException.class, () -> reloader.add("r", "x.Y", classesDir));
        root.dispose();
    }

    @Test
    void addAfterStartLoadsImmediatelyAndInjectsValidatedOptions(@TempDir Path dir) throws Exception {
        Path sourceDir = dir.resolve("src");
        Path classesDir = Files.createDirectories(dir.resolve("classes"));
        Path sourceFile = sourceDir.resolve("hotplugin/ConfigGreeterPlugin.java");
        Files.createDirectories(sourceFile.getParent());
        Files.writeString(sourceFile, """
                package hotplugin;
                import com.cordis.ConfigSchema;
                import com.cordis.Context;
                import com.cordis.Plugin;
                import com.cordis.config.CordisConfigLoader.ConfigAware;
                import java.util.List;
                import java.util.Map;
                public class ConfigGreeterPlugin implements Plugin, ConfigSchema, ConfigAware {
                    private String prefix = "default";
                    public String name() { return "cfg"; }
                    public List<String> provides() { return List.of("greeting"); }
                    public Map<String, Object> validate(Map<String, Object> options) {
                        Object value = options.get("prefix");
                        if (value == null || String.valueOf(value).isBlank()) {
                            throw new IllegalArgumentException("prefix required");
                        }
                        return Map.of("prefix", String.valueOf(value));
                    }
                    public void configure(Map<String, Object> options) {
                        prefix = String.valueOf(options.get("prefix"));
                    }
                    public void apply(Context ctx) {
                        ctx.provide("greeting", prefix + ":ok");
                    }
                }
                """, StandardCharsets.UTF_8);
        compileFiles(classesDir, sourceFile);

        Context root = new Context();
        PluginResolver resolver = new PluginResolver(root);
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        try (PluginHotReloader reloader = new PluginHotReloader(root, resolver, 50_000L)) {
            reloader.onError(errors::add);
            reloader.start();
            reloader.add("cfg", "hotplugin.ConfigGreeterPlugin",
                    Map.of("prefix", "hello"), classesDir);
            assertTrue(resolver.isActivated("cfg"), "start 后 add 应立即加载");
            assertEquals("hello:ok", root.resolve("greeting"));
            assertEquals(1, reloader.openLoaderCount());

            // 配置校验失败：不激活、记录错误进入 onError 通道
            reloader.add("badcfg", "hotplugin.ConfigGreeterPlugin",
                    Map.of("prefix", " "), classesDir);
            assertFalse(resolver.isActivated("badcfg"));
            assertEquals(1, errors.size());
            assertNotNull(reloader.lastError());
            assertEquals(1, reloader.openLoaderCount(), "失败的新加载器应被关闭");
        }
        root.dispose();
    }

    @Test
    void fileFilterIsolatesFingerprintsInSharedClassesDirectory(@TempDir Path dir) throws Exception {
        Path sourceDir = dir.resolve("src");
        Path classesDir = Files.createDirectories(dir.resolve("classes"));
        Path sourceA = sourceDir.resolve("hotplugin/FilterA.java");
        Path sourceB = sourceDir.resolve("hotplugin/FilterB.java");
        Files.createDirectories(sourceA.getParent());
        Files.writeString(sourceA, filterPluginSource("FilterA", "svcA", "A1"),
                StandardCharsets.UTF_8);
        Files.writeString(sourceB, filterPluginSource("FilterB", "svcB", "B1"),
                StandardCharsets.UTF_8);
        compileFiles(classesDir, sourceA, sourceB);

        Context root = new Context();
        PluginResolver resolver = new PluginResolver(root);
        try (PluginHotReloader reloader = new PluginHotReloader(root, resolver, 50_000L)) {
            reloader.addFiltered("a", "hotplugin.FilterA", Map.of(),
                    file -> file.getFileName().toString().equals("FilterA.class"), classesDir);
            reloader.addFiltered("b", "hotplugin.FilterB", Map.of(),
                    file -> file.getFileName().toString().equals("FilterB.class"), classesDir);
            reloader.start();
            assertEquals("A1", root.resolve("svcA"));
            assertEquals("B1", root.resolve("svcB"));
            assertEquals(2, reloader.openLoaderCount());

            // 只改 A 源码并重新编译，B 的过滤指纹应保持不变
            Files.writeString(sourceA, filterPluginSource("FilterA", "svcA", "A2"),
                    StandardCharsets.UTF_8);
            compileFiles(classesDir, sourceA);
            assertTrue(reloader.reloadNow("a"));
            assertEquals("A2", root.resolve("svcA"));
            assertFalse(reloader.reloadNow("b"),
                    "共享目录中与 B 无关的文件变化不应触发 B 重载");
            assertEquals("B1", root.resolve("svcB"));
            assertEquals(2, reloader.openLoaderCount());
        }
        root.dispose();
    }

    private static String filterPluginSource(String className, String service, String value) {
        return """
                package hotplugin;
                import com.cordis.Context;
                import com.cordis.Plugin;
                import java.util.List;
                public class %s implements Plugin {
                    public String name() { return "%s"; }
                    public List<String> provides() { return List.of("%s"); }
                    public void apply(Context ctx) {
                        ctx.provide("%s", "%s");
                    }
                }
                """.formatted(className, className, service, service, value);
    }

    private static void compileFiles(Path classesDir, Path... sourceFiles) throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "代码热重载测试需要 JDK 编译器");
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        List<String> args = new java.util.ArrayList<>();
        args.add("-proc:none");
        args.add("-nowarn");
        args.add("-classpath");
        args.add(kernelClasspath());
        args.add("-d");
        args.add(classesDir.toString());
        for (Path sourceFile : sourceFiles) {
            args.add(sourceFile.toString());
        }
        int exit = compiler.run(null, null, err, args.toArray(new String[0]));
        assertEquals(0, exit, "插件编译失败: " + err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void closedPluginClassLoaderIsCollectible() throws Exception {
        Path dir = java.nio.file.Files.createTempDirectory("cordis-loader-gc-");
        Path sourceDir = dir.resolve("src");
        Path classesDir = Files.createDirectories(dir.resolve("classes"));
        compilePlugin(classesDir, sourceDir, "V1", false);

        WeakReference<ClassLoader> ref = loadAndClose(classesDir);
        for (int i = 0; i < 80 && ref.get() != null; i++) {
            System.gc();
            Thread.sleep(25);
        }
        assertNull(ref.get(), "关闭后的插件类加载器应可被 GC 回收");
    }

    private static WeakReference<ClassLoader> loadAndClose(Path classesDir) throws Exception {
        PluginClassLoader loader = new PluginClassLoader(Plugin.class.getClassLoader(), classesDir);
        Class<?> clazz = Class.forName("hotplugin.GreeterPlugin", true, loader);
        Object instance = clazz.getConstructor().newInstance();
        assertTrue(instance instanceof Plugin);
        WeakReference<ClassLoader> ref = new WeakReference<>(loader);
        loader.close();
        assertTrue(loader.isClosed());
        return ref;
    }

    private static void compilePlugin(Path classesDir, Path sourceDir, String version, boolean explode)
            throws Exception {
        Path sourceFile = sourceDir.resolve("hotplugin/GreeterPlugin.java");
        Files.createDirectories(sourceFile.getParent());
        Files.writeString(sourceFile, pluginSource(version, explode), StandardCharsets.UTF_8);

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "代码热重载测试需要 JDK 编译器");
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit = compiler.run(null, null, err,
                "-proc:none",
                "-nowarn",
                "-classpath", kernelClasspath(),
                "-d", classesDir.toString(),
                sourceFile.toString());
        assertEquals(0, exit, "插件编译失败: " + err.toString(StandardCharsets.UTF_8));
    }

    private static String kernelClasspath() throws Exception {
        return String.join(java.io.File.pathSeparator,
                codeSource(Context.class),
                codeSource(com.cordis.config.CordisConfigLoader.class));
    }

    private static String codeSource(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource()
                .getLocation().toURI()).toString();
    }

    private static String pluginSource(String version, boolean explode) {
        String body = explode
                ? "throw new IllegalStateException(\"boom-" + version + "\");"
                : "ctx.provide(\"greeting\", \"" + version + "\");\n"
                + "        ctx.effect(\"greeter-close\", () -> {});";
        return """
                package hotplugin;
                import com.cordis.Context;
                import com.cordis.Plugin;
                import java.util.List;
                public class GreeterPlugin implements Plugin {
                    public String name() { return "not-the-slot"; }
                    public List<String> provides() { return List.of("greeting"); }
                    public void apply(Context ctx) {
                        %s
                    }
                }
                """.formatted(body);
    }
}
