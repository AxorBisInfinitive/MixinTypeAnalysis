package love.crysh.exp.fabric.testmod.mixin;

import love.crysh.exp.Main;
import love.crysh.exp.Main.BlockPos;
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

    @TypeRule(value = TypeRule.Kind.ALGORITHM,
            migration = "love.crysh.exp.fabric.testmod.mixin.MainMixin.display(Ljava/lang/String;Llove/crysh/exp/fabric/testmod/mixin/MainMixin$WidePos;Llove/crysh/exp/fabric/testmod/mixin/MainMixin$WidePos;DI)V",
            method = "love.crysh.exp.Main.add(Llove/crysh/exp/Main$BlockPos;Llove/crysh/exp/Main$BlockPos;)Llove/crysh/exp/Main$BlockPos;")
    private static WidePos add(WidePos left, WidePos right) {
        return new WidePos(left.x + right.x, left.y + right.y, left.z + right.z);
    }

    @TypeRule(value = TypeRule.Kind.ALGORITHM,
            migration = "love.crysh.exp.fabric.testmod.mixin.MainMixin.display(Ljava/lang/String;Llove/crysh/exp/fabric/testmod/mixin/MainMixin$WidePos;Llove/crysh/exp/fabric/testmod/mixin/MainMixin$WidePos;DI)V",
            method = "love.crysh.exp.Main.scale(Llove/crysh/exp/Main$BlockPos;D)Llove/crysh/exp/Main$BlockPos;")
    private static WidePos scale(WidePos position, double weight) {
        return new WidePos(Math.round(position.x * weight),
                Math.round(position.y * weight), Math.round(position.z * weight));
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

        @Override
        public String toString() {
            return "WidePos[x=" + x + ", y=" + y + ", z=" + z + "]";
        }
    }
}
