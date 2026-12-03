package love.crysh.mixinta.analysis.representation;

import love.crysh.mixinta.analysis.declaration.AlgorithmRule;
import love.crysh.mixinta.analysis.declaration.Migration;
import love.crysh.mixinta.analysis.declaration.ParameterRewriteBinding;
import love.crysh.mixinta.analysis.declaration.RepresentationRule;
import love.crysh.mixinta.analysis.declaration.RuleHelperResolver;
import love.crysh.mixinta.analysis.flow.MethodFlow;
import love.crysh.mixinta.analysis.flow.OriginValue;
import love.crysh.mixinta.analysis.plan.ParameterRewritePlan;
import love.crysh.mixinta.analysis.plan.RepresentationPlan;
import love.crysh.mixinta.analysis.plan.MethodBodyEdits;
import love.crysh.mixinta.analysis.plan.ParameterRewritePlanner;
import love.crysh.mixinta.anno.TypeRule;
import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.bytecode.InputSymbols;
import love.crysh.mixinta.bytecode.MethodReferences;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.diagnostic.MigrationRequirement;
import love.crysh.mixinta.model.DependencyKind;
import love.crysh.mixinta.model.InstructionLocation;
import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.model.MigrationDemand;
import love.crysh.mixinta.model.MigrationEvidence;
import love.crysh.mixinta.model.MigrationKind;
import love.crysh.mixinta.model.ProgramPoint;
import love.crysh.mixinta.model.PropagationEdge;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 在原方法来源图上联合收敛参数、算法结果与返回需求，成功后才生成可执行计划。 */
public final class MethodBodyRewriteAnalyzer {
    private record Choice(MethodKey helper, List<Type> arguments, Type result, RepresentationRule source,
            boolean original) {
        Choice {
            arguments = List.copyOf(arguments);
        }
    }

    private static final class Operation {
        final int index;
        final MethodInsnNode call;
        final List<Choice> choices = new ArrayList<>();
        boolean active;
        boolean queued;
        boolean hasAlgorithm;
        Operation(int index, MethodInsnNode call) {
            this.index = index;
            this.call = call;
        }
    }

    private final ParameterRewriteBinding binding;
    private final MethodNode method;
    private final ClassNode owner;
    private final MethodFlow flow;
    private final ClassHierarchy hierarchy;
    private final List<Diagnostic> diagnostics;
    private final Map<String, ClassNode> classes;
    private final PrimitiveMethodBodyAnalyzer.SignatureFacts facts;
    private final RuleAccess ruleAccess;
    private final Map<AbstractInsnNode, Set<Type>> domains = new IdentityHashMap<>();
    private final Set<AbstractInsnNode> touched = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<Integer, Type> parameterTypes = new HashMap<>();
    private final Map<MethodInsnNode, Operation> operations = new LinkedHashMap<>();
    private final List<RepresentationRule> rules = new ArrayList<>();
    private final ArrayDeque<Operation> pending = new ArrayDeque<>();
    private final Set<Diagnostic> issues = new LinkedHashSet<>();

    private MethodBodyRewriteAnalyzer(ParameterRewriteBinding binding, ClassNode owner, MethodNode method,
            ClassHierarchy hierarchy, List<Diagnostic> diagnostics, Map<String, ClassNode> classes,
            PrimitiveMethodBodyAnalyzer.SignatureFacts facts) {
        this.binding = binding;
        this.owner = owner;
        this.method = method;
        this.flow = facts == null ? new MethodFlow(owner.name, method) : facts.flow();
        this.hierarchy = hierarchy;
        this.diagnostics = diagnostics;
        this.classes = classes;
        this.facts = facts;
        this.ruleAccess = new RuleAccess(binding.original(), classes, diagnostics);
    }

    public static ParameterRewritePlan analyze(ParameterRewriteBinding binding, Map<String, ClassNode> classes,
            Map<MethodKey, Migration> migrations, InputSymbols symbols, ClassHierarchy hierarchy,
            List<Diagnostic> diagnostics) {
        return analyze(binding, classes, migrations, symbols, hierarchy, diagnostics, null);
    }

    public static ParameterRewritePlan analyze(ParameterRewriteBinding binding, Map<String, ClassNode> classes,
            Map<MethodKey, Migration> migrations, InputSymbols symbols, ClassHierarchy hierarchy,
            List<Diagnostic> diagnostics, PrimitiveMethodBodyAnalyzer.SignatureFacts facts) {
        MethodBodyEdits edits = collect(binding, classes, migrations, symbols, hierarchy, diagnostics, facts);
        return edits == null ? null : ParameterRewritePlanner.build(binding, List.of(edits), classes, diagnostics, facts);
    }

    public static MethodBodyEdits collect(ParameterRewriteBinding binding, Map<String, ClassNode> classes,
            Map<MethodKey, Migration> migrations, InputSymbols symbols, ClassHierarchy hierarchy,
            List<Diagnostic> diagnostics, PrimitiveMethodBodyAnalyzer.SignatureFacts facts) {
        ClassNode owner = classes.get(binding.original().owner());
        MethodNode method = owner == null ? null : ClassFiles.findMethod(owner, binding.original().name(), binding.original().descriptor());
        MethodNode placeholder = owner == null ? null : ClassFiles.findMethod(owner, binding.implementation().name(), binding.implementation().descriptor());
        if (method == null || !binding.synthetic() && placeholder == null) {
            diagnostics.add(new Diagnostic("PARAMETER_REWRITE_TARGET_NOT_FOUND", binding.original(), -1, -1,
                    "Original body and signature placeholder must both survive Mixin"));
            return null;
        }
        MethodBodyRewriteAnalyzer analyzer = new MethodBodyRewriteAnalyzer(binding, owner, method, hierarchy, diagnostics, classes, facts);
        if (analyzer.flow.failure() != null) {
            diagnostics.add(new Diagnostic("INVALID_PARAMETER_REWRITE_FLOW", binding.original(), -1, -1,
                    analyzer.flow.failure().getMessage()));
            return null;
        }
        return analyzer.analyze(migrations, symbols);
    }

    private MethodBodyEdits analyze(Map<MethodKey, Migration> migrations, InputSymbols symbols) {
        int start = diagnostics.size();
        if (facts != null) facts.types().forEach((origin, type) -> {
            domains.put(origin, new LinkedHashSet<>(Set.of(type)));
            if (type.getSort() == Type.OBJECT && facts.migrated().contains(origin)) touched.add(origin);
        });
        for (RepresentationRule rule : binding.representationRules()) {
            MethodKey helper = resolveHelper(rule.id(), rule.version(), rule.helper(), rule.mergedOwner());
            if (helper != null) {
                RepresentationRule resolved = new RepresentationRule(rule.id(), rule.version(), rule.kind(), rule.source(),
                        helper, rule.binding(), rule.parameter(), null);
                if (rules.stream().noneMatch(resolved::sameOperation)) rules.add(resolved);
            }
        }
        Map<AlgorithmRule, MethodKey> helpers = new HashMap<>();
        for (AlgorithmRule rule : binding.rules()) {
            MethodKey helper = resolveHelper(rule.id(), rule.version(), rule.helperDeclaration(), rule.mergedOwner());
            if (helper != null) helpers.put(rule, helper);
        }
        initializeParameters();
        validateMethodReferences(migrations, symbols);
        for (int index = 0; index < flow.instructionCount(); index++) {
            if (!flow.reachable(index) || !(flow.instruction(index) instanceof MethodInsnNode call)) continue;
            if (containerIntrinsic(call)) continue;
            Operation operation = new Operation(index, call);
            operations.put(call, operation);
            MethodKey original = new MethodKey(call.owner, call.name, call.desc);
            MethodKey selected = original;
            Migration migration = null;
            boolean relevant = migrations.keySet().stream().anyMatch(key -> key.name().equals(call.name) && key.descriptor().equals(call.desc))
                    || binding.rules().stream().anyMatch(rule -> rule.operation().name().equals(call.name)
                            && rule.operation().descriptor().equals(call.desc));
            if (relevant) {
                try {
                    selected = symbols.select(binding.implementation(), original, call.getOpcode(), call.itf, hierarchy);
                    migration = migrations.get(selected);
                } catch (IllegalArgumentException failure) {
                    problem("MISSING_HIERARCHY", index, -1, failure.getMessage());
                }
            }
            for (AlgorithmRule rule : binding.rules()) {
                if (call.getOpcode() != Opcodes.INVOKESTATIC || !rule.operation().equals(selected)) continue;
                MethodKey helper = helpers.get(rule);
                if (helper == null) continue;
                operation.hasAlgorithm = true;
                operation.choices.add(choice(helper, false));
            }
            if (migration != null) {
                if (operation.hasAlgorithm) problem("ALGORITHM_TARGET_CONFLICT", index, -1, original.toString());
                operation.choices.add(choice(migration.implementation(), false));
                operation.active = true;
            } else {
                for (RepresentationRule rule : rules) {
                    if (rule.kind() == TypeRule.Kind.SOURCE && original.equals(rule.source())) {
                        operation.choices.add(sourceChoice(call, rule));
                    }
                }
                operation.choices.add(choice(original, true));
            }
            if (facts != null && facts.calls().containsKey(index)) {
                operation.choices.clear();
                operation.choices.add(choice(facts.calls().get(index), false));
                operation.hasAlgorithm = true;
                operation.active = true;
            }
            Set<Type> possible = new LinkedHashSet<>();
            operation.choices.forEach(candidate -> possible.add(candidate.result()));
            Type inferred = facts == null ? null : facts.types().get(call);
            domains.put(call, inferred == null ? possible : new LinkedHashSet<>(Set.of(inferred)));
            if (inferred != null && touched.contains(call) && Type.getReturnType(call.desc).getSort() == Type.OBJECT
                    && !RepresentationQueries.isBox(call)) {
                operation.choices.replaceAll(candidate -> candidate.original()
                        ? new Choice(candidate.helper(), candidate.arguments(), inferred, candidate.source(), true) : candidate);
            }
            if (operation.active && Type.getReturnType(call.desc).equals(Type.LONG_TYPE)) touched.add(call);
        }
        Type oldReturn = Type.getReturnType(method.desc);
        Type newReturn = Type.getReturnType(binding.implementation().descriptor());
        if (!oldReturn.equals(newReturn)) {
            for (int index = 0; index < flow.instructionCount(); index++) {
                if (flow.reachable(index) && flow.instruction(index).getOpcode() == Opcodes.LRETURN) {
                    constrain(flow.top(index), Set.of(newReturn), index, -1);
                }
            }
        }
        schedule();
        while (!pending.isEmpty()) {
            Operation operation = pending.removeFirst();
            operation.queued = false;
            solve(operation);
            unifyLocals();
        }
        MethodBodyEdits plan = plan();
        for (Diagnostic issue : issues) diagnostics.add(withEvidence(issue));
        return diagnostics.size() == start ? plan : null;
    }

    private boolean containerIntrinsic(MethodInsnNode call) {
        return facts != null && touched.contains(call)
                && facts.types().containsKey(call)
                && (RepresentationQueries.isBox(call) || RepresentationQueries.isUnbox(call));
    }

    private Choice choice(MethodKey helper, boolean original) {
        return new Choice(helper, Arrays.asList(Type.getArgumentTypes(helper.descriptor())),
                Type.getReturnType(helper.descriptor()), null, original);
    }

    private void validateMethodReferences(Map<MethodKey, Migration> migrations, InputSymbols symbols) {
        MethodReferences.inspect(method, reference -> {
            if (reference.path().equals("call")) return;
            MethodKey symbol = reference.symbol();
            boolean relevant = migrations.keySet().stream().anyMatch(key -> key.name().equals(symbol.name())
                    && key.descriptor().equals(symbol.descriptor()));
            if (!relevant) return;
            try {
                MethodKey selected = symbols.select(binding.implementation(), symbol, reference.opcode(), reference.isInterface(), hierarchy);
                if (migrations.containsKey(selected)) {
                    problem("METHOD_HANDLE_NOT_IMPLEMENTED", reference.instruction(), -1,
                            "Method handle requires migration: " + selected);
                }
            } catch (IllegalArgumentException missing) {
                problem("MISSING_HIERARCHY", reference.instruction(), -1, missing.getMessage());
            }
        });
    }

    private Choice sourceChoice(MethodInsnNode call, RepresentationRule source) {
        List<Type> arguments = new ArrayList<>(Arrays.asList(Type.getArgumentTypes(call.desc)));
        if (source.binding() == TypeRule.Binding.ARGUMENT) {
            arguments.set(source.parameter(), Type.getArgumentTypes(source.helper().descriptor())[0]);
        }
        return new Choice(source.helper(), arguments, Type.getReturnType(source.helper().descriptor()), source, false);
    }

    private void initializeParameters() {
        Type[] before = Type.getArgumentTypes(method.desc);
        Type[] after = Type.getArgumentTypes(binding.implementation().descriptor());
        int slot = (method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
        for (int index = 0; index < before.length; index++) {
            parameterTypes.put(slot, after[index]);
            slot += before[index].getSize();
        }
        for (int index = 0; index < flow.instructionCount(); index++) {
            for (MethodFlow.ConsumedInput input : flow.inputs(flow.instruction(index))) {
                for (AbstractInsnNode origin : input.origins()) {
                    int originIndex = flow.indexOf(origin);
                    if (originIndex >= 0) continue;
                    Type type = parameterTypes.get(-1 - originIndex);
                    if (type == null) continue;
                    domains.put(origin, new LinkedHashSet<>(Set.of(type)));
                    if (type.getSort() == Type.OBJECT && isLongParameter(-1 - originIndex)) touched.add(origin);
                }
            }
        }
    }

    private boolean isLongParameter(int parameterSlot) {
        int slot = (method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
        for (Type type : Type.getArgumentTypes(method.desc)) {
            if (slot == parameterSlot) return type.equals(Type.LONG_TYPE);
            slot += type.getSize();
        }
        return false;
    }

    private Set<Type> domain(AbstractInsnNode origin) {
        return domains.computeIfAbsent(origin, ignored -> new LinkedHashSet<>(Set.of(Type.LONG_TYPE)));
    }

    private Set<Type> possible(OriginValue value) {
        if (value == null || value.origins().isEmpty()) return Set.of();
        Set<Type> result = new LinkedHashSet<>();
        boolean requiresReference = false;
        for (AbstractInsnNode origin : value.origins()) {
            Set<Type> types = domain(origin);
            result.addAll(types);
            requiresReference |= touched.contains(origin) && !types.isEmpty()
                    && types.stream().allMatch(type -> type.getSort() == Type.OBJECT);
        }
        if (requiresReference) result.remove(Type.LONG_TYPE);
        return result;
    }

    private boolean touches(OriginValue value) {
        return value != null && value.origins().stream().anyMatch(touched::contains);
    }

    private void constrain(OriginValue value, Set<Type> allowed, int index, int parameter) {
        if (value == null) return;
        for (AbstractInsnNode origin : value.origins()) {
            Set<Type> choices = domain(origin);
            Set<Type> kept = choices.stream().filter(type -> allowed.stream().anyMatch(required -> compatible(required, type)))
                    .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
            if (!kept.equals(choices)) {
                choices.retainAll(kept);
                schedule();
            }
            if (choices.isEmpty()) {
                problem("MIXED_PARAMETER_REWRITE_SOURCE", index, parameter,
                        "Source " + flow.indexOf(origin) + " cannot satisfy " + allowed);
            }
            if (oldLongOrigin(origin) && allowed.stream().noneMatch(Type.LONG_TYPE::equals) && touched.add(origin)) schedule();
        }
    }

    private boolean oldLongOrigin(AbstractInsnNode origin) {
        int index = flow.indexOf(origin);
        if (index < 0) return isLongParameter(-1 - index);
        if (origin instanceof MethodInsnNode call) return Type.getReturnType(call.desc).equals(Type.LONG_TYPE);
        return true;
    }

    private boolean compatible(Type expected, Type actual) {
        if (expected.equals(actual)) return true;
        return expected.getSort() == Type.OBJECT && actual.getSort() == Type.OBJECT
                && hierarchy.isAssignable(expected.getInternalName(), actual.getInternalName());
    }

    private void solve(Operation operation) {
        Type[] oldArguments = Type.getArgumentTypes(operation.call.desc);
        boolean changedInput = false;
        for (int parameter = 0; parameter < oldArguments.length; parameter++) {
            if (oldArguments[parameter].equals(Type.LONG_TYPE)
                    && touches(flow.argument(operation.index, operation.call, parameter))) changedInput = true;
        }
        if (!operation.active && !changedInput && !touched.contains(operation.call)) return;
        if (!operation.active) {
            operation.active = true;
            if (Type.getReturnType(operation.call.desc).equals(Type.LONG_TYPE) && touched.add(operation.call)) schedule();
        }
        int before = operation.choices.size();
        operation.choices.removeIf(candidate -> !accepts(operation, candidate));
        if (operation.choices.size() != before) schedule();
        if (operation.choices.isEmpty()) return;
        Set<Type> outputs = operation.choices.stream().map(Choice::result)
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        constrain(OriginValue.of(1, operation.call), outputs, operation.index, -1);
        for (int parameter = 0; parameter < oldArguments.length; parameter++) {
            if (!oldArguments[parameter].equals(Type.LONG_TYPE)) continue;
            Set<Type> inputs = new LinkedHashSet<>();
            for (Choice candidate : operation.choices) {
                if (discardedSourceArgument(candidate, parameter)) {
                    inputs.addAll(possible(flow.argument(operation.index, operation.call, parameter)));
                } else {
                    inputs.add(candidate.arguments().get(parameter));
                }
                if (candidate.original() && !operation.hasAlgorithm) {
                    for (RepresentationRule rule : rules) {
                        if (rule.kind() == TypeRule.Kind.ENCODE) inputs.add(Type.getArgumentTypes(rule.helper().descriptor())[0]);
                    }
                }
            }
            constrain(flow.argument(operation.index, operation.call, parameter), inputs, operation.index, parameter);
        }
    }

    private boolean accepts(Operation operation, Choice candidate) {
        if (domain(operation.call).stream().noneMatch(type -> compatible(type, candidate.result()))) return false;
        Type[] before = Type.getArgumentTypes(operation.call.desc);
        for (int parameter = 0; parameter < before.length; parameter++) {
            if (!before[parameter].equals(Type.LONG_TYPE)) continue;
            if (discardedSourceArgument(candidate, parameter)) continue;
            Type expected = candidate.arguments().get(parameter);
            OriginValue argument = flow.argument(operation.index, operation.call, parameter);
            boolean matches = argument != null && !argument.origins().isEmpty()
                    && argument.origins().stream().allMatch(origin -> domain(origin).stream().anyMatch(type ->
                            compatible(expected, type) || candidate.original() && !operation.hasAlgorithm
                                    && expected.equals(Type.LONG_TYPE) && hasEncoder(type)));
            if (!matches) return false;
        }
        return true;
    }

    private static boolean discardedSourceArgument(Choice choice, int parameter) {
        return choice.source() != null && (choice.source().binding() == TypeRule.Binding.RECEIVER
                || choice.source().parameter() != parameter);
    }

    private void unifyLocals() {
        for (int index = 0; index < flow.instructionCount(); index++) {
            if (!flow.reachable(index)) continue;
            AbstractInsnNode instruction = flow.instruction(index);
            if (instruction instanceof VarInsnNode variable
                    && (variable.getOpcode() == Opcodes.LLOAD || variable.getOpcode() == Opcodes.LSTORE)) {
                OriginValue value = variable.getOpcode() == Opcodes.LLOAD ? flow.local(index, variable.var) : flow.top(index);
                if (touches(value)) constrain(value, possible(value), index, -1);
            }
        }
    }

    private void schedule() {
        for (Operation operation : operations.values()) {
            if (operation.queued) continue;
            operation.queued = true;
            pending.addLast(operation);
        }
    }

    private boolean hasEncoder(Type type) {
        return rules.stream().anyMatch(rule -> rule.kind() == TypeRule.Kind.ENCODE
                && Type.getArgumentTypes(rule.helper().descriptor())[0].equals(type));
    }

    private MethodKey encoder(Type type, int index) {
        List<RepresentationRule> matches = rules.stream().filter(rule -> rule.kind() == TypeRule.Kind.ENCODE
                && Type.getArgumentTypes(rule.helper().descriptor())[0].equals(type)).toList();
        if (matches.size() != 1) {
            problem(matches.isEmpty() ? "MISSING_ENCODE_RULE" : "AMBIGUOUS_ENCODE_RULE", index, -1, type.toString());
            return null;
        }
        return ruleAccess.callable(matches.getFirst().helper());
    }

    private Type resolved(OriginValue value, int index) {
        if (!touches(value)) return Type.LONG_TYPE;
        Set<Type> types = new LinkedHashSet<>();
        boolean settled = true;
        for (AbstractInsnNode origin : value.origins()) {
            Set<Type> choices = domain(origin);
            types.addAll(choices);
            settled &= choices.size() == 1;
        }
        if (settled && types.size() == 1) return types.iterator().next();
        if (settled && !types.isEmpty() && types.stream().allMatch(type -> type.getSort() == Type.OBJECT)) {
            Type common = types.iterator().next();
            for (Type type : types) common = Type.getObjectType(hierarchy.commonSuperType(common.getInternalName(), type.getInternalName()));
            return common;
        }
        problem("UNRESOLVED_METHOD_BODY_VALUE", index, -1, "Possible representations " + types);
        return Type.LONG_TYPE;
    }

    private MethodBodyEdits plan() {
        Map<Integer, Type> locals = new LinkedHashMap<>();
        List<ParameterRewritePlan.LocalRange> localRanges = new ArrayList<>();
        Set<Integer> returns = new LinkedHashSet<>();
        Map<Integer, MethodKey> encoders = new LinkedHashMap<>();
        List<ParameterRewritePlan.Invocation> calls = new ArrayList<>();
        Map<Integer, List<Type>> sourceInputs = new LinkedHashMap<>();
        List<RepresentationPlan.Edit> edits = new ArrayList<>();
        List<RepresentationPlan.Argument> arguments = new ArrayList<>();
        List<RepresentationPlan.StackEdit> stacks = new ArrayList<>();
        for (int index = 0; index < flow.instructionCount(); index++) {
            if (!(flow.instruction(index) instanceof MethodInsnNode call) || !containerIntrinsic(call)) continue;
            Type type = facts.types().get(call);
            if (RepresentationQueries.isBox(call)) {
                edits.add(new RepresentationPlan.Edit(location(index), RepresentationPlan.Action.REMOVE_BOXING, null, type, null, -1));
            } else {
                List<RepresentationRule> matches = rules.stream().filter(rule -> rule.kind() == TypeRule.Kind.READ
                        && compatible(Type.getArgumentTypes(rule.helper().descriptor())[0], type)
                        && compatible(type, Type.getReturnType(rule.helper().descriptor()))).toList();
                if (matches.size() != 1) {
                    problem(matches.isEmpty() ? "MISSING_READ_RULE" : "AMBIGUOUS_READ_RULE", index, -1, type.toString());
                } else {
                    edits.add(new RepresentationPlan.Edit(location(index), RepresentationPlan.Action.REPLACE_UNBOXING,
                            ruleAccess.callable(matches.getFirst().helper()), type, null, -1));
                }
            }
        }
        for (Operation operation : operations.values()) {
            if (!operation.active) continue;
            if (operation.choices.size() != 1) {
                problem(operation.choices.isEmpty() ? "INVALID_ALGORITHM_ARGUMENT_MAPPING" : "AMBIGUOUS_PARAMETER_REWRITE_OPERATION",
                        operation.index, -1, operation.call.owner + "." + operation.call.name + operation.call.desc
                                + " candidates=" + operation.choices.stream().map(Choice::helper).toList());
                continue;
            }
            Choice choice = operation.choices.getFirst();
            MethodKey original = new MethodKey(operation.call.owner, operation.call.name, operation.call.desc);
            if (choice.source() != null) {
                RepresentationRule rule = choice.source();
                edits.add(new RepresentationPlan.Edit(location(operation.index), RepresentationPlan.Action.REPLACE_PRODUCER,
                        ruleAccess.callable(choice.helper()), choice.result(), rule.binding(), rule.parameter()));
                Type[] types = Type.getArgumentTypes(operation.call.desc);
                for (int parameter = 0; parameter < types.length; parameter++) {
                    types[parameter] = operandType(flow.argument(operation.index, operation.call, parameter), types[parameter]);
                }
                sourceInputs.put(operation.index, List.of(types));
            } else if (!choice.original()) {
                calls.add(new ParameterRewritePlan.Invocation(operation.index, original, ruleAccess.callable(choice.helper())));
            } else {
                Type[] oldArguments = Type.getArgumentTypes(operation.call.desc);
                for (int parameter = 0; parameter < oldArguments.length; parameter++) {
                    if (!oldArguments[parameter].equals(Type.LONG_TYPE)) continue;
                    Type type = operandType(flow.argument(operation.index, operation.call, parameter), oldArguments[parameter]);
                    if (type.equals(oldArguments[parameter])) continue;
                    if (type.getSort() != Type.OBJECT) continue;
                    MethodKey encode = encoder(type, operation.index);
                    if (encode != null) {
                        arguments.add(new RepresentationPlan.Argument(location(operation.index), original, original, parameter,
                                type, encode, binding.declaration().toString(), List.of()));
                    }
                }
            }
        }
        Type newReturn = Type.getReturnType(binding.implementation().descriptor());
        for (int index = 0; index < flow.instructionCount(); index++) {
            if (!flow.reachable(index)) continue;
            AbstractInsnNode instruction = flow.instruction(index);
            if (instruction instanceof VarInsnNode variable
                    && (variable.getOpcode() == Opcodes.LLOAD || variable.getOpcode() == Opcodes.LSTORE)) {
                Type type = resolved(variable.getOpcode() == Opcodes.LLOAD ? flow.local(index, variable.var) : flow.top(index), index);
                if (!type.equals(Type.LONG_TYPE)) locals.put(index, type);
            } else if (instruction.getOpcode() == Opcodes.LRETURN) {
                Type type = resolved(flow.top(index), index);
                if (newReturn.getSort() == Type.OBJECT) {
                    boolean compatibleReturn = flow.top(index).origins().stream().allMatch(origin ->
                            domain(origin).size() == 1 && compatible(newReturn, domain(origin).iterator().next()));
                    if (!compatibleReturn) problem("UNRESOLVED_METHOD_BODY_RETURN", index, -1, type + " -> " + newReturn);
                    else returns.add(index);
                } else if (type.getSort() == Type.OBJECT) {
                    MethodKey encode = encoder(type, index);
                    if (encode != null) encoders.put(index, encode);
                }
            } else if (instruction instanceof org.objectweb.asm.tree.TypeInsnNode cast && cast.getOpcode() == Opcodes.CHECKCAST
                    && cast.desc.equals("java/lang/Long") && touches(flow.top(index))) {
                edits.add(new RepresentationPlan.Edit(location(index), RepresentationPlan.Action.CAST_REFERENCE,
                        null, resolved(flow.top(index), index), null, -1));
            } else {
                StackOperations.Shuffle shuffle = StackOperations.shuffle(flow, index);
                if (shuffle != null) {
                    int first = flow.stackSize(index) - shuffle.inputs();
                    List<Type> types = new ArrayList<>();
                    boolean changed = false;
                    for (int value = first; value < flow.stackSize(index); value++) {
                        OriginValue source = flow.stack(index, value);
                        Type type = touches(source) ? resolved(source, index) : flow.stackType(index, value);
                        types.add(type);
                        changed |= touches(source) && type.getSize() != source.width();
                    }
                    if (changed) {
                        stacks.add(new RepresentationPlan.StackEdit(location(index), types, shuffle.order(), true, List.of(), List.of()));
                    }
                } else if (!(instruction instanceof MethodInsnNode)) {
                    for (MethodFlow.ConsumedInput input : flow.inputs(instruction)) {
                        OriginValue value = new OriginValue(1, input.origins());
                        if (touches(value) && resolved(value, index).getSort() == Type.OBJECT) {
                            problem("UNRESOLVED_PARAMETER_REWRITE_OPERATION", index, input.index(),
                                    "opcode=" + instruction.getOpcode() + " sources="
                                            + input.origins().stream().map(flow::indexOf).sorted().toList());
                        }
                    }
                }
            }
        }
        localMetadata(localRanges);
        RepresentationPlan metadata = facts == null ? null : facts.containerPlan();
        RepresentationPlan operationsPlan = new RepresentationPlan(edits, arguments,
                metadata == null ? List.of() : metadata.locals(), ruleAccess.bridges(), List.of(),
                metadata == null ? List.of() : metadata.dependencies(), metadata == null ? List.of() : metadata.methodSignatures(),
                List.of(), metadata == null ? List.of() : metadata.signatureRewrites(), stacks);
        return new MethodBodyEdits(locals, localRanges, returns, encoders, calls, sourceInputs, operationsPlan, List.of(), Map.of());
    }

    private Type operandType(OriginValue value, Type original) {
        if (touches(value)) return resolved(value, -1);
        if (facts == null || value == null) return original;
        Type actual = null;
        for (AbstractInsnNode origin : value.origins()) {
            Set<Type> choices = domains.get(origin);
            Type type = choices == null || choices.size() != 1 ? original : choices.iterator().next();
            if (actual == null) actual = type;
            else if (love.crysh.mixinta.bytecode.PrimitiveConversions.isNumeric(type)
                    && love.crysh.mixinta.bytecode.PrimitiveConversions.isNumeric(actual)
                    && type.getSort() > actual.getSort()) actual = type;
        }
        return actual == null ? original : actual;
    }

    private void localMetadata(List<ParameterRewritePlan.LocalRange> ranges) {
        if (method.localVariables == null) return;
        for (int entry = 0; entry < method.localVariables.size(); entry++) {
            var variable = method.localVariables.get(entry);
            if (!variable.desc.equals("J")) continue;
            int start = flow.indexOf(variable.start);
            int end = flow.indexOf(variable.end);
            List<ParameterRewritePlan.LocalRange> segments = new ArrayList<>();
            Type previous = null;
            int segmentStart = start;
            for (int index = Math.max(0, start); index < end; index++) {
                if (!flow.reachable(index) || variable.index >= flow.localCount(index)) continue;
                OriginValue value = flow.local(index, variable.index);
                if (value == null || value.width() != 2 || value.origins().isEmpty()) continue;
                Type type = resolved(value, index);
                if (previous != null && !previous.equals(type)) {
                    segments.add(new ParameterRewritePlan.LocalRange(entry, segmentStart, index, previous));
                    segmentStart = index;
                }
                previous = type;
            }
            Type parameter = parameterTypes.get(variable.index);
            if (previous == null && parameter != null && start <= firstExecutable()) previous = parameter;
            if (previous != null) {
                segments.add(new ParameterRewritePlan.LocalRange(entry, segmentStart, end, previous));
                if (segments.stream().anyMatch(range -> !range.type().equals(Type.LONG_TYPE))) ranges.addAll(segments);
            }
        }
        long count = method.localVariables.size() + ranges.size() - ranges.stream().map(ParameterRewritePlan.LocalRange::entry).distinct().count();
        if (count > 65535) problem("LOCAL_VARIABLE_TABLE_LIMIT", -1, -1, "Split local metadata requires " + count + " entries");
    }

    private int firstExecutable() {
        for (int index = 0; index < flow.instructionCount(); index++) if (flow.instruction(index).getOpcode() >= 0) return index;
        return flow.instructionCount();
    }

    private MethodKey resolveHelper(String id, int version, MethodKey declaration, String mergedOwner) {
        MethodKey helper = RuleHelperResolver.resolve(id, version, declaration,
                mergedOwner == null && !classes.containsKey(declaration.owner()) ? owner.name : mergedOwner, classes);
        if (helper == null) {
            problem("ALGORITHM_HELPER_UNAVAILABLE", -1, -1, "Rule=" + id + " must resolve to one merged static helper");
            return null;
        }
        return helper;
    }

    private InstructionLocation location(int index) { return new InstructionLocation(binding.original(), index); }

    private Diagnostic withEvidence(Diagnostic issue) {
        List<PropagationEdge> dependencies = new ArrayList<>();
        Set<Integer> visited = new LinkedHashSet<>();
        ArrayDeque<Integer> pendingSources = new ArrayDeque<>();
        if (issue.instruction() >= 0) pendingSources.add(issue.instruction());
        while (!pendingSources.isEmpty()) {
            int index = pendingSources.removeFirst();
            if (!visited.add(index) || index < 0) continue;
            List<OriginValue> inputs = new ArrayList<>();
            if (flow.instruction(index) instanceof MethodInsnNode call) {
                for (int parameter = 0; parameter < Type.getArgumentTypes(call.desc).length; parameter++) {
                    inputs.add(flow.argument(index, call, parameter));
                }
                if (call.getOpcode() != Opcodes.INVOKESTATIC) inputs.add(flow.receiver(index, call));
            } else {
                for (MethodFlow.ConsumedInput input : flow.inputs(flow.instruction(index))) {
                    inputs.add(new OriginValue(1, input.origins()));
                }
            }
            for (OriginValue input : inputs) {
                if (input == null) continue;
                for (AbstractInsnNode origin : input.origins()) {
                    int source = flow.indexOf(origin);
                    dependencies.add(new PropagationEdge(point(index), point(source), DependencyKind.SOURCE_RESULT));
                    pendingSources.addLast(source);
                }
            }
        }
        List<MigrationEvidence> requirements = new ArrayList<>();
        Type[] before = Type.getArgumentTypes(binding.original().descriptor());
        Type[] after = Type.getArgumentTypes(binding.implementation().descriptor());
        int slot = (method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
        for (int parameter = 0; parameter < before.length; parameter++) {
            if (!before[parameter].equals(after[parameter])) {
                requirements.add(new MigrationEvidence(new MigrationDemand(binding.declaration().toString(),
                        binding.original(), parameter, after[parameter].getDescriptor(), MigrationKind.PARAMETER),
                        dependencies, List.of(point(-1 - slot))));
            }
            slot += before[parameter].getSize();
        }
        Type oldReturn = Type.getReturnType(binding.original().descriptor());
        Type newReturn = Type.getReturnType(binding.implementation().descriptor());
        if (!oldReturn.equals(newReturn)) {
            requirements.add(new MigrationEvidence(new MigrationDemand(binding.declaration().toString(),
                    binding.original(), -1, newReturn.getDescriptor(), MigrationKind.RETURN_VALUE),
                    dependencies, issue.instruction() < 0 ? List.of() : List.of(point(issue.instruction()))));
        }
        return new Diagnostic(issue.code(), issue.method(), issue.instruction(), issue.parameter(), issue.message(),
                binding.declaration().toString(), dependencies.stream().distinct().toList(), List.of())
                .withMigrations(MigrationRequirement.fromEvidence(requirements));
    }

    private ProgramPoint point(int index) {
        if (index < 0) return new ProgramPoint(binding.original(), index, binding.original().toString(), "local=" + (-1 - index));
        AbstractInsnNode instruction = flow.instruction(index);
        String symbol = instruction instanceof MethodInsnNode call
                ? new MethodKey(call.owner, call.name, call.desc).toString() : "opcode=" + instruction.getOpcode();
        return new ProgramPoint(binding.original(), index, symbol);
    }

    private void problem(String code, int index, int parameter, String message) {
        issues.add(new Diagnostic(code, binding.original(), index, parameter, message));
    }
}
