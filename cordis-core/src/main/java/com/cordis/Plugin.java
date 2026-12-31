package com.cordis;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * 插件：一切能力皆插件。
 *
 * <p>插件通过 name / inject / provides 声明元信息，在 apply 中注册服务与副作用。</p>
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public interface Plugin {

    /** 插件唯一名称（也作为其 Context 名称） */
    default String name() {
        return getClass().getSimpleName();
    }

    /** 依赖的服务名列表（按 ctx.resolve 解析） */
    default List<String> inject() {
        return List.of();
    }

    /** 本插件提供的服务名列表（供依赖图静态解析） */
    default List<String> provides() {
        return List.of();
    }

    /** 插件主体：在自己的子 Context 中注册服务、事件、effect */
    void apply(Context ctx);

    /**
     * 可选异步插件主体：默认委托同步 {@link #apply(Context)} 并返回已完成 Future。
     * 需要异步启动/IO 的插件可覆盖此方法（此时 apply 可实现为空），由
     * {@link Context#forkAsync(Plugin)} 或 {@link Fork#updateAsync(Plugin)} 驱动。
     */
    default CompletionStage<Void> applyAsync(Context ctx) {
        apply(ctx);
        return CompletableFuture.completedFuture(null);
    }

    /**
     * 可选配置校验器：null 表示不校验；实现 {@link ConfigSchema} 的插件默认以其自身作为校验器。
     */
    default ConfigSchema configSchema() {
        return this instanceof ConfigSchema schema ? schema : null;
    }

    /**
     * 可选：该插件为指定服务声明的拦截元数据（参与 {@link Context#resolveIntercept(String)}
     * 的合并，优先级高于祖先 {@link Context#intercept(String, Object)} 元数据）。
     */
    default Object injectMetadata(String serviceName) {
        return null;
    }
}
