package com.cordis;

import java.util.Objects;

/**
 * 类型化服务键：把字符串服务名与期望类型绑定，配合 {@link Context#access(ServiceKey)}
 * 与 {@link ServiceRef} 提供类型安全的服务访问。
 *
 * @param <T> 服务实例类型
 */
public final class ServiceKey<T> {

    private final String name;
    private final Class<T> type;

    private ServiceKey(String name, Class<T> type) {
        this.name = Objects.requireNonNull(name, "name");
        this.type = type;
    }

    /** 创建带类型校验的服务键 */
    public static <T> ServiceKey<T> of(String name, Class<T> type) {
        Objects.requireNonNull(type, "type");
        return new ServiceKey<>(name, type);
    }

    /** 创建无类型校验的服务键（退化为 Object） */
    public static ServiceKey<Object> of(String name) {
        return new ServiceKey<>(name, null);
    }

    public String name() {
        return name;
    }

    public Class<T> type() {
        return type;
    }

    T cast(Object instance) {
        if (type == null) {
            @SuppressWarnings("unchecked")
            T value = (T) instance;
            return value;
        }
        return type.cast(instance);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ServiceKey<?> key)) {
            return false;
        }
        return name.equals(key.name) && Objects.equals(type, key.type);
    }

    @Override
    public int hashCode() {
        return Objects.hash(name, type);
    }

    @Override
    public String toString() {
        return type == null ? name : name + "<" + type.getSimpleName() + ">";
    }
}
