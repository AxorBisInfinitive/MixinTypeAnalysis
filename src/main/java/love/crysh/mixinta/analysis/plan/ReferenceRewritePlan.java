package love.crysh.mixinta.analysis.plan;

import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.bytecode.MethodLinkage;
import love.crysh.mixinta.bytecode.MethodReferences;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.model.InstructionLocation;
import love.crysh.mixinta.model.MethodKey;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 指令和消费位置的索引属于方法体投影前的输入。 */
public record ReferenceRewritePlan(List<Call> calls, List<Return> returns, List<Local> locals, List<RepresentationPlan.Bridge> bridges) {
    public ReferenceRewritePlan {
        calls = List.copyOf(calls);
        returns = List.copyOf(returns);
        locals = List.copyOf(locals);
        bridges = List.copyOf(bridges);
    }

    public record Call(InstructionLocation location, MethodKey original, MethodKey replacement, MethodKey declaration, int opcode, boolean itf,
            List<Type> inputs, List<Integer> operands, Map<Integer, MethodKey> adapters, Map<Integer, Type> casts,
            Map<Integer, List<Integer>> conversions, List<Integer> returnConversion, boolean nullCheck, boolean deferred) {
        public Call {
            inputs = List.copyOf(inputs);
            operands = List.copyOf(operands);
            adapters = Map.copyOf(adapters);
            casts = Map.copyOf(casts);
            conversions = Map.copyOf(conversions);
            returnConversion = List.copyOf(returnConversion);
        }
    }

    public record Return(InstructionLocation location, MethodKey adapter, Type cast) { }
    public record Local(MethodKey method, int entry, Type type) { }

    public record AppliedCall(Call action, MethodNode method, MethodInsnNode instruction) {
        public void validate(ClassHierarchy hierarchy, List<Diagnostic> diagnostics) {
            MethodKey caller = new MethodKey(action.location().method().owner(), method.name, method.desc);
            MethodKey symbol = new MethodKey(instruction.owner, instruction.name, instruction.desc);
            try {
                MethodKey selected = hierarchy.selectInvocation(caller, symbol, instruction.getOpcode());
                if (!method.instructions.contains(instruction) || !action.replacement().equals(symbol)
                        || instruction.getOpcode() != action.opcode() || instruction.itf != action.itf()
                        || !action.declaration().equals(selected)) {
                    diagnostics.add(problem(action.location(), "REFERENCE_INVOCATION_CHANGED",
                            "Expected " + action.replacement() + " selecting " + action.declaration() + ", found " + symbol + " selecting " + selected));
                    return;
                }
                var reference = new MethodReferences.Reference(action.location().instruction(), "call", symbol, action.opcode(), action.itf());
                String error = MethodLinkage.invocationError(caller, reference, selected, hierarchy);
                if (error != null) diagnostics.add(problem(action.location(), "INVALID_REFERENCE_LINKAGE", error));
            } catch (IllegalArgumentException invalid) {
                diagnostics.add(problem(action.location(), "INVALID_REFERENCE_LINKAGE", invalid.getMessage()));
            }
        }
    }

    public static ReferenceRewritePlan empty() { return new ReferenceRewritePlan(List.of(), List.of(), List.of(), List.of()); }

    public Set<String> modifiedClasses() {
        Set<String> names = new HashSet<>();
        calls.forEach(value -> names.add(value.location().method().owner()));
        returns.forEach(value -> names.add(value.location().method().owner()));
        locals.forEach(value -> names.add(value.method().owner()));
        bridges.forEach(value -> names.add(value.method().owner()));
        return Set.copyOf(names);
    }

    public List<AppliedCall> apply(Map<String, ClassNode> classes, List<Diagnostic> diagnostics) {
        var applied = new java.util.ArrayList<AppliedCall>();
        var positions = new HashMap<MethodKey, AbstractInsnNode[]>();
        for (Call action : calls) {
            var key = action.location().method();
            var method = ClassFiles.findMethod(classes.get(key.owner()), key.name(), key.descriptor());
            var instruction = positions.computeIfAbsent(key, unused -> method.instructions.toArray())[action.location().instruction()];
            if (!(instruction instanceof MethodInsnNode call)
                    || !action.original().equals(new MethodKey(call.owner, call.name, call.desc))) {
                diagnostics.add(problem(action.location(), "REFERENCE_INPUT_CHANGED", "Expected " + action.original()));
                continue;
            }
            boolean reorder = action.operands().size() != action.inputs().size() || action.nullCheck()
                    || !action.adapters().isEmpty() || !action.casts().isEmpty() || !action.conversions().isEmpty();
            if (reorder) {
                int[] locals = new int[action.inputs().size()];
                int next = method.maxLocals;
                for (int i = 0; i < locals.length; i++) {
                    locals[i] = next;
                    next += action.inputs().get(i).getSize();
                }
                if (next > 65535) {
                    diagnostics.add(problem(action.location(), "LOCAL_VARIABLE_LIMIT", "Reference invocation requires " + next + " local slots"));
                    continue;
                }
                var code = new InsnList();
                for (int i = locals.length - 1; i >= 0; i--) code.add(new VarInsnNode(
                        action.inputs().get(i).getOpcode(Opcodes.ISTORE), locals[i]));
                if (action.nullCheck()) {
                    code.add(new VarInsnNode(Opcodes.ALOAD, locals[0]));
                    var nonNull = new LabelNode();
                    code.add(new JumpInsnNode(Opcodes.IFNONNULL, nonNull));
                    code.add(new InsnNode(Opcodes.ACONST_NULL));
                    code.add(new InsnNode(Opcodes.ATHROW));
                    code.add(nonNull);
                }
                for (int i : action.operands()) {
                    code.add(new VarInsnNode(action.inputs().get(i).getOpcode(Opcodes.ILOAD), locals[i]));
                    adapt(code, action.adapters().get(i), action.casts().get(i), classes);
                    action.conversions().getOrDefault(i, List.of()).forEach(opcode -> code.add(new InsnNode(opcode)));
                }
                method.instructions.insertBefore(call, code);
                method.maxLocals = next;
                int stackGrowth = action.conversions().size() + (action.adapters().isEmpty() ? 0 : 1);
                method.maxStack = Math.min(65535, method.maxStack + stackGrowth);
            }
            // 编码分析仍需识别冻结调用，并用原描述符解释尚未改写的槽宽。
            if (!action.deferred()) {
                call.owner = action.replacement().owner();
                call.name = action.replacement().name();
                call.desc = action.replacement().descriptor();
                call.setOpcode(action.opcode());
                call.itf = action.itf();
            }
            if (!action.returnConversion().isEmpty()) {
                var conversion = new InsnList();
                action.returnConversion().forEach(opcode -> conversion.add(new InsnNode(opcode)));
                method.instructions.insert(call, conversion);
                method.maxStack = Math.min(65535, method.maxStack + 1);
            }
            applied.add(new AppliedCall(action, method, call));
        }
        for (Return action : returns) {
            var key = action.location().method();
            var method = ClassFiles.findMethod(classes.get(key.owner()), key.name(), key.descriptor());
            var instruction = positions.computeIfAbsent(key, unused -> method.instructions.toArray())[action.location().instruction()];
            if (instruction.getOpcode() != Opcodes.ARETURN) {
                diagnostics.add(problem(action.location(), "REFERENCE_INPUT_CHANGED", "Expected ARETURN"));
                continue;
            }
            var code = new InsnList();
            adapt(code, action.adapter(), action.cast(), classes);
            method.instructions.insertBefore(instruction, code);
            if (action.adapter() != null) method.maxStack = Math.min(65535, method.maxStack + 1);
        }
        for (Local action : locals) {
            var key = action.method();
            var method = ClassFiles.findMethod(classes.get(key.owner()), key.name(), key.descriptor());
            var entry = method.localVariables.get(action.entry());
            entry.desc = action.type().getDescriptor();
            entry.signature = null;
        }
        RepresentationPlanApplier.apply(new RepresentationPlan(List.of(), List.of(), List.of(), bridges, List.of(), List.of()),
                classes, Map.of());
        return List.copyOf(applied);
    }

    private static void adapt(InsnList code, MethodKey helper, Type cast, Map<String, ClassNode> classes) {
        if (helper != null) {
            var nonNull = new LabelNode();
            var end = new LabelNode();
            code.add(new InsnNode(Opcodes.DUP));
            code.add(new JumpInsnNode(Opcodes.IFNONNULL, nonNull));
            code.add(new InsnNode(Opcodes.POP));
            code.add(new InsnNode(Opcodes.ACONST_NULL));
            code.add(new JumpInsnNode(Opcodes.GOTO, end));
            code.add(nonNull);
            boolean itf = (classes.get(helper.owner()).access & Opcodes.ACC_INTERFACE) != 0;
            code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, helper.owner(), helper.name(), helper.descriptor(), itf));
            code.add(end);
        }
        if (cast != null) code.add(new TypeInsnNode(Opcodes.CHECKCAST, cast.getInternalName()));
    }

    private static Diagnostic problem(InstructionLocation site, String code, String message) {
        return new Diagnostic(code, site.method(), site.instruction(), -1, message);
    }
}
