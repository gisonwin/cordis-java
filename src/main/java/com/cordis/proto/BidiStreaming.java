package com.cordis.proto;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标注一个契约方法为 bidirectional streaming（双向流）。
 *
 * <p>约定签名：{@code StreamObserver<Req> m(StreamObserver<Resp> responseObserver)}。</p>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
/**
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public @interface BidiStreaming {
}
