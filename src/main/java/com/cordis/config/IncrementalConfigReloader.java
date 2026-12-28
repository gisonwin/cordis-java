package com.cordis.config;

import com.cordis.Context;
import com.cordis.Plugin;
import com.cordis.PluginResolver;
import com.cordis.exception.CordisException;
import com.cordis.util.Failures;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * 增量配置热重载器：在同一个作用域与 Resolver 中按插件粒度做 diff。
 *
 * <p>未变更插件（配置节点相同）完全保留运行状态与 Context 身份；变更插件经
 * {@link PluginResolver#replaceOrRollback} 原地替换；删除/禁用插件 unload；新增插件 register + resolve。
 * 配置解析、白名单与实例化在变更前预校验，失败不触碰运行状态；变更期间失败回滚到上一版配置。
 * 监听方式为文件事件（WatchService）+ 轮询指纹兜底；失败指数退避，旧配置保留。
 * 与整代重建的 {@link ConfigReloader} 并存，可按需选择。</p>
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class IncrementalConfigReloader implements AutoCloseable {

    private static final long MAX_RETRY_BACKOFF_MS = 30_000L;

    private final Context root;
    private final Path ymlPath;
    private final long pollIntervalMs;
    private final ScheduledExecutorService scheduler;
    private final Object reloadLock = new Object();
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicInteger watchSeq = new AtomicInteger(1);

    private volatile PluginResolver resolver;
    private volatile Context scope;
    private volatile Consumer<PluginResolver> onReload = r -> {
    };
    private volatile Consumer<Throwable> onError = t -> {
    };
    private volatile Throwable lastError;
    private volatile long generationNo;

    private boolean fingerprintSet;
    private long fingerprint;
    private Map<String, Map<String, Object>> appliedDefs = Map.of();
    private Map<String, Plugin> appliedPlugins = Map.of();

    private int consecutiveFailures;
    private volatile long nextRetryAtNanos;

    private volatile WatchService watchService;
    private volatile Thread watchThread;

    public IncrementalConfigReloader(Context root, Path ymlPath) {
        this(root, ymlPath, 1000L);
    }

    public IncrementalConfigReloader(Context root, Path ymlPath, long pollIntervalMs) {
        this.root = Objects.requireNonNull(root, "root");
        this.ymlPath = Objects.requireNonNull(ymlPath, "ymlPath");
        if (pollIntervalMs < 50L) {
            throw new IllegalArgumentException("pollIntervalMs must be >= 50");
        }
        this.pollIntervalMs = pollIntervalMs;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cordis-config-incremental-" + watchSeq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
        try {
            root.effect("config-incremental-reloader:" + ymlPath, this::close);
        } catch (Throwable t) {
            scheduler.shutdownNow();
            throw t;
        }
    }

    public IncrementalConfigReloader onReload(Consumer<PluginResolver> listener) {
        this.onReload = Objects.requireNonNull(listener, "onReload");
        return this;
    }

    public IncrementalConfigReloader onError(Consumer<Throwable> listener) {
        this.onError = Objects.requireNonNull(listener, "onError");
        return this;
    }

    public PluginResolver resolver() {
        return resolver;
    }

    public Context scope() {
        return scope;
    }

    public long generation() {
        return generationNo;
    }

    public Throwable lastError() {
        return lastError;
    }

    public Path ymlPath() {
        return ymlPath;
    }

    /** 首次加载并启动文件事件监听与轮询兜底；幂等。 */
    public IncrementalConfigReloader start() {
        checkOpen();
        if (!started.compareAndSet(false, true)) {
            return this;
        }
        try {
            reloadNow();
        } catch (Throwable t) {
            recordError(t);
        }
        startWatcher();
        try {
            scheduler.scheduleWithFixedDelay(() -> {
                try {
                    if (System.nanoTime() < nextRetryAtNanos) {
                        return;
                    }
                    reloadNow();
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

    private void startWatcher() {
        if (closed.get()) {
            return;
        }
        Path absolute = ymlPath.toAbsolutePath();
        Path parent = absolute.getParent();
        if (parent == null || !Files.isDirectory(parent)) {
            return;
        }
        WatchService service = null;
        try {
            service = FileSystems.getDefault().newWatchService();
            parent.register(service,
                    StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_MODIFY,
                    StandardWatchEventKinds.ENTRY_DELETE);
        } catch (IOException | RuntimeException e) {
            // 文件事件不可用：退化为纯轮询
            if (service != null) {
                try {
                    service.close();
                } catch (IOException ignored) {
                    // 忽略关闭失败
                }
            }
            return;
        }
        WatchService registered = service;
        this.watchService = registered;
        String fileName = absolute.getFileName().toString();
        Thread t = new Thread(() -> watchLoop(registered, fileName),
                "cordis-config-incremental-watch-" + watchSeq.getAndIncrement());
        t.setDaemon(true);
        this.watchThread = t;
        t.start();
    }

    private void watchLoop(WatchService service, String fileName) {
        try {
            while (!closed.get()) {
                WatchKey key;
                try {
                    key = service.take();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                boolean matched = false;
                for (WatchEvent<?> event : key.pollEvents()) {
                    if (closed.get()) {
                        return;
                    }
                    Object context = event.context();
                    if (context == null || fileName.equals(context.toString())) {
                        matched = true;
                    }
                }
                if (!key.reset()) {
                    return;
                }
                if (matched) {
                    // 合并同一次写入产生的多个事件并短暂等待文件写稳定，避免读到半截配置
                    try {
                        Thread.sleep(25L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (closed.get()) {
                        return;
                    }
                    try {
                        reloadNow();
                    } catch (Throwable t) {
                        if (!closed.get()) {
                            recordError(t);
                        }
                    }
                }
            }
        } catch (java.nio.file.ClosedWatchServiceException e) {
            // close() 关闭监听
        } catch (Throwable t) {
            if (!closed.get()) {
                recordError(t);
            }
        }
    }

    /**
     * 检查配置文件指纹；有变化则按插件粒度应用差异。
     *
     * @return true 表示内容变化且应用成功（即使所有插件定义未变）；失败或未变化返回 false
     */
    public boolean reloadNow() {
        checkOpen();
        PluginResolver notifyResolver;
        synchronized (reloadLock) {
            checkOpen();
            ConfigSnapshot snapshot;
            try {
                snapshot = readSnapshot();
            } catch (RuntimeException e) {
                recordFailure(e);
                return false;
            }
            long fp = snapshot.fingerprint();
            if (fingerprintSet && fp == fingerprint) {
                return false;
            }
            Map<String, Map<String, Object>> parsed;
            try {
                parsed = CordisConfigLoader.parsePlugins(snapshot.content());
            } catch (Throwable t) {
                recordFailure(t);
                return false;
            }
            Map<String, Map<String, Object>> targetDefs = new LinkedHashMap<>();
            Map<String, Plugin> targetPlugins = new LinkedHashMap<>();
            try {
                for (Map.Entry<String, Map<String, Object>> entry : parsed.entrySet()) {
                    String name = entry.getKey();
                    Map<String, Object> raw = entry.getValue();
                    if (!CordisConfigLoader.enabled(raw)) {
                        continue;
                    }
                    Map<String, Object> def = normalizeDef(raw);
                    targetDefs.put(name, def);
                    if (appliedDefs.containsKey(name) && appliedPlugins.containsKey(name)
                            && appliedDefs.get(name).equals(def)) {
                        targetPlugins.put(name, appliedPlugins.get(name));
                    } else {
                        targetPlugins.put(name, CordisConfigLoader.instantiateFromDef(name, raw));
                    }
                }
            } catch (Throwable t) {
                recordFailure(t);
                return false;
            }
            boolean runtimeCreated = false;
            try {
                if (resolver == null) {
                    Context newScope = root.derive("cordis-config-incremental");
                    PluginResolver newResolver;
                    try {
                        newResolver = new PluginResolver(newScope);
                    } catch (Throwable t) {
                        newScope.dispose();
                        throw t;
                    }
                    scope = newScope;
                    resolver = newResolver;
                    runtimeCreated = true;
                }
                applyDiff(targetPlugins, targetDefs);
            } catch (Throwable t) {
                if (runtimeCreated && !fingerprintSet) {
                    disposeRuntime();
                }
                recordFailure(t);
                return false;
            }
            fingerprint = fp;
            fingerprintSet = true;
            appliedDefs = new LinkedHashMap<>(targetDefs);
            appliedPlugins = new LinkedHashMap<>(targetPlugins);
            generationNo++;
            lastError = null;
            resetRetry();
            notifyResolver = resolver;
        }
        if (!closed.get() && notifyResolver != null) {
            try {
                onReload.accept(notifyResolver);
            } catch (Throwable t) {
                notifyError(t);
            }
        }
        return true;
    }

    private void applyDiff(Map<String, Plugin> targetPlugins,
                           Map<String, Map<String, Object>> targetDefs) {
        Map<String, Plugin> oldPlugins = appliedPlugins;
        Map<String, Map<String, Object>> oldDefs = appliedDefs;
        Set<String> addedNames = new LinkedHashSet<>();
        for (String name : targetPlugins.keySet()) {
            if (!oldPlugins.containsKey(name) || !resolver.isRegistered(name)) {
                addedNames.add(name);
            }
        }
        try {
            // 1. 移除已删除或禁用的插件
            for (String name : new ArrayList<>(oldPlugins.keySet())) {
                if (!targetPlugins.containsKey(name) && resolver.isRegistered(name)) {
                    resolver.unload(name);
                }
            }
            // 2. 替换定义发生变化的插件（失败自动回滚旧实现）
            for (String name : targetPlugins.keySet()) {
                if (oldPlugins.containsKey(name) && resolver.isRegistered(name)
                        && !Objects.equals(oldDefs.get(name), targetDefs.get(name))) {
                    resolver.replaceOrRollback(name, targetPlugins.get(name));
                }
            }
            // 3. 注册新增插件并激活依赖满足的 pending
            for (String name : addedNames) {
                if (!resolver.isRegistered(name)) {
                    resolver.register(targetPlugins.get(name));
                }
            }
            if (!addedNames.isEmpty()) {
                resolver.resolve();
            }
        } catch (Throwable t) {
            rollback(oldPlugins, addedNames, t);
        }
    }

    /** 变更期间失败时尽力恢复上一版插件集合与实现；恢复失败作为 suppressed 保留。 */
    private void rollback(Map<String, Plugin> oldPlugins, Set<String> addedNames, Throwable failure) {
        Throwable rollbackFailure = null;
        for (String name : addedNames) {
            try {
                if (resolver != null && resolver.isRegistered(name)) {
                    resolver.unload(name);
                }
            } catch (Throwable t) {
                rollbackFailure = merge(rollbackFailure, t);
            }
        }
        for (Map.Entry<String, Plugin> entry : oldPlugins.entrySet()) {
            String name = entry.getKey();
            Plugin old = entry.getValue();
            try {
                if (resolver != null) {
                    if (!resolver.isRegistered(name)) {
                        resolver.register(old);
                    } else if (resolver.pluginOf(name) != old) {
                        resolver.replaceOrRollback(name, old);
                    }
                }
            } catch (Throwable t) {
                rollbackFailure = merge(rollbackFailure, t);
            }
        }
        if (resolver != null && !oldPlugins.isEmpty()) {
            try {
                resolver.resolve();
            } catch (Throwable t) {
                rollbackFailure = merge(rollbackFailure, t);
            }
        }
        if (rollbackFailure != null) {
            failure.addSuppressed(rollbackFailure);
        }
        Failures.rethrow(failure);
    }

    private void disposeRuntime() {
        PluginResolver r = resolver;
        Context s = scope;
        resolver = null;
        scope = null;
        if (r != null) {
            try {
                r.close();
            } catch (Throwable t) {
                recordError(t);
            }
        }
        if (s != null) {
            try {
                s.dispose();
            } catch (Throwable t) {
                recordError(t);
            }
        }
    }

    private static Throwable merge(Throwable first, Throwable next) {
        return Failures.merge(first, next);
    }

    private ConfigSnapshot readSnapshot() {
        try {
            if (!Files.exists(ymlPath)) {
                throw new CordisException("Config file not found: " + ymlPath);
            }
            byte[] bytes = Files.readAllBytes(ymlPath);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(bytes);
            long result = 0L;
            for (int i = 0; i < 8; i++) {
                result = (result << 8) | (hash[i] & 0xFFL);
            }
            return new ConfigSnapshot(result, new String(bytes, StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new CordisException("Failed to read config snapshot: " + ymlPath, e);
        }
    }

    private static Map<String, Object> normalizeDef(Map<String, Object> raw) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            if ("enabled".equals(entry.getKey())) {
                continue;
            }
            copy.put(entry.getKey(), deepCopy(entry.getValue()));
        }
        return copy;
    }

    private static Object deepCopy(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copy.put(entry.getKey(), deepCopy(entry.getValue()));
            }
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(deepCopy(item));
            }
            return copy;
        }
        return value;
    }

    private void recordError(Throwable t) {
        lastError = t;
        try {
            onError.accept(t);
        } catch (Throwable ignored) {
            // 错误回调自身失败不打断监听
        }
    }

    private void notifyError(Throwable t) {
        try {
            onError.accept(t);
        } catch (Throwable ignored) {
            // 错误回调自身失败不打断监听
        }
    }

    private void recordFailure(Throwable t) {
        recordError(t);
        int failures = ++consecutiveFailures;
        long backoff = pollIntervalMs;
        for (int i = 1; i < failures && backoff < MAX_RETRY_BACKOFF_MS; i++) {
            backoff *= 2;
        }
        nextRetryAtNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(Math.min(backoff, MAX_RETRY_BACKOFF_MS));
    }

    private void resetRetry() {
        consecutiveFailures = 0;
        nextRetryAtNanos = 0L;
    }

    private void checkOpen() {
        if (closed.get()) {
            throw new CordisException("IncrementalConfigReloader is closed: " + ymlPath);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        scheduler.shutdownNow();
        WatchService ws = watchService;
        watchService = null;
        if (ws != null) {
            try {
                ws.close();
            } catch (IOException ignored) {
                // 关闭失败不阻断清理
            }
        }
        Thread wt = watchThread;
        watchThread = null;
        if (wt != null) {
            wt.interrupt();
        }
        synchronized (reloadLock) {
            PluginResolver r = resolver;
            Context s = scope;
            resolver = null;
            scope = null;
            if (r != null) {
                try {
                    r.close();
                } catch (Throwable t) {
                    recordError(t);
                }
            }
            if (s != null) {
                try {
                    s.dispose();
                } catch (Throwable t) {
                    recordError(t);
                }
            }
        }
    }

    private record ConfigSnapshot(long fingerprint, String content) {
    }
}
