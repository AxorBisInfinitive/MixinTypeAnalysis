package love.crysh.mixinta.analysis.declaration;

import love.crysh.mixinta.analysis.container.ContainerContract;
import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.model.MigrationKind;

import org.objectweb.asm.Type;

import java.util.List;

public record RepresentationMigration(String id, MethodKey target, int parameter, Type representation,
        String rulesOwner, List<RepresentationRule> rules, List<ContainerContract> containers,
        String originalSignature, String implementationSignature, MethodKey implementationMethod,
        MigrationKind kind, Type originalType) {
    public RepresentationMigration {
        rules = List.copyOf(rules);
        containers = List.copyOf(containers);
    }

    public RepresentationMigration(String id, MethodKey target, int parameter, Type representation,
            String rulesOwner, List<RepresentationRule> rules, List<ContainerContract> containers,
            String originalSignature, String implementationSignature, MethodKey implementationMethod) {
        this(id, target, parameter, representation, rulesOwner, rules, containers, originalSignature,
                implementationSignature, implementationMethod,
                parameter >= 0 ? MigrationKind.PARAMETER : Type.getReturnType(target.descriptor()).equals(Type.LONG_TYPE)
                        ? MigrationKind.RETURN_VALUE : MigrationKind.RETURN_CONTAINER_ELEMENT,
                Type.LONG_TYPE);
    }

    public RepresentationMigration(String id, MethodKey target, int parameter, Type representation,
            String rulesOwner, List<RepresentationRule> rules, List<ContainerContract> containers) {
        this(id, target, parameter, representation, rulesOwner, rules, containers, null, null, null);
    }

    public RepresentationMigration(String id, MethodKey target, int parameter, Type representation,
            String rulesOwner, List<RepresentationRule> rules, List<ContainerContract> containers,
            String originalSignature, String implementationSignature) {
        this(id, target, parameter, representation, rulesOwner, rules, containers,
                originalSignature, implementationSignature, null);
    }

    public boolean returnContainer() {
        return kind == MigrationKind.RETURN_CONTAINER_ELEMENT;
    }

    public boolean returnValue() { return kind == MigrationKind.RETURN_VALUE; }

    public boolean parameterMigration() { return kind == MigrationKind.PARAMETER; }

}
