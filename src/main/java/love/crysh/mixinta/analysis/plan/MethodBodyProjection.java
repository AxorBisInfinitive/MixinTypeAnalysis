package love.crysh.mixinta.analysis.plan;

import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.model.ProgramPoint;

import java.util.List;
import java.util.Map;

/** 投影指令和新增入口参数映射到冻结方法体，供诊断恢复原始位置。 */
public record MethodBodyProjection(MethodKey original, MethodKey implementation, List<ProgramPoint> instructions,
        Map<Integer, Integer> parameters, List<Integer> localEntries) {
    public MethodBodyProjection {
        instructions = List.copyOf(instructions);
        parameters = Map.copyOf(parameters);
        localEntries = List.copyOf(localEntries);
    }

    public ProgramPoint originalPoint(int instruction) {
        if (instruction < 0) {
            int slot = parameters.getOrDefault(-1 - instruction, -1);
            return new ProgramPoint(original, slot < 0 ? -1 : -1 - slot, original.toString(),
                    slot < 0 ? "generated entry" : "local=" + slot);
        }
        if (instruction >= instructions.size()) throw new IllegalArgumentException("Projection instruction out of range: " + instruction);
        return instructions.get(instruction);
    }
}
