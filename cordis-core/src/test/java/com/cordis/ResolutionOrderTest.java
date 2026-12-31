package com.cordis;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 统一解析入口（resolveRaw）的固定顺序验证：
 * 标签 realm → 父链本地服务 → ServiceLocator（后装优先）→ isolate 边界停止。
 */
class ResolutionOrderTest {

    @Test
    void realmTakesPrecedenceThenLocatorThenParentFallback() {
        Context root = new Context();
        root.provide("db", "ROOT-DB");

        // 父链本地服务优先于 locator
        root.useServiceLocator(name -> name.equals("db") ? "LOCATOR-DB" : null);
        assertEquals("ROOT-DB", root.resolve("db"));

        // 本地无服务时回退到 locator（后装优先）
        root.useServiceLocator(name -> name.equals("cache") ? "LOCATOR-CACHE" : null);
        assertEquals("LOCATOR-CACHE", root.resolve("cache"));

        // 标签 realm 覆盖优先于本地/父链/locator
        Context blue = root.isolate("db", "blue");
        blue.provide("db", "BLUE-DB");
        assertEquals("BLUE-DB", blue.resolve("db"));

        // 有 realm 覆盖但尚无绑定：隔离语义，不回退父链
        Context red = root.isolate("db", "red");
        assertTrue(red.resolveOptional("db").isEmpty());

        root.dispose();
    }
}
