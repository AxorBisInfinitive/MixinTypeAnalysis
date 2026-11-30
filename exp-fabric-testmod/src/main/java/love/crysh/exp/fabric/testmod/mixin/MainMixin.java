package love.crysh.exp.fabric.testmod.mixin;

import java.util.Objects;

import org.spongepowered.asm.mixin.Mixin;

import love.crysh.exp.Main;
import love.crysh.exp.Main.BlockPos;
import love.crysh.mixinta.anno.ParameterMigration;
import love.crysh.mixinta.anno.ReturnMigration;
import love.crysh.mixinta.anno.TypedOverwrite;
import love.crysh.mixinta.anno.TypeRule;

@Mixin(value = Main.class, remap = false)
public class MainMixin {

    @TypedOverwrite(
            method = "add(JJ)J",
            parameters = {
                    @ParameterMigration(parameter = 0, rules = MainMixin.class),
                    @ParameterMigration(parameter = 1, rules = MainMixin.class)
            },
            returns = @ReturnMigration(rules = MainMixin.class)
    )
    private static BlockPos add(BlockPos a, BlockPos b) {
        return new BlockPos(
                a.x() + b.x(),
                a.y() + b.y(),
                a.z() + b.z()
        );
    }

    @TypedOverwrite(
            method = "format(J)Ljava/lang/String;",
            parameters = @ParameterMigration(parameter = 0, rules = MainMixin.class)
    )
    private static String format(BlockPos value) {
        return value.toString();
    }

    @TypeRule(value = TypeRule.Kind.SOURCE, method = "love.crysh.exp.Main$BlockPos.asLong()J")
    private static BlockPos keep(BlockPos value) {
        return value;
    }

    @TypeRule(TypeRule.Kind.READ)
    private static BlockPos read(BlockPos value) {
        return Objects.requireNonNull(value);
    }
}
