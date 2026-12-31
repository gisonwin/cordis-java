package com.cordis;

import com.cordis.effect.EffectStack;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class EffectStackTest {

    @Test
    void disposeAllIsLifo() {
        EffectStack stack = new EffectStack();
        List<String> log = new ArrayList<>();
        stack.push("p", "first", () -> log.add("first"));
        stack.push("p", "second", () -> log.add("second"));
        stack.push("p", "third", () -> log.add("third"));

        stack.disposeAll();

        assertEquals(List.of("third", "second", "first"), log);
        assertTrue(stack.isEmpty());
    }

    @Test
    void disposeOwnerKeepsOtherOwnerEffects() {
        EffectStack stack = new EffectStack();
        List<String> log = new ArrayList<>();
        stack.push("A", "a1", () -> log.add("a1"));
        stack.push("B", "b1", () -> log.add("b1"));
        stack.push("A", "a2", () -> log.add("a2"));
        stack.push("B", "b2", () -> log.add("b2"));

        // 交错 effect：只撤销 A 的，B 的必须保留
        stack.disposeOwner("A");
        assertEquals(List.of("a2", "a1"), log);
        assertEquals(2, stack.size());

        // 后续 disposeAll 只剩 B 的两个，按 LIFO
        stack.disposeAll();
        assertEquals(List.of("a2", "a1", "b2", "b1"), log);
    }

    @Test
    void disposeOwnerIsIdempotent() {
        EffectStack stack = new EffectStack();
        List<String> log = new ArrayList<>();
        stack.push("A", "a1", () -> log.add("a1"));

        stack.disposeOwner("A");
        stack.disposeOwner("A");

        assertEquals(1, log.size());
    }

    /** 某个 effect 抛 Error（非 RuntimeException）时，其余 effect 仍要被撤销（best-effort） */
    @Test
    void disposeAllContinuesPastError() {
        EffectStack stack = new EffectStack();
        List<String> log = new ArrayList<>();
        stack.push("p", "ok-1", () -> log.add("ok-1"));
        stack.push("p", "error-undo", () -> { throw new StackOverflowError("boom"); });
        stack.push("p", "ok-2", () -> log.add("ok-2"));

        StackOverflowError thrown = assertThrows(StackOverflowError.class, stack::disposeAll);
        assertEquals("boom", thrown.getMessage());

        // 三个 effect 全部执行过：LIFO 顺序 ok-2 → error → ok-1
        assertEquals(List.of("ok-2", "ok-1"), log,
                "抛 Error 的 effect 本身不写日志，但前后两个正常 effect 必须都被撤销");
        assertTrue(stack.isEmpty(), "dispose 后栈必须清空，不管中间是否有 Error");
    }
}
