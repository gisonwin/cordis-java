# Cordis 外部插件模板

仅依赖已发布的 `com.cordis:cordis-java` 与 JDK 21，不修改内核源码。复制本目录即可作为新插件起点。

```bash
# 先在仓库根目录安装内核到本地仓库
JAVA_HOME=/opt/java/jdk /opt/maven/bin/mvn install -DskipTests
# 再在模板目录构建测试
cd examples/plugin-template
JAVA_HOME=/opt/java/jdk /opt/maven/bin/mvn test
```

## 文件说明

| 文件 | 作用 |
|---|---|
| `pom.xml` | 独立 Maven 工程，`cordis.version` 指向本地安装的内核版本 |
| `src/main/java/com/example/plugin/EchoService.java` | 插件提供的业务契约接口 |
| `src/main/java/com/example/plugin/EchoPlugin.java` | `ServicePlugin` + `ConfigAware` 实现：声明 `provides`、读取 `options`、注册 `effect` 清理 |
| `src/test/java/com/example/plugin/EchoPluginTest.java` | classpath YAML 加载、服务解析、卸载清理测试 |
| `src/test/resources/cordis.yml` | 测试配置，由 `loadFromClasspath` 读取，避免依赖工作目录 |

## 配置示例

```yaml
plugins:
  echo:
    className: com.example.plugin.EchoPlugin
    provides: [echo]
    options:
      prefix: hi
```

加载前须由部署方放行插件包：

```java
CordisConfigLoader.allowPackages("com.example.plugin");
Context root = new Context();
// 测试资源：src/test/resources/cordis.yml，不依赖当前工作目录
PluginResolver resolver = CordisConfigLoader.loadFromClasspath(root, "cordis.yml");
// 生产配置也可使用文件路径：CordisConfigLoader.load(root, Path.of("cordis.yml"))
EchoService service = root.resolve("echo");
```

卸载后插件子 Context 被回收、`effect` 按 LIFO 撤销，服务不可再解析。详细说明见 `docs/EXTENDING.md`。
