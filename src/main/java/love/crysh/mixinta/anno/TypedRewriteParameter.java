package love.crysh.mixinta.anno;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明目标方法参数及返回值的表示改写。MixinTA 保留目标控制流，结合 TypeRule 迁移方法体，声明方法体提供迁移后的签名。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface TypedRewriteParameter {
    /** 原目标方法名和完整 JVM 描述符。 */
    String method();

    boolean remap() default true;
}
