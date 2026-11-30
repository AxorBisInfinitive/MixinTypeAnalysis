package love.crysh.exp.fabric.testmod.mixin;

import java.util.Objects;

import org.spongepowered.asm.mixin.Mixin;

import love.crysh.exp.Main;
import love.crysh.exp.Main.BlockPos;
import love.crysh.mixinta.anno.TypedOverwrite;
import love.crysh.mixinta.anno.TypeRule;

@Mixin(value = Main.class, remap = false)
public class MainMixin {

    @TypedOverwrite(
            method = "add(JJ)J"
    )
    private static BlockPos add(BlockPos a, BlockPos b) {
        return new BlockPos(
                a.x() + b.x(),
                a.y() + b.y(),
                a.z() + b.z()
        );
    }

    @TypedOverwrite(
            method = "format(J)Ljava/lang/String;"
    )
    private static String format(BlockPos value) {
        return value.toString();
    }

    @TypeRule(value = TypeRule.Kind.SOURCE,
            overwrite = "love.crysh.exp.fabric.testmod.mixin.MainMixin.add(Llove/crysh/exp/Main$BlockPos;Llove/crysh/exp/Main$BlockPos;)Llove/crysh/exp/Main$BlockPos;",
            method = "love.crysh.exp.Main$BlockPos.asLong()J")
    private static BlockPos keep(BlockPos value) {
        return value;
    }

    @TypeRule(value = TypeRule.Kind.READ,
            overwrite = "love.crysh.exp.fabric.testmod.mixin.MainMixin.add(Llove/crysh/exp/Main$BlockPos;Llove/crysh/exp/Main$BlockPos;)Llove/crysh/exp/Main$BlockPos;")
    @TypeRule(value = TypeRule.Kind.READ,
            overwrite = "love.crysh.exp.fabric.testmod.mixin.MainMixin.format(Llove/crysh/exp/Main$BlockPos;)Ljava/lang/String;")
    private static BlockPos read(BlockPos value) {
        return Objects.requireNonNull(value);
    }
}
