package love.crysh.mixinta.anno;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明对目标方法参数的表示改写。目标方法体由 MixinTA 从目标字节码迁移，声明方法体仅用于提供迁移后的方法签名。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface TypedRewriteParameter {
    /** 原目标方法名和完整 JVM 描述符。 */
    String method();

    boolean remap() default true;
}
