package com.cordis.effect;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 可逆副作用栈：LIFO 撤销 + owner 隔离 + 并发安全。
 *
 * <p>undo 在锁外执行，避免回调重入死锁。</p>
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class EffectStack {

    private final Deque<Effect> stack = new ArrayDeque<>();
    private final ReentrantLock lock = new ReentrantLock();

    /** 压入一个同步 effect */
    public Effect push(String owner, String description, AutoCloseable undo) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(undo, "undo");
        Effect effect = new Effect(owner, description, undo);
        lock.lock();
        try {
            stack.push(effect);
        } finally {
            lock.unlock();
        }
        return effect;
    }

    /** 压入一个异步 effect（dispose 时等待 closeAsync 完成） */
    public Effect pushAsync(String owner, String description, AsyncEffect undo) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(undo, "undo");
        Effect effect = Effect.async(owner, description, undo);
        lock.lock();
        try {
            stack.push(effect);
        } finally {
            lock.unlock();
        }
        return effect;
    }

    /** LIFO 撤销全部（undo 在锁外执行，单个失败不阻断其余） */
    public void disposeAll() {
        List<Effect> batch;
        lock.lock();
        try {
            batch = new ArrayList<>(stack);
            stack.clear();
        } finally {
            lock.unlock();
        }
        disposeAllBestEffort(batch);
    }

    /** 逐个执行 undo，聚合并延迟抛出失败，保证所有 effect 都被尝试回收 */
    private static void disposeAllBestEffort(List<Effect> batch) {
        Throwable first = null;
        for (Effect effect : batch) {
            try {
                effect.dispose();
            } catch (Throwable t) {
                if (first == null) {
                    first = t;
                } else {
                    first.addSuppressed(t);
                }
            }
        }
        if (first != null) {
            if (first instanceof RuntimeException re) {
                throw re;
            }
            if (first instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(first);
        }
    }

    /** 撤销指定 owner 的 effect（保持相对顺序），其他 owner 按原顺序保留。 */
    public void disposeOwner(String owner) {
        List<Effect> toDispose = new ArrayList<>();
        Deque<Effect> kept = new ArrayDeque<>();
        lock.lock();
        try {
            Iterator<Effect> it = stack.iterator();
            while (it.hasNext()) {
                Effect e = it.next();
                if (owner.equals(e.owner())) {
                    toDispose.add(e);
                } else {
                    kept.push(e);
                }
            }
            Deque<Effect> restored = new ArrayDeque<>();
            while (!kept.isEmpty()) {
                restored.push(kept.pop());
            }
            stack.clear();
            stack.addAll(restored);
        } finally {
            lock.unlock();
        }
        disposeAllBestEffort(toDispose);
    }

    /**
     * 按实例移除一个尚未撤销的 effect（用于同名资源替换时丢弃旧注册）。
     * 不执行 undo；调用方应先自行处理旧资源。
     */
    public boolean remove(Effect effect) {
        if (effect == null) {
            return false;
        }
        lock.lock();
        try {
            return stack.remove(effect);
        } finally {
            lock.unlock();
        }
    }

    public int size() {
        lock.lock();
        try {
            return stack.size();
        } finally {
            lock.unlock();
        }
    }

    public boolean isEmpty() {
        return size() == 0;
    }
}
