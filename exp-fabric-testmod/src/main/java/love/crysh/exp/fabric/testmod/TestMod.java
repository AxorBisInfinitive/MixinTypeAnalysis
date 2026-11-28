package love.crysh.exp.fabric.testmod;

import java.util.logging.Logger;

import love.crysh.exp.Scenario;
import net.fabricmc.api.ModInitializer;

public final class TestMod implements ModInitializer {
    private static final Logger LOG = Logger.getLogger("love.crysh.exp.fabric.testmod");

    private static final long EXPECTED_PRIMARY = -5_115_492_856_011_941_767L;
    private static final long EXPECTED_SECONDARY = 6_810_345_442_387_485_521L;
    private static final long EXPECTED_COMBINED = 1_694_852_586_375_543_754L;

    @Override
    public void onInitialize() {
        long primary = Scenario.run(true, 4);
        long secondary = Scenario.run(false, 5);
        long combined = Scenario.runAll();

        if (primary != EXPECTED_PRIMARY || secondary != EXPECTED_SECONDARY || combined != EXPECTED_COMBINED) {
            throw new AssertionError("MixinTA stress scenario mismatch: primary=" + primary
                    + ", secondary=" + secondary + ", combined=" + combined);
        }

        LOG.info("MIXINTA_STRESS_SCENARIO=PASS");
        LOG.info("PRIMARY=" + primary);
        LOG.info("SECONDARY=" + secondary);
        LOG.info("COMBINED=" + combined);
    }
}
