package love.crysh.mixinta.analysis.plan;

import love.crysh.mixinta.analysis.declaration.GenericContainerSignatures;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.model.SignatureRewrite;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 已证明元素流之后，更新擦除容器的读回类型及泛型元数据。 */
public record ReferenceContainerPlan(List<Cast> casts, List<SignatureRewrite> signatures) {
    public ReferenceContainerPlan {
        casts = List.copyOf(casts);
        signatures = List.copyOf(signatures);
    }

    public static ReferenceContainerPlan empty() {
        return new ReferenceContainerPlan(List.of(), List.of());
    }

    public boolean isEmpty() {
        return casts.isEmpty() && signatures.isEmpty();
    }

    public Set<String> modifiedClasses() {
        var result = new java.util.HashSet<String>();
        casts.forEach(cast -> result.add(cast.method().owner()));
        signatures.forEach(signature -> result.add(signature.position().method().owner()));
        return Set.copyOf(result);
    }

    public record Cast(MethodKey method, int instruction, String expected, String replacement) { }

    public void apply(Map<String, ClassNode> classes, List<Diagnostic> diagnostics) {
        Map<MethodKey, AbstractInsnNode[]> instructions = new HashMap<>();
        for (Cast cast : casts) {
            MethodNode method = find(classes, cast.method());
            AbstractInsnNode[] body = instructions.computeIfAbsent(cast.method(), unused -> method.instructions.toArray());
            if (cast.instruction() < 0 || cast.instruction() >= body.length
                    || !(body[cast.instruction()] instanceof TypeInsnNode checkcast)
                    || checkcast.getOpcode() != Opcodes.CHECKCAST || !checkcast.desc.equals(cast.expected())) {
                diagnostics.add(problem(cast.method(), cast.instruction(), "REFERENCE_CONTAINER_READ_CHANGED",
                        "Expected CHECKCAST " + cast.expected()));
                continue;
            }
            checkcast.desc = cast.replacement();
        }
        Map<MethodKey, List<SignatureRewrite>> byMethod = signatures.stream().collect(
                java.util.stream.Collectors.groupingBy(value -> value.position().method()));
        byMethod.forEach((key, rewrites) -> {
            MethodNode method = find(classes, key);
            try {
                List<SignatureRewrite> methodRewrites = rewrites.stream()
                        .filter(value -> value.position().kind() != love.crysh.mixinta.model.SignaturePosition.Kind.LOCAL_VARIABLE).toList();
                if (!methodRewrites.isEmpty()) {
                    method.signature = GenericContainerSignatures.applyMethodRewrites(method.signature, key, methodRewrites);
                }
                List<SignatureRewrite> locals = rewrites.stream()
                        .filter(value -> value.position().kind() == love.crysh.mixinta.model.SignaturePosition.Kind.LOCAL_VARIABLE).toList();
                if (method.localVariables != null) {
                    for (int index = 0; index < method.localVariables.size(); index++) {
                        int entry = index;
                        List<SignatureRewrite> selected = locals.stream()
                                .filter(value -> value.position().index() == entry).toList();
                        if (selected.isEmpty()) continue;
                        var variable = method.localVariables.get(index);
                        variable.signature = GenericContainerSignatures.applyTypeRewrites(
                                variable.signature, key, index, selected);
                    }
                } else if (!locals.isEmpty()) {
                    diagnostics.add(problem(key, -1, "REFERENCE_CONTAINER_SIGNATURE_MISSING",
                            "Local generic signature table is absent"));
                }
            } catch (RuntimeException invalid) {
                diagnostics.add(problem(key, -1, "REFERENCE_CONTAINER_SIGNATURE_CHANGED", invalid.getMessage()));
            }
        });
    }

    private static MethodNode find(Map<String, ClassNode> classes, MethodKey key) {
        ClassNode owner = classes.get(key.owner());
        if (owner == null) throw new IllegalArgumentException("Missing class " + key.owner());
        return owner.methods.stream().filter(method -> method.name.equals(key.name()) && method.desc.equals(key.descriptor()))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("Missing method " + key));
    }

    private static Diagnostic problem(MethodKey method, int instruction, String code, String message) {
        return new Diagnostic(code, method, instruction, -1, message);
    }
}
