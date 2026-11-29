# Exp Fabric Launcher

`exp-fabric` 是本仓库的独立验证启动器。它实现 Fabric Loader 的 `GameProvider`，将普通 Java 工程 `exp` 作为待加载应用，并让 Loader 在应用其 Mixin 与 MixinTA 模组后启动业务入口。它是测试桥接工程，不是 Minecraft，也不是生产模组 API。

## 启动链路

启动器通过 `exp-fabric/src/main/resources/META-INF/services/` 注册 `ExpFabricProvider`，配置 Exp JAR 和运行目录，交给 Fabric Knot 加载验证模组，最后调用 `love.crysh.exp.Main`。

验证模组里的 Mixin 会修改 `Util` 方法。模组入口验证跨方法和容器传播结果，并启动 MixinTA 的 Agent 场景。这样可在没有 Minecraft 的情况下验证 Fabric Loader、Mixin、JiJ 和字节码转换链路。

Exp 的 SLF4J 与 Log4j2 配置由 Exp runtime 提供。`run.ps1` 将其与 Loader 运行依赖组合，并把 Fabric 的 Log4j handler 接入 Loader 日志系统。

## 构建和运行

从仓库根目录执行。首次构建或更新上游工程产物时，按依赖顺序安装根工程和 Exp，再打包桥接器和验证模组：

```powershell
mvn -DskipTests install
mvn -DskipTests -f exp/pom.xml install
mvn -DskipTests -f exp-fabric/pom.xml package
mvn -DskipTests -f exp-fabric-testmod/pom.xml package
```

启动示例：

```powershell
./exp-fabric/run.ps1
```

脚本默认读取 `exp/target/exp-0.1.0-Snapshot.jar`、`exp/target/runtime/`、`exp-fabric/target/` 和 `exp-fabric-testmod/target/` 下的构建产物，并将验证模组复制到 `exp-fabric/run/mods/`。

常用参数：

| 参数 | 用途 |
| --- | --- |
| `-ExpJar` | 指定要加载的业务 JAR |
| `-ExpRuntimeDirectory` | 指定与业务 JAR 对应的日志运行时目录 |
| `-RunDirectory` | 指定 Fabric 和 Exp 的运行目录 |
| `-JvmArgs` | 传入 JVM 参数，例如 `-Dmixinta.debug.export=true` |
| `-AppArgs` | 传入 Exp 主程序参数 |
| `-Port` | 设置 `exp.port` 系统属性 |

导出字节码的示例：

```powershell
./exp-fabric/run.ps1 -JvmArgs '-Dmixinta.debug.export=true'
```

结果写入启动进程工作目录下的 `.mixinta.out/class/`。可使用 `javap -c -p` 检查导出的 class。

## 集成测试

Fabric 集成测试由 [exp-fabric-testmod](../exp-fabric-testmod/README.md) 管理。此工程本身没有独立的 Failsafe 测试套件。日常改动应定向运行相关验证，完整套件仅用于高影响运行时改动或明确要求的回归。
