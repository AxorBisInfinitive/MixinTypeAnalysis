package love.crysh.mixinta.bytecode;

import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.diagnostic.Diagnostic;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Frame;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 引用在物理快照仍完整时解析，删除旧声明后继续使用同一绑定。 */
public final class InputSymbols {
    public record BoundReference(MethodKey caller, MethodReferences.Reference reference, MethodKey declaration, String failure) { }
    private record Resolution(MethodKey declaration, String failure) { }
    private record Invocation(MethodKey caller, MethodKey symbol, int opcode, boolean interfaceOwner) { }

    private final Map<MethodKey, Resolution> resolutions;
    private final Map<Invocation, Resolution> selections;
    private final Map<MethodKey, MethodKey> replacements;
    private final List<BoundReference> references;
    private final Map<MethodKey, MethodNode> methods;

    private InputSymbols(Map<MethodKey, Resolution> resolutions, Map<Invocation, Resolution> selections, Map<MethodKey, MethodKey> replacements,
            List<BoundReference> references, Map<MethodKey, MethodNode> methods) {
        this.resolutions = Map.copyOf(resolutions);
        this.selections = Map.copyOf(selections);
        this.replacements = Map.copyOf(replacements);
        this.references = List.copyOf(references);
        this.methods = Map.copyOf(methods);
    }

    public static InputSymbols empty() { return new InputSymbols(Map.of(), Map.of(), Map.of(), List.of(), Map.of()); }

    public static InputSymbols freeze(Map<String, ClassNode> physical, Set<MethodKey> removed,
            Map<MethodKey, MethodKey> replacements, ClassHierarchy hierarchy) {
        return freeze(physical, removed, replacements, hierarchy, reference -> true);
    }

    public static InputSymbols freezeReplacements(Map<String, ClassNode> physical, Set<MethodKey> removed,
            Map<MethodKey, MethodKey> replacements, ClassHierarchy hierarchy) {
        Set<String> signatures = replacements.keySet().stream().map(method -> method.name() + method.descriptor())
                .collect(java.util.stream.Collectors.toSet());
        return freeze(physical, removed, replacements, hierarchy,
                reference -> signatures.contains(reference.symbol().name() + reference.symbol().descriptor()));
    }

    private static InputSymbols freeze(Map<String, ClassNode> physical, Set<MethodKey> removed,
            Map<MethodKey, MethodKey> replacements, ClassHierarchy hierarchy,
            java.util.function.Predicate<MethodReferences.Reference> included) {
        Map<MethodKey, Resolution> resolved = new LinkedHashMap<>();
        Map<Invocation, Resolution> selected = new LinkedHashMap<>();
        List<BoundReference> references = new ArrayList<>();
        Map<MethodKey, MethodNode> methods = new LinkedHashMap<>();
        for (ClassNode node : physical.values()) {
            for (var method : node.methods) {
                MethodKey key = new MethodKey(node.name, method.name, method.desc);
                if (removed.contains(key)) continue;
                methods.put(replacements.getOrDefault(key, key), method);
                MethodReferences.inspect(method, reference -> {
                    if (!included.test(reference)) return;
                    Resolution resolution = resolved.computeIfAbsent(reference.symbol(), symbol -> {
                        try {
                            return new Resolution(hierarchy.resolve(symbol.owner(), symbol.name(), symbol.descriptor()), null);
                        } catch (IllegalArgumentException failure) {
                            return new Resolution(null, failure.getMessage());
                        }
                    });
                    MethodKey caller = replacements.getOrDefault(key, key);
                    selected.computeIfAbsent(new Invocation(caller, reference.symbol(), reference.opcode(), reference.isInterface()), invocation -> {
                        if (reference.opcode() != org.objectweb.asm.Opcodes.INVOKESPECIAL
                                && reference.opcode() != org.objectweb.asm.Opcodes.H_INVOKESPECIAL) return resolution;
                        try {
                            return new Resolution(hierarchy.selectInvocation(key, reference.symbol(), reference.opcode()), null);
                        } catch (IllegalArgumentException failure) {
                            return new Resolution(null, failure.getMessage());
                        }
                    });
                    references.add(new BoundReference(caller, reference,
                            resolution.declaration(), resolution.failure()));
                });
            }
        }
        return new InputSymbols(resolved, selected, replacements, references, methods);
    }

    public static void validateOutputForms(Map<String, ClassNode> output, Set<MethodKey> targets,
            ClassHierarchy hierarchy, List<Diagnostic> diagnostics) {
        Set<String> signatures = targets.stream().map(target -> target.name() + target.descriptor())
                .collect(java.util.stream.Collectors.toSet());
        freeze(output, Set.of(), Map.of(), hierarchy, reference ->
                signatures.contains(reference.symbol().name() + reference.symbol().descriptor()))
                .validateForms(targets, hierarchy, diagnostics, true);
    }

    public MethodKey resolve(MethodKey symbol, ClassHierarchy fallback) {
        Resolution resolution = resolutions.get(symbol);
        if (resolution == null) return fallback.resolve(symbol.owner(), symbol.name(), symbol.descriptor());
        if (resolution.failure() != null) throw new IllegalArgumentException(resolution.failure());
        return resolution.declaration();
    }

    public MethodKey effective(MethodKey declaration) {
        if (declaration == null) return null;
        return replacements.getOrDefault(declaration, declaration);
    }

    public MethodKey select(MethodKey caller, MethodKey symbol, int opcode, boolean interfaceOwner, ClassHierarchy fallback) {
        Resolution selection = selections.get(new Invocation(caller, symbol, opcode, interfaceOwner));
        if (selection == null) return fallback.selectInvocation(caller, symbol, opcode);
        if (selection.failure() != null) throw new IllegalArgumentException(selection.failure());
        return selection.declaration();
    }

    public List<BoundReference> references() { return references; }

    /** 物理声明仍存在时冻结的绑定决定改写身份，最终层次决定可用的符号 owner。 */
    public Set<String> normalizeReferences(Map<MethodKey, MethodKey> identities, ClassHierarchy hierarchy, List<Diagnostic> diagnostics) {
        Map<MethodKey, Map<MethodReferences.Reference, MethodReferences.Reference>> changes = new LinkedHashMap<>();
        for (BoundReference bound : references) {
            var reference = bound.reference();
            try {
                MethodKey selected = select(bound.caller(), reference.symbol(), reference.opcode(), reference.isInterface(), hierarchy);
                MethodKey target = selected == null ? null : identities.get(selected);
                if (target == null) {
                    if (bound.declaration() != null && identities.containsKey(bound.declaration())) {
                        diagnostics.add(new Diagnostic("INVALID_INVOCATION_FORM", bound.caller(), reference.instruction(), -1,
                                reference.path() + " temporary declaration " + bound.declaration() + " selects unregistered implementation " + selected));
                    }
                    continue;
                }
                boolean interfaceOwner = (hierarchy.get(target.owner()).access & org.objectweb.asm.Opcodes.ACC_INTERFACE) != 0;
                var preferred = new MethodReferences.Reference(reference.instruction(), reference.path(), target, reference.opcode(), interfaceOwner);
                String owner = MethodLinkage.migrationOwner(bound.caller(), preferred, reference.symbol().owner(), hierarchy);
                var symbol = new MethodKey(owner, target.name(), target.descriptor());
                interfaceOwner = (hierarchy.get(owner).access & org.objectweb.asm.Opcodes.ACC_INTERFACE) != 0;
                var replacement = new MethodReferences.Reference(reference.instruction(), reference.path(), symbol, reference.opcode(), interfaceOwner);
                String error = MethodLinkage.invocationError(bound.caller(), replacement, target, hierarchy);
                if (error == null && !target.equals(hierarchy.selectInvocation(bound.caller(), symbol, reference.opcode()))) {
                    error = "normalized invocation does not select frozen target " + target;
                }
                if (error != null) {
                    diagnostics.add(new Diagnostic("INVALID_INVOCATION_FORM", bound.caller(), reference.instruction(), -1,
                            reference.path() + " " + symbol + " " + error));
                    continue;
                }
                changes.computeIfAbsent(bound.caller(), ignored -> new LinkedHashMap<>()).put(reference, replacement);
            } catch (IllegalArgumentException failure) {
                diagnostics.add(new Diagnostic("MISSING_HIERARCHY", bound.caller(), reference.instruction(), -1, failure.getMessage()));
            }
        }
        Set<String> modified = new java.util.LinkedHashSet<>();
        changes.forEach((caller, replacements) -> {
            if (MethodReferences.remap(methods.get(caller), reference -> replacements.getOrDefault(reference, reference))) modified.add(caller.owner());
        });
        return Set.copyOf(modified);
    }

    public static void validateTemporaryReferences(Map<String, ClassNode> classes, Set<MethodKey> temporary,
            ClassHierarchy hierarchy, List<Diagnostic> diagnostics) {
        for (ClassNode node : classes.values()) {
            for (MethodNode method : node.methods) {
                MethodKey caller = new MethodKey(node.name, method.name, method.desc);
                MethodReferences.inspect(method, reference -> {
                    var symbol = reference.symbol();
                    var candidates = temporary.stream().filter(target -> target.name().equals(symbol.name())
                            && target.descriptor().equals(symbol.descriptor())).toList();
                    if (candidates.isEmpty()) return;
                    try {
                        MethodKey resolved = hierarchy.resolve(symbol.owner(), symbol.name(), symbol.descriptor());
                        MethodKey selected = hierarchy.selectInvocation(caller, symbol, reference.opcode());
                        boolean remains = temporary.contains(symbol) || resolved != null && temporary.contains(resolved)
                                || selected != null && temporary.contains(selected);
                        if (resolved == null) {
                            for (MethodKey candidate : candidates) remains |= hierarchy.isAssignable(candidate.owner(), symbol.owner());
                        }
                        if (remains) diagnostics.add(new Diagnostic("TEMPORARY_REFERENCE_REMAINS", caller, reference.instruction(), -1,
                                reference.path() + " " + symbol));
                    } catch (IllegalArgumentException failure) {
                        diagnostics.add(new Diagnostic("MISSING_HIERARCHY", caller, reference.instruction(), -1, failure.getMessage()));
                    }
                });
            }
        }
    }

    public void validateForms(Set<MethodKey> targets, ClassHierarchy hierarchy, List<Diagnostic> diagnostics) {
        validateForms(targets, hierarchy, diagnostics, false);
    }

    private void validateForms(Set<MethodKey> targets, ClassHierarchy hierarchy, List<Diagnostic> diagnostics, boolean recomputeFrames) {
        Set<String> signatures = targets.stream().map(target -> target.name() + target.descriptor())
                .collect(java.util.stream.Collectors.toSet());
        Map<MethodKey, Frame<BasicValue>[]> frames = new java.util.HashMap<>();
        Set<MethodKey> verified = new java.util.HashSet<>();
        Set<MethodKey> invalidFrames = new java.util.HashSet<>();
        for (BoundReference bound : references) {
            if (!signatures.contains(bound.reference().symbol().name() + bound.reference().symbol().descriptor())) continue;
            try {
                if (bound.declaration() == null) {
                    var symbol = bound.reference().symbol();
                    boolean related = false;
                    for (MethodKey target : targets) {
                        if (target.name().equals(symbol.name()) && target.descriptor().equals(symbol.descriptor())
                                && hierarchy.isAssignable(target.owner(), symbol.owner())) related = true;
                    }
                    if (!related) continue;
                    if (bound.failure() != null) throw new IllegalArgumentException(bound.failure());
                    diagnostics.add(new Diagnostic("INVALID_INVOCATION_FORM", bound.caller(), bound.reference().instruction(), -1,
                            bound.reference().path() + " " + symbol + " unresolved method reference opcode=" + bound.reference().opcode()));
                    continue;
                }
                MethodKey selected = select(bound.caller(), bound.reference().symbol(), bound.reference().opcode(), bound.reference().isInterface(), hierarchy);
                if (!targets.contains(bound.declaration()) && (selected == null || !targets.contains(selected))) continue;
                String error = MethodLinkage.invocationError(bound.caller(), bound.reference(), bound.declaration(), hierarchy);
                if (error == null && MethodLinkage.checksReceiver(bound.reference())) {
                    if (invalidFrames.contains(bound.caller())) continue;
                    if (!frames.containsKey(bound.caller())) {
                        try {
                            frames.put(bound.caller(), MethodLinkage.receiverFrames(bound.caller(), methods.get(bound.caller()), hierarchy));
                        } catch (AnalyzerException failure) {
                            invalidFrames.add(bound.caller());
                            diagnostics.add(new Diagnostic("INVALID_CALLER_BYTECODE", bound.caller(), bound.reference().instruction(), -1, failure.getMessage()));
                            continue;
                        }
                    }
                    error = MethodLinkage.receiverError(bound.caller(), bound.reference(), bound.declaration(),
                            frames.get(bound.caller())[bound.reference().instruction()], hierarchy);
                }
                if (error == null && bound.reference().path().equals("call")) {
                    if (invalidFrames.contains(bound.caller())) continue;
                    if (verified.add(bound.caller())) {
                        var problems = BytecodeVerifier.verifyMethod(hierarchy.get(bound.caller().owner()), methods.get(bound.caller()), hierarchy, recomputeFrames);
                        for (String problem : problems) diagnostics.add(new Diagnostic("INVALID_CALLER_BYTECODE", bound.caller(),
                                bound.reference().instruction(), -1, problem));
                        if (!problems.isEmpty()) {
                            invalidFrames.add(bound.caller());
                            continue;
                        }
                    }
                }
                if (error != null) diagnostics.add(new Diagnostic("INVALID_INVOCATION_FORM", bound.caller(),
                        bound.reference().instruction(), -1, bound.reference().path() + " " + bound.reference().symbol()
                                + " resolved=" + bound.declaration() + " opcode=" + bound.reference().opcode()
                                + " interface=" + bound.reference().isInterface() + " " + error));
            } catch (IllegalArgumentException failure) {
                diagnostics.add(new Diagnostic("MISSING_HIERARCHY", bound.caller(), bound.reference().instruction(), -1, failure.getMessage()));
            }
        }
    }
}
