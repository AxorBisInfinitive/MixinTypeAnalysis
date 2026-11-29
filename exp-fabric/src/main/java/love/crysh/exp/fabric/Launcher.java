package love.crysh.exp.fabric;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.impl.launch.knot.Knot;

import java.nio.file.Path;

public final class Launcher {
    private Launcher() {
    }

    public static void main(String[] args) {
        Path runtimeDirectory = Path.of(System.getProperty("exp.fabric.runtimeDir", "../exp/target/runtime"))
                .toAbsolutePath().normalize();
        System.getProperties().putIfAbsent("log4j2.configurationFile",
                runtimeDirectory.resolve("log4j2.xml").toUri().toString());
        Knot.launch(args, EnvType.SERVER);
    }
}
