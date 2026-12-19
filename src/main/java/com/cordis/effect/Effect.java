package com.cordis.effect;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 可逆副作用：注册时给出 undo，撤销时幂等执行一次。
 * owner 用于按来源独立撤销；CAS 保证并发 dispose 下 undo 只执行一次。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class Effect {

    private final String owner;
    private final String description;
    private final AutoCloseable undo;
    private final AtomicBoolean disposed = new AtomicBoolean(false);

    public Effect(String owner, String description, AutoCloseable undo) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.description = description;
        this.undo = Objects.requireNonNull(undo, "undo");
    }

    public String owner() {
        return owner;
    }

    public String description() {
        return description;
    }

    public boolean disposed() {
        return disposed.get();
    }

    /** 执行一次撤销（并发幂等） */
    public void dispose() {
        if (!disposed.compareAndSet(false, true)) {
            return;
        }
        try {
            undo.close();
        } catch (Exception e) {
            throw new RuntimeException("Failed to dispose effect [" + description + "]", e);
        }
    }
}
