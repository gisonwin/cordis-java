package com.cordis.bench;

import com.cordis.Context;
import com.cordis.effect.Effect;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;
import org.openjdk.jmh.results.Result;
import org.openjdk.jmh.results.RunResult;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * L1 零插件基线的 JMH 实现：fork 隔离、充分预热、Blackhole 防死代码消除，
 * 输出吞吐与 JMH 标准误差（score ± 99.9% 置信区间半宽）。
 *
 * <p>独立于自研 Harness 运行（JMH 需要独占 JVM 及注解处理生成的 BenchmarkList），
 * 由 {@code --layer jmh} 或 {@code scripts/run-benchmark.sh} 单独触发。</p>
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgs = {"-Xms1g", "-Xmx1g", "-XX:+UseG1GC"})
@Threads(4)
public class JmhL1 {

    private Context root;
    private String payload;
    private final AtomicLong seq = new AtomicLong();

    @Setup(Level.Trial)
    public void setup() {
        root = new Context();
        root.provide(Fixtures.FQN, new Fixtures.EchoServiceImpl(64));
        root.onReduce("reduce", p -> p);
        payload = "x".repeat(64);
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        root.dispose();
    }

    @Benchmark
    public void resolve(Blackhole bh) {
        bh.consume(root.resolve(Fixtures.FQN));
    }

    @Benchmark
    public void emitNoHandler(Blackhole bh) {
        bh.consume(root.emit("noop", payload));
    }

    @Benchmark
    public void effectPushRemove() {
        Effect e = root.effects().push("jmh", "noop", () -> { });
        root.effects().remove(e);
    }

    @Benchmark
    public void deriveDispose() {
        Context child = root.derive("tmp-" + seq.incrementAndGet());
        child.dispose();
    }

    @Benchmark
    public void dispatchSerial(Blackhole bh) {
        bh.consume(root.dispatchSerial("reduce", payload));
    }

    @Benchmark
    public void localStubEcho(Blackhole bh) {
        Fixtures.EchoService svc = root.resolve(Fixtures.FQN);
        bh.consume(svc.echo(payload));
    }

    /** 编程式运行 JMH 并将各基准的 score±error 写成 JSON。 */
    public static void main(String[] args) throws Exception {
        Path out = Path.of(args.length > 0 ? args[0] : "docs/evidence/benchmark/jmh-l1.json");
        int warmup = Integer.getInteger("jmh.warmup", 3);
        int measure = Integer.getInteger("jmh.measure", 5);
        int forks = Integer.getInteger("jmh.forks", 2);
        int threads = Integer.getInteger("jmh.threads", 4);
        Path parent = out.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        String base = out.getFileName().toString().replaceFirst("\\.json$", "");
        Path raw = out.resolveSibling(base + "-raw.json");
        Options opts = new OptionsBuilder()
                .include(JmhL1.class.getSimpleName())
                .warmupIterations(warmup)
                .measurementIterations(measure)
                .forks(forks)
                .threads(threads)
                .resultFormat(org.openjdk.jmh.results.format.ResultFormatType.JSON)
                .result(raw.toString())
                .build();
        try {
            java.util.Collection<RunResult> results = new Runner(opts).run();
            StringBuilder sb = new StringBuilder("{\n  \"kind\": \"jmh-l1\",\n")
                    .append(String.format(java.util.Locale.ROOT,
                            "  \"params\": {\"warmupIterations\":%d,\"measurementIterations\":%d,\"forks\":%d,\"threads\":%d},\n",
                            warmup, measure, forks, threads))
                    .append("  \"environment\": ").append(Environment.toJson())
                    .append(",\n  \"benchmarks\": [\n");
            int i = 0;
            for (RunResult rr : results) {
                Result<?> primary = rr.getPrimaryResult();
                double score = primary.getScore();
                double error = primary.getScoreError();
                String unit = primary.getScoreUnit();
                String errJson = Double.isFinite(error) ? String.format(java.util.Locale.ROOT, "%.2f", error) : "null";
                sb.append(String.format(java.util.Locale.ROOT,
                        "    {\"name\":%s,\"score\":%.2f,\"error\":%s,\"unit\":%s,\"confidence\":0.999}",
                        Environment.quote(rr.getParams().getBenchmark()), score, errJson,
                        Environment.quote(unit)));
                sb.append(++i < results.size() ? ",\n" : "\n");
            }
            sb.append("  ]\n}\n");
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println("=== JMH L1 报告已写入 " + out + " ===");
        } catch (RunnerException e) {
            throw new IllegalStateException("JMH L1 run failed", e);
        }
    }
}
