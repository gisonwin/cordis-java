package com.cordis.bench;

import java.nio.file.Path;

/** 命令行参数：压测层选择、并发、预热/测量时长与结果输出路径。 */
final class BenchOptions {

    String layer = "all";
    int threads = 16;
    int warmupSec = 2;
    int measureSec = 5;
    int pluginCount = 10;
    int cycles = 100;
    int repeats = 3;
    boolean endurance = false;
    String remoteTarget = null;
    Path out = Path.of("docs/evidence/benchmark/report.json");
    Path jmhOut = Path.of("docs/evidence/benchmark/jmh-l1.json");

    static BenchOptions parse(String[] args) {
        BenchOptions o = new BenchOptions();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--layer" -> o.layer = args[++i];
                case "--jmh-out" -> o.jmhOut = Path.of(args[++i]);
                case "--threads" -> o.threads = Integer.parseInt(args[++i]);
                case "--warmup" -> o.warmupSec = Integer.parseInt(args[++i]);
                case "--measure" -> o.measureSec = Integer.parseInt(args[++i]);
                case "--plugins" -> o.pluginCount = Integer.parseInt(args[++i]);
                case "--cycles" -> o.cycles = Integer.parseInt(args[++i]);
                case "--repeats" -> o.repeats = Integer.parseInt(args[++i]);
                case "--endurance" -> o.endurance = true;
                case "--remote-target" -> o.remoteTarget = args[++i];
                case "--out" -> o.out = Path.of(args[++i]);
                case "-h", "--help" -> {
                    System.out.println("Usage: BenchmarkMain [--layer l1|l2|l3|l4|all]"
                            + " [--threads N] [--warmup SEC] [--measure SEC]"
                            + " [--plugins N] [--cycles N] [--repeats N] [--endurance]"
                            + " [--remote-target HOST:PORT] [--out PATH] [--jmh-out PATH]");
                    System.exit(0);
                }
                default -> throw new IllegalArgumentException("Unknown arg: " + args[i]);
            }
        }
        return o;
    }
}
