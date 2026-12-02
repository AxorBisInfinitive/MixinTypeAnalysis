package love.crysh.mixinta.analysis.plan;

import love.crysh.mixinta.analysis.declaration.MixinAnnotations;
import love.crysh.mixinta.analysis.declaration.ParameterRewriteBinding;
import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.model.ProgramPoint;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LocalVariableAnnotationNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 保存原方法体上的完整计划，入口参数复制到独立的旧局部布局后再执行原控制流。 */
public record ParameterRewritePlan(ParameterRewriteBinding binding, Map<Integer, Type> localAccesses,
        List<LocalRange> localRanges, Set<Integer> referenceReturns, Map<Integer, MethodKey> returnEncoders,
        List<Invocation> invocations, Map<Integer, List<Type>> sourceInputs, RepresentationPlan operations,
        int instructionCount, int requiredLocals) {
    public record Invocation(int instruction, MethodKey original, MethodKey replacement) { }
    public record LocalRange(int entry, int start, int end, Type type) { }

    public ParameterRewritePlan {
        localAccesses = Map.copyOf(localAccesses);
        localRanges = List.copyOf(localRanges);
        referenceReturns = Set.copyOf(referenceReturns);
        returnEncoders = Map.copyOf(returnEncoders);
        invocations = List.copyOf(invocations);
        Map<Integer, List<Type>> sourceSnapshot = new HashMap<>();
        sourceInputs.forEach((index, types) -> sourceSnapshot.put(index, List.copyOf(types)));
        sourceInputs = Map.copyOf(sourceSnapshot);
    }

    public MethodBodyProjection apply(Map<String, ClassNode> classes, List<Diagnostic> diagnostics) {
        ClassNode owner = classes.get(binding.original().owner());
        MethodNode target = owner == null ? null
                : ClassFiles.findMethod(owner, binding.original().name(), binding.original().descriptor());
        MethodNode placeholder = owner == null ? null
                : ClassFiles.findMethod(owner, binding.implementation().name(), binding.implementation().descriptor());
        if (target == null || placeholder == null || target.instructions.size() != instructionCount) {
            diagnostics.add(new Diagnostic("PARAMETER_REWRITE_INPUT_CHANGED", binding.original(), -1, -1,
                    "Target body or signature placeholder changed after analysis"));
            return null;
        }
        int offset = entrySlots(target.access, binding.implementation().descriptor());
        AbstractInsnNode[] instructions = target.instructions.toArray();
        for (Invocation invocation : invocations) {
            AbstractInsnNode instruction = instructions[invocation.instruction()];
            MethodKey original = invocation.original();
            if (!(instruction instanceof MethodInsnNode call) || !call.owner.equals(original.owner())
                    || !call.name.equals(original.name()) || !call.desc.equals(original.descriptor())) {
                diagnostics.add(new Diagnostic("PARAMETER_REWRITE_INPUT_CHANGED", binding.original(),
                        invocation.instruction(), -1, "Expected invocation " + original));
                return null;
            }
        }
        Map<AbstractInsnNode, ProgramPoint> positions = new IdentityHashMap<>();
        Map<Integer, LabelNode> boundaries = new HashMap<>();
        Set<LabelNode> retainedLabels = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        for (int index = 0; index < instructions.length; index++) {
            AbstractInsnNode instruction = instructions[index];
            String symbol = instruction instanceof MethodInsnNode call
                    ? new MethodKey(call.owner, call.name, call.desc).toString() : binding.original().toString();
            LabelNode marker = new LabelNode();
            target.instructions.insertBefore(instruction, marker);
            positions.put(marker, new ProgramPoint(binding.original(), index, symbol));
            boundaries.put(index, instruction instanceof LabelNode label ? label : marker);
        }
        for (LocalRange range : localRanges) {
            retainedLabels.add(boundaries.get(range.start()));
            retainedLabels.add(boundaries.get(range.end()));
        }
        InsnList entry = new InsnList();
        Map<Integer, Integer> parameters = new HashMap<>();
        int oldSlot = 0;
        int newSlot = 0;
        if ((target.access & Opcodes.ACC_STATIC) == 0) {
            entry.add(new VarInsnNode(Opcodes.ALOAD, 0));
            entry.add(new VarInsnNode(Opcodes.ASTORE, offset));
            oldSlot = 1;
            newSlot = 1;
            parameters.put(0, 0);
        }
        Type[] oldArguments = Type.getArgumentTypes(binding.original().descriptor());
        Type[] newArguments = Type.getArgumentTypes(binding.implementation().descriptor());
        for (int parameter = 0; parameter < oldArguments.length; parameter++) {
            Type type = newArguments[parameter];
            parameters.put(newSlot, oldSlot);
            entry.add(new VarInsnNode(type.getOpcode(Opcodes.ILOAD), newSlot));
            entry.add(new VarInsnNode(type.getOpcode(Opcodes.ISTORE), offset + oldSlot));
            oldSlot += oldArguments[parameter].getSize();
            newSlot += type.getSize();
        }
        for (int index = 0; index < instructions.length; index++) {
            AbstractInsnNode instruction = instructions[index];
            if (instruction instanceof VarInsnNode variable) {
                variable.var += offset;
                Type type = localAccesses.get(index);
                if (type != null) variable.setOpcode(type.getOpcode(variable.getOpcode() == Opcodes.LLOAD
                        ? Opcodes.ILOAD : Opcodes.ISTORE));
            } else if (instruction instanceof IincInsnNode increment) {
                increment.var += offset;
            } else if (referenceReturns.contains(index)) {
                target.instructions.set(instruction, new InsnNode(Opcodes.ARETURN));
            } else if (returnEncoders.containsKey(index)) {
                MethodKey encoder = returnEncoders.get(index);
                target.instructions.insertBefore(instruction, new MethodInsnNode(Opcodes.INVOKESTATIC,
                        encoder.owner(), encoder.name(), encoder.descriptor(), false));
            }
        }
        target.maxLocals += offset;
        target.instructions.insert(entry);
        for (Invocation invocation : invocations) {
            MethodInsnNode call = (MethodInsnNode) instructions[invocation.instruction()];
            MethodKey replacement = invocation.replacement();
            call.owner = replacement.owner();
            call.name = replacement.name();
            call.desc = replacement.descriptor();
            call.itf = (classes.get(call.owner).access & Opcodes.ACC_INTERFACE) != 0;
        }
        // SOURCE 会移除旧调用，临时描述符仅供现有执行器按实际操作数宽度保存并丢弃参数。
        sourceInputs.forEach((index, types) -> {
            MethodInsnNode call = (MethodInsnNode) instructions[index];
            call.desc = Type.getMethodDescriptor(Type.getReturnType(call.desc), types.toArray(Type[]::new));
        });
        RepresentationPlanApplier.apply(operations, classes, Map.of(binding.original(), instructions));
        List<Integer> localEntries = new ArrayList<>();
        if (target.localVariables != null) {
            List<LocalVariableNode> variables = new ArrayList<>();
            Map<Integer, List<LocalRange>> rangesByEntry = localRanges.stream()
                    .collect(java.util.stream.Collectors.groupingBy(LocalRange::entry));
            for (int entryIndex = 0; entryIndex < target.localVariables.size(); entryIndex++) {
                LocalVariableNode variable = target.localVariables.get(entryIndex);
                List<LocalRange> ranges = rangesByEntry.getOrDefault(entryIndex, List.of());
                if (ranges.isEmpty()) {
                    variable.index += offset;
                    variables.add(variable);
                    localEntries.add(entryIndex);
                } else {
                    for (LocalRange range : ranges) {
                        variables.add(new LocalVariableNode(variable.name, range.type().getDescriptor(),
                                range.type().getDescriptor().equals(variable.desc) ? variable.signature : null,
                                boundaries.get(range.start()), boundaries.get(range.end()), variable.index + offset));
                        localEntries.add(entryIndex);
                    }
                }
            }
            target.localVariables = variables;
        }
        relocateAnnotations(target.visibleLocalVariableAnnotations, offset);
        relocateAnnotations(target.invisibleLocalVariableAnnotations, offset);
        for (AbstractInsnNode instruction : instructions) {
            if (instruction instanceof FrameNode) target.instructions.remove(instruction);
        }
        AnnotationNode declaration = ClassFiles.annotation(placeholder.visibleAnnotations, MixinAnnotations.TYPED_REWRITE_PARAMETER);
        if (declaration != null) {
            if (target.visibleAnnotations == null) target.visibleAnnotations = new ArrayList<>();
            target.visibleAnnotations.removeIf(annotation -> annotation.desc.equals(declaration.desc));
            AnnotationNode copy = new AnnotationNode(declaration.desc);
            declaration.accept(copy);
            target.visibleAnnotations.add(copy);
        }
        target.desc = binding.implementation().descriptor();
        target.signature = placeholder.signature;
        owner.methods.remove(placeholder);
        target.maxStack = Math.max(target.maxStack, 2);
        if (target.maxLocals > 65535 || target.maxLocals != requiredLocals) {
            diagnostics.add(new Diagnostic("PARAMETER_REWRITE_LAYOUT_CHANGED", binding.original(), -1, -1,
                    "Expected max_locals=" + requiredLocals + ", actual=" + target.maxLocals));
        }
        List<ProgramPoint> projected = new ArrayList<>();
        ProgramPoint point = new ProgramPoint(binding.original(), -1, binding.original().toString(), "generated entry");
        for (AbstractInsnNode instruction : target.instructions.toArray()) {
            ProgramPoint mapped = positions.get(instruction);
            if (mapped != null) {
                point = mapped;
                if (!retainedLabels.contains(instruction)) {
                    target.instructions.remove(instruction);
                    continue;
                }
            }
            projected.add(point);
        }
        return new MethodBodyProjection(binding.original(), binding.implementation(), projected, parameters, localEntries);
    }

    public static int entrySlots(int access, String descriptor) {
        int size = (access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
        for (Type argument : Type.getArgumentTypes(descriptor)) size += argument.getSize();
        return size;
    }

    private static void relocateAnnotations(List<LocalVariableAnnotationNode> annotations, int offset) {
        if (annotations == null) return;
        for (LocalVariableAnnotationNode annotation : annotations) {
            for (int index = 0; index < annotation.index.size(); index++) {
                annotation.index.set(index, annotation.index.get(index) + offset);
            }
        }
    }
}
