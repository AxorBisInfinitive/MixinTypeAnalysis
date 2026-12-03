package love.crysh.mixinta.analysis.declaration;

import love.crysh.mixinta.model.MethodKey;

/** A static invocation rewrite selected by one bound typed algorithm helper. */
public record AlgorithmRule(String id, int version, MethodKey operation, MethodKey helperDeclaration,
        String migrationDeclaration, String mergedOwner) {
    public AlgorithmRule(String id, int version, MethodKey operation, MethodKey helperDeclaration,
            String migrationDeclaration) {
        this(id, version, operation, helperDeclaration, migrationDeclaration, null);
    }
}
