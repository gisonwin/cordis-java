package com.cordis;

import java.util.function.Supplier;

/**
 * 级联事件处理器（对应 Cordis cascade/waterfall 的 next 延续链）。
 *
 * <p>调用 {@code next.get()} 进入下一个监听器并最终调用终结回调；不调用 next 则短路后续链。</p>
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
@FunctionalInterface
public interface CascadeHook {

    Object handle(Object payload, Supplier<Object> next);
}
