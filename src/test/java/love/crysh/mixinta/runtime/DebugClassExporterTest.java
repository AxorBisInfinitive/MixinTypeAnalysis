package love.crysh.mixinta.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class DebugClassExporterTest {
    @TempDir Path directory;

    @Test
    void leavesTheFilesystemUntouchedWhenDisabled() {
        Path output = directory.resolve("export");
        var exporter = new DebugClassExporter(output, false);
        exporter.export("sample/Target", new byte[] {1});
        exporter.export(null, Set.of());
        assertFalse(Files.exists(output));
    }

    @Test
    void exportsFinalBytesForChangedClassesAndDeclarationTargets() throws Exception {
        Map<String, byte[]> before = Map.of("sample/Target", new byte[] {1}, "sample/Caller", new byte[] {2},
                "sample/LocalTarget", new byte[] {3}, "sample/Unchanged", new byte[] {4});
        Map<String, byte[]> after = Map.of("sample/Target", new byte[] {5}, "sample/Caller", new byte[] {2},
                "sample/LocalTarget", new byte[] {6}, "sample/Unchanged", new byte[] {4});
        var snapshot = new RuntimeSnapshot(before, after,
                Map.of("sample/Target", new byte[] {7}, "sample/Caller", new byte[] {8}),
                Set.of("sample/Target", "sample/Caller"), Set.of());
        var exporter = new DebugClassExporter(directory, true);
        exporter.export(snapshot, Set.of("sample/Target", "sample/LocalTarget"));
        assertArrayEquals(new byte[] {7}, Files.readAllBytes(directory.resolve("sample/Target.class")));
        assertArrayEquals(new byte[] {8}, Files.readAllBytes(directory.resolve("sample/Caller.class")));
        assertArrayEquals(new byte[] {6}, Files.readAllBytes(directory.resolve("sample/LocalTarget.class")));
        assertFalse(Files.exists(directory.resolve("sample/Unchanged.class")));
    }

    @Test
    void overwritesOnlyTheRequestedClassFile() throws Exception {
        Path previous = directory.resolve("Previous.class");
        Files.write(previous, new byte[] {1});
        var exporter = new DebugClassExporter(directory, true);
        exporter.export("sample/Outer$Inner", new byte[] {2});
        exporter.export("sample/Outer$Inner", new byte[] {3});
        assertArrayEquals(new byte[] {3}, Files.readAllBytes(directory.resolve("sample/Outer$Inner.class")));
        assertArrayEquals(new byte[] {1}, Files.readAllBytes(previous));
    }

    @Test
    void keepsIoAndLogHandlerFailuresOutOfTheCaller() throws Exception {
        Path blocked = directory.resolve("blocked");
        Files.write(blocked, new byte[] {1});
        Logger logger = Logger.getLogger("love.crysh.mixinta.runtime");
        AtomicInteger warnings = new AtomicInteger();
        Handler handler = new Handler() {
            @Override public void publish(LogRecord record) {
                warnings.incrementAndGet();
                throw new IllegalStateException("handler failed");
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        logger.addHandler(handler);
        try {
            assertDoesNotThrow(() -> new DebugClassExporter(blocked, true).export("sample/Target", new byte[] {2}));
            assertEquals(1, warnings.get());
        } finally {
            logger.removeHandler(handler);
        }
        assertArrayEquals(new byte[] {1}, Files.readAllBytes(blocked));
    }

    @Test
    void confinesClassPathsToTheExportDirectory() {
        var exporter = new DebugClassExporter(directory.resolve("export"), true);
        assertDoesNotThrow(() -> exporter.export("../Escape", new byte[] {1}));
        assertFalse(Files.exists(directory.resolve("Escape.class")));
    }
}
