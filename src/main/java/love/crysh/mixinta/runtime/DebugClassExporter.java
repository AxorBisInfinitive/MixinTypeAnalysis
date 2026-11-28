package love.crysh.mixinta.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

/** 导出已发布的字节码，文件和日志设施的异常均不影响类定义。 */
final class DebugClassExporter {
    private static final Logger LOG = Logger.getLogger("love.crysh.mixinta.runtime");
    private final Path directory;
    private final boolean enabled;

    DebugClassExporter(Path directory, boolean enabled) {
        this.directory = directory.toAbsolutePath().normalize();
        this.enabled = enabled;
    }

    static DebugClassExporter configured() {
        return new DebugClassExporter(Path.of(".mixinta.out", "class"), Boolean.getBoolean("mixinta.debug.export"));
    }

    void export(RuntimeSnapshot snapshot, Set<String> targets) {
        if (!enabled) return;
        Stream.concat(snapshot.modifiedClasses().stream(), targets.stream()).distinct().sorted()
                .forEach(name -> export(name, snapshot.outputOf(name)));
    }

    void export(String name, byte[] bytes) {
        if (!enabled) return;
        try {
            Path file = directory.resolve(name + ".class").normalize();
            if (!file.startsWith(directory)) throw new IOException("Class name escapes export directory: " + name);
            Files.createDirectories(file.getParent());
            Files.write(file, bytes);
        } catch (IOException | RuntimeException failure) {
            try {
                LOG.log(Level.WARNING, "MixinTA could not export " + name + " to " + directory, failure);
            } catch (Throwable loggingFailure) {
                // 调试输出与日志处理失败不能改变已发布的转换结果。
            }
        }
    }
}
