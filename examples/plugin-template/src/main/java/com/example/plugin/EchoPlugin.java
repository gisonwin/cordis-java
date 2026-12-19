package com.example.plugin;

import com.cordis.Context;
import com.cordis.ServicePlugin;
import com.cordis.config.CordisConfigLoader;

import java.util.List;
import java.util.Map;

/**
 * 最小外部插件模板：读取配置、提供服务、注册可逆清理副作用。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class EchoPlugin extends ServicePlugin implements EchoService, CordisConfigLoader.ConfigAware {

    private String prefix = "echo";
    private volatile boolean closed;

    public EchoPlugin() {
        super("echo");
    }

    @Override
    public List<String> provides() {
        return List.of("echo");
    }

    @Override
    public void configure(Map<String, Object> options) {
        Object value = options.get("prefix");
        if (value != null) {
            prefix = String.valueOf(value);
        }
    }

    @Override
    protected void setup(Context ctx) {
        ctx.provide("echo", this);
        ctx.effect("echo-session", () -> closed = true);
    }

    @Override
    public String echo(String message) {
        if (closed) {
            throw new IllegalStateException("echo plugin is closed");
        }
        return prefix + ":" + message;
    }

    public boolean isClosed() {
        return closed;
    }
}
