# Exp Fabric Test Mod

`exp-fabric-testmod` 是本仓库的 Fabric Loader 验证模组工程，包含可手动运行的示例模组和 Failsafe 集成测试。

## 工程边界

模组元数据通过 Fabric 标准 `mixins` 字段登记 Mixin 配置。MixinTA 根据 Mixin 的实际准备过程和目标绑定发现转换声明，不要求单独维护目标类清单或 MixinTA 专用配置。

主工程在编译期提供 MixinTA 注解与 API，打包时将 MixinTA JAR 放入 `META-INF/jars/`，并通过 Fabric 元数据作为 JiJ 模组加载。Exp 以 `provided` 依赖供示例模组编译，应用 JAR 由 [exp-fabric](../exp-fabric/README.md) 提供。

Failsafe 集成测试动态创建应用、Mixin 和运行目录，并在独立 JVM 中验证 Loader、Mixin、Agent、JiJ、类加载生命周期及转换行为。集成测试夹具与示例模组实现分离，因此修改 Exp 的业务代码不会要求同步维护测试场景。

## 集成测试

测试会启动多个 JVM 并动态编译 Java 夹具，完整运行耗时较长。默认按改动范围运行相关测试类，优先复用已有构建产物，并使用 `-Dit.test=测试类名` 定向验证。涉及多个集成路径、Agent、类加载生命周期或完整注入顺序的改动，再运行整个 Failsafe 套件。

完整集成测试命令：

```powershell
mvn -f exp-fabric-testmod/pom.xml verify
```

已有上游构建产物时，可定向运行单个测试类：

```powershell
mvn -f exp-fabric-testmod/pom.xml -Dit.test=TypedOverwriteIT verify
```

## 构建和手动运行

本地 Maven 仓库需要有 MixinTA 和 Exp。更新任一上游工程后，先安装对应产物，再构建桥接器和 testmod：

```powershell
mvn -DskipTests install
mvn -DskipTests -f exp/pom.xml install
mvn -DskipTests -f exp-fabric/pom.xml package
mvn -DskipTests -f exp-fabric-testmod/pom.xml package
```

从仓库根目录启动验证环境：

```powershell
./exp-fabric/run.ps1
```

测试结果位于 `target/failsafe-reports/`。检查通过数、失败数、错误数、跳过数和 Maven 退出码。更新根工程后需重新执行根工程 `install`，使 testmod 使用新构建的 JiJ JAR。
