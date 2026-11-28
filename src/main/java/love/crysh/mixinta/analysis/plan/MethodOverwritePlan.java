package love.crysh.mixinta.analysis.plan;

import love.crysh.mixinta.analysis.declaration.OverwriteBinding;
import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.bytecode.ClassByteSource;
import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.bytecode.InputSymbols;
import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.diagnostic.TypedOverwriteException;
import org.objectweb.asm.tree.ClassNode;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 在独立节点上安装全部最终方法，内部引用使用同一组冻结身份。 */
public final class MethodOverwritePlan {
    private final List<OverwriteBinding> bindings;

    public MethodOverwritePlan(List<OverwriteBinding> bindings) {
        this.bindings = List.copyOf(bindings);
    }

    public Set<MethodKey> temporaryMethods() {
        return bindings.stream().map(OverwriteBinding::staged).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    public Set<MethodKey> replacementMethods() {
        return bindings.stream().map(OverwriteBinding::replacement).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    public Set<String> apply(Map<String, ClassNode> classes, ClassByteSource resources) {
        Set<String> modified = new LinkedHashSet<>();
        Map<MethodKey, MethodKey> names = new LinkedHashMap<>();
        bindings.forEach(binding -> names.put(binding.staged(), binding.replacement()));
        Set<MethodKey> removed = bindings.stream().map(OverwriteBinding::original).collect(java.util.stream.Collectors.toSet());
        var symbols = InputSymbols.freezeReplacements(classes, removed, names, new ClassHierarchy(classes, resources));
        for (OverwriteBinding binding : bindings) {
            var owner = classes.get(binding.original().owner());
            owner.methods.remove(ClassFiles.findMethod(owner, binding.original().name(), binding.original().descriptor()));
            var implementation = ClassFiles.findMethod(owner, binding.staged().name(), binding.staged().descriptor());
            implementation.name = binding.replacement().name();
            implementation.access = binding.installationAccess(implementation.access);
            modified.add(owner.name);
        }
        for (ClassNode node : classes.values()) {
            Set<MethodKey> methods = new java.util.HashSet<>();
            for (var method : node.methods) {
                MethodKey key = new MethodKey(node.name, method.name, method.desc);
                if (!methods.add(key)) throw new TypedOverwriteException(List.of(
                        new Diagnostic("SIGNATURE_COLLISION", key, -1, -1, "Multiple surviving methods have the same identity")));
            }
        }
        var diagnostics = new java.util.ArrayList<Diagnostic>();
        var hierarchy = new ClassHierarchy(classes, resources);
        modified.addAll(symbols.normalizeReferences(names, hierarchy, diagnostics));
        InputSymbols.validateTemporaryReferences(classes, names.keySet(), hierarchy, diagnostics);
        TypedOverwriteException.throwIfErrors(diagnostics);
        return Set.copyOf(modified);
    }
}
