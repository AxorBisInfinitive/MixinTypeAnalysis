package love.crysh.exp.fabric.testmod.mixin;

import love.crysh.exp.Main;
import love.crysh.mixinta.anno.TypedRewriteParameter;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(value = Main.class, remap = false)
public class MainMixin {
    @TypedRewriteParameter(method = "display(II)V", remap = false)
    private static void display(double value, int count) {
    }

    @TypedRewriteParameter(method = "accumulate(II)I", remap = false)
    private static double accumulate(double value, int count) {
        return 0.0d;
    }
}
