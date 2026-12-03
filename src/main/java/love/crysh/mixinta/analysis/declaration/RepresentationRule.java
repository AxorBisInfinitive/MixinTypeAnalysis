package love.crysh.mixinta.analysis.declaration;

import love.crysh.mixinta.anno.TypeRule;
import love.crysh.mixinta.model.MethodKey;

public record RepresentationRule(String id, int version, TypeRule.Kind kind, MethodKey source, MethodKey helper,
        TypeRule.Binding binding, int parameter, String mergedOwner) {
    /** 合并后 helper 与绑定相同的规则共享执行动作，声明来源由迁移证据保留。 */
    public boolean sameOperation(RepresentationRule other) {
        return kind == other.kind && java.util.Objects.equals(source, other.source) && helper.equals(other.helper)
                && binding == other.binding && parameter == other.parameter;
    }
}
