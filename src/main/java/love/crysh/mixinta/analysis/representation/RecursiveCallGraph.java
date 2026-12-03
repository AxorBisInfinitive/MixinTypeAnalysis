package love.crysh.mixinta.analysis.representation;

import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.model.MethodKey;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 冻结已发现方法间的直接调用依赖，以迭代遍历分组递归分量。 */
final class RecursiveCallGraph {
    private RecursiveCallGraph() { }

    private record Visit(MethodKey method, Iterator<MethodKey> children) { }

    static List<List<MethodKey>> components(Map<MethodKey, MethodNode> methods, ClassHierarchy hierarchy) {
        Map<MethodKey, Set<MethodKey>> edges = new LinkedHashMap<>();
        Map<MethodKey, Set<MethodKey>> reverse = new LinkedHashMap<>();
        List<MethodKey> ordered = methods.keySet().stream().sorted(Comparator.comparing(MethodKey::toString)).toList();
        Set<String> signatures = new LinkedHashSet<>();
        ordered.forEach(method -> {
            signatures.add(method.name() + method.descriptor());
            edges.put(method, new LinkedHashSet<>());
            reverse.put(method, new LinkedHashSet<>());
        });
        for (MethodKey method : ordered) {
            for (var instruction : methods.get(method).instructions) {
                if (!(instruction instanceof MethodInsnNode call) || !signatures.contains(call.name + call.desc)) continue;
                MethodKey target;
                try {
                    target = hierarchy.selectInvocation(method, new MethodKey(call.owner, call.name, call.desc), call.getOpcode());
                } catch (IllegalArgumentException unresolved) {
                    // 分组只提供调度顺序，迁移调用的解析错误由约束分析收集。
                    continue;
                }
                if (!methods.containsKey(target)) continue;
                edges.get(method).add(target);
                reverse.get(target).add(method);
            }
        }
        Set<MethodKey> visited = new LinkedHashSet<>();
        List<MethodKey> finished = new ArrayList<>();
        for (MethodKey method : ordered) {
            if (!visited.add(method)) continue;
            ArrayDeque<Visit> pending = new ArrayDeque<>();
            pending.addLast(new Visit(method, edges.get(method).iterator()));
            while (!pending.isEmpty()) {
                Visit frame = pending.getLast();
                if (!frame.children().hasNext()) {
                    finished.add(pending.removeLast().method());
                    continue;
                }
                MethodKey child = frame.children().next();
                if (visited.add(child)) pending.addLast(new Visit(child, edges.get(child).iterator()));
            }
        }
        visited.clear();
        List<List<MethodKey>> components = new ArrayList<>();
        for (MethodKey method : finished.reversed()) {
            if (!visited.add(method)) continue;
            ArrayDeque<MethodKey> pending = new ArrayDeque<>();
            List<MethodKey> component = new ArrayList<>();
            pending.addLast(method);
            while (!pending.isEmpty()) {
                MethodKey current = pending.removeLast();
                component.add(current);
                for (MethodKey parent : reverse.get(current)) if (visited.add(parent)) pending.addLast(parent);
            }
            components.add(component.stream().sorted(Comparator.comparing(MethodKey::toString)).toList());
        }
        return List.copyOf(components);
    }
}
