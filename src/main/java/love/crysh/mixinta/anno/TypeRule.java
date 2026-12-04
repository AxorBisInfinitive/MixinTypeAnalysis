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
 * 辅助方法可以是 private static，跨类调用经访问验证与必要的桥接后执行。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Repeatable(TypeRule.List.class)
public @interface TypeRule {
    Kind value();

    /** 指向 TypedRewriteParameter 声明，格式为类名.方法名加完整 JVM 描述符。 */
    String migration() default "";

    /** 指向所属 TypedOverwrite 实现方法，格式为类名.方法名加完整 JVM 描述符。 */
    String overwrite() default "";

    /** 匹配冻结的 producer、操作或消费方法，格式为 owner.name 和完整 JVM 描述符。 */
    String method() default "";

    /** ADAPT 可限定到指定的原调用方，格式与 method 相同。 */
    String caller() default "";

    /** ALGORITHM 匹配受支持的 primitive 操作码。 */
    Opcode opcode() default Opcode.NONE;

    Binding binding() default Binding.RECEIVER;

    int parameter() default 0;

    String id() default "";

    int version() default 1;

    enum Kind { SOURCE, ENCODE, READ, ALGORITHM, ADAPT }

    enum Opcode {
        NONE,
        IADD, ISUB, IMUL, IDIV, IREM, IAND, IOR, IXOR, ISHL, ISHR, IUSHR,
        LADD, LSUB, LMUL, LDIV, LREM, LAND, LOR, LXOR, LSHL, LSHR, LUSHR
    }

    enum Binding { RECEIVER, ARGUMENT, RETURN }

    /** 同一个辅助方法可通过多条规则绑定多个覆写声明。 */
    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.RUNTIME)
    @interface List {
        TypeRule[] value();
    }
}
