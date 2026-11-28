package love.crysh.mixinta.bytecode;

import love.crysh.mixinta.model.MethodKey;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.Map;

/** 收集直接调用及引导常量中的方法引用，指令位置保留 ASM 列表索引。 */
public final class MethodReferences {
    public record Reference(int instruction, String path, MethodKey symbol, int opcode, boolean isInterface) { }
    private MethodReferences() { }

    public static void visit(MethodNode method, BiConsumer<Integer, MethodKey> consumer) {
        inspect(method, reference -> consumer.accept(reference.instruction(), reference.symbol()));
    }

    public static void inspect(MethodNode method, Consumer<Reference> consumer) {
        var instructions = method.instructions.toArray();
        for (int index = 0; index < instructions.length; index++) {
            var instruction = instructions[index];
            if (instruction instanceof MethodInsnNode call) {
                consumer.accept(new Reference(index, "call", new MethodKey(call.owner, call.name, call.desc), call.getOpcode(), call.itf));
            } else if (instruction instanceof LdcInsnNode constant) {
                inspectConstant(constant.cst, index, "ldc", consumer);
            } else if (instruction instanceof InvokeDynamicInsnNode dynamic) {
                inspectConstant(dynamic.bsm, index, "bootstrap", consumer);
                for (int argument = 0; argument < dynamic.bsmArgs.length; argument++) {
                    inspectConstant(dynamic.bsmArgs[argument], index, "argument/" + argument, consumer);
                }
            }
        }
    }

    private static void inspectConstant(Object value, int instruction, String path, Consumer<Reference> consumer) {
        if (value instanceof Handle handle && handle.getTag() >= Opcodes.H_INVOKEVIRTUAL) {
            consumer.accept(new Reference(instruction, path, new MethodKey(handle.getOwner(), handle.getName(), handle.getDesc()),
                    handle.getTag(), handle.isInterface()));
        } else if (value instanceof ConstantDynamic dynamic) {
            inspectConstant(dynamic.getBootstrapMethod(), instruction, path + "/bootstrap", consumer);
            for (int index = 0; index < dynamic.getBootstrapMethodArgumentCount(); index++) {
                inspectConstant(dynamic.getBootstrapMethodArgument(index), instruction, path + "/argument/" + index, consumer);
            }
        }
    }

    public static void visitConstant(Object constant, Consumer<Handle> consumer) {
        if (constant instanceof Handle handle && handle.getTag() >= Opcodes.H_INVOKEVIRTUAL) {
            consumer.accept(handle);
        } else if (constant instanceof ConstantDynamic dynamic) {
            visitConstant(dynamic.getBootstrapMethod(), consumer);
            for (int index = 0; index < dynamic.getBootstrapMethodArgumentCount(); index++) {
                visitConstant(dynamic.getBootstrapMethodArgument(index), consumer);
            }
        }
    }

    /** 改写完整方法身份，保留指令顺序和调用形式。 */
    public static boolean remap(MethodNode method, Map<MethodKey, MethodKey> mappings) {
        return remap(method, reference -> {
            MethodKey target = mappings.get(reference.symbol());
            return target == null ? reference : new Reference(reference.instruction(), reference.path(), target,
                    reference.opcode(), reference.isInterface());
        });
    }

    public static boolean remap(MethodNode method, java.util.function.UnaryOperator<Reference> mapping) {
        boolean changed = false;
        int index = 0;
        for (var instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode call) {
                Reference original = new Reference(index, "call", new MethodKey(call.owner, call.name, call.desc), call.getOpcode(), call.itf);
                Reference target = mapping.apply(original);
                if (!target.equals(original)) {
                    call.owner = target.symbol().owner();
                    call.name = target.symbol().name();
                    call.desc = target.symbol().descriptor();
                    call.itf = target.isInterface();
                    changed = true;
                }
            } else if (instruction instanceof LdcInsnNode constant) {
                Object mapped = remapConstant(constant.cst, index, "ldc", mapping);
                changed |= mapped != constant.cst;
                constant.cst = mapped;
            } else if (instruction instanceof InvokeDynamicInsnNode dynamic) {
                Object mapped = remapConstant(dynamic.bsm, index, "bootstrap", mapping);
                changed |= mapped != dynamic.bsm;
                dynamic.bsm = (Handle) mapped;
                for (int argument = 0; argument < dynamic.bsmArgs.length; argument++) {
                    mapped = remapConstant(dynamic.bsmArgs[argument], index, "argument/" + argument, mapping);
                    changed |= mapped != dynamic.bsmArgs[argument];
                    dynamic.bsmArgs[argument] = mapped;
                }
            }
            index++;
        }
        return changed;
    }

    private static Object remapConstant(Object constant, int instruction, String path, java.util.function.UnaryOperator<Reference> mapping) {
        if (constant instanceof Handle handle && handle.getTag() >= Opcodes.H_INVOKEVIRTUAL) {
            Reference original = new Reference(instruction, path, new MethodKey(handle.getOwner(), handle.getName(), handle.getDesc()), handle.getTag(), handle.isInterface());
            Reference target = mapping.apply(original);
            if (!target.equals(original)) return new Handle(handle.getTag(), target.symbol().owner(), target.symbol().name(), target.symbol().descriptor(), target.isInterface());
        } else if (constant instanceof ConstantDynamic dynamic) {
            Handle bootstrap = (Handle) remapConstant(dynamic.getBootstrapMethod(), instruction, path + "/bootstrap", mapping);
            Object[] arguments = new Object[dynamic.getBootstrapMethodArgumentCount()];
            boolean changed = bootstrap != dynamic.getBootstrapMethod();
            for (int index = 0; index < arguments.length; index++) {
                Object original = dynamic.getBootstrapMethodArgument(index);
                arguments[index] = remapConstant(original, instruction, path + "/argument/" + index, mapping);
                changed |= original != arguments[index];
            }
            if (changed) return new ConstantDynamic(dynamic.getName(), dynamic.getDescriptor(), bootstrap, arguments);
        }
        return constant;
    }
}
