package love.crysh.mixinta.analysis.plan;

import love.crysh.mixinta.analysis.declaration.Migration;
import love.crysh.mixinta.analysis.declaration.ParameterRewriteBinding;
import love.crysh.mixinta.analysis.declaration.RepresentationMigration;
import love.crysh.mixinta.analysis.representation.MethodBodyRewriteAnalyzer;
import love.crysh.mixinta.analysis.representation.PrimitiveMethodBodyAnalyzer;
import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.bytecode.InputSymbols;
import love.crysh.mixinta.bytecode.PrimitiveConversions;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.model.InstructionLocation;
import love.crysh.mixinta.model.MethodKey;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** 根据共同类型事实生成唯一调用动作、局部布局和完整方法体计划。 */
public final class ParameterRewritePlanner {
    private ParameterRewritePlanner() { }

    public static ParameterRewritePlan plan(ParameterRewriteBinding binding, Map<String, ClassNode> classes,
            Map<MethodKey, Migration> targets, InputSymbols symbols, ClassHierarchy hierarchy,
            List<Diagnostic> diagnostics, PrimitiveMethodBodyAnalyzer.SignatureFacts facts) {
        MethodNode body = ClassFiles.findMethod(classes.get(binding.original().owner()), binding.original().name(), binding.original().descriptor());
        boolean numeric = numericChange(binding.original().descriptor(), binding.implementation().descriptor());
        boolean reference = referenceChange(binding.original().descriptor(), binding.implementation().descriptor());
        if (facts != null) {
            numeric |= facts.calls().entrySet().stream().anyMatch(entry -> numericChange(
                    ((MethodInsnNode) body.instructions.get(entry.getKey())).desc, entry.getValue().descriptor()));
            for (var entry : facts.types().entrySet()) {
                if (!(entry.getKey() instanceof MethodInsnNode call) || !facts.migrated().contains(entry.getKey())) continue;
                Type before = Type.getReturnType(call.desc);
                numeric |= PrimitiveConversions.isNumeric(before) && PrimitiveConversions.isNumeric(entry.getValue()) && !before.equals(entry.getValue());
                reference |= before.equals(Type.LONG_TYPE) && entry.getValue().getSort() == Type.OBJECT;
            }
        }
        List<MethodBodyEdits> edits = new ArrayList<>();
        if (numeric) {
            MethodBodyEdits collected = PrimitiveMethodBodyAnalyzer.collect(binding, classes, targets, symbols, hierarchy, diagnostics, facts);
            if (collected != null) edits.add(collected);
        }
        if (reference) {
            MethodBodyEdits collected = MethodBodyRewriteAnalyzer.collect(binding, classes, targets, symbols, hierarchy, diagnostics, facts);
            if (collected != null) edits.add(collected);
        }
        return edits.isEmpty() && !RepresentationMigration.objectChange(binding.original().descriptor(), binding.implementation().descriptor())
                ? null : build(binding, edits, classes, diagnostics, facts);
    }

    public static ParameterRewritePlan build(ParameterRewriteBinding binding, List<MethodBodyEdits> fragments,
            Map<String, ClassNode> classes, List<Diagnostic> diagnostics, PrimitiveMethodBodyAnalyzer.SignatureFacts facts) {
        int start = diagnostics.size();
        MethodKey method = binding.original();
        MethodNode body = ClassFiles.findMethod(classes.get(method.owner()), method.name(), method.descriptor());
        Map<Integer, Type> locals = new TreeMap<>();
        Map<Integer, Type> increments = new TreeMap<>();
        Map<Integer, MethodKey> encoders = new TreeMap<>();
        Map<Integer, List<Type>> sources = new TreeMap<>();
        Map<Integer, ParameterRewritePlan.Invocation> calls = new TreeMap<>();
        Set<Integer> returns = new LinkedHashSet<>();
        List<ParameterRewritePlan.LocalRange> ranges = new ArrayList<>();
        List<ParameterRewritePlan.PrimitiveOperation> primitive = new ArrayList<>();
        for (MethodBodyEdits fragment : fragments) {
            merge(locals, fragment.locals(), method, "MIXED_REWRITE_LOCAL_TYPE_CONFLICT", diagnostics);
            merge(increments, fragment.increments(), method, "MIXED_REWRITE_LOCAL_TYPE_CONFLICT", diagnostics);
            merge(encoders, fragment.returnEncoders(), method, "MIXED_REWRITE_RETURN_CONFLICT", diagnostics);
            merge(sources, fragment.sourceInputs(), method, "MIXED_REWRITE_CALL_CONFLICT", diagnostics);
            fragment.invocations().forEach(call -> merge(calls, Map.of(call.instruction(), call), method, "MIXED_REWRITE_CALL_CONFLICT", diagnostics));
            returns.addAll(fragment.referenceReturns());
            primitive.addAll(fragment.primitiveOperations());
            for (var candidate : fragment.ranges()) addRange(ranges, candidate, method, diagnostics);
        }
        Set<Integer> primitivePositions = primitive.stream().map(ParameterRewritePlan.PrimitiveOperation::instruction)
                .collect(java.util.stream.Collectors.toSet());
        List<RepresentationPlan> operationSets = fragments.stream().map(MethodBodyEdits::operations).map(plan -> new RepresentationPlan(
                plan.edits(), plan.arguments(), plan.locals(), plan.bridges(), plan.changes(), plan.dependencies(), plan.methodSignatures(),
                plan.planningConflicts(), plan.signatureRewrites(), plan.stackEdits().stream()
                .filter(edit -> !primitivePositions.contains(edit.location().instruction())).toList())).toList();
        var combined = RepresentationPlanMerger.merge(operationSets, classes);
        combined.conflicts().forEach(conflict -> diagnostics.add(new Diagnostic(conflict.code(), conflict.location().method(),
                conflict.location().instruction(), -1, conflict.message())));
        if (combined.plan().isEmpty() || diagnostics.size() != start) return null;
        RepresentationPlan operations = completeCalls(combined.plan().orElseThrow(), calls, body, binding, facts, diagnostics);
        int entry = ParameterRewritePlan.entrySlots(body.access, binding.implementation().descriptor());
        Map<Integer, Integer> parameterWidths = new LinkedHashMap<>();
        int oldSlot = (body.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
        Type[] before = Type.getArgumentTypes(binding.original().descriptor());
        Type[] after = Type.getArgumentTypes(binding.implementation().descriptor());
        for (int parameter = 0; parameter < before.length; parameter++) {
            parameterWidths.put(oldSlot, after[parameter].getSize());
            oldSlot += before[parameter].getSize();
        }
        Map<Integer, Integer> layout = new LinkedHashMap<>();
        int next = entry;
        if ((body.access & Opcodes.ACC_STATIC) == 0) layout.put(0, 0);
        for (int slot = (body.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0; slot < body.maxLocals; slot++) {
            int width = parameterWidths.getOrDefault(slot, 1);
            for (int index = 0; index < body.instructions.size(); index++) {
                if (body.instructions.get(index) instanceof VarInsnNode access && access.var == slot) {
                    Type effective = locals.get(index);
                    int size = effective == null ? (access.getOpcode() == Opcodes.LLOAD || access.getOpcode() == Opcodes.LSTORE
                            || access.getOpcode() == Opcodes.DLOAD || access.getOpcode() == Opcodes.DSTORE ? 2 : 1) : effective.getSize();
                    width = Math.max(width, size);
                }
                if (body.instructions.get(index) instanceof org.objectweb.asm.tree.IincInsnNode increment
                        && increment.var == slot && increments.containsKey(index)) width = Math.max(width, increments.get(index).getSize());
            }
            layout.put(slot, next);
            next += width;
        }
        int required = Math.max(next, body.maxLocals + entry);
        required += primitive.stream().mapToInt(operation -> operation.stackTypes().stream().mapToInt(Type::getSize).sum()).sum();
        required += RepresentationPlanMerger.temporaryLocals(operations, classes).getOrDefault(method, 0);
        for (var source : sources.entrySet()) {
            MethodInsnNode call = (MethodInsnNode) body.instructions.get(source.getKey());
            required += source.getValue().stream().mapToInt(Type::getSize).sum()
                    - java.util.Arrays.stream(Type.getArgumentTypes(call.desc)).mapToInt(Type::getSize).sum();
        }
        if (required > 65535) diagnostics.add(new Diagnostic("LOCAL_VARIABLE_LIMIT", method, -1, -1,
                "Parameter rewrite requires " + required + " local slots"));
        if (diagnostics.size() != start) return null;
        return new ParameterRewritePlan(binding, locals, ranges, returns, encoders, List.copyOf(calls.values()), sources,
                operations, layout, primitive, increments, body.instructions.size(), required);
    }

    private static RepresentationPlan completeCalls(RepresentationPlan plan, Map<Integer, ParameterRewritePlan.Invocation> invocations,
            MethodNode body, ParameterRewriteBinding binding, PrimitiveMethodBodyAnalyzer.SignatureFacts facts, List<Diagnostic> diagnostics) {
        Map<Integer, List<RepresentationPlan.Argument>> grouped = new TreeMap<>();
        plan.arguments().forEach(argument -> grouped.computeIfAbsent(argument.location().instruction(), key -> new ArrayList<>()).add(argument));
        List<RepresentationPlan.Argument> arguments = new ArrayList<>();
        for (var group : grouped.entrySet()) {
            int index = group.getKey();
            RepresentationPlan.Argument first = group.getValue().getFirst();
            ParameterRewritePlan.Invocation invocation = invocations.remove(index);
            if (invocation != null && !invocation.replacement().equals(first.implementation())) {
                diagnostics.add(new Diagnostic("MIXED_REWRITE_CALL_CONFLICT", binding.original(), index, -1,
                        invocation.replacement() + " conflicts with " + first.implementation()));
            }
            MethodInsnNode original = (MethodInsnNode) body.instructions.get(index);
            Type[] parameters = Type.getArgumentTypes(first.original().descriptor());
            for (int parameter = 0; parameter < parameters.length; parameter++) {
                int position = parameter;
                RepresentationPlan.Argument adaptation = group.getValue().stream().filter(value -> value.parameter() == position).findFirst().orElse(null);
                if (adaptation != null) {
                    arguments.add(adaptation);
                    continue;
                }
                Type actual = parameters[parameter];
                if (facts != null) {
                    var value = facts.flow().argument(index, original, parameter);
                    List<Type> known = value.origins().stream().map(facts.types()::get).filter(java.util.Objects::nonNull).distinct().toList();
                    if (known.size() == 1) actual = known.getFirst();
                }
                arguments.add(new RepresentationPlan.Argument(new InstructionLocation(binding.original(), index), first.original(), first.implementation(),
                        parameter, actual, null, binding.declaration().toString(), first.contributors()));
            }
        }
        return new RepresentationPlan(plan.edits(), arguments, plan.locals(), plan.bridges(), plan.changes(), plan.dependencies(),
                plan.methodSignatures(), plan.planningConflicts(), plan.signatureRewrites(), plan.stackEdits());
    }

    private static <T> void merge(Map<Integer, T> destination, Map<Integer, T> source, MethodKey method, String code, List<Diagnostic> diagnostics) {
        source.forEach((index, value) -> {
            T previous = destination.putIfAbsent(index, value);
            if (previous != null && !previous.equals(value)) diagnostics.add(new Diagnostic(code, method, index, -1, previous + " conflicts with " + value));
        });
    }

    private static void addRange(List<ParameterRewritePlan.LocalRange> ranges, ParameterRewritePlan.LocalRange candidate,
            MethodKey method, List<Diagnostic> diagnostics) {
        for (int index = 0; index < ranges.size(); index++) {
            var previous = ranges.get(index);
            if (previous.entry() != candidate.entry() || previous.end() <= candidate.start() || candidate.end() <= previous.start()) continue;
            if (!previous.type().equals(candidate.type())) {
                diagnostics.add(new Diagnostic("MIXED_REWRITE_LOCAL_TYPE_CONFLICT", method, candidate.start(), -1, previous + " conflicts with " + candidate));
                return;
            }
            candidate = new ParameterRewritePlan.LocalRange(candidate.entry(), Math.min(candidate.start(), previous.start()),
                    Math.max(candidate.end(), previous.end()), candidate.type());
            ranges.remove(index--);
        }
        ranges.add(candidate);
        ranges.sort(Comparator.comparingInt(ParameterRewritePlan.LocalRange::entry).thenComparingInt(ParameterRewritePlan.LocalRange::start));
    }

    private static boolean numericChange(String before, String after) {
        Type[] original = Type.getArgumentTypes(before);
        Type[] replacement = Type.getArgumentTypes(after);
        for (int index = 0; index < original.length; index++) if (!original[index].equals(replacement[index])
                && PrimitiveConversions.isNumeric(original[index]) && PrimitiveConversions.isNumeric(replacement[index])) return true;
        Type first = Type.getReturnType(before);
        Type second = Type.getReturnType(after);
        return !first.equals(second) && PrimitiveConversions.isNumeric(first) && PrimitiveConversions.isNumeric(second);
    }

    private static boolean referenceChange(String before, String after) {
        Type[] original = Type.getArgumentTypes(before);
        Type[] replacement = Type.getArgumentTypes(after);
        for (int index = 0; index < original.length; index++) if (original[index].equals(Type.LONG_TYPE) && replacement[index].getSort() == Type.OBJECT) return true;
        return Type.getReturnType(before).equals(Type.LONG_TYPE) && Type.getReturnType(after).getSort() == Type.OBJECT;
    }
}
