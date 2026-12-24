package com.cordis.bench;

import org.HdrHistogram.Histogram;
import org.HdrHistogram.SingleWriterRecorder;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.LongAdder;

/**
 * 指标采集器：按线程分片记录延迟，采样线程按秒汇总，避免逐请求全局锁竞争。
 *
 * <p>每个压测线程持有独立的 {@link SingleWriterRecorder}（单写者、无锁快路径），
 * 计数器使用 {@link LongAdder}；采样线程与最终快照只做 O(分片数) 的合并。
 * 延迟以纳秒精度落入 HdrHistogram，经分片区间直方图累加得到全程分布，
 * 窗口分位与全程分位均由全部请求汇总计算。</p>
 */
final class Metrics {

    /** HdrHistogram 记录单位：纳秒，上限 10s。 */
    private static final long HIGHEST_NS = 10_000_000_000L;
    private static final int SIGNIFICANT_DIGITS = 3;

    private final LongAdder ops = new LongAdder();
    private final LongAdder errors = new LongAdder();
    private final LongAdder totalLatencyNs = new LongAdder();
    private final List<Shard> shards = new CopyOnWriteArrayList<>();
    private final ThreadLocal<Shard> fallbackShard = ThreadLocal.withInitial(this::newShard);
    private final Histogram cumulative = new Histogram(HIGHEST_NS, SIGNIFICANT_DIGITS);
    private final Object mergeLock = new Object();

    private final long startNanos;
    private final long gcCountAtStart;
    private final long gcTimeAtStart;
    private long lastDrainNanos;

    Metrics() {
        startNanos = System.nanoTime();
        lastDrainNanos = startNanos;
        long[] gc = gcTotals();
        gcCountAtStart = gc[0];
        gcTimeAtStart = gc[1];
    }

    /** 单线程写者分片：由压测线程独占写入，采样线程仅在窗口切换时读取。 */
    final class Shard {
        final SingleWriterRecorder recorder = new SingleWriterRecorder(HIGHEST_NS, SIGNIFICANT_DIGITS);
    }

    /** 为指定线程创建并注册分片；建议在压测线程启动前创建，保证首秒窗口完整。 */
    Shard newShard() {
        Shard shard = new Shard();
        shards.add(shard);
        return shard;
    }

    void record(long latencyNs) {
        record(latencyNs, true);
    }

    void record(long latencyNs, boolean success) {
        record(fallbackShard.get(), latencyNs, success);
    }

    void record(Shard shard, long latencyNs, boolean success) {
        ops.increment();
        totalLatencyNs.add(latencyNs);
        if (!success) {
            errors.increment();
        }
        long ns = Math.max(1L, latencyNs);
        if (ns > HIGHEST_NS) {
            ns = HIGHEST_NS;
        }
        shard.recorder.recordValue(ns);
    }

    /** 取出分片区间直方图并累加进全程分布；所有读者串行化。 */
    private Histogram drainAllIntervals() {
        synchronized (mergeLock) {
            Histogram interval = new Histogram(HIGHEST_NS, SIGNIFICANT_DIGITS);
            for (Shard shard : shards) {
                Histogram part = shard.recorder.getIntervalHistogram();
                if (part.getTotalCount() > 0) {
                    interval.add(part);
                }
            }
            cumulative.add(interval);
            return interval;
        }
    }

    private Histogram cumulativeCopy() {
        synchronized (mergeLock) {
            return cumulative.copy();
        }
    }

    /** 取出并重置当前秒窗口，返回该窗口的延迟分位（窗口包含全部请求，不截断）。 */
    WindowSnapshot drainWindow() {
        synchronized (mergeLock) {
            long now = System.nanoTime();
            double windowSec = Math.max(0.001, (now - lastDrainNanos) / 1e9);
            lastDrainNanos = now;
            Histogram window = drainAllIntervals();
            return new WindowSnapshot(window.getTotalCount(), windowSec,
                    percentileMs(window, 0.99), percentileMs(window, 0.999),
                    window.getMaxValue() / 1e6, heapUsedMb());
        }
    }

    /** 导出 HdrHistogram 长尾分位（微秒）。 */
    String histogramJson() {
        return histogramJson(cumulativeCopy());
    }

    private static String histogramJson(Histogram h) {
        return String.format(java.util.Locale.ROOT,
                "{\"p50Us\":%.3f,\"p90Us\":%.3f,\"p99Us\":%.3f,\"p999Us\":%.3f,\"p9999Us\":%.3f,\"maxUs\":%.3f,\"total\":%d}",
                h.getValueAtPercentile(50) / 1000.0, h.getValueAtPercentile(90) / 1000.0,
                h.getValueAtPercentile(99) / 1000.0, h.getValueAtPercentile(99.9) / 1000.0,
                h.getValueAtPercentile(99.99) / 1000.0, h.getMaxValue() / 1000.0,
                h.getTotalCount());
    }

    long ops() {
        return ops.sum();
    }

    long errors() {
        return errors.sum();
    }

    double elapsedSec() {
        return (System.nanoTime() - startNanos) / 1e9;
    }

    double qps() {
        double sec = elapsedSec();
        return sec > 0 ? ops.sum() / sec : 0;
    }

    double errorRate() {
        long o = ops.sum();
        return o > 0 ? (double) errors.sum() / o : 0;
    }

    /** 累计分位（毫秒），基于全程 HdrHistogram。 */
    double percentile(double p) {
        return percentileMs(cumulativeCopy(), p);
    }

    double meanMs() {
        long o = ops.sum();
        return o > 0 ? totalLatencyNs.sum() / (double) o / 1e6 : 0;
    }

    double maxMs() {
        return cumulativeCopy().getMaxValue() / 1e6;
    }

    private static double percentileMs(Histogram h, double p) {
        if (h.getTotalCount() == 0) {
            return 0;
        }
        return h.getValueAtPercentile(p * 100.0) / 1e6;
    }

    long gcCount() {
        return gcTotals()[0] - gcCountAtStart;
    }

    long gcTimeMs() {
        return gcTotals()[1] - gcTimeAtStart;
    }

    long heapUsedMb() {
        MemoryMXBean bean = ManagementFactory.getMemoryMXBean();
        MemoryUsage heap = bean.getHeapMemoryUsage();
        return heap.getUsed() / (1024 * 1024);
    }

    /** 堆外 Direct Memory 占用（Netty/gRPC 主要消耗点）；不可用时返回 -1。 */
    static long directMemoryUsedMb() {
        long total = 0;
        boolean found = false;
        for (java.lang.management.BufferPoolMXBean pool : ManagementFactory.getPlatformMXBeans(
                java.lang.management.BufferPoolMXBean.class)) {
            if ("direct".equals(pool.getName())) {
                total += pool.getMemoryUsed() / (1024 * 1024);
                found = true;
            }
        }
        return found ? total : -1;
    }

    long metaspaceUsedMb() {
        return metaspaceUsedMbStatic();
    }

    static long metaspaceUsedMbStatic() {
        for (var pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if ("Metaspace".equals(pool.getName())) {
                MemoryUsage u = pool.getUsage();
                return u != null ? u.getUsed() / (1024 * 1024) : -1;
            }
        }
        return -1;
    }

    int threadCount() {
        return ManagementFactory.getThreadMXBean().getThreadCount();
    }

    int cordisThreads() {
        return countCordisThreads();
    }

    static int countCordisThreads() {
        int count = 0;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.getName().startsWith("cordis-")) {
                count++;
            }
        }
        return count;
    }

    int fdCount() {
        return fdCountStatic();
    }

    static int fdCountStatic() {
        Path fd = Path.of("/proc/self/fd");
        if (!Files.isDirectory(fd)) {
            return -1;
        }
        try (var stream = Files.list(fd)) {
            return (int) stream.count();
        } catch (Exception e) {
            return -1;
        }
    }

    Snapshot snapshot() {
        drainAllIntervals();
        Histogram h = cumulativeCopy();
        long opCount = ops.sum();
        long errCount = errors.sum();
        double sec = elapsedSec();
        return new Snapshot(
                opCount, errCount, sec > 0 ? opCount / sec : 0,
                opCount > 0 ? (double) errCount / opCount : 0,
                percentileMs(h, 0.50), percentileMs(h, 0.90),
                percentileMs(h, 0.99), percentileMs(h, 0.999),
                opCount > 0 ? totalLatencyNs.sum() / (double) opCount / 1e6 : 0,
                h.getMaxValue() / 1e6,
                gcCount(), gcTimeMs(), heapUsedMb(), metaspaceUsedMb(),
                threadCount(), cordisThreads(), fdCount(), sec,
                histogramJson(h), directMemoryUsedMb());
    }

    private static long[] gcTotals() {
        long count = 0;
        long time = 0;
        for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            count += Math.max(0, bean.getCollectionCount());
            time += Math.max(0, bean.getCollectionTime());
        }
        return new long[]{count, time};
    }

    record WindowSnapshot(long ops, double elapsedSec, double p99Ms, double p999Ms, double maxMs, long heapUsedMb) {
    }

    record Snapshot(
            long ops, long errors, double qps, double errorRate,
            double p50Ms, double p90Ms, double p99Ms, double p999Ms,
            double meanMs, double maxMs,
            long gcCount, long gcTimeMs, long heapUsedMb, long metaspaceUsedMb,
            int threadCount, int cordisThreads, int fdCount, double elapsedSec,
            String histogramJson, long directMemoryUsedMb) {

        String toJson() {
            return String.format(java.util.Locale.ROOT,
                    "{\"ops\":%d,\"errors\":%d,\"qps\":%.1f,\"errorRate\":%.5f,"
                            + "\"p50Ms\":%.4f,\"p90Ms\":%.4f,\"p99Ms\":%.4f,\"p999Ms\":%.4f,"
                            + "\"meanMs\":%.4f,\"maxMs\":%.4f,\"gcCount\":%d,\"gcTimeMs\":%d,"
                            + "\"heapUsedMb\":%d,\"metaspaceUsedMb\":%d,\"directMemoryUsedMb\":%d,\"threadCount\":%d,"
                            + "\"cordisThreads\":%d,\"fdCount\":%d,\"elapsedSec\":%.3f,"
                            + "\"histogram\":%s}",
                    ops, errors, qps, errorRate,
                    p50Ms, p90Ms, p99Ms, p999Ms,
                    meanMs, maxMs,
                    gcCount, gcTimeMs, heapUsedMb, metaspaceUsedMb, directMemoryUsedMb,
                    threadCount, cordisThreads, fdCount, elapsedSec,
                    histogramJson == null ? "{}" : histogramJson);
        }

        void print(String label) {
            System.out.printf(java.util.Locale.ROOT,
                    "  %-44s ops=%-8d qps=%-9.1f err=%-5d p50=%.4f p90=%.4f p99=%.4f p999=%.4f max=%.4f ms | gc=%d/%dms heap=%dMB meta=%dMB threads=%d(cordis=%d) fd=%d%n",
                    label, ops, qps, errors, p50Ms, p90Ms, p99Ms, p999Ms, maxMs,
                    gcCount, gcTimeMs, heapUsedMb, metaspaceUsedMb, threadCount, cordisThreads, fdCount);
        }
    }

    /** 秒级窗口序列，用于 L3 抖动曲线；序号按真实时间或上一行递推。 */
    static final class SecondSeries {
        private final List<String> rows = new ArrayList<>();
        private long lastSec = -1;

        synchronized void add(long second, Metrics.WindowSnapshot w, long cumulativeErrors) {
            long sec = Math.max(lastSec + 1, second);
            lastSec = sec;
            rows.add(row(sec, w, cumulativeErrors));
        }

        synchronized void addNext(Metrics.WindowSnapshot w, long cumulativeErrors) {
            long sec = lastSec + 1;
            lastSec = sec;
            rows.add(row(sec, w, cumulativeErrors));
        }

        synchronized long lastSecond() {
            return lastSec;
        }

        private static String row(long second, Metrics.WindowSnapshot w, long cumulativeErrors) {
            return String.format(java.util.Locale.ROOT,
                    "{\"sec\":%d,\"windowOps\":%d,\"windowQps\":%.1f,\"errors\":%d,\"p99Ms\":%.4f,\"p999Ms\":%.4f,\"maxMs\":%.4f,\"heapUsedMb\":%d}",
                    second, w.ops(), w.ops() / Math.max(0.001, w.elapsedSec()), cumulativeErrors,
                    w.p99Ms(), w.p999Ms(), w.maxMs(), w.heapUsedMb());
        }

        synchronized String toJson() {
            return "[" + String.join(",", rows) + "]";
        }
    }
}
