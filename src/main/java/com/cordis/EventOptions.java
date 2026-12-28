package com.cordis;

import java.util.Objects;
import java.util.function.Predicate;

/**
 * 事件监听选项。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class EventOptions {

    /** 默认选项：追加到同事件列表末尾，不跨越 isolate 边界，不过滤来源 */
    public static final EventOptions DEFAULT = new EventOptions(false, false, null);

    private final boolean prepend;
    private final boolean global;
    private final Predicate<Context> filter;

    public EventOptions(boolean prepend, boolean global) {
        this(prepend, global, null);
    }

    /**
     * @param filter 可选来源过滤：以事件发射 Context 为入参，返回 false 时跳过该监听器
     */
    public EventOptions(boolean prepend, boolean global, Predicate<Context> filter) {
        this.prepend = prepend;
        this.global = global;
        this.filter = filter;
    }

    public static EventOptions defaults() {
        return DEFAULT;
    }

    public boolean prepend() {
        return prepend;
    }

    public boolean global() {
        return global;
    }

    /** 来源 Context 过滤谓词；null 表示不过滤 */
    public Predicate<Context> filter() {
        return filter;
    }

    public EventOptions withPrepend(boolean value) {
        return new EventOptions(value, global, filter);
    }

    public EventOptions withGlobal(boolean value) {
        return new EventOptions(prepend, value, filter);
    }

    public EventOptions withFilter(Predicate<Context> predicate) {
        return new EventOptions(prepend, global, predicate);
    }

    boolean accepts(Context source, boolean globalOnly) {
        if (globalOnly && !global) {
            return false;
        }
        if (filter == null) {
            return true;
        }
        return source != null && filter.test(source);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof EventOptions other
                && prepend == other.prepend && global == other.global
                && Objects.equals(filter, other.filter);
    }

    @Override
    public int hashCode() {
        return Objects.hash(prepend, global, filter);
    }

    @Override
    public String toString() {
        return "EventOptions{prepend=" + prepend + ", global=" + global
                + ", filter=" + (filter != null) + "}";
    }
}
