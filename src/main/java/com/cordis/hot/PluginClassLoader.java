package com.cordis.hot;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.Objects;

/**
 * 插件级类加载器：每个插件版本独立 URLClassLoader。
 *
 * <p>父加载器优先策略保证内核 API、protobuf/gRPC 契约与 JDK 类跨版本保持同一类型身份；
 * 插件自身实现类从给定 classpath 加载，热替换时创建新加载器并关闭旧加载器释放类。</p>
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class PluginClassLoader extends URLClassLoader {

    private volatile boolean closed;

    public PluginClassLoader(ClassLoader parent, Path... classpath) {
        super(toUrls(classpath), Objects.requireNonNull(parent, "parent"));
    }

    /** 是否已关闭（关闭后类已加载对象仍可用，但新类加载请求将失败） */
    public boolean isClosed() {
        return closed;
    }

    @Override
    public void close() throws IOException {
        closed = true;
        super.close();
    }

    private static URL[] toUrls(Path... classpath) {
        Objects.requireNonNull(classpath, "classpath");
        if (classpath.length == 0) {
            throw new IllegalArgumentException("classpath must not be empty");
        }
        URL[] urls = new URL[classpath.length];
        for (int i = 0; i < classpath.length; i++) {
            Path entry = Objects.requireNonNull(classpath[i], "classpath[" + i + "]");
            try {
                urls[i] = entry.toUri().toURL();
            } catch (MalformedURLException e) {
                throw new IllegalArgumentException("Invalid classpath entry: " + entry, e);
            }
        }
        return urls;
    }
}
