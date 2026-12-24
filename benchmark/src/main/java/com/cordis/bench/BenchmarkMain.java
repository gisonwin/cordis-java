package com.cordis.bench;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * cordis-java 分层 Benchmark 入口。
 *
 * <pre>
 * ./mvnw -q -o -f benchmark/pom.xml exec:java -Dexec.args="--layer all --threads 16 --measure 5"
 * </pre>
 *
 * <p>输出 JSON 报告到 --out 指定路径（默认 docs/evidence/benchmark/report.json）。</p>
 */
public final class BenchmarkMain {

    private BenchmarkMain() {
    }

    public static void main(String[] args) throws Exception {
        BenchOptions opt = BenchOptions.parse(args);
        List<L1Baseline.Report> reports = new ArrayList<>();
        long start = System.currentTimeMillis();

        System.out.println("=== cordis-java Benchmark (layer=" + opt.layer
                + ", threads=" + opt.threads + ", warmup=" + opt.warmupSec
                + "s, measure=" + opt.measureSec + "s) ===");

        if (opt.layer.equals("jmh")) {
            JmhL1.main(new String[]{opt.jmhOut.toString()});
            return;
        }
        if (opt.layer.equals("all") || opt.layer.equals("l1")) {
            System.out.println("-- L1 零插件基线 --");
            reports.addAll(L1Baseline.run(opt.threads, opt.warmupSec, opt.measureSec));
        }
        if (opt.layer.equals("all") || opt.layer.equals("l2")) {
            System.out.println("-- L2 静态插件稳态 --");
            reports.addAll(L2Steady.run(opt));
        }
        if (opt.layer.equals("all") || opt.layer.equals("l3")) {
            System.out.println("-- L3 高并发动态热插拔冲击 --");
            reports.addAll(L3HotSwap.run(opt));
        }
        if (opt.layer.equals("all") || opt.layer.equals("l4")) {
            if (opt.endurance) {
                double hours = Double.parseDouble(System.getProperty("endurance.hours", "12"));
                long deadline = System.nanoTime() + (long) (hours * 3600 * 1e9);
                System.out.println("-- L4 长稳模式（" + hours + " 小时，周期性插拔） --");
                int round = 0;
                while (System.nanoTime() < deadline) {
                    System.out.println("  [endurance round " + (++round) + "]");
                    reports.addAll(L4Fatigue.run(opt));
                }
            } else {
                System.out.println("-- L4 长稳与高频插拔疲劳 --");
                reports.addAll(L4Fatigue.run(opt));
            }
        }
        if (opt.remoteTarget != null) {
            System.out.println("-- 独立进程 gRPC 跨进程视角 (" + opt.remoteTarget + ") --");
            reports.addAll(GrpcRemoteView.run(opt, opt.remoteTarget));
        }

        List<String> violations = L4Fatigue.violations();
        String json = buildReport(opt, reports, violations, System.currentTimeMillis() - start);
        Path out = opt.out;
        if (out.getParent() != null) {
            Files.createDirectories(out.getParent());
        }
        Files.writeString(out, json, StandardCharsets.UTF_8);
        System.out.println("=== 报告已写入 " + out + " (" + reports.size() + " 个场景) ===");
        if (!violations.isEmpty()) {
            System.err.println("=== 发现 " + violations.size() + " 项资源/正确性检查失败 ===");
            for (String v : violations) {
                System.err.println("  [VIOLATION] " + v);
            }
            System.exit(1);
        }
    }

    private static String buildReport(BenchOptions opt, List<L1Baseline.Report> reports,
                                      List<String> violations, long wallMs) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"layer\": \"").append(opt.layer).append("\",\n");
        sb.append("  \"threads\": ").append(opt.threads).append(",\n");
        sb.append("  \"warmupSec\": ").append(opt.warmupSec).append(",\n");
        sb.append("  \"measureSec\": ").append(opt.measureSec).append(",\n");
        sb.append("  \"plugins\": ").append(opt.pluginCount).append(",\n");
        sb.append("  \"cycles\": ").append(opt.cycles).append(",\n");
        sb.append("  \"repeats\": ").append(opt.repeats).append(",\n");
        sb.append(String.format(Locale.ROOT, "  \"wallMs\": %d,\n", wallMs));
        sb.append("  \"environment\": ").append(Environment.toJson()).append(",\n");
        sb.append("  \"violations\": [");
        for (int i = 0; i < violations.size(); i++) {
            sb.append(i > 0 ? "," : "").append('"').append(jsonEscape(violations.get(i))).append('"');
        }
        sb.append("],\n");
        sb.append("  \"scenarios\": [\n");
        for (int i = 0; i < reports.size(); i++) {
            sb.append("    ").append(reports.get(i).toJson());
            sb.append(i + 1 < reports.size() ? ",\n" : "\n");
        }
        sb.append("  ]\n");
        sb.append("}\n");
        return sb.toString();
    }

    private static String jsonEscape(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }
}
