package love.crysh.mixinta.anno;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明原方法及其替换实现。method 使用原方法名和完整 JVM 描述符。
 * 数值 primitive 返回类型可变化，并在支持的路径传播新类型。
 * 数值参数按 Java 显式 primitive cast 转换。
 * 参数、返回值和容器元素的表示迁移由原始与实现签名的差异推导。
 * 表示规则通过 TypeRule 绑定到本方法。
 * 最终目标方法保留本注解，用于查看原始迁移声明。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface TypedOverwrite {
    String method() default "";

    String[] aliases() default {};

    boolean remap() default true;

    String constraints() default "";
}
