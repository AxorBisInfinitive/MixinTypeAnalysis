package love.crysh.mixinta.analysis.declaration;

import love.crysh.mixinta.analysis.container.ContainerContract;
import love.crysh.mixinta.model.MethodKey;

import org.objectweb.asm.Type;

import java.util.List;

public record RepresentationMigration(String id, MethodKey target, int parameter, Type representation,
        String rulesOwner, List<RepresentationRule> rules, List<ContainerContract> containers,
        String originalSignature, String implementationSignature, MethodKey implementationMethod) {
    public RepresentationMigration {
        rules = List.copyOf(rules);
        containers = List.copyOf(containers);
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
        return parameter < 0;
    }

}
