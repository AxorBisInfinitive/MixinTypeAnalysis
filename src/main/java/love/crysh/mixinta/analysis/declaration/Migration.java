package love.crysh.mixinta.analysis.declaration;

import love.crysh.mixinta.model.MethodKey;

import java.util.List;

public record Migration(MethodKey original, MethodKey implementation, int access, List<RepresentationMigration> representations,
        List<ReferenceRuleReader.Rule> referenceRules) {
    public Migration(MethodKey original, MethodKey implementation, int access, List<RepresentationMigration> representations) {
        this(original, implementation, access, representations, List.of());
    }

    public Migration {
        representations = List.copyOf(representations);
        referenceRules = List.copyOf(referenceRules);
    }
}
