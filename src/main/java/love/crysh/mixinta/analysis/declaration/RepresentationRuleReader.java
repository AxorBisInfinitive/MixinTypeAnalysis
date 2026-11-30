package love.crysh.mixinta.analysis.declaration;

import love.crysh.mixinta.analysis.container.ContainerContract;
import love.crysh.mixinta.anno.TypeRule;
import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.diagnostic.MigrationRequirement;
import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.model.MigrationKind;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

public final class RepresentationRuleReader {
    static final String RULE = "Llove/crysh/mixinta/anno/TypeRule;";

    private RepresentationRuleReader() {
    }

    /** 规则合并到目标前保存声明位置生成的 id，使独立规则 Mixin 可以自动发现。 */
    public static void assignRuleIds(ClassNode owner) {
        for (MethodNode method : owner.methods) {
            AnnotationNode rule = ClassFiles.annotation(method.visibleAnnotations, RULE);
            if (rule != null && ((String) ClassFiles.value(rule, "id", "")).isEmpty()) {
                set(rule, "id", new MethodKey(owner.name, method.name, method.desc).toString());
            }
        }
    }

    public static Set<String> requiredClasses(Map<String, byte[]> mixins) {
        Set<String> names = new TreeSet<>();
        for (byte[] bytes : mixins.values()) {
            for (MethodNode method : ClassFiles.read(bytes).methods) {
                AnnotationNode annotation = ClassFiles.annotation(method.visibleAnnotations, MixinAnnotations.TYPED_OVERWRITE);
                for (AnnotationNode parameter : parameters(annotation)) {
                    Object value = ClassFiles.value(parameter, "rules", null);
                    if (value instanceof Type type && type.getSort() == Type.OBJECT) {
                        names.add(type.getInternalName());
                    }
                }
                for (AnnotationNode returned : returns(annotation)) {
                    Object value = ClassFiles.value(returned, "rules", null);
                    if (value instanceof Type type && type.getSort() == Type.OBJECT) {
                        names.add(type.getInternalName());
                    }
                }
            }
        }
        return names;
    }

    public static List<RepresentationMigration> read(AnnotationNode annotation, MethodKey target, MethodNode implementation,
            String mixinOwner,
            Map<String, ClassNode> originals, Map<String, ClassNode> mixins, ClassHierarchy hierarchy,
            List<Diagnostic> diagnostics, Map<String, List<String>> effectiveTargets) {
        List<RepresentationMigration> result = new ArrayList<>();
        Set<Integer> claimed = new HashSet<>();
        Map<String, List<ContainerContract>> containerRules = new java.util.HashMap<>();
        Type[] before = Type.getArgumentTypes(target.descriptor());
        Type[] after = Type.getArgumentTypes(implementation.desc);
        for (AnnotationNode declaration : parameters(annotation)) {
            int parameter = (int) ClassFiles.value(declaration, "parameter", -1);
            try {
                if (parameter < 0 || parameter >= before.length || parameter >= after.length || !claimed.add(parameter)) {
                    throw new IllegalArgumentException("Invalid or duplicate parameter=" + parameter);
                }
                if (!before[parameter].equals(Type.LONG_TYPE) || after[parameter].getSort() != Type.OBJECT) {
                    throw new IllegalArgumentException("Representation migration requires long -> object");
                }
                Type ruleType = (Type) ClassFiles.value(declaration, "rules", null);
                if (ruleType == null || ruleType.getSort() != Type.OBJECT) {
                    throw new IllegalArgumentException("Missing rules class");
                }
                String owner = ruleType.getInternalName();
                ClassNode ruleClass = mixins.get(owner);
                String mergedOwner = null;
                if (ruleClass != null) {
                    AnnotationNode mixin = ClassFiles.annotation(ruleClass.invisibleAnnotations, MixinAnnotations.MIXIN);
                    List<?> targets = (List<?>) ClassFiles.value(mixin, "value", List.of());
                    List<?> strings = (List<?>) ClassFiles.value(mixin, "targets", List.of());
                    boolean matches = effectiveTargets != null
                            ? effectiveTargets.getOrDefault(owner, List.of()).equals(List.of(target.owner()))
                            : targets.size() + strings.size() == 1
                            && (targets.size() == 1 && ((Type) targets.getFirst()).getInternalName().equals(target.owner())
                            || strings.size() == 1 && strings.getFirst().toString().replace('.', '/').equals(target.owner()));
                    if (!matches) {
                        throw new IllegalArgumentException("Rules Mixin must have the same single target " + target.owner());
                    }
                    mergedOwner = target.owner();
                } else {
                    ruleClass = originals.containsKey(owner) ? originals.get(owner) : hierarchy.get(owner);
                    if ((ruleClass.access & Opcodes.ACC_PUBLIC) == 0) {
                        throw new IllegalArgumentException("Rules class must be public " + owner);
                    }
                }
                String id = (String) ClassFiles.value(declaration, "id", "");
                if (id.isEmpty()) {
                    id = target + " parameter=" + parameter;
                }
                Type representation = after[parameter];
                List<RepresentationRule> rules = new ArrayList<>();
                Set<String> ids = new HashSet<>();
                assignRuleIds(ruleClass);
                for (MethodNode helper : ruleClass.methods) {
                    AnnotationNode rule = ClassFiles.annotation(helper.visibleAnnotations, RULE);
                    if (rule == null) {
                        continue;
                    }
                    MethodKey key = new MethodKey(owner, helper.name, helper.desc);
                    String ruleId = (String) ClassFiles.value(rule, "id", "");
                    int version = (int) ClassFiles.value(rule, "version", 1);
                    if (version < 1 || !ids.add(ruleId)) {
                        throw new IllegalArgumentException("Invalid version or duplicate rule id=" + ruleId);
                    }
                    if ((helper.access & Opcodes.ACC_STATIC) == 0
                            || (helper.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
                        throw new IllegalArgumentException("Rule helper must be static and implemented " + key);
                    }
                    TypeRule.Kind kind = TypeRule.Kind.valueOf(enumValue(rule, "value", ""));
                    TypeRule.Binding binding = TypeRule.Binding.valueOf(enumValue(rule, "binding", "RECEIVER"));
                    int boundParameter = (int) ClassFiles.value(rule, "parameter", 0);
                    MethodKey source = null;
                    Type boundType = representation;
                    if (kind == TypeRule.Kind.SOURCE) {
                        source = symbol((String) ClassFiles.value(rule, "method", ""));
                        MethodKey resolved = hierarchy.resolve(source.owner(), source.name(), source.descriptor());
                        if (resolved == null) {
                            throw new IllegalArgumentException("Missing source method " + source);
                        }
                        MethodNode sourceMethod = ClassFiles.findMethod(hierarchy.get(resolved.owner()), resolved.name(), resolved.descriptor());
                        if (!Type.getReturnType(source.descriptor()).equals(Type.LONG_TYPE)) {
                            throw new IllegalArgumentException("Source must return long " + source);
                        }
                        if (binding == TypeRule.Binding.RECEIVER) {
                            if ((sourceMethod.access & Opcodes.ACC_STATIC) != 0) {
                                throw new IllegalArgumentException("Static source has no receiver " + source);
                            }
                            boundType = Type.getObjectType(source.owner());
                        } else {
                            Type[] arguments = Type.getArgumentTypes(source.descriptor());
                            if (boundParameter < 0 || boundParameter >= arguments.length) {
                                throw new IllegalArgumentException("Invalid source parameter " + source);
                            }
                            boundType = arguments[boundParameter];
                        }
                    }
                    Type returned = kind == TypeRule.Kind.ENCODE ? Type.LONG_TYPE : representation;
                    if (!helper.desc.equals(Type.getMethodDescriptor(returned, boundType))) {
                        throw new IllegalArgumentException("Invalid rule helper descriptor " + key);
                    }
                    rules.add(new RepresentationRule(ruleId, version, kind, source, key, binding, boundParameter, mergedOwner));
                }
                rules.sort(java.util.Comparator.comparing(RepresentationRule::id));
                List<ContainerContract> containers = containerRules.get(owner);
                if (containers == null) {
                    containers = ContainerRuleReader.read(ruleClass, hierarchy, target, -1, diagnostics);
                    containerRules.put(owner, containers);
                }
                result.add(new RepresentationMigration(id, target, parameter, representation, owner, rules,
                        containers, null, null, new MethodKey(mixinOwner, implementation.name, implementation.desc),
                        MigrationKind.PARAMETER, before[parameter]));
            } catch (RuntimeException failure) {
                diagnostics.add(new Diagnostic("INVALID_REPRESENTATION_RULE", target, -1, parameter, failure.getMessage()));
            }
        }
        List<AnnotationNode> returnDeclarations = returns(annotation);
        Type originalReturn = Type.getReturnType(target.descriptor());
        Type implementationReturn = Type.getReturnType(implementation.desc);
        boolean returnValue = !originalReturn.equals(implementationReturn);
        if (returnDeclarations.size() > 1) {
            diagnostics.add(new Diagnostic(returnValue ? "INVALID_RETURN_VALUE_MIGRATION" : "INVALID_RETURN_CONTAINER_MIGRATION",
                    target, -1, -1, "At most one return migration is supported"));
            return result;
        }
        for (AnnotationNode declaration : returnDeclarations) {
            MethodKey implementationMethod = new MethodKey(mixinOwner, implementation.name, implementation.desc);
            var position = originalReturn.getSort() == Type.OBJECT
                    ? love.crysh.mixinta.model.SignaturePosition.methodReturn(target, originalReturn.getInternalName(), 0)
                    : null;
            GenericContainerSignatures.Container originalContainer = null;
            GenericContainerSignatures.Container implementationContainer = null;
            try {
                if (returnValue) {
                    if (!originalReturn.equals(Type.LONG_TYPE) || implementationReturn.getSort() != Type.OBJECT) {
                        throw new IllegalArgumentException("Return value representation requires long -> object");
                    }
                    Type ruleType = (Type) ClassFiles.value(declaration, "rules", null);
                    if (ruleType == null || ruleType.getSort() != Type.OBJECT) {
                        throw new IllegalArgumentException("Missing return rules class");
                    }
                    String owner = ruleType.getInternalName();
                    ClassNode ruleClass = mixins.get(owner);
                    String mergedOwner = null;
                    if (ruleClass != null) {
                        if (!ruleTargets(ruleClass, owner, target.owner(), effectiveTargets)) {
                            throw new IllegalArgumentException("Return rules Mixin must have the same single target " + target.owner());
                        }
                        mergedOwner = target.owner();
                    } else {
                        ruleClass = originals.containsKey(owner) ? originals.get(owner) : hierarchy.get(owner);
                        if ((ruleClass.access & Opcodes.ACC_PUBLIC) == 0) {
                            throw new IllegalArgumentException("Return rules class must be public " + owner);
                        }
                    }
                    String id = (String) ClassFiles.value(declaration, "id", "");
                    if (id.isEmpty()) id = target + " return value";
                    List<RepresentationRule> rules = readRules(ruleClass, owner, mergedOwner, target, implementationReturn, hierarchy);
                    ClassNode resolvedRuleClass = ruleClass;
                    List<ContainerContract> contracts = containerRules.computeIfAbsent(owner,
                            ignored -> ContainerRuleReader.read(resolvedRuleClass, hierarchy, target, -1, diagnostics));
                    result.add(new RepresentationMigration(id, target, -1, implementationReturn, owner, rules, contracts,
                            null, GenericContainerSignatures.remapMixinOwner(implementation.signature, mixinOwner, target.owner()),
                            implementationMethod, MigrationKind.RETURN_VALUE, originalReturn));
                    continue;
                }
                if (originalReturn.getSort() != Type.OBJECT
                        || !isSupportedSequence(originalReturn.getInternalName())) {
                    throw new IllegalArgumentException("Return container owner is not a supported sequential container "
                            + originalReturn);
                }
                MethodNode originalMethod = ClassFiles.findMethod(originals.get(target.owner()), target.name(), target.descriptor());
                String originalSignature = originalMethod == null ? null : originalMethod.signature;
                try {
                    originalContainer = GenericContainerSignatures.returnedElement(originalSignature, originalReturn);
                } catch (GenericContainerSignatures.SignatureUnavailableException failure) {
                    throw new GenericContainerSignatures.SignatureUnavailableException(
                            GenericContainerSignatures.SignatureSide.ORIGINAL_TARGET,
                            "Original target method signature unavailable: " + failure.getMessage(), failure);
                }
                String implementationSignature;
                try {
                    implementationSignature = GenericContainerSignatures.remapMixinOwner(
                            implementation.signature, mixinOwner, target.owner());
                    implementationContainer = GenericContainerSignatures.returnedElement(implementationSignature, implementationReturn);
                } catch (GenericContainerSignatures.SignatureUnavailableException failure) {
                    throw new GenericContainerSignatures.SignatureUnavailableException(
                            GenericContainerSignatures.SignatureSide.FROZEN_MIXIN_IMPLEMENTATION,
                            "Frozen Mixin implementation signature unavailable: " + failure.getMessage(), failure);
                }
                if (!originalContainer.owner().equals(implementationContainer.owner())
                        || !originalContainer.element().equals(Type.getObjectType("java/lang/Long"))
                        || implementationContainer.element().getSort() != Type.OBJECT
                        || implementationContainer.element().equals(originalContainer.element())) {
                    throw new IllegalArgumentException("Return container migration requires Queue-like Long -> object signatures");
                }
                if (!isSupportedSequence(originalContainer.owner())) {
                    throw new IllegalArgumentException("Return container owner is not a supported sequential container "
                            + originalContainer.owner());
                }
                Type ruleType = (Type) ClassFiles.value(declaration, "rules", null);
                if (ruleType == null || ruleType.getSort() != Type.OBJECT) {
                    throw new IllegalArgumentException("Missing return rules class");
                }
                String owner = ruleType.getInternalName();
                ClassNode ruleClass = mixins.get(owner);
                String mergedOwner = null;
                if (ruleClass != null) {
                    AnnotationNode mixin = ClassFiles.annotation(ruleClass.invisibleAnnotations, MixinAnnotations.MIXIN);
                    List<?> targets = (List<?>) ClassFiles.value(mixin, "value", List.of());
                    List<?> strings = (List<?>) ClassFiles.value(mixin, "targets", List.of());
                    boolean matches = effectiveTargets != null
                            ? effectiveTargets.getOrDefault(owner, List.of()).equals(List.of(target.owner()))
                            : targets.size() + strings.size() == 1
                            && (targets.size() == 1 && ((Type) targets.getFirst()).getInternalName().equals(target.owner())
                            || strings.size() == 1 && strings.getFirst().toString().replace('.', '/').equals(target.owner()));
                    if (!matches) throw new IllegalArgumentException("Return rules Mixin must have the same single target " + target.owner());
                    mergedOwner = target.owner();
                } else {
                    ruleClass = originals.containsKey(owner) ? originals.get(owner) : hierarchy.get(owner);
                    if ((ruleClass.access & Opcodes.ACC_PUBLIC) == 0) {
                        throw new IllegalArgumentException("Return rules class must be public " + owner);
                    }
                }
                String id = (String) ClassFiles.value(declaration, "id", "");
                if (id.isEmpty()) id = target + " return";
                List<RepresentationRule> rules = readRules(ruleClass, owner, mergedOwner, target,
                        implementationContainer.element(), hierarchy);
                ClassNode resolvedRuleClass = ruleClass;
                List<ContainerContract> contracts = containerRules.computeIfAbsent(owner,
                        ignored -> ContainerRuleReader.read(resolvedRuleClass, hierarchy, target, -1, diagnostics));
                result.add(new RepresentationMigration(id, target, -1, implementationContainer.element(), owner,
                        rules, contracts, originalSignature, implementationSignature,
                        new MethodKey(mixinOwner, implementation.name, implementation.desc),
                        MigrationKind.RETURN_CONTAINER_ELEMENT, Type.LONG_TYPE));
            } catch (GenericContainerSignatures.SignatureUnavailableException failure) {
                var source = failure.side() == GenericContainerSignatures.SignatureSide.ORIGINAL_TARGET
                        ? love.crysh.mixinta.diagnostic.SignatureDiagnosticContext.SignatureSource.ORIGINAL_TARGET
                        : failure.side() == GenericContainerSignatures.SignatureSide.FROZEN_MIXIN_IMPLEMENTATION
                                ? love.crysh.mixinta.diagnostic.SignatureDiagnosticContext.SignatureSource.FROZEN_MIXIN_IMPLEMENTATION
                                : love.crysh.mixinta.diagnostic.SignatureDiagnosticContext.SignatureSource.UNKNOWN;
                diagnostics.add(new Diagnostic("RETURN_CONTAINER_SIGNATURE_UNAVAILABLE", target, -1, -1,
                        failure.getMessage()).withSignatureContext(new love.crysh.mixinta.diagnostic.SignatureDiagnosticContext(
                                List.of(target), List.of(implementationMethod), List.of(), position,
                                "", "", List.of(), source, -1)));
            } catch (RuntimeException failure) {
                if (returnValue) {
                    String id = (String) ClassFiles.value(declaration, "id", "");
                    if (id.isEmpty()) id = target + " return value";
                    diagnostics.add(new Diagnostic("INVALID_RETURN_VALUE_MIGRATION", target, -1, -1, failure.getMessage())
                            .withMigrations(List.of(new MigrationRequirement(id, target, -1,
                                    implementationReturn.getDescriptor(), List.of(), List.of(), MigrationKind.RETURN_VALUE))));
                    continue;
                }
                String originalType = originalContainer == null ? "" : originalContainer.element().getDescriptor();
                String targetType = implementationContainer == null ? "" : implementationContainer.element().getDescriptor();
                List<String> candidates = java.util.stream.Stream.of(originalType, targetType)
                        .filter(value -> !value.isEmpty()).distinct().sorted().toList();
                diagnostics.add(new Diagnostic("INVALID_RETURN_CONTAINER_MIGRATION", target, -1, -1, failure.getMessage())
                        .withSignatureContext(new love.crysh.mixinta.diagnostic.SignatureDiagnosticContext(
                                List.of(target), List.of(implementationMethod), List.of(), position,
                                originalType, targetType, candidates,
                                love.crysh.mixinta.diagnostic.SignatureDiagnosticContext.SignatureSource.UNKNOWN, -1)));
            }
        }
        return result;
    }

    private static boolean ruleTargets(ClassNode ruleClass, String owner, String target,
            Map<String, List<String>> effectiveTargets) {
        if (effectiveTargets != null) return effectiveTargets.getOrDefault(owner, List.of()).equals(List.of(target));
        AnnotationNode mixin = ClassFiles.annotation(ruleClass.invisibleAnnotations, MixinAnnotations.MIXIN);
        List<?> values = (List<?>) ClassFiles.value(mixin, "value", List.of());
        List<?> names = (List<?>) ClassFiles.value(mixin, "targets", List.of());
        return values.size() + names.size() == 1
                && (values.size() == 1 && ((Type) values.getFirst()).getInternalName().equals(target)
                || names.size() == 1 && names.getFirst().toString().replace('.', '/').equals(target));
    }

    private static List<RepresentationRule> readRules(ClassNode ruleClass, String owner, String mergedOwner,
            MethodKey target, Type representation, ClassHierarchy hierarchy) {
        List<RepresentationRule> rules = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        assignRuleIds(ruleClass);
        for (MethodNode helper : ruleClass.methods) {
            AnnotationNode rule = ClassFiles.annotation(helper.visibleAnnotations, RULE);
            if (rule == null) continue;
            MethodKey key = new MethodKey(owner, helper.name, helper.desc);
            String id = (String) ClassFiles.value(rule, "id", "");
            int version = (int) ClassFiles.value(rule, "version", 1);
            if (version < 1 || !ids.add(id)) throw new IllegalArgumentException("Invalid version or duplicate rule id=" + id);
            if ((helper.access & Opcodes.ACC_STATIC) == 0 || (helper.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
                throw new IllegalArgumentException("Rule helper must be static and implemented " + key);
            }
            TypeRule.Kind kind = TypeRule.Kind.valueOf(enumValue(rule, "value", ""));
            TypeRule.Binding binding = TypeRule.Binding.valueOf(enumValue(rule, "binding", "RECEIVER"));
            int parameter = (int) ClassFiles.value(rule, "parameter", 0);
            MethodKey source = null;
            Type boundType = representation;
            if (kind == TypeRule.Kind.SOURCE) {
                source = symbol((String) ClassFiles.value(rule, "method", ""));
                MethodKey resolved = hierarchy.resolve(source.owner(), source.name(), source.descriptor());
                if (resolved == null) throw new IllegalArgumentException("Missing source method " + source);
                MethodNode sourceMethod = ClassFiles.findMethod(hierarchy.get(resolved.owner()), resolved.name(), resolved.descriptor());
                if (!Type.getReturnType(source.descriptor()).equals(Type.LONG_TYPE)) {
                    throw new IllegalArgumentException("Source must return long " + source);
                }
                if (binding == TypeRule.Binding.RECEIVER) {
                    if ((sourceMethod.access & Opcodes.ACC_STATIC) != 0) throw new IllegalArgumentException("Static source has no receiver " + source);
                    boundType = Type.getObjectType(source.owner());
                } else {
                    Type[] arguments = Type.getArgumentTypes(source.descriptor());
                    if (parameter < 0 || parameter >= arguments.length) throw new IllegalArgumentException("Invalid source parameter " + source);
                    boundType = arguments[parameter];
                }
            }
            Type returned = kind == TypeRule.Kind.ENCODE ? Type.LONG_TYPE : representation;
            if (!helper.desc.equals(Type.getMethodDescriptor(returned, boundType))) {
                throw new IllegalArgumentException("Invalid rule helper descriptor " + key);
            }
            rules.add(new RepresentationRule(id, version, kind, source, key, binding, parameter, mergedOwner));
        }
        rules.sort(java.util.Comparator.comparing(RepresentationRule::id));
        return rules;
    }

    private static boolean isSupportedSequence(String owner) {
        return owner.equals("java/util/Queue") || owner.equals("java/util/Deque")
                || owner.equals("java/util/List") || owner.equals("java/util/Collection")
                || owner.equals("java/util/ArrayDeque") || owner.equals("java/util/LinkedList")
                || owner.equals("java/util/ArrayList");
    }

    public static RepresentationMigration resolve(RepresentationMigration migration, Map<String, ClassNode> nodes,
            List<Diagnostic> diagnostics) {
        List<RepresentationRule> rules = new ArrayList<>();
        for (var rule : migration.rules()) {
            ClassNode owner = nodes.get(rule.mergedOwner() == null ? rule.helper().owner() : rule.mergedOwner());
            List<MethodNode> matches = owner == null ? List.of() : owner.methods.stream().filter(method -> {
                if (rule.mergedOwner() == null) {
                    return method.name.equals(rule.helper().name()) && method.desc.equals(rule.helper().descriptor());
                }
                AnnotationNode annotation = ClassFiles.annotation(method.visibleAnnotations, RULE);
                return annotation != null && rule.id().equals(ClassFiles.value(annotation, "id", ""))
                        && rule.version() == (int) ClassFiles.value(annotation, "version", 1)
                        && method.desc.equals(rule.helper().descriptor());
            }).toList();
            if (matches.size() != 1 || (matches.getFirst().access & Opcodes.ACC_STATIC) == 0) {
                diagnostics.add(new Diagnostic("RULE_HELPER_UNAVAILABLE", migration.target(), -1, migration.parameter(),
                        "Rule=" + rule.id() + " must resolve to one static helper after Mixin"));
                continue;
            }
            MethodNode helper = matches.getFirst();
            rules.add(new RepresentationRule(rule.id(), rule.version(), rule.kind(), rule.source(),
                    new MethodKey(owner.name, helper.name, helper.desc), rule.binding(), rule.parameter(), null));
        }
        return new RepresentationMigration(migration.id(), migration.target(), migration.parameter(), migration.representation(),
                migration.rulesOwner(), rules, migration.containers(), migration.originalSignature(),
                migration.implementationSignature(), migration.implementationMethod(), migration.kind(), migration.originalType());
    }

    private static List<AnnotationNode> parameters(AnnotationNode annotation) {
        Object value = ClassFiles.value(annotation, "parameters", List.of());
        if (!(value instanceof List<?> list)) {
            throw new IllegalArgumentException("Invalid parameter declarations");
        }
        return list.stream().map(AnnotationNode.class::cast).toList();
    }

    private static List<AnnotationNode> returns(AnnotationNode annotation) {
        Object value = annotation == null ? List.of() : ClassFiles.value(annotation, "returns", List.of());
        if (!(value instanceof List<?> list)) throw new IllegalArgumentException("Invalid return declarations");
        return list.stream().map(AnnotationNode.class::cast).toList();
    }

    private static String enumValue(AnnotationNode annotation, String name, String fallback) {
        Object value = ClassFiles.value(annotation, name, null);
        return value instanceof String[] pair ? pair[1] : fallback;
    }

    private static MethodKey symbol(String text) {
        int descriptor = text.indexOf('(');
        int separator = descriptor < 0 ? -1 : Math.max(text.lastIndexOf('.', descriptor), text.lastIndexOf('/', descriptor));
        if (separator <= 0 || separator == descriptor - 1) {
            throw new IllegalArgumentException("Expected owner.name(descriptor) " + text);
        }
        String signature = text.substring(descriptor);
        Type.getArgumentTypes(signature);
        Type.getReturnType(signature);
        return new MethodKey(text.substring(0, separator).replace('.', '/'), text.substring(separator + 1, descriptor), signature);
    }

    private static void set(AnnotationNode annotation, String name, Object value) {
        if (annotation.values == null) {
            annotation.values = new ArrayList<>();
        }
        annotation.values.add(name);
        annotation.values.add(value);
    }
}
