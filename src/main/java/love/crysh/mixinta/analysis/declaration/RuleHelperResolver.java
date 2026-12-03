package love.crysh.mixinta.analysis.declaration;

import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.model.MethodKey;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 使用声明、规则版本与最终承载类定位 Mixin 合并后的 helper。 */
public final class RuleHelperResolver {
    private RuleHelperResolver() { }

    public static MethodKey resolve(String id, int version, MethodKey declaration, String mergedOwner,
            Map<String, ClassNode> classes) {
        ClassNode owner = classes.get(mergedOwner == null ? declaration.owner() : mergedOwner);
        if (owner == null) return null;
        List<MethodNode> matches = owner.methods.stream().filter(method -> {
            if (!method.desc.equals(declaration.descriptor())) return false;
            if (mergedOwner == null) return method.name.equals(declaration.name());
            AnnotationNode merged = ClassFiles.annotation(method.visibleAnnotations, MixinAnnotations.MERGED);
            if (merged == null) merged = ClassFiles.annotation(method.invisibleAnnotations, MixinAnnotations.MERGED);
            if (merged != null) {
                if (!declaration.owner().equals(((String) ClassFiles.value(merged, "mixin", "")).replace('.', '/'))) return false;
            } else if (!method.name.equals(declaration.name())) return false;
            List<AnnotationNode> rules = new ArrayList<>();
            AnnotationNode single = ClassFiles.annotation(method.visibleAnnotations, "Llove/crysh/mixinta/anno/TypeRule;");
            if (single != null) rules.add(single);
            AnnotationNode repeated = ClassFiles.annotation(method.visibleAnnotations, "Llove/crysh/mixinta/anno/TypeRule$List;");
            if (repeated != null && ClassFiles.value(repeated, "value", List.of()) instanceof List<?> values) {
                values.forEach(value -> rules.add((AnnotationNode) value));
            }
            return rules.stream().anyMatch(rule -> id.equals(ClassFiles.value(rule, "id", ""))
                    && version == (int) ClassFiles.value(rule, "version", 1));
        }).toList();
        if (matches.size() != 1 || (matches.getFirst().access & Opcodes.ACC_STATIC) == 0
                || (matches.getFirst().access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                || matches.getFirst().instructions.size() == 0) return null;
        return new MethodKey(owner.name, matches.getFirst().name, matches.getFirst().desc);
    }
}
