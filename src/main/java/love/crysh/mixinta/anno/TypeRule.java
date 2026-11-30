package love.crysh.mixinta.anno;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Target;

/**
 * SOURCE 辅助方法以绑定值为参数，返回新表示，并承担替换原调用的行为契约。
 * ENCODE 将新表示转换为 long，作者须保证其纯度及与原编码的对应关系。
 * READ 接收并返回新表示，承担原拆箱的空值检查及相关异常契约。辅助方法可以是 private static，Mixin 合并后由目标类内部调用。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Repeatable(TypeRule.List.class)
public @interface TypeRule {
    Kind value();

    /** 指向带有 TypedOverwrite 的源码方法，格式为类名.方法名加完整 JVM 描述符。省略时仅在同一 Mixin 类内可唯一绑定时推导。 */
    String overwrite() default "";

    /** SOURCE 匹配 owner.name 和完整 JVM 描述符，owner 使用内部类名。 */
    String method() default "";

    Binding binding() default Binding.RECEIVER;

    int parameter() default 0;

    String id() default "";

    int version() default 1;

    enum Kind { SOURCE, ENCODE, READ }

    enum Binding { RECEIVER, ARGUMENT }

    /** 同一个辅助方法可通过多条规则绑定多个覆写声明。 */
    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.RUNTIME)
    @interface List {
        TypeRule[] value();
    }
}
