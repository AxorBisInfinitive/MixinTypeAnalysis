package love.crysh.mixinta.model;

import org.objectweb.asm.Type;

import java.util.List;
import java.util.Objects;

/** 对一个泛型签名元素位置的表示改写要求。 */
public record SignatureRewrite(SignaturePosition position, Type originalType, Type targetType,
        List<MigrationEvidence> contributors, List<MethodKey> implementationMethods) {
    public SignatureRewrite {
        Objects.requireNonNull(position);
        Objects.requireNonNull(originalType);
        Objects.requireNonNull(targetType);
        contributors = MigrationEvidence.merge(List.of(contributors));
        implementationMethods = implementationMethods.stream().filter(Objects::nonNull).distinct()
                .sorted(java.util.Comparator.comparing(MethodKey::toString)).toList();
    }

    public SignatureRewrite(SignaturePosition position, Type originalType, Type targetType,
            List<MigrationEvidence> contributors) {
        this(position, originalType, targetType, contributors, List.of());
    }

    public SignatureRewrite(SignaturePosition position, Type originalType, Type targetType,
            MigrationEvidence contributor) {
        this(position, originalType, targetType, contributor == null ? List.of() : List.of(contributor), List.of());
    }

    public SignatureRewrite(SignaturePosition position, Type originalType, Type targetType,
            MigrationEvidence contributor, MethodKey implementationMethod) {
        this(position, originalType, targetType, contributor == null ? List.of() : List.of(contributor),
                implementationMethod == null ? List.of() : List.of(implementationMethod));
    }

    public SignatureRewrite withContributors(List<MigrationEvidence> values) {
        return new SignatureRewrite(position, originalType, targetType, values, implementationMethods);
    }
}
