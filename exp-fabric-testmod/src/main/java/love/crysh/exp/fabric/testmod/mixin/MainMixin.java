package love.crysh.exp.fabric.testmod.mixin;

import java.util.Objects;

import org.spongepowered.asm.mixin.Mixin;

import love.crysh.exp.Main;
import love.crysh.mixinta.anno.TypedOverwrite;

@Mixin(value = Main.class, remap = false)
public class MainMixin {

    @TypedOverwrite(method = "method1(II)I")
    public static long method1(long a, long b) {
        return a + b;
    }
}
