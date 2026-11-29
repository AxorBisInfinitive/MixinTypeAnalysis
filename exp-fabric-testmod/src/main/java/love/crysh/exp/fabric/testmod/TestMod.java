package love.crysh.exp.fabric.testmod;

import net.fabricmc.api.ModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class TestMod implements ModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("TestMod");

    @Override
    public void onInitialize() {
        LOGGER.info("Initialized");
    }
}
