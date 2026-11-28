package love.crysh.mixinta.bytecode;

import love.crysh.mixinta.model.MethodKey;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicInterpreter;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SimpleVerifier;

import java.util.Set;
import java.util.function.BiConsumer;

/** 对覆盖相关的方法引用与继承关系补充栈验证无法检查的链接约束。 */
public final class MethodLinkage {
    private MethodLinkage() { }

    public static String invocationError(MethodKey caller, MethodReferences.Reference reference,
            MethodKey declaration, ClassHierarchy hierarchy) {
        var symbol = reference.symbol();
        var owner = hierarchy.get(symbol.owner());
        var method = ClassFiles.findMethod(hierarchy.get(declaration.owner()), declaration.name(), declaration.descriptor());
        boolean isInterface = (owner.access & Opcodes.ACC_INTERFACE) != 0;
        int opcode = reference.opcode();
        boolean isStatic = opcode == Opcodes.INVOKESTATIC || opcode == Opcodes.H_INVOKESTATIC;
        boolean constructor = opcode == Opcodes.H_NEWINVOKESPECIAL;
        if (isStatic != ((method.access & Opcodes.ACC_STATIC) != 0)) {
            return "static/instance mismatch";
        }
        if (reference.isInterface() != isInterface) return "owner class/interface flag mismatch";
        if ((opcode == Opcodes.INVOKEINTERFACE || opcode == Opcodes.H_INVOKEINTERFACE) && !isInterface) {
            return "interface invocation requires an interface owner";
        }
        if ((opcode == Opcodes.INVOKEVIRTUAL || opcode == Opcodes.H_INVOKEVIRTUAL || constructor) && isInterface) {
            return "class invocation requires a class owner";
        }
        if (symbol.name().equals("<clinit>") || constructor != symbol.name().equals("<init>")
                && opcode != Opcodes.INVOKESPECIAL) {
            return "invalid initializer invocation";
        }
        if (symbol.name().equals("<init>") && !symbol.owner().equals(declaration.owner())) {
            return "constructors cannot be inherited";
        }
        if ((owner.access & Opcodes.ACC_PUBLIC) == 0 && !samePackage(caller.owner(), symbol.owner())) {
            return "inaccessible owner " + symbol.owner() + " from " + caller.owner();
        }
        if ((method.access & Opcodes.ACC_PUBLIC) == 0) {
            if ((method.access & Opcodes.ACC_PRIVATE) != 0) {
                if (!sameNest(caller.owner(), declaration.owner(), hierarchy)) return "inaccessible private method " + declaration;
            } else if (!samePackage(caller.owner(), declaration.owner())
                    && ((method.access & Opcodes.ACC_PROTECTED) == 0
                        || !hierarchy.isAssignable(declaration.owner(), caller.owner()))) {
                return "inaccessible method " + declaration + " from " + caller.owner();
            }
        }
        if ((opcode == Opcodes.INVOKESPECIAL || opcode == Opcodes.H_INVOKESPECIAL) && !symbol.name().equals("<init>")) {
            ClassNode current = hierarchy.get(caller.owner());
            boolean validOwner = symbol.owner().equals(caller.owner()) || symbol.owner().equals("java/lang/Object")
                    || (isInterface ? current.interfaces.contains(symbol.owner())
                        : (current.access & Opcodes.ACC_INTERFACE) == 0 && hierarchy.isAssignable(symbol.owner(), caller.owner()));
            if (!validOwner) return "invokespecial owner must be the current type, a superclass, or a direct superinterface";
        }
        return null;
    }

    /** 原符号只能在最终解析结果和访问约束都成立时替代声明 owner。 */
    public static String migrationOwner(MethodKey caller, MethodReferences.Reference reference, String inputOwner,
            ClassHierarchy hierarchy) {
        MethodKey target = reference.symbol();
        if (target.equals(hierarchy.selectInvocation(caller, target, reference.opcode()))
                && invocationError(caller, reference, target, hierarchy) == null) return target.owner();
        MethodKey candidate = new MethodKey(inputOwner, target.name(), target.descriptor());
        if (!target.equals(hierarchy.selectInvocation(caller, candidate, reference.opcode()))) return target.owner();
        boolean isInterface = (hierarchy.get(inputOwner).access & Opcodes.ACC_INTERFACE) != 0;
        var alternative = new MethodReferences.Reference(reference.instruction(), reference.path(), candidate, reference.opcode(), isInterface);
        return invocationError(caller, alternative, target, hierarchy) == null ? inputOwner : target.owner();
    }

    static boolean checksReceiver(MethodReferences.Reference reference) {
        return reference.path().equals("call") && reference.opcode() != Opcodes.INVOKESTATIC
                && !reference.symbol().name().equals("<init>");
    }

    static String receiverError(MethodKey caller, MethodReferences.Reference reference, MethodKey declaration, Frame<BasicValue> frame,
            ClassHierarchy hierarchy) {
        if (frame == null) return null;
        int position = frame.getStackSize() - Type.getArgumentTypes(reference.symbol().descriptor()).length - 1;
        if (position < 0) return "missing invocation receiver";
        Type receiver = frame.getStack(position).getType();
        if (BasicInterpreter.NULL_TYPE.equals(receiver)) return null;
        if (receiver == null || receiver.getSort() != Type.OBJECT && receiver.getSort() != Type.ARRAY) return "invocation requires a reference receiver, actual=" + receiver;
        if (reference.opcode() == Opcodes.INVOKEVIRTUAL && !hierarchy.isAssignable(reference.symbol().owner(), receiver.getInternalName())) {
            return "receiver must be assignable to " + reference.symbol().owner() + ", actual=" + receiver;
        }
        var method = ClassFiles.findMethod(hierarchy.get(declaration.owner()), declaration.name(), declaration.descriptor());
        boolean restricted = reference.opcode() == Opcodes.INVOKESPECIAL
                || (method.access & Opcodes.ACC_PROTECTED) != 0 && !samePackage(caller.owner(), declaration.owner());
        if (restricted && !hierarchy.isAssignable(caller.owner(), receiver.getInternalName())) {
            return "invokespecial or cross-package protected receiver must be " + caller.owner() + " or a subtype, actual=" + receiver;
        }
        return null;
    }

    static Frame<BasicValue>[] receiverFrames(MethodKey caller, MethodNode method, ClassHierarchy hierarchy) throws AnalyzerException {
        return new Analyzer<>(new ReceiverVerifier(hierarchy)).analyze(caller.owner(), method);
    }

    private static boolean samePackage(String first, String second) {
        return packageName(first).equals(packageName(second));
    }

    private static boolean sameNest(String first, String second, ClassHierarchy hierarchy) {
        if (first.equals(second)) return true;
        if (!samePackage(first, second)) return false;
        ClassNode left = hierarchy.get(first);
        ClassNode right = hierarchy.get(second);
        String host = left.nestHostClass == null ? first : left.nestHostClass;
        if (!samePackage(first, host)) return false;
        if (!host.equals(right.nestHostClass == null ? second : right.nestHostClass)) return false;
        ClassNode owner = hierarchy.get(host);
        return owner.nestHostClass == null && owner.nestMembers != null
                && (host.equals(first) || owner.nestMembers.contains(first))
                && (host.equals(second) || owner.nestMembers.contains(second));
    }

    /** 接收者类型只从阶段字节码求得，验证期间不触发业务类定义。 */
    private static final class ReceiverVerifier extends SimpleVerifier {
        private final ClassHierarchy hierarchy;

        private ReceiverVerifier(ClassHierarchy hierarchy) {
            super(Opcodes.ASM9, null, null, null, false);
            this.hierarchy = hierarchy;
        }

        @Override
        protected boolean isSubTypeOf(BasicValue value, BasicValue expected) {
            Type actual = value.getType();
            Type required = expected.getType();
            if (java.util.Objects.equals(actual, required)) return true;
            if (actual == null || required == null || !value.isReference() || !expected.isReference()) return false;
            if (BasicInterpreter.NULL_TYPE.equals(actual)) return true;
            int actualDimensions = actual.getSort() == Type.ARRAY ? actual.getDimensions() : 0;
            int requiredDimensions = required.getSort() == Type.ARRAY ? required.getDimensions() : 0;
            if (actualDimensions > 0) {
                actual = actual.getElementType();
                if (actual.getSort() != Type.OBJECT) {
                    actualDimensions--;
                    actual = Type.getObjectType("java/lang/Object");
                }
            }
            if (requiredDimensions > 0) {
                required = required.getElementType();
                if (required.getSort() != Type.OBJECT) return false;
            }
            if (actualDimensions < requiredDimensions) return false;
            if (actualDimensions > requiredDimensions) actual = Type.getObjectType("java/lang/Object");
            // JVM 验证类型允许接口接收一般引用，额外的特殊调用限制由调用点单独检查。
            return isAssignableFrom(required, actual) || isInterface(required);
        }

        @Override
        protected boolean isInterface(Type type) {
            return type.getSort() == Type.OBJECT && (hierarchy.get(type.getInternalName()).access & Opcodes.ACC_INTERFACE) != 0;
        }

        @Override
        protected Type getSuperClass(Type type) {
            if (type.getSort() == Type.ARRAY) return Type.getObjectType("java/lang/Object");
            String parent = hierarchy.get(type.getInternalName()).superName;
            return parent == null ? null : Type.getObjectType(parent);
        }

        @Override
        protected boolean isAssignableFrom(Type destination, Type source) {
            return destination.equals(source) || BasicInterpreter.NULL_TYPE.equals(source)
                    || hierarchy.isAssignable(destination.getInternalName(), source.getInternalName());
        }

        @Override
        protected Class<?> getClass(Type type) {
            throw new IllegalStateException("Unexpected reflective receiver type lookup " + type);
        }
    }

    public static void inspectFinalOverrides(ClassNode child, Set<MethodKey> finals, ClassHierarchy hierarchy,
            BiConsumer<MethodKey, MethodKey> conflict) {
        for (var method : child.methods) {
            if (method.name.startsWith("<") || (method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) != 0) continue;
            for (MethodKey ancestor : finals) {
                if (ancestor.owner().equals(child.name) || !ancestor.name().equals(method.name)
                        || !ancestor.descriptor().equals(method.desc)) continue;
                var inherited = ClassFiles.findMethod(hierarchy.get(ancestor.owner()), ancestor.name(), ancestor.descriptor());
                if ((inherited.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) != 0) continue;
                boolean accessible = (inherited.access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) != 0
                        || packageName(child.name).equals(packageName(ancestor.owner()));
                if (accessible && hierarchy.isAssignable(ancestor.owner(), child.name)) {
                    conflict.accept(new MethodKey(child.name, method.name, method.desc), ancestor);
                }
            }
        }
    }

    /** 具体接收者须能选择唯一的 public 具体实现，abstract 重声明参与接口最具体性筛选。 */
    public static void inspectDefaultConflicts(ClassNode receiver, Set<MethodKey> introduced, ClassHierarchy hierarchy,
            BiConsumer<MethodKey, java.util.List<MethodKey>> conflict, BiConsumer<MethodKey, MethodKey> inaccessible,
            BiConsumer<MethodKey, java.util.List<MethodKey>> abstractImplementation) {
        if ((receiver.access & (Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT)) != 0) return;
        Set<String> checked = new java.util.HashSet<>();
        for (MethodKey method : introduced.stream().sorted(java.util.Comparator.comparing(MethodKey::toString)).toList()) {
            if (!hierarchy.isAssignable(method.owner(), receiver.name) || !checked.add(method.name() + method.descriptor())) continue;
            Set<String> interfaces = new java.util.HashSet<>();
            Set<String> visited = new java.util.HashSet<>();
            String current = receiver.name;
            boolean classMethod = false;
            while (current != null && visited.add(current)) {
                ClassNode node = hierarchy.get(current);
                interfaces.addAll(node.interfaces);
                var declaration = ClassFiles.findMethod(node, method.name(), method.descriptor());
                if (declaration != null && (declaration.access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC)) == 0) {
                    if ((declaration.access & Opcodes.ACC_PUBLIC) == 0) {
                        inaccessible.accept(new MethodKey(receiver.name, method.name(), method.descriptor()),
                                new MethodKey(current, method.name(), method.descriptor()));
                    } else if ((declaration.access & Opcodes.ACC_ABSTRACT) != 0) {
                        abstractImplementation.accept(new MethodKey(receiver.name, method.name(), method.descriptor()),
                                java.util.List.of(new MethodKey(current, method.name(), method.descriptor())));
                    }
                    classMethod = true;
                    break;
                }
                current = node.superName;
            }
            if (classMethod) continue;
            var maximal = hierarchy.maximallySpecificInterfaces(interfaces, method.name(), method.descriptor());
            var defaults = maximal.stream()
                    .filter(candidate -> (ClassFiles.findMethod(hierarchy.get(candidate.owner()), candidate.name(), candidate.descriptor()).access
                            & Opcodes.ACC_ABSTRACT) == 0).toList();
            if (defaults.size() > 1) {
                conflict.accept(new MethodKey(receiver.name, method.name(), method.descriptor()), defaults);
            } else if (defaults.isEmpty() && !maximal.isEmpty()) {
                abstractImplementation.accept(new MethodKey(receiver.name, method.name(), method.descriptor()), maximal);
            }
        }
    }

    public static void inspectFinalAncestors(MethodKey child, ClassHierarchy hierarchy, BiConsumer<MethodKey, MethodKey> conflict) {
        ClassNode owner = hierarchy.get(child.owner());
        var method = ClassFiles.findMethod(owner, child.name(), child.descriptor());
        if ((method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) != 0) return;
        Set<String> seen = new java.util.HashSet<>();
        String parent = owner.superName;
        while (parent != null && seen.add(parent)) {
            ClassNode node = hierarchy.get(parent);
            var ancestor = ClassFiles.findMethod(node, child.name(), child.descriptor());
            if (ancestor != null && (ancestor.access & Opcodes.ACC_FINAL) != 0
                    && (ancestor.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0) {
                boolean accessible = (ancestor.access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) != 0
                        || packageName(child.owner()).equals(packageName(parent));
                if (accessible) conflict.accept(child, new MethodKey(parent, child.name(), child.descriptor()));
            }
            parent = node.superName;
        }
    }

    private static String packageName(String name) {
        int separator = name.lastIndexOf('/');
        return separator < 0 ? "" : name.substring(0, separator);
    }
}
