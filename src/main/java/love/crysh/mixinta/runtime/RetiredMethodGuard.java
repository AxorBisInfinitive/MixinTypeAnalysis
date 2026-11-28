package love.crysh.mixinta.runtime;

import love.crysh.mixinta.bytecode.ClassByteSource;
import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.bytecode.MethodReferences;
import love.crysh.mixinta.bytecode.MethodLinkage;

import org.objectweb.asm.tree.ClassNode;

import java.util.HashMap;
import java.util.Map;
import java.util.function.BiFunction;

/** 检查批次外定义中的失效引用、新增 final 及接口 default 派发约束。 */
final class RetiredMethodGuard {
    static void check(RuntimeSnapshot snapshot, String name, byte[] bytes, ClassByteSource dependencies,
            BiFunction<String, String, IllegalStateException> failure) {
        if (snapshot.retiredMethods().isEmpty() && snapshot.finalizedMethods().isEmpty() && snapshot.introducedDefaultMethods().isEmpty()) return;
        ClassNode node = ClassFiles.read(bytes);
        Map<String, ClassNode> nodes = new HashMap<>();
        snapshot.afterMixins().forEach((key, value) -> nodes.put(key, ClassFiles.read(value)));
        nodes.put(name, node);
        ClassHierarchy hierarchy = new ClassHierarchy(nodes, dependencies);
        Map<String, ClassNode> finalNodes = new HashMap<>(nodes);
        for (String owner : snapshot.modifiedClasses()) {
            finalNodes.put(owner, ClassFiles.read(snapshot.outputOf(owner)));
        }
        finalNodes.put(name, node);
        try {
            var finalHierarchy = new ClassHierarchy(finalNodes, dependencies);
            MethodLinkage.inspectFinalOverrides(node, snapshot.finalizedMethods(), finalHierarchy, (child, ancestor) -> {
                throw failure.apply("FINAL_OVERRIDE_CONFLICT", child + " overrides final method " + ancestor);
            });
            MethodLinkage.inspectDefaultConflicts(node, snapshot.introducedDefaultMethods(), finalHierarchy, (receiver, defaults) -> {
                throw failure.apply("DEFAULT_METHOD_CONFLICT", receiver + " conflicting default methods " + defaults);
            }, (receiver, selected) -> {
                throw failure.apply("DEFAULT_METHOD_ACCESS_CONFLICT",
                        receiver + " selected class method " + selected + " must be public for interface default dispatch");
            }, (receiver, selected) -> {
                throw failure.apply("DEFAULT_METHOD_ABSTRACT_CONFLICT",
                        receiver + " selected abstract methods " + selected + " require a concrete implementation for interface default dispatch");
            });
        } catch (IllegalArgumentException missing) {
            throw failure.apply("UNRESOLVED_LATE_HIERARCHY", name + " " + missing.getMessage());
        }
        for (var method : node.methods) {
            MethodReferences.visit(method, (instruction, reference) -> {
                boolean candidate = snapshot.retiredMethods().stream().anyMatch(retired ->
                        retired.name().equals(reference.name()) && retired.descriptor().equals(reference.descriptor()));
                if (!candidate) return;
                try {
                    var resolved = hierarchy.resolve(reference.owner(), reference.name(), reference.descriptor());
                    if (snapshot.retiredMethods().contains(resolved)) {
                        throw failure.apply("LATE_OLD_DESCRIPTOR", name + "." + method.name + method.desc
                                + " instruction=" + instruction + " -> " + reference);
                    }
                } catch (IllegalArgumentException missing) {
                    throw failure.apply("UNRESOLVED_LATE_REFERENCE", reference + " " + missing.getMessage());
                }
            });
        }
    }
}
