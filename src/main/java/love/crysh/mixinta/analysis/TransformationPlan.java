package love.crysh.mixinta.analysis;

import love.crysh.mixinta.analysis.declaration.Migration;
import love.crysh.mixinta.analysis.declaration.RepresentationMigration;
import love.crysh.mixinta.analysis.plan.CallSite;
import love.crysh.mixinta.analysis.plan.MethodOverwritePlan;
import love.crysh.mixinta.analysis.plan.ParameterRewritePlan;
import love.crysh.mixinta.analysis.plan.MethodBodyProjection;
import love.crysh.mixinta.analysis.plan.RepresentationPlan;
import love.crysh.mixinta.analysis.plan.ReferenceRewritePlan;
import love.crysh.mixinta.analysis.plan.ReferenceContainerPlan;
import love.crysh.mixinta.analysis.plan.RepresentationPlanApplier;
import love.crysh.mixinta.analysis.plan.ReturnSite;
import love.crysh.mixinta.bytecode.BytecodeVerifier;
import love.crysh.mixinta.bytecode.ClassByteSource;
import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.bytecode.InputSymbols;
import love.crysh.mixinta.bytecode.MethodLinkage;
import love.crysh.mixinta.bytecode.MethodReferences;
import love.crysh.mixinta.bytecode.PrimitiveConversions;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.diagnostic.TypedOverwriteException;
import love.crysh.mixinta.model.MethodKey;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicVerifier;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 计划持有分析时的字节码快照，apply 可重复执行。
 * 所有输出通过栈帧计算和验证后才返回，失败时原始输入和计划均保持可复用。
 */
public final class TransformationPlan {
    private record InvocationBinding(MethodKey caller, int instruction, String inputOwner) { }
    private final Map<String, byte[]> classes;
    private final List<Migration> migrations;
    private final List<CallSite> calls;
    private final List<ReturnSite> returns;
    private final List<RepresentationPlan> representationPlans;
    private final ReferenceRewritePlan referencePlan;
    private final ReferenceContainerPlan referenceContainerPlan;
    private final List<ParameterRewritePlan> parameterRewritePlans;
    private final Map<MethodKey, MethodBodyProjection> methodProjections;
    private final ClassByteSource resources;
    private final Set<String> overwriteClasses;
    private final Set<MethodKey> temporaryMethods;
    private final MethodOverwritePlan methodOverwrites;

    TransformationPlan(Map<String, byte[]> classes, List<Migration> migrations, List<CallSite> calls,
            List<ReturnSite> returns,
            List<RepresentationPlan> representationPlans, ReferenceRewritePlan referencePlan,
            ReferenceContainerPlan referenceContainerPlan, List<ParameterRewritePlan> parameterRewritePlans,
            Map<MethodKey, MethodBodyProjection> methodProjections,
            MethodOverwritePlan methodOverwrites, Set<String> overwriteClasses,
            ClassByteSource resources) {
        this.classes = ClassFiles.snapshot(classes);
        this.migrations = List.copyOf(migrations);
        this.calls = List.copyOf(calls);
        this.returns = List.copyOf(returns);
        this.representationPlans = List.copyOf(representationPlans);
        this.referencePlan = referencePlan;
        this.referenceContainerPlan = referenceContainerPlan;
        this.parameterRewritePlans = List.copyOf(parameterRewritePlans);
        this.methodProjections = Map.copyOf(methodProjections);
        this.resources = resources;
        this.overwriteClasses = Set.copyOf(overwriteClasses);
        this.temporaryMethods = methodOverwrites.temporaryMethods();
        this.methodOverwrites = methodOverwrites;
    }

    public int callSiteCount() {
        return calls.size() + referencePlan.calls().size();
    }

    /** 返回 TA 的实际写入类，包含调用方和生成规则转发方法的归属类。 */
    public Set<String> modifiedClasses() {
        Set<String> modified = new HashSet<>(overwriteClasses);
        modified.addAll(referencePlan.modifiedClasses());
        modified.addAll(referenceContainerPlan.modifiedClasses());
        migrations.forEach(value -> modified.add(value.original().owner()));
        parameterRewritePlans.forEach(value -> {
            modified.add(value.binding().original().owner());
            value.operations().bridges().forEach(bridge -> modified.add(bridge.method().owner()));
        });
        calls.forEach(value -> modified.add(value.caller().owner()));
        returns.forEach(value -> modified.add(value.caller().owner()));
        for (RepresentationPlan plan : representationPlans) {
            plan.edits().forEach(value -> modified.add(value.location().method().owner()));
            plan.arguments().forEach(value -> modified.add(value.location().method().owner()));
            plan.locals().forEach(value -> modified.add(value.method().owner()));
            plan.methodSignatures().forEach(value -> modified.add(value.method().owner()));
            plan.bridges().forEach(value -> modified.add(value.method().owner()));
            plan.stackEdits().forEach(value -> modified.add(value.location().method().owner()));
        }
        return Set.copyOf(modified);
    }

    /** 返回发布后失效的原方法标识，供域外引用检查使用。 */
    public Set<MethodKey> retiredMethods() {
        return migrations.stream().filter(migration -> !migration.original().equals(migration.implementation()))
                .map(Migration::original).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /** 最终合成表示与方法体约束决定发布后的表示分析边界。 */
    public boolean hasRepresentationMigrations() {
        return migrations.stream().anyMatch(migration -> !migration.representations().isEmpty())
                || parameterRewritePlans.stream().anyMatch(plan -> plan.invocations().stream().anyMatch(call ->
                Type.getReturnType(call.original().descriptor()).equals(Type.LONG_TYPE)
                        && Type.getReturnType(call.replacement().descriptor()).getSort() == Type.OBJECT));
    }

    public Map<String, byte[]> apply() {
        return apply(false);
    }

    /** 运行时已有完整阶段输入，仅读取需要发布的 TA 改写结果。 */
    public Map<String, byte[]> applyChanges() {
        return apply(true);
    }

    private Map<String, byte[]> apply(boolean sparse) {
        List<Diagnostic> diagnostics = new ArrayList<>();
        Map<String, ClassNode> nodes = AnalysisClassReader.readAll(classes, diagnostics);
        TypedOverwriteException.throwIfErrors(diagnostics);
        methodOverwrites.apply(nodes, resources);
        var appliedReferences = referencePlan.apply(nodes, diagnostics);
        TypedOverwriteException.throwIfErrors(diagnostics);
        for (ParameterRewritePlan plan : parameterRewritePlans) {
            MethodBodyProjection projection = plan.apply(nodes, diagnostics);
            if (projection != null && !projection.equals(methodProjections.get(projection.implementation()))) {
                diagnostics.add(new Diagnostic("PARAMETER_REWRITE_PROJECTION_CHANGED", plan.binding().original(), -1, -1,
                        "Method projection differs from the analyzed instruction mapping"));
            }
        }
        TypedOverwriteException.throwIfErrors(diagnostics);
        referenceContainerPlan.apply(nodes, diagnostics);
        TypedOverwriteException.throwIfErrors(diagnostics);
        Map<MethodKey, AbstractInsnNode[]> originalInstructions = new HashMap<>();
        Map<MethodKey, Integer> temporaryBases = new HashMap<>();
        Set<String> modified = modifiedClasses();
        Map<MethodKey, AbstractInsnNode[]> representationInstructions = new HashMap<>();
        Map<MethodInsnNode, InvocationBinding> invocationBindings = new java.util.LinkedHashMap<>();
        for (ParameterRewritePlan plan : parameterRewritePlans) {
            MethodKey caller = plan.binding().implementation();
            MethodNode method = ClassFiles.findMethod(nodes.get(caller.owner()), caller.name(), caller.descriptor());
            MethodBodyProjection projection = methodProjections.get(caller);
            Map<Integer, String> inputOwners = new HashMap<>();
            plan.invocations().forEach(call -> inputOwners.put(call.instruction(), call.original().owner()));
            plan.operations().arguments().forEach(argument -> inputOwners.put(argument.location().instruction(), argument.original().owner()));
            AbstractInsnNode[] instructions = method.instructions.toArray();
            for (int index = 0; index < instructions.length; index++) {
                if (!(instructions[index] instanceof MethodInsnNode call)) continue;
                int original = projection.originalPoint(index).instruction();
                String inputOwner = inputOwners.get(original);
                if (inputOwner != null) invocationBindings.put(call, new InvocationBinding(caller, original, inputOwner));
            }
        }
        for (CallSite call : calls) {
            MethodKey key = call.caller();
            MethodNode method = ClassFiles.findMethod(nodes.get(key.owner()), key.name(), key.descriptor());
            originalInstructions.computeIfAbsent(key, ignored -> method.instructions.toArray());
            MethodInsnNode invocation = (MethodInsnNode) originalInstructions.get(key)[call.instruction()];
            invocationBindings.put(invocation, new InvocationBinding(key, call.instruction(), invocation.owner));
        }
        for (ReturnSite result : returns) {
            MethodKey key = result.caller();
            MethodNode method = ClassFiles.findMethod(nodes.get(key.owner()), key.name(), key.descriptor());
            originalInstructions.computeIfAbsent(key, ignored -> method.instructions.toArray());
            MethodInsnNode invocation = (MethodInsnNode) originalInstructions.get(key)[result.instruction()];
            invocationBindings.putIfAbsent(invocation, new InvocationBinding(key, result.instruction(), invocation.owner));
        }
        for (RepresentationPlan plan : representationPlans) {
            for (RepresentationPlan.StackEdit edit : plan.stackEdits()) {
                MethodKey key = edit.location().method();
                MethodNode method = ClassFiles.findMethod(nodes.get(key.owner()), key.name(), key.descriptor());
                representationInstructions.putIfAbsent(key, method.instructions.toArray());
            }
            for (RepresentationPlan.Edit edit : plan.edits()) {
                MethodKey key = edit.location().method();
                MethodNode method = ClassFiles.findMethod(nodes.get(key.owner()), key.name(), key.descriptor());
                representationInstructions.putIfAbsent(key, method.instructions.toArray());
                if (edit.action() == RepresentationPlan.Action.MIGRATE_INVOCATION) {
                    MethodInsnNode invocation = (MethodInsnNode) representationInstructions.get(key)[edit.location().instruction()];
                    invocationBindings.putIfAbsent(invocation, new InvocationBinding(key, edit.location().instruction(), invocation.owner));
                }
            }
            for (RepresentationPlan.Argument argument : plan.arguments()) {
                MethodKey key = argument.location().method();
                MethodNode method = ClassFiles.findMethod(nodes.get(key.owner()), key.name(), key.descriptor());
                representationInstructions.putIfAbsent(key, method.instructions.toArray());
                MethodInsnNode invocation = (MethodInsnNode) representationInstructions.get(key)[argument.location().instruction()];
                invocationBindings.putIfAbsent(invocation, new InvocationBinding(key, argument.location().instruction(), invocation.owner));
            }
        }
        for (RepresentationPlan plan : representationPlans) {
            RepresentationPlanApplier.apply(plan, nodes, representationInstructions);
        }
        for (CallSite call : calls) {
            MethodKey key = call.caller();
            if (representationPlans.stream().flatMap(plan -> plan.arguments().stream())
                    .anyMatch(argument -> argument.location().method().equals(key)
                            && argument.location().instruction() == call.instruction())) continue;
            MethodNode method = ClassFiles.findMethod(nodes.get(key.owner()), key.name(), key.descriptor());
            AbstractInsnNode[] instructions = originalInstructions.computeIfAbsent(key, ignored -> method.instructions.toArray());
            int temporaryBase = temporaryBases.computeIfAbsent(key, ignored -> method.maxLocals);
            adaptCall(method, (MethodInsnNode) instructions[call.instruction()], call.migration(), temporaryBase);
        }
        for (ReturnSite result : returns) {
            MethodKey key = result.caller();
            MethodNode method = ClassFiles.findMethod(nodes.get(key.owner()), key.name(), key.descriptor());
            MethodInsnNode invocation = (MethodInsnNode) originalInstructions.get(key)[result.instruction()];
            if (result.propagates()) {
                applyReturnPropagation(method, invocation, result, originalInstructions.get(key));
            } else {
                adaptReturn(method, invocation, result.migration());
            }
        }
        ClassHierarchy hierarchy = new ClassHierarchy(nodes, resources);
        appliedReferences.forEach(call -> call.validate(hierarchy, diagnostics));
        Set<MethodKey> targets = new HashSet<>(methodOverwrites.replacementMethods());
        parameterRewritePlans.forEach(plan -> targets.add(plan.binding().implementation()));
        for (var entry : invocationBindings.entrySet()) {
            MethodInsnNode call = entry.getKey();
            InvocationBinding binding = entry.getValue();
            MethodKey symbol = new MethodKey(call.owner, call.name, call.desc);
            if (!targets.contains(symbol)) continue;
            try {
                call.itf = (hierarchy.get(call.owner).access & Opcodes.ACC_INTERFACE) != 0;
                var reference = new MethodReferences.Reference(binding.instruction(), "call", symbol, call.getOpcode(), call.itf);
                call.owner = MethodLinkage.migrationOwner(binding.caller(), reference, binding.inputOwner(), hierarchy);
                MethodKey selected = hierarchy.selectInvocation(binding.caller(), new MethodKey(call.owner, call.name, call.desc), call.getOpcode());
                if (!symbol.equals(selected)) {
                    diagnostics.add(new Diagnostic("INVALID_INVOCATION_FORM", binding.caller(), binding.instruction(), -1,
                            "Migrated invocation selects " + selected + " instead of frozen target " + symbol));
                }
            } catch (IllegalArgumentException failure) {
                diagnostics.add(new Diagnostic("MISSING_HIERARCHY", binding.caller(), binding.instruction(), -1, failure.getMessage()));
            }
        }
        for (String name : modified) {
            for (MethodNode method : nodes.get(name).methods) {
                for (AbstractInsnNode instruction : method.instructions) {
                    if (instruction instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
                            && nodes.containsKey(call.owner)) {
                        call.itf = (nodes.get(call.owner).access & Opcodes.ACC_INTERFACE) != 0;
                    }
                }
            }
        }
        InputSymbols.validateOutputForms(nodes, targets, hierarchy, diagnostics);
        InputSymbols.validateTemporaryReferences(nodes, temporaryMethods, hierarchy, diagnostics);
        TypedOverwriteException.throwIfErrors(diagnostics);
        Map<String, byte[]> output = sparse ? new java.util.LinkedHashMap<>() : ClassFiles.snapshot(classes);
        for (String name : modified.stream().sorted().toList()) {
            try {
                ClassWriter writer = hierarchy.writer();
                nodes.get(name).accept(writer);
                byte[] bytes = writer.toByteArray();
                for (String problem : BytecodeVerifier.verify(bytes, hierarchy)) {
                    diagnostics.add(new Diagnostic("OUTPUT_VERIFICATION_FAILED", null, -1, -1, name + " " + problem));
                }
                ClassNode verified = ClassFiles.read(bytes);
                for (MethodNode method : verified.methods) {
                    MethodKey key = new MethodKey(name, method.name, method.desc);
                    if (temporaryMethods.contains(key)) diagnostics.add(new Diagnostic("TEMPORARY_METHOD_REMAINS", key, -1, -1, key.toString()));
                    MethodReferences.visit(method, (instruction, reference) -> {
                        if (temporaryMethods.contains(reference)) diagnostics.add(new Diagnostic("TEMPORARY_REFERENCE_REMAINS",
                                key, instruction, -1, reference.toString()));
                    });
                    if ((method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) == 0) {
                        new Analyzer<>(new BasicVerifier()).analyze(name, method);
                    }
                }
                output.put(name, bytes);
            } catch (AnalyzerException | RuntimeException failure) {
                diagnostics.add(new Diagnostic("OUTPUT_VERIFICATION_FAILED", null, -1, -1, name + " " + failure.getMessage()));
            }
        }
        TypedOverwriteException.throwIfErrors(diagnostics);
        return output;
    }

    private void adaptCall(MethodNode method, MethodInsnNode invocation, Migration migration, int temporaryBase) {
        Type[] originalParameters = Type.getArgumentTypes(migration.original().descriptor());
        Type[] newParameters = Type.getArgumentTypes(migration.implementation().descriptor());
        int[] locals = new int[originalParameters.length];
        int nextLocal = temporaryBase;
        for (int index = 0; index < originalParameters.length; index++) {
            locals[index] = nextLocal;
            nextLocal += originalParameters[index].getSize();
        }
        InsnList conversion = new InsnList();
        for (int index = originalParameters.length - 1; index >= 0; index--) {
            conversion.add(new VarInsnNode(originalParameters[index].getOpcode(Opcodes.ISTORE), locals[index]));
        }
        for (int index = 0; index < originalParameters.length; index++) {
            conversion.add(new VarInsnNode(originalParameters[index].getOpcode(Opcodes.ILOAD), locals[index]));
            if (!RepresentationMigration.objectChange(originalParameters[index], newParameters[index])) {
                for (int opcode : PrimitiveConversions.opcodes(originalParameters[index], newParameters[index])) {
                    conversion.add(new InsnNode(opcode));
                }
            }
        }
        method.instructions.insertBefore(invocation, conversion);
        invocation.owner = migration.original().owner();
        invocation.name = migration.implementation().name();
        invocation.desc = migration.implementation().descriptor();
        method.maxLocals = Math.max(method.maxLocals, nextLocal);
    }

    private void adaptReturn(MethodNode method, MethodInsnNode invocation, Migration migration) {
        Type originalReturn = Type.getReturnType(migration.original().descriptor());
        Type implementationReturn = Type.getReturnType(migration.implementation().descriptor());
        InsnList conversion = new InsnList();
        for (int opcode : PrimitiveConversions.opcodes(implementationReturn, originalReturn)) {
            conversion.add(new InsnNode(opcode));
        }
        if (conversion.size() != 0) {
            method.instructions.insert(invocation, conversion);
        }
    }

    private void applyReturnPropagation(MethodNode method, MethodInsnNode invocation, ReturnSite result,
            AbstractInsnNode[] originalInstructions) {
        Type originalReturn = Type.getReturnType(result.migration().original().descriptor());
        Type implementationReturn = Type.getReturnType(result.migration().implementation().descriptor());
        int temporary = -1;
        if (!result.stores().isEmpty()) {
            temporary = method.maxLocals;
            method.maxLocals += implementationReturn.getSize();
            InsnList capture = new InsnList();
            capture.add(new InsnNode(implementationReturn.getSize() == 2 ? Opcodes.DUP2 : Opcodes.DUP));
            capture.add(new VarInsnNode(implementationReturn.getOpcode(Opcodes.ISTORE), temporary));
            method.instructions.insert(invocation, capture);
            for (int index : result.stores()) {
                AbstractInsnNode store = originalInstructions[index];
                method.instructions.set(store, new InsnNode(implementationReturn.getSize() == 2 ? Opcodes.POP2 : Opcodes.POP));
            }
            for (int index : result.loads()) {
                VarInsnNode load = (VarInsnNode) originalInstructions[index];
                method.instructions.set(load, new VarInsnNode(implementationReturn.getOpcode(Opcodes.ILOAD), temporary));
            }
            updateLocalVariables(method, originalInstructions, result, originalReturn, implementationReturn, temporary);
        }
        String wrapper = wrapper(implementationReturn);
        String descriptor = "(" + implementationReturn.getDescriptor() + ")L" + wrapper + ";";
        for (int index : result.boxingCalls()) {
            MethodInsnNode boxing = (MethodInsnNode) originalInstructions[index];
            boxing.owner = wrapper;
            boxing.desc = descriptor;
        }
    }

    private void updateLocalVariables(MethodNode method, AbstractInsnNode[] instructions, ReturnSite result,
            Type originalReturn, Type implementationReturn, int temporary) {
        if (method.localVariables == null || result.stores().isEmpty()) return;
        Map<AbstractInsnNode, Integer> indices = new java.util.IdentityHashMap<>();
        for (int index = 0; index < instructions.length; index++) indices.put(instructions[index], index);
        Set<Integer> sourceSlots = new HashSet<>();
        for (int index : result.stores()) sourceSlots.add(((VarInsnNode) instructions[index]).var);
        List<Integer> accesses = new ArrayList<>(result.stores());
        accesses.addAll(result.loads());
        for (LocalVariableNode variable : method.localVariables) {
            if (!sourceSlots.contains(variable.index)) continue;
            int start = indices.getOrDefault(variable.start, -1);
            int end = indices.getOrDefault(variable.end, -1);
            boolean containsSource = accesses.stream().anyMatch(index -> start <= index && index < end);
            if (!containsSource) continue;
            variable.index = temporary;
            variable.desc = implementationReturn.getDescriptor();
            variable.signature = null;
        }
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
            default -> throw new IllegalArgumentException("Unsupported primitive wrapper " + primitive);
        };
    }
}
