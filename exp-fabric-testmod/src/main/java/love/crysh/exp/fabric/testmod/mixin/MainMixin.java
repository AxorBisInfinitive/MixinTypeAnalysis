package love.crysh.exp.fabric.testmod.mixin;

import love.crysh.exp.Main;
import love.crysh.exp.Main.BlockPos;
import love.crysh.mixinta.anno.TypeRule;
import love.crysh.mixinta.anno.TypedRewriteParameter;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;

import java.util.Objects;

@Mixin(value = Main.class, remap = false)
public class MainMixin {
    @TypedRewriteParameter(method = "display(Ljava/lang/String;JJII)V", remap = false, recursion = true)
    private static void display(String label, BlockPos start, BlockPos step, double weight, int count) {
    }

    @TypeRule(value = TypeRule.Kind.SOURCE, method = "love.crysh.exp.Main$BlockPos.asLong()J")
    private static BlockPos keep(BlockPos position) {
        return position;
    }

    @TypeRule(TypeRule.Kind.READ)
    private static BlockPos read(BlockPos position) {
        return Objects.requireNonNull(position);
    }

    @TypeRule(value = TypeRule.Kind.ALGORITHM, method = "love.crysh.exp.Main$PackedMath.add(JJ)J")
    private static BlockPos add(BlockPos left, BlockPos right) {
        return new BlockPos(left.x() + right.x(), left.y() + right.y(), left.z() + right.z());
    }

    @TypeRule(value = TypeRule.Kind.ALGORITHM, method = "love.crysh.exp.Main$PackedMath.scale(JI)J")
    private static BlockPos scale(BlockPos position, double weight) {
        return new BlockPos((int) Math.round(position.x() * weight),
                (int) Math.round(position.y() * weight), (int) Math.round(position.z() * weight));
    }

    @TypeRule(value = TypeRule.Kind.ALGORITHM, method = "love.crysh.exp.Main.printPacked(IJ)V")
    private static void printPosition(int index, BlockPos position) {
        LoggerFactory.getLogger("Exp").info("  [{}] {}, packed=0x{}", index,
                position, Long.toHexString(position.asLong()));
    }
}
