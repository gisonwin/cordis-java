package com.cordis.hot;

import com.cordis.ConfigSchema;
import com.cordis.Context;
import com.cordis.Plugin;
import com.cordis.PluginResolver;
import com.cordis.config.CordisConfigLoader;
import com.cordis.exception.ConfigValidationException;
import com.cordis.exception.CordisException;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * 插件代码热重载器：监听插件 classpath（目录或 jar）的内容指纹，变化时用新的
 * {@link PluginClassLoader} 加载新类并实例化，再通过 {@link PluginResolver#replace} 原地替换。
 *
 * <p>加载/实例化/应用失败时保留旧插件继续运行并回调 onError；加载器随插件卸载关闭。</p>
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class PluginHotReloader implements AutoCloseable {

    private final Context root;
    private final PluginResolver resolver;
    private final long pollIntervalMs;
    private final ScheduledExecutorService scheduler;
    private final LinkedHashMap<String, Source> sources = new LinkedHashMap<>();
    private final ReentrantLock lock = new ReentrantLock();
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile Consumer<Throwable> onError = t -> {
    };
    private volatile Throwable lastError;

    private static final class Source {
        final String name;
        final String className;
        final Path[] classpath;
        final Map<String, Object> options;
        final Predicate<Path> fileFilter;
        Long lastFingerprint;
        Loaded loaded;

        Source(String name, String className, Path[] classpath,
               Map<String, Object> options, Predicate<Path> fileFilter) {
            this.name = name;
            this.className = className;
            this.classpath = classpath;
            this.options = options;
            this.fileFilter = fileFilter;
        }
    }

    private record Loaded(PluginClassLoader loader, Plugin plugin) {
    }

    /** 槽位名包装：允许配置槽位名与插件类默认 name 解耦 */
    private record NamedPlugin(String name, Plugin delegate) implements Plugin {

        @Override
        public String name() {
            return name;
        }

        @Override
        public List<String> inject() {
            return delegate.inject();
        }

        @Override
        public List<String> provides() {
            return delegate.provides();
        }

        @Override
        public void apply(Context ctx) {
            delegate.apply(ctx);
        }
    }

    public PluginHotReloader(Context root, PluginResolver resolver) {
        this(root, resolver, 1000L);
    }

    public PluginHotReloader(Context root, PluginResolver resolver, long pollIntervalMs) {
        this.root = Objects.requireNonNull(root, "root");
        this.resolver = Objects.requireNonNull(resolver, "resolver");
        if (pollIntervalMs < 50L) {
            throw new IllegalArgumentException("pollIntervalMs must be >= 50");
        }
        this.pollIntervalMs = pollIntervalMs;
        java.util.concurrent.atomic.AtomicInteger threadSeq =
                new java.util.concurrent.atomic.AtomicInteger(1);
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cordis-plugin-hot-" + threadSeq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
        try {
            root.effect("plugin-hot-reloader", this::close);
        } catch (Throwable t) {
            scheduler.shutdownNow();
            throw t;
        }
    }

    /**
     * 注册一个待监听插件源；可在 start() 前后任意时刻调用，start() 之后会立即加载。
     *
     * @param pluginName 插件槽位名（替换时使用）
     * @param className  插件实现类全限定名，需为 public 且有无参构造器
     * @param classpath  插件类所在目录或 jar，可多个
     */
    public PluginHotReloader add(String pluginName, String className, Path... classpath) {
        return add(pluginName, className, Map.of(), classpath);
    }

    /**
     * 注册带配置项的插件源；config 会经 ConfigSchema 校验（如实现）并注入 ConfigAware。
     */
    public PluginHotReloader add(String pluginName, String className,
                                 Map<String, Object> options, Path... classpath) {
        return addFiltered(pluginName, className, options, null, classpath);
    }

    /**
     * 注册带配置项与文件过滤器的插件源。多个插件共享同一 classes 目录时，
     * 可通过 fileFilter 只匹配各自 class 文件/资源，避免无关文件变化触发全部重载。
     */
    public PluginHotReloader addFiltered(String pluginName, String className,
                                         Map<String, Object> options,
                                         Predicate<Path> fileFilter,
                                         Path... classpath) {
        Objects.requireNonNull(pluginName, "pluginName");
        Objects.requireNonNull(className, "className");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(classpath, "classpath");
        if (pluginName.isBlank()) {
            throw new IllegalArgumentException("pluginName must not be blank");
        }
        if (className.isBlank()) {
            throw new IllegalArgumentException("className must not be blank");
        }
        if (classpath.length == 0) {
            throw new IllegalArgumentException("classpath must not be empty");
        }
        Path[] entries = new Path[classpath.length];
        for (int i = 0; i < classpath.length; i++) {
            entries[i] = Objects.requireNonNull(classpath[i], "classpath[" + i + "]");
        }
        Map<String, Object> optionSnapshot = java.util.Collections.unmodifiableMap(
                deepCopyMap(options));
        lock.lock();
        try {
            checkOpen();
            if (sources.containsKey(pluginName)) {
                throw new IllegalArgumentException("Plugin source already registered: " + pluginName);
            }
            Source source = new Source(pluginName, className, entries, optionSnapshot, fileFilter);
            sources.put(pluginName, source);
            if (started.get()) {
                reloadSourceLocked(source);
            }
        } finally {
            lock.unlock();
        }
        return this;
    }

    public PluginHotReloader onError(Consumer<Throwable> listener) {
        this.onError = Objects.requireNonNull(listener, "onError");
        return this;
    }

    public Throwable lastError() {
        return lastError;
    }

    /** 当前仍打开的受管插件类加载器数量（诊断与泄漏验证用） */
    public int openLoaderCount() {
        lock.lock();
        try {
            int open = 0;
            for (Source source : sources.values()) {
                if (source.loaded != null && !source.loaded.loader().isClosed()) {
                    open++;
                }
            }
            return open;
        } finally {
            lock.unlock();
        }
    }

    /** 首次加载全部插件源并启动轮询监听；幂等。 */
    public PluginHotReloader start() {
        checkOpen();
        if (!started.compareAndSet(false, true)) {
            return this;
        }
        List<String> names;
        lock.lock();
        try {
            names = new ArrayList<>(sources.keySet());
        } finally {
            lock.unlock();
        }
        for (String name : names) {
            try {
                reloadNow(name);
            } catch (Throwable t) {
                recordError(t);
            }
        }
        try {
            scheduler.scheduleWithFixedDelay(() -> {
                try {
                    poll();
                } catch (Throwable t) {
                    recordError(t);
                }
            }, pollIntervalMs, pollIntervalMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            if (!closed.get()) {
                throw e;
            }
        }
        return this;
    }

    /**
     * 检查指定插件源的 classpath 指纹；有变化则尝试加载新版本并热替换。
     *
     * @return true 表示成功加载并应用了新版本；指纹未变或失败时返回 false
     */
    public boolean reloadNow(String pluginName) {
        checkOpen();
        Objects.requireNonNull(pluginName, "pluginName");
        lock.lock();
        try {
            Source source = sources.get(pluginName);
            if (source == null) {
                throw new CordisException("Unknown plugin source: " + pluginName);
            }
            return reloadSourceLocked(source);
        } finally {
            lock.unlock();
        }
    }

    private boolean reloadSourceLocked(Source source) {
        checkOpen();
        long fingerprint;
        try {
            fingerprint = fingerprint(source.classpath, source.fileFilter);
        } catch (IOException | RuntimeException e) {
            recordError(new CordisException(
                    "Failed to fingerprint plugin classpath: " + source.name, e));
            return false;
        }
        if (source.lastFingerprint != null && source.lastFingerprint == fingerprint) {
            return false;
        }
        source.lastFingerprint = fingerprint;

        Loaded fresh;
        try {
            fresh = load(source);
        } catch (Throwable t) {
            recordError(t);
            return false;
        }
        if (!resolver.isRegistered(source.name)) {
            return registerInitial(source, fresh);
        }
        Loaded old = source.loaded;
        // 成功应用前先清空旧错误，避免新版本已生效但 lastError 仍为上一次失败
        lastError = null;
        try {
            resolver.replaceOrRollback(source.name, fresh.plugin());
        } catch (Throwable t) {
            closeQuietly(fresh.loader());
            recordError(t);
            return false;
        }
        source.loaded = fresh;
        if (old != null) {
            closeQuietly(old.loader());
        }
        return true;
    }

    private boolean registerInitial(Source source, Loaded fresh) {
        lastError = null;
        try {
            resolver.register(fresh.plugin());
            source.loaded = fresh;
            resolver.resolve();
            return true;
        } catch (Throwable t) {
            recordError(t);
            if (resolver.isRegistered(source.name)) {
                // 插件已注册但激活失败：保留实例与加载器，等待下次内容变化替换或 resolve 重试
                source.loaded = fresh;
            } else {
                source.loaded = null;
                closeQuietly(fresh.loader());
            }
            return false;
        }
    }

    /** 热替换失败时由 replaceOrRollback 保证旧版本恢复运行，这里只记录错误。 */


    private void poll() {
        if (closed.get()) {
            return;
        }
        List<String> names;
        lock.lock();
        try {
            if (closed.get()) {
                return;
            }
            names = new ArrayList<>(sources.keySet());
        } finally {
            lock.unlock();
        }
        for (String name : names) {
            lock.lock();
            try {
                if (closed.get()) {
                    return;
                }
                Source source = sources.get(name);
                if (source != null) {
                    reloadSourceLocked(source);
                }
            } finally {
                lock.unlock();
            }
        }
    }

    private Loaded load(Source source) {
        PluginClassLoader loader = new PluginClassLoader(
                Plugin.class.getClassLoader(), source.classpath);
        try {
            Class<?> clazz = Class.forName(source.className, true, loader);
            if (!Plugin.class.isAssignableFrom(clazz)) {
                throw new CordisException("Configured class is not a Plugin: " + source.className);
            }
            Constructor<?> ctor = clazz.getConstructor();
            Object instance = ctor.newInstance();
            Plugin configured = configure(source, (Plugin) instance);
            return new Loaded(loader, new NamedPlugin(source.name, configured));
        } catch (Throwable t) {
            closeQuietly(loader);
            Throwable cause = (t instanceof InvocationTargetException ite && ite.getCause() != null)
                    ? ite.getCause() : t;
            if (cause instanceof Error err) {
                throw err;
            }
            if (cause instanceof CordisException ce) {
                throw ce;
            }
            throw new CordisException("Failed to load plugin class: " + source.className, cause);
        }
    }

    private static Plugin configure(Source source, Plugin plugin) {
        ConfigSchema schema = plugin.configSchema();
        Map<String, Object> validated = source.options;
        if (schema != null) {
            try {
                validated = schema.validate(deepCopyMap(source.options));
            } catch (CordisException e) {
                throw e;
            } catch (RuntimeException e) {
                throw new ConfigValidationException(
                        "Config validation failed for plugin: " + source.name, e);
            }
            if (validated == null) {
                throw new ConfigValidationException(
                        "Config schema returned null for plugin: " + source.name);
            }
            validated = deepCopyMap(validated);
        }
        if (plugin instanceof CordisConfigLoader.ConfigAware aware) {
            aware.configure(deepCopyMap(validated));
        }
        return plugin;
    }

    private static Map<String, Object> deepCopyMap(Map<String, Object> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            copy.put(entry.getKey(), deepCopyValue(entry.getValue()));
        }
        return copy;
    }

    private static Object deepCopyValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copy.put(entry.getKey(), deepCopyValue(entry.getValue()));
            }
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(deepCopyValue(item));
            }
            return copy;
        }
        return value;
    }

    private static long fingerprint(Path[] classpath, Predicate<Path> fileFilter)
            throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        for (Path entry : classpath) {
            digest.update(entry.toAbsolutePath().normalize().toString()
                    .getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            if (!Files.exists(entry)) {
                digest.update((byte) 0);
                continue;
            }
            if (Files.isDirectory(entry)) {
                List<Path> files;
                try (Stream<Path> walk = Files.walk(entry)) {
                    files = walk.filter(Files::isRegularFile)
                            .filter(file -> fileFilter == null || fileFilter.test(file))
                            .sorted().toList();
                }
                for (Path file : files) {
                    digest.update(entry.relativize(file).toString()
                            .getBytes(StandardCharsets.UTF_8));
                    digest.update((byte) 0);
                    digest.update(Files.readAllBytes(file));
                    digest.update((byte) 0);
                }
            } else {
                digest.update(Files.readAllBytes(entry));
            }
        }
        byte[] hash = digest.digest();
        long value = 0L;
        for (int i = 0; i < 8; i++) {
            value = (value << 8) | (hash[i] & 0xFFL);
        }
        return value;
    }

    private static void closeQuietly(PluginClassLoader loader) {
        if (loader == null) {
            return;
        }
        try {
            loader.close();
        } catch (IOException ignored) {
            // 关闭失败不阻断卸载流程
        }
    }

    private void recordError(Throwable t) {
        lastError = t;
        try {
            onError.accept(t);
        } catch (Throwable ignored) {
            // 错误回调自身失败不打断监听
        }
    }

    private void checkOpen() {
        if (closed.get()) {
            throw new CordisException("PluginHotReloader is closed");
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        scheduler.shutdownNow();
        lock.lock();
        try {
            for (Source source : sources.values()) {
                Loaded loaded = source.loaded;
                try {
                    if (resolver.isRegistered(source.name)) {
                        resolver.unload(source.name);
                    }
                } catch (Throwable t) {
                    recordError(t);
                }
                source.loaded = null;
                closeQuietly(loaded != null ? loaded.loader() : null);
            }
        } finally {
            lock.unlock();
        }
    }
}
