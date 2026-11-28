package love.crysh.mixinta.runtime;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class GeneratedClassSourcesTest {
    @Test
    void freezesRegistryIdentityAndDistinguishesCollectionFromPublication() {
        Object first = new String("identity");
        Object equal = new String("identity");
        var original = new GeneratedClassSources.Source(first, "sample/Generated", "generator", "mixin", "target", "source", "");
        var replaced = new GeneratedClassSources.Source(equal, original.name(), original.generator(), original.mixin(), original.target(), original.original(), "");
        var frozen = Map.of(original.name(), original);
        assertDoesNotThrow(() -> GeneratedClassSources.verify(frozen, frozen, true));
        assertThrows(IllegalStateException.class, () -> GeneratedClassSources.verify(frozen, Map.of(replaced.name(), replaced), false));
        assertThrows(IllegalStateException.class, () -> GeneratedClassSources.verify(frozen, Map.of(), false));
        var added = new GeneratedClassSources.Source(new Object(), "sample/Added", "generator", "mixin", "target", "added", "");
        var expanded = Map.of(original.name(), original, added.name(), added);
        assertDoesNotThrow(() -> GeneratedClassSources.verify(frozen, expanded, false));
        assertThrows(IllegalStateException.class, () -> GeneratedClassSources.verify(frozen, expanded, true));
    }
}
