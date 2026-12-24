package com.cordis.bench;

import java.nio.file.Path;
import java.util.Set;

/** 命令行参数：压测层选择、并发、预热/测量时长与结果输出路径。 */
final class BenchOptions {

    static final Set<String> LAYERS = Set.of("all", "l1", "l2", "l3", "l4", "jmh");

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
            String arg = args[i];
            switch (arg) {
                case "--layer" -> o.layer = requireValue(args, ++i, arg);
                case "--jmh-out" -> o.jmhOut = Path.of(requireValue(args, ++i, arg));
                case "--threads" -> o.threads = requireInt(args, ++i, arg, 1, 4096);
                case "--warmup" -> o.warmupSec = requireInt(args, ++i, arg, 0, 86_400);
                case "--measure" -> o.measureSec = requireInt(args, ++i, arg, 1, 86_400);
                case "--plugins" -> o.pluginCount = requireInt(args, ++i, arg, 0, 10_000);
                case "--cycles" -> o.cycles = requireInt(args, ++i, arg, 1, 1_000_000);
                case "--repeats" -> o.repeats = requireInt(args, ++i, arg, 1, 10_000);
                case "--endurance" -> o.endurance = true;
                case "--remote-target" -> o.remoteTarget = requireValue(args, ++i, arg);
                case "--out" -> o.out = Path.of(requireValue(args, ++i, arg));
                case "-h", "--help" -> {
                    System.out.println("Usage: BenchmarkMain [--layer all|l1|l2|l3|l4|jmh]"
                            + " [--threads N] [--warmup SEC] [--measure SEC]"
                            + " [--plugins N] [--cycles N] [--repeats N] [--endurance]"
                            + " [--remote-target HOST:PORT] [--out PATH] [--jmh-out PATH]");
                    System.exit(0);
                }
                default -> throw new IllegalArgumentException("Unknown arg: " + arg);
            }
        }
        if (!LAYERS.contains(o.layer)) {
            throw new IllegalArgumentException("Unknown --layer: " + o.layer + " (expected one of " + LAYERS + ")");
        }
        return o;
    }

    private static String requireValue(String[] args, int index, String option) {
        if (index >= args.length) {
            throw new IllegalArgumentException("Missing value for " + option);
        }
        return args[index];
    }

    private static int requireInt(String[] args, int index, String option, int min, int max) {
        String raw = requireValue(args, index, option);
        int value;
        try {
            value = Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid integer for " + option + ": " + raw, e);
        }
        if (value < min || value > max) {
            throw new IllegalArgumentException(option + " must be in [" + min + ", " + max + "], got " + value);
        }
        return value;
    }
}
