package love.crysh.mixinta.analysis.plan;

import love.crysh.mixinta.model.InstructionLocation;
import love.crysh.mixinta.model.MigrationEvidence;
import love.crysh.mixinta.model.SignaturePosition;
import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.model.SignatureRewrite;

import java.util.List;

/** 合并失败的计划位置和全部贡献声明。 */
public record PlanConflict(InstructionLocation location, String code, String message, List<MigrationEvidence> contributors,
        SignaturePosition signaturePosition, List<String> candidateTypes, List<MethodKey> implementationMethods,
        List<SignatureRewrite> signatureRequirements) {
    public PlanConflict {
        contributors = MigrationEvidence.merge(List.of(contributors));
        candidateTypes = List.copyOf(candidateTypes);
        implementationMethods = implementationMethods.stream().filter(java.util.Objects::nonNull).distinct()
                .sorted(java.util.Comparator.comparing(MethodKey::toString)).toList();
        signatureRequirements = List.copyOf(signatureRequirements);
    }

    public PlanConflict(InstructionLocation location, String code, String message, List<MigrationEvidence> contributors,
            SignaturePosition signaturePosition, List<String> candidateTypes, List<MethodKey> implementationMethods) {
        this(location, code, message, contributors, signaturePosition, candidateTypes, implementationMethods, List.of());
    }

    public PlanConflict(InstructionLocation location, String code, String message, List<MigrationEvidence> contributors,
            SignaturePosition signaturePosition, List<String> candidateTypes) {
        this(location, code, message, contributors, signaturePosition, candidateTypes, List.of());
    }

    public PlanConflict(InstructionLocation location, String message, List<MigrationEvidence> contributors) {
        this(location, "REPRESENTATION_PLAN_CONFLICT", message, contributors, null, List.of(), List.of());
    }

    public PlanConflict(InstructionLocation location, String code, String message, List<MigrationEvidence> contributors) {
        this(location, code, message, contributors, null, List.of(), List.of(), List.of());
    }
}
