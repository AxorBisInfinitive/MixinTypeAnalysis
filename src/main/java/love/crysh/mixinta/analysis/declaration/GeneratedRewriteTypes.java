package love.crysh.mixinta.analysis.declaration;

import love.crysh.mixinta.model.MethodKey;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.SimpleRemapper;

import java.util.Map;
import java.util.stream.Collectors;

/** 将源码中的 Mixin 嵌套类型绑定到各目标实际登记的生成类。 */
public final class GeneratedRewriteTypes {
    private final Map<String, SimpleRemapper> byTarget;

    public GeneratedRewriteTypes(Map<String, Map<String, String>> namesByTarget) {
        byTarget = namesByTarget.entrySet().stream().collect(Collectors.toUnmodifiableMap(
                Map.Entry::getKey, entry -> new SimpleRemapper(Map.copyOf(entry.getValue()))));
    }

    public ParameterRewriteBinding bind(ParameterRewriteBinding binding) {
        return new ParameterRewriteBinding(binding.declaration(), binding.original(),
                method(binding.implementation(), binding.original().owner()), binding.access(), binding.remap(),
                binding.rules().stream().map(rule -> new AlgorithmRule(rule.id(), rule.version(), rule.operation(),
                        method(rule.helperDeclaration(), rule.mergedOwner()), rule.migrationDeclaration(), rule.mergedOwner())).toList(),
                binding.representationRules().stream().map(this::rule).toList(),
                binding.recursion(), binding.recursiveOrigins(), binding.containers(), binding.recursiveEvidence());
    }

    public Migration bind(Migration migration) {
        String target = migration.original().owner();
        return new Migration(migration.original(), method(migration.implementation(), target), migration.access(),
                migration.representations().stream().map(position -> representation(position, target)).toList(),
                migration.referenceRules().stream().map(rule -> new ReferenceRuleReader.Rule(rule.id(), rule.version(),
                        rule.kind(), rule.operation(), rule.caller(), rule.binding(), rule.parameter(),
                        method(rule.helper(), rule.host()), rule.host())).toList());
    }

    private RepresentationMigration representation(RepresentationMigration position, String target) {
        SimpleRemapper remapper = byTarget.get(target);
        return new RepresentationMigration(position.id(), position.target(), position.parameter(),
                remapper == null ? position.representation() : Type.getType(remapper.mapDesc(position.representation().getDescriptor())),
                position.rulesOwner(), position.rules().stream().map(this::rule).toList(), position.containers(),
                position.originalSignature(),
                remapper == null ? position.implementationSignature() : remapper.mapSignature(position.implementationSignature(), false),
                method(position.implementationMethod(), target), position.kind(), position.originalType());
    }

    private RepresentationRule rule(RepresentationRule rule) {
        return new RepresentationRule(rule.id(), rule.version(), rule.kind(), rule.source(),
                method(rule.helper(), rule.mergedOwner()), rule.binding(), rule.parameter(), rule.mergedOwner());
    }

    private MethodKey method(MethodKey key, String target) {
        if (key == null || target == null) return key;
        SimpleRemapper remapper = byTarget.get(target);
        return remapper == null ? key : new MethodKey(key.owner(), key.name(), remapper.mapMethodDesc(key.descriptor()));
    }
}
