package com.cordis.proto;

import java.util.Objects;

/**
 * protobuf 服务键：全限定服务名（FQN），替代 Cordis 原生的字符串键。
 *
 * <p>服务注册与解析均使用 FQN，便于跨语言与版本化管理。</p>
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class ProtoServiceKey {

    private final String fqn;

    public ProtoServiceKey(String fqn) {
        this.fqn = Objects.requireNonNull(fqn, "fqn");
        if (fqn.isBlank()) {
            throw new IllegalArgumentException("fqn must not be blank");
        }
    }

    /** 从带 @ProtoService 注解的接口创建键 */
    public static ProtoServiceKey of(Class<?> serviceInterface) {
        ProtoService ann = serviceInterface.getAnnotation(ProtoService.class);
        if (ann == null) {
            throw new IllegalArgumentException(
                    "Interface " + serviceInterface.getName() + " is not annotated with @ProtoService");
        }
        return new ProtoServiceKey(ann.value());
    }

    /** 从 FQN 字符串创建键 */
    public static ProtoServiceKey ofFqn(String fqn) {
        return new ProtoServiceKey(fqn);
    }

    public String fqn() {
        return fqn;
    }

    /** 包名（版本化依据） */
    public String packageName() {
        int dot = fqn.lastIndexOf('.');
        return dot < 0 ? "" : fqn.substring(0, dot);
    }

    /** 服务短名 */
    public String shortName() {
        int dot = fqn.lastIndexOf('.');
        return dot < 0 ? fqn : fqn.substring(dot + 1);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof ProtoServiceKey)) {
            return false;
        }
        return fqn.equals(((ProtoServiceKey) o).fqn);
    }

    @Override
    public int hashCode() {
        return fqn.hashCode();
    }

    @Override
    public String toString() {
        return fqn;
    }
}
