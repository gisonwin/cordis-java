package com.cordis;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class ContextTest {

    @Test
    void childInheritsParentServiceButNotViceVersa() {
        Context root = new Context();
        root.provide("database", "DB-ROOT");

        Context child = root.derive("child");
        child.provide("cache", "CACHE-CHILD");

        assertEquals("DB-ROOT", child.resolve("database"));
        assertEquals("CACHE-CHILD", child.resolve("cache"));
        // 父不可见子的私有服务
        assertTrue(root.resolveOptional("cache").isEmpty());
    }

    @Test
    void siblingContextsAreIsolated() {
        Context root = new Context();
        Context a = root.derive("a");
        Context b = root.derive("b");

        a.provide("secret", "A-ONLY");

        assertTrue(a.resolveOptional("secret").isPresent());
        assertTrue(b.resolveOptional("secret").isEmpty());
    }

    @Test
    void resolveMissingServiceThrows() {
        Context root = new Context();
        assertThrows(com.cordis.exception.ServiceNotFoundException.class,
                () -> root.resolve("nope"));
    }

    @Test
    void disposeRecursivelyRevertsEffects() {
        Context root = new Context();
        List<String> log = new ArrayList<>();

        Context child = root.derive("child");
        child.provide("childSvc", "x");
        child.effect("child timer", () -> log.add("child timer"));
        root.effect("root conn", () -> log.add("root conn"));

        root.dispose();

        assertEquals(List.of("child timer", "root conn"), log);
        assertTrue(root.isDisposed());
        assertTrue(child.isDisposed());
    }

    @Test
    void eventBubblesToParent() {
        Context root = new Context();
        List<Object> seen = new ArrayList<>();
        root.on("ready", seen::add);

        Context child = root.derive("child");
        child.emit("ready", "hello");

        assertEquals(List.of("hello"), seen);
    }

    @Test
    void doesNotUseDisposedContext() {
        Context root = new Context();
        root.dispose();
        assertThrows(com.cordis.exception.CordisException.class,
                () -> root.provide("x", "y"));
    }
}
