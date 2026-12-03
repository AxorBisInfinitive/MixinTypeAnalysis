package love.crysh.mixinta.analysis.representation;

import love.crysh.mixinta.analysis.container.ContainerOperation;
import love.crysh.mixinta.analysis.container.ContainerSummary;
import love.crysh.mixinta.analysis.container.StorageId;
import love.crysh.mixinta.analysis.declaration.Migration;
import love.crysh.mixinta.analysis.declaration.RepresentationRule;
import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.analysis.flow.OriginValue;
import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.bytecode.InputSymbols;
import love.crysh.mixinta.model.DependencyKind;
import love.crysh.mixinta.model.InstructionLocation;
import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.model.ProgramPoint;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.ClassNode;

import java.util.Map;
import java.util.List;

/** 不依赖阶段可变状态的调用、容器与位置查询。 */
final class RepresentationQueries {
    static boolean typedHelperArgument(MethodInsnNode call, Type expected, Type representation,
            List<RepresentationRule> rules, Map<String, ClassNode> classes, ClassHierarchy hierarchy) {
        if (expected.getSort() != Type.OBJECT || !hierarchy.isAssignable(expected.getInternalName(), representation.getInternalName())) return false;
        MethodKey invoked = symbol(call);
        if (rules.stream().anyMatch(rule -> rule.helper().equals(invoked))) return true;
        ClassNode owner = classes.get(call.owner);
        if (owner == null || !call.name.startsWith("mixinta$rule$")) return false;
        var bridge = ClassFiles.findMethod(owner, call.name, call.desc);
        if (bridge == null) return false;
        for (AbstractInsnNode instruction : bridge.instructions) {
            if (instruction instanceof MethodInsnNode delegate
                    && rules.stream().anyMatch(rule -> rule.helper().equals(symbol(delegate)))) return true;
        }
        return false;
    }
    static Type[] longOperands(int opcode) {
        return switch (opcode) {
            case Opcodes.LNEG, Opcodes.L2I,
                    Opcodes.L2F, Opcodes.L2D -> new Type[] {Type.LONG_TYPE};
            case Opcodes.LADD, Opcodes.LSUB, Opcodes.LMUL,
                    Opcodes.LDIV, Opcodes.LREM, Opcodes.LAND,
                    Opcodes.LOR, Opcodes.LXOR, Opcodes.LCMP ->
                    new Type[] {Type.LONG_TYPE, Type.LONG_TYPE};
            case Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR ->
                    new Type[] {Type.LONG_TYPE, Type.INT_TYPE};
            default -> null;
        };
    }

    static boolean alreadyTypedReference(OriginValue value, Type representation, ClassHierarchy hierarchy,
            Map<AbstractInsnNode, AnalysisSite> sites) {
        if (value == null || value.origins().isEmpty()) return false;
        for (AbstractInsnNode origin : value.origins()) {
            if (origin.getOpcode() == Opcodes.ACONST_NULL) continue;
            Type type;
            if (origin instanceof MethodInsnNode call && !isBox(call) && !isUnbox(call)) {
                type = Type.getReturnType(call.desc);
            } else if (origin instanceof TypeInsnNode allocation && allocation.getOpcode() == Opcodes.NEW) {
                type = Type.getObjectType(allocation.desc);
            } else if (sites.containsKey(origin) && sites.get(origin).index() < 0) {
                AnalysisSite site = sites.get(origin);
                int parameter = RepresentationProblems.formalParameter(site);
                if (parameter < 0) return false;
                type = Type.getArgumentTypes(site.method().descriptor())[parameter];
            } else {
                return false;
            }
            if (type.getSort() != Type.OBJECT || !hierarchy.isAssignable(representation.getInternalName(), type.getInternalName())) return false;
        }
        return true;
    }

    static Migration target(MethodKey caller, MethodInsnNode call, Map<MethodKey, Migration> targets, InputSymbols inputSymbols, ClassHierarchy hierarchy) {
        if (targets.values().stream().flatMap(value -> java.util.stream.Stream.of(value.original(), value.implementation()))
                .noneMatch(key -> key.name().equals(call.name) && key.descriptor().equals(call.desc))) {
            return null;
        }
        MethodKey selected = inputSymbols.select(caller, new MethodKey(call.owner, call.name, call.desc), call.getOpcode(), call.itf, hierarchy);
        Migration original = targets.get(selected);
        if (original != null) return original;
        MethodKey effective = inputSymbols.effective(selected);
        return targets.values().stream().filter(value -> value.implementation().equals(effective)).findFirst().orElse(null);
    }

    static InstructionLocation location(AnalysisSite site) {
        return new InstructionLocation(site.method(), site.index());
    }

    static boolean isContainerWrite(AnalysisSite site, MethodInsnNode call, int parameter, RepresentationInput input) {
        ContainerSummary summary = input.summary(site, call);
        return summary != null && summary.writesElement() && summary.elementParameter() == parameter;
    }

    static boolean isMapComparison(AnalysisSite site, MethodInsnNode call, int parameter, RepresentationInput input) {
        ContainerSummary summary = input.summary(site, call);
        return summary != null && (summary.keyParameter() == parameter || summary.observedParameter() == parameter);
    }

    static DependencyKind dependencyKind(ContainerOperation operation) {
        return switch (operation) {
            case ALLOCATE -> DependencyKind.CONTAINER_ALLOCATION;
            case VIEW -> DependencyKind.CONTAINER_VIEW;
            case WRITE, READ_WRITE -> DependencyKind.CONTAINER_WRITE;
            case READ, READ_REMOVE -> DependencyKind.CONTAINER_READ;
            case OBSERVE -> DependencyKind.CONTAINER_OBSERVE;
            case REMOVE_MATCH -> DependencyKind.CONTAINER_WRITE;
            case CLEAR -> DependencyKind.CONTAINER_CLEAR;
        };
    }

    static boolean isBox(MethodInsnNode call) {
        return call.owner.equals("java/lang/Long") && call.name.equals("valueOf") && call.desc.equals("(J)Ljava/lang/Long;");
    }

    static boolean isUnbox(MethodInsnNode call) {
        return call.owner.equals("java/lang/Long") && call.name.equals("longValue") && call.desc.equals("()J");
    }

    static boolean is(MethodInsnNode call, MethodKey key) {
        return call.owner.equals(key.owner()) && call.name.equals(key.name()) && call.desc.equals(key.descriptor());
    }

    static MethodKey symbol(MethodInsnNode call) {
        return new MethodKey(call.owner, call.name, call.desc);
    }

    static String packageName(String owner) {
        return owner.substring(0, Math.max(0, owner.lastIndexOf('/')));
    }

    static ProgramPoint storagePoint(StorageId storage) {
        return new ProgramPoint(storage.method(), storage.instruction(), Type.getType(storage.descriptor()).getInternalName());
    }

}
