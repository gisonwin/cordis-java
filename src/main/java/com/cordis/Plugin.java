package com.cordis;

import java.util.List;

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
}
