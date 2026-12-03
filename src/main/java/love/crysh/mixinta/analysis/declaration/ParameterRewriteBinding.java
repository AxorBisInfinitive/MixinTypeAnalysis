package love.crysh.mixinta.analysis.declaration;

import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.model.InstructionLocation;
import love.crysh.mixinta.model.PropagationEdge;
import love.crysh.mixinta.analysis.container.ContainerContract;

import java.util.List;
import java.util.Map;

/** 记录 Mixin 占位签名与需要保留并迁移的方法体之间的绑定。 */
public record ParameterRewriteBinding(MethodKey declaration, MethodKey original, MethodKey implementation,
        int access, boolean remap, java.util.List<AlgorithmRule> rules,
        java.util.List<RepresentationRule> representationRules, boolean recursion, List<RecursiveOrigin> recursiveOrigins,
        List<ContainerContract> containers, Map<MethodKey, List<PropagationEdge>> recursiveEvidence) {
    /** 保存递归根和冻结输入中的调用路径，合成方法沿用根声明的来源身份。 */
    public record RecursiveOrigin(MethodKey root, List<InstructionLocation> path) {
        public RecursiveOrigin {
            path = List.copyOf(path);
        }
    }

    public ParameterRewriteBinding(MethodKey declaration, MethodKey original, MethodKey implementation,
            int access, boolean remap, List<AlgorithmRule> rules, List<RepresentationRule> representationRules,
            boolean recursion, List<RecursiveOrigin> recursiveOrigins, List<ContainerContract> containers) {
        this(declaration, original, implementation, access, remap, rules, representationRules, recursion, recursiveOrigins, containers, Map.of());
    }

    public ParameterRewriteBinding(MethodKey declaration, MethodKey original, MethodKey implementation,
            int access, boolean remap, List<AlgorithmRule> rules, List<RepresentationRule> representationRules) {
        this(declaration, original, implementation, access, remap, rules, representationRules, false, List.of(), List.of());
    }

    public ParameterRewriteBinding(MethodKey declaration, MethodKey original, MethodKey implementation,
            int access, boolean remap, List<AlgorithmRule> rules, List<RepresentationRule> representationRules,
            boolean recursion, List<RecursiveOrigin> recursiveOrigins) {
        this(declaration, original, implementation, access, remap, rules, representationRules, recursion, recursiveOrigins, List.of());
    }

    public ParameterRewriteBinding {
        rules = java.util.List.copyOf(rules);
        representationRules = java.util.List.copyOf(representationRules);
        recursiveOrigins = List.copyOf(recursiveOrigins);
        containers = List.copyOf(containers);
        recursiveEvidence = recursiveEvidence.entrySet().stream().collect(java.util.stream.Collectors.toUnmodifiableMap(
                Map.Entry::getKey, entry -> List.copyOf(entry.getValue())));
    }

    public boolean synthetic() { return !recursiveOrigins.isEmpty(); }

    public ParameterRewriteBinding withRecursiveEvidence(Map<MethodKey, List<PropagationEdge>> evidence) {
        return new ParameterRewriteBinding(declaration, original, implementation, access, remap, rules, representationRules,
                recursion, recursiveOrigins, containers, evidence);
    }
}
