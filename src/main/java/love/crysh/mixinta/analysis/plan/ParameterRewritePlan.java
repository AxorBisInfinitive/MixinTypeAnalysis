package love.crysh.mixinta.analysis.plan;

import love.crysh.mixinta.analysis.declaration.AlgorithmRule;
import love.crysh.mixinta.analysis.declaration.MixinAnnotations;
import love.crysh.mixinta.analysis.declaration.ParameterRewriteBinding;
import love.crysh.mixinta.analysis.flow.MethodFlow;
import love.crysh.mixinta.analysis.flow.OriginValue;
import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.model.MethodKey;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.LocalVariableAnnotationNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Rewrites one retained method body after every typed operation has been resolved. */
public final class ParameterRewritePlan {
    private static final String RULE = "Llove/crysh/mixinta/anno/TypeRule;";
    private static final String RULE_LIST = "Llove/crysh/mixinta/anno/TypeRule$List;";

    private record CallEdit(int instruction, MethodKey helper) { }

    private record SourceTypes(Set<Type> representations, boolean containsOtherSource) {
        SourceTypes {
            representations = Set.copyOf(representations);
        }

        boolean migrated() { return !representations.isEmpty(); }

        boolean unambiguous() { return migrated() && !containsOtherSource && representations.size() == 1; }
    }

    private final ParameterRewriteBinding binding;
    private final Set<Integer> referenceAccesses;
    private final Map<Integer, Type> referenceLocals;
    private final List<CallEdit> calls;

    private ParameterRewritePlan(ParameterRewriteBinding binding, Set<Integer> referenceAccesses,
            Map<Integer, Type> referenceLocals, List<CallEdit> calls) {
        this.binding = binding;
        this.referenceAccesses = Set.copyOf(referenceAccesses);
        this.referenceLocals = Map.copyOf(referenceLocals);
        this.calls = List.copyOf(calls);
    }

    public ParameterRewriteBinding binding() { return binding; }

    public static ParameterRewritePlan analyze(ParameterRewriteBinding binding, Map<String, ClassNode> classes,
            List<Diagnostic> diagnostics) {
        ClassNode owner = classes.get(binding.original().owner());
        MethodNode target = owner == null ? null
                : ClassFiles.findMethod(owner, binding.original().name(), binding.original().descriptor());
        if (target == null) {
            diagnostics.add(problem("PARAMETER_REWRITE_TARGET_NOT_FOUND", binding.original(), -1,
                    binding.original().toString()));
            return null;
        }
        MethodNode placeholder = ClassFiles.findMethod(owner, binding.implementation().name(), binding.implementation().descriptor());
        if (placeholder == null) {
            diagnostics.add(problem("PARAMETER_REWRITE_PLACEHOLDER_NOT_FOUND", binding.original(), -1,
                    binding.implementation().toString()));
            return null;
        }

        Map<Integer, Type> migratedParameters = migratedParameterSlots(target, binding.implementation());
        MethodFlow flow = new MethodFlow(owner.name, target);
        if (flow.failure() != null) {
            diagnostics.add(problem("INVALID_PARAMETER_REWRITE_FLOW", binding.original(), -1,
                    flow.failure().getMessage()));
            return null;
        }
        Map<String, MethodKey> helpers = resolveHelpers(binding, owner, diagnostics);
        Set<Integer> referenceAccesses = new HashSet<>();
        Map<Integer, Type> referenceLocals = new HashMap<>();
        List<CallEdit> calls = new ArrayList<>();
        Set<Integer> consumedOperations = new HashSet<>();
        AbstractInsnNode[] instructions = target.instructions.toArray();

        for (int index = 0; index < instructions.length; index++) {
            AbstractInsnNode instruction = instructions[index];
            if (instruction instanceof VarInsnNode variable
                    && (variable.getOpcode() == Opcodes.LLOAD || variable.getOpcode() == Opcodes.LSTORE)) {
                SourceTypes sources = sources(flow, flow.inputs(instruction), migratedParameters);
                if (!sources.migrated()) continue;
                if (!sources.unambiguous()) {
                    diagnostics.add(problem("MIXED_PARAMETER_REWRITE_LOCAL", binding.original(), index,
                            "A long local merges a migrated parameter with another source"));
                    continue;
                }
                referenceAccesses.add(index);
                if (!migratedParameters.containsKey(variable.var)) {
                    referenceLocals.put(variable.var, sources.representations().iterator().next());
                }
            }
        }

        for (int index = 0; index < instructions.length; index++) {
            AbstractInsnNode instruction = instructions[index];
            if (!(instruction instanceof MethodInsnNode invocation)) continue;
            SourceTypes callSources = invocationSources(flow, index, invocation, migratedParameters);
            if (!callSources.migrated()) continue;
            List<AlgorithmRule> matching = binding.rules().stream()
                    .filter(rule -> matches(invocation, rule.operation())).toList();
            if (matching.size() != 1) {
                diagnostics.add(problem(matching.isEmpty() ? "UNRESOLVED_PARAMETER_REWRITE_OPERATION"
                        : "AMBIGUOUS_PARAMETER_REWRITE_OPERATION", binding.original(), index,
                        invocation.owner + "." + invocation.name + invocation.desc + " candidates=" + matching.size()));
                continue;
            }
            AlgorithmRule rule = matching.getFirst();
            MethodKey helper = helpers.get(rule.id());
            if (helper == null) continue;
            Type[] oldArguments = Type.getArgumentTypes(invocation.desc);
            Type[] helperArguments = Type.getArgumentTypes(helper.descriptor());
            if (oldArguments.length != helperArguments.length) {
                diagnostics.add(problem("INVALID_ALGORITHM_HELPER_DESCRIPTOR", binding.original(), index,
                        invocation.desc + " -> " + helper.descriptor()));
                continue;
            }
            boolean compatible = true;
            for (int parameter = 0; parameter < oldArguments.length; parameter++) {
                SourceTypes argumentSources = sources(flow, flow.argument(index, invocation, parameter), migratedParameters);
                if (!argumentSources.migrated()) {
                    if (!oldArguments[parameter].equals(helperArguments[parameter])) {
                        diagnostics.add(problem("INVALID_ALGORITHM_ARGUMENT_MAPPING", binding.original(), index,
                                "Argument " + parameter + " " + oldArguments[parameter] + " -> " + helperArguments[parameter]));
                        compatible = false;
                    }
                } else if (!argumentSources.unambiguous()
                        || !argumentSources.representations().iterator().next().equals(helperArguments[parameter])) {
                    diagnostics.add(problem("INVALID_ALGORITHM_ARGUMENT_MAPPING", binding.original(), index,
                            "Argument " + parameter + " has mixed or incompatible migrated sources"));
                    compatible = false;
                }
            }
            if (compatible) {
                calls.add(new CallEdit(index, helper));
                consumedOperations.add(index);
            }
        }

        for (int index = 0; index < instructions.length; index++) {
            AbstractInsnNode instruction = instructions[index];
            if (instruction instanceof VarInsnNode variable
                    && (variable.getOpcode() == Opcodes.LLOAD || variable.getOpcode() == Opcodes.LSTORE)) continue;
            if (instruction instanceof MethodInsnNode && consumedOperations.contains(index)) continue;
            SourceTypes sources = sources(flow, flow.inputs(instruction), migratedParameters);
            if (sources.migrated()) {
                diagnostics.add(problem("UNRESOLVED_PARAMETER_REWRITE_OPERATION", binding.original(), index,
                        instruction.getClass().getSimpleName() + " opcode=" + instruction.getOpcode()));
            }
        }

        return diagnostics.stream().anyMatch(value -> binding.original().equals(value.method()))
                ? null : new ParameterRewritePlan(binding, referenceAccesses, referenceLocals, calls);
    }

    private static Map<String, MethodKey> resolveHelpers(ParameterRewriteBinding binding, ClassNode owner,
            List<Diagnostic> diagnostics) {
        Map<String, MethodKey> helpers = new HashMap<>();
        for (AlgorithmRule rule : binding.rules()) {
            List<MethodNode> matches = owner.methods.stream().filter(method -> method.desc.equals(rule.helperDeclaration().descriptor())
                    && annotations(method).stream().anyMatch(annotation -> rule.id().equals(ClassFiles.value(annotation, "id", ""))))
                    .toList();
            if (matches.size() != 1 || (matches.getFirst().access & Opcodes.ACC_STATIC) == 0) {
                diagnostics.add(problem("ALGORITHM_HELPER_UNAVAILABLE", binding.original(), -1,
                        "Rule=" + rule.id() + " must resolve to one merged static helper"));
                continue;
            }
            MethodNode helper = matches.getFirst();
            helpers.put(rule.id(), new MethodKey(owner.name, helper.name, helper.desc));
        }
        return helpers;
    }

    private static List<AnnotationNode> annotations(MethodNode method) {
        List<AnnotationNode> result = new ArrayList<>();
        AnnotationNode single = ClassFiles.annotation(method.visibleAnnotations, RULE);
        if (single != null) result.add(single);
        AnnotationNode repeated = ClassFiles.annotation(method.visibleAnnotations, RULE_LIST);
        if (repeated != null && ClassFiles.value(repeated, "value", List.of()) instanceof List<?> values) {
            values.forEach(value -> result.add((AnnotationNode) value));
        }
        return result;
    }

    private static Map<Integer, Type> migratedParameterSlots(MethodNode method, MethodKey implementation) {
        Map<Integer, Type> result = new HashMap<>();
        Type[] before = Type.getArgumentTypes(method.desc);
        Type[] after = Type.getArgumentTypes(implementation.descriptor());
        int slot = (method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
        for (int index = 0; index < before.length; index++) {
            if (!before[index].equals(after[index])) result.put(slot, after[index]);
            slot += before[index].getSize();
        }
        return result;
    }

    private static SourceTypes sources(MethodFlow flow, List<MethodFlow.ConsumedInput> inputs,
            Map<Integer, Type> migratedParameters) {
        Set<AbstractInsnNode> origins = new HashSet<>();
        inputs.forEach(input -> origins.addAll(input.origins()));
        return sources(flow, origins, migratedParameters);
    }

    private static SourceTypes sources(MethodFlow flow, OriginValue value, Map<Integer, Type> migratedParameters) {
        return value == null ? new SourceTypes(Set.of(), false) : sources(flow, value.origins(), migratedParameters);
    }

    private static SourceTypes invocationSources(MethodFlow flow, int index, MethodInsnNode invocation,
            Map<Integer, Type> migratedParameters) {
        Set<AbstractInsnNode> origins = new HashSet<>();
        Type[] arguments = Type.getArgumentTypes(invocation.desc);
        for (int parameter = 0; parameter < arguments.length; parameter++) {
            OriginValue value = flow.argument(index, invocation, parameter);
            if (value != null) origins.addAll(value.origins());
        }
        if (invocation.getOpcode() != Opcodes.INVOKESTATIC) {
            OriginValue receiver = flow.receiver(index, invocation);
            if (receiver != null) origins.addAll(receiver.origins());
        }
        return sources(flow, origins, migratedParameters);
    }

    private static SourceTypes sources(MethodFlow flow, Set<AbstractInsnNode> origins,
            Map<Integer, Type> migratedParameters) {
        Set<Type> migrated = new HashSet<>();
        boolean other = false;
        for (AbstractInsnNode origin : origins) {
            int index = flow.indexOf(origin);
            if (index >= 0) {
                other = true;
                continue;
            }
            int slot = -1 - index;
            Type representation = migratedParameters.get(slot);
            if (representation == null) other = true;
            else migrated.add(representation);
        }
        return new SourceTypes(migrated, other);
    }

    private static boolean matches(MethodInsnNode invocation, MethodKey operation) {
        return invocation.getOpcode() == Opcodes.INVOKESTATIC
                && invocation.owner.equals(operation.owner())
                && invocation.name.equals(operation.name())
                && invocation.desc.equals(operation.descriptor());
    }

    public void apply(Map<String, ClassNode> classes, List<Diagnostic> diagnostics) {
        ClassNode owner = classes.get(binding.original().owner());
        MethodNode target = owner == null ? null
                : ClassFiles.findMethod(owner, binding.original().name(), binding.original().descriptor());
        MethodNode placeholder = owner == null ? null
                : ClassFiles.findMethod(owner, binding.implementation().name(), binding.implementation().descriptor());
        if (target == null || placeholder == null) {
            diagnostics.add(problem("PARAMETER_REWRITE_INPUT_CHANGED", binding.original(), -1,
                    "Target or signature placeholder changed after analysis"));
            return;
        }
        owner.methods.remove(placeholder);
        Type[] oldParameters = Type.getArgumentTypes(binding.original().descriptor());
        Type[] newParameters = Type.getArgumentTypes(binding.implementation().descriptor());
        int oldSlot = (target.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
        int newSlot = oldSlot;
        Map<Integer, Integer> parameterSlots = new HashMap<>();
        for (int index = 0; index < oldParameters.length; index++) {
            parameterSlots.put(oldSlot, newSlot);
            oldSlot += oldParameters[index].getSize();
            newSlot += newParameters[index].getSize();
        }
        int slotDelta = newSlot - oldSlot;
        int oldParameterEnd = oldSlot;
        AbstractInsnNode[] instructions = target.instructions.toArray();
        for (int index = 0; index < instructions.length; index++) {
            AbstractInsnNode instruction = instructions[index];
            if (instruction instanceof VarInsnNode variable) {
                int oldIndex = variable.var;
                int newIndex = parameterSlots.getOrDefault(oldIndex,
                        oldIndex >= oldParameterEnd ? oldIndex + slotDelta : oldIndex);
                int opcode = variable.getOpcode();
                if (referenceAccesses.contains(index)) {
                    opcode = opcode == Opcodes.LLOAD ? Opcodes.ALOAD : Opcodes.ASTORE;
                }
                if (newIndex != oldIndex || opcode != variable.getOpcode()) {
                    target.instructions.set(variable, new VarInsnNode(opcode, newIndex));
                }
            } else if (instruction instanceof IincInsnNode increment && increment.var >= oldParameterEnd) {
                increment.var += slotDelta;
            }
        }
        for (CallEdit edit : calls) {
            if (edit.instruction() >= instructions.length || !(instructions[edit.instruction()] instanceof MethodInsnNode call)) {
                diagnostics.add(problem("PARAMETER_REWRITE_CALL_CHANGED", binding.original(), edit.instruction(),
                        edit.helper().toString()));
                continue;
            }
            call.setOpcode(Opcodes.INVOKESTATIC);
            call.owner = edit.helper().owner();
            call.name = edit.helper().name();
            call.desc = edit.helper().descriptor();
            call.itf = (classes.get(edit.helper().owner()).access & Opcodes.ACC_INTERFACE) != 0;
        }
        updateLocalVariables(target, oldParameterEnd, slotDelta, parameterSlots, oldParameters, newParameters);
        target.desc = binding.implementation().descriptor();
        target.signature = placeholder.signature;
        target.maxLocals = Math.max(newSlot, target.maxLocals + slotDelta);
    }

    private void updateLocalVariables(MethodNode method, int oldParameterEnd, int slotDelta,
            Map<Integer, Integer> parameterSlots, Type[] oldParameters, Type[] newParameters) {
        if (method.localVariables != null) {
            Map<Integer, Type> changedParameters = changedParameterTypes(oldParameters, newParameters,
                    (method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0);
            for (var variable : method.localVariables) {
                int oldIndex = variable.index;
                variable.index = parameterSlots.getOrDefault(oldIndex,
                        oldIndex >= oldParameterEnd ? oldIndex + slotDelta : oldIndex);
                Type parameterType = changedParameters.get(oldIndex);
                Type localType = referenceLocals.get(oldIndex);
                Type replacement = parameterType == null ? localType : parameterType;
                if (replacement != null) {
                    variable.desc = replacement.getDescriptor();
                    variable.signature = null;
                }
            }
        }
        updateLocalVariableAnnotations(method.visibleLocalVariableAnnotations, oldParameterEnd, slotDelta, parameterSlots);
        updateLocalVariableAnnotations(method.invisibleLocalVariableAnnotations, oldParameterEnd, slotDelta, parameterSlots);
    }

    private static Map<Integer, Type> changedParameterTypes(Type[] oldParameters, Type[] newParameters, int slot) {
        Map<Integer, Type> result = new HashMap<>();
        for (int index = 0; index < oldParameters.length; index++) {
            if (!oldParameters[index].equals(newParameters[index])) result.put(slot, newParameters[index]);
            slot += oldParameters[index].getSize();
        }
        return result;
    }

    private static void updateLocalVariableAnnotations(List<LocalVariableAnnotationNode> annotations,
            int oldParameterEnd, int slotDelta, Map<Integer, Integer> parameterSlots) {
        if (annotations == null) return;
        for (LocalVariableAnnotationNode annotation : annotations) {
            for (int index = 0; index < annotation.index.size(); index++) {
                int oldIndex = annotation.index.get(index);
                annotation.index.set(index, parameterSlots.getOrDefault(oldIndex,
                        oldIndex >= oldParameterEnd ? oldIndex + slotDelta : oldIndex));
            }
        }
    }

    private static Diagnostic problem(String code, MethodKey method, int instruction, String message) {
        return new Diagnostic(code, method, instruction, -1, message);
    }
}
