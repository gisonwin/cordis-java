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

    /** 双侧 95% 置信区间 t(0.975, df=n-1) 临界值，下标为自由度 df（df=1..40）。 */
    private static final double[] T_975 = {
            0, 12.706, 4.303, 3.182, 2.776, 2.571, 2.447, 2.365, 2.306, 2.262, 2.228,
            2.201, 2.179, 2.160, 2.145, 2.131, 2.120, 2.110, 2.101, 2.093, 2.086,
            2.080, 2.074, 2.069, 2.064, 2.060, 2.056, 2.052, 2.048, 2.045, 2.042,
            2.040, 2.037, 2.035, 2.032, 2.030, 2.028, 2.026, 2.024, 2.023, 2.021
    };

    /** 95% 置信区间半宽：按自由度查 t 分布临界值，df>40 时大样本近似 1.96。 */
    double ci95() {
        int n = values.length;
        if (n < 2) {
            return 0;
        }
        int df = n - 1;
        double t = df < T_975.length ? T_975[df] : 1.96;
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
