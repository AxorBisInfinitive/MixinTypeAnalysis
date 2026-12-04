package love.crysh.mixinta.analysis.declaration;

import love.crysh.mixinta.anno.TypeRule;
import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.bytecode.PrimitiveConversions;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.model.MethodKey;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static love.crysh.mixinta.analysis.declaration.RepresentationRuleReader.*;

/** 规则按声明根归属，不按该根描述符中是否出现中间类型筛选。 */
public final class ReferenceRuleReader {
    private ReferenceRuleReader() { }

    public record Rule(String id, int version, TypeRule.Kind kind, MethodKey operation, MethodKey caller,
            TypeRule.Binding binding, int parameter, MethodKey helper, String host) {
        public Rule resolve(Map<String, ClassNode> classes) {
            MethodKey merged = RuleHelperResolver.resolve(id, version, helper, host, classes);
            return merged == null ? null : new Rule(id, version, kind, operation, caller, binding, parameter, merged, null);
        }
    }

    static boolean referenceRule(AnnotationNode annotation, MethodNode helper, ClassHierarchy hierarchy) {
        String kind = enumValue(annotation, "value", "");
        if (kind.equals("ADAPT")) return true;
        if (!kind.equals("SOURCE") && !kind.equals("ALGORITHM")) return false;
        try {
            MethodKey key = symbol((String) ClassFiles.value(annotation, "method", ""));
            if (kind.equals("SOURCE")) return Type.getReturnType(key.descriptor()).getSort() == Type.OBJECT;
            MethodKey resolved = hierarchy.resolve(key.owner(), key.name(), key.descriptor());
            return resolved != null && (!isStatic(hierarchy, resolved)
                    || RepresentationMigration.objectChange(key.descriptor(), helper.desc));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    public static List<Rule> read(MethodKey original, MethodKey declaration, boolean rewrite,
            Map<String, ClassNode> mixins, Map<String, List<String>> effectiveTargets, ClassHierarchy hierarchy,
            boolean referenceMigration, List<Diagnostic> diagnostics) {
        List<Rule> rules = new ArrayList<>();
        var ids = new HashSet<String>();
        for (ClassNode mixin : mixins.values()) {
            var local = mixin.methods.stream().filter(method ->
                    ClassFiles.annotation(method.visibleAnnotations, MixinAnnotations.TYPED_OVERWRITE) != null
                            || ClassFiles.annotation(method.visibleAnnotations, MixinAnnotations.TYPED_REWRITE_PARAMETER) != null).toList();
            assignRuleIds(mixin);
            for (MethodNode helper : mixin.methods) {
                for (AnnotationNode annotation : ruleAnnotations(helper)) {
                    if (!referenceRule(annotation, helper, hierarchy)) continue;
                    String bindingText = (String) ClassFiles.value(annotation, rewrite ? "migration" : "overwrite", "");
                    String other = (String) ClassFiles.value(annotation, rewrite ? "overwrite" : "migration", "");
                    if (!other.isEmpty()) continue;
                    try {
                        if (!bindingText.isEmpty()) {
                            if (!symbol(bindingText).equals(declaration)) continue;
                        } else {
                            if (!mixin.name.equals(declaration.owner())) continue;
                            if (local.size() != 1) {
                                if (referenceMigration) throw new IllegalArgumentException("Reference rule requires an explicit root");
                                continue;
                            }
                            if (!declaration.name().equals(local.getFirst().name) || !declaration.descriptor().equals(local.getFirst().desc)) continue;
                        }
                        String host = rewriteRuleTarget(mixin, effectiveTargets);
                        if (!referenceMigration || host == null) throw new IllegalArgumentException("Reference rule requires a reference migration and one effective helper host");
                        if ((helper.access & Opcodes.ACC_STATIC) == 0
                                || (helper.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
                            throw new IllegalArgumentException("Reference rule helper must be static and implemented");
                        }
                        var kind = TypeRule.Kind.valueOf(enumValue(annotation, "value", ""));
                        var binding = TypeRule.Binding.valueOf(enumValue(annotation, "binding", "RECEIVER"));
                        int parameter = (int) ClassFiles.value(annotation, "parameter", 0);
                        String id = (String) ClassFiles.value(annotation, "id", "");
                        int version = (int) ClassFiles.value(annotation, "version", 1);
                        if (version < 1 || !ids.add(id)) throw new IllegalArgumentException("Invalid or duplicate rule id=" + id);
                        MethodKey operation = symbol((String) ClassFiles.value(annotation, "method", ""));
                        String callerText = (String) ClassFiles.value(annotation, "caller", "");
                        MethodKey caller = callerText.isEmpty() ? null : symbol(callerText);
                        if (kind != TypeRule.Kind.ADAPT && caller != null) throw new IllegalArgumentException("caller requires ADAPT");
                        MethodKey resolved = hierarchy.resolve(operation.owner(), operation.name(), operation.descriptor());
                        if (resolved == null) throw new IllegalArgumentException("Missing operation " + operation);
                        boolean instance = !isStatic(hierarchy, resolved);
                        Type[] inputs = Type.getArgumentTypes(helper.desc);
                        Type[] operands = Type.getArgumentTypes(operation.descriptor());
                        Type output = Type.getReturnType(helper.desc);
                        if (kind == TypeRule.Kind.ALGORITHM) {
                            int offset = instance ? 1 : 0;
                            if (!instance && !rewrite || operation.name().startsWith("<") || inputs.length != operands.length + offset
                                    || instance && inputs[0].getSort() != Type.OBJECT || !compatible(Type.getReturnType(operation.descriptor()), output)
                                    || !"NONE".equals(enumValue(annotation, "opcode", "NONE"))) {
                                throw new IllegalArgumentException("Invalid reference ALGORITHM helper descriptor or root");
                            }
                            for (int i = 0; i < operands.length; i++) if (!compatible(operands[i], inputs[i + offset])) {
                                throw new IllegalArgumentException("Invalid reference ALGORITHM argument " + i);
                            }
                        } else {
                            if (inputs.length != 1 || output.getSort() != Type.OBJECT
                                    || binding == TypeRule.Binding.RECEIVER && !instance
                                    || binding == TypeRule.Binding.ARGUMENT && (parameter < 0 || parameter >= operands.length)
                                    || binding == TypeRule.Binding.RETURN && kind != TypeRule.Kind.ADAPT) {
                                throw new IllegalArgumentException("Invalid " + kind + " helper or binding");
                            }
                            if (kind == TypeRule.Kind.ADAPT && inputs[0].getSort() != Type.OBJECT) {
                                throw new IllegalArgumentException("ADAPT input must be an object reference");
                            }
                        }
                        rules.add(new Rule(id, version, kind, resolved, caller, binding, parameter,
                                new MethodKey(mixin.name, helper.name, helper.desc), host));
                    } catch (IllegalArgumentException invalid) {
                        diagnostics.add(new Diagnostic("INVALID_REFERENCE_RULE", original, -1, -1,
                                helper.name + helper.desc + ": " + invalid.getMessage()));
                    }
                }
            }
        }
        return rules.stream().sorted(Comparator.comparing(Rule::id)).toList();
    }

    private static boolean compatible(Type before, Type after) {
        return before.equals(after) || RepresentationMigration.objectChange(before, after)
                || PrimitiveConversions.isNumeric(before) && PrimitiveConversions.isNumeric(after);
    }

    private static boolean isStatic(ClassHierarchy hierarchy, MethodKey key) {
        return (ClassFiles.findMethod(hierarchy.get(key.owner()), key.name(), key.descriptor()).access & Opcodes.ACC_STATIC) != 0;
    }
}
