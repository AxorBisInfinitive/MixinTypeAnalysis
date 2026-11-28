package love.crysh.exp.fabric.testmod;

import love.crysh.exp.Scenario;
import net.fabricmc.api.ModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class TestMod implements ModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("exp_fabric_testmod");

    private static final long EXPECTED_PRIMARY = 6_364_414_937_599_647_397L;
    private static final long EXPECTED_SECONDARY = 4_733_692_777_418_419_155L;
    private static final long EXPECTED_COMBINED = -7_348_636_358_691_485_064L;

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
        LOG.info("PRIMARY={}", primary);
        LOG.info("SECONDARY={}", secondary);
        LOG.info("COMBINED={}", combined);
    }
}
