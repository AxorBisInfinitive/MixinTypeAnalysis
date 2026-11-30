package love.crysh.mixinta.analysis.representation;

import love.crysh.mixinta.anno.TypeRule;
import love.crysh.mixinta.model.InstructionLocation;
import love.crysh.mixinta.model.UsePosition;

record RuleUse(InstructionLocation location, TypeRule.Kind kind, UsePosition position) {
    RuleUse(InstructionLocation location, TypeRule.Kind kind, int parameter) {
        this(location, kind, new UsePosition(parameter >= 0 ? UsePosition.Kind.ARGUMENT : UsePosition.Kind.OTHER, parameter));
    }

    int parameter() { return position.kind() == UsePosition.Kind.ARGUMENT ? position.index() : -1; }
}
