package love.crysh.mixinta.analysis.representation;

import love.crysh.mixinta.analysis.declaration.Migration;
import love.crysh.mixinta.analysis.declaration.ParameterRewriteBinding;
import love.crysh.mixinta.analysis.declaration.RuleHelperResolver;
import love.crysh.mixinta.anno.TypeRule;
import love.crysh.mixinta.analysis.flow.MethodFlow;
import love.crysh.mixinta.analysis.flow.OriginValue;
import love.crysh.mixinta.analysis.plan.ParameterRewritePlan;
import love.crysh.mixinta.analysis.plan.RepresentationPlan;
import love.crysh.mixinta.analysis.plan.MethodBodyEdits;
import love.crysh.mixinta.analysis.plan.ParameterRewritePlanner;
import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.bytecode.InputSymbols;
import love.crysh.mixinta.bytecode.PrimitiveConversions;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.model.InstructionLocation;
import love.crysh.mixinta.model.MethodKey;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.MultiANewArrayInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 分析方法体内的数值表示，并将迁移沿局部变量与装箱边界传播。 */
public final class PrimitiveMethodBodyAnalyzer {
    private final ParameterRewriteBinding binding;
    private final MethodNode method;
    private final MethodFlow flow;
    private final ClassHierarchy hierarchy;
    private final List<Diagnostic> diagnostics;
    private final Map<AbstractInsnNode, Type> types = new IdentityHashMap<>();
    private final Set<AbstractInsnNode> migrated = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<AbstractInsnNode> unknownTypes = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<Integer, Migration> calls = new LinkedHashMap<>();
    private final Map<Integer, MethodKey> resolvedCalls = new LinkedHashMap<>();
    private final Map<Integer, MethodKey> ruleCalls = new LinkedHashMap<>();
    private final Map<Integer, MethodKey> sourceCalls = new LinkedHashMap<>();
    private final Map<Integer, Type> returnDemands = new LinkedHashMap<>();
    private final Map<Integer, Type> parameterDemands = new LinkedHashMap<>();
    private final Map<Integer, Set<MethodKey>> ambiguousRules = new LinkedHashMap<>();
    private final List<ParameterRewritePlan.PrimitiveOperation> operations = new ArrayList<>();
    private final Map<Integer, Type> localAccesses = new LinkedHashMap<>();
    private final Map<Integer, Type> increments = new LinkedHashMap<>();
    private final List<RepresentationPlan.Argument> arguments = new ArrayList<>();
    private final List<ParameterRewritePlan.Invocation> invocations = new ArrayList<>();
    private final Set<Diagnostic> issues = new LinkedHashSet<>();

    private PrimitiveMethodBodyAnalyzer(ParameterRewriteBinding binding, MethodNode method,
            ClassHierarchy hierarchy, List<Diagnostic> diagnostics, MethodFlow flow) {
        this.binding = binding;
        this.method = method;
        this.flow = flow;
        this.hierarchy = hierarchy;
        this.diagnostics = diagnostics;
    }

    public static ParameterRewritePlan analyze(ParameterRewriteBinding binding, Map<String, ClassNode> classes,
            Map<MethodKey, Migration> migrations, InputSymbols symbols, ClassHierarchy hierarchy,
            List<Diagnostic> diagnostics) {
        return analyze(binding, classes, migrations, symbols, hierarchy, diagnostics, null);
    }

    public static ParameterRewritePlan analyze(ParameterRewriteBinding binding, Map<String, ClassNode> classes,
            Map<MethodKey, Migration> migrations, InputSymbols symbols, ClassHierarchy hierarchy,
            List<Diagnostic> diagnostics, SignatureFacts facts) {
        MethodBodyEdits edits = collect(binding, classes, migrations, symbols, hierarchy, diagnostics, facts);
        return edits == null ? null : ParameterRewritePlanner.build(binding, List.of(edits), classes, diagnostics, facts);
    }

    public static MethodBodyEdits collect(ParameterRewriteBinding binding, Map<String, ClassNode> classes,
            Map<MethodKey, Migration> migrations, InputSymbols symbols, ClassHierarchy hierarchy,
            List<Diagnostic> diagnostics, SignatureFacts facts) {
        var owner = classes.get(binding.original().owner());
        MethodNode method = owner == null ? null
                : ClassFiles.findMethod(owner, binding.original().name(), binding.original().descriptor());
        MethodNode placeholder = owner == null ? null
                : ClassFiles.findMethod(owner, binding.implementation().name(), binding.implementation().descriptor());
        if (method == null || !binding.synthetic() && placeholder == null) {
            diagnostics.add(new Diagnostic("PARAMETER_REWRITE_TARGET_NOT_FOUND", binding.original(), -1, -1,
                    "Original body and signature placeholder must both survive Mixin"));
            return null;
        }
        PrimitiveMethodBodyAnalyzer analyzer = new PrimitiveMethodBodyAnalyzer(binding, method, hierarchy, diagnostics,
                facts == null ? new MethodFlow(binding.original().owner(), method) : facts.flow());
        if (analyzer.flow.failure() != null) {
            diagnostics.add(new Diagnostic("INVALID_PARAMETER_REWRITE_FLOW", binding.original(), -1, -1,
                    analyzer.flow.failure().getMessage()));
            return null;
        }
        return analyzer.analyze(classes, migrations, symbols, facts);
    }

    private MethodBodyEdits analyze(Map<String, ClassNode> classes, Map<MethodKey, Migration> migrations,
            InputSymbols symbols, SignatureFacts facts) {
        int diagnosticStart = diagnostics.size();
        RuleAccess ruleAccess = new RuleAccess(binding.original(), classes, diagnostics);
        if (!binding.rules().isEmpty() && facts == null) {
            diagnostics.add(new Diagnostic("PRIMITIVE_ALGORITHM_RULE_NOT_IMPLEMENTED", binding.original(), -1, -1,
                    "Primitive TypeRule.ALGORITHM execution is not supported by the numeric method-body planner"));
        }
        initializeParameters();
        resolveCalls(migrations, symbols);
        if (facts != null) {
            types.putAll(facts.types());
            facts.calls().forEach((index, replacement) -> {
                MethodInsnNode call = (MethodInsnNode) flow.instruction(index);
                calls.put(index, new Migration(new MethodKey(call.owner, call.name, call.desc), ruleAccess.callable(replacement), Opcodes.ACC_STATIC, List.of()));
            });
            migrated.addAll(facts.migrated());
        }
        migrated.removeIf(origin -> !PrimitiveConversions.isNumeric(types.get(origin)));
        propagateTypes();
        planCalls(facts);
        planInstructions();
        for (Diagnostic issue : issues) diagnostics.add(issue);
        if (diagnostics.size() != diagnosticStart) return null;
        RepresentationPlan containerPlan = facts == null ? null : facts.containerPlan();
        if (facts != null) diagnostics.addAll(facts.containerDiagnostics());
        if (diagnostics.size() != diagnosticStart) return null;
        return new MethodBodyEdits(localAccesses, localRanges(), Set.of(), Map.of(), invocations,
                Map.of(), new RepresentationPlan(containerPlan == null ? List.of() : containerPlan.edits(), arguments,
                        containerPlan == null ? List.of() : containerPlan.locals(), ruleAccess.bridges(), List.of(),
                        containerPlan == null ? List.of() : containerPlan.dependencies(),
                        containerPlan == null ? List.of() : containerPlan.methodSignatures(), List.of(),
                        containerPlan == null ? List.of() : containerPlan.signatureRewrites()), operations, increments);
    }

    /** 复用正式规划的数值传播，返回调用实参和返回来源上的迁移约束。 */
    public static SignatureFacts inferSignature(ParameterRewriteBinding binding, MethodNode method,
            Map<MethodKey, Migration> migrations, Set<MethodKey> unresolvedReturns, ClassHierarchy hierarchy,
            List<Diagnostic> diagnostics) {
        return inferSignature(binding, method, migrations, unresolvedReturns, hierarchy, diagnostics, Map.of());
    }

    public static SignatureFacts inferSignature(ParameterRewriteBinding binding, MethodNode method,
            Map<MethodKey, Migration> migrations, Set<MethodKey> unresolvedReturns, ClassHierarchy hierarchy,
            List<Diagnostic> diagnostics, Map<String, ClassNode> classes) {
        return inferSignature(binding, method, migrations, unresolvedReturns, hierarchy, diagnostics, classes,
                new MethodBodyContainerAnalysis(classes, Set.of(), hierarchy, new love.crysh.mixinta.analysis.AnalysisMetrics()));
    }

    public static SignatureFacts inferSignature(ParameterRewriteBinding binding, MethodNode method,
            Map<MethodKey, Migration> migrations, Set<MethodKey> unresolvedReturns, ClassHierarchy hierarchy,
            List<Diagnostic> diagnostics, Map<String, ClassNode> classes, MethodBodyContainerAnalysis containers) {
        PrimitiveMethodBodyAnalyzer analyzer = new PrimitiveMethodBodyAnalyzer(binding, method, hierarchy, diagnostics, containers.source(binding, method));
        if (analyzer.flow.failure() != null) {
            diagnostics.add(new Diagnostic("INVALID_PARAMETER_REWRITE_FLOW", binding.original(), -1, -1,
                    analyzer.flow.failure().getMessage()));
            return new SignatureFacts(analyzer.flow, Map.of(), Type.getReturnType(method.desc), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Set.of(),
                    new RepresentationPlan(List.of(), List.of(), List.of(), List.of(), List.of(), List.of()), List.of());
        }
        analyzer.initializeParameters();
        analyzer.resolveCalls(migrations, InputSymbols.empty());
        analyzer.resolvedCalls.forEach((index, selected) -> {
            if (unresolvedReturns.contains(selected)) analyzer.unknownTypes.add(analyzer.flow.instruction(index));
        });
        Set<List<Object>> states = new LinkedHashSet<>();
        boolean settled = false;
        while (states.add(List.of(Map.copyOf(analyzer.types), Map.copyOf(analyzer.ruleCalls),
                Map.copyOf(analyzer.returnDemands), Map.copyOf(analyzer.parameterDemands), Map.copyOf(analyzer.sourceCalls)))) {
            Map<AbstractInsnNode, Type> before = Map.copyOf(analyzer.types);
            Map<Integer, Type> beforeDemands = Map.copyOf(analyzer.returnDemands);
            Map<Integer, MethodKey> beforeCalls = Map.copyOf(analyzer.ruleCalls);
            Map<Integer, Type> beforeParameters = Map.copyOf(analyzer.parameterDemands);
            Map<Integer, MethodKey> beforeSources = Map.copyOf(analyzer.sourceCalls);
            analyzer.propagateTypes();
            analyzer.inferRules(classes);
            Set<AbstractInsnNode> proven = analyzer.migrated.stream().filter(origin -> {
                int index = analyzer.flow.indexOf(origin);
                return index < 0 || analyzer.ruleCalls.containsKey(index) || analyzer.sourceCalls.containsKey(index)
                        || analyzer.resolvedCalls.containsKey(index) && !analyzer.unknownTypes.contains(origin);
            }).collect(java.util.stream.Collectors.toSet());
            containers.propagate(binding, analyzer.flow, analyzer.types, analyzer.migrated, value -> analyzer.valueType(value, -1), analyzer.returnDemands, proven);
            if (before.equals(analyzer.types) && beforeDemands.equals(analyzer.returnDemands)
                    && beforeCalls.equals(analyzer.ruleCalls) && beforeParameters.equals(analyzer.parameterDemands)
                    && beforeSources.equals(analyzer.sourceCalls)) {
                settled = true;
                break;
            }
        }
        if (!settled) analyzer.issue("RECURSIVE_ANALYSIS_DID_NOT_CONVERGE", -1, -1, "Method-body rule states repeated");
        Map<Integer, Map<Integer, Type>> arguments = new LinkedHashMap<>();
        Type result = null;
        boolean migratedReturn = false;
        for (int index = 0; index < analyzer.flow.instructionCount(); index++) {
            if (!analyzer.flow.reachable(index)) continue;
            AbstractInsnNode instruction = analyzer.flow.instruction(index);
            if (instruction instanceof MethodInsnNode call) {
                Map<Integer, Type> parameters = new LinkedHashMap<>();
                Type[] original = Type.getArgumentTypes(call.desc);
                for (int parameter = 0; parameter < original.length; parameter++) {
                    OriginValue value = analyzer.flow.argument(index, call, parameter);
                    Type actual = analyzer.signatureType(value, index);
                    if (actual != null && analyzer.touches(value) && supportedChange(original[parameter], actual)
                            && !actual.equals(original[parameter])) {
                        parameters.put(parameter, actual);
                    }
                }
                if (!parameters.isEmpty()) arguments.put(index, Map.copyOf(parameters));
            }
            if (instruction.getOpcode() >= Opcodes.IRETURN && instruction.getOpcode() <= Opcodes.ARETURN) {
                OriginValue value = analyzer.flow.top(index);
                Type actual = analyzer.signatureType(value, index);
                if (actual != null) {
                    result = analyzer.mergeReturn(result, actual, index);
                    migratedReturn |= analyzer.touches(value);
                }
            }
        }
        Type originalReturn = Type.getReturnType(method.desc);
        Type returned = migratedReturn && result != null ? result : originalReturn;
        if (PrimitiveConversions.isNumeric(originalReturn) && result == null) returned = null;
        diagnostics.addAll(analyzer.issues);
        analyzer.ambiguousRules.forEach((index, candidates) -> diagnostics.add(new Diagnostic(
                "AMBIGUOUS_PARAMETER_REWRITE_OPERATION", binding.original(), index, -1, "Rule candidates=" + candidates)));
        var containerPlan = containers.numericPlan(binding);
        return new SignatureFacts(analyzer.flow, arguments, returned, analyzer.returnDemands, analyzer.ruleCalls,
                analyzer.sourceCalls, analyzer.parameterDemands, analyzer.types, analyzer.migrated, containerPlan.plan(), containerPlan.diagnostics());
    }

    private static boolean supportedChange(Type before, Type after) {
        return before.equals(after) || PrimitiveConversions.isNumeric(before) && PrimitiveConversions.isNumeric(after)
                || before.equals(Type.LONG_TYPE) && after.getSort() == Type.OBJECT;
    }

    private Type mergeReturn(Type previous, Type actual, int index) {
        if (previous == null || previous.equals(actual)) return actual;
        if (PrimitiveConversions.isNumeric(previous) && PrimitiveConversions.isNumeric(actual)) return promote(previous, actual);
        if (previous.getSort() == Type.OBJECT && actual.getSort() == Type.OBJECT) {
            return Type.getObjectType(hierarchy.commonSuperType(previous.getInternalName(), actual.getInternalName()));
        }
        issue("RECURSIVE_RETURN_CONFLICT", index, -1, previous + " and " + actual);
        return previous;
    }

    private void requireReturn(OriginValue value, Type expected) {
        if (value == null || expected.getSort() != Type.OBJECT) return;
        for (AbstractInsnNode origin : value.origins()) {
            int parameterSlot = -1 - flow.indexOf(origin);
            if (parameterSlot >= 0) {
                Type[] parameters = Type.getArgumentTypes(binding.original().descriptor());
                int slot = (method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
                for (int parameter = 0; parameter < parameters.length; parameter++) {
                    if (slot == parameterSlot && parameters[parameter].equals(Type.LONG_TYPE)) {
                        Type previous = parameterDemands.putIfAbsent(parameter, expected);
                        if (previous != null && !previous.equals(expected)) issue("RECURSIVE_SIGNATURE_CONFLICT", -1, parameter, previous + " and " + expected);
                    }
                    slot += parameters[parameter].getSize();
                }
            }
            if (origin instanceof MethodInsnNode call && Type.getReturnType(call.desc).equals(Type.LONG_TYPE)) {
                int index = flow.indexOf(origin);
                Type previous = returnDemands.putIfAbsent(index, expected);
                if (previous != null && !referenceAssignable(expected, previous)) {
                    if (referenceAssignable(previous, expected)) returnDemands.put(index, expected);
                    else issue("RECURSIVE_RETURN_CONFLICT", index, -1, previous + " and " + expected);
                }
            }
        }
    }

    private void inferRules(Map<String, ClassNode> classes) {
        ambiguousRules.clear();
        Type expectedReturn = Type.getReturnType(binding.implementation().descriptor());
        for (int index = 0; index < flow.instructionCount(); index++) {
            if (!flow.reachable(index)) continue;
            AbstractInsnNode instruction = flow.instruction(index);
            if (instruction.getOpcode() >= Opcodes.IRETURN && instruction.getOpcode() <= Opcodes.ARETURN) {
                requireReturn(flow.top(index), expectedReturn);
            }
            if (!(instruction instanceof MethodInsnNode call)) continue;
            Type proven = types.get(call);
            if (migrated.contains(call) && proven != null && proven.getSort() == Type.OBJECT
                    && Type.getReturnType(call.desc).equals(Type.LONG_TYPE)) requireReturn(OriginValue.of(1, call), proven);
            Migration migration = calls.get(index);
            if (migration != null) {
                Type[] parameters = Type.getArgumentTypes(migration.implementation().descriptor());
                for (int parameter = 0; parameter < parameters.length; parameter++) {
                    requireReturn(flow.argument(index, call, parameter), parameters[parameter]);
                }
            }
            boolean active = returnDemands.containsKey(index);
            Type[] original = Type.getArgumentTypes(call.desc);
            for (int parameter = 0; parameter < original.length; parameter++) active |= touches(flow.argument(index, call, parameter));
            if (!active) continue;
            MethodKey symbol = new MethodKey(call.owner, call.name, call.desc);
            MethodKey selected;
            try {
                selected = hierarchy.selectInvocation(binding.original(), symbol, call.getOpcode());
            } catch (IllegalArgumentException missing) {
                continue;
            }
            Set<MethodKey> choices = new LinkedHashSet<>();
            for (var rule : binding.rules()) {
                if (call.getOpcode() != Opcodes.INVOKESTATIC || !rule.operation().equals(selected)) continue;
                MethodKey helper = RuleHelperResolver.resolve(rule.id(), rule.version(), rule.helperDeclaration(), rule.mergedOwner(), classes);
                if (helper == null) {
                    issue("ALGORITHM_HELPER_UNAVAILABLE", index, -1, rule.helperDeclaration().toString());
                    continue;
                }
                Type[] parameters = Type.getArgumentTypes(helper.descriptor());
                boolean accepted = true;
                for (int parameter = 0; parameter < parameters.length; parameter++) {
                    accepted &= acceptsRuleArgument(parameters[parameter], flow.argument(index, call, parameter), index);
                }
                Type demanded = returnDemands.get(index);
                if (accepted && (demanded == null || referenceAssignable(demanded, Type.getReturnType(helper.descriptor())))) choices.add(helper);
            }
            if (!choices.isEmpty()) {
                for (int parameter = 0; parameter < original.length; parameter++) {
                    Set<Type> expected = new LinkedHashSet<>();
                    for (MethodKey choice : choices) expected.add(Type.getArgumentTypes(choice.descriptor())[parameter]);
                    if (expected.size() == 1) requireReturn(flow.argument(index, call, parameter), expected.iterator().next());
                }
            }
            if (choices.size() > 1) {
                ambiguousRules.put(index, choices);
            } else if (choices.size() == 1) {
                if (migration != null && !ruleCalls.containsKey(index)) {
                    issue("ALGORITHM_TARGET_CONFLICT", index, -1, selected.toString());
                    continue;
                }
                MethodKey helper = choices.iterator().next();
                sourceCalls.remove(index);
                ruleCalls.put(index, helper);
                Type result = Type.getReturnType(helper.descriptor());
                types.put(call, result);
                unknownTypes.remove(call);
                if (!result.equals(Type.getReturnType(call.desc))) migrated.add(call);
                continue;
            }
            if (ruleCalls.remove(index) != null) {
                types.remove(call);
                migrated.remove(call);
            }
            Type demanded = returnDemands.get(index);
            if (demanded == null) continue;
            Set<MethodKey> producers = new LinkedHashSet<>();
            for (var rule : binding.representationRules()) {
                if (rule.kind() != TypeRule.Kind.SOURCE || !symbol.equals(rule.source())) continue;
                if (!referenceAssignable(demanded, Type.getReturnType(rule.helper().descriptor()))) continue;
                MethodKey helper = RuleHelperResolver.resolve(rule.id(), rule.version(), rule.helper(), rule.mergedOwner(), classes);
                if (helper != null) {
                    producers.add(helper);
                }
            }
            if (producers.size() == 1) {
                sourceCalls.put(index, producers.iterator().next());
                types.put(call, Type.getReturnType(producers.iterator().next().descriptor()));
                unknownTypes.remove(call);
                migrated.add(call);
            } else if (producers.size() > 1) {
                sourceCalls.remove(index);
                ambiguousRules.put(index, producers);
            } else if (sourceCalls.remove(index) != null) {
                types.remove(call);
                migrated.remove(call);
            }
        }
    }

    private boolean acceptsRuleArgument(Type expected, OriginValue argument, int index) {
        Type actual = signatureType(argument, index);
        if (actual == null || actual.equals(expected)) return true;
        if (PrimitiveConversions.isNumeric(actual) && PrimitiveConversions.isNumeric(expected)) return true;
        if (actual.getSort() == Type.OBJECT && expected.getSort() == Type.OBJECT) {
            return hierarchy.isAssignable(expected.getInternalName(), actual.getInternalName());
        }
        return expected.getSort() == Type.OBJECT && argument != null && !argument.origins().isEmpty()
                && argument.origins().stream().allMatch(origin -> origin instanceof MethodInsnNode producer
                && Type.getReturnType(producer.desc).equals(Type.LONG_TYPE) && !types.containsKey(origin));
    }

    private boolean referenceAssignable(Type expected, Type actual) {
        return expected.equals(actual) || expected.getSort() == Type.OBJECT && actual.getSort() == Type.OBJECT
                && hierarchy.isAssignable(expected.getInternalName(), actual.getInternalName());
    }

    /** returned 为空时，数值返回尚依赖未求得类型的递归调用。 */
    public record SignatureFacts(MethodFlow flow, Map<Integer, Map<Integer, Type>> arguments, Type returned,
            Map<Integer, Type> returnDemands, Map<Integer, MethodKey> calls, Map<Integer, MethodKey> sources,
            Map<Integer, Type> parameters, Map<AbstractInsnNode, Type> types, Set<AbstractInsnNode> migrated,
            RepresentationPlan containerPlan, List<Diagnostic> containerDiagnostics) {
        public SignatureFacts {
            Map<Integer, Map<Integer, Type>> copy = new LinkedHashMap<>();
            arguments.forEach((index, positions) -> copy.put(index, Map.copyOf(positions)));
            arguments = Map.copyOf(copy);
            returnDemands = Map.copyOf(returnDemands);
            calls = Map.copyOf(calls);
            sources = Map.copyOf(sources);
            parameters = Map.copyOf(parameters);
            types = Map.copyOf(types);
            migrated = Set.copyOf(migrated);
            containerDiagnostics = List.copyOf(containerDiagnostics);
        }
    }

    private void initializeParameters() {
        Type[] oldArguments = Type.getArgumentTypes(binding.original().descriptor());
        Type[] newArguments = Type.getArgumentTypes(binding.implementation().descriptor());
        int slot = (method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
        for (int index = 0; index < oldArguments.length; index++) {
            AbstractInsnNode origin = parameterOrigin(slot);
            types.put(origin, newArguments[index]);
            if (!oldArguments[index].equals(newArguments[index]) && supportedChange(oldArguments[index], newArguments[index])) {
                migrated.add(origin);
            }
            slot += oldArguments[index].getSize();
        }
    }

    private AbstractInsnNode parameterOrigin(int slot) {
        AbstractInsnNode parameter = flow.parameter(slot);
        return parameter == null ? new org.objectweb.asm.tree.LabelNode() : parameter;
    }

    private void resolveCalls(Map<MethodKey, Migration> migrations, InputSymbols symbols) {
        for (int index = 0; index < flow.instructionCount(); index++) {
            if (!flow.reachable(index) || !(flow.instruction(index) instanceof MethodInsnNode call)) continue;
            boolean candidate = migrations.keySet().stream().anyMatch(key -> key.name().equals(call.name)
                    && key.descriptor().equals(call.desc));
            if (!candidate) continue;
            MethodKey declared = new MethodKey(call.owner, call.name, call.desc);
            try {
                MethodKey selected = symbols.select(binding.implementation(), declared, call.getOpcode(), call.itf, hierarchy);
                Migration migration = migrations.get(selected);
                if (migration == null) continue;
                calls.put(index, migration);
                resolvedCalls.put(index, selected);
                Type returned = Type.getReturnType(migration.implementation().descriptor());
                Type originalReturn = Type.getReturnType(migration.original().descriptor());
                if (supportedChange(originalReturn, returned)) {
                    types.put(call, returned);
                    if (!returned.equals(originalReturn)) migrated.add(call);
                }
            } catch (IllegalArgumentException failure) {
                issue("MISSING_HIERARCHY", index, -1, failure.getMessage());
            }
        }
    }

    private void propagateTypes() {
        for (int pass = 0; pass < flow.instructionCount() + 2; pass++) {
            boolean changed = false;
            for (int index = 0; index < flow.instructionCount(); index++) {
                if (!flow.reachable(index)) continue;
                AbstractInsnNode instruction = flow.instruction(index);
                if (instruction instanceof IincInsnNode increment) {
                    OriginValue value = flow.local(index, increment.var);
                    if (value.origins().stream().anyMatch(unknownTypes::contains)) {
                        changed |= unknownTypes.add(instruction);
                        continue;
                    }
                    Type actual = valueType(value, index);
                    if (touches(value) && PrimitiveConversions.isNumeric(actual)) {
                        changed |= unknownTypes.remove(instruction);
                        Type previous = types.put(instruction, computationType(actual));
                        migrated.add(instruction);
                        changed |= !computationType(actual).equals(previous);
                    }
                    continue;
                }
                int opcode = instruction.getOpcode();
                if (isArithmetic(opcode) && stackInputs(index, inputCount(opcode)).stream()
                        .anyMatch(value -> value.origins().stream().anyMatch(unknownTypes::contains))) {
                    changed |= unknownTypes.add(instruction);
                    continue;
                }
                Type output = numericOperationResult(index, opcode);
                if (output == null) continue;
                List<OriginValue> inputs = stackInputs(index, inputCount(opcode));
                if (inputs.stream().noneMatch(this::touches)) continue;
                Type previous = types.put(instruction, output);
                changed |= unknownTypes.remove(instruction);
                migrated.add(instruction);
                changed |= !output.equals(previous);
            }
            if (!changed) return;
        }
        issue("PRIMITIVE_REWRITE_DID_NOT_CONVERGE", -1, -1, binding.original().toString());
    }

    private Type numericOperationResult(int index, int opcode) {
        Type effective = switch (opcode) {
            case Opcodes.IADD, Opcodes.ISUB, Opcodes.IMUL, Opcodes.IDIV, Opcodes.IREM, Opcodes.INEG,
                    Opcodes.IAND, Opcodes.IOR, Opcodes.IXOR, Opcodes.ISHL, Opcodes.ISHR, Opcodes.IUSHR -> Type.INT_TYPE;
            case Opcodes.LADD, Opcodes.LSUB, Opcodes.LMUL, Opcodes.LDIV, Opcodes.LREM, Opcodes.LNEG,
                    Opcodes.LAND, Opcodes.LOR, Opcodes.LXOR, Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR -> Type.LONG_TYPE;
            case Opcodes.FADD, Opcodes.FSUB, Opcodes.FMUL, Opcodes.FDIV, Opcodes.FREM, Opcodes.FNEG -> Type.FLOAT_TYPE;
            case Opcodes.DADD, Opcodes.DSUB, Opcodes.DMUL, Opcodes.DDIV, Opcodes.DREM, Opcodes.DNEG -> Type.DOUBLE_TYPE;
            default -> null;
        };
        if (effective == null) return null;
        List<OriginValue> inputs = stackInputs(index, inputCount(opcode));
        if (inputs.isEmpty()) return effective;
        Type promoted = null;
        for (OriginValue input : inputs) {
            Type type = valueType(input, index);
            if (!PrimitiveConversions.isNumeric(type)) return null;
            promoted = promoted == null ? computationType(type) : promote(promoted, computationType(type));
        }
        if (isShift(opcode)) return computationType(valueType(inputs.getFirst(), index));
        if (isBitwise(opcode) && promoted != null
                && (promoted.equals(Type.FLOAT_TYPE) || promoted.equals(Type.DOUBLE_TYPE))) {
            issue("PRIMITIVE_BITWISE_REWRITE_REQUIRES_ALGORITHM", index, -1,
                    "Bitwise operation cannot consume " + promoted);
            return effective;
        }
        return promoted == null ? effective : promoted;
    }

    private List<OriginValue> stackInputs(int index, int count) {
        List<OriginValue> inputs = new ArrayList<>();
        int start = flow.stackSize(index) - count;
        for (int slot = start; slot < flow.stackSize(index); slot++) inputs.add(flow.stack(index, slot));
        return inputs;
    }

    private void planCalls(SignatureFacts facts) {
        for (int index = 0; index < flow.instructionCount(); index++) {
            if (!flow.reachable(index) || !(flow.instruction(index) instanceof MethodInsnNode call)) continue;
            if (facts != null && facts.sources().containsKey(index)) continue;
            MethodKey original = new MethodKey(call.owner, call.name, call.desc);
            Migration migration = calls.get(index);
            MethodKey replacement = migration == null ? original : migration.implementation();
            Type[] oldArguments = Type.getArgumentTypes(call.desc);
            Type[] newArguments = Type.getArgumentTypes(replacement.descriptor());
            if (oldArguments.length != newArguments.length) {
                issue("PARAMETER_COUNT_MISMATCH", index, -1, original.toString());
                continue;
            }
            boolean hasArgumentChange = false;
            for (int parameter = 0; parameter < oldArguments.length; parameter++) {
                OriginValue value = flow.argument(index, call, parameter);
                Type actual = valueType(value, index);
                if (actual == null) {
                    int stackPosition = flow.stackSize(index) - oldArguments.length + parameter;
                    actual = flow.stackType(index, stackPosition);
                }
                Type expected = newArguments[parameter];
                if (isReference(expected) && value != null && !value.origins().isEmpty()
                        && value.origins().stream().allMatch(origin -> origin.getOpcode() == Opcodes.ACONST_NULL)) continue;
                MethodKey boxingReplacement = migratedBoxingCall(call, value, expected, actual);
                if (boxingReplacement != null) {
                    invocations.add(new ParameterRewritePlan.Invocation(index, original, boxingReplacement));
                    hasArgumentChange = true;
                    continue;
                }
                if (actual != null && PrimitiveConversions.isNumeric(actual) && PrimitiveConversions.isNumeric(expected)) {
                    if (!actual.equals(expected) || !oldArguments[parameter].equals(expected)) {
                        arguments.add(new RepresentationPlan.Argument(new InstructionLocation(binding.original(), index),
                                original, replacement, parameter, actual, null, binding.declaration().toString(), List.of()));
                        hasArgumentChange = true;
                    }
                } else if (actual != null && isReference(actual) && isReference(expected)) {
                    if (!touches(value) && oldArguments[parameter].equals(expected)) continue;
                    if (!hierarchy.isAssignable(expected.getInternalName(), actual.getInternalName())) {
                        issue("PARAMETER_REWRITE_REFERENCE_TYPE_CONFLICT", index, parameter,
                                actual + " -> " + expected + " at " + original);
                    } else if (!oldArguments[parameter].equals(expected)) {
                        arguments.add(new RepresentationPlan.Argument(new InstructionLocation(binding.original(), index),
                                original, replacement, parameter, actual, null, binding.declaration().toString(), List.of()));
                        hasArgumentChange = true;
                    }
                } else if (touches(value) && !expected.equals(actual)) {
                    issue("PRIMITIVE_REWRITE_CALL_TYPE_NOT_IMPLEMENTED", index, parameter,
                            actual + " -> " + expected + " at " + original);
                }
            }
            if (migration != null && !hasArgumentChange) {
                invocations.add(new ParameterRewritePlan.Invocation(index, original, replacement));
            }
            if (migration != null && hasArgumentChange) {
                // Argument adaptation also installs the replacement invocation descriptor.
            }
        }
    }

    private static boolean isReference(Type type) {
        return type.getSort() == Type.OBJECT || type.getSort() == Type.ARRAY;
    }

    private MethodKey migratedBoxingCall(MethodInsnNode call, OriginValue value, Type expected, Type actual) {
        if (!touches(value) || call.getOpcode() != Opcodes.INVOKESTATIC || !call.name.equals("valueOf")
                || Type.getArgumentTypes(call.desc).length != 1 || actual == null
                || !PrimitiveConversions.isNumeric(actual)
                || !PrimitiveConversions.isNumeric(expected)) return null;
        String originalWrapper = wrapper(expected);
        String replacementWrapper = wrapper(actual);
        if (!call.owner.equals(originalWrapper)
                || !Type.getReturnType(call.desc).equals(Type.getObjectType(originalWrapper))) return null;
        String descriptor = Type.getMethodDescriptor(Type.getObjectType(replacementWrapper), actual);
        return new MethodKey(replacementWrapper, call.name, descriptor);
    }

    private static String wrapper(Type primitive) {
        return switch (primitive.getSort()) {
            case Type.BYTE -> "java/lang/Byte";
            case Type.SHORT -> "java/lang/Short";
            case Type.CHAR -> "java/lang/Character";
            case Type.INT -> "java/lang/Integer";
            case Type.LONG -> "java/lang/Long";
            case Type.FLOAT -> "java/lang/Float";
            case Type.DOUBLE -> "java/lang/Double";
            default -> null;
        };
    }

    private void planInstructions() {
        Type newReturn = Type.getReturnType(binding.implementation().descriptor());
        Type oldReturn = Type.getReturnType(binding.original().descriptor());
        boolean numericReturnMigration = PrimitiveConversions.isNumeric(oldReturn)
                && PrimitiveConversions.isNumeric(newReturn) && !oldReturn.equals(newReturn);
        for (int index = 0; index < flow.instructionCount(); index++) {
            if (!flow.reachable(index)) continue;
            AbstractInsnNode instruction = flow.instruction(index);
            int opcode = instruction.getOpcode();
            if (instruction instanceof VarInsnNode variable && isLoadOrStore(opcode)) {
                OriginValue value = isLoad(opcode) ? flow.local(index, variable.var) : flow.top(index);
                Type actual = valueType(value, index);
                if (touches(value) && PrimitiveConversions.isNumeric(actual)) localAccesses.put(index, actual);
            } else if (instruction instanceof IincInsnNode increment) {
                OriginValue local = flow.local(index, increment.var);
                Type actual = valueType(local, index);
                if (touches(local) && !actual.equals(Type.INT_TYPE)) increments.put(index, actual);
            } else if (isArithmetic(opcode) && hasTouchedInput(index, inputCount(opcode))) {
                planArithmetic(index, opcode);
            } else if (isNumericConversion(opcode) && touches(flow.top(index))) {
                planConversion(index, opcode);
            } else if (isIntegerCompare(opcode) && hasTouchedInput(index, 2)) {
                planIntegerCompare(index, opcode);
            } else if (isFloatingCompare(opcode) && hasTouchedInput(index, 2)) {
                planFloatingCompare(index, opcode);
            } else if (isUnaryIntegerCompare(opcode) && touches(flow.top(index))) {
                planUnaryIntegerCompare(index, opcode);
            } else if (isArrayLoad(opcode) && touches(flow.stack(index, flow.stackSize(index) - 1))) {
                planArrayLoad(index);
            } else if ((opcode == Opcodes.NEWARRAY || opcode == Opcodes.ANEWARRAY)
                    && touches(flow.top(index))) {
                planIntegerBoundary(index, 1);
            } else if (instruction instanceof MultiANewArrayInsnNode allocation
                    && hasTouchedInput(index, allocation.dims)) {
                planIntegerBoundary(index, allocation.dims);
            } else if (instruction instanceof InvokeDynamicInsnNode dynamic
                    && hasTouchedInput(index, Type.getArgumentTypes(dynamic.desc).length)) {
                planDynamicCall(index, dynamic);
            } else if (isStackOperation(opcode) && hasTouchedStack(index)) {
                planStackOperation(index, opcode);
            } else if (opcode >= Opcodes.IRETURN && opcode <= Opcodes.DRETURN) {
                if (PrimitiveConversions.isNumeric(newReturn)
                        && (numericReturnMigration || touches(flow.top(index)))) planReturn(index, newReturn);
            } else if (opcode == Opcodes.TABLESWITCH || opcode == Opcodes.LOOKUPSWITCH) {
                OriginValue key = flow.top(index);
                Type actual = valueType(key, index);
                if (touches(key) && !actual.equals(Type.INT_TYPE)) {
                    operations.add(new ParameterRewritePlan.PrimitiveOperation(index, effectiveStackTypes(index),
                            Map.of(flow.stackSize(index) - 1, PrimitiveConversions.opcodes(actual, Type.INT_TYPE)),
                            List.of(), null, true));
                }
            } else if ((opcode == Opcodes.PUTFIELD || opcode == Opcodes.PUTSTATIC) && touchesConsumed(index)) {
                planFieldWrite(index, (FieldInsnNode) instruction, opcode == Opcodes.PUTFIELD);
            } else if (isArrayStore(opcode) && touchesConsumed(index)) {
                planArrayStore(index, opcode);
            } else if (touchesConsumed(index)) {
                issue("PRIMITIVE_REWRITE_OPERATION_NOT_IMPLEMENTED", index, -1,
                        "opcode=" + opcode + " consumes a migrated numeric value but has no rewrite rule");
            }
        }
        planLocalAccesses();
    }

    private void planArithmetic(int index, int opcode) {
        int count = inputCount(opcode);
        List<OriginValue> inputs = stackInputs(index, count);
        Type result = numericOperationResult(index, opcode);
        int replacement = arithmeticOpcode(result, opcode);
        Map<Integer, List<Integer>> conversions = new LinkedHashMap<>();
        int first = flow.stackSize(index) - count;
        for (int offset = 0; offset < count; offset++) {
            Type target = isShift(opcode) && offset == count - 1 ? Type.INT_TYPE : result;
            Type actual = valueType(inputs.get(offset), index);
            if (!actual.equals(target)) conversions.put(first + offset, PrimitiveConversions.opcodes(actual, target));
        }
        if (!conversions.isEmpty() || replacement != opcode) {
            addPrimitiveOperation(index, conversions, List.of(replacement));
        }
        types.put(instruction(index), result);
        migrated.add(instruction(index));
    }

    private void planConversion(int index, int opcode) {
        Type target = conversionTarget(opcode);
        Type actual = valueType(flow.top(index), index);
        if (!PrimitiveConversions.isNumeric(actual)) {
            issue("PRIMITIVE_CONVERSION_NOT_IMPLEMENTED", index, -1, actual + " -> " + target);
            return;
        }
        List<Integer> conversion = PrimitiveConversions.opcodes(actual, target);
        addPrimitiveOperation(index, Map.of(flow.stackSize(index) - 1, conversion), List.of());
        types.put(instruction(index), target);
        migrated.add(instruction(index));
    }

    private void planIntegerCompare(int index, int opcode) {
        List<OriginValue> inputs = stackInputs(index, 2);
        Type left = valueType(inputs.get(0), index);
        Type right = valueType(inputs.get(1), index);
        if (left.equals(Type.FLOAT_TYPE) || left.equals(Type.DOUBLE_TYPE)
                || right.equals(Type.FLOAT_TYPE) || right.equals(Type.DOUBLE_TYPE)) {
            issue("PRIMITIVE_COMPARISON_RULE_REQUIRED", index, -1,
                    "Floating comparison requires an explicit rule to preserve NaN behavior");
            return;
        }
        Type promoted = promote(computationType(left), computationType(right));
        if (!promoted.equals(Type.LONG_TYPE)) return;
        int first = flow.stackSize(index) - 2;
        Map<Integer, List<Integer>> conversions = new LinkedHashMap<>();
        if (!left.equals(Type.LONG_TYPE)) conversions.put(first, PrimitiveConversions.opcodes(left, Type.LONG_TYPE));
        if (!right.equals(Type.LONG_TYPE)) conversions.put(first + 1, PrimitiveConversions.opcodes(right, Type.LONG_TYPE));
        operations.add(new ParameterRewritePlan.PrimitiveOperation(index, effectiveStackTypes(index),
                conversions, List.of(Opcodes.LCMP), branchOpcode(opcode)));
    }

    private void planFloatingCompare(int index, int opcode) {
        List<OriginValue> inputs = stackInputs(index, 2);
        Type left = valueType(inputs.get(0), index);
        Type right = valueType(inputs.get(1), index);
        Type promoted = promote(computationType(left), computationType(right));
        Type comparisonType = PrimitiveConversions.isNumeric(promoted)
                && (promoted.equals(Type.FLOAT_TYPE) || promoted.equals(Type.DOUBLE_TYPE))
                        ? promoted : Type.LONG_TYPE;
        int first = flow.stackSize(index) - 2;
        Map<Integer, List<Integer>> conversions = new LinkedHashMap<>();
        if (!left.equals(comparisonType)) conversions.put(first, PrimitiveConversions.opcodes(left, comparisonType));
        if (!right.equals(comparisonType)) conversions.put(first + 1, PrimitiveConversions.opcodes(right, comparisonType));
        int replacement = switch (comparisonType.getSort()) {
            case Type.DOUBLE -> opcode == Opcodes.FCMPL ? Opcodes.DCMPL : Opcodes.DCMPG;
            case Type.FLOAT -> opcode;
            default -> Opcodes.LCMP;
        };
        operations.add(new ParameterRewritePlan.PrimitiveOperation(index, effectiveStackTypes(index),
                conversions, List.of(replacement)));
        types.put(instruction(index), Type.INT_TYPE);
        migrated.add(instruction(index));
    }

    private void planUnaryIntegerCompare(int index, int opcode) {
        Type actual = valueType(flow.top(index), index);
        if (actual.equals(Type.FLOAT_TYPE) || actual.equals(Type.DOUBLE_TYPE)) {
            issue("PRIMITIVE_COMPARISON_RULE_REQUIRED", index, -1,
                    "Floating comparison requires an explicit rule to preserve NaN behavior");
            return;
        }
        if (!actual.equals(Type.LONG_TYPE)) return;
        int top = flow.stackSize(index) - 1;
        List<Integer> conversion = PrimitiveConversions.opcodes(actual, Type.LONG_TYPE);
        operations.add(new ParameterRewritePlan.PrimitiveOperation(index, effectiveStackTypes(index),
                Map.of(top, conversion), List.of(Opcodes.LCONST_0, Opcodes.LCMP), opcode, true));
    }

    private void planFieldWrite(int index, FieldInsnNode field, boolean instance) {
        Type expected = Type.getType(field.desc);
        int value = flow.stackSize(index) - 1;
        Type actual = valueType(flow.stack(index, value), index);
        if (!PrimitiveConversions.isNumeric(actual) || !PrimitiveConversions.isNumeric(expected)) {
            issue("PRIMITIVE_FIELD_WRITE_NOT_IMPLEMENTED", index, -1, actual + " -> " + expected);
            return;
        }
        Map<Integer, List<Integer>> conversions = new LinkedHashMap<>();
        conversions.put(value, PrimitiveConversions.opcodes(actual, expected));
        operations.add(new ParameterRewritePlan.PrimitiveOperation(index, effectiveStackTypes(index),
                conversions, List.of(), null, true));
    }

    private void planArrayStore(int index, int opcode) {
        OriginValue array = flow.stack(index, flow.stackSize(index) - 3);
        if (opcode == Opcodes.BASTORE && !isByteArray(array)) {
            issue("PRIMITIVE_BOOLEAN_ARRAY_STORE_NOT_IMPLEMENTED", index, -1,
                    "BASTORE does not identify whether the target component is byte or boolean");
            return;
        }
        Type expected = switch (opcode) {
            case Opcodes.IASTORE -> Type.INT_TYPE;
            case Opcodes.LASTORE -> Type.LONG_TYPE;
            case Opcodes.FASTORE -> Type.FLOAT_TYPE;
            case Opcodes.DASTORE -> Type.DOUBLE_TYPE;
            case Opcodes.BASTORE -> Type.BYTE_TYPE;
            case Opcodes.CASTORE -> Type.CHAR_TYPE;
            case Opcodes.SASTORE -> Type.SHORT_TYPE;
            default -> throw new IllegalArgumentException("Not an array store opcode " + opcode);
        };
        int stackSize = flow.stackSize(index);
        int valueIndex = stackSize - 1;
        int arrayIndex = stackSize - 2;
        Map<Integer, List<Integer>> conversions = new LinkedHashMap<>();
        Type valueType = valueType(flow.stack(index, valueIndex), index);
        Type indexType = valueType(flow.stack(index, arrayIndex), index);
        if (PrimitiveConversions.isNumeric(valueType) && PrimitiveConversions.isNumeric(expected)) {
            conversions.put(valueIndex, PrimitiveConversions.opcodes(valueType, expected));
        } else {
            issue("PRIMITIVE_ARRAY_STORE_NOT_IMPLEMENTED", index, -1, valueType + " -> " + expected);
        }
        if (touches(flow.stack(index, arrayIndex)) && PrimitiveConversions.isNumeric(indexType)) {
            conversions.put(arrayIndex, PrimitiveConversions.opcodes(indexType, Type.INT_TYPE));
        }
        operations.add(new ParameterRewritePlan.PrimitiveOperation(index, effectiveStackTypes(index),
                conversions, List.of(), null, true));
    }

    private void planArrayLoad(int index) {
        int indexPosition = flow.stackSize(index) - 1;
        Type actual = valueType(flow.stack(index, indexPosition), index);
        if (!PrimitiveConversions.isNumeric(actual)) {
            issue("PRIMITIVE_ARRAY_INDEX_NOT_IMPLEMENTED", index, -1, String.valueOf(actual));
            return;
        }
        operations.add(new ParameterRewritePlan.PrimitiveOperation(index, effectiveStackTypes(index),
                Map.of(indexPosition, PrimitiveConversions.opcodes(actual, Type.INT_TYPE)), List.of(), null, true));
    }

    private void planIntegerBoundary(int index, int count) {
        int first = flow.stackSize(index) - count;
        Map<Integer, List<Integer>> conversions = new LinkedHashMap<>();
        for (int offset = 0; offset < count; offset++) {
            int stackPosition = first + offset;
            OriginValue value = flow.stack(index, stackPosition);
            if (!touches(value)) continue;
            Type actual = valueType(value, index);
            if (!PrimitiveConversions.isNumeric(actual)) {
                issue("PRIMITIVE_INTEGER_BOUNDARY_NOT_IMPLEMENTED", index, -1, String.valueOf(actual));
                continue;
            }
            conversions.put(stackPosition, PrimitiveConversions.opcodes(actual, Type.INT_TYPE));
        }
        if (!conversions.isEmpty()) {
            operations.add(new ParameterRewritePlan.PrimitiveOperation(index, effectiveStackTypes(index),
                    conversions, List.of(), null, true));
        }
    }

    private void planDynamicCall(int index, InvokeDynamicInsnNode call) {
        Type[] expectedTypes = Type.getArgumentTypes(call.desc);
        int first = flow.stackSize(index) - expectedTypes.length;
        Map<Integer, List<Integer>> conversions = new LinkedHashMap<>();
        for (int parameter = 0; parameter < expectedTypes.length; parameter++) {
            int stackPosition = first + parameter;
            OriginValue value = flow.stack(index, stackPosition);
            Type actual = valueType(value, index);
            Type expected = expectedTypes[parameter];
            if (PrimitiveConversions.isNumeric(actual) && PrimitiveConversions.isNumeric(expected)) {
                if (!actual.equals(expected)) {
                    conversions.put(stackPosition, PrimitiveConversions.opcodes(actual, expected));
                }
            } else if (!expected.equals(actual)) {
                issue("PRIMITIVE_DYNAMIC_CALL_TYPE_NOT_IMPLEMENTED", index, parameter,
                        actual + " -> " + expected + " at invokedynamic " + call.name + call.desc);
            }
        }
        if (!conversions.isEmpty()) {
            operations.add(new ParameterRewritePlan.PrimitiveOperation(index, effectiveStackTypes(index),
                    conversions, List.of(), null, true));
        }
    }

    private void planStackOperation(int index, int opcode) {
        int stackSize = flow.stackSize(index);
        int top = stackSize - 1;
        int consumed;
        List<Integer> rearranged;
        switch (opcode) {
            case Opcodes.POP -> {
                consumed = 1;
                rearranged = List.of();
            }
            case Opcodes.POP2 -> {
                consumed = stackTypeSize(index, top) == 2 ? 1 : 2;
                rearranged = List.of();
            }
            case Opcodes.DUP -> {
                consumed = 1;
                rearranged = List.of(top, top);
            }
            case Opcodes.DUP_X1 -> {
                consumed = 2;
                rearranged = List.of(top, top - 1, top);
            }
            case Opcodes.DUP_X2 -> {
                if (stackTypeSize(index, top - 1) == 2) {
                    consumed = 2;
                    rearranged = List.of(top, top - 1, top);
                } else {
                    consumed = 3;
                    rearranged = List.of(top, top - 2, top - 1, top);
                }
            }
            case Opcodes.DUP2 -> {
                if (stackTypeSize(index, top) == 2) {
                    consumed = 1;
                    rearranged = List.of(top, top);
                } else {
                    consumed = 2;
                    rearranged = List.of(top - 1, top, top - 1, top);
                }
            }
            case Opcodes.DUP2_X1 -> {
                if (stackTypeSize(index, top) == 2) {
                    consumed = 2;
                    rearranged = List.of(top, top - 1, top);
                } else {
                    consumed = 3;
                    rearranged = List.of(top - 1, top, top - 2, top - 1, top);
                }
            }
            case Opcodes.DUP2_X2 -> {
                boolean topWide = stackTypeSize(index, top) == 2;
                boolean belowWide = stackTypeSize(index, top - (topWide ? 1 : 2)) == 2;
                if (topWide && belowWide) {
                    consumed = 2;
                    rearranged = List.of(top, top - 1, top);
                } else if (topWide) {
                    consumed = 3;
                    rearranged = List.of(top, top - 2, top - 1, top);
                } else if (belowWide) {
                    consumed = 3;
                    rearranged = List.of(top - 1, top, top - 2, top - 1, top);
                } else {
                    consumed = 4;
                    rearranged = List.of(top - 1, top, top - 3, top - 2, top - 1, top);
                }
            }
            case Opcodes.SWAP -> {
                consumed = 2;
                rearranged = List.of(top, top - 1);
            }
            default -> throw new IllegalArgumentException("Not a stack manipulation opcode " + opcode);
        }
        int prefix = stackSize - consumed;
        List<Integer> outputOrder = new ArrayList<>(prefix + rearranged.size());
        for (int value = 0; value < prefix; value++) outputOrder.add(value);
        outputOrder.addAll(rearranged);
        operations.add(new ParameterRewritePlan.PrimitiveOperation(index, effectiveStackTypes(index), Map.of(),
                List.of(), null, false, outputOrder));
    }

    private int stackTypeSize(int index, int stackPosition) {
        return flow.stackType(index, stackPosition).getSize();
    }

    private boolean hasTouchedStack(int index) {
        for (int stackPosition = 0; stackPosition < flow.stackSize(index); stackPosition++) {
            if (touches(flow.stack(index, stackPosition))) return true;
        }
        return false;
    }

    private boolean isByteArray(OriginValue array) {
        if (array == null || array.origins().isEmpty()) return false;
        for (AbstractInsnNode origin : array.origins()) {
            if (origin instanceof org.objectweb.asm.tree.IntInsnNode allocation
                    && allocation.getOpcode() == Opcodes.NEWARRAY && allocation.operand == Opcodes.T_BYTE) return true;
        }
        return false;
    }

    private void planReturn(int index, Type target) {
        OriginValue value = flow.top(index);
        Type actual = valueType(value, index);
        if (!PrimitiveConversions.isNumeric(actual)) {
            issue("PRIMITIVE_RETURN_SOURCE_NOT_IMPLEMENTED", index, -1, actual.toString());
            return;
        }
        int returnOpcode = target.getOpcode(Opcodes.IRETURN);
        int stackTop = flow.stackSize(index) - 1;
        List<Integer> conversion = PrimitiveConversions.opcodes(actual, target);
        addPrimitiveOperation(index, Map.of(stackTop, conversion), List.of(returnOpcode));
    }

    private void addPrimitiveOperation(int index, Map<Integer, List<Integer>> conversions,
            List<Integer> replacementOpcodes) {
        List<Type> stackTypes = new ArrayList<>();
        for (int stack = 0; stack < flow.stackSize(index); stack++) {
            Type type = valueType(flow.stack(index, stack), index);
            if (type == null || type.getSort() == Type.VOID) type = flow.stackType(index, stack);
            stackTypes.add(type);
        }
        operations.add(new ParameterRewritePlan.PrimitiveOperation(index, stackTypes,
                conversions, replacementOpcodes));
    }

    private List<Type> effectiveStackTypes(int index) {
        List<Type> stackTypes = new ArrayList<>();
        for (int stack = 0; stack < flow.stackSize(index); stack++) {
            Type type = valueType(flow.stack(index, stack), index);
            if (type == null || type.getSort() == Type.VOID) type = flow.stackType(index, stack);
            stackTypes.add(type);
        }
        return stackTypes;
    }

    private void planLocalAccesses() {
        record ReadTarget(Type type, Set<AbstractInsnNode> origins) { }
        Map<Integer, List<ReadTarget>> readTargets = new HashMap<>();
        for (int index = 0; index < flow.instructionCount(); index++) {
            if (!flow.reachable(index) || !(flow.instruction(index) instanceof VarInsnNode variable)
                    || !isLoad(variable.getOpcode())) continue;
            OriginValue value = flow.local(index, variable.var);
            if (!touches(value)) continue;
            Type type = valueType(value, index);
            if (!PrimitiveConversions.isNumeric(type)) continue;
            localAccesses.put(index, type);
            readTargets.computeIfAbsent(variable.var, ignored -> new ArrayList<>())
                    .add(new ReadTarget(type, value.origins()));
        }
        for (int index = 0; index < flow.instructionCount(); index++) {
            if (!flow.reachable(index) || !(flow.instruction(index) instanceof VarInsnNode variable)
                    || isLoad(variable.getOpcode()) || !isLoadOrStore(variable.getOpcode())) continue;
            OriginValue value = flow.top(index);
            Type actual = valueType(value, index);
            if (actual == null || !PrimitiveConversions.isNumeric(actual)) continue;
            List<Type> required = readTargets.getOrDefault(variable.var, List.of()).stream()
                    .filter(target -> target.origins().stream().anyMatch(value.origins()::contains))
                    .map(ReadTarget::type).toList();
            Type target = required.stream().reduce(PrimitiveMethodBodyAnalyzer::promote).orElse(actual);
            if (touches(value) || !target.equals(actual)) localAccesses.put(index, target);
            if (!actual.equals(target)) {
                operations.add(new ParameterRewritePlan.PrimitiveOperation(index, effectiveStackTypes(index),
                        Map.of(flow.stackSize(index) - 1, PrimitiveConversions.opcodes(actual, target)),
                        List.of(), null, true));
            }
        }

    }

    private List<ParameterRewritePlan.LocalRange> localRanges() {
        if (method.localVariables == null) return List.of();
        List<ParameterRewritePlan.LocalRange> result = new ArrayList<>();
        for (int entry = 0; entry < method.localVariables.size(); entry++) {
            int entryIndex = entry;
            var variable = method.localVariables.get(entry);
            Type declared = Type.getType(variable.desc);
            if (!PrimitiveConversions.isNumeric(declared)) continue;
            int start = flow.indexOf(variable.start);
            int end = flow.indexOf(variable.end);
            if (start < 0 || end < 0 || start >= end) continue;
            List<Integer> accesses = new ArrayList<>();
            for (int index = start; index < end; index++) {
                if (localAccesses.containsKey(index)
                        && flow.instruction(index) instanceof VarInsnNode access && access.var == variable.index) {
                    accesses.add(index);
                }
            }
            if (accesses.isEmpty()) continue;
            Type previous = declared;
            int segmentStart = start;
            for (int index : accesses) {
                Type current = localAccesses.get(index);
                if (current.equals(previous)) continue;
                result.add(new ParameterRewritePlan.LocalRange(entry, segmentStart, index, previous));
                segmentStart = index;
                previous = current;
            }
            result.add(new ParameterRewritePlan.LocalRange(entry, segmentStart, end, previous));
            if (result.stream().noneMatch(range -> range.entry() == entryIndex && !range.type().equals(declared))) {
                result.removeIf(range -> range.entry() == entryIndex);
            }
        }
        return List.copyOf(result);
    }

    private boolean hasTouchedInput(int index, int count) {
        return stackInputs(index, count).stream().anyMatch(this::touches);
    }

    private boolean touchesConsumed(int index) {
        return flow.inputs(instruction(index)).stream().anyMatch(input -> input.origins().stream().anyMatch(migrated::contains));
    }

    private boolean touches(OriginValue value) {
        return value != null && value.origins().stream().anyMatch(migrated::contains);
    }

    private Type signatureType(OriginValue value, int index) {
        Type computed = valueType(value, index);
        if (value == null) return computed;
        Type exact = null;
        for (AbstractInsnNode origin : value.origins()) {
            if (unknownTypes.contains(origin)) continue;
            Type type = types.get(origin);
            if (type == null || exact != null && !exact.equals(type)) return computed;
            exact = type;
        }
        return exact == null ? computed : exact;
    }

    private Type valueType(OriginValue value, int index) {
        if (value == null || value.origins().isEmpty()) return null;
        Type merged = null;
        for (AbstractInsnNode origin : value.origins()) {
            if (unknownTypes.contains(origin)) continue;
            Type type = types.get(origin);
            if (type == null) type = originalType(origin);
            if (type == null) return null;
            if (PrimitiveConversions.isNumeric(type)) type = computationType(type);
            if (merged == null || merged.equals(type)) {
                merged = type;
            } else if (PrimitiveConversions.isNumeric(merged) && PrimitiveConversions.isNumeric(type)) {
                merged = promote(merged, type);
            } else if (merged.getSort() == Type.OBJECT && type.getSort() == Type.OBJECT) {
                merged = Type.getObjectType(hierarchy.commonSuperType(merged.getInternalName(), type.getInternalName()));
            } else {
                return null;
            }
        }
        return merged;
    }

    private Type originalType(AbstractInsnNode origin) {
        if (origin instanceof MethodInsnNode call) return Type.getReturnType(call.desc);
        if (origin instanceof InvokeDynamicInsnNode call) return Type.getReturnType(call.desc);
        if (origin instanceof IincInsnNode) return Type.INT_TYPE;
        if (origin instanceof LdcInsnNode constant) {
            if (constant.cst instanceof Long) return Type.LONG_TYPE;
            if (constant.cst instanceof Float) return Type.FLOAT_TYPE;
            if (constant.cst instanceof Double) return Type.DOUBLE_TYPE;
            if (constant.cst instanceof Integer) return Type.INT_TYPE;
        }
        if (origin instanceof FieldInsnNode field && (origin.getOpcode() == Opcodes.GETFIELD
                || origin.getOpcode() == Opcodes.GETSTATIC)) return Type.getType(field.desc);
        int opcode = origin.getOpcode();
        return switch (opcode) {
            case Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1, Opcodes.ICONST_2,
                    Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5, Opcodes.BIPUSH, Opcodes.SIPUSH,
                    Opcodes.IADD, Opcodes.ISUB, Opcodes.IMUL, Opcodes.IDIV, Opcodes.IREM, Opcodes.INEG,
                    Opcodes.IAND, Opcodes.IOR, Opcodes.IXOR, Opcodes.ISHL, Opcodes.ISHR, Opcodes.IUSHR,
                    Opcodes.I2B, Opcodes.I2C, Opcodes.I2S, Opcodes.L2I, Opcodes.F2I, Opcodes.D2I -> Type.INT_TYPE;
            case Opcodes.LCONST_0, Opcodes.LCONST_1, Opcodes.LADD, Opcodes.LSUB, Opcodes.LMUL,
                    Opcodes.LDIV, Opcodes.LREM, Opcodes.LNEG, Opcodes.LAND, Opcodes.LOR, Opcodes.LXOR,
                    Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR, Opcodes.I2L, Opcodes.F2L, Opcodes.D2L -> Type.LONG_TYPE;
            case Opcodes.FCONST_0, Opcodes.FCONST_1, Opcodes.FCONST_2, Opcodes.FADD, Opcodes.FSUB,
                    Opcodes.FMUL, Opcodes.FDIV, Opcodes.FREM, Opcodes.FNEG, Opcodes.I2F, Opcodes.L2F, Opcodes.D2F -> Type.FLOAT_TYPE;
            case Opcodes.DCONST_0, Opcodes.DCONST_1, Opcodes.DADD, Opcodes.DSUB, Opcodes.DMUL,
                    Opcodes.DDIV, Opcodes.DREM, Opcodes.DNEG, Opcodes.I2D, Opcodes.L2D, Opcodes.F2D -> Type.DOUBLE_TYPE;
            case Opcodes.IALOAD, Opcodes.BALOAD, Opcodes.CALOAD, Opcodes.SALOAD, Opcodes.ARRAYLENGTH,
                    Opcodes.LCMP, Opcodes.FCMPL, Opcodes.FCMPG, Opcodes.DCMPL, Opcodes.DCMPG,
                    Opcodes.INSTANCEOF -> Type.INT_TYPE;
            case Opcodes.LALOAD -> Type.LONG_TYPE;
            case Opcodes.FALOAD -> Type.FLOAT_TYPE;
            case Opcodes.DALOAD -> Type.DOUBLE_TYPE;
            default -> null;
        };
    }

    private static Type computationType(Type type) {
        return type.getSort() <= Type.INT ? Type.INT_TYPE : type;
    }

    private static Type promote(Type left, Type right) {
        if (left.equals(Type.DOUBLE_TYPE) || right.equals(Type.DOUBLE_TYPE)) return Type.DOUBLE_TYPE;
        if (left.equals(Type.FLOAT_TYPE) || right.equals(Type.FLOAT_TYPE)) return Type.FLOAT_TYPE;
        if (left.equals(Type.LONG_TYPE) || right.equals(Type.LONG_TYPE)) return Type.LONG_TYPE;
        return Type.INT_TYPE;
    }

    private static boolean isShift(int opcode) {
        return opcode == Opcodes.ISHL || opcode == Opcodes.ISHR || opcode == Opcodes.IUSHR
                || opcode == Opcodes.LSHL || opcode == Opcodes.LSHR || opcode == Opcodes.LUSHR;
    }

    private static boolean isBitwise(int opcode) {
        return opcode == Opcodes.IAND || opcode == Opcodes.IOR || opcode == Opcodes.IXOR
                || opcode == Opcodes.LAND || opcode == Opcodes.LOR || opcode == Opcodes.LXOR;
    }

    private static boolean isArithmetic(int opcode) {
        return inputCount(opcode) != 0;
    }

    private static int inputCount(int opcode) {
        return switch (opcode) {
            case Opcodes.INEG, Opcodes.LNEG, Opcodes.FNEG, Opcodes.DNEG -> 1;
            case Opcodes.IADD, Opcodes.ISUB, Opcodes.IMUL, Opcodes.IDIV, Opcodes.IREM,
                    Opcodes.LADD, Opcodes.LSUB, Opcodes.LMUL, Opcodes.LDIV, Opcodes.LREM,
                    Opcodes.FADD, Opcodes.FSUB, Opcodes.FMUL, Opcodes.FDIV, Opcodes.FREM,
                    Opcodes.DADD, Opcodes.DSUB, Opcodes.DMUL, Opcodes.DDIV, Opcodes.DREM,
                    Opcodes.IAND, Opcodes.IOR, Opcodes.IXOR, Opcodes.LAND, Opcodes.LOR, Opcodes.LXOR,
                    Opcodes.ISHL, Opcodes.ISHR, Opcodes.IUSHR, Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR -> 2;
            default -> 0;
        };
    }

    private static int arithmeticOpcode(Type type, int original) {
        int operation = switch (original) {
            case Opcodes.IADD, Opcodes.LADD, Opcodes.FADD, Opcodes.DADD -> Opcodes.IADD;
            case Opcodes.ISUB, Opcodes.LSUB, Opcodes.FSUB, Opcodes.DSUB -> Opcodes.ISUB;
            case Opcodes.IMUL, Opcodes.LMUL, Opcodes.FMUL, Opcodes.DMUL -> Opcodes.IMUL;
            case Opcodes.IDIV, Opcodes.LDIV, Opcodes.FDIV, Opcodes.DDIV -> Opcodes.IDIV;
            case Opcodes.IREM, Opcodes.LREM, Opcodes.FREM, Opcodes.DREM -> Opcodes.IREM;
            case Opcodes.INEG, Opcodes.LNEG, Opcodes.FNEG, Opcodes.DNEG -> Opcodes.INEG;
            case Opcodes.IAND, Opcodes.LAND -> Opcodes.IAND;
            case Opcodes.IOR, Opcodes.LOR -> Opcodes.IOR;
            case Opcodes.IXOR, Opcodes.LXOR -> Opcodes.IXOR;
            case Opcodes.ISHL, Opcodes.LSHL -> Opcodes.ISHL;
            case Opcodes.ISHR, Opcodes.LSHR -> Opcodes.ISHR;
            case Opcodes.IUSHR, Opcodes.LUSHR -> Opcodes.IUSHR;
            default -> throw new IllegalArgumentException("Not an arithmetic opcode " + original);
        };
        if (operation == Opcodes.IAND || operation == Opcodes.IOR || operation == Opcodes.IXOR
                || operation == Opcodes.ISHL || operation == Opcodes.ISHR || operation == Opcodes.IUSHR) {
            return type.equals(Type.LONG_TYPE) ? operation + 1 : operation;
        }
        if (type.equals(Type.LONG_TYPE)) return operation + 1;
        if (type.equals(Type.FLOAT_TYPE)) return operation + 2;
        if (type.equals(Type.DOUBLE_TYPE)) return operation + 3;
        return operation;
    }

    private static Type conversionTarget(int opcode) {
        return switch (opcode) {
            case Opcodes.I2B -> Type.BYTE_TYPE;
            case Opcodes.I2C -> Type.CHAR_TYPE;
            case Opcodes.I2S -> Type.SHORT_TYPE;
            case Opcodes.I2L, Opcodes.F2L, Opcodes.D2L -> Type.LONG_TYPE;
            case Opcodes.I2F, Opcodes.L2F, Opcodes.D2F -> Type.FLOAT_TYPE;
            case Opcodes.I2D, Opcodes.L2D, Opcodes.F2D -> Type.DOUBLE_TYPE;
            case Opcodes.L2I, Opcodes.F2I, Opcodes.D2I -> Type.INT_TYPE;
            default -> throw new IllegalArgumentException("Not a numeric conversion " + opcode);
        };
    }

    private static boolean isNumericConversion(int opcode) {
        return opcode >= Opcodes.I2L && opcode <= Opcodes.D2F
                || opcode == Opcodes.I2B || opcode == Opcodes.I2C || opcode == Opcodes.I2S;
    }

    private static boolean isIntegerCompare(int opcode) {
        return opcode >= Opcodes.IF_ICMPEQ && opcode <= Opcodes.IF_ICMPLE;
    }

    private static boolean isFloatingCompare(int opcode) {
        return opcode == Opcodes.FCMPL || opcode == Opcodes.FCMPG;
    }

    private static boolean isUnaryIntegerCompare(int opcode) {
        return opcode >= Opcodes.IFEQ && opcode <= Opcodes.IFLE;
    }

    private static boolean isArrayStore(int opcode) {
        return opcode >= Opcodes.IASTORE && opcode <= Opcodes.SASTORE;
    }

    private static boolean isArrayLoad(int opcode) {
        return opcode >= Opcodes.IALOAD && opcode <= Opcodes.SALOAD;
    }

    private static boolean isStackOperation(int opcode) {
        return opcode >= Opcodes.POP && opcode <= Opcodes.SWAP;
    }

    private static int branchOpcode(int opcode) {
        return switch (opcode) {
            case Opcodes.IF_ICMPEQ -> Opcodes.IFEQ;
            case Opcodes.IF_ICMPNE -> Opcodes.IFNE;
            case Opcodes.IF_ICMPLT -> Opcodes.IFLT;
            case Opcodes.IF_ICMPGE -> Opcodes.IFGE;
            case Opcodes.IF_ICMPGT -> Opcodes.IFGT;
            case Opcodes.IF_ICMPLE -> Opcodes.IFLE;
            default -> throw new IllegalArgumentException("Not an integer comparison " + opcode);
        };
    }

    private static boolean isLoadOrStore(int opcode) {
        return opcode >= Opcodes.ILOAD && opcode <= Opcodes.ALOAD
                || opcode >= Opcodes.ISTORE && opcode <= Opcodes.ASTORE;
    }

    private static boolean isLoad(int opcode) {
        return opcode >= Opcodes.ILOAD && opcode <= Opcodes.ALOAD;
    }

    private AbstractInsnNode instruction(int index) {
        return flow.instruction(index);
    }

    private void issue(String code, int index, int parameter, String message) {
        String detail = binding.synthetic() ? message + "; recursive origins=" + binding.recursiveOrigins() : message;
        issues.add(new Diagnostic(code, binding.original(), index, parameter, detail));
    }
}
