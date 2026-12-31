package com.cordis.bench;

import com.cordis.Context;
import com.cordis.PluginResolver;
import com.cordis.config.CordisConfigLoader;

import java.util.ArrayList;
import java.util.List;

/**
 * L2：静态插件稳态压测。
 *
 * <p>覆盖插件链长（1 与 20）、payload（64B/10KB）、并发阶梯、依赖拓扑（线性/菱形）、
 * 事件分发模式与配置驱动加载路径。</p>
 */
final class L2Steady {

    /** 本次进程内 L2 已算出的拐点并发；L3 复用可避免重复跑一轮并发阶梯。
     *  同包测试可预置该值，跳过 findKneeThreads 的阶梯压测。 */
    static volatile int lastKneeThreads = 0;

    private L2Steady() {
    }

    static List<L1Baseline.Report> run(BenchOptions opt) {
        List<L1Baseline.Report> reports = new ArrayList<>();
        CordisConfigLoader.allowPackages("com.cordis.bench");

        // 插件链长 × payload 矩阵（固定并发）
        int[][] matrix = {{1, 64}, {20, 64}, {20, 10 * 1024}};
        for (int[] cell : matrix) {
            reports.add(measureChain("L2 chain=" + cell[0] + " payload=" + cell[1] + "B",
                    cell[0], cell[1], false, opt.threads, opt.warmupSec, opt.measureSec));
        }

        // 菱形依赖
        reports.add(measureChain("L2 diamond chain=10 payload=64B",
                10, 64, true, opt.threads, opt.warmupSec, opt.measureSec));

        // 并发阶梯：每档多轮重复，门禁按同名中位数聚合
        int[] concurrency = {1, 4, 16, 64, 128};
        double[] qps = new double[concurrency.length];
        Stats[] qpsStats = new Stats[concurrency.length];
        for (int i = 0; i < concurrency.length; i++) {
            int t = concurrency[i];
            double[] samples = new double[opt.repeats];
            for (int rep = 0; rep < opt.repeats; rep++) {
                L1Baseline.Report r = measureChain("L2 ramp threads=" + t + " chain=10",
                        10, 64, false, t, opt.warmupSec, opt.measureSec);
                reports.add(r);
                samples[rep] = r.snapshot().qps();
            }
            qpsStats[i] = new Stats(samples);
            qps[i] = qpsStats[i].mean();
            System.out.printf(java.util.Locale.ROOT,
                    "  >> L2 ramp threads=%d qps=%s%n", t, qpsStats[i]);
        }
        int kneeThreads = Knee.find(concurrency, qps);
        lastKneeThreads = kneeThreads;
        double peakQps = java.util.Arrays.stream(qps).max().orElse(0);
        System.out.println("  >> L2 吞吐拐点并发约 " + kneeThreads
                + " (peak qps=" + Math.round(peakQps) + ", repeats=" + opt.repeats + ")");

        // 事件分发模式
        reports.addAll(dispatchModesSplit(opt));

        return reports;
    }

    /** 供 L3 使用：优先复用本轮 L2 的结果；单独跑 L3 时再重测一轮阶梯估算拐点。 */
    static int findKneeThreads(BenchOptions opt) {
        if (lastKneeThreads > 0) {
            return lastKneeThreads;
        }
        int[] concurrency = {1, 4, 16, 64, 128};
        double[] qps = new double[concurrency.length];
        int reps = Math.max(2, opt.repeats);
        for (int i = 0; i < concurrency.length; i++) {
            double[] samples = new double[reps];
            for (int rep = 0; rep < reps; rep++) {
                L1Baseline.Report r = measureChain("L2-knee threads=" + concurrency[i],
                        10, 64, false, concurrency[i], 1, 2);
                samples[rep] = r.snapshot().qps();
            }
            qps[i] = new Stats(samples).mean();
        }
        return Knee.find(concurrency, qps);
    }

    private static L1Baseline.Report measureChain(String label, int count, int bytes,
                                                   boolean diamond, int threads,
                                                   int warmupSec, int measureSec) {
        try (Context root = new Context()) {
            PluginResolver resolver = CordisConfigLoader.load(root,
                    Fixtures.chainYaml(count, bytes, diamond));
            try {
                String payload = "x".repeat(bytes);
                String service = "bench.chain." + (count - 1);
                // 直接 resolve + 调用，绕开 stub 反射调用开销；L1 已单独覆盖 StubFactory/LocalTransport
                Harness.Result r = Harness.run(label, threads, warmupSec, measureSec, () -> {
                    Object impl = root.resolve(service);
                    Fixtures.blackhole(((Fixtures.EchoService) impl).echo(payload));
                });
                r.snapshot.print(label);
                return new L1Baseline.Report(label, r.snapshot, null);
            } finally {
                resolver.close();
            }
        }
    }

    /** 四种分发模式各跑一个场景，避免混在一起无法区分。 */
    private static List<L1Baseline.Report> dispatchModesSplit(BenchOptions opt) {
        List<L1Baseline.Report> reports = new ArrayList<>();
        String payload = "x".repeat(64);
        for (int i = 0; i < 4; i++) {
            try (Context root = new Context()) {
                for (int h = 0; h < 4; h++) {
                    root.onReduce("work", p -> p);
                }
                final int mode = i;
                String label = switch (mode) {
                    case 0 -> "L2 dispatch serial";
                    case 1 -> "L2 dispatch parallel";
                    case 2 -> "L2 dispatch waterfall";
                    default -> "L2 dispatch bail";
                };
                Harness.Result r = Harness.run(label, opt.threads, opt.warmupSec, opt.measureSec, () -> {
                    Object result = switch (mode) {
                        case 0 -> root.dispatchSerial("work", payload);
                        case 1 -> root.dispatchParallel("work", payload);
                        case 2 -> root.dispatchWaterfall("work", payload);
                        default -> root.dispatchBail("work", payload);
                    };
                    Fixtures.blackhole(result);
                });
                r.snapshot.print(label);
                reports.add(new L1Baseline.Report(label, r.snapshot, null));
            }
        }
        return reports;
    }
}
