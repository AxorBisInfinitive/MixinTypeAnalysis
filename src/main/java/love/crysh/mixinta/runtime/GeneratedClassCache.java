package love.crysh.mixinta.runtime;

import love.crysh.mixinta.bytecode.ClassFiles;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * 节点结果与标准 writeClass 后字节分开保存，返回值由调用方独占。
 * 调用方在同一 monitor 下访问，使来源核对和缓存更新处于同一临界区。
 */
final class GeneratedClassCache {
    private record Entry(GeneratedClassSources.Source source, Object transformer, Object environment, byte[] node, byte[] transfer) { }
    private final Map<String, Entry> entries = new HashMap<>();
    private final Set<String> generating = new java.util.HashSet<>();

    boolean contains(String name) { return entries.containsKey(name); }

    byte[] transfer(GeneratedClassSources.Source source, Object transformer, Object environment) {
        Entry entry = verified(source, transformer, environment);
        return entry == null || entry.transfer() == null ? null : entry.transfer().clone();
    }

    boolean begin(GeneratedClassSources.Source source, Object transformer, Object environment, ClassNode destination) {
        Entry entry = verified(source, transformer, environment);
        if (entry != null) {
            copyTo(entry.node(), destination);
            return true;
        }
        if (!generating.add(source.name())) throw new IllegalStateException("REENTRANT_GENERATION " + source.name());
        return false;
    }

    void complete(GeneratedClassSources.Source source, Object transformer, Object environment, ClassNode node) {
        if (!source.name().equals(node.name)) throw new IllegalStateException("GENERATED_NAME_CHANGED " + source.name() + " actual=" + node.name);
        if (!generating.remove(source.name())) throw new IllegalStateException("UNEXPECTED_GENERATION_RESULT " + source.name());
        entries.put(source.name(), new Entry(source, transformer, environment, ClassFiles.write(node), null));
    }

    void transferred(GeneratedClassSources.Source source, Object transformer, Object environment, byte[] bytes) {
        Entry entry = verified(source, transformer, environment);
        if (entry == null) throw new IllegalStateException("MISSING_GENERATION_RESULT " + source.name());
        entries.put(source.name(), new Entry(source, transformer, environment, entry.node(), bytes.clone()));
    }

    void discard(Set<String> published) { published.forEach(entries::remove); }

    void missing(String name) { generating.remove(name); }

    private Entry verified(GeneratedClassSources.Source source, Object transformer, Object environment) {
        Entry entry = entries.get(source.name());
        if (entry != null && (entry.source().identity() != source.identity() || !entry.source().equals(source)
                || entry.transformer() != transformer || entry.environment() != environment)) {
            throw new IllegalStateException("GENERATED_SOURCE_CHANGED " + source.name() + " cached generation premise");
        }
        return entry;
    }

    static void copyTo(byte[] bytes, ClassNode destination) {
        if (!destination.methods.isEmpty() || !destination.fields.isEmpty()) {
            throw new IllegalStateException("NONEMPTY_GENERATION_DESTINATION " + destination.name);
        }
        new ClassReader(bytes).accept(destination, 0);
    }
}
