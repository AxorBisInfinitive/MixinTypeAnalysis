# Exp

`exp` 是独立的 Java 应用工程，用作本仓库的可替换验证对象。它不依赖 Fabric Loader、Mixin 或 MixinTA API，可单独编译，也可由 `exp-fabric` 装入 Fabric 测试环境。

## 构建

在仓库根目录运行：

```powershell
mvn -f exp/pom.xml clean package
```

构建会生成应用 JAR、sources JAR，以及 `exp/target/runtime/` 下的日志配置和运行时依赖。Exp 使用 SLF4J API，Log4j2 provider 由该工程的 runtime 提供，不打入应用 JAR。

## 运行

需要在 Fabric、Mixin 和 MixinTA 环境中加载应用时，按 [exp-fabric](../exp-fabric/README.md) 的步骤构建并启动。桥接器通过 `-ExpJar` 和 `-ExpRuntimeDirectory` 选择应用 JAR 及其匹配的日志运行时。
