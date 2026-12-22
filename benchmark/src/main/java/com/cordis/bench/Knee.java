package com.cordis.bench;

/**
 * 吞吐拐点判定：取「QPS 首次达到峰值 95% 的最低并发」作为饱和拐点。
 * 该并发下系统刚进入吞吐平台区，再往上并发吞吐不再增长、延迟开始上升。
 */
final class Knee {

    /** 拐点阈值：达到峰值吞吐的 95% 即视为进入饱和平台。 */
    private static final double PLATEAU_RATIO = 0.95;

    private Knee() {
    }

    static int find(int[] threads, double[] qps) {
        if (threads.length == 0) {
            return 1;
        }
        double peak = 0;
        for (double q : qps) {
            peak = Math.max(peak, q);
        }
        if (peak <= 0) {
            return threads[threads.length - 1];
        }
        for (int i = 0; i < threads.length; i++) {
            if (qps[i] >= peak * PLATEAU_RATIO) {
                return threads[i];
            }
        }
        return threads[threads.length - 1];
    }
}
