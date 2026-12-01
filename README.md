# Mixin Type Analysis

[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](https://opensource.org/licenses/MIT)
![Java 25](https://img.shields.io/badge/Java-25-orange?logo=openjdk&logoColor=white)
![Maven](https://img.shields.io/badge/Maven-C71A36?logo=apachemaven&logoColor=white)

Mixin Type Analysis（MixinTA）是一个 Fabric 模组，在 Mixin 应用后分析并改写 JVM 字节码，将方法签名中的类型迁移传播到相关调用点、局部值和容器元素。

| 项目          | 信息                                            |
| ------------- | ----------------------------------------------- |
| Mod ID        | `mixinta`                                       |
| Maven 坐标    | `love.crysh:mixin-type-analysis:0.1.0-Snapshot` |
| Fabric Loader | 0.20.1+                                         |
| Mixin         | 0.8.7                                           |

## 工作方式

MixinTA 从模组登记的普通 Mixin 配置中发现迁移声明。类加载时，Fabric 前置处理和 Mixin 转换先完成，随后 MixinTA 在 class 定义前接收 Mixin 输出并分析。

MixinTA 根据目标方法和替换实现的签名差异推导迁移，并结合可达数据流、调用关系、容器元素传播及派发条件确定改写。它会为整批输入生成转换计划，完成输出验证后统一发布结果。分析约束无法满足时，MixinTA 汇总诊断并终止启动流程。

当前实现覆盖部分 primitive 参数与返回值变化、`long` 与引用类型之间的表示迁移，以及若干容器元素传播路径。具体能力取决于迁移涉及的调用点、来源规则和容器行为。

MixinTA 注解的完整用法与属性说明见 [anno.md](docs/anno.md)。

## 示例：将 packed long 迁移为 BlockPos

示例将 `add(long, long)` 的两个参数及返回值迁移为 `BlockPos`，并将 `format(long)` 的参数迁移为 `BlockPos`。业务代码从 `Map` 读取输入、将结果写入 `List`，最后格式化输出。`BlockPos.asLong()` 将坐标编码进一个 `long`，因此 packed 表示会受到位宽限制，直接用三维坐标运算则保留坐标分量。

### 原始业务代码

```java
public final class Main {
    public static void main(String[] args) {
        Map<String, Long> inputs = new HashMap<>();
        inputs.put("a", new BlockPos(33554431, 2047, -33554432).asLong());
        inputs.put("b", new BlockPos(1, 1, -1).asLong());
        inputs.put("c", new BlockPos(553434453, 12550821, 25101648).asLong());
        inputs.put("d", new BlockPos(114514, -5201314, 1119).asLong());

        List<Long> results = new ArrayList<>();
        results.add(add(inputs.get("a"), inputs.get("b")));
        results.add(add(inputs.get("c"), inputs.get("d")));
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

### MixinTA 替换实现

```java
@Mixin(value = Main.class, remap = false)
public class MainMixin {
    @TypedOverwrite(method = "add(JJ)J")
    private static BlockPos add(BlockPos a, BlockPos b) {
        return new BlockPos(
                a.x() + b.x(),
                a.y() + b.y(),
                a.z() + b.z());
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

MixinTA 将调用点和容器元素迁移到 `BlockPos` 表示，并保留必要的空值检查。上例仅展示声明形态，注解属性、规则绑定及容器契约的解释统一见 [`docs/anno.md`](docs/anno.md)。

### 转换后的等价源码

迁移后，`Map` 的 value 类型、`List` 的元素类型以及 `add` 的参数和返回类型都变为 `BlockPos`。`READ` 规则对应的容器读取仍保留原拆箱操作的空值检查。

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

### 结果对比

| 输入                                                         | packed long 运算结果           | `BlockPos` 分量运算结果          |
| ------------------------------------------------------------ | ------------------------------ | -------------------------------- |
| `(33554431, 2047, -33554432) + (1, 1, -1)`                   | `(-33554432, -2048, 33554431)` | `(33554432, 2048, -33554433)`    |
| `(553434453, 12550821, 25101648) + (114514, -5201314, 1119)` | `(16678055, 1283, 25102767)`   | `(553548967, 7349507, 25102767)` |

## Fabric 接入

将 MixinTA 作为 Fabric 模组依赖，并在模组元数据中登记普通 Mixin 配置：

```json
{
  "depends": {
    "mixinta": "*"
  },
  "mixins": ["example.mixins.json"]
}
```

Mixin 配置使用标准格式：

```json
{
  "required": true,
  "package": "example.mixin",
  "compatibilityLevel": "JAVA_25",
  "mixins": ["MainMixin"]
}
```

普通 Mixin 配置决定声明发现范围。`@TypedOverwrite`、`@TypeRule` 和 `@ContainerRule` 随对应 Mixin 一起发现和处理。

## 诊断与字节码导出

分析失败时，MixinTA 汇总未解决约束并以 `TypedOverwriteException` 报告。

```text
-Dmixinta.diagnostics=verbose
```

该参数启用更详细的传播证据。需要检查转换后的 class 时，可启用导出：

```text
-Dmixinta.debug.export=true
```

class 文件写入启动进程工作目录下的 `.mixinta.out/class/`，可使用 `javap -c -p` 检查。

## 构建与测试

使用 JDK 25 和 Maven。核心测试在仓库根目录运行：

```powershell
mvn test
```

Fabric 集成测试在独立 JVM 中验证 Loader、Mixin、Agent、JiJ 和类加载生命周期。按需在 testmod 工程运行定向测试：

```powershell
mvn -f exp-fabric-testmod/pom.xml "-Dit.test=TypedOverwriteIT#methodName" verify
```

构建顺序、测试选择和手动启动说明见各工程 README。

## 工程结构

| 路径                  | 职责                       |
| --------------------- | -------------------------- |
| `src/`                | MixinTA 模组实现与核心测试 |
| `exp/`                | 独立 Java 验证应用         |
| `exp-fabric/`         | Fabric Loader 验证启动器   |
| `exp-fabric-testmod/` | 验证模组与 Fabric 集成测试 |
| `docs/anno.md`        | MixinTA 注解使用参考       |
