package love.crysh.exp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Main {
    private static final Logger LOG = LoggerFactory.getLogger("exp");

    private Main() {
    }

    public static void main(String[] args) {
        long primary = Scenario.run(true, 4);
        long secondary = Scenario.run(false, 5);
        long combined = Scenario.runAll();

        LOG.info("PRIMARY={}", primary);
        LOG.info("SECONDARY={}", secondary);
        LOG.info("COMBINED={}", combined);
    }

    public record BlockPos(long packed) {
        public long asLong() {
            return packed;
        }
    }
}
