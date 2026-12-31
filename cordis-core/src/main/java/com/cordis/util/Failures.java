package com.cordis.util;

import com.cordis.exception.CordisException;

/**
 * 失败聚合工具：优先保留 Error 作为主异常，其余失败作为 suppressed，
 * 受检异常包装为 {@link CordisException}。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class Failures {

    private Failures() {
    }

    /** 合并两个失败，返回新的主失败 */
    public static Throwable merge(Throwable first, Throwable next) {
        if (first == null) {
            return next;
        }
        if (next == null || first == next) {
            return first;
        }

        if (next instanceof Error && !(first instanceof Error)) {
            next.addSuppressed(first);
            return next;
        }
        first.addSuppressed(next);
        return first;
    }

    /** 抛出聚合失败；null 表示无失败 */
    public static void rethrow(Throwable failure) {
        if (failure == null) {
            return;
        }
        if (failure instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        throw new CordisException(failure.getMessage(), failure);
    }

    /** 把受检异常包装为 CordisException，运行时异常与 Error 原样返回 */
    public static Throwable normalize(Throwable failure, String message) {
        if (failure instanceof RuntimeException || failure instanceof Error) {
            return failure;
        }
        return new CordisException(message, failure);
    }
}
