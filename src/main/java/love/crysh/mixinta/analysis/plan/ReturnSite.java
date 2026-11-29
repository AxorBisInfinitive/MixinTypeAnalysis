package love.crysh.mixinta.analysis.plan;

import love.crysh.mixinta.analysis.declaration.Migration;
import love.crysh.mixinta.model.MethodKey;

import java.util.List;

public record ReturnSite(MethodKey caller, int instruction, Migration migration,
        List<Integer> stores, List<Integer> loads, List<Integer> boxingCalls) {
    public ReturnSite {
        stores = List.copyOf(stores);
        loads = List.copyOf(loads);
        boxingCalls = List.copyOf(boxingCalls);
    }

    public boolean propagates() {
        return !stores.isEmpty() || !boxingCalls.isEmpty();
    }
}
