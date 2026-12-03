package love.crysh.mixinta.analysis.plan;

import love.crysh.mixinta.model.MethodKey;
import org.objectweb.asm.Type;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** 保存类型求解产生的编辑要求，槽位和完整调用动作由统一规划器确定。 */
public record MethodBodyEdits(Map<Integer, Type> locals, List<ParameterRewritePlan.LocalRange> ranges,
        Set<Integer> referenceReturns, Map<Integer, MethodKey> returnEncoders,
        List<ParameterRewritePlan.Invocation> invocations, Map<Integer, List<Type>> sourceInputs,
        RepresentationPlan operations, List<ParameterRewritePlan.PrimitiveOperation> primitiveOperations,
        Map<Integer, Type> increments) {
    public MethodBodyEdits {
        locals = Map.copyOf(locals);
        ranges = List.copyOf(ranges);
        referenceReturns = Set.copyOf(referenceReturns);
        returnEncoders = Map.copyOf(returnEncoders);
        invocations = List.copyOf(invocations);
        sourceInputs = sourceInputs.entrySet().stream().collect(java.util.stream.Collectors.toUnmodifiableMap(
                Map.Entry::getKey, entry -> List.copyOf(entry.getValue())));
        primitiveOperations = List.copyOf(primitiveOperations);
        increments = Map.copyOf(increments);
    }
}
