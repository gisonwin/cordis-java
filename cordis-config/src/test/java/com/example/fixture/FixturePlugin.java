package com.example.fixture;

import com.cordis.Context;
import com.cordis.Plugin;

import java.util.List;

/** 供实例级 ConfigLoader 白名单隔离测试使用的外部包插件。 */
public final class FixturePlugin implements Plugin {

    @Override
    public String name() {
        return "fixture";
    }

    @Override
    public List<String> provides() {
        return List.of("fixture");
    }

    @Override
    public void apply(Context ctx) {
        ctx.provide("fixture", "fixture-value");
    }
}
