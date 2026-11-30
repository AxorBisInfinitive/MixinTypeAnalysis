package love.crysh.mixinta.anno;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** 声明普通返回值或返回容器元素的表示迁移规则。 */
@Target({})
@Retention(RetentionPolicy.RUNTIME)
public @interface ReturnMigration {
    Class<?> rules();

    /** 同一身份关联批次中兼容的表示迁移，默认身份由目标返回方法生成。 */
    String id() default "";
}
