package com.cordis.bench;

import com.cordis.Context;
import com.cordis.PluginResolver;
import com.cordis.config.CordisConfigLoader;
import com.cordis.proto.StubFactory;
import com.cordis.transport.LocalTransport;

import java.util.ArrayList;
import java.util.List;

/**
 * L2：静态插件稳态压测。
 *
 * <p>覆盖插件规模（1/5/20）、payload（64B/10KB）、并发阶梯（找拐点）、
 * 依赖拓扑（线性/菱形）、事件分发模式与配置驱动加载路径。</p>
 */
final class L2Steady {

    /** 本次进程内 L2 已算出的拐点并发；L3 复用可避免重复跑一轮并发阶梯。 */
    private static volatile int lastKneeThreads = 0;

    private L2Steady() {
    }

    static List<L1Baseline.Report> run(BenchOptions opt) {
        List<L1Baseline.Report> reports = new ArrayList<>();
        CordisConfigLoader.allowPackages("com.cordis.bench");

        // 2.1 插件规模 × payload 矩阵（固定并发）
        for (int count : new int[]{1, 5, 20}) {
            for (int bytes : new int[]{64, 10 * 1024}) {
                reports.add(measureChain("L2 chain=" + count + " payload=" + bytes + "B",
                        count, bytes, false, opt.threads, opt.warmupSec, opt.measureSec));
            }
        }

        // 2.2 菱形依赖（验证多依赖解析与拓扑成本）
        reports.add(measureChain("L2 diamond chain=10 payload=64B",
                10, 64, true, opt.threads, opt.warmupSec, opt.measureSec));

        // 2.3 并发阶梯：每档多轮重复，取均值±标准差找吞吐拐点（吞吐不再上升 / P99 开始飙升）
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

        // 2.4 事件分发模式（4 种，分别成场景）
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
                LocalTransport local = new LocalTransport(root);
                Fixtures.EchoService stub = new StubFactory(local).stub(Fixtures.EchoService.class);
                String payload = "x".repeat(bytes);
                String service = "bench.chain." + (count - 1);
                // 直接 resolve + 调用，绕开 stub 反射时对照可用 stub.echo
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
