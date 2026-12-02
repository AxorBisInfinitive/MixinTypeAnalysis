package love.crysh.mixinta.analysis.declaration;

import love.crysh.mixinta.model.MethodKey;

/** 记录 Mixin 占位签名与需要保留并迁移的方法体之间的绑定。 */
public record ParameterRewriteBinding(MethodKey declaration, MethodKey original, MethodKey implementation,
        int access, boolean remap, java.util.List<AlgorithmRule> rules,
        java.util.List<RepresentationRule> representationRules) {
    public ParameterRewriteBinding {
        rules = java.util.List.copyOf(rules);
        representationRules = java.util.List.copyOf(representationRules);
    }
}
