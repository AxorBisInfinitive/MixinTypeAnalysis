package love.crysh.mixinta.analysis.declaration;

import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.bytecode.MethodReferences;
import love.crysh.mixinta.model.MethodKey;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 源码身份在 Mixin 元数据中保留，临时名只承担成员搬运。 */
public record OverwriteDeclaration(MethodKey source, String temporaryName) {
    public static final String PREFIX = "mixinta$overwrite$";

    public static List<OverwriteDeclaration> read(ClassNode mixin) {
        return mixin.methods.stream()
                .filter(method -> ClassFiles.annotation(method.visibleAnnotations, MixinAnnotations.TYPED_OVERWRITE) != null)
                .map(method -> new OverwriteDeclaration(new MethodKey(mixin.name, method.name, method.desc),
                        temporaryName(new MethodKey(mixin.name, method.name, method.desc)))).toList();
    }

    private static String temporaryName(MethodKey source) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(source.toString().getBytes(StandardCharsets.UTF_8));
            return PREFIX + HexFormat.of().formatHex(digest, 0, 16);
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    public MethodKey temporary() {
        return new MethodKey(source.owner(), temporaryName, source.descriptor());
    }

    public static void project(ClassNode mixin, List<OverwriteDeclaration> declarations) {
        Map<MethodKey, MethodKey> names = new LinkedHashMap<>();
        for (OverwriteDeclaration declaration : declarations) {
            MethodKey source = declaration.source();
            MethodNode original = ClassFiles.findMethod(mixin, source.name(), source.descriptor());
            MethodNode staged = ClassFiles.findMethod(mixin, declaration.temporaryName(), source.descriptor());
            if (original != null && staged != null) throw new IllegalStateException("TEMPORARY_NAME_COLLISION " + source);
            if (original == null && staged == null) throw new IllegalStateException("DECLARATION_PROJECTION_CHANGED " + source);
            if (original != null) original.name = declaration.temporaryName();
            names.put(source, declaration.temporary());
        }
        for (MethodNode method : mixin.methods) MethodReferences.remap(method, names);
    }
}
