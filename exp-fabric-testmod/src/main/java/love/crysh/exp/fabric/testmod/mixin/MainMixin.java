package love.crysh.exp.fabric.testmod.mixin;

import love.crysh.exp.Main;
import love.crysh.mixinta.anno.TypeRule;
import love.crysh.mixinta.anno.TypedRewriteParameter;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(value = Main.class, remap = false)
public class MainMixin {
    @TypedRewriteParameter(method = "display(Ljava/lang/String;Llove/crysh/exp/Main$BlockPos;Llove/crysh/exp/Main$BlockPos;DI)V",
            remap = false, recursion = true)
    private static void display(String label, WidePos start, WidePos step, double weight, int count) {
    }

    @TypeRule(value = TypeRule.Kind.SOURCE, migration = "love.crysh.exp.fabric.testmod.mixin.MainMixin.display(Ljava/lang/String;Llove/crysh/exp/fabric/testmod/mixin/MainMixin$WidePos;Llove/crysh/exp/fabric/testmod/mixin/MainMixin$WidePos;DI)V",
            method = "love.crysh.exp.Main$Inputs.start()Llove/crysh/exp/Main$BlockPos;")
    private static WidePos createStart(Main.Inputs inputs) {
        return new WidePos(inputs.startX, inputs.startY, inputs.startZ);
    }

    @TypeRule(value = TypeRule.Kind.SOURCE, migration = "love.crysh.exp.fabric.testmod.mixin.MainMixin.display(Ljava/lang/String;Llove/crysh/exp/fabric/testmod/mixin/MainMixin$WidePos;Llove/crysh/exp/fabric/testmod/mixin/MainMixin$WidePos;DI)V",
            method = "love.crysh.exp.Main$Inputs.step()Llove/crysh/exp/Main$BlockPos;")
    private static WidePos createStep(Main.Inputs inputs) {
        return new WidePos(inputs.stepX, inputs.stepY, inputs.stepZ);
    }

    public static final class WidePos {
        private final long x;
        private final long y;
        private final long z;

        private WidePos(long x, long y, long z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }

        public WidePos add(WidePos other) {
            return new WidePos(x + other.x, y + other.y, z + other.z);
        }

        public WidePos scale(double weight) {
            return new WidePos(Math.round(x * weight), Math.round(y * weight), Math.round(z * weight));
        }

        @Override
        public String toString() {
            return "WidePos[x=" + x + ", y=" + y + ", z=" + z + "]";
        }
    }
}
