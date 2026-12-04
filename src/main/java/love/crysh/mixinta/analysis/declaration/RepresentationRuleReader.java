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

public final class RepresentationRuleReader {
    static final String RULE = "Llove/crysh/mixinta/anno/TypeRule;";

    private record RuleSelection(String owner, List<RepresentationRule> rules, List<ContainerContract> containers) {
    }

    private RepresentationRuleReader() {
    }

    public static boolean hasRules(ClassNode owner) {
        return owner.methods.stream().anyMatch(method -> !ruleAnnotations(method).isEmpty());
    }

    /** 在方法投影前核对显式规则绑定，确保错误声明不会被类型筛选静默丢弃。 */
    public static void validateBindings(Map<String, ClassNode> mixins, ClassHierarchy hierarchy, List<Diagnostic> diagnostics) {
        Map<String, Boolean> declarations = new java.util.HashMap<>();
        for (ClassNode owner : mixins.values()) {
            for (MethodNode method : owner.methods) {
                if (ClassFiles.annotation(method.visibleAnnotations, MixinAnnotations.TYPED_OVERWRITE) != null) {
                    declarations.put(declarationKey(owner.name, method), false);
                }
                if (ClassFiles.annotation(method.visibleAnnotations, MixinAnnotations.TYPED_REWRITE_PARAMETER) != null) {
                    declarations.put(declarationKey(owner.name, method), true);
                }
            }
        }
        for (ClassNode owner : mixins.values()) {
            for (MethodNode method : owner.methods) {
                for (AnnotationNode rule : ruleAnnotations(method)) {
                    boolean algorithm = "ALGORITHM".equals(enumValue(rule, "value", "")) && !ReferenceRuleReader.referenceRule(rule, method, hierarchy);
                    String overwrite = (String) ClassFiles.value(rule, "overwrite", "");
                    String migration = (String) ClassFiles.value(rule, "migration", "");
                    String key = migration.isEmpty() ? overwrite : migration;
                    if (key.isEmpty()) {
                        if (algorithm && AlgorithmRuleReader.implicitBinding(owner, method) == null) {
                            diagnostics.add(new Diagnostic("ALGORITHM_RULE_BINDING_REQUIRED",
                                    new MethodKey(owner.name, method.name, method.desc), -1, -1,
                                    "Unbound ALGORITHM rule requires one compatible local TypedRewriteParameter declaration"));
                        }
                        continue;
                    }
                    boolean valid = overwrite.isEmpty() || migration.isEmpty();
                    valid &= !algorithm || overwrite.isEmpty();
                    try {
                        MethodKey parsed = symbol(key);
                        key = parsed.owner().replace('/', '.') + "." + parsed.name() + parsed.descriptor();
                        valid &= java.util.Objects.equals(declarations.get(key), !migration.isEmpty());
                    } catch (RuntimeException invalid) {
                        valid = false;
                    }
                    if (!valid) diagnostics.add(new Diagnostic("INVALID_RULE_BINDING",
                            new MethodKey(owner.name, method.name, method.desc), -1, -1,
                            "Rule binding must select an existing declaration of the matching kind: " + key));
                }
            }
        }
    }

    /** 同一声明的表示规则与容器契约随合成绑定共同传播。 */
    public record RewriteRules(List<RepresentationRule> rules, List<ContainerContract> containers) {
        public RewriteRules {
            rules = List.copyOf(rules);
            containers = List.copyOf(containers);
        }
    }

    /** 收集中间算法表示所需规则，按真实声明绑定和有效承载目标筛选。 */
    public static RewriteRules readRewriteRules(ParameterRewriteBinding binding, MethodNode implementation,
            Map<String, ClassNode> mixins, ClassHierarchy hierarchy, Map<String, List<String>> effectiveTargets,
            List<Diagnostic> diagnostics) {
        Set<Type> types = new java.util.LinkedHashSet<>();
        for (ClassNode owner : mixins.values()) {
            for (MethodNode method : owner.methods) {
                if (ruleAnnotations(method).isEmpty()) continue;
                types.add(Type.getReturnType(method.desc));
                types.addAll(java.util.Arrays.asList(Type.getArgumentTypes(method.desc)));
            }
        }
        Set<RepresentationRule> rules = new java.util.LinkedHashSet<>();
        Set<ContainerContract> containers = new java.util.LinkedHashSet<>();
        Map<String, List<ContainerContract>> containerRules = new java.util.HashMap<>();
        for (Type type : types) {
            if (type.getSort() != Type.OBJECT) continue;
            try {
                RuleSelection selection = selectLocalRules(binding.declaration().owner(), implementation, binding.original(),
                        declarationKey(binding.declaration().owner(), implementation), type, mixins, hierarchy,
                        effectiveTargets, diagnostics, containerRules);
                rules.addAll(selection.rules());
                containers.addAll(selection.containers());
            } catch (RuntimeException invalid) {
                diagnostics.add(new Diagnostic("INVALID_REPRESENTATION_RULE", binding.original(), -1, -1,
                        invalid.getMessage()));
            }
        }
        return new RewriteRules(List.copyOf(rules), List.copyOf(containers));
    }

    /** 规则合并到目标前保存声明位置生成的 id，使独立规则 Mixin 可以自动发现。 */
    public static void assignRuleIds(ClassNode owner) {
        for (MethodNode method : owner.methods) {
            List<AnnotationNode> rules = ruleAnnotations(method);
            for (int index = 0; index < rules.size(); index++) {
                AnnotationNode rule = rules.get(index);
                if (((String) ClassFiles.value(rule, "id", "")).isEmpty()) {
                    set(rule, "id", new MethodKey(owner.name, method.name, method.desc) + " rule=" + index);
                }
            }
        }
    }

    public static List<RepresentationMigration> read(MethodKey target, MethodNode implementation,
            String mixinOwner,
            Map<String, ClassNode> originals, Map<String, ClassNode> mixins, ClassHierarchy hierarchy,
            List<Diagnostic> diagnostics, Map<String, List<String>> effectiveTargets) {
        List<RepresentationMigration> result = new ArrayList<>();
        Map<String, List<ContainerContract>> containerRules = new java.util.HashMap<>();
        Type[] before = Type.getArgumentTypes(target.descriptor());
        Type[] after = Type.getArgumentTypes(implementation.desc);
        if (before.length == after.length) {
            String binding = declarationKey(mixinOwner, implementation);
            for (int parameter = 0; parameter < before.length; parameter++) {
                if (RepresentationMigration.objectChange(before[parameter], after[parameter])) {
                    result.add(new RepresentationMigration(target + " parameter=" + parameter, target, parameter,
                            after[parameter], mixinOwner, List.of(), List.of(), null, null,
                            new MethodKey(mixinOwner, implementation.name, implementation.desc),
                            MigrationKind.PARAMETER, before[parameter]));
                    continue;
                }
                if (!before[parameter].equals(Type.LONG_TYPE) || after[parameter].getSort() != Type.OBJECT) {
                    continue;
                }
                try {
                    RuleSelection selection = selectLocalRules(mixinOwner, implementation, target, binding, after[parameter],
                            mixins, hierarchy, effectiveTargets, diagnostics, containerRules);
                    result.add(new RepresentationMigration(target + " parameter=" + parameter, target, parameter,
                            after[parameter], selection.owner(), selection.rules(), selection.containers(), null, null,
                            new MethodKey(mixinOwner, implementation.name, implementation.desc),
                            MigrationKind.PARAMETER, before[parameter]));
                } catch (RuntimeException failure) {
                    diagnostics.add(new Diagnostic("INVALID_REPRESENTATION_RULE", target, -1, parameter,
                            failure.getMessage()));
                }
            }
        }
        Type originalReturn = Type.getReturnType(target.descriptor());
        Type implementationReturn = Type.getReturnType(implementation.desc);
        if (RepresentationMigration.objectChange(originalReturn, implementationReturn)) {
            result.add(new RepresentationMigration(target + " return value", target, -1, implementationReturn, mixinOwner,
                    List.of(), List.of(), null, GenericContainerSignatures.remapMixinOwner(implementation.signature, mixinOwner, target.owner()),
                    new MethodKey(mixinOwner, implementation.name, implementation.desc), MigrationKind.RETURN_VALUE, originalReturn));
            return result;
        }
        boolean returnValue = !originalReturn.equals(implementationReturn);
        boolean inferredReturn = originalReturn.equals(Type.LONG_TYPE)
                && implementationReturn.getSort() == Type.OBJECT
                || hasGenericReturnMigration(originals, target, implementation, mixinOwner, originalReturn, implementationReturn);
        if (inferredReturn) {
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
                    RuleSelection selection = selectLocalRules(mixinOwner, implementation, target, declarationKey(mixinOwner, implementation), implementationReturn,
                            mixins, hierarchy, effectiveTargets, diagnostics, containerRules);
                    String owner = selection.owner();
                    String id = target + " return value";
                    List<RepresentationRule> rules = selection.rules();
                    List<ContainerContract> contracts = selection.containers();
                    result.add(new RepresentationMigration(id, target, -1, implementationReturn, owner, rules, contracts,
                            null, GenericContainerSignatures.remapMixinOwner(implementation.signature, mixinOwner, target.owner()),
                            implementationMethod, MigrationKind.RETURN_VALUE, originalReturn));
                    return result;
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
                RuleSelection selection = selectLocalRules(mixinOwner, implementation, target, declarationKey(mixinOwner, implementation), implementationContainer.element(),
                        mixins, hierarchy, effectiveTargets, diagnostics, containerRules);
                String owner = selection.owner();
                String id = target + " return";
                List<RepresentationRule> rules = selection.rules();
                List<ContainerContract> contracts = selection.containers();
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
                    String id = target + " return value";
                    diagnostics.add(new Diagnostic("INVALID_RETURN_VALUE_MIGRATION", target, -1, -1, failure.getMessage())
                            .withMigrations(List.of(new MigrationRequirement(id, target, -1,
                                    implementationReturn.getDescriptor(), List.of(), List.of(), MigrationKind.RETURN_VALUE))));
                    return result;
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

    static boolean ruleTargets(ClassNode ruleClass, String owner, String target,
            Map<String, List<String>> effectiveTargets) {
        if (effectiveTargets != null) return effectiveTargets.getOrDefault(owner, List.of()).equals(List.of(target));
        AnnotationNode mixin = ClassFiles.annotation(ruleClass.invisibleAnnotations, MixinAnnotations.MIXIN);
        List<?> values = (List<?>) ClassFiles.value(mixin, "value", List.of());
        List<?> names = (List<?>) ClassFiles.value(mixin, "targets", List.of());
        return values.size() + names.size() == 1
                && (values.size() == 1 && ((Type) values.getFirst()).getInternalName().equals(target)
                || names.size() == 1 && names.getFirst().toString().replace('.', '/').equals(target));
    }

    /** 规则绑定与承载类分别解析，跨类规则要求唯一有效承载目标。 */
    static String rewriteRuleTarget(ClassNode mixin, Map<String, List<String>> effectiveTargets) {
        if (effectiveTargets != null) {
            List<String> targets = effectiveTargets.getOrDefault(mixin.name, List.of());
            return targets.size() == 1 ? targets.getFirst() : null;
        }
        AnnotationNode annotation = ClassFiles.annotation(mixin.invisibleAnnotations, MixinAnnotations.MIXIN);
        List<?> values = (List<?>) ClassFiles.value(annotation, "value", List.of());
        List<?> names = (List<?>) ClassFiles.value(annotation, "targets", List.of());
        if (values.size() + names.size() != 1) return null;
        return values.isEmpty() ? names.getFirst().toString().replace('.', '/')
                : ((Type) values.getFirst()).getInternalName();
    }

    private static String declarationKey(String mixinOwner, MethodNode implementation) {
        return mixinOwner.replace('/', '.') + "." + implementation.name + implementation.desc;
    }

    private static RuleSelection selectLocalRules(String mixinOwner, MethodNode implementation, MethodKey target, String declarationKey,
            Type representation, Map<String, ClassNode> mixins, ClassHierarchy hierarchy,
            Map<String, List<String>> effectiveTargets, List<Diagnostic> diagnostics,
            Map<String, List<ContainerContract>> containerRules) {
        List<RepresentationRule> selected = new ArrayList<>();
        List<ContainerContract> containers = new ArrayList<>();
        List<ClassNode> selectedClasses = new ArrayList<>();
        selectedClasses.add(mixins.get(mixinOwner));
        for (ClassNode ruleClass : mixins.values()) {
            boolean local = ruleClass.name.equals(mixinOwner)
                    && hasUniqueLocalBinding(ruleClass, implementation, target, representation);
            boolean rewrite = ClassFiles.annotation(implementation.visibleAnnotations, MixinAnnotations.TYPED_REWRITE_PARAMETER) != null;
            String mergedOwner = rewrite ? rewriteRuleTarget(ruleClass, effectiveTargets) : target.owner();
            List<RepresentationRule> matches = readRules(ruleClass, ruleClass.name, mergedOwner,
                    representation, hierarchy, declarationKey, local,
                    rewrite);
            if (!matches.isEmpty()) {
                if (mergedOwner == null || !rewrite && !ruleTargets(ruleClass, ruleClass.name, target.owner(), effectiveTargets)) {
                    diagnostics.add(new Diagnostic("TYPED_OVERWRITE_RULE_TARGET_MISMATCH", target, -1, -1,
                            "Rule Mixin " + ruleClass.name + " does not target " + target.owner()));
                    continue;
                }
                selected.addAll(matches);
                if (!ruleClass.name.equals(mixinOwner)) selectedClasses.add(ruleClass);
            }
        }
        for (ClassNode ruleClass : selectedClasses) {
            containers.addAll(containerRules.computeIfAbsent(ruleClass.name,
                    ignored -> ContainerRuleReader.read(ruleClass, hierarchy, target, -1, diagnostics)));
        }
        return new RuleSelection(mixinOwner, selected, containers);
    }

    private static boolean hasUniqueLocalBinding(ClassNode mixin, MethodNode implementation, MethodKey target,
            Type representation) {
        String current = declarationKey(mixin.name, implementation);
        if (ClassFiles.annotation(implementation.visibleAnnotations, MixinAnnotations.TYPED_REWRITE_PARAMETER) != null) {
            List<MethodNode> declarations = mixin.methods.stream().filter(method ->
                    ClassFiles.annotation(method.visibleAnnotations, MixinAnnotations.TYPED_REWRITE_PARAMETER) != null).toList();
            if (declarations.size() != 1) {
                declarations = declarations.stream().filter(method ->
                        java.util.Arrays.asList(Type.getArgumentTypes(method.desc)).contains(representation)
                                || Type.getReturnType(method.desc).equals(representation)).toList();
            }
            return declarations.size() == 1 && declarationKey(mixin.name, declarations.getFirst()).equals(current);
        }
        List<String> candidates = new ArrayList<>();
        for (MethodNode method : mixin.methods) {
            AnnotationNode annotation = ClassFiles.annotation(method.visibleAnnotations, MixinAnnotations.TYPED_OVERWRITE);
            if (annotation == null) annotation = ClassFiles.annotation(method.visibleAnnotations, MixinAnnotations.TYPED_REWRITE_PARAMETER);
            if (annotation == null) continue;
            String selector = (String) ClassFiles.value(annotation, "method", "");
            int separator = selector.indexOf('(');
            String name = separator < 0 ? method.name : selector.substring(0, separator);
            String descriptor = separator < 0 ? method.desc : selector.substring(separator);
            if (!name.equals(target.name()) || !descriptor.equals(target.descriptor())) continue;
            Type[] parameters = Type.getArgumentTypes(method.desc);
            boolean descriptorContainsRepresentation = java.util.Arrays.stream(parameters).anyMatch(representation::equals)
                    || Type.getReturnType(method.desc).equals(representation);
            boolean genericSignatureContainsRepresentation = method.signature != null
                    && method.signature.contains(representation.getDescriptor());
            if (descriptorContainsRepresentation || genericSignatureContainsRepresentation) {
                candidates.add(declarationKey(mixin.name, method));
            }
        }
        return candidates.size() == 1 && candidates.getFirst().equals(current);
    }

    private static boolean hasGenericReturnMigration(Map<String, ClassNode> originals, MethodKey target,
            MethodNode implementation, String mixinOwner, Type originalReturn, Type implementationReturn) {
        if (originalReturn.getSort() != Type.OBJECT || !implementationReturn.equals(originalReturn)
                || !isSupportedSequence(originalReturn.getInternalName())) {
            return false;
        }
        ClassNode originalClass = originals.get(target.owner());
        MethodNode original = originalClass == null ? null
                : ClassFiles.findMethod(originalClass, target.name(), target.descriptor());
        if (original == null || original.signature == null && implementation.signature == null) return false;
        if (original.signature == null || implementation.signature == null) return true;
        try {
            return !java.util.Objects.equals(
                    GenericContainerSignatures.methodTypeSignature(original.signature, -1),
                    GenericContainerSignatures.methodTypeSignature(GenericContainerSignatures.remapMixinOwner(
                            implementation.signature, mixinOwner, target.owner()), -1));
        } catch (RuntimeException invalidSignature) {
            return true;
        }
    }

    private static List<RepresentationRule> readRules(ClassNode ruleClass, String owner, String mergedOwner,
            Type representation, ClassHierarchy hierarchy, String bindingKey,
            boolean allowUnbound, boolean rewrite) {
        List<RepresentationRule> rules = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        assignRuleIds(ruleClass);
        for (MethodNode helper : ruleClass.methods) {
            List<AnnotationNode> helperRules = ruleAnnotations(helper);
            if (helperRules.isEmpty()) continue;
            for (AnnotationNode rule : helperRules) {
                if ("ALGORITHM".equals(enumValue(rule, "value", "")) || ReferenceRuleReader.referenceRule(rule, helper, hierarchy)) continue;
                if (bindingKey != null) {
                    String declaredBinding = (String) ClassFiles.value(rule, rewrite ? "migration" : "overwrite", "");
                    if (declaredBinding.isEmpty()) {
                        if (!allowUnbound || !((String) ClassFiles.value(rule, rewrite ? "overwrite" : "migration", "")).isEmpty()) continue;
                    } else {
                        MethodKey parsed = symbol(declaredBinding);
                        String normalized = parsed.owner().replace('/', '.') + "." + parsed.name() + parsed.descriptor();
                        if (!normalized.equals(bindingKey)) continue;
                    }
                }
                if (!helperCompatible(helper, rule, representation)) continue;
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
        }
        rules.sort(java.util.Comparator.comparing(RepresentationRule::id));
        return rules;
    }

    static List<AnnotationNode> ruleAnnotations(MethodNode helper) {
        List<AnnotationNode> rules = new ArrayList<>();
        AnnotationNode single = ClassFiles.annotation(helper.visibleAnnotations, RULE);
        if (single != null) rules.add(single);
        AnnotationNode repeated = ClassFiles.annotation(helper.visibleAnnotations, "Llove/crysh/mixinta/anno/TypeRule$List;");
        if (repeated != null && ClassFiles.value(repeated, "value", List.of()) instanceof List<?> values) {
            values.forEach(value -> rules.add((AnnotationNode) value));
        }
        return rules;
    }

    private static boolean helperCompatible(MethodNode helper, AnnotationNode rule, Type representation) {
        Type[] arguments = Type.getArgumentTypes(helper.desc);
        if (arguments.length != 1) return false;
        String kind = enumValue(rule, "value", "");
        return kind.equals("ENCODE") ? arguments[0].equals(representation)
                && Type.getReturnType(helper.desc).equals(Type.LONG_TYPE)
                : Type.getReturnType(helper.desc).equals(representation);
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
            MethodKey helper = RuleHelperResolver.resolve(rule.id(), rule.version(), rule.helper(), rule.mergedOwner(), nodes);
            if (helper == null) {
                diagnostics.add(new Diagnostic("RULE_HELPER_UNAVAILABLE", migration.target(), -1, migration.parameter(),
                        "Rule=" + rule.id() + " must resolve to one static helper after Mixin"));
                continue;
            }
            RepresentationRule resolved = new RepresentationRule(rule.id(), rule.version(), rule.kind(), rule.source(),
                    helper, rule.binding(), rule.parameter(), null);
            if (rules.stream().noneMatch(resolved::sameOperation)) rules.add(resolved);
        }
        return new RepresentationMigration(migration.id(), migration.target(), migration.parameter(), migration.representation(),
                migration.rulesOwner(), rules, migration.containers(), migration.originalSignature(),
                migration.implementationSignature(), migration.implementationMethod(), migration.kind(), migration.originalType());
    }

    /** 合成声明直接使用求得的签名与根契约，参数和返回同时进入全局表示传播。 */
    public static Migration synthetic(ParameterRewriteBinding binding, MethodNode original) {
        List<ContainerContract> containers = binding.containers();
        List<RepresentationMigration> result = new ArrayList<>();
        Type[] before = Type.getArgumentTypes(binding.original().descriptor());
        Type[] after = Type.getArgumentTypes(binding.implementation().descriptor());
        String signature = GenericContainerSignatures.remapPrimitiveDescriptor(original.signature,
                binding.original().descriptor(), binding.implementation().descriptor());
        for (int parameter = -1; parameter < before.length; parameter++) {
            Type oldType = parameter < 0 ? Type.getReturnType(binding.original().descriptor()) : before[parameter];
            Type newType = parameter < 0 ? Type.getReturnType(binding.implementation().descriptor()) : after[parameter];
            if (!oldType.equals(Type.LONG_TYPE) || newType.getSort() != Type.OBJECT) continue;
            result.add(new RepresentationMigration(binding.original() + " recursive " + parameter,
                    binding.original(), parameter, newType, binding.declaration().owner(), binding.representationRules(),
                    containers, original.signature, signature, binding.implementation(),
                    parameter < 0 ? MigrationKind.RETURN_VALUE : MigrationKind.PARAMETER, oldType));
        }
        return new Migration(binding.original(), binding.implementation(), binding.access(), result);
    }

    static String enumValue(AnnotationNode annotation, String name, String fallback) {
        Object value = ClassFiles.value(annotation, name, null);
        return value instanceof String[] pair ? pair[1] : fallback;
    }

    static MethodKey symbol(String text) {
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
