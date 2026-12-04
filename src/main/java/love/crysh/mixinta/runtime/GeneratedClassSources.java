package love.crysh.mixinta.runtime;

import love.crysh.mixinta.bytecode.ClassByteSource;
import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.bytecode.BytecodeVerifier;
import love.crysh.mixinta.bytecode.InputSymbols;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.diagnostic.TypedOverwriteException;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;
import org.spongepowered.asm.service.ISyntheticClassInfo;

import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.Map;

/** 生成来源取自成功登记的 registry，字节码通过正常生成入口物化一次。 */
final class GeneratedClassSources {
    record Source(Object identity, String name, String generator, String mixin, String target, String original, String nestHost) { }

    static boolean ownsGenerator(IMixinTransformer transformer, Object generator) throws ReflectiveOperationException {
        return field(transformer, "generator") == generator;
    }

    static Map<String, Source> snapshot(IMixinTransformer transformer) throws ReflectiveOperationException {
        Object registry = field(transformer, "syntheticClassRegistry");
        Map<?, ?> classes = (Map<?, ?>) field(registry, "classes");
        Map<String, Source> result = new LinkedHashMap<>();
        for (var entry : Map.copyOf(classes).entrySet()) {
            ISyntheticClassInfo info = (ISyntheticClassInfo) entry.getValue();
            String mixin = info.getMixin() == null ? "" : info.getMixin().getClassName().replace('.', '/');
            String target = "";
            String original = info.getName();
            String nestHost = "";
            if (info.getClass().getName().endsWith("InnerClassGenerator$InnerClassInfo")) {
                var getTarget = info.getClass().getDeclaredMethod("getTargetName");
                var getOriginal = info.getClass().getDeclaredMethod("getOriginalName");
                var getNestHost = info.getClass().getDeclaredMethod("getNestHostName");
                getTarget.setAccessible(true);
                getOriginal.setAccessible(true);
                getNestHost.setAccessible(true);
                target = (String) getTarget.invoke(info);
                original = (String) getOriginal.invoke(info);
                nestHost = (String) getNestHost.invoke(info);
            }
            result.put(info.getName(), new Source(info, info.getName(), info.getClass().getName(), mixin, target, original, nestHost));
        }
        if (result.size() != classes.size() || result.entrySet().stream().anyMatch(entry -> classes.get(entry.getKey()) != entry.getValue().identity())) {
            throw new IllegalStateException("GENERATED_SOURCES_CHANGED during registry capture");
        }
        return Map.copyOf(result);
    }

    static void verify(Map<String, Source> frozen, Map<String, Source> current, boolean sealed) {
        if (sealed && !frozen.keySet().equals(current.keySet())) {
            throw new IllegalStateException("GENERATED_SOURCES_CHANGED registry membership");
        }
        for (var entry : frozen.entrySet()) {
            Source actual = current.get(entry.getKey());
            if (actual == null || entry.getValue().identity() != actual.identity() || !entry.getValue().equals(actual)) {
                throw new IllegalStateException("GENERATED_SOURCE_CHANGED " + entry.getKey());
            }
        }
    }

    static Map<String, Map<String, String>> rewriteTypes(Map<String, Source> sources, Map<String, byte[]> inputs) {
        Map<String, Map<String, String>> result = new LinkedHashMap<>();
        for (Source source : sources.values()) {
            if (source.target().isEmpty() || !inputs.containsKey(source.name())) continue;
            var types = result.computeIfAbsent(source.target().replace('.', '/'), unused -> new LinkedHashMap<>());
            String original = source.original().replace('.', '/');
            String previous = types.putIfAbsent(original, source.name());
            if (previous != null && !previous.equals(source.name())) {
                throw new IllegalStateException("AMBIGUOUS_GENERATED_TYPE " + source.target() + " " + original);
            }
        }
        return result;
    }

    static byte[] normalize(RuntimeSnapshot snapshot, String name, byte[] bytes, IMixinTransformer transformer,
            ClassByteSource dependencies) {
        if (snapshot.identities().isEmpty()) return bytes;
        try {
            if (!snapshot(transformer).containsKey(name)) return bytes;
            var node = ClassFiles.read(bytes);
            if (node.nestHostClass != null) {
                byte[] host = dependencies.read(node.nestHostClass);
                var members = host == null ? null : ClassFiles.read(host).nestMembers;
                if (members == null || !members.contains(name)) {
                    throw new IllegalStateException("GENERATED_NEST_HOST_NOT_PREPARED " + node.nestHostClass + " -> " + name);
                }
            }
            Map<String, org.objectweb.asm.tree.ClassNode> physical = new LinkedHashMap<>();
            for (String owner : snapshot.identities().keySet().stream().map(love.crysh.mixinta.model.MethodKey::owner).distinct().toList()) {
                physical.put(owner, ClassFiles.read(java.util.Objects.requireNonNull(snapshot.afterMixin(owner), owner)));
            }
            physical.put(name, node);
            var input = InputSymbols.freezeReplacements(Map.of(name, node), java.util.Set.of(), snapshot.identities(), new ClassHierarchy(physical, dependencies));
            var hierarchy = new ClassHierarchy(Map.of(name, node), dependencies);
            java.util.List<Diagnostic> diagnostics = new java.util.ArrayList<>();
            boolean changed = !input.normalizeReferences(snapshot.identities(), hierarchy, diagnostics).isEmpty();
            InputSymbols.validateTemporaryReferences(Map.of(name, node), snapshot.identities().keySet(), hierarchy, diagnostics);
            InputSymbols.validateOutputForms(Map.of(name, node), java.util.Set.copyOf(snapshot.identities().values()), hierarchy, diagnostics);
            TypedOverwriteException.throwIfErrors(diagnostics);
            byte[] output = bytes;
            if (changed) {
                var writer = hierarchy.writer();
                node.accept(writer);
                output = writer.toByteArray();
            }
            for (String problem : BytecodeVerifier.verify(output, hierarchy)) diagnostics.add(
                    new Diagnostic("OUTPUT_VERIFICATION_FAILED", null, -1, -1, name + " " + problem));
            TypedOverwriteException.throwIfErrors(diagnostics);
            return output;
        } catch (ReflectiveOperationException | java.io.IOException | RuntimeException failure) {
            throw new IllegalStateException("GENERATED_NORMALIZATION_FAILED " + name, failure);
        }
    }

    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        Field field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }
}
