package com.cordis.bench;

import java.util.Arrays;
import java.util.Locale;

/** 多轮重复的样本统计：均值、标准差、95% 置信区间、中位数与极值。 */
final class Stats {

    private final double[] values;

    Stats(double[] values) {
        this.values = Arrays.copyOf(values, values.length);
        Arrays.sort(this.values);
    }

    double mean() {
        double sum = 0;
        for (double v : values) {
            sum += v;
        }
        return values.length == 0 ? 0 : sum / values.length;
    }

    double stddev() {
        if (values.length < 2) {
            return 0;
        }
        double m = mean();
        double acc = 0;
        for (double v : values) {
            acc += (v - m) * (v - m);
        }
        return Math.sqrt(acc / (values.length - 1));
    }

    /** 95% 置信区间半宽（t≈1.96，样本量小时用更保守的 t 值）。 */
    double ci95() {
        int n = values.length;
        if (n < 2) {
            return 0;
        }
        double t = n < 5 ? 3.18 : (n < 10 ? 2.31 : (n < 30 ? 2.05 : 1.96));
        return t * stddev() / Math.sqrt(n);
    }

    double median() {
        if (values.length == 0) {
            return 0;
        }
        int mid = values.length / 2;
        return values.length % 2 == 0 ? (values[mid - 1] + values[mid]) / 2 : values[mid];
    }

    double min() {
        return values.length == 0 ? 0 : values[0];
    }

    double max() {
        return values.length == 0 ? 0 : values[values.length - 1];
    }

    String toJson() {
        return String.format(Locale.ROOT,
                "{\"mean\":%.2f,\"stddev\":%.2f,\"ci95\":%.2f,\"median\":%.2f,\"min\":%.2f,\"max\":%.2f,\"samples\":%d}",
                mean(), stddev(), ci95(), median(), min(), max(), values.length);
    }

    @Override
    public String toString() {
        return String.format(Locale.ROOT, "%.0f ± %.0f (95%% CI ±%.0f, n=%d)",
                mean(), stddev(), ci95(), values.length);
    }
}
