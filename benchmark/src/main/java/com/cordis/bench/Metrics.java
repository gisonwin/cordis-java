package com.cordis.bench;

import org.HdrHistogram.Histogram;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 轻量指标采集器：延迟分位（P50/P90/P99/P999）、吞吐、错误率、GC、堆、线程与 FD。
 * 刻意不引入 JMH / 外部依赖，保证离线可跑且与内核同源。
 *
 * <p>同时维护累计样本与「秒窗口」样本，窗口用于 L3 热插拔抖动曲线。</p>
 */
final class Metrics {

    /** 累计水塘采样与单窗口样本上限；超出后计数仍递增，但样本按水塘算法有界保留。 */
    private static final int MAX_SAMPLES = 100_000;
    private static final int MAX_WINDOW_SAMPLES = 50_000;

    private final AtomicLong ops = new AtomicLong();
    private final AtomicLong errors = new AtomicLong();
    private final AtomicLong totalLatencyNs = new AtomicLong();
    private final AtomicLong sampleCount = new AtomicLong();
    private final long[] samples = new long[MAX_SAMPLES];
    /** HdrHistogram：微秒精度，覆盖 1us ~ 10s，用于精确长尾分位与尖刺分布。 */
    private final Histogram histogram = new Histogram(3);
    private final long startNanos;
    private final long gcCountAtStart;
    private final long gcTimeAtStart;

    private volatile Window window = new Window();

    Metrics() {
        startNanos = System.nanoTime();
        long[] gc = gcTotals();
        gcCountAtStart = gc[0];
        gcTimeAtStart = gc[1];
    }

    void record(long latencyNs) {
        record(latencyNs, true);
    }

    void record(long latencyNs, boolean success) {
        ops.incrementAndGet();
        totalLatencyNs.addAndGet(latencyNs);
        if (!success) {
            errors.incrementAndGet();
        }
        // 累计水塘采样：保证长跑时 P99/P999 仍无偏
        long seq = sampleCount.getAndIncrement();
        if (seq < MAX_SAMPLES) {
            samples[(int) seq] = latencyNs;
        } else {
            long r = java.util.concurrent.ThreadLocalRandom.current().nextLong(seq + 1);
            if (r < MAX_SAMPLES) {
                samples[(int) r] = latencyNs;
            }
        }
        Window w = window;
        int idx = w.count.getAndIncrement();
        if (idx >= 0 && idx < MAX_WINDOW_SAMPLES) {
            w.samples[idx] = latencyNs;
        }
        long us = Math.max(1L, latencyNs / 1_000L);
        synchronized (histogram) {
            histogram.recordValue(us);
        }
    }

    /** 导出 HdrHistogram 长尾分位（微秒），用于对外发布级延迟分布。 */
    String histogramJson() {
        synchronized (histogram) {
            return String.format(java.util.Locale.ROOT,
                    "{\"p50Us\":%d,\"p90Us\":%d,\"p99Us\":%d,\"p999Us\":%d,\"p9999Us\":%d,\"maxUs\":%d,\"total\":%d}",
                    histogram.getValueAtPercentile(50), histogram.getValueAtPercentile(90),
                    histogram.getValueAtPercentile(99), histogram.getValueAtPercentile(99.9),
                    histogram.getValueAtPercentile(99.99), histogram.getMaxValue(),
                    histogram.getTotalCount());
        }
    }

    long ops() {
        return ops.get();
    }

    long errors() {
        return errors.get();
    }

    double elapsedSec() {
        return (System.nanoTime() - startNanos) / 1e9;
    }

    double qps() {
        double sec = elapsedSec();
        return sec > 0 ? ops.get() / sec : 0;
    }

    double errorRate() {
        long o = ops.get();
        return o > 0 ? (double) errors.get() / o : 0;
    }

    /** 取出并重置当前秒窗口，返回该窗口的延迟分位与计数。 */
    WindowSnapshot drainWindow() {
        Window old = window;
        window = new Window();
        long[] sorted = Arrays.copyOf(old.samples, (int) Math.min(old.count.get(), MAX_WINDOW_SAMPLES));
        Arrays.sort(sorted);
        return new WindowSnapshot(old.count.get(), percentileOf(sorted, 0.99), percentileOf(sorted, 0.999),
                maxOf(sorted), heapUsedMb());
    }

    /** 累计分位（基于水塘采样）。 */
    double percentile(double p) {
        return percentileOf(cumulativeSorted(), p);
    }

    double meanMs() {
        long o = ops.get();
        return o > 0 ? totalLatencyNs.get() / (double) o / 1e6 : 0;
    }

    double maxMs() {
        return maxOf(cumulativeSorted());
    }

    private long[] cumulativeSorted() {
        long[] sorted = Arrays.copyOf(samples, (int) Math.min(sampleCount.get(), MAX_SAMPLES));
        Arrays.sort(sorted);
        return sorted;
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
        long[] sorted = cumulativeSorted();
        return new Snapshot(
                ops(), errors(), qps(), errorRate(),
                percentileOf(sorted, 0.50), percentileOf(sorted, 0.90),
                percentileOf(sorted, 0.99), percentileOf(sorted, 0.999),
                meanMs(), maxOf(sorted),
                gcCount(), gcTimeMs(), heapUsedMb(), metaspaceUsedMb(),
                threadCount(), cordisThreads(), fdCount(), elapsedSec(),
                histogramJson(), directMemoryUsedMb());
    }

    private static double percentileOf(long[] sorted, double p) {
        if (sorted.length == 0) {
            return 0;
        }
        int idx = (int) Math.ceil(p * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, idx))] / 1e6; // ms
    }

    private static double maxOf(long[] sorted) {
        return sorted.length == 0 ? 0 : sorted[sorted.length - 1] / 1e6;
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

    private static final class Window {
        final long[] samples = new long[MAX_WINDOW_SAMPLES];
        final AtomicInteger count = new AtomicInteger();
    }

    record WindowSnapshot(long ops, double p99Ms, double p999Ms, double maxMs, long heapUsedMb) {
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

    /** 秒级窗口序列，用于 L3 抖动曲线。 */
    static final class SecondSeries {
        private final List<String> rows = new ArrayList<>();

        void add(long second, Metrics.WindowSnapshot w, long cumulativeErrors) {
            rows.add(String.format(java.util.Locale.ROOT,
                    "{\"sec\":%d,\"windowOps\":%d,\"windowQps\":%.1f,\"errors\":%d,\"p99Ms\":%.4f,\"p999Ms\":%.4f,\"maxMs\":%.4f,\"heapUsedMb\":%d}",
                    second, w.ops(), (double) w.ops(), cumulativeErrors,
                    w.p99Ms(), w.p999Ms(), w.maxMs(), w.heapUsedMb()));
        }

        String toJson() {
            return "[" + String.join(",", rows) + "]";
        }
    }
}
