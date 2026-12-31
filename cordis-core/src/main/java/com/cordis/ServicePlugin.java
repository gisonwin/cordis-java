package com.cordis;

import com.cordis.util.Failures;

import java.util.List;
import java.util.Objects;

/**
 * Service 子类形态插件（Cordis 的第二种插件形态）。
 *
 * <p>不同于函数式 Plugin，ServicePlugin 是有生命周期的对象：
 * setup → start → stop。内核调用 apply（final），内部编排三阶段：
 * setup 注册服务/事件/effect；start 在 ready 阶段执行；stop 在 Context dispose 时作为 effect 自动执行。</p>
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public abstract class ServicePlugin implements Plugin {

    private String name;

    public ServicePlugin() {
    }

    public ServicePlugin(String name) {
        this.name = name;
    }

    @Override
    public final String name() {
        return name != null ? name : getClass().getSimpleName();
    }

    public ServicePlugin setName(String name) {
        this.name = name;
        return this;
    }

    @Override
    public List<String> inject() {
        return List.of();
    }

    @Override
    public List<String> provides() {
        return List.of();
    }

    /** 子类实现：注册服务/事件/effect */
    protected abstract void setup(Context ctx);

    /** 启动（依赖就绪后，ready 阶段调用） */
    public void start(Context ctx) {
    }

    /** 停止（Context dispose 时调用） */
    public void stop(Context ctx) {
    }

    /** 内核入口：编排 setup → ready(start) → dispose(stop) */
    @Override
    public final void apply(Context ctx) {
        Objects.requireNonNull(ctx, "ctx");
        setup(ctx);
        // stop 在 start 之后入栈：LIFO 保证先 stop，再回收 start 中注册的资源。
        ctx.onReady(() -> {
            Throwable failure = null;
            try {
                start(ctx);
            } catch (Throwable t) {
                failure = t;
            }
            // start 抛 Error 时仍注册 stop 清理
            try {
                ctx.effect("service-stop:" + name(), () -> stop(ctx));
            } catch (Throwable t) {
                failure = Failures.merge(failure, t);
            }
            Failures.rethrow(failure);
        });
    }
}
