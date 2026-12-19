package com.cordis.proto;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标注一个契约方法为 server streaming（一请求多响应）。
 *
 * <p>约定签名：{@code void m(Req request, StreamObserver<Resp> observer)}。</p>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
/**
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public @interface ServerStreaming {
}
