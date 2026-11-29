# Mixin Type Analysis

Mixin Type Analysis（MixinTA）是一个 Fabric 模组，在 Mixin 应用后分析并改写 class 字节码。它让 `@TypedOverwrite` 的实现方法可以改变目标方法的参数表示，并把可证明兼容的变化传播到已发现的调用点和容器存储。

| 项目 | 值 |
| --- | --- |
| Mod ID | `mixinta` |
| Maven 坐标 | `love.crysh:mixin-type-analysis:0.1.0-Snapshot` |
| Java | JDK 25 |
| Fabric Loader | 0.20.1 |
| Mixin | 0.8.7 |
| 许可证 | MIT |

## 适用场景

MixinTA 面向需要对现有方法实现和调用方进行一致表示迁移的模组开发。它读取普通 Mixin 配置中的声明，在 Mixin 应用后构建固定输入，分析方法数据流、已知调用关系和容器元素，再生成并验证完整转换计划。

当前支持两类主要用法：

- 数值 primitive 参数类型迁移，例如让 `@TypedOverwrite` 实现使用 `double` 替换目标方法的 `int` 参数，并转换已知调用点。
- 数值 primitive 返回类型迁移，例如让替换实现返回 `long` 而目标方法返回 `int`，已分析的局部值和标准装箱可继续使用新类型，其余调用点转换回原返回类型。
- 引用表示迁移，例如将 `long` 参数及其局部变量、队列或集合中的已知传播路径转换为 `BlockPos`。
- 与原描述符一致的覆盖也由 MixinTA 分析和发布，避免同一模组混用两套 overwrite 路径。

分析以正确性为先。遇到未知来源、缺少规则、冲突或无法证明安全的用法时，MixinTA 汇总诊断并拒绝发布部分结果。

## 引用表示示例

目标类拥有 `lookup(long)`，调用方将 `BlockPos` 编码为 `long` 后经队列传递：

```java
static int lookup(long packed) {
    return (int) (packed ^ (packed >>> 32));
}

static int process(BlockPos position) {
    Queue<Long> queue = new ArrayDeque<>();
    queue.add(position.asLong());
    long next = queue.remove();
    return lookup(next);
}
```

Mixin 声明新的参数类型，并提供来源、读取和旧表示编码规则：

```java
@Mixin(value = Util.class, remap = false)
public class UtilMixin {
    @TypedOverwrite(
            method = "lookup(J)I",
            parameters = @ParameterMigration(parameter = 0, rules = UtilMixin.class))
    public static int lookup(BlockPos value) {
        long packed = value.packed();
        return (int) (packed ^ (packed >>> 32));
    }

    @TypeRule(value = TypeRule.Kind.SOURCE,
            method = "example/Main$BlockPos.asLong()J")
    private static BlockPos keep(BlockPos value) {
        return value;
    }

    @TypeRule(TypeRule.Kind.READ)
    private static BlockPos read(BlockPos value) {
        return Objects.requireNonNull(value);
    }

    @TypeRule(TypeRule.Kind.ENCODE)
    private static long encode(BlockPos value) {
        return value.packed();
    }
}
```

转换后的类型关系相当于：

```java
static int lookup(BlockPos value) { ... }

static int process(BlockPos position) {
    Queue<BlockPos> queue = new ArrayDeque<>();
    queue.add(position);
    BlockPos next = Objects.requireNonNull(queue.remove());
    return lookup(next);
}
```

这只是便于理解的 Java 形态。实际结果由 MixinTA 直接改写字节码，注解仍保留在最终目标方法上，便于通过导出 class 检查声明来源。

## 声明注解

注解位于 `love.crysh.mixinta.anno` 包。

| 注解 | 作用 |
| --- | --- |
| `@TypedOverwrite` | 指定原方法名和 JVM 描述符，以及替换实现 |
| `@ParameterMigration` | 为某个参数指定表示规则类 |
| `@TypeRule` | 声明 `SOURCE`、`READ` 或 `ENCODE` 规则 |
| `@ContainerRule` | 描述自定义容器的分配、读写、清空或视图行为 |

`method` 使用原方法的完整 JVM 描述符，例如 `lookup(J)I`。引用表示迁移要求参数数量和返回类型符合当前支持范围。容器规则是对容器实际行为的契约，规则结构会被检查，行为正确性由规则作者负责。

## Fabric 接入

将 MixinTA 作为 Fabric 模组提供给 Loader，并在模组元数据中声明依赖。通过普通 `mixins` 字段登记 Mixin 配置，无需额外指定 MixinTA 专属目标列表或 Mixin 列表：

```json
{
  "depends": { "mixinta": "*" },
  "mixins": ["example.mixins.json"]
}
```

Mixin 配置沿用标准格式：

```json
{
  "required": true,
  "package": "example.mixin",
  "compatibilityLevel": "JAVA_25",
  "mixins": ["UtilMixin"]
}
```

MixinTA 从 Mixin 的实际准备与生效绑定中发现声明和目标。运行时处理顺序为 `Fabric 前置处理 -> Mixin -> MixinTA -> 类定义`。分析输入来自启动时可枚举的 Knot class 来源和实际登记的生成类，整个批次通过分析和输出校验后再发布。

MixinTA 需要在目标类定义前完成准备，并依赖 JVM 动态附加 Agent。当前运行时面向单个 Knot ClassLoader 的启动来源。已定义类、运行时新增且未登记的生成类、字段或数组传播、反射、未知容器行为及开放派发等情况可能无法分析，具体由诊断指出。接口 default 方法冲突、目标身份复用等部分场景也有明确的当前支持边界。

## 调试与诊断

分析失败时抛出 `TypedOverwriteException`，按声明和约束汇总错误。设置以下 JVM 参数可请求更详细的传播证据：

```text
-Dmixinta.diagnostics=verbose
```

设置 `-Dmixinta.debug.export=true` 可导出 MixinTA 处理后的 class 到进程工作目录下的 `.mixinta.out/class/`。可用 `javap -c -p` 检查最终字节码。Exp 示例的参数传递方式见 [exp-fabric](exp-fabric/README.md)。

## 构建与验证

使用 JDK 25 和 Maven。根工程核心测试：

```powershell
mvn test
```

完整 Fabric 集成测试会启动多个独立 JVM 并动态编译夹具，通常只需在涉及 Agent、类加载生命周期或整体注入链路时运行。构建依赖并启动示例的步骤见三个子工程 README。集成测试选择和耗时说明见 [exp-fabric-testmod](exp-fabric-testmod/README.md)。

## 工程布局

| 路径 | 职责 |
| --- | --- |
| `src/` | MixinTA 模组和核心分析实现 |
| `exp/` | 不依赖 Fabric 的业务与表示传播样例 |
| `exp-fabric/` | 启动 Exp 的 Fabric Loader 桥接工程 |
| `exp-fabric-testmod/` | MixinTA 示例模组与 Fabric 集成测试 |

各工程使用独立 Maven POM。核心 API、运行时接入和支持边界以本 README 为准，实验工程的专属命令分别在对应 README 中说明。

## 许可证

本项目使用 MIT License，作者标识为 `AxorBisInfinitive`。
