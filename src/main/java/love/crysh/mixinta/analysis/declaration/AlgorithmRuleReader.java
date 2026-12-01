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
import java.util.Set;

/** Resolves static invocation rules attached to typed helper methods. */
public final class AlgorithmRuleReader {
    private static final String RULE = "Llove/crysh/mixinta/anno/TypeRule;";
    private static final String RULE_LIST = "Llove/crysh/mixinta/anno/TypeRule$List;";

    private AlgorithmRuleReader() {
    }

    public static List<AlgorithmRule> read(ParameterRewriteBinding migration, List<ClassNode> mixins,
            ClassHierarchy hierarchy, List<Diagnostic> diagnostics) {
        List<AlgorithmRule> rules = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (ClassNode mixin : mixins) {
            boolean hasLocalRewrite = mixin.methods.stream().filter(method ->
                    ClassFiles.annotation(method.visibleAnnotations, MixinAnnotations.TYPED_REWRITE_PARAMETER) != null).count() == 1;
            RepresentationRuleReader.assignRuleIds(mixin);
            for (MethodNode helper : mixin.methods) {
                for (AnnotationNode annotation : annotations(helper)) {
                    if (!"ALGORITHM".equals(enumValue(annotation, "value"))) continue;
                    String explicitMigration = (String) ClassFiles.value(annotation, "migration", "");
                    String overwrite = (String) ClassFiles.value(annotation, "overwrite", "");
                    if (!overwrite.isEmpty()) {
                        diagnostics.add(problem("INVALID_ALGORITHM_RULE_BINDING", migration.original(),
                                "ALGORITHM rules must use migration, not overwrite"));
                        continue;
                    }
                    String declaredMigration = explicitMigration;
                    if (declaredMigration.isEmpty() && mixin.name.equals(migration.declaration().owner()) && hasLocalRewrite) {
                        declaredMigration = declarationKey(migration.declaration());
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
                    if (!targets(mixin, migration.original().owner())) {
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
                    MethodKey resolved = hierarchy.resolve(operation.owner(), operation.name(), operation.descriptor());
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
                    if (id.isEmpty() || !ids.add(id)) {
                        diagnostics.add(problem("DUPLICATE_ALGORITHM_RULE", migration.original(), id));
                        continue;
                    }
                    Type[] oldArguments = Type.getArgumentTypes(operation.descriptor());
                    Type[] newArguments = Type.getArgumentTypes(helper.desc);
                    if (oldArguments.length != newArguments.length
                            || !Type.getReturnType(operation.descriptor()).equals(Type.getReturnType(helper.desc))) {
                        diagnostics.add(problem("INVALID_ALGORITHM_HELPER_DESCRIPTOR", migration.original(),
                                operation + " -> " + helper.name + helper.desc));
                        continue;
                    }
                    rules.add(new AlgorithmRule(id, operation,
                            new MethodKey(mixin.name, helper.name, helper.desc), declaredMigration));
                }
            }
        }
        return List.copyOf(rules);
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

    private static boolean targets(ClassNode mixin, String target) {
        AnnotationNode annotation = ClassFiles.annotation(mixin.invisibleAnnotations, MixinAnnotations.MIXIN);
        if (annotation == null) annotation = ClassFiles.annotation(mixin.visibleAnnotations, MixinAnnotations.MIXIN);
        if (annotation == null) return false;
        List<?> values = (List<?>) ClassFiles.value(annotation, "value", List.of());
        List<?> names = (List<?>) ClassFiles.value(annotation, "targets", List.of());
        return values.stream().anyMatch(value -> ((Type) value).getInternalName().equals(target))
                || names.stream().anyMatch(value -> value.toString().replace('.', '/').equals(target));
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
