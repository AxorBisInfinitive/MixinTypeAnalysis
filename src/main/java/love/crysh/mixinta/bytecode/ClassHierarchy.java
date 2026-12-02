package love.crysh.mixinta.bytecode;

import love.crysh.mixinta.model.MethodKey;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** 从字节码读取层次信息，计算栈帧期间避免定义或初始化被分析的类。 */
public final class ClassHierarchy {
    private final Map<String, ClassNode> classes;
    private final ClassByteSource resources;
    private QueryCache queries;

    private record Assignment(String destination, String source) { }
    public record QueryStats(long calls, long hits, long failures, long nodes) { }
    private static final class QueryCache {
        final Map<MethodKey, MethodKey> resolutions = new HashMap<>();
        final Map<MethodKey, MethodKey> virtuals = new HashMap<>();
        final Map<Assignment, Boolean> assignments = new HashMap<>();
        long calls, hits, failures, nodes;
    }

    /** 查询结果只适用于本次只读阶段，调用方在此期间不得修改 get 返回的节点。 */
    public ClassHierarchy readOnlyQueries() {
        ClassHierarchy snapshot = new ClassHierarchy(classes, resources);
        snapshot.queries = new QueryCache();
        return snapshot;
    }

    public QueryStats queryStats() {
        return queries == null ? new QueryStats(0, 0, 0, 0)
                : new QueryStats(queries.calls, queries.hits, queries.failures, queries.nodes);
    }

    private <K, V> V query(Map<K, V> cache, K key, java.util.function.Supplier<V> lookup) {
        queries.calls++;
        if (cache.containsKey(key)) {
            queries.hits++;
            return cache.get(key);
        }
        try {
            V result = lookup.get();
            cache.put(key, result);
            return result;
        } catch (RuntimeException failure) {
            queries.failures++;
            throw failure;
        }
    }

    public ClassHierarchy(Map<String, ClassNode> classes, ClassLoader resources) {
        this(classes, ClassByteSource.from(resources));
    }

    public ClassHierarchy(Map<String, ClassNode> classes, ClassByteSource resources) {
        this.classes = new HashMap<>(classes);
        this.resources = resources;
    }

    public ClassNode get(String name) {
        if (queries != null) queries.nodes++;
        return classes.computeIfAbsent(name, this::readResource);
    }

    public MethodKey resolve(String owner, String name, String descriptor) {
        if (queries == null) return resolveUncached(owner, name, descriptor);
        return query(queries.resolutions, new MethodKey(owner, name, descriptor), () -> resolveUncached(owner, name, descriptor));
    }

    private MethodKey resolveUncached(String owner, String name, String descriptor) {
        ClassNode root = get(owner);
        if (name.equals("<init>")) {
            return ClassFiles.findMethod(root, name, descriptor) == null ? null : new MethodKey(owner, name, descriptor);
        }
        Set<String> interfaces = new HashSet<>();
        Set<String> classesVisited = new HashSet<>();
        String currentClass = owner;
        while (currentClass != null && classesVisited.add(currentClass)) {
            ClassNode node = get(currentClass);
            if (ClassFiles.findMethod(node, name, descriptor) != null) return new MethodKey(currentClass, name, descriptor);
            interfaces.addAll(node.interfaces);
            if ((node.access & Opcodes.ACC_INTERFACE) != 0) {
                var objectMethod = ClassFiles.findMethod(get("java/lang/Object"), name, descriptor);
                if (objectMethod != null && (objectMethod.access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC)) == Opcodes.ACC_PUBLIC) {
                    return new MethodKey("java/lang/Object", name, descriptor);
                }
                break;
            }
            currentClass = node.superName;
        }
        var maximal = maximallySpecificInterfaces(interfaces, name, descriptor);
        var defaults = maximal.stream().filter(candidate ->
                (ClassFiles.findMethod(get(candidate.owner()), name, descriptor).access & Opcodes.ACC_ABSTRACT) == 0).toList();
        if (defaults.size() == 1) return defaults.getFirst();
        return defaults.isEmpty() && !maximal.isEmpty() ? maximal.getFirst() : null;
    }

    /** 特殊调用的方法选择依赖 caller，符号解析结果不能直接充当执行方法。 */
    public MethodKey selectInvocation(MethodKey caller, MethodKey symbol, int opcode) {
        MethodKey declaration = resolve(symbol.owner(), symbol.name(), symbol.descriptor());
        if (declaration == null || symbol.name().equals("<init>")
                || opcode != Opcodes.INVOKESPECIAL && opcode != Opcodes.H_INVOKESPECIAL) return declaration;
        ClassNode current = get(caller.owner());
        if ((current.access & Opcodes.ACC_INTERFACE) == 0 && (get(symbol.owner()).access & Opcodes.ACC_INTERFACE) == 0
                && !caller.owner().equals(symbol.owner()) && isAssignable(symbol.owner(), caller.owner())) {
            String parent = current.superName;
            Set<String> visited = new HashSet<>();
            while (parent != null && visited.add(parent)) {
                ClassNode node = get(parent);
                var method = ClassFiles.findMethod(node, symbol.name(), symbol.descriptor());
                if (method != null && (method.access & Opcodes.ACC_STATIC) == 0) {
                    return new MethodKey(parent, symbol.name(), symbol.descriptor());
                }
                parent = node.superName;
            }
            return resolveVirtual(current.superName, symbol.name(), symbol.descriptor());
        }
        return declaration;
    }

    public boolean hasInheritedMethod(ClassNode node, String name, String descriptor) {
        if (node.superName != null && isInherited(node, resolve(node.superName, name, descriptor))) {
            return true;
        }
        return node.interfaces.stream().anyMatch(parent -> isInherited(node, resolve(parent, name, descriptor)));
    }

    /** 实例派发先选择类方法，再选择最具体接口中的唯一 default 实现。 */
    public MethodKey resolveVirtual(String owner, String name, String descriptor) {
        if (queries == null) return resolveVirtualUncached(owner, name, descriptor);
        return query(queries.virtuals, new MethodKey(owner, name, descriptor), () -> resolveVirtualUncached(owner, name, descriptor));
    }

    private MethodKey resolveVirtualUncached(String owner, String name, String descriptor) {
        Set<String> interfaces = new HashSet<>();
        Set<String> visited = new HashSet<>();
        String current = owner;
        while (current != null && visited.add(current)) {
            ClassNode node = get(current);
            interfaces.addAll(node.interfaces);
            var method = ClassFiles.findMethod(node, name, descriptor);
            if (method != null && (method.access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC)) == 0) {
                return new MethodKey(current, name, descriptor);
            }
            current = node.superName;
        }
        var implementations = maximallySpecificInterfaces(interfaces, name, descriptor).stream()
                .filter(candidate -> (ClassFiles.findMethod(get(candidate.owner()), name, descriptor).access & Opcodes.ACC_ABSTRACT) == 0)
                .toList();
        return implementations.size() == 1 ? implementations.getFirst() : null;
    }

    java.util.List<MethodKey> maximallySpecificInterfaces(Set<String> interfaces, String name, String descriptor) {
        Set<MethodKey> candidates = new HashSet<>();
        Set<String> visited = new HashSet<>();
        ArrayDeque<String> pending = new ArrayDeque<>(interfaces);
        while (!pending.isEmpty()) {
            String current = pending.removeFirst();
            if (!visited.add(current)) continue;
            ClassNode node = get(current);
            var method = ClassFiles.findMethod(node, name, descriptor);
            if (method != null && (method.access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC)) == 0) {
                candidates.add(new MethodKey(current, name, descriptor));
            }
            pending.addAll(node.interfaces);
        }
        return candidates.stream()
                .filter(candidate -> candidates.stream().noneMatch(other -> !other.equals(candidate)
                        && isAssignable(candidate.owner(), other.owner())))
                .sorted(java.util.Comparator.comparing(MethodKey::owner))
                .toList();
    }

    private boolean isInherited(ClassNode child, MethodKey key) {
        if (key == null) {
            return false;
        }
        var method = ClassFiles.findMethod(get(key.owner()), key.name(), key.descriptor());
        if ((method.access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC)) != 0) {
            return false;
        }
        return (method.access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) != 0
                || packageName(child.name).equals(packageName(key.owner()));
    }

    private static String packageName(String name) {
        int separator = name.lastIndexOf('/');
        return separator < 0 ? "" : name.substring(0, separator);
    }

    public ClassWriter writer() {
        return new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
            @Override
            protected String getCommonSuperClass(String first, String second) {
                return commonSuperType(first, second);
            }
        };
    }

    /** 使用与输出栈帧相同的规则计算引用合流类型，输入为 JVM 内部名称。 */
    public String commonSuperType(String first, String second) {
        if (isAssignable(first, second)) {
            return first;
        }
        if (isAssignable(second, first)) {
            return second;
        }
        if (first.startsWith("[") && second.startsWith("[")) {
            Type firstElement = Type.getType(first.substring(1));
            Type secondElement = Type.getType(second.substring(1));
            if (isReference(firstElement) && isReference(secondElement)) {
                String common = commonSuperType(firstElement.getInternalName(), secondElement.getInternalName());
                return "[" + referenceDescriptor(common);
            }
            return "java/lang/Object";
        }
        if (first.startsWith("[") || second.startsWith("[")
                || (get(first).access & Opcodes.ACC_INTERFACE) != 0
                || (get(second).access & Opcodes.ACC_INTERFACE) != 0) {
            return "java/lang/Object";
        }
        String parent = get(first).superName;
        Set<String> visited = new HashSet<>();
        while (parent != null && visited.add(parent)) {
            if (isAssignable(parent, second)) {
                return parent;
            }
            parent = get(parent).superName;
        }
        return "java/lang/Object";
    }

    public boolean isAssignable(String destination, String source) {
        if (queries == null) return isAssignableUncached(destination, source);
        return query(queries.assignments, new Assignment(destination, source), () -> isAssignableUncached(destination, source));
    }

    private boolean isAssignableUncached(String destination, String source) {
        if (destination.equals(source) || destination.equals("java/lang/Object")) {
            return true;
        }
        if (source.startsWith("[")) {
            if (destination.equals("java/lang/Cloneable") || destination.equals("java/io/Serializable")) {
                return true;
            }
            if (!destination.startsWith("[")) {
                return false;
            }
            Type sourceElement = Type.getType(source.substring(1));
            Type destinationElement = Type.getType(destination.substring(1));
            return isReference(sourceElement) && isReference(destinationElement)
                    && isAssignable(destinationElement.getInternalName(), sourceElement.getInternalName());
        }
        if (destination.startsWith("[")) {
            return false;
        }
        Set<String> visited = new HashSet<>();
        ArrayDeque<String> pending = new ArrayDeque<>();
        pending.add(source);
        while (!pending.isEmpty()) {
            String current = pending.removeFirst();
            if (current.equals(destination)) {
                return true;
            }
            if (!visited.add(current)) {
                continue;
            }
            ClassNode node = get(current);
            if (node.superName != null) {
                pending.add(node.superName);
            }
            pending.addAll(node.interfaces);
        }
        return false;
    }

    private ClassNode readResource(String name) {
        try {
            byte[] bytes = resources.read(name);
            if (bytes == null) {
                throw new IllegalArgumentException("Class hierarchy metadata is missing for " + name);
            }
            ClassNode node = new ClassNode();
            new ClassReader(bytes).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return node;
        } catch (IOException failure) {
            throw new IllegalArgumentException("Cannot read class hierarchy for " + name, failure);
        }
    }

    private static boolean isReference(Type type) {
        return type.getSort() == Type.OBJECT || type.getSort() == Type.ARRAY;
    }

    private static String referenceDescriptor(String name) {
        return name.startsWith("[") ? name : "L" + name + ";";
    }
}
