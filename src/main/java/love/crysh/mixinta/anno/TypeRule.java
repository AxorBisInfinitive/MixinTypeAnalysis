package love.crysh.mixinta.anno;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Target;

/**
 * SOURCE 辅助方法以绑定值为参数，返回新表示，并承担替换原调用的行为契约。
 * ENCODE 将新表示转换为 long，作者须保证其纯度及与原编码的对应关系。
 * READ 接收并返回新表示，承担原拆箱的空值检查及相关异常契约。
 * ALGORITHM 辅助方法实现 TypedRewriteParameter 的 typed 操作替换。
 * 辅助方法可以是 private static，Mixin 合并后由目标类内部调用。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Repeatable(TypeRule.List.class)
public @interface TypeRule {
    Kind value();

    /** ALGORITHM 规则指向 TypedRewriteParameter 声明，格式为类名.方法名加完整 JVM 描述符。 */
    String migration() default "";

    /** SOURCE、READ、ENCODE 规则指向所属 TypedOverwrite 实现方法，格式为类名.方法名加完整 JVM 描述符。 */
    String overwrite() default "";

    /** SOURCE 匹配 source 方法，ALGORITHM 匹配静态调用，格式为 owner.name 和完整 JVM 描述符。 */
    String method() default "";

    /** ALGORITHM 匹配受支持的 primitive 操作码。 */
    Opcode opcode() default Opcode.NONE;

    Binding binding() default Binding.RECEIVER;

    int parameter() default 0;

    String id() default "";

    int version() default 1;

    enum Kind { SOURCE, ENCODE, READ, ALGORITHM }

    enum Opcode {
        NONE,
        IADD, ISUB, IMUL, IDIV, IREM, IAND, IOR, IXOR, ISHL, ISHR, IUSHR,
        LADD, LSUB, LMUL, LDIV, LREM, LAND, LOR, LXOR, LSHL, LSHR, LUSHR
    }

    enum Binding { RECEIVER, ARGUMENT }

    /** 同一个辅助方法可通过多条规则绑定多个覆写声明。 */
    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.RUNTIME)
    @interface List {
        TypeRule[] value();
    }
}
