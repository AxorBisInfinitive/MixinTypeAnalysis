package love.crysh.mixinta.analysis.declaration;

import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.model.MethodKey;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 按迁移声明和最终目标绑定解析静态算法规则。 */
public final class AlgorithmRuleReader {
    private static final String RULE = "Llove/crysh/mixinta/anno/TypeRule;";
    private static final String RULE_LIST = "Llove/crysh/mixinta/anno/TypeRule$List;";

    private AlgorithmRuleReader() {
    }

    public static List<AlgorithmRule> read(ParameterRewriteBinding migration, List<ClassNode> mixins,
            ClassHierarchy hierarchy, Map<String, List<String>> effectiveTargets, List<Diagnostic> diagnostics) {
        List<AlgorithmRule> rules = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (ClassNode mixin : mixins) {
            RepresentationRuleReader.assignRuleIds(mixin);
            for (MethodNode helper : mixin.methods) {
                for (AnnotationNode annotation : annotations(helper)) {
                    if (!"ALGORITHM".equals(enumValue(annotation, "value"))) continue;
                    if (ReferenceRuleReader.referenceRule(annotation, helper, hierarchy)) continue;
                    String explicitMigration = (String) ClassFiles.value(annotation, "migration", "");
                    String overwrite = (String) ClassFiles.value(annotation, "overwrite", "");
                    if (!overwrite.isEmpty()) {
                        diagnostics.add(problem("INVALID_ALGORITHM_RULE_BINDING", migration.original(),
                                "ALGORITHM rules must use migration, not overwrite"));
                        continue;
                    }
                    String declaredMigration = explicitMigration;
                    MethodKey localBinding = implicitBinding(mixin, helper);
                    if (declaredMigration.isEmpty() && localBinding != null) {
                        declaredMigration = declarationKey(localBinding);
                    }
                    if (declaredMigration.isEmpty()) {
                        diagnostics.add(problem("ALGORITHM_RULE_BINDING_REQUIRED", migration.original(),
                                new MethodKey(mixin.name, helper.name, helper.desc).toString()));
                        continue;
                    }
                    MethodKey parsedMigration;
                    try {
                        parsedMigration = parseSymbol(declaredMigration);
                    } catch (RuntimeException invalid) {
                        diagnostics.add(problem("INVALID_ALGORITHM_RULE_BINDING", migration.original(), invalid.getMessage()));
                        continue;
                    }
                    if (!parsedMigration.equals(migration.declaration())) continue;
                    String mergedOwner = RepresentationRuleReader.rewriteRuleTarget(mixin, effectiveTargets);
                    if (mergedOwner == null) {
                        diagnostics.add(problem("ALGORITHM_RULE_TARGET_MISMATCH", migration.original(), mixin.name));
                        continue;
                    }
                    if ((helper.access & Opcodes.ACC_STATIC) == 0
                            || (helper.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
                        diagnostics.add(problem("INVALID_ALGORITHM_HELPER", migration.original(),
                                "Helper must be static and implemented: " + helper.name + helper.desc));
                        continue;
                    }
                    String selector = (String) ClassFiles.value(annotation, "method", "");
                    if (selector.isEmpty()) {
                        String opcode = enumValue(annotation, "opcode", "NONE");
                        diagnostics.add(problem(opcode.equals("NONE") ? "ALGORITHM_RULE_SELECTOR_REQUIRED" : "ALGORITHM_OPCODE_NOT_IMPLEMENTED",
                                migration.original(), helper.name + helper.desc + " opcode=" + opcode));
                        continue;
                    }
                    if (!"NONE".equals(enumValue(annotation, "opcode", "NONE"))) {
                        diagnostics.add(problem("AMBIGUOUS_ALGORITHM_SELECTOR", migration.original(), selector));
                        continue;
                    }
                    MethodKey operation;
                    try {
                        operation = parseSymbol(selector);
                    } catch (RuntimeException invalid) {
                        diagnostics.add(problem("INVALID_ALGORITHM_SELECTOR", migration.original(), invalid.getMessage()));
                        continue;
                    }
                    MethodKey resolved;
                    try {
                        resolved = hierarchy.resolve(operation.owner(), operation.name(), operation.descriptor());
                    } catch (IllegalArgumentException missing) {
                        diagnostics.add(problem("MISSING_HIERARCHY", migration.original(), missing.getMessage()));
                        continue;
                    }
                    if (resolved == null) {
                        diagnostics.add(problem("ALGORITHM_OPERATION_NOT_FOUND", migration.original(), operation.toString()));
                        continue;
                    }
                    MethodNode targetOperation = ClassFiles.findMethod(hierarchy.get(resolved.owner()), resolved.name(), resolved.descriptor());
                    if (targetOperation == null || (targetOperation.access & Opcodes.ACC_STATIC) == 0) {
                        diagnostics.add(problem("ALGORITHM_STATIC_OPERATION_REQUIRED", migration.original(), operation.toString()));
                        continue;
                    }
                    String id = (String) ClassFiles.value(annotation, "id", "");
                    if (id.isEmpty() || !ids.add(mixin.name + "." + id)) {
                        diagnostics.add(problem("DUPLICATE_ALGORITHM_RULE", migration.original(), id));
                        continue;
                    }
                    Type[] oldArguments = Type.getArgumentTypes(operation.descriptor());
                    Type[] newArguments = Type.getArgumentTypes(helper.desc);
                    Type oldReturn = Type.getReturnType(operation.descriptor());
                    Type newReturn = Type.getReturnType(helper.desc);
                    if (oldArguments.length != newArguments.length
                            || !supportedChange(oldReturn, newReturn)
                            || !java.util.stream.IntStream.range(0, oldArguments.length)
                                    .allMatch(index -> supportedChange(oldArguments[index], newArguments[index]))) {
                        diagnostics.add(problem("INVALID_ALGORITHM_HELPER_DESCRIPTOR", migration.original(),
                                operation + " -> " + helper.name + helper.desc));
                        continue;
                    }
                    int version = (int) ClassFiles.value(annotation, "version", 1);
                    if (version < 1) {
                        diagnostics.add(problem("INVALID_ALGORITHM_VERSION", migration.original(), id));
                        continue;
                    }
                    rules.add(new AlgorithmRule(id, version, resolved,
                            new MethodKey(mixin.name, helper.name, helper.desc), declaredMigration, mergedOwner));
                }
            }
        }
        return List.copyOf(rules);
    }

    private static boolean supportedChange(Type before, Type after) {
        return before.equals(after) || before.equals(Type.LONG_TYPE) && after.getSort() == Type.OBJECT
                || love.crysh.mixinta.bytecode.PrimitiveConversions.isNumeric(before)
                && love.crysh.mixinta.bytecode.PrimitiveConversions.isNumeric(after);
    }

    /** 多声明时按 helper 签名中的表示选择唯一声明，中间表示无法唯一归属时须显式绑定。 */
    static MethodKey implicitBinding(ClassNode mixin, MethodNode helper) {
        List<MethodNode> candidates = mixin.methods.stream().filter(method ->
                ClassFiles.annotation(method.visibleAnnotations, MixinAnnotations.TYPED_REWRITE_PARAMETER) != null).toList();
        if (candidates.size() != 1) {
            Set<Type> helperTypes = new HashSet<>(List.of(Type.getArgumentTypes(helper.desc)));
            helperTypes.add(Type.getReturnType(helper.desc));
            candidates = candidates.stream().filter(method -> {
                List<Type> types = new ArrayList<>(List.of(Type.getArgumentTypes(method.desc)));
                types.add(Type.getReturnType(method.desc));
                return types.stream().anyMatch(type -> type.getSort() == Type.OBJECT && helperTypes.contains(type));
            }).toList();
        }
        if (candidates.size() != 1) return null;
        MethodNode declaration = candidates.getFirst();
        return new MethodKey(mixin.name, declaration.name, declaration.desc);
    }

    private static List<AnnotationNode> annotations(MethodNode method) {
        List<AnnotationNode> result = new ArrayList<>();
        AnnotationNode single = ClassFiles.annotation(method.visibleAnnotations, RULE);
        if (single != null) result.add(single);
        AnnotationNode repeated = ClassFiles.annotation(method.visibleAnnotations, RULE_LIST);
        if (repeated != null && ClassFiles.value(repeated, "value", List.of()) instanceof List<?> values) {
            values.forEach(value -> result.add((AnnotationNode) value));
        }
        return result;
    }

    private static String declarationKey(MethodKey method) {
        return method.owner().replace('/', '.') + "." + method.name() + method.descriptor();
    }

    private static MethodKey parseSymbol(String text) {
        int descriptorStart = text.indexOf('(');
        int separator = descriptorStart < 0 ? -1 : text.lastIndexOf('.', descriptorStart);
        if (separator <= 0 || separator == descriptorStart - 1) {
            throw new IllegalArgumentException("Expected owner.name(descriptor): " + text);
        }
        String descriptor = text.substring(descriptorStart);
        Type.getArgumentTypes(descriptor);
        Type.getReturnType(descriptor);
        return new MethodKey(text.substring(0, separator).replace('.', '/'),
                text.substring(separator + 1, descriptorStart), descriptor);
    }

    private static String enumValue(AnnotationNode annotation, String name) {
        return enumValue(annotation, name, "");
    }

    private static String enumValue(AnnotationNode annotation, String name, String fallback) {
        Object value = ClassFiles.value(annotation, name, null);
        return value instanceof String[] pair ? pair[1] : fallback;
    }

    private static Diagnostic problem(String code, MethodKey method, String message) {
        return new Diagnostic(code, method, -1, -1, message);
    }
}
