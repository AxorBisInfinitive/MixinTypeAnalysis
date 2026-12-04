package love.crysh.mixinta.analysis;

import love.crysh.mixinta.analysis.declaration.Migration;
import love.crysh.mixinta.analysis.declaration.AlgorithmRuleReader;
import love.crysh.mixinta.analysis.declaration.ContainerRuleReader;
import love.crysh.mixinta.analysis.declaration.MixinAnnotations;
import love.crysh.mixinta.analysis.declaration.OverwriteBinding;
import love.crysh.mixinta.analysis.declaration.OverwriteDeclaration;
import love.crysh.mixinta.analysis.declaration.ParameterRewriteBinding;
import love.crysh.mixinta.analysis.declaration.ParameterRewriteReader;
import love.crysh.mixinta.analysis.declaration.RepresentationMigration;
import love.crysh.mixinta.analysis.declaration.RepresentationRuleReader;
import love.crysh.mixinta.analysis.declaration.ReferenceRuleReader;
import love.crysh.mixinta.bytecode.ClassByteSource;
import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.bytecode.PrimitiveConversions;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.diagnostic.TypedOverwriteException;
import love.crysh.mixinta.model.MethodKey;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * 一个分析批次对应一个 ClassLoader 的固定类集合。
 * originals 必须是 Mixin 应用前的快照，mixinClasses 按内部类名索引。
 */
public final class TypedOverwriteAnalyzer {
    private final ClassByteSource resources;

    public TypedOverwriteAnalyzer() {
        this(TypedOverwriteAnalyzer.class.getClassLoader());
    }

    public TypedOverwriteAnalyzer(ClassLoader resources) {
        this(ClassByteSource.from(resources));
    }

    public TypedOverwriteAnalyzer(ClassByteSource resources) {
        this.resources = resources;
    }

    public PreparedOverwrites prepare(Map<String, byte[]> originals, Map<String, byte[]> mixinClasses) {
        return prepare(originals, mixinClasses, null);
    }

    /** effectiveTargets 使用运行时已经完成筛选的目标，独立分析传入 null 时读取注解。 */
    public PreparedOverwrites prepare(Map<String, byte[]> originals, Map<String, byte[]> mixinClasses,
            Map<String, List<String>> effectiveTargets) {
        return prepare(originals, mixinClasses, effectiveTargets, true, (declaration, reference) -> reference);
    }

    /** 运行时通过已登记的方法适配 Mixin 检查，准备节点保留原始访问属性。 */
    public PreparedOverwrites prepareRuntime(Map<String, byte[]> originals, Map<String, byte[]> mixinClasses,
            Map<String, List<String>> effectiveTargets) {
        return prepareRuntime(originals, mixinClasses, effectiveTargets, (declaration, reference) -> reference);
    }

    public PreparedOverwrites prepareRuntime(Map<String, byte[]> originals, Map<String, byte[]> mixinClasses,
            Map<String, List<String>> effectiveTargets, BiFunction<MethodKey, MethodKey, MethodKey> mappings) {
        return prepare(originals, mixinClasses, effectiveTargets, false, mappings);
    }

    private PreparedOverwrites prepare(Map<String, byte[]> originals, Map<String, byte[]> mixinClasses,
            Map<String, List<String>> effectiveTargets, boolean syntheticImplementations,
            BiFunction<MethodKey, MethodKey, MethodKey> mappings) {
        Map<String, byte[]> originalSnapshot = ClassFiles.snapshot(originals);
        List<Diagnostic> diagnostics = new ArrayList<>();
        Map<String, ClassNode> targets = AnalysisClassReader.readAll(originalSnapshot, diagnostics);
        Map<String, ClassNode> mixins = AnalysisClassReader.readAll(ClassFiles.snapshot(mixinClasses), diagnostics);
        ClassHierarchy hierarchy = new ClassHierarchy(targets, resources);
        RepresentationRuleReader.validateBindings(mixins, hierarchy, diagnostics);
        List<Migration> migrations = new ArrayList<>();
        List<ParameterRewriteBinding> parameterRewrites = new ArrayList<>();
        List<OverwriteBinding> bindings = new ArrayList<>();
        Set<MethodKey> claimed = new HashSet<>();
        Set<MethodKey> implementations = new HashSet<>();
        for (ClassNode mixin : mixins.values()) {
            List<OverwriteDeclaration> declarations = OverwriteDeclaration.read(mixin);
            AnnotationNode mixinAnnotation = ClassFiles.annotation(mixin.invisibleAnnotations, MixinAnnotations.MIXIN);
            if (mixinAnnotation == null) {
                mixinAnnotation = ClassFiles.annotation(mixin.visibleAnnotations, MixinAnnotations.MIXIN);
            }
            List<String> targetNames = effectiveTargets == null ? targetNames(mixinAnnotation)
                    : effectiveTargets.getOrDefault(mixin.name, List.of());
            for (MethodNode method : mixin.methods) {
                AnnotationNode annotation = ClassFiles.annotation(method.visibleAnnotations, MixinAnnotations.TYPED_OVERWRITE);
                if (annotation == null) {
                    continue;
                }
                MethodKey location = new MethodKey(mixin.name, method.name, method.desc);
                if (targetNames.isEmpty()) {
                    diagnostics.add(problem("MISSING_MIXIN_TARGET", location, "@Mixin must declare a target"));
                    continue;
                }
                boolean conflicting = method.visibleAnnotations.stream().anyMatch(value ->
                        value.desc.equals(MixinAnnotations.OVERWRITE) || value.desc.equals("Lorg/spongepowered/asm/mixin/Shadow;")
                        || value.desc.equals("Lorg/spongepowered/asm/mixin/Unique;")
                        || value.desc.startsWith("Lorg/spongepowered/asm/mixin/injection/"));
                if (conflicting) {
                    diagnostics.add(problem("CONFLICTING_ANNOTATIONS", location, "@TypedOverwrite has a conflicting Mixin declaration"));
                    continue;
                }
                OverwriteDeclaration declaration = declarations.stream().filter(value -> value.source().equals(location)).findFirst().orElseThrow();
                try {
                    org.spongepowered.asm.util.ConstraintParser.parse((String) ClassFiles.value(annotation, "constraints", ""));
                } catch (RuntimeException invalid) {
                    diagnostics.add(problem("INVALID_CONSTRAINT", location, invalid.getMessage()));
                }
                if (method.name.startsWith(OverwriteDeclaration.PREFIX)
                        || ClassFiles.findMethod(mixin, declaration.temporaryName(), method.desc) != null) {
                    diagnostics.add(problem("TEMPORARY_NAME_COLLISION", location, declaration.temporaryName()));
                }
                int preparedAccess = method.access;
                if (syntheticImplementations && (method.access & Opcodes.ACC_STATIC) != 0
                        && (method.access & Opcodes.ACC_PRIVATE) == 0) {
                    // Mixin 会重命名非 public synthetic 方法，最终输出恢复这些临时适配。
                    preparedAccess = (method.access & ~Opcodes.ACC_PROTECTED) | Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC;
                }
                for (String targetName : targetNames) {
                    ClassNode target = targets.get(targetName);
                    if (target == null) {
                        diagnostics.add(problem("MISSING_TARGET_CLASS", location, targetName));
                        continue;
                    }
                    BiFunction<MethodKey, MethodKey, MethodKey> mapper = (boolean) ClassFiles.value(annotation, "remap", true)
                            ? mappings : (source, reference) -> reference;
                    MethodNode original;
                    try {
                        original = findTarget(target, method, annotation, location, mapper, diagnostics);
                    } catch (RuntimeException invalidMapping) {
                        diagnostics.add(problem("INVALID_TARGET_MAPPING", location, invalidMapping.getMessage()));
                        continue;
                    }
                    if (original == null) {
                        continue;
                    }
                    boolean matchingName = original.name.equals(mapper.apply(location, new MethodKey(target.name, method.name, original.desc)).name());
                    validateModifiers(target, original, method, location, matchingName, diagnostics);
                    MethodKey originalKey = new MethodKey(target.name, original.name, original.desc);
                    MethodKey implementationKey = new MethodKey(target.name, original.name, method.desc);
                    MethodKey stagedKey = new MethodKey(target.name, declaration.temporaryName(), method.desc);
                    if (!claimed.add(originalKey)) diagnostics.add(problem("DUPLICATE_TARGET", location, originalKey.toString()));
                    if (!implementations.add(implementationKey)) diagnostics.add(problem("SIGNATURE_COLLISION", location, implementationKey.toString()));
                    if (ClassFiles.findMethod(target, stagedKey.name(), stagedKey.descriptor()) != null) {
                        diagnostics.add(problem("TEMPORARY_NAME_COLLISION", location, stagedKey.toString()));
                    }
                    int access = method.access | (original.access & Opcodes.ACC_FINAL);
                    bindings.add(new OverwriteBinding(declaration, originalKey, stagedKey, implementationKey, access, preparedAccess));
                    if (ClassFiles.annotation(original.visibleAnnotations, MixinAnnotations.FINAL) != null) {
                        diagnostics.add(problem("FINAL_TARGET", location, originalKey.toString()));
                    }
                    if ((method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0 || method.instructions.size() == 0) {
                        diagnostics.add(problem("MISSING_IMPLEMENTATION", location, method.name));
                    }
                    MethodKey targetKey = new MethodKey(target.name, original.name, original.desc);
                    List<RepresentationMigration> representations = RepresentationRuleReader.read(targetKey, method,
                            mixin.name, targets, mixins, hierarchy, diagnostics, effectiveTargets);
                    boolean returnMigration = representations.stream().anyMatch(RepresentationMigration::returnContainer);
                    if (!original.desc.equals(method.desc)) {
                        validateMigration(target, original, method, location, matchingName, hierarchy, representations, diagnostics);
                    }
                    if (returnMigration && (original.access & Opcodes.ACC_PRIVATE) == 0) {
                        diagnostics.add(problem("UNSUPPORTED_RETURN_CONTAINER_USE", originalKey,
                                "Return container migration requires a private target method"));
                    }
                    if (targetNames.size() > 1 && !representations.isEmpty()) {
                        diagnostics.add(problem("MULTI_TARGET_NOT_IMPLEMENTED", location, "Parameter migration needs one target class"));
                    }
                    if (!original.desc.equals(method.desc) || !representations.isEmpty()) {
                        var referenceRules = ReferenceRuleReader.read(originalKey, location, false, mixins, effectiveTargets,
                                hierarchy, representations.stream().anyMatch(RepresentationMigration::objectReference), diagnostics);
                        migrations.add(new Migration(originalKey, implementationKey, access, representations, referenceRules));
                    }
                }
                method.access = preparedAccess;
            }
            List<ParameterRewriteBinding> rewriteBindings = ParameterRewriteReader.read(mixin, targetNames, targets,
                    hierarchy, mappings, diagnostics);
            for (ParameterRewriteBinding binding : rewriteBindings) {
                MethodNode declarationMethod = ClassFiles.findMethod(mixin, binding.declaration().name(),
                        binding.declaration().descriptor());
                List<RepresentationMigration> representations = RepresentationRuleReader.read(binding.original(),
                        declarationMethod, mixin.name, targets, mixins, hierarchy, diagnostics, effectiveTargets);
                if (representations.stream().anyMatch(RepresentationMigration::returnContainer)
                        && (binding.access() & Opcodes.ACC_PRIVATE) == 0) {
                    diagnostics.add(problem("UNSUPPORTED_RETURN_CONTAINER_USE", binding.original(),
                            "Return container migration requires a private target method"));
                }
                var rewriteRules = RepresentationRuleReader.readRewriteRules(binding, declarationMethod, mixins, hierarchy,
                        effectiveTargets, diagnostics);
                var algorithms = AlgorithmRuleReader.read(binding, new ArrayList<>(mixins.values()), hierarchy, effectiveTargets, diagnostics);
                var containers = new java.util.LinkedHashSet<>(rewriteRules.containers());
                for (String ruleOwner : algorithms.stream().map(rule -> rule.helperDeclaration().owner()).distinct().toList()) {
                    containers.addAll(ContainerRuleReader.read(mixins.get(ruleOwner), hierarchy, binding.original(), -1, diagnostics));
                }
                binding = new ParameterRewriteBinding(binding.declaration(), binding.original(), binding.implementation(),
                        binding.access(), binding.remap(), algorithms,
                        rewriteRules.rules(), binding.recursion(), binding.recursiveOrigins(), List.copyOf(containers));
                List<love.crysh.mixinta.analysis.container.ContainerContract> contracts = List.copyOf(containers);
                representations = representations.stream().map(representation -> new RepresentationMigration(
                        representation.id(), representation.target(), representation.parameter(), representation.representation(),
                        representation.rulesOwner(), representation.rules(), contracts, representation.originalSignature(),
                        representation.implementationSignature(), representation.implementationMethod(), representation.kind(), representation.originalType())).toList();
                if (!claimed.add(binding.original())) {
                    diagnostics.add(problem("DUPLICATE_TARGET", binding.declaration(), binding.original().toString()));
                    continue;
                }
                if (!implementations.add(binding.implementation())) {
                    diagnostics.add(problem("SIGNATURE_COLLISION", binding.declaration(), binding.implementation().toString()));
                }
                parameterRewrites.add(binding);
                var referenceRules = ReferenceRuleReader.read(binding.original(), binding.declaration(), true, mixins, effectiveTargets,
                        hierarchy, representations.stream().anyMatch(RepresentationMigration::objectReference), diagnostics);
                migrations.add(new Migration(binding.original(), binding.implementation(), binding.access(), representations, referenceRules));
            }
            if (diagnostics.isEmpty()) OverwriteDeclaration.project(mixin, declarations);
        }
        validateFinalIdentities(targets, bindings, diagnostics);
        TypedOverwriteException.throwIfErrors(diagnostics);
        Map<String, byte[]> preparedMixins = new LinkedHashMap<>();
        mixins.forEach((name, node) -> preparedMixins.put(name, ClassFiles.write(node)));
        return new PreparedOverwrites(originalSnapshot, preparedMixins, bindings, migrations, parameterRewrites, resources);
    }

    private MethodNode findTarget(ClassNode target, MethodNode implementation, AnnotationNode annotation,
            MethodKey location, BiFunction<MethodKey, MethodKey, MethodKey> mappings, List<Diagnostic> diagnostics) {
        String selector = (String) ClassFiles.value(annotation, "method", "");
        List<String> names = new ArrayList<>();
        names.add(implementation.name);
        Object aliases = ClassFiles.value(annotation, "aliases", List.of());
        if (aliases instanceof Collection<?> values) {
            values.forEach(value -> names.add((String) value));
        }
        List<MethodNode> matches;
        if (selector.isEmpty()) {
            MethodKey mapped = mappings.apply(location, new MethodKey(target.name, implementation.name, implementation.desc));
            MethodNode exact = ClassFiles.findMethod(target, mapped.name(), mapped.descriptor());
            if (exact != null) {
                return exact;
            }
            int parameterCount = Type.getArgumentTypes(implementation.desc).length;
            matches = target.methods.stream().filter(method -> names.stream().anyMatch(name -> method.name.equals(
                    mappings.apply(location, new MethodKey(target.name, name, method.desc)).name()))
                    && Type.getArgumentTypes(method.desc).length == parameterCount).toList();
        } else {
            int descriptorStart = selector.indexOf('(');
            if (descriptorStart <= 0 || !validDescriptor(selector.substring(descriptorStart))) {
                diagnostics.add(problem("INVALID_SELECTOR", location, selector));
                return null;
            }
            MethodKey mapped = mappings.apply(location, new MethodKey(target.name, selector.substring(0, descriptorStart), selector.substring(descriptorStart)));
            if (!mapped.owner().equals(target.name)) {
                diagnostics.add(problem("INVALID_TARGET_MAPPING", location, mapped.toString()));
                return null;
            }
            String name = mapped.name();
            String descriptor = mapped.descriptor();
            matches = target.methods.stream()
                    .filter(method -> method.name.equals(name) && method.desc.equals(descriptor)).toList();
        }
        if (matches.size() != 1) {
            String code = matches.isEmpty() ? "TARGET_NOT_FOUND" : "AMBIGUOUS_TARGET";
            diagnostics.add(problem(code, location, target.name + " candidates=" + matches.size()));
            return null;
        }
        return matches.getFirst();
    }

    private void validateModifiers(ClassNode target, MethodNode original, MethodNode implementation,
            MethodKey location, boolean matchingName, List<Diagnostic> diagnostics) {
        if (original.name.startsWith("<") || implementation.name.startsWith("<")) {
            diagnostics.add(problem("INITIALIZER_NOT_SUPPORTED", location, original.name));
        }
        if ((original.access & Opcodes.ACC_STATIC) != (implementation.access & Opcodes.ACC_STATIC)) {
            diagnostics.add(problem("STATIC_MISMATCH", location, original.name));
        }
        if (visibility(implementation.access) < visibility(original.access)) {
            diagnostics.add(problem("VISIBILITY_REDUCTION", location, target.name + "." + original.name));
        }
        if (!matchingName && (original.access & Opcodes.ACC_PRIVATE) == 0) {
            diagnostics.add(problem("NON_PRIVATE_ALIAS", location, original.name));
        }
    }

    private void validateMigration(ClassNode target, MethodNode original, MethodNode implementation,
            MethodKey location, boolean matchingName, ClassHierarchy hierarchy, List<RepresentationMigration> representations, List<Diagnostic> diagnostics) {
        Type originalReturn = Type.getReturnType(original.desc);
        Type implementationReturn = Type.getReturnType(implementation.desc);
        if (!originalReturn.equals(implementationReturn)) {
            if (implementationReturn.getSort() == Type.OBJECT
                    && (originalReturn.equals(Type.LONG_TYPE) || RepresentationMigration.objectChange(originalReturn, implementationReturn))) {
                MethodKey targetKey = new MethodKey(target.name, original.name, original.desc);
                if (representations.stream().noneMatch(RepresentationMigration::returnValue)
                        && diagnostics.stream().noneMatch(diagnostic -> diagnostic.code().equals("INVALID_RETURN_VALUE_MIGRATION")
                                && targetKey.equals(diagnostic.method()))) {
                    diagnostics.add(problem("MISSING_RETURN_VALUE_MIGRATION", location,
                            "long -> object requires a returns declaration"));
                }
            } else if (!PrimitiveConversions.isNumeric(originalReturn) || !PrimitiveConversions.isNumeric(implementationReturn)) {
                diagnostics.add(problem("RETURN_TYPE_NOT_IMPLEMENTED", location,
                        originalReturn + " -> " + implementationReturn + " requires numeric primitive types or a long -> object declaration"));
            }
        }
        Type[] originalParameters = Type.getArgumentTypes(original.desc);
        Type[] newParameters = Type.getArgumentTypes(implementation.desc);
        if (originalParameters.length != newParameters.length) {
            diagnostics.add(problem("PARAMETER_COUNT_MISMATCH", location, original.desc + " -> " + implementation.desc));
            return;
        }
        for (int index = 0; index < originalParameters.length; index++) {
            int parameter = index;
            if (representations.stream().noneMatch(value -> value.parameter() == parameter)
                    && !PrimitiveConversions.isSupported(originalParameters[index], newParameters[index])) {
                diagnostics.add(new Diagnostic("PARAMETER_CONVERSION_NOT_IMPLEMENTED", location, -1, index,
                        originalParameters[index] + " -> " + newParameters[index]));
            }
        }
        if (!matchingName) {
            diagnostics.add(problem("MIGRATION_ALIAS_NOT_IMPLEMENTED", location, original.name));
        }
        if ((implementation.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0 || implementation.instructions.size() == 0) {
            diagnostics.add(problem("MISSING_IMPLEMENTATION", location, implementation.name));
        }
        validateMigrationDispatch(target, original, location, hierarchy, diagnostics);
    }

    static void validateMigrationDispatch(ClassNode target, MethodNode original, MethodKey location,
            ClassHierarchy hierarchy, List<Diagnostic> diagnostics) {
        boolean fixedDispatch = (original.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL)) != 0
                || (target.access & Opcodes.ACC_FINAL) != 0;
        if (!fixedDispatch || (target.access & Opcodes.ACC_INTERFACE) != 0) {
            diagnostics.add(problem("VIRTUAL_DISPATCH_NOT_IMPLEMENTED", location, original.name));
        }
        try {
            if ((original.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0
                    && hierarchy.hasInheritedMethod(target, original.name, original.desc)) {
                diagnostics.add(problem("OVERRIDE_CHAIN_NOT_IMPLEMENTED", location, original.name));
            }
        } catch (IllegalArgumentException failure) {
            diagnostics.add(problem("MISSING_HIERARCHY", location, failure.getMessage()));
        }
    }

    private static void validateFinalIdentities(Map<String, ClassNode> targets, List<OverwriteBinding> bindings,
            List<Diagnostic> diagnostics) {
        Map<MethodKey, OverwriteBinding> originals = new LinkedHashMap<>();
        Map<MethodKey, Integer> replacements = new LinkedHashMap<>();
        for (OverwriteBinding binding : bindings) {
            originals.putIfAbsent(binding.original(), binding);
            replacements.merge(binding.replacement(), 1, Integer::sum);
        }
        for (OverwriteBinding binding : bindings) {
            if (!binding.migrates() || replacements.get(binding.replacement()) > 1) continue;
            MethodKey replacement = binding.replacement();
            if (ClassFiles.findMethod(targets.get(replacement.owner()), replacement.name(), replacement.descriptor()) == null) continue;
            OverwriteBinding previous = originals.get(replacement);
            if (previous == null) {
                diagnostics.add(problem("SIGNATURE_COLLISION", binding.declaration().source(), replacement.toString()));
            } else {
                diagnostics.add(problem("METHOD_IDENTITY_REUSE_NOT_IMPLEMENTED", binding.declaration().source(),
                        binding.original() + " -> " + replacement + " reuses original identity of "
                                + previous.declaration().source() + " -> " + previous.replacement()));
            }
        }
    }

    private static int visibility(int access) {
        if ((access & Opcodes.ACC_PUBLIC) != 0) {
            return 3;
        }
        if ((access & Opcodes.ACC_PROTECTED) != 0) {
            return 2;
        }
        return (access & Opcodes.ACC_PRIVATE) == 0 ? 1 : 0;
    }

    private static boolean validDescriptor(String descriptor) {
        try {
            Type[] parameters = Type.getArgumentTypes(descriptor);
            Type result = Type.getReturnType(descriptor);
            return result.getSort() != Type.METHOD
                    && java.util.Arrays.stream(parameters).allMatch(type -> type.getSort() != Type.VOID && type.getSort() != Type.METHOD)
                    && descriptor.equals(Type.getMethodDescriptor(result, parameters));
        } catch (RuntimeException failure) {
            return false;
        }
    }

    private static List<String> targetNames(AnnotationNode annotation) {
        List<String> names = new ArrayList<>();
        Object classTargets = ClassFiles.value(annotation, "value", List.of());
        if (classTargets instanceof Collection<?> values) {
            values.forEach(value -> names.add(((Type) value).getInternalName()));
        }
        Object stringTargets = ClassFiles.value(annotation, "targets", List.of());
        if (stringTargets instanceof Collection<?> values) {
            values.forEach(value -> names.add(((String) value).replace('.', '/')));
        }
        return names.stream().distinct().toList();
    }

    private static Diagnostic problem(String code, MethodKey method, String message) {
        return new Diagnostic(code, method, -1, -1, message);
    }
}
