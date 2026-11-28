package love.crysh.exp.fabric.testmod.mixin;

import java.util.Objects;

import org.spongepowered.asm.mixin.Mixin;

import love.crysh.exp.Main.BlockPos;
import love.crysh.exp.Util;
import love.crysh.mixinta.anno.ParameterMigration;
import love.crysh.mixinta.anno.TypeRule;
import love.crysh.mixinta.anno.TypedOverwrite;

@Mixin(value = Util.class, remap = false)
public class UtilMixin {

    @TypedOverwrite(
            method = "lookup(J)I",
            parameters = @ParameterMigration(parameter = 0, rules = UtilMixin.class))
    public static int lookup(BlockPos value) {
        long packed = value.packed();
        return (int) (packed ^ (packed >>> 32));
    }

    @TypedOverwrite(
            method = "combine(JJ)J",
            parameters = {
                    @ParameterMigration(parameter = 0, rules = UtilMixin.class),
                    @ParameterMigration(parameter = 1, rules = UtilMixin.class)
            })
    public static long combine(BlockPos first, BlockPos second) {
        return Long.rotateLeft(first.packed(), 17) ^ Long.rotateRight(second.packed(), 9);
    }

    @TypeRule(
            value = TypeRule.Kind.SOURCE,
            method = "love/crysh/exp/Main$BlockPos.asLong()J")
    private static BlockPos keep(BlockPos value) {
        return value;
    }

    @TypeRule(TypeRule.Kind.READ)
    private static BlockPos read(BlockPos value) {
        return Objects.requireNonNull(value);
    }

    @TypeRule(TypeRule.Kind.ENCODE)
    private static long encode(BlockPos value) {
        return value.packed();
    }
}
