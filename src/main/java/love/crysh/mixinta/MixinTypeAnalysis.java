package love.crysh.mixinta;

import love.crysh.mixinta.runtime.TypedOverwriteRuntime;
import net.fabricmc.api.ModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class MixinTypeAnalysis implements ModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("mixinta");

    @Override
    public void onInitialize() {
        TypedOverwriteRuntime.initialize();
        LOG.info("MixinTA entrypoint initialized");
    }
}
