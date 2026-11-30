# Mixin Type Analysis

Mixin Type Analysis（MixinTA）是一个 Fabric 模组，在 Mixin 应用后分析并改写 class 字节码。

| Key           | Value                                           |
| ------------- | ----------------------------------------------- |
| Mod ID        | `mixinta`                                       |
| Maven 坐标    | `love.crysh:mixin-type-analysis:0.1.0-Snapshot` |
| Java          | JDK 25                                          |
| Fabric Loader | 0.20.1                                          |
| Mixin         | 0.8.7                                           |
| 许可证        | MIT                                             |

## 适用场景

MixinTA 面向需要对现有方法实现和调用方进行一致表示迁移的模组开发。它读取普通 Mixin 配置中的声明，在 Mixin 应用后构建固定输入，分析方法数据流、已知调用关系和容器元素，再生成并验证完整转换计划。

当前支持以下主要用法。

- 数值 primitive 参数类型迁移，例如让 `@TypedOverwrite` 实现使用 `double` 替换目标方法的 `int` 参数，并转换已知调用点。
- 数值 primitive 返回类型迁移，例如让替换实现返回 `long` 而目标方法返回 `int`，已分析的局部值和标准装箱可继续使用新类型，其余调用点转换回原返回类型。
- 引用表示迁移，例如将 `long` 参数或返回值转换为 `BlockPos`，并将变化传播到局部变量、容器元素和已知调用点。
- 与原描述符一致的 `@TypedOverwrite` 也由 MixinTA 分析和发布。

遇到未知来源、缺少规则、冲突或无法证明安全的用法时，MixinTA 汇总诊断并拒绝发布部分结果。

## 引用表示示例

向量相加示例将 `add(long, long)` 的两个参数和返回值都迁移为 `BlockPos(int x, int y, int z)`，输入经 `Map` 读取，结果写入 `List` 后再格式化输出。

### 原始 Main

`BlockPos.asLong()` 将 X、Z 各编码为 26 位，将 Y 编码为 12 位。原始 `add` 解码两个输入，逐坐标相加，再编码返回。

```java

public final class Main {

    public static void main(String[] args) {
        Map<String, Long> inputs = new HashMap<>();
        inputs.put("a", new BlockPos(33554431, 2047, -33554432).asLong());
        inputs.put("b", new BlockPos(1, 1, -1).asLong());
        inputs.put("c", new BlockPos(553434453, 12550821, 25101648).asLong());
        inputs.put("d", new BlockPos(114514, -5201314, 1119).asLong());

        List<Long> results = new ArrayList<>();
        long first = add(inputs.get("a"), inputs.get("b"));
        long second = add(inputs.get("c"), inputs.get("d"));
        results.add(first);
        results.add(second);
        LOGGER.info("Results: {}, {}", format(results.get(0)), format(results.get(1)));
    }

    private static long add(long a, long b) {
        BlockPos left = BlockPos.of(a);
        BlockPos right = BlockPos.of(b);
        return new BlockPos(
                left.x() + right.x(),
                left.y() + right.y(),
                left.z() + right.z()).asLong();
    }

    private static String format(long packed) {
        return BlockPos.of(packed).toString();
    }
}
```

### MainMixin 声明

参数、返回值和容器元素迁移从原方法与 `@TypedOverwrite` 实现的方法签名差异推导。`add` 的两个 `long` 参数及 `long` 返回值迁移为 `BlockPos`，`format` 的参数迁移为 `BlockPos`。规则通过 `TypeRule.overwrite` 绑定到对应的覆写方法。

```java
@Mixin(value = Main.class, remap = false)
public class MainMixin {

    @TypedOverwrite(method = "add(JJ)J")
    private static BlockPos add(BlockPos a, BlockPos b) {
        return new BlockPos(
                a.x() + b.x(),
                a.y() + b.y(),
                a.z() + b.z()
        );
    }

    @TypedOverwrite(method = "format(J)Ljava/lang/String;")
    private static String format(BlockPos value) {
        return value.toString();
    }

    @TypeRule(value = TypeRule.Kind.SOURCE,
            overwrite = "love.crysh.exp.fabric.testmod.mixin.MainMixin.add(Llove/crysh/exp/Main$BlockPos;Llove/crysh/exp/Main$BlockPos;)Llove/crysh/exp/Main$BlockPos;",
            method = "love.crysh.exp.Main$BlockPos.asLong()J")
    private static BlockPos keep(BlockPos value) {
        return value;
    }

    @TypeRule(value = TypeRule.Kind.READ,
            overwrite = "love.crysh.exp.fabric.testmod.mixin.MainMixin.add(Llove/crysh/exp/Main$BlockPos;Llove/crysh/exp/Main$BlockPos;)Llove/crysh/exp/Main$BlockPos;")
    @TypeRule(value = TypeRule.Kind.READ,
            overwrite = "love.crysh.exp.fabric.testmod.mixin.MainMixin.format(Llove/crysh/exp/Main$BlockPos;)Ljava/lang/String;")
    private static BlockPos read(BlockPos value) {
        return Objects.requireNonNull(value);
    }
}
```

`SOURCE` 规则将原来的 `asLong()` 调用替换为 `keep(BlockPos)`，保留输入对象。`READ` 规则将容器读取后的 `Long.longValue()` 替换为 `read(BlockPos)`，保留原拆箱操作对 null 的检查。返回迁移继续把 `add` 的结果传播到局部变量和 `List` 元素。

### 转换后的等价源码

`Map` 的 value 和 `List` 的元素类型随传播更新。

```java
public static void main(String[] args) {
    Map<String, BlockPos> inputs = new HashMap<>();
    inputs.put("a", new BlockPos(33554431, 2047, -33554432));
    inputs.put("b", new BlockPos(1, 1, -1));
    inputs.put("c", new BlockPos(553434453, 12550821, 25101648));
    inputs.put("d", new BlockPos(114514, -5201314, 1119));

    List<BlockPos> results = new ArrayList<>();
    BlockPos first = add(Objects.requireNonNull(inputs.get("a")), Objects.requireNonNull(inputs.get("b")));
    BlockPos second = add(Objects.requireNonNull(inputs.get("c")), Objects.requireNonNull(inputs.get("d")));
    results.add(first);
    results.add(second);
    LOGGER.info("Results: {}, {}",
            format(Objects.requireNonNull(results.get(0))),
            format(Objects.requireNonNull(results.get(1))));
}

private static BlockPos add(BlockPos a, BlockPos b) {
    return new BlockPos(a.x() + b.x(), a.y() + b.y(), a.z() + b.z());
}

private static String format(BlockPos value) {
    return value.toString();
}
```

三组数据的实际运行结果如下。

| 输入                                                         | 普通 Exp                       | MixinTA 注入后                   |
| ------------------------------------------------------------ | ------------------------------ | -------------------------------- |
| `(33554431, 2047, -33554432) + (1, 1, -1)`                   | `(-33554432, -2048, 33554431)` | `(33554432, 2048, -33554433)`    |
| `(-10, 20, 30) + (3, -5, -7)`                                | `(-7, 15, 23)`                 | `(-7, 15, 23)`                   |
| `(553434453, 12550821, 25101648) + (114514, -5201314, 1119)` | `(16678055, 1283, 25102767)`   | `(553548967, 7349507, 25102767)` |

## 声明注解

注解位于 `love.crysh.mixinta.anno` 包。

| 注解                  | 作用                                       |
| --------------------- | ------------------------------------------ |
| `@TypedOverwrite`     | 指定原方法名和 JVM 描述符，以及替换实现    |
| `@TypeRule`           | 声明 `SOURCE`、`READ` 或 `ENCODE` 规则     |
| `@ContainerRule`      | 描述自定义容器的分配、读写、清空或视图行为 |

`@TypedOverwrite.method` 使用原方法名和完整 JVM 描述符，例如 `add(JJ)J`。参数位置按 JVM 描述符顺序由签名差异推导，规则无需重复声明参数索引或迁移类别。`@TypeRule.overwrite` 使用实现方法的类名、方法名和完整 JVM 描述符，例如 `example.mixin.SubjectMixin.add(Lexample/BlockPos;Lexample/BlockPos;)Lexample/BlockPos;`。规则与覆写位于同一个 Mixin，且能够唯一推导绑定时可以省略 `overwrite`。跨类规则需显式填写绑定。一个辅助方法可以重复标注多个 `@TypeRule`，分别绑定到多个覆写。

普通引用参数和返回值迁移目前支持 `long -> object`。返回容器元素迁移根据泛型签名差异推导。参数数量及其他类型变化需符合当前支持范围。容器规则是对容器实际行为的契约，规则结构会被检查，行为正确性由规则作者负责。

## Fabric 接入

将 MixinTA 作为 Fabric 模组提供给 Loader，并在模组元数据中声明依赖。通过普通 `mixins` 字段登记 Mixin 配置，无需额外指定 MixinTA 专属目标列表或 Mixin 列表：

```json
{
  "depends": { "mixinta": "*" },
  "mixins": ["exp-fabric-testmod.mixins.json"]
}
```

Mixin 配置沿用标准格式：

```json
{
  "required": true,
  "package": "love.crysh.exp.fabric.testmod.mixin",
  "compatibilityLevel": "JAVA_25",
  "mixins": ["MainMixin"]
}
```

## 调试与诊断

分析失败时抛出 `TypedOverwriteException`，按声明和约束汇总错误。

设置 `-Dmixinta.diagnostics=verbose` 参数可请求更详细的传播证据。

设置 `-Dmixinta.debug.export=true` 可导出 MixinTA 处理后的 class 到进程工作目录下的 `.mixinta.out/class/`。

## 构建与验证

使用 JDK 25 和 Maven。根工程核心测试：

```powershell
mvn test
```

构建依赖并启动示例的步骤见三个子工程 README。

## 工程布局

| 路径                  | 职责                               |
| --------------------- | ---------------------------------- |
| `src/`                | MixinTA 模组                       |
| `exp/`                | 正常业务样例                       |
| `exp-fabric/`         | 启动 Exp 的 Fabric Loader 桥接工程 |
| `exp-fabric-testmod/` | MixinTA 测试模组与 Fabric 集成测试 |
