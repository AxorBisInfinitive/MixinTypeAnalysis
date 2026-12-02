package love.crysh.exp.fabric.testmod.mixin;

import org.spongepowered.asm.mixin.Mixin;

import love.crysh.exp.Main;
import love.crysh.exp.Main.BlockPos;
import love.crysh.mixinta.anno.TypedRewriteParameter;
import love.crysh.mixinta.anno.TypedOverwrite;
import love.crysh.mixinta.anno.TypeRule;

@Mixin(value = Main.class, remap = false)
public class MainMixin {

    @TypedRewriteParameter(method = "add(JJ)J", remap = false)
    private static BlockPos add(BlockPos a, BlockPos b) {
        return null;
    }

    @TypeRule(value = TypeRule.Kind.ALGORITHM,
            method = "love.crysh.exp.Main.legacyAdd(JJ)J")
    private static BlockPos addPositions(BlockPos a, BlockPos b) {
        return new BlockPos(
                a.x() + b.x(),
                a.y() + b.y(),
                a.z() + b.z());
    }

    @TypedOverwrite(method = "format(J)Ljava/lang/String;")
    private static String format(BlockPos value) {
        return value.toString();
    }

    @TypeRule(value = TypeRule.Kind.SOURCE, method = "love.crysh.exp.Main$BlockPos.asLong()J")
    private static BlockPos keep(BlockPos value) {
        return value;
    }
}
