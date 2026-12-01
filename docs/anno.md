# MixinTA 注解参考

MixinTA 在 `love.crysh.mixinta.anno` 包中提供 `@TypedOverwrite`、`@TypeRule` 和 `@ContainerRule`。前两者标注方法，后者标注类，三者均保留到运行时并支持重复声明。

这些注解与 SpongePowered Mixin 注解配合使用。`@Mixin`、`@Shadow` 和注入器等负责 Mixin 的目标、成员及注入声明。MixinTA 注解分别描述方法替换、表示规则和自定义容器行为。将包含这些声明的 Mixin 配置登记在模组元数据中，MixinTA 就会沿普通 Mixin 配置发现并处理它们。

`@TypedOverwrite` 的目标方法签名与替换实现签名之差用于推导迁移意图。`@TypeRule` 为来源、读取和编码等表示转换提供辅助方法，`@ContainerRule` 描述自定义容器如何保存、读取和暴露元素。替换方法、规则辅助方法及容器实现应符合相应的行为契约。迁移范围取决于当前分析器能够建立的数据流、容器通道和派发前提，未满足的分析约束会在业务代码执行前报告。

## `TypedOverwrite`

### 用途与位置

将该注解标在 Mixin 类的方法上，声明该方法替换目标类中的方法。MixinTA 会在 Mixin 应用前准备声明，在 Mixin 应用后核对实际结果，再执行类型分析和字节码改写。

`@TypedOverwrite` 本身承担替换声明。标注方法位于普通 `@Mixin` 类中，并通过 Mixin 配置注册。

### 属性

| 属性 | 类型 | 默认值 | 用途 |
| --- | --- | --- | --- |
| `method` | `String` | `""` | 目标类中的原方法名和完整 JVM 描述符，例如 `"lookup(J)I"`。 |
| `aliases` | `String[]` | `{}` | `method` 省略时，供目标方法名称匹配使用的别名。 |
| `remap` | `boolean` | `true` | 是否使用 Mixin 映射信息解析目标方法。 |
| `constraints` | `String` | `""` | Mixin 约束表达式。空字符串表示无附加约束。 |

### 目标方法选择

建议显式填写 `method`，以明确目标方法并提升选择的确定性。描述符采用 JVM 格式，`J` 表示 `long`，引用类型使用 `Lpackage/type;`，例如 `lookup(J)I` 表示接收一个 `long`、返回 `int` 的方法。

省略 `method` 时，MixinTA 先按实现方法名及相同描述符寻找目标。精确匹配为空时，再使用实现方法名和 `aliases`，按参数数量筛选目标。筛选结果需要唯一，否则会报告错误。

显式 `method` 包含原目标的方法名和描述符。替换实现的签名由 Java 方法本身确定，两者的差异用于推导迁移意图。

### 示例

目标类中原方法为 `static int lookup(long value)`。实现将参数表示改为 `BlockPos`。

```java
@Mixin(targets = "example.Subject", remap = false)
public class SubjectMixin {
    @TypedOverwrite(method = "lookup(J)I")
    private static int lookup(BlockPos value) {
        return value.x();
    }
}
```

`lookup(J)I` 指向目标类中的原方法。MixinTA 根据替换方法的参数签名发现 `long -> BlockPos` 参数迁移。具体迁移是否受支持，还取决于该路径的调用点、容器和表示规则是否能被分析并改写。

### 当前使用边界

参数位置按目标和实现方法中的参数顺序对应。当前实现支持范围依迁移方向而异，包括部分 primitive 参数和返回值变化、`long` 与引用类型之间的迁移，以及已实现的容器元素传播路径。分析器会逐个验证调用点及其传播路径，并对当前无法安全分析或改写的路径报告诊断。

## `TypeRule`

### 用途与位置

将该注解标在静态、已实现的辅助方法上。它描述表示迁移中的一个规则。辅助方法应为单参数方法，参数和返回描述符必须符合规则类型及迁移表示。

`TypeRule` 可重复标在同一个辅助方法上。常见用途是让同一 `READ` 方法服务多个 `@TypedOverwrite` 声明。每条规则分别绑定到迁移声明。

### 属性

| 属性 | 类型 | 默认值 | 用途 |
| --- | --- | --- | --- |
| `value` | `TypeRule.Kind` | 必填 | 规则种类，可选 `SOURCE`、`READ`、`ENCODE`。 |
| `overwrite` | `String` | `""` | 所属 `@TypedOverwrite` 实现方法的完整键，格式为类名、方法名和实现方法 JVM 描述符。跨类绑定时必须填写。 |
| `method` | `String` | `""` | `SOURCE` 规则匹配的来源方法，格式为 `owner.name(descriptor)`。 |
| `binding` | `TypeRule.Binding` | `RECEIVER` | `SOURCE` 从来源方法的接收者还是参数取得绑定值。 |
| `parameter` | `int` | `0` | `binding = ARGUMENT` 时使用的来源方法参数下标，从 `0` 开始。 |
| `id` | `String` | `""` | 规则标识。省略时由声明位置生成。 |
| `version` | `int` | `1` | 规则版本，必须大于等于 `1`。 |

`overwrite` 的格式示例为 `example.mixin.SubjectMixin.lookup(Lexample/BlockPos;)I`。这里的描述符属于 Mixin 中的替换实现。规则位于同一个 Mixin，且实现可以被唯一识别时可省略。规则位于另一 Mixin 时需显式填写，并且规则 Mixin 通过普通 Mixin 配置注册并针对同一目标。

### 规则种类

| 种类 | 辅助方法形态 | 作用 |
| --- | --- | --- |
| `SOURCE` | 一个参数，返回新表示 | 识别原来产生 `long` 的来源调用，并以新表示的辅助调用替换。 |
| `READ` | 一个新表示参数，返回新表示 | 替代读取后的拆箱路径，并保留原路径要求的空值检查等行为。 |
| `ENCODE` | 一个新表示参数，返回 `long` | 在分析要求回到原 `long` 表示的路径上编码新表示。 |

`SOURCE` 的 `method` 必须包含 owner、方法名和完整描述符，且来源方法返回 `long`。例如 `example.BlockPos.asLong()J`。默认 `binding = RECEIVER` 时，辅助方法参数对应来源调用的接收者。使用 `binding = ARGUMENT` 时，辅助方法参数对应 `parameter` 选择的来源调用参数。

`SOURCE` 辅助方法返回新表示，并保持来源对象或值的含义。`READ` 辅助方法参数和返回值均为新表示类型，应承担原拆箱等操作的可观察行为。`ENCODE` 辅助方法参数为新表示，返回 `long`，规则作者须保证其纯度以及与原编码契约的对应关系。分析器检查方法的静态属性、参数数量和方法描述符，规则实现则负责满足业务语义契约。

### 同类规则示例

以下示例中，规则和覆写实现位于同一个 Mixin。由于目标规则绑定可以唯一推导，`overwrite` 可以省略。

```java
@Mixin(targets = "example.Subject", remap = false)
public class SubjectMixin {
    @TypedOverwrite(method = "lookup(J)I")
    private static int lookup(BlockPos value) {
        return value.x();
    }

    @TypeRule(value = TypeRule.Kind.SOURCE,
            method = "example.BlockPos.asLong()J")
    private static BlockPos keep(BlockPos value) {
        return value;
    }

    @TypeRule(TypeRule.Kind.READ)
    private static BlockPos read(BlockPos value) {
        return Objects.requireNonNull(value);
    }

    @TypeRule(TypeRule.Kind.ENCODE)
    private static long encode(BlockPos value) {
        return value.asLong();
    }
}
```

### 跨类规则示例

当规则辅助方法位于单独的规则 Mixin 中，`overwrite` 指向真实的替换实现，并使用替换实现描述符。该规则 Mixin 要进入标准 Mixin 配置的 `mixins` 列表，并指向同一目标类。

```java
@Mixin(targets = "example.Subject", remap = false)
public class SubjectMixin {
    @TypedOverwrite(method = "lookup(J)I")
    private static int lookup(BlockPos value) {
        return value.x();
    }
}

@Mixin(targets = "example.Subject", remap = false)
public class SubjectRulesMixin {
    @TypeRule(value = TypeRule.Kind.SOURCE,
            overwrite = "example.mixin.SubjectMixin.lookup(Lexample/BlockPos;)I",
            method = "example.BlockPos.asLong()J")
    private static BlockPos keep(BlockPos value) {
        return value;
    }
}
```

## `ContainerRule`

### 用途与位置

`ContainerRule` 是可重复的类级注解，描述自定义容器方法对元素通道的影响。它帮助 MixinTA 沿容器分配、写入、读取、别名和视图传播类型表示。

契约写在提供相关 `TypeRule` 的 Mixin 类上。该类可以是 `@TypedOverwrite` 所在 Mixin，也可以是独立的同目标规则 Mixin。独立规则 Mixin 必须在普通 Mixin 配置中注册，且其 `TypeRule` 必须绑定到对应替换实现。

容器契约描述方法应遵守的行为。MixinTA 检查方法存在性、描述符、操作结构及派发约束。容器实现还应保留元素身份、异常行为、访问顺序和声明的存储效果。

### 属性

| 属性 | 类型 | 默认值 | 用途 |
| --- | --- | --- | --- |
| `method` | `String` | 必填 | 容器方法的 owner、方法名和完整 JVM 描述符。 |
| `operation` | `ContainerRule.Operation` | 必填 | 对该方法声明的操作种类。 |
| `channel` | `int` | `0` | 根存储的元素通道，也对应容器泛型参数的位置，取非负整数。 |
| `parameter` | `int` | `-1` | `WRITE` 或 `READ_WRITE` 操作中元素参数的下标。 |
| `view` | `ContainerRule.View` | `NONE` | `VIEW` 操作建立的视图关系。 |
| `id` | `String` | 空字符串 | 契约标识。省略时使用方法键。 |
| `version` | `int` | `1` | 契约版本，必须大于等于 `1`。 |

`method` 示例为 `example.Box.put(Ljava/lang/Object;)V`。描述符使用擦除后的 JVM 类型。`parameter` 指定该容器方法自己的参数下标，与 `@TypedOverwrite` 中的迁移参数位置分别解释。写入操作的元素参数采用擦除类型 `Object`。当前契约结构将除元素参数以外的引用参数及非视图引用返回值视为独立效果，需通过受支持的契约形态表达。

### 操作种类

| 操作 | 声明的存储效果 | 结构要求摘要 |
| --- | --- | --- |
| `ALLOCATE` | 创建该通道为空的新根存储。 | 必须对应构造方法，构造方法返回 `void`。 |
| `WRITE` | 将指定参数写入元素通道。 | `parameter` 必须指定一个 `Object` 参数。 |
| `READ` | 读取通道元素并返回。 | 返回类型必须为擦除类型 `Object`。 |
| `READ_REMOVE` | 读取并移除通道元素。 | 返回类型必须为擦除类型 `Object`。 |
| `READ_WRITE` | 写入元素，同时读取并返回旧元素。 | `parameter` 必须指定一个 `Object` 参数，返回类型为 `Object`。 |
| `OBSERVE` | 观察容器结构等标量信息。 | 使用标量返回值，不指定元素参数。 |
| `CLEAR` | 清空该通道的存储。 | 返回类型必须为 `void`。 |
| `VIEW` | 返回与 receiver 相关的通道视图。 | 必须指定兼容返回类型的 `view`。 |

实例方法的可派发性必须满足结构验证要求。方法及其所属类需保证实际调用具有契约所需的固定派发条件。

### 视图关系

| 视图 | 返回关系 |
| --- | --- |
| `ALIAS` | 返回与原存储共享通道的别名类型。 |
| `ITERATOR` | `Iterator` 视图。 |
| `LIST_ITERATOR` | `ListIterator` 视图。 |
| `LIST` | `List` 视图。 |
| `SEQUENCE` | `Collection` 序列视图。 |
| `KEYS` | `Set` 键视图。 |
| `VALUES` | `Collection` 值视图。 |
| `ENTRIES` | `Set` 条目视图。 |
| `ENTRY` | `Map.Entry` 单个条目视图。 |

`view` 只用于 `operation = VIEW`。除 `ALIAS` 外，声明的视图关系还会与方法返回类型进行兼容性检查。

### 示例

下面的契约描述一个自定义 `Box<T>` 的构造、元素写入、读取和列表视图。它们作为类级注解放在规则 Mixin 上。

```java
@ContainerRule(method = "example.Box.<init>()V",
        operation = ContainerRule.Operation.ALLOCATE)
@ContainerRule(method = "example.Box.put(Ljava/lang/Object;)V",
        operation = ContainerRule.Operation.WRITE, parameter = 0)
@ContainerRule(method = "example.Box.get(I)Ljava/lang/Object;",
        operation = ContainerRule.Operation.READ)
@ContainerRule(method = "example.Box.view()Ljava/util/List;",
        operation = ContainerRule.Operation.VIEW, view = ContainerRule.View.LIST)
@Mixin(targets = "example.Subject", remap = false)
public class SubjectRulesMixin {
    // 与迁移声明绑定的 TypeRule 辅助方法
}
```

容器实现应接受迁移后的元素引用表示，保留对象身份、异常和访问顺序，并且只产生契约声明的存储效果。结构检查通过后，转换语义仍以容器方法遵守这些契约为前提。

## 注解组合与发现

规则和覆写位于同一个 Mixin 时，可省略唯一可推导的 `overwrite`。容器契约也可以放在这个 Mixin 类上。

```text
Mixin 配置
    └── SubjectMixin
          ├── @TypedOverwrite method
          ├── @TypeRule helper methods
          └── @ContainerRule class annotations
```

规则放在独立的同目标 Mixin 时，在 `overwrite` 中明确绑定替换实现。两个 Mixin 都通过普通配置注册。

```text
Mixin config
    ├── SubjectMixin
    │     └── @TypedOverwrite method
    └── SubjectRulesMixin
          ├── @TypeRule helper methods with explicit overwrite binding
          └── @ContainerRule class annotations
```

规则 Mixin 通过普通 Mixin 配置注册。MixinTA 根据最终生效的 Mixin 目标和 `TypeRule.overwrite` 绑定解析规则。跨类声明使用完整替换实现键，引用类型描述符中的包名使用 `/`，例如 `Lexample/BlockPos;`。
