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
import java.util.function.BiFunction;

/** Resolves parameter-rewrite declarations before Mixin merges their signature placeholders. */
public final class ParameterRewriteReader {
    private ParameterRewriteReader() {
    }

    public static List<ParameterRewriteBinding> read(ClassNode mixin, List<String> targetNames,
            Map<String, ClassNode> targets, ClassHierarchy hierarchy,
            BiFunction<MethodKey, MethodKey, MethodKey> mappings, List<Diagnostic> diagnostics) {
        List<ParameterRewriteBinding> bindings = new ArrayList<>();
        Set<MethodKey> claimed = new HashSet<>();
        for (MethodNode declaration : mixin.methods) {
            AnnotationNode annotation = ClassFiles.annotation(declaration.visibleAnnotations,
                    MixinAnnotations.TYPED_REWRITE_PARAMETER);
            if (annotation == null) continue;
            MethodKey source = new MethodKey(mixin.name, declaration.name, declaration.desc);
            if (targetNames.size() != 1) {
                diagnostics.add(problem("PARAMETER_REWRITE_REQUIRES_ONE_TARGET", source,
                        "TypedRewriteParameter requires exactly one effective target"));
                continue;
            }
            if ((declaration.access & Opcodes.ACC_ABSTRACT) != 0 || declaration.instructions.size() == 0) {
                diagnostics.add(problem("MISSING_IMPLEMENTATION", source, "Signature placeholder must have a method body"));
                continue;
            }
            String selector = (String) ClassFiles.value(annotation, "method", "");
            int descriptorStart = selector.indexOf('(');
            if (descriptorStart <= 0 || !validDescriptor(selector.substring(descriptorStart))) {
                diagnostics.add(problem("INVALID_SELECTOR", source, selector));
                continue;
            }
            String originalName = selector.substring(0, descriptorStart);
            String originalDescriptor = selector.substring(descriptorStart);
            String targetName = targetNames.getFirst();
            boolean remap = (boolean) ClassFiles.value(annotation, "remap", true);
            boolean recursion = (boolean) ClassFiles.value(annotation, "recursion", false);
            MethodKey mapped = remap
                    ? mappings.apply(source, new MethodKey(targetName, originalName, originalDescriptor))
                    : new MethodKey(targetName, originalName, originalDescriptor);
            if (!targetName.equals(mapped.owner())) {
                diagnostics.add(problem("INVALID_TARGET_MAPPING", source, mapped.toString()));
                continue;
            }
            ClassNode target = targets.get(targetName);
            MethodNode original = target == null ? null
                    : ClassFiles.findMethod(target, mapped.name(), mapped.descriptor());
            if (original == null) {
                diagnostics.add(problem("TARGET_NOT_FOUND", source, mapped.toString()));
                continue;
            }
            if (!declaration.name.equals(original.name)) {
                diagnostics.add(problem("PARAMETER_REWRITE_NAME_MISMATCH", source,
                        "Declaration must retain target method name " + original.name));
                continue;
            }
            if ((declaration.access & Opcodes.ACC_STATIC) != (original.access & Opcodes.ACC_STATIC)) {
                diagnostics.add(problem("STATIC_MISMATCH", source, original.name));
                continue;
            }
            Type[] oldParameters = Type.getArgumentTypes(original.desc);
            Type[] newParameters = Type.getArgumentTypes(declaration.desc);
            if (oldParameters.length != newParameters.length) {
                diagnostics.add(problem("PARAMETER_COUNT_MISMATCH", source, original.desc + " -> " + declaration.desc));
                continue;
            }
            boolean changed = false;
            for (int parameter = 0; parameter < oldParameters.length; parameter++) {
                if (oldParameters[parameter].equals(newParameters[parameter])) continue;
                changed = true;
                boolean numericMigration = love.crysh.mixinta.bytecode.PrimitiveConversions.isNumeric(oldParameters[parameter])
                        && love.crysh.mixinta.bytecode.PrimitiveConversions.isNumeric(newParameters[parameter]);
                boolean referenceMigration = oldParameters[parameter].equals(Type.LONG_TYPE)
                        && newParameters[parameter].getSort() == Type.OBJECT
                        || RepresentationMigration.objectChange(oldParameters[parameter], newParameters[parameter]);
                if (!numericMigration && !referenceMigration) {
                    diagnostics.add(new Diagnostic("PARAMETER_TYPE_NOT_IMPLEMENTED", source, -1, parameter,
                            oldParameters[parameter] + " -> " + newParameters[parameter]));
                }
            }
            Type oldReturn = Type.getReturnType(original.desc);
            Type newReturn = Type.getReturnType(declaration.desc);
            boolean returnChanged = !oldReturn.equals(newReturn);
            boolean numericReturn = love.crysh.mixinta.bytecode.PrimitiveConversions.isNumeric(oldReturn)
                    && love.crysh.mixinta.bytecode.PrimitiveConversions.isNumeric(newReturn);
            boolean referenceReturn = oldReturn.equals(Type.LONG_TYPE) && newReturn.getSort() == Type.OBJECT
                    || RepresentationMigration.objectChange(oldReturn, newReturn);
            if (returnChanged && !numericReturn && !referenceReturn) {
                diagnostics.add(problem("RETURN_TYPE_NOT_IMPLEMENTED", source, oldReturn + " -> " + newReturn));
            }
            if (!changed && !returnChanged) diagnostics.add(problem("EMPTY_PARAMETER_REWRITE", source, original.desc));
            if (!claimed.add(mapped)) diagnostics.add(problem("DUPLICATE_TARGET", source, mapped.toString()));
            if (ClassFiles.findMethod(target, declaration.name, declaration.desc) != null) {
                diagnostics.add(problem("SIGNATURE_COLLISION", source,
                        target.name + "." + declaration.name + declaration.desc));
            }
            validateDispatch(target, original, source, hierarchy, diagnostics);
            if (changed || returnChanged) {
                bindings.add(new ParameterRewriteBinding(source, mapped,
                        new MethodKey(target.name, declaration.name, declaration.desc), original.access, remap,
                        List.of(), List.of(), recursion, List.of()));
            }
        }
        return List.copyOf(bindings);
    }

    private static boolean validDescriptor(String descriptor) {
        try {
            Type.getArgumentTypes(descriptor);
            Type.getReturnType(descriptor);
            return true;
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static void validateDispatch(ClassNode target, MethodNode original, MethodKey source,
            ClassHierarchy hierarchy, List<Diagnostic> diagnostics) {
        boolean fixed = (original.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL)) != 0
                || (target.access & Opcodes.ACC_FINAL) != 0;
        if (!fixed || (target.access & Opcodes.ACC_INTERFACE) != 0) {
            diagnostics.add(problem("VIRTUAL_DISPATCH_NOT_IMPLEMENTED", source, original.name));
        }
        try {
            if ((original.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0
                    && hierarchy.hasInheritedMethod(target, original.name, original.desc)) {
                diagnostics.add(problem("OVERRIDE_CHAIN_NOT_IMPLEMENTED", source, original.name));
            }
        } catch (IllegalArgumentException failure) {
            diagnostics.add(problem("MISSING_HIERARCHY", source, failure.getMessage()));
        }
    }

    private static Diagnostic problem(String code, MethodKey method, String message) {
        return new Diagnostic(code, method, -1, -1, message);
    }
}
