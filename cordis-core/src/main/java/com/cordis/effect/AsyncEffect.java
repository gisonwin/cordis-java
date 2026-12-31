package com.cordis.effect;

import java.util.concurrent.CompletableFuture;

/**
 * 异步可逆副作用：撤销返回 CompletableFuture，Context 回收时会等待其完成。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
@FunctionalInterface
public interface AsyncEffect {

    /** 执行异步撤销；返回 null 视为已完成 */
    CompletableFuture<Void> closeAsync();
}
