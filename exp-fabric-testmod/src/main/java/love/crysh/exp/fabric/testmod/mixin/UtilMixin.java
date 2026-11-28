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

    @TypedOverwrite(method = "lookup(J)I", parameters = @ParameterMigration(parameter = 0, rules = UtilMixin.class))
    public static int lookup(BlockPos value) {
        return (int) (value.packed() ^ (value.packed() >>> 32));
    }

    @TypeRule(value = TypeRule.Kind.SOURCE, method = "love/crysh/exp/Main$BlockPos.asLong()J")
    private static BlockPos keep(BlockPos value) {
        return value;
    }

    @TypeRule(TypeRule.Kind.READ)
    private static BlockPos read(BlockPos value) {
        return Objects.requireNonNull(value);
    }
}
