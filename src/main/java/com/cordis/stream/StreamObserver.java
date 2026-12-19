package com.cordis.stream;

/**
 * 流式观察者：transport 无关的响应式流契约，语义对齐 gRPC StreamObserver。
 *
 * @param <T> 元素类型
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public interface StreamObserver<T> {

    /** 收到一个元素 */
    void onNext(T value);

    /** 流异常终止 */
    void onError(Throwable error);

    /** 流正常结束 */
    void onCompleted();
}
