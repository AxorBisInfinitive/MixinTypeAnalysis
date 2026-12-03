package love.crysh.mixinta.analysis.representation;

import love.crysh.mixinta.analysis.plan.RepresentationPlan;
import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.model.MethodKey;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 为同一方法体中的规则调用建立共享的访问路径和桥接计划。 */
final class RuleAccess {
    private final MethodKey caller;
    private final Map<String, ClassNode> classes;
    private final List<Diagnostic> diagnostics;
    private final Map<MethodKey, RepresentationPlan.Bridge> bridges = new LinkedHashMap<>();

    RuleAccess(MethodKey caller, Map<String, ClassNode> classes, List<Diagnostic> diagnostics) {
        this.caller = caller;
        this.classes = classes;
        this.diagnostics = diagnostics;
    }

    MethodKey callable(MethodKey helper) {
        if (helper.owner().equals(caller.owner())) return helper;
        ClassNode owner = classes.get(helper.owner());
        var method = owner == null ? null : ClassFiles.findMethod(owner, helper.name(), helper.descriptor());
        boolean samePackage = packageName(helper.owner()).equals(packageName(caller.owner()));
        if (owner != null && method == null) return helper;
        if (method == null || (owner.access & Opcodes.ACC_PUBLIC) == 0 && !samePackage) {
            diagnostics.add(new Diagnostic("RULE_HELPER_INACCESSIBLE", caller, -1, -1, helper.toString()));
            return helper;
        }
        if ((method.access & Opcodes.ACC_PUBLIC) != 0 || (method.access & Opcodes.ACC_PRIVATE) == 0 && samePackage) return helper;
        return bridges.computeIfAbsent(helper, key -> {
            String name = "mixinta$rule$" + key.name() + "$" + owner.methods.indexOf(method);
            List<String> names = new ArrayList<>();
            owner.methods.forEach(existing -> names.add(existing.name));
            bridges.values().stream().filter(bridge -> bridge.method().owner().equals(owner.name))
                    .forEach(bridge -> names.add(bridge.method().name()));
            while (names.contains(name)) name += "$";
            return new RepresentationPlan.Bridge(new MethodKey(owner.name, name, key.descriptor()), key, List.of());
        }).method();
    }

    List<RepresentationPlan.Bridge> bridges() { return List.copyOf(bridges.values()); }

    private static String packageName(String owner) {
        int separator = owner.lastIndexOf('/');
        return separator < 0 ? "" : owner.substring(0, separator);
    }
}
