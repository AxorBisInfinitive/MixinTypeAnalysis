package love.crysh.mixinta.analysis;

import love.crysh.mixinta.analysis.declaration.Migration;
import love.crysh.mixinta.analysis.flow.MethodFlow;
import love.crysh.mixinta.analysis.plan.CallSite;
import love.crysh.mixinta.analysis.plan.ReturnSite;
import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.bytecode.InputSymbols;
import love.crysh.mixinta.bytecode.MethodReferences;
import love.crysh.mixinta.bytecode.PrimitiveConversions;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.model.MethodKey;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicInterpreter;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Frame;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class PrimitiveCallAnalyzer {
    private PrimitiveCallAnalyzer() { }

    static void analyzeMethod(MethodKey caller, MethodNode method, Map<MethodKey, Migration> migrations,
            InputSymbols inputSymbols, ClassHierarchy hierarchy, List<CallSite> calls, List<ReturnSite> returns,
            List<Diagnostic> diagnostics) {
        List<CallSite> methodCalls = new ArrayList<>();
        List<ReturnSite> changedReturns = new ArrayList<>();
        AbstractInsnNode[] instructions = method.instructions.toArray();
        for (int index = 0; index < instructions.length; index++) {
            AbstractInsnNode instruction = instructions[index];
            if (instruction instanceof MethodInsnNode invocation) {
                Migration migration = findMigration(invocation.owner, invocation.name, invocation.desc,
                        invocation.getOpcode(), invocation.itf, migrations, inputSymbols, hierarchy, caller, index, diagnostics);
                if (migration != null) {
                    Type originalReturn = Type.getReturnType(migration.original().descriptor());
                    Type implementationReturn = Type.getReturnType(migration.implementation().descriptor());
                    if (!originalReturn.equals(implementationReturn)
                            && PrimitiveConversions.isNumeric(originalReturn) && PrimitiveConversions.isNumeric(implementationReturn)) {
                        changedReturns.add(new ReturnSite(caller, index, migration, List.of(), List.of(), List.of()));
                    }
                    var encoded = migration.representations().stream().filter(value -> !value.objectReference()).toList();
                    if (migration.representations().isEmpty() || !encoded.isEmpty()
                            && encoded.stream().allMatch(love.crysh.mixinta.analysis.declaration.RepresentationMigration::returnValue)) {
                        methodCalls.add(new CallSite(caller, index, migration));
                    }
                }
            } else if (instruction instanceof LdcInsnNode constant) {
                checkConstant(constant.cst, migrations, inputSymbols, hierarchy, caller, index, diagnostics);
            } else if (instruction instanceof InvokeDynamicInsnNode dynamic) {
                checkConstant(dynamic.bsm, migrations, inputSymbols, hierarchy, caller, index, diagnostics);
                for (Object argument : dynamic.bsmArgs) {
                    checkConstant(argument, migrations, inputSymbols, hierarchy, caller, index, diagnostics);
                }
            }
        }
        if (!changedReturns.isEmpty()) {
            MethodFlow flow = new MethodFlow(caller.owner(), method);
            if (flow.failure() != null) {
                diagnostics.add(problem("INVALID_RETURN_FLOW", caller, -1, flow.failure().getMessage()));
            } else {
                int addedLocals = 0;
                for (ReturnSite result : changedReturns) {
                    ReturnSite analyzed = analyzeReturnFlow(result, flow, diagnostics);
                    if (analyzed != null) {
                        addedLocals += analyzed.stores().isEmpty()
                                ? 0 : Type.getReturnType(analyzed.migration().implementation().descriptor()).getSize();
                        returns.add(analyzed);
                    }
                }
                if (method.maxLocals + addedLocals > 65535) {
                    diagnostics.add(problem("LOCAL_VARIABLE_LIMIT", caller, -1,
                            "Primitive return propagation exceeds max_locals"));
                    returns.removeIf(result -> result.caller().equals(caller));
                }
            }
        }
        if (methodCalls.isEmpty()) {
            return;
        }
        Frame<BasicValue>[] frames;
        try {
            frames = new Analyzer<>(new BasicInterpreter()).analyze(caller.owner(), method);
        } catch (AnalyzerException | RuntimeException failure) {
            diagnostics.add(problem("INVALID_CALLER_BYTECODE", caller, -1, failure.getMessage()));
            return;
        }
        for (CallSite call : methodCalls) {
            validateArguments(call, method, frames[call.instruction()], diagnostics);
        }
        calls.addAll(methodCalls);
    }

    private static ReturnSite analyzeReturnFlow(ReturnSite result, MethodFlow flow, List<Diagnostic> diagnostics) {
        AbstractInsnNode producer = flow.instruction(result.instruction());
        Type original = Type.getReturnType(result.migration().original().descriptor());
        Type implementation = Type.getReturnType(result.migration().implementation().descriptor());
        Set<Integer> stores = new LinkedHashSet<>();
        Set<Integer> loads = new LinkedHashSet<>();
        Set<Integer> boxingCalls = new LinkedHashSet<>();
        Set<AbstractInsnNode> visitedSources = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        java.util.ArrayDeque<AbstractInsnNode> pendingSources = new java.util.ArrayDeque<>();
        pendingSources.add(producer);
        List<Diagnostic> issues = new ArrayList<>();
        while (!pendingSources.isEmpty()) {
            AbstractInsnNode source = pendingSources.removeFirst();
            if (!visitedSources.add(source)) continue;
            for (int index = 0; index < flow.instructionCount(); index++) {
                AbstractInsnNode instruction = flow.instruction(index);
                boolean consumes = false;
                for (MethodFlow.ConsumedInput input : flow.inputs(instruction)) {
                    if (!input.origins().contains(source)) continue;
                    consumes = true;
                    if (input.origins().size() != 1) {
                        issues.add(problem("AMBIGUOUS_RETURN_FLOW", result.caller(), index,
                                "Migrated return value merges with another source"));
                    }
                }
                if (instruction instanceof MethodInsnNode call) {
                    int argumentCount = Type.getArgumentTypes(call.desc).length;
                    for (int argument = 0; argument < argumentCount; argument++) {
                        var value = flow.argument(index, call, argument);
                        if (value != null && value.origins().contains(source)) {
                            consumes = true;
                            if (value.origins().size() != 1) {
                                issues.add(problem("AMBIGUOUS_RETURN_FLOW", result.caller(), index,
                                        "Migrated return value merges with another method argument source"));
                            }
                        }
                    }
                    if (call.getOpcode() != Opcodes.INVOKESTATIC) {
                        var receiver = flow.receiver(index, call);
                        if (receiver != null && receiver.origins().contains(source)) {
                            consumes = true;
                            if (receiver.origins().size() != 1) {
                                issues.add(problem("AMBIGUOUS_RETURN_FLOW", result.caller(), index,
                                        "Migrated return value merges with another method receiver source"));
                            }
                        }
                    }
                }
                if (!consumes) continue;
                if (instruction instanceof VarInsnNode variable
                        && variable.getOpcode() == original.getOpcode(Opcodes.ISTORE)) {
                    stores.add(index);
                    pendingSources.add(instruction);
                } else if (instruction instanceof VarInsnNode variable
                        && variable.getOpcode() == original.getOpcode(Opcodes.ILOAD)) {
                    loads.add(index);
                    pendingSources.add(instruction);
                } else if (instruction instanceof MethodInsnNode call && isBoxing(call, original, implementation)) {
                    boxingCalls.add(index);
                } else {
                    issues.add(problem("UNSUPPORTED_RETURN_CONSUMER", result.caller(), index,
                            instruction.getClass().getSimpleName() + " opcode " + instruction.getOpcode()));
                }
            }
        }
        boolean propagationRequested = !stores.isEmpty() || !boxingCalls.isEmpty();
        if (!propagationRequested) {
            return result;
        }
        if (!issues.isEmpty()) {
            diagnostics.addAll(issues);
            return null;
        }
        return new ReturnSite(result.caller(), result.instruction(), result.migration(),
                List.copyOf(stores), List.copyOf(loads), List.copyOf(boxingCalls));
    }

    private static boolean isBoxing(MethodInsnNode call, Type original, Type implementation) {
        Type[] arguments = Type.getArgumentTypes(call.desc);
        if (call.getOpcode() != Opcodes.INVOKESTATIC || !call.name.equals("valueOf")
                || arguments.length != 1 || !arguments[0].equals(original)) return false;
        String wrapper = wrapper(original);
        Type result = Type.getReturnType(call.desc);
        return wrapper != null && call.owner.equals(wrapper)
                && result.getSort() == Type.OBJECT && result.getInternalName().equals(wrapper)
                && wrapper(implementation) != null;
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

    static void validateArguments(CallSite call, MethodNode caller, Frame<BasicValue> frame, List<Diagnostic> diagnostics) {
        Type[] parameters = Type.getArgumentTypes(call.migration().original().descriptor());
        int temporarySlots = Arrays.stream(parameters).mapToInt(Type::getSize).sum();
        if (caller.maxLocals + temporarySlots > 65535) {
            diagnostics.add(problem("LOCAL_VARIABLE_LIMIT", call.caller(), call.instruction(), "Argument temporaries exceed max_locals"));
        }
        if (frame == null) {
            return;
        }
        if (frame.getStackSize() < parameters.length) {
            diagnostics.add(problem("INVALID_ARGUMENT_STACK", call.caller(), call.instruction(), "Argument stack is incomplete"));
            return;
        }
        int start = frame.getStackSize() - parameters.length;
        for (int index = 0; index < parameters.length; index++) {
            Type actual = frame.getStack(start + index).getType();
            if (actual == null || PrimitiveConversions.computationalSort(actual)
                    != PrimitiveConversions.computationalSort(parameters[index])) {
                diagnostics.add(new Diagnostic("ARGUMENT_TYPE_MISMATCH", call.caller(), call.instruction(), index,
                        String.valueOf(actual) + " expected " + parameters[index]));
            }
        }
    }

    static void checkConstant(Object constant, Map<MethodKey, Migration> migrations, InputSymbols inputSymbols, ClassHierarchy hierarchy,
            MethodKey caller, int instruction, List<Diagnostic> diagnostics) {
        MethodReferences.visitConstant(constant, handle -> {
            Migration migration = findMigration(handle.getOwner(), handle.getName(), handle.getDesc(),
                    handle.getTag(), handle.isInterface(), migrations, inputSymbols, hierarchy, caller, instruction, diagnostics);
            if (migration != null) {
                diagnostics.add(problem("METHOD_HANDLE_NOT_IMPLEMENTED", caller, instruction, migration.original().toString()));
            }
        });
    }

    static Migration findMigration(String owner, String name, String descriptor, int opcode, boolean interfaceOwner, Map<MethodKey, Migration> migrations,
            InputSymbols inputSymbols, ClassHierarchy hierarchy, MethodKey caller, int instruction, List<Diagnostic> diagnostics) {
        boolean candidate = migrations.keySet().stream().anyMatch(key -> key.name().equals(name) && key.descriptor().equals(descriptor));
        if (!candidate) {
            return null;
        }
        try {
            MethodKey resolved = inputSymbols.select(caller, new MethodKey(owner, name, descriptor), opcode, interfaceOwner, hierarchy);
            return migrations.get(resolved);
        } catch (IllegalArgumentException failure) {
            diagnostics.add(problem("MISSING_HIERARCHY", caller, instruction, failure.getMessage()));
            return null;
        }
    }

    private static Diagnostic problem(String code, MethodKey method, int instruction, String message) {
        return new Diagnostic(code, method, instruction, -1, message);
    }
}
