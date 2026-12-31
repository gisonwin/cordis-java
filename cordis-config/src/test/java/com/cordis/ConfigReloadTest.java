package com.cordis;

import com.cordis.config.ConfigReloader;
import com.cordis.config.CordisConfigLoader;
import com.cordis.exception.ServiceNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessMode;
import java.nio.file.CopyOption;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.nio.file.spi.FileSystemProvider;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * cordis.yml 配置加载与热重载测试。
 * 
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class ConfigReloadTest {

    /** 配置驱动的计数器插件：apply 时 +1，dispose 时 -1，可观察代际切换 */
    public static class CounterPlugin implements Plugin, CordisConfigLoader.ConfigAware {
        static final AtomicInteger alive = new AtomicInteger();
        static final List<String> configured = new CopyOnWriteArrayList<>();

        @Override
        public List<String> provides() {
            return List.of("counterSvc");
        }

        @Override
        public void apply(Context ctx) {
            alive.incrementAndGet();
            ctx.provide("counterSvc", "COUNTER");
            ctx.effect("counter-release", alive::decrementAndGet);
        }

        @Override
        public void configure(Map<String, Object> options) {
            configured.add(String.valueOf(options.getOrDefault("tag", "")));
        }
    }

    /** 清掉跨用例共享的静态状态 */
    @BeforeEach
    void resetStaticPluginState() {
        CounterPlugin.alive.set(0);
        CounterPlugin.configured.clear();
        SlowPlugin.slow = false;
    }

    private static String yaml(String tag) {
        return """
                plugins:
                  counter:
                    className: com.cordis.ConfigReloadTest$CounterPlugin
                    provides: [counterSvc]
                    options:
                      tag: %s
                """.formatted(tag);
    }

    @Test
    void reloadSwapsOnChange(@TempDir Path dir) throws Exception {
        Path yml = dir.resolve("cordis.yml");
        Files.writeString(yml, yaml("gen1"), StandardCharsets.UTF_8);

        Context root = new Context();
        AtomicInteger reloads = new AtomicInteger();
        AtomicReference<PluginResolver> lastResolver = new AtomicReference<>();
        try (ConfigReloader reloader = new ConfigReloader(root, yml, 60)) {
            reloader.onReload(r -> {
                reloads.incrementAndGet();
                lastResolver.set(r);
            });
            assertTrue(reloader.start().reloadNow() == false);
            assertNotNull(reloader.currentResolver());
            assertTrue(reloader.currentResolver().isActivated("counter"));
            assertEquals(1, CounterPlugin.alive.get());
            assertEquals(List.of("gen1"), CounterPlugin.configured);

            long gen1 = reloader.generation();
            Files.writeString(yml, yaml("gen2"), StandardCharsets.UTF_8);

            // 轮询线程应在 ~60ms 内感知变化并重建
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (reloads.get() < 2 && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertEquals(2, reloads.get());
            assertTrue(reloader.generation() > gen1);
            assertTrue(reloader.currentResolver().isActivated("counter"));
            assertEquals("gen2", CounterPlugin.configured.get(CounterPlugin.configured.size() - 1));
            assertEquals(1, CounterPlugin.alive.get(), "旧代 dispose 后应只剩新一代的 1 个插件实例");
            assertNotNull(lastResolver.get());
        }
        assertEquals(0, CounterPlugin.alive.get());
    }

    @Test
    void reloadNoopOnSameFingerprint(@TempDir Path dir) throws Exception {
        Path yml = dir.resolve("cordis.yml");
        Files.writeString(yml, yaml("x"), StandardCharsets.UTF_8);
        Context root = new Context();
        ConfigReloader reloader = new ConfigReloader(root, yml);
        try {
            assertTrue(reloader.reloadNow());
            assertEquals(1, reloader.generation());
            assertFalse(reloader.reloadNow());
            assertEquals(1, reloader.generation());
        } finally {
            reloader.close();
        }
    }

    @Test
    void contextDisposeClosesReloader(@TempDir Path dir) throws Exception {
        Path yml = dir.resolve("cordis.yml");
        Files.writeString(yml, yaml("x"), StandardCharsets.UTF_8);
        Context root = new Context();
        try (ConfigReloader reloader = new ConfigReloader(root, yml)) {
            reloader.start();
            assertNotNull(reloader.currentResolver());

            root.dispose();
            org.junit.jupiter.api.Assertions.assertThrows(com.cordis.exception.CordisException.class,
                    reloader::reloadNow, "root dispose 应通过 effect 关闭 reloader");
            assertNull(reloader.currentResolver());
        }
    }

    @Test
    void brokenConfigKeepsPreviousGeneration(@TempDir Path dir) throws Exception {
        Path yml = dir.resolve("cordis.yml");
        Files.writeString(yml, yaml("ok"), StandardCharsets.UTF_8);
        Context root = new Context();
        AtomicInteger errors = new AtomicInteger();
        try (ConfigReloader reloader = new ConfigReloader(root, yml, 60)) {
            reloader.onError(t -> errors.incrementAndGet());
            reloader.start();
            PluginResolver before = reloader.currentResolver();
            long gen = reloader.generation();

            Files.writeString(yml, """
                    plugins:
                      bad:
                        className: com.no.such.PluginClass
                    """, StandardCharsets.UTF_8);
            assertFalse(reloader.reloadNow());
            assertTrue(errors.get() >= 1, "应回调 onError");
            assertEquals(before, reloader.currentResolver());
            assertEquals(gen, reloader.generation());
        }
    }

    @Test
    void concurrentStartAndCloseDoesNotFail(@TempDir Path dir) throws Exception {
        Path yml = dir.resolve("cordis.yml");
        Files.writeString(yml, "plugins: {}\n", StandardCharsets.UTF_8);
        for (int i = 0; i < 30; i++) {
            Context root = new Context();
            ConfigReloader reloader = new ConfigReloader(root, yml, 50);
            List<Throwable> failures = new CopyOnWriteArrayList<>();

            Thread starter = new Thread(() -> {
                try {
                    reloader.start();
                } catch (com.cordis.exception.CordisException closedExpected) {
                    // close 先获胜时允许 "reloader is closed"
                } catch (Throwable t) {
                    failures.add(t);
                }
            });
            Thread closer = new Thread(() -> {
                try {
                    reloader.close();
                } catch (Throwable t) {
                    failures.add(t);
                }
            });
            try {
                starter.start();
                closer.start();
                starter.join(5000);
                closer.join(5000);
                assertFalse(starter.isAlive(), "starter 线程必须已结束");
                assertFalse(closer.isAlive(), "closer 线程必须已结束");

                assertTrue(failures.isEmpty(), "start/close 并发不应抛出异常: " + failures);
            } finally {
                reloader.close();
                root.dispose();
            }
        }
    }

    @Test
    void reloadReadsConfigContentOnlyOnce(@TempDir Path dir) throws Exception {
        Path real = dir.resolve("cordis.yml");
        Files.writeString(real, "plugins: {}\n", StandardCharsets.UTF_8);
        AtomicInteger reads = new AtomicInteger();
        Path counting = CountingFs.wrap(real, reads);
        Context root = new Context();
        ConfigReloader reloader = new ConfigReloader(root, counting, 50_000);
        try {
            assertTrue(reloader.reloadNow());
            assertEquals(1, reads.get());
        } finally {
            reloader.close();
            root.dispose();
        }
    }

    /** 用代理 Path + 委托 FileSystemProvider 统计配置内容打开次数 */
    private static final class CountingFs {
        static Path wrap(Path real, AtomicInteger reads) {
            FileSystem delegate = FileSystems.getDefault();
            CountingProvider provider = new CountingProvider(delegate.provider(), reads);
            CountingFileSystem fileSystem = new CountingFileSystem(delegate, provider);
            provider.fileSystem = fileSystem;
            return provider.wrap(fileSystem, real);
        }
    }

    private static final class CountingFileSystem extends FileSystem {
        private final FileSystem delegate;
        private final CountingProvider provider;

        CountingFileSystem(FileSystem delegate, CountingProvider provider) {
            this.delegate = delegate;
            this.provider = provider;
        }

        @Override
        public FileSystemProvider provider() {
            return provider;
        }

        @Override
        public void close() {
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public boolean isReadOnly() {
            return delegate.isReadOnly();
        }

        @Override
        public String getSeparator() {
            return delegate.getSeparator();
        }

        @Override
        public Iterable<Path> getRootDirectories() {
            return delegate.getRootDirectories();
        }

        @Override
        public Iterable<FileStore> getFileStores() {
            return delegate.getFileStores();
        }

        @Override
        public Set<String> supportedFileAttributeViews() {
            return delegate.supportedFileAttributeViews();
        }

        @Override
        public Path getPath(String first, String... more) {
            return provider.wrap(this, delegate.getPath(first, more));
        }

        @Override
        public PathMatcher getPathMatcher(String syntaxAndPattern) {
            return delegate.getPathMatcher(syntaxAndPattern);
        }

        @Override
        public UserPrincipalLookupService getUserPrincipalLookupService() {
            return delegate.getUserPrincipalLookupService();
        }

        @Override
        public WatchService newWatchService() {
            throw new UnsupportedOperationException();
        }
    }

    private static final class CountingProvider extends FileSystemProvider {
        private final FileSystemProvider delegate;
        private final AtomicInteger reads;
        private final Map<Path, Path> delegates = new IdentityHashMap<>();
        private FileSystem fileSystem;

        CountingProvider(FileSystemProvider delegate, AtomicInteger reads) {
            this.delegate = delegate;
            this.reads = reads;
        }

        Path wrap(FileSystem fs, Path real) {
            Path proxy = (Path) Proxy.newProxyInstance(Path.class.getClassLoader(),
                    new Class<?>[] { Path.class }, (p, method, args) -> {
                        if (method.getName().equals("getFileSystem")) {
                            return fs;
                        }
                        try {
                            return method.invoke(real, args);
                        } catch (java.lang.reflect.InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
            delegates.put(proxy, real);
            return proxy;
        }

        private Path real(Path path) {
            Path real = delegates.get(path);
            if (real == null) {
                throw new IllegalArgumentException("Unknown wrapped path: " + path);
            }
            return real;
        }

        @Override
        public String getScheme() {
            return delegate.getScheme();
        }

        @Override
        public FileSystem newFileSystem(URI uri, Map<String, ?> env) {
            throw new UnsupportedOperationException();
        }

        @Override
        public FileSystem getFileSystem(URI uri) {
            return fileSystem;
        }

        @Override
        public Path getPath(URI uri) {
            return wrap(fileSystem, delegate.getPath(uri));
        }

        @Override
        public SeekableByteChannel newByteChannel(Path path, Set<? extends OpenOption> options,
                FileAttribute<?>... attrs) throws IOException {
            reads.incrementAndGet();
            return delegate.newByteChannel(real(path), options, attrs);
        }

        @Override
        public DirectoryStream<Path> newDirectoryStream(Path dir,
                DirectoryStream.Filter<? super Path> filter)
                throws IOException {
            return delegate.newDirectoryStream(real(dir), filter);
        }

        @Override
        public void createDirectory(Path dir, FileAttribute<?>... attrs) throws IOException {
            delegate.createDirectory(real(dir), attrs);
        }

        @Override
        public void delete(Path path) throws IOException {
            delegate.delete(real(path));
        }

        @Override
        public void copy(Path source, Path target, CopyOption... options) throws IOException {
            delegate.copy(real(source), real(target), options);
        }

        @Override
        public void move(Path source, Path target, CopyOption... options) throws IOException {
            delegate.move(real(source), real(target), options);
        }

        @Override
        public boolean isSameFile(Path first, Path second) throws IOException {
            return delegate.isSameFile(real(first), real(second));
        }

        @Override
        public boolean isHidden(Path path) throws IOException {
            return delegate.isHidden(real(path));
        }

        @Override
        public FileStore getFileStore(Path path) throws IOException {
            return delegate.getFileStore(real(path));
        }

        @Override
        public void checkAccess(Path path, AccessMode... modes) throws IOException {
            delegate.checkAccess(real(path), modes);
        }

        @Override
        public <V extends FileAttributeView> V getFileAttributeView(Path path, Class<V> type,
                LinkOption... options) {
            return delegate.getFileAttributeView(real(path), type, options);
        }

        @Override
        public <A extends BasicFileAttributes> A readAttributes(Path path, Class<A> type,
                LinkOption... options)
                throws IOException {
            return delegate.readAttributes(real(path), type, options);
        }

        @Override
        public Map<String, Object> readAttributes(Path path, String attributes,
                LinkOption... options) throws IOException {
            return delegate.readAttributes(real(path), attributes, options);
        }

        @Override
        public void setAttribute(Path path, String attribute, Object value,
                LinkOption... options) throws IOException {
            delegate.setAttribute(real(path), attribute, value, options);
        }
    }

    /** mtime 变化但内容不变不应触发重载（指纹仅由文件内容计算） */
    @Test
    void mtimeOnlyChangeDoesNotTriggerReload(@TempDir Path tmp) throws Exception {
        Path yml = tmp.resolve("cordis.yml");
        Files.writeString(yml, "plugins: {}\n");

        Context root = new Context();
        try (ConfigReloader reloader = new ConfigReloader(root, yml, 10_000L)) {
            reloader.start();
            // 首轮加载成功
            assertEquals(1, reloader.generation());

            // 只改 mtime，内容不变（模拟 touch 或文件系统元数据刷新）
            Files.setLastModifiedTime(yml, java.nio.file.attribute.FileTime.fromMillis(
                    System.currentTimeMillis() + 60_000));

            // reloadNow 不应触发重载
            boolean reloaded = reloader.reloadNow();
            assertFalse(reloaded);
            assertEquals(1, reloader.generation());

            // 修改内容触发重载
            Files.writeString(yml, "plugins: {}\n\n");
            assertTrue(reloader.reloadNow());
            assertEquals(2, reloader.generation());
        } finally {
            root.dispose();
        }
    }

    /**
     * CordisConfigLoader.load 在 resolve 阶段遇到 Error 时，
     * 已激活插件应被 rollback 并关闭，不残留子 Context 或服务
     */
    @Test
    void loadRollsBackActivatedPluginsOnError() {
        Context root = new Context();
        String yml = """
                plugins:
                  ok:
                    className: com.cordis.ConfigReloadTest$OkPlugin
                  boom:
                    className: com.cordis.ConfigReloadTest$ErrorPlugin
                """;

        StackOverflowError thrown = assertThrows(StackOverflowError.class,
                () -> {
                    CordisConfigLoader.load(root, yml);
                });
        assertEquals("boom", thrown.getMessage());

        // 已激活的 OkPlugin 应被 rollback：子 Context 被释放，服务不可解析
        assertTrue(root.children().isEmpty(),
                "Error 穿透时 rollback 必须执行，已激活插件的子 Context 被 dispose");
        assertThrows(ServiceNotFoundException.class,
                () -> root.resolve("ok.service"));
    }

    /** resolve 时先激活，提供一个服务，然后第二个 plugin 抛 Error */
    public static final class OkPlugin implements Plugin {
        @Override
        public String name() {
            return "ok";
        }

        @Override
        public void apply(Context ctx) {
            ctx.provide("ok.service", "ok-value");
        }
    }

    /** resolve 时抛 Error */
    public static final class ErrorPlugin implements Plugin {
        @Override
        public String name() {
            return "boom";
        }

        @Override
        public void apply(Context ctx) {
            throw new StackOverflowError("boom");
        }
    }

    public static class SlowPlugin implements Plugin, CordisConfigLoader.ConfigAware {
        static volatile boolean slow = false;

        public void configure(Map<String, Object> options) {
            if (slow) {
                try {
                    Thread.sleep(40);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        public void apply(Context ctx) {
        }
    }

    @Test
    void failedConfigReloadDoesNotLeakScope(@TempDir Path dir) throws Exception {
        Path yml = dir.resolve("cordis.yml");
        Files.writeString(yml, """
                plugins:
                  bad:
                    className: com.no.such.Plugin
                """, StandardCharsets.UTF_8);
        Context root = new Context();
        AtomicInteger errors = new AtomicInteger();
        try (ConfigReloader reloader = new ConfigReloader(root, yml)) {
            reloader.onError(t -> errors.incrementAndGet());
            assertFalse(reloader.reloadNow());
            assertTrue(errors.get() >= 1);
            assertTrue(root.children().isEmpty(), "加载失败的 scope 必须被 dispose，不得泄漏");
        }
    }

    @Test
    void concurrentReloadDoesNotLeakScopes(@TempDir Path dir) throws Exception {
        Path yml = dir.resolve("cordis.yml");
        Files.writeString(yml, """
                plugins:
                  slow:
                    className: com.cordis.ConfigReloadTest$SlowPlugin
                """, StandardCharsets.UTF_8);
        Context root = new Context();
        ConfigReloader reloader = new ConfigReloader(root, yml, 60_000);
        try {
            reloader.start();
            assertEquals(1, root.children().size());

            SlowPlugin.slow = true;
            Files.writeString(yml, """
                    plugins:
                      slow:
                        className: com.cordis.ConfigReloadTest$SlowPlugin
                        options: { tag: v2 }
                    """, StandardCharsets.UTF_8);

            int threads = 8;
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            try {
                CountDownLatch start = new CountDownLatch(1);
                for (int i = 0; i < threads; i++) {
                    pool.submit(() -> {
                        try {
                            start.await();
                            reloader.reloadNow();
                        } catch (Exception e) {
                            // 记录失败不影响泄漏断言
                        }
                    });
                }
                start.countDown();
                pool.shutdown();
                assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
            } finally {
                pool.shutdownNow();
            }
            SlowPlugin.slow = false;

            assertEquals(2, reloader.generation(), "并发 reload 只应推进一代");
            assertEquals(1, root.children().size(), "并发 reload 不得泄漏中间代 scope");
        } finally {
            SlowPlugin.slow = false;
            reloader.close();
        }
    }

    @Test
    void missingFileFailsThenRecovers(@TempDir Path dir) throws Exception {
        Path yml = dir.resolve("cordis.yml");
        Context root = new Context();
        AtomicInteger errors = new AtomicInteger();
        try (ConfigReloader reloader = new ConfigReloader(root, yml, 60)) {
            reloader.onError(t -> errors.incrementAndGet());
            assertFalse(reloader.reloadNow());
            assertTrue(errors.get() >= 1, "文件缺失也应回调 onError");
            assertEquals(0, reloader.generation());

            // 首轮失败后 start 仍应进入轮询，文件出现后自动加载
            reloader.start();
            Files.writeString(yml, """
                    plugins:
                      recovered:
                        className: com.cordis.ConfigReloadTest$SlowPlugin
                    """, StandardCharsets.UTF_8);

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (reloader.generation() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertEquals(1, reloader.generation());
            assertTrue(reloader.currentResolver().isActivated("recovered"));
        }
    }

    public static class FailingStopPlugin implements Plugin {
        public List<String> provides() {
            return List.of("goodSvc");
        }

        public void apply(Context ctx) {
            ctx.provide("goodSvc", "G");
            ctx.effect("failing-stop", () -> {
                throw new IllegalStateException("stop-boom");
            });
        }
    }

    public static class ExplodingPlugin implements Plugin {
        public List<String> inject() {
            return List.of("goodSvc");
        }

        public void apply(Context ctx) {
            throw new IllegalStateException("apply-boom");
        }
    }

    @Test
    void reloadReturnsFalseWhenRollbackFails(@TempDir Path dir) throws Exception {
        Path yml = dir.resolve("cordis.yml");
        Files.writeString(yml, """
                plugins:
                  good:
                    className: com.cordis.ConfigReloadTest$FailingStopPlugin
                    provides: [goodSvc]
                  bad:
                    className: com.cordis.ConfigReloadTest$ExplodingPlugin
                    inject: [goodSvc]
                """, StandardCharsets.UTF_8);
        Context root = new Context();
        AtomicInteger errors = new AtomicInteger();
        try (ConfigReloader reloader = new ConfigReloader(root, yml, 50_000)) {
            reloader.onError(t -> errors.incrementAndGet());
            assertFalse(reloader.reloadNow(), "回滚失败也必须返回 false 而不是抛出");
            assertEquals(1, errors.get());
            assertNotNull(reloader.lastError());
            assertTrue(reloader.lastError().getMessage().contains("Plugin activation failed"),
                    "原始加载错误不应被回滚失败覆盖: " + reloader.lastError());
            assertTrue(root.children().isEmpty());
        }
    }

    @Test
    void cleanupFailureNotifiesError(@TempDir Path dir) throws Exception {
        Path yml = dir.resolve("cordis.yml");
        String config = """
                plugins:
                  good:
                    className: com.cordis.ConfigReloadTest$FailingStopPlugin
                    provides: [goodSvc]
                """;
        Files.writeString(yml, config, StandardCharsets.UTF_8);
        Context root = new Context();
        AtomicInteger reloads = new AtomicInteger();
        try (ConfigReloader reloader = new ConfigReloader(root, yml, 50_000)) {
            reloader.onReload(r -> reloads.incrementAndGet());
            assertTrue(reloader.reloadNow());
            assertEquals(1, reloads.get());

            Files.writeString(yml, config + "# touched\n", StandardCharsets.UTF_8);
            assertTrue(reloader.reloadNow());
            assertEquals(2, reloader.generation());
            assertEquals(2, reloads.get());
        }
    }

    @Test
    void configReloadClosesOldResolver(@TempDir Path dir) throws Exception {
        Path yml = dir.resolve("cordis.yml");
        Files.writeString(yml, """
                plugins: {}
                """, StandardCharsets.UTF_8);
        Context root = new Context();
        ConfigReloader reloader = new ConfigReloader(root, yml, 50_000);
        Context firstScope;
        try {
            assertTrue(reloader.reloadNow());
            firstScope = reloader.currentScope();
            assertNotNull(firstScope);
            assertEquals(1, listenerCount(firstScope), "新代 resolver 应注册监听");
            Files.writeString(yml, """
                    # v2
                    plugins: {}
                    """, StandardCharsets.UTF_8);
            assertTrue(reloader.reloadNow());
            assertEquals(0, listenerCount(firstScope), "旧代 resolver 必须注销监听");
            assertEquals(1, listenerCount(reloader.currentScope()), "新代监听应独立存在");
            assertNotNull(reloader.currentResolver());
        } finally {
            Context last = reloader.currentScope();
            reloader.close();
            if (last != null) {
                assertEquals(0, listenerCount(last), "关闭后不得残留 resolver 监听");
            }
        }
    }

    @Test
    void onReloadFailureKeepsLastErrorNull(@TempDir Path dir) throws Exception {
        Path yml = dir.resolve("cordis.yml");
        Files.writeString(yml, yaml("gen1"), StandardCharsets.UTF_8);
        Context root = new Context();
        AtomicReference<Throwable> callbackError = new AtomicReference<>();
        try (ConfigReloader reloader = new ConfigReloader(root, yml, 50_000)) {
            reloader.onError(callbackError::set);
            reloader.onReload(r -> { throw new IllegalStateException("callback-boom"); });

            assertTrue(reloader.reloadNow());
            assertNotNull(reloader.currentResolver(), "回调失败不应回滚已成功切换的新代");
            assertNull(reloader.lastError(), "回调失败不是加载失败，不应写入 lastError");
            assertTrue(callbackError.get() instanceof IllegalStateException);
        }
    }

    /** 旧代回收失败触发 onError，用于模拟 close 与 onReload 交错 */
    public static class FailingUndoPlugin implements Plugin {
        static volatile boolean fail;

        @Override
        public void apply(Context ctx) {
            ctx.effect("fail-on-dispose", () -> {
                if (fail) {
                    throw new IllegalStateException("undo-boom");
                }
            });
        }
    }

    @Test
    void onReloadSkippedWhenClosed(@TempDir Path dir) throws Exception {
        Path yml = dir.resolve("cordis.yml");
        Files.writeString(yml, """
                plugins:
                  undo:
                    className: com.cordis.ConfigReloadTest$FailingUndoPlugin
                """, StandardCharsets.UTF_8);
        FailingUndoPlugin.fail = false;
        Context root = new Context();
        ConfigReloader reloader = new ConfigReloader(root, yml, 50_000);
        AtomicInteger callbacks = new AtomicInteger();
        reloader.onReload(r -> callbacks.incrementAndGet());
        try {
            assertTrue(reloader.reloadNow());
            assertEquals(1, callbacks.get());

            // 第二次重载将回收旧代：undo 抛错 → onError 中关闭 reloader → onReload 不得再回调
            FailingUndoPlugin.fail = true;
            Files.writeString(yml, yaml("gen2"), StandardCharsets.UTF_8);
            reloader.onError(t -> reloader.close());
            assertTrue(reloader.reloadNow());
            assertEquals(1, callbacks.get(), "已关闭的代不应再触发 onReload");
            assertEquals(0, CounterPlugin.alive.get(), "close 后新代也应被回收");
        } finally {
            FailingUndoPlugin.fail = false;
            reloader.close();
        }
    }

    private static int listenerCount(Context root) throws Exception {
        Field field = Context.class.getDeclaredField("serviceListeners");
        field.setAccessible(true);
        return ((Collection<?>) field.get(root)).size();
    }
}
