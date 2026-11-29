package love.crysh.mixinta.diagnostic;

import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.model.SignaturePosition;
import love.crysh.mixinta.model.SignatureRewrite;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** 泛型签名诊断中的声明身份、签名位置及完整改写要求。 */
public record SignatureDiagnosticContext(List<MethodKey> targetMethods, List<MethodKey> implementationMethods,
        List<SignatureRewrite> requirements, SignaturePosition unresolvedPosition, String originalType,
        String targetType, List<String> candidateTypes, SignatureSource signatureSource, int storageChannel) {
    public SignatureDiagnosticContext {
        targetMethods = targetMethods.stream().filter(Objects::nonNull).distinct()
                .sorted(Comparator.comparing(MethodKey::toString)).toList();
        implementationMethods = implementationMethods.stream().filter(Objects::nonNull).distinct()
                .sorted(Comparator.comparing(MethodKey::toString)).toList();
        requirements = requirements.stream().distinct()
                .sorted(Comparator.comparing((SignatureRewrite value) -> value.position().toString())
                        .thenComparing(value -> value.originalType().getDescriptor())
                        .thenComparing(value -> value.targetType().getDescriptor())).toList();
        originalType = originalType == null ? "" : originalType;
        targetType = targetType == null ? "" : targetType;
        candidateTypes = candidateTypes.stream().distinct().sorted().toList();
        signatureSource = signatureSource == null ? SignatureSource.UNKNOWN : signatureSource;
    }

    public SignatureDiagnosticContext(MethodKey implementationMethod, SignaturePosition position,
            String originalType, String targetType, List<String> candidateTypes, String signatureSource,
            int storageChannel) {
        this(List.of(), implementationMethod == null ? List.of() : List.of(implementationMethod), List.of(), position,
                originalType, targetType, candidateTypes, SignatureSource.fromLabel(signatureSource), storageChannel);
    }

    public SignaturePosition position() {
        return requirements.isEmpty() ? unresolvedPosition : requirements.getFirst().position();
    }

    public enum SignatureSource {
        ORIGINAL_TARGET("original target"),
        FROZEN_MIXIN_IMPLEMENTATION("frozen Mixin implementation"),
        MERGED_PLAN("merged plan"),
        UNKNOWN("unknown");

        private final String label;

        SignatureSource(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }

        static SignatureSource fromLabel(String label) {
            if (label == null || label.isBlank()) return UNKNOWN;
            for (SignatureSource source : values()) {
                if (source.label.equalsIgnoreCase(label)) return source;
            }
            return UNKNOWN;
        }
    }
}
