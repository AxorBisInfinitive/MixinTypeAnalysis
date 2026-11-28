package love.crysh.mixinta.runtime;

import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.testsupport.BytecodeFixtures;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.tree.ClassNode;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class GeneratedClassCacheTest {
    @Test
    void isolatesNodesAndTransferBytesWhileSharingOneSuccessfulGeneration() {
        var cache = new GeneratedClassCache();
        var source = source(new Object());
        var environment = new Object();
        var transformer = new Object();
        var generated = ClassFiles.read(bytes());
        assertFalse(cache.begin(source, transformer, environment, new ClassNode()));
        cache.complete(source, transformer, environment, generated);
        generated.methods.clear();
        assertNull(cache.transfer(source, transformer, environment));
        var copy = new ClassNode();
        assertTrue(cache.begin(source, transformer, environment, copy));
        assertNotNull(ClassFiles.findMethod(copy, "value", "()I"));
        copy.methods.clear();
        byte[] transfer = bytes();
        byte[] expected = transfer.clone();
        cache.transferred(source, transformer, environment, transfer);
        transfer[0] = 0;
        byte[] first = cache.transfer(source, transformer, environment);
        assertArrayEquals(expected, first);
        first[0] = 0;
        assertArrayEquals(expected, cache.transfer(source, transformer, environment));
        assertTrue(cache.begin(source, transformer, environment, new ClassNode()));
        cache.discard(Set.of(source.name()));
        assertFalse(cache.contains(source.name()));
    }

    @Test
    void verifiesSourceIdentityAndEnvironmentBeforeReuse() {
        var cache = new GeneratedClassCache();
        var source = source(new String("identity"));
        var environment = new Object();
        var transformer = new Object();
        assertFalse(cache.begin(source, transformer, environment, new ClassNode()));
        cache.complete(source, transformer, environment, ClassFiles.read(bytes()));
        assertThrows(IllegalStateException.class, () -> cache.transfer(source(new String("identity")), transformer, environment));
        assertThrows(IllegalStateException.class, () -> cache.begin(source, transformer, new Object(), new ClassNode()));
        assertThrows(IllegalStateException.class, () -> cache.transfer(source, new Object(), environment));
    }

    @Test
    void rejectsReentryAndDoesNotCacheMissingGeneration() {
        var cache = new GeneratedClassCache();
        var source = source(new Object());
        var environment = new Object();
        var transformer = new Object();
        assertFalse(cache.begin(source, transformer, environment, new ClassNode()));
        var failure = assertThrows(IllegalStateException.class, () -> cache.begin(source, transformer, environment, new ClassNode()));
        assertTrue(failure.getMessage().contains("REENTRANT_GENERATION"));
        cache.missing(source.name());
        assertFalse(cache.contains(source.name()));
        assertFalse(cache.begin(source, transformer, environment, new ClassNode()));
        cache.complete(source, transformer, environment, ClassFiles.read(bytes()));
        assertTrue(cache.begin(source, transformer, environment, new ClassNode()));
    }

    private static GeneratedClassSources.Source source(Object identity) {
        return new GeneratedClassSources.Source(identity, "sample/Generated", "generator", "mixin", "target", "source", "");
    }

    private static byte[] bytes() {
        return BytecodeFixtures.compile(Map.of("sample.Generated", "package sample; public class Generated {public static int value(){return 7;}}"))
                .get("sample/Generated");
    }
}
