package love.crysh.mixinta.analysis;

import love.crysh.mixinta.analysis.container.ContainerContract;
import love.crysh.mixinta.analysis.container.ContainerAnalysis;
import love.crysh.mixinta.analysis.declaration.ContainerRuleReader;
import love.crysh.mixinta.analysis.declaration.Migration;
import love.crysh.mixinta.analysis.declaration.ParameterRewriteBinding;
import love.crysh.mixinta.bytecode.InputSymbols;
import love.crysh.mixinta.bytecode.MethodLinkage;
import love.crysh.mixinta.analysis.declaration.OverwriteBinding;
import love.crysh.mixinta.analysis.declaration.MixinAnnotations;
import love.crysh.mixinta.analysis.declaration.RepresentationMigration;
import love.crysh.mixinta.analysis.declaration.RepresentationRuleReader;
import love.crysh.mixinta.analysis.plan.CallSite;
import love.crysh.mixinta.analysis.plan.ReturnSite;
import love.crysh.mixinta.analysis.plan.RepresentationPlan;
import love.crysh.mixinta.analysis.plan.MethodOverwritePlan;
import love.crysh.mixinta.analysis.plan.ParameterRewritePlan;
import love.crysh.mixinta.analysis.plan.MethodBodyProjection;
import love.crysh.mixinta.analysis.representation.RepresentationBatch;
import love.crysh.mixinta.analysis.representation.MethodBodyRewriteAnalyzer;
import love.crysh.mixinta.analysis.representation.PrimitiveMethodBodyAnalyzer;
import love.crysh.mixinta.analysis.representation.PrimitiveReturnContainerPlanner;
import love.crysh.mixinta.analysis.plan.RepresentationPlanMerger;
import love.crysh.mixinta.bytecode.ClassByteSource;
import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.diagnostic.TypedOverwriteException;
import love.crysh.mixinta.model.InstructionLocation;
import love.crysh.mixinta.model.MethodKey;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * mixins 的返回值用于后续 Mixin 处理。
 * analyze 接收 Mixin 后物理快照，核对后在副本上构建最终存活方法视图。
 */
public final class PreparedOverwrites {
    private final Map<String, byte[]> originals;
    private final Map<String, byte[]> mixins;
    private final List<Migration> migrations;
    private final List<ParameterRewriteBinding> parameterRewrites;
    private final List<OverwriteBinding> bindings;
    private final ClassByteSource resources;
    private final Set<MethodKey> finalizedMethods;
    private final Set<MethodKey> introducedDefaultMethods;

    PreparedOverwrites(Map<String, byte[]> originals, Map<String, byte[]> mixins,
            List<OverwriteBinding> bindings, List<Migration> migrations,
            List<ParameterRewriteBinding> parameterRewrites, ClassByteSource resources) {
        this.originals = ClassFiles.snapshot(originals);
        this.mixins = ClassFiles.snapshot(mixins);
        this.migrations = List.copyOf(migrations);
        this.parameterRewrites = List.copyOf(parameterRewrites);
        this.bindings = List.copyOf(bindings);
        this.resources = resources;
        Map<String, ClassNode> targetNodes = new HashMap<>();
        this.finalizedMethods = bindings.stream().filter(binding -> {
            ClassNode owner = targetNodes.computeIfAbsent(binding.original().owner(), name -> ClassFiles.read(originals.get(name)));
            MethodNode original = ClassFiles.findMethod(owner, binding.original().name(), binding.original().descriptor());
            return (owner.access & Opcodes.ACC_FINAL) == 0 && requiresFinalOverrideCheck(binding, original);
        }).map(OverwriteBinding::replacement).collect(java.util.stream.Collectors.toUnmodifiableSet());
        this.introducedDefaultMethods = bindings.stream().filter(binding -> {
            ClassNode owner = targetNodes.computeIfAbsent(binding.original().owner(), name -> ClassFiles.read(originals.get(name)));
            MethodNode original = ClassFiles.findMethod(owner, binding.original().name(), binding.original().descriptor());
            return (owner.access & Opcodes.ACC_INTERFACE) != 0
                    && (binding.access() & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE | Opcodes.ACC_ABSTRACT)) == 0
                    && (original.access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_ABSTRACT)) != 0;
        }).map(OverwriteBinding::replacement).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    public Map<String, byte[]> mixins() {
        return ClassFiles.snapshot(mixins);
    }

    public boolean hasMigrations() {
        return !migrations.isEmpty();
    }

    public boolean hasOverwrites() { return !bindings.isEmpty(); }

    public List<OverwriteBinding> bindings() { return bindings; }

    public List<ParameterRewriteBinding> parameterRewrites() { return parameterRewrites; }

    /** 返回新增或扩大的实例 final 约束，运行时须检查完整候选输入及迟到定义。 */
    public Set<MethodKey> finalizedMethods() { return finalizedMethods; }

    /** 返回新增的接口 default，运行时须核对实现类及迟到定义的派发冲突。 */
    public Set<MethodKey> introducedDefaultMethods() { return introducedDefaultMethods; }

    public boolean hasRepresentationMigrations() {
        return migrations.stream().anyMatch(migration -> !migration.representations().isEmpty());
    }

    public TransformationPlan analyze(Map<String, byte[]> afterMixins) {
        return analyze(afterMixins, new AnalysisMetrics());
    }

    public TransformationPlan analyze(Map<String, byte[]> afterMixins, AnalysisMetrics metrics) {
        Map<String, byte[]> snapshot = ClassFiles.snapshot(afterMixins);
        List<Diagnostic> diagnostics = new ArrayList<>();
        Map<String, ClassNode> nodes = AnalysisClassReader.readAll(snapshot, diagnostics);
        metrics.count(AnalysisMetrics.Count.AVAILABLE_METHODS, nodes.values().stream().mapToLong(node -> node.methods.size()).sum());
        Map<String, ClassNode> originalNodes = AnalysisClassReader.readAll(originals, diagnostics);
        for (String name : originals.keySet()) {
            if (!nodes.containsKey(name)) {
                diagnostics.add(new Diagnostic("MISSING_INPUT_CLASS", null, -1, -1, name));
            }
        }
        for (OverwriteBinding binding : bindings) validateMergedMethods(binding, nodes, originalNodes, diagnostics);
        TypedOverwriteException.throwIfErrors(diagnostics);
        ClassHierarchy inputHierarchy = new ClassHierarchy(nodes, resources);
        for (OverwriteBinding binding : bindings) {
            if (!binding.migrates()) continue;
            ClassNode owner = nodes.get(binding.original().owner());
            MethodNode original = ClassFiles.findMethod(owner, binding.original().name(), binding.original().descriptor());
            TypedOverwriteAnalyzer.validateMigrationDispatch(owner, original, binding.original(), inputHierarchy, diagnostics);
        }
        for (ParameterRewriteBinding binding : parameterRewrites) {
            ClassNode owner = nodes.get(binding.original().owner());
            MethodNode original = owner == null ? null
                    : ClassFiles.findMethod(owner, binding.original().name(), binding.original().descriptor());
            if (original != null) TypedOverwriteAnalyzer.validateMigrationDispatch(owner, original, binding.declaration(), inputHierarchy, diagnostics);
        }
        TypedOverwriteException.throwIfErrors(diagnostics);
        Map<MethodKey, MethodKey> identities = new HashMap<>();
        bindings.forEach(binding -> {
            identities.put(binding.original(), binding.replacement());
            identities.put(binding.staged(), binding.replacement());
        });
        parameterRewrites.forEach(binding -> {
            identities.put(binding.original(), binding.implementation());
            identities.put(binding.declaration(), binding.implementation());
        });
        InputSymbols inputSymbols = InputSymbols.freeze(nodes,
                migrations.stream().map(Migration::original).collect(java.util.stream.Collectors.toSet()), identities, inputHierarchy);
        inputSymbols.validateForms(identities.keySet(), inputHierarchy, diagnostics);
        TypedOverwriteException.throwIfErrors(diagnostics);
        // 保留待迁移方法体中的调用绑定，普通覆盖安装后旧目标声明会被删除。
        InputSymbols bodySymbols = parameterRewrites.isEmpty() ? InputSymbols.empty()
                : InputSymbols.freeze(nodes, Set.of(), identities, inputHierarchy);
        MethodOverwritePlan methodOverwrites = new MethodOverwritePlan(bindings);
        Set<String> overwrites = new java.util.LinkedHashSet<>(methodOverwrites.apply(nodes, resources));
        List<ParameterRewritePlan> parameterPlans = new ArrayList<>();
        Map<MethodKey, Migration> bodyTargets = new HashMap<>();
        migrations.forEach(migration -> bodyTargets.put(migration.original(), migration));
        for (ParameterRewriteBinding binding : parameterRewrites) {
            boolean numericRewrite = hasNumericSignatureChange(binding);
            boolean referenceRewrite = hasReferenceSignatureChange(binding);
            ParameterRewritePlan numericPlan = numericRewrite
                    ? PrimitiveMethodBodyAnalyzer.analyze(binding, nodes, bodyTargets, bodySymbols,
                            inputHierarchy, diagnostics)
                    : null;
            ParameterRewritePlan referencePlan = referenceRewrite
                    ? MethodBodyRewriteAnalyzer.analyze(binding, nodes, bodyTargets, bodySymbols,
                            inputHierarchy, diagnostics)
                    : null;
            ParameterRewritePlan plan = numericPlan != null && referencePlan != null
                    ? mergeMixedParameterPlans(numericPlan, referencePlan, nodes, diagnostics)
                    : numericPlan != null ? numericPlan : referencePlan;
            if (plan != null) parameterPlans.add(plan);
        }
        TypedOverwriteException.throwIfErrors(diagnostics);
        Map<MethodKey, MethodBodyProjection> projections = new HashMap<>();
        for (ParameterRewritePlan plan : parameterPlans) {
            MethodBodyProjection projection = plan.apply(nodes, diagnostics);
            if (projection != null) projections.put(projection.implementation(), projection);
            overwrites.add(plan.binding().original().owner());
        }
        TypedOverwriteException.throwIfErrors(diagnostics);
        ProjectedDiagnostics projectedDiagnostics = new ProjectedDiagnostics(projections);
        ClassHierarchy hierarchy = new ClassHierarchy(nodes, resources);
        java.util.function.BiConsumer<MethodKey, MethodKey> finalConflict = (child, ancestor) -> {
            Diagnostic conflict = problem("FINAL_OVERRIDE_CONFLICT", child, -1, "Overrides final method " + ancestor);
            if (!diagnostics.contains(conflict)) diagnostics.add(conflict);
        };
        for (OverwriteBinding binding : bindings) {
            try {
                MethodLinkage.inspectFinalAncestors(binding.replacement(), hierarchy, finalConflict);
            } catch (IllegalArgumentException failure) {
                diagnostics.add(problem("MISSING_HIERARCHY", binding.replacement(), -1, failure.getMessage()));
            }
        }
        for (ClassNode node : nodes.values()) {
            try {
                MethodLinkage.inspectFinalOverrides(node, finalizedMethods, hierarchy, finalConflict);
                MethodLinkage.inspectDefaultConflicts(node, introducedDefaultMethods, hierarchy, (receiver, defaults) ->
                        diagnostics.add(problem("DEFAULT_METHOD_CONFLICT", receiver, -1, "Conflicting default methods " + defaults)),
                        (receiver, selected) -> diagnostics.add(problem("DEFAULT_METHOD_ACCESS_CONFLICT", receiver, -1,
                                "Selected class method " + selected + " must be public for interface default dispatch")),
                        (receiver, selected) -> diagnostics.add(problem("DEFAULT_METHOD_ABSTRACT_CONFLICT", receiver, -1,
                                "Selected abstract methods " + selected + " require a concrete implementation for interface default dispatch")));
            } catch (IllegalArgumentException failure) {
                diagnostics.add(problem("MISSING_HIERARCHY", null, -1, failure.getMessage()));
            }
        }
        projectedDiagnostics.throwIfErrors(diagnostics);
        ClassHierarchy outputHierarchy = hierarchy;
        Map<MethodKey, Migration> referenceTargets = new HashMap<>();
        migrations.stream().filter(migration -> !migration.representations().isEmpty())
                .forEach(migration -> referenceTargets.put(migration.original(), migration));
        Map<MethodKey, ContainerContract> containerContracts = new HashMap<>();
        for (Migration migration : migrations) {
            for (RepresentationMigration representation : migration.representations()) {
                for (ContainerContract definition : representation.containers()) {
                    try {
                        ContainerRuleReader.validate(definition.method(), definition.summary(), outputHierarchy);
                        ContainerContract previous = containerContracts.putIfAbsent(definition.method(), definition);
                        if (previous != null && !previous.equals(definition)) {
                            throw new IllegalArgumentException("Conflicting container contracts " + previous.id() + " and " + definition.id());
                        }
                        if (migrations.stream().anyMatch(other -> other.original().equals(definition.method())
                                || other.implementation().equals(definition.method()))) {
                            throw new IllegalArgumentException("Container rule overlaps a TypedOverwrite target " + definition.method());
                        }
                    } catch (RuntimeException failure) {
                        diagnostics.add(new Diagnostic("CONTAINER_RULE_CONFLICT", representation.target(), -1,
                                representation.parameter(), definition.id() + " version=" + definition.version() + " " + failure.getMessage()));
                    }
                }
            }
        }
        for (ContainerContract definition : containerContracts.values()) {
            ClassNode owner = nodes.get(definition.method().owner());
            MethodNode method = owner == null ? null : ClassFiles.findMethod(owner, definition.method().name(), definition.method().descriptor());
            if (method == null) continue;
            for (AbstractInsnNode instruction : method.instructions) {
                if (!(instruction instanceof MethodInsnNode call)) continue;
                Migration migration = PrimitiveCallAnalyzer.findMigration(call.owner, call.name, call.desc, call.getOpcode(), call.itf, referenceTargets,
                        inputSymbols, outputHierarchy, definition.method(), -1, diagnostics);
                if (migration != null) {
                    diagnostics.add(new Diagnostic("CONTAINER_RULE_CONFLICT", definition.method(), -1, -1,
                            definition.id() + " contains a call requiring reference migration " + migration.original()));
                }
            }
        }
        projectedDiagnostics.throwIfErrors(diagnostics);
        Map<MethodKey, Migration> byTarget = new HashMap<>();
        List<RepresentationMigration> representations = new ArrayList<>();
        for (Migration migration : migrations) {
            byTarget.put(migration.original(), migration);
            if (!migration.representations().isEmpty()) {
                List<RepresentationMigration> resolved = migration.representations().stream()
                        .map(value -> RepresentationRuleReader.resolve(value, nodes, diagnostics)).toList();
                representations.addAll(resolved);
            }
        }
        projectedDiagnostics.throwIfErrors(diagnostics);
        List<RepresentationPlan> representationPlans = new ArrayList<>();
        if (!representations.isEmpty()) {
            var batch = RepresentationBatch.analyze(representations, nodes, byTarget, inputSymbols, hierarchy, metrics);
            diagnostics.addAll(batch.diagnostics());
            batch.plan().ifPresent(representationPlans::add);
        }
        List<CallSite> calls = new ArrayList<>();
        List<ReturnSite> returns = new ArrayList<>();
        for (ClassNode node : nodes.values()) {
            for (MethodNode method : node.methods) {
                MethodKey caller = new MethodKey(node.name, method.name, method.desc);
                PrimitiveCallAnalyzer.analyzeMethod(caller, method, byTarget, inputSymbols, hierarchy, calls, returns, diagnostics);
            }
        }
        if (returns.stream().anyMatch(result -> !result.boxingCalls().isEmpty())) {
            var containerGroups = ContainerAnalysis.analyzeAll(nodes, Set.of(), inputSymbols, hierarchy,
                    List.of(containerContracts.values()), metrics);
            var containerAnalysis = containerGroups.get(Set.copyOf(containerContracts.values()));
            if (containerAnalysis == null) {
                diagnostics.add(new Diagnostic("UNRESOLVED_PRIMITIVE_RETURN_CONTAINER", null, -1, -1,
                        "Primitive return container analysis did not produce its contract group"));
            } else {
                var primitiveContainerPlan = PrimitiveReturnContainerPlanner.plan(containerAnalysis, returns, hierarchy);
                diagnostics.addAll(primitiveContainerPlan.diagnostics());
                if (!primitiveContainerPlan.plan().signatureRewrites().isEmpty()
                        || !primitiveContainerPlan.plan().edits().isEmpty()) {
                    representationPlans.add(primitiveContainerPlan.plan());
                }
                if (!representationPlans.isEmpty()) {
                    var merged = RepresentationPlanMerger.merge(representationPlans, nodes);
                    merged.conflicts().forEach(conflict -> diagnostics.add(new Diagnostic(conflict.code(),
                            conflict.location().method(), conflict.location().instruction(), -1, conflict.message())));
                    if (merged.plan().isPresent()) {
                        representationPlans.clear();
                        representationPlans.add(merged.plan().orElseThrow());
                    }
                }
            }
        }
        projectedDiagnostics.throwIfErrors(diagnostics);
        validateLocalCapacity(nodes, representationPlans, calls, returns, diagnostics);
        projectedDiagnostics.throwIfErrors(diagnostics);
        return new TransformationPlan(snapshot, migrations, calls, returns, representationPlans,
                parameterPlans, projections, methodOverwrites, overwrites, resources);
    }

    private static void validateLocalCapacity(Map<String, ClassNode> classes, List<RepresentationPlan> plans,
            List<CallSite> calls, List<ReturnSite> returns, List<Diagnostic> diagnostics) {
        Map<MethodKey, Integer> required = new HashMap<>();
        Set<InstructionLocation> adaptedCalls = plans.stream().flatMap(plan -> plan.arguments().stream())
                .map(RepresentationPlan.Argument::location).collect(java.util.stream.Collectors.toSet());
        for (RepresentationPlan plan : plans) {
            RepresentationPlanMerger.temporaryLocals(plan, classes)
                    .forEach((key, count) -> required.merge(key, count, Integer::sum));
        }
        Map<MethodKey, Integer> argumentSlots = new HashMap<>();
        for (CallSite call : calls) {
            if (adaptedCalls.contains(new InstructionLocation(call.caller(), call.instruction()))) continue;
            int slots = Arrays.stream(Type.getArgumentTypes(call.migration().original().descriptor()))
                    .mapToInt(Type::getSize).sum();
            argumentSlots.merge(call.caller(), slots, Math::max);
        }
        argumentSlots.forEach((key, count) -> required.merge(key, count, Integer::sum));
        for (ReturnSite result : returns) {
            if (!result.stores().isEmpty()) required.merge(result.caller(),
                    Type.getReturnType(result.migration().implementation().descriptor()).getSize(), Integer::sum);
        }
        required.forEach((key, count) -> {
            MethodNode method = ClassFiles.findMethod(classes.get(key.owner()), key.name(), key.descriptor());
            if ((long) method.maxLocals + count > 65535) {
                diagnostics.add(problem("LOCAL_VARIABLE_LIMIT", key, -1, "Combined transformation temporaries exceed max_locals"));
            }
        });
    }

    private void validateMergedMethods(OverwriteBinding binding, Map<String, ClassNode> nodes,
            Map<String, ClassNode> originalNodes, List<Diagnostic> diagnostics) {
        MethodKey key = binding.original();
        ClassNode owner = nodes.get(key.owner());
        if (owner == null) {
            return;
        }
        MethodNode original = ClassFiles.findMethod(owner, key.name(), key.descriptor());
        MethodKey implementationKey = binding.staged();
        MethodNode implementation = ClassFiles.findMethod(owner, implementationKey.name(), implementationKey.descriptor());
        if (original == null) {
            diagnostics.add(problem("ORIGINAL_METHOD_MISSING", key, -1, "Original method is absent after Mixin processing"));
        } else {
            ClassNode baselineOwner = originalNodes.get(key.owner());
            MethodNode baseline = ClassFiles.findMethod(baselineOwner, key.name(), key.descriptor());
            boolean requiresFinalClass = binding.migrates()
                    && (baseline.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL)) == 0
                    || requiresFinalOverrideCheck(binding, baseline);
            if (requiresFinalClass && (baselineOwner.access & Opcodes.ACC_FINAL) != 0 && (owner.access & Opcodes.ACC_FINAL) == 0) {
                diagnostics.add(problem("TARGET_CHANGED_AFTER_PREPARATION", key, -1,
                        "Target class " + owner.name + " lost the final guarantee required by prepared dispatch constraints"));
            }
            if (ClassFiles.annotation(original.visibleAnnotations, MixinAnnotations.FINAL) != null) {
                diagnostics.add(problem("FINAL_TARGET", key, -1, "Parameter migration conflicts with @Final"));
            }
            if (ClassFiles.annotation(original.visibleAnnotations, MixinAnnotations.MERGED) != null
                    || baseline.access != original.access
                    || !Arrays.equals(body(baseline), body(original))) {
                diagnostics.add(problem("TARGET_CHANGED_AFTER_PREPARATION", key, -1,
                        "The original method was modified before TypedOverwrite installation"));
            }
        }
        if (implementation == null
                || ClassFiles.annotation(implementation.visibleAnnotations, MixinAnnotations.TYPED_OVERWRITE) == null) {
            diagnostics.add(problem("IMPLEMENTATION_MISSING", implementationKey, -1,
                    "The prepared typed implementation must be merged before analysis"));
            return;
        }
        int access = binding.installationAccess(implementation.access);
        int structure = Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED | Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL;
        if ((access & structure) != (binding.access() & structure)) {
            diagnostics.add(problem("IMPLEMENTATION_ACCESS_CHANGED", implementationKey, -1,
                    "Merged implementation changes declared access or dispatch flags: expected="
                            + binding.access() + " actual=" + access));
        }
        if ((implementation.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0 || implementation.instructions.size() == 0) {
            diagnostics.add(problem("MISSING_IMPLEMENTATION", implementationKey, -1,
                    "Merged implementation must have a concrete method body"));
        }
        if ((owner.access & Opcodes.ACC_INTERFACE) != 0 && (access & (Opcodes.ACC_SYNCHRONIZED | Opcodes.ACC_FINAL)) != 0) {
            diagnostics.add(problem("INVALID_IMPLEMENTATION_ACCESS", implementationKey, -1,
                    "Interface methods cannot be final or synchronized"));
        }
    }

    private static boolean requiresFinalOverrideCheck(OverwriteBinding binding, MethodNode original) {
        int access = binding.access();
        int visibility = Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED | Opcodes.ACC_PRIVATE;
        return (access & Opcodes.ACC_FINAL) != 0 && (access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0
                && ((original.access & Opcodes.ACC_FINAL) == 0 || binding.migrates()
                    || (original.access & visibility) != (access & visibility));
    }

    private static byte[] body(MethodNode method) {
        MethodNode copy = new MethodNode(Opcodes.ASM9, 0, "body", method.desc, null, null);
        method.accept(copy);
        copy.access = 0;
        copy.name = "body";
        copy.signature = null;
        copy.exceptions.clear();
        copy.visibleAnnotations = null;
        copy.invisibleAnnotations = null;
        copy.visibleTypeAnnotations = null;
        copy.invisibleTypeAnnotations = null;
        copy.visibleParameterAnnotations = null;
        copy.invisibleParameterAnnotations = null;
        copy.visibleLocalVariableAnnotations = null;
        copy.invisibleLocalVariableAnnotations = null;
        copy.localVariables = null;
        copy.parameters = null;
        copy.attrs = null;
        copy.maxLocals = 0;
        copy.maxStack = 0;
        for (AbstractInsnNode instruction : copy.instructions.toArray()) {
            if (instruction instanceof FrameNode || instruction instanceof LineNumberNode) {
                copy.instructions.remove(instruction);
            }
        }
        ClassNode container = new ClassNode();
        container.version = Opcodes.V25;
        container.access = Opcodes.ACC_PUBLIC;
        container.name = "MethodBody";
        container.superName = "java/lang/Object";
        container.methods.add(copy);
        return ClassFiles.write(container);
    }

    private static Diagnostic problem(String code, MethodKey method, int instruction, String message) {
        return new Diagnostic(code, method, instruction, -1, message);
    }

    private static ParameterRewritePlan mergeMixedParameterPlans(ParameterRewritePlan numeric,
            ParameterRewritePlan reference, Map<String, ClassNode> classes, List<Diagnostic> diagnostics) {
        MethodKey method = numeric.binding().original();
        Map<Integer, Type> localAccesses = mergeByKey(numeric.localAccesses(), reference.localAccesses(),
                "MIXED_REWRITE_LOCAL_TYPE_CONFLICT", method, diagnostics);
        Map<Integer, Type> increments = mergeByKey(numeric.increments(), reference.increments(),
                "MIXED_REWRITE_LOCAL_TYPE_CONFLICT", method, diagnostics);
        Map<Integer, MethodKey> returnEncoders = mergeByKey(numeric.returnEncoders(), reference.returnEncoders(),
                "MIXED_REWRITE_RETURN_CONFLICT", method, diagnostics);
        Map<Integer, List<Type>> sourceInputs = mergeByKey(numeric.sourceInputs(), reference.sourceInputs(),
                "MIXED_REWRITE_CALL_CONFLICT", method, diagnostics);
        Map<Integer, ParameterRewritePlan.Invocation> invocationsByIndex = new java.util.LinkedHashMap<>();
        numeric.invocations().forEach(invocation -> invocationsByIndex.put(invocation.instruction(), invocation));
        for (ParameterRewritePlan.Invocation invocation : reference.invocations()) {
            ParameterRewritePlan.Invocation previous = invocationsByIndex.putIfAbsent(invocation.instruction(), invocation);
            if (previous == null) {
                continue;
            } else if (!previous.equals(invocation)) {
                diagnostics.add(problem("MIXED_REWRITE_CALL_CONFLICT", method, invocation.instruction(),
                        previous.replacement() + " conflicts with " + invocation.replacement()));
            }
        }
        List<ParameterRewritePlan.LocalRange> localRanges = mergeLocalRanges(numeric.localRanges(),
                reference.localRanges(), method, diagnostics);
        var mergedOperations = RepresentationPlanMerger.merge(
                List.of(numeric.operations(), reference.operations()), classes);
        mergedOperations.conflicts().forEach(conflict -> diagnostics.add(problem(conflict.code(),
                conflict.location().method(), conflict.location().instruction(), conflict.message())));
        if (diagnostics.stream().anyMatch(diagnostic -> diagnostic.method() != null
                && diagnostic.method().equals(method)
                && diagnostic.code().startsWith("MIXED_REWRITE_")) || mergedOperations.plan().isEmpty()) {
            return null;
        }
        MethodNode target = ClassFiles.findMethod(classes.get(method.owner()), method.name(), method.descriptor());
        int baseLocals = target.maxLocals
                + ParameterRewritePlan.entrySlots(target.access, numeric.binding().implementation().descriptor());
        int referenceTemporaries = Math.max(0, reference.requiredLocals() - baseLocals);
        int requiredLocals = numeric.requiredLocals() + referenceTemporaries;
        if (requiredLocals > 65535) {
            diagnostics.add(problem("LOCAL_VARIABLE_LIMIT", method, -1,
                    "Combined parameter rewrite requires " + requiredLocals + " local slots"));
            return null;
        }
        return new ParameterRewritePlan(numeric.binding(), localAccesses, localRanges,
                union(numeric.referenceReturns(), reference.referenceReturns()), returnEncoders,
                List.copyOf(invocationsByIndex.values()),
                sourceInputs, mergedOperations.plan().orElseThrow(), numeric.localSlots(),
                numeric.primitiveOperations(), increments, numeric.instructionCount(), requiredLocals);
    }

    private static List<ParameterRewritePlan.LocalRange> mergeLocalRanges(
            List<ParameterRewritePlan.LocalRange> first, List<ParameterRewritePlan.LocalRange> second,
            MethodKey method, List<Diagnostic> diagnostics) {
        List<ParameterRewritePlan.LocalRange> result = new ArrayList<>(first);
        for (ParameterRewritePlan.LocalRange candidate : second) {
            ParameterRewritePlan.LocalRange merged = candidate;
            for (int index = 0; index < result.size(); index++) {
                ParameterRewritePlan.LocalRange existing = result.get(index);
                if (existing.entry() != merged.entry()
                        || existing.end() < merged.start() || merged.end() < existing.start()) continue;
                if (!existing.type().equals(merged.type())) {
                    diagnostics.add(problem("MIXED_REWRITE_LOCAL_TYPE_CONFLICT", method, merged.start(),
                            "Local variable entry " + merged.entry() + " requires both "
                                    + existing.type() + " and " + merged.type()));
                    merged = null;
                    break;
                }
                merged = new ParameterRewritePlan.LocalRange(merged.entry(),
                        Math.min(existing.start(), merged.start()), Math.max(existing.end(), merged.end()), merged.type());
                result.remove(index--);
            }
            if (merged != null) result.add(merged);
        }
        return List.copyOf(result);
    }

    private static <T> Map<Integer, T> mergeByKey(Map<Integer, T> first, Map<Integer, T> second,
            String code, MethodKey method, List<Diagnostic> diagnostics) {
        Map<Integer, T> result = new HashMap<>(first);
        second.forEach((index, value) -> {
            T previous = result.putIfAbsent(index, value);
            if (previous != null && !previous.equals(value)) {
                diagnostics.add(problem(code, method, index, previous + " conflicts with " + value));
            }
        });
        return Map.copyOf(result);
    }

    private static <T> Set<T> union(Set<T> first, Set<T> second) {
        Set<T> result = new java.util.LinkedHashSet<>(first);
        result.addAll(second);
        return Set.copyOf(result);
    }

    private static boolean hasNumericSignatureChange(ParameterRewriteBinding binding) {
        Type[] oldParameters = Type.getArgumentTypes(binding.original().descriptor());
        Type[] newParameters = Type.getArgumentTypes(binding.implementation().descriptor());
        for (int index = 0; index < oldParameters.length; index++) {
            if (!oldParameters[index].equals(newParameters[index])
                    && love.crysh.mixinta.bytecode.PrimitiveConversions.isNumeric(oldParameters[index])
                    && love.crysh.mixinta.bytecode.PrimitiveConversions.isNumeric(newParameters[index])) return true;
        }
        Type oldReturn = Type.getReturnType(binding.original().descriptor());
        Type newReturn = Type.getReturnType(binding.implementation().descriptor());
        return !oldReturn.equals(newReturn)
                && love.crysh.mixinta.bytecode.PrimitiveConversions.isNumeric(oldReturn)
                && love.crysh.mixinta.bytecode.PrimitiveConversions.isNumeric(newReturn);
    }

    private static boolean hasReferenceSignatureChange(ParameterRewriteBinding binding) {
        Type[] oldParameters = Type.getArgumentTypes(binding.original().descriptor());
        Type[] newParameters = Type.getArgumentTypes(binding.implementation().descriptor());
        for (int index = 0; index < oldParameters.length; index++) {
            if (!oldParameters[index].equals(newParameters[index])
                    && oldParameters[index].equals(Type.LONG_TYPE)
                    && newParameters[index].getSort() == Type.OBJECT) return true;
        }
        return Type.getReturnType(binding.original().descriptor()).equals(Type.LONG_TYPE)
                && Type.getReturnType(binding.implementation().descriptor()).getSort() == Type.OBJECT;
    }
}
