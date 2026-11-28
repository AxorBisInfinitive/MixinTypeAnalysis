package love.crysh.mixinta.analysis.declaration;

import love.crysh.mixinta.model.MethodKey;
import org.objectweb.asm.Opcodes;

/** 保存有效目标的身份和声明访问基线，preparedAccess 用于识别准备阶段的临时标志。 */
public record OverwriteBinding(OverwriteDeclaration declaration, MethodKey original, MethodKey staged,
        MethodKey replacement, int access, int preparedAccess) {
    /** 从 Mixin 后实现恢复临时适配，并保留声明与目标要求的 final 约束。 */
    public int installationAccess(int mergedAccess) {
        int adaptations = preparedAccess ^ access;
        return (mergedAccess & ~adaptations) | (access & adaptations) | (access & Opcodes.ACC_FINAL);
    }

    public boolean migrates() {
        return !original.descriptor().equals(replacement.descriptor());
    }
}
