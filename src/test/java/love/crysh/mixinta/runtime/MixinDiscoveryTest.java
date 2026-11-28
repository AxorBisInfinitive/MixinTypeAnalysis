package love.crysh.mixinta.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import love.crysh.mixinta.analysis.declaration.MixinAnnotations;
import love.crysh.mixinta.analysis.declaration.OverwriteDeclaration;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfig;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class MixinDiscoveryTest {
    @Test
    void projectsSourceMetadataAndRepeatsValidationAndApplication() throws Exception {
        var discovery = new MixinDiscovery();
        var metadata = new Member("value", "value");
        var mixin = new ProjectionMixin(metadata);
        var validation = declarationNode();
        String temporaryName = OverwriteDeclaration.read(validation).getFirst().temporaryName();
        discovery.project(mixin, validation, true);
        assertEquals(temporaryName, metadata.getName());
        assertEquals("value", metadata.getOriginalName());
        assertEquals(temporaryName, validation.methods.getFirst().name);
        discovery.project(mixin, validation, true);
        var application = declarationNode();
        discovery.project(mixin, application, false);
        discovery.project(mixin, application, false);
        assertEquals(temporaryName, application.methods.getFirst().name);
        assertEquals(temporaryName, metadata.getName());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsSourceAndCurrentMetadataIdentityChanges(boolean originalChanged) {
        var metadata = new Member(originalChanged ? "foreign" : "value", "external$name");
        var node = declarationNode();
        var failure = assertThrows(IllegalStateException.class,
                () -> new MixinDiscovery().project(new ProjectionMixin(metadata), node, true));
        assertTrue(failure.getMessage().contains(originalChanged
                ? "DECLARATION_SOURCE_IDENTITY_CHANGED" : "DECLARATION_CURRENT_IDENTITY_CHANGED"));
        assertEquals("external$name", metadata.getName());
        assertEquals("value", node.methods.getFirst().name);
    }

    private static ClassNode declarationNode() {
        var node = new ClassNode();
        node.name = "sample/SubjectMixin";
        var method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "value", "()I", null, null);
        method.visitAnnotation(MixinAnnotations.TYPED_OVERWRITE, true).visitEnd();
        node.methods.add(method);
        return node;
    }

    private static final class ProjectionMixin {
        private final Metadata metadata;
        ProjectionMixin(Member member) { metadata = new Metadata(member); }
        public Metadata getClassInfo() { return metadata; }
    }

    private record Metadata(Member member) {
        public Member findMethod(String name, String descriptor, int flags) { return member; }
    }

    private static final class Member {
        private final String original;
        private String current;
        Member(String original, String current) { this.original = original; this.current = current; }
        public String getOriginalName() { return original; }
        public String getName() { return current; }
        public String renameTo(String name) { current = name; return name; }
    }

    @Test
    void snapshotsActualConfigurationsWithoutACandidateRegistration() throws Exception {
        var transformer = new Transformer();
        IMixinConfig configuration = configuration(() -> { });
        transformer.processor.configs.add(configuration);
        var discovery = new MixinDiscovery();
        var snapshot = discovery.configurationSnapshot(transformer);
        assertEquals(List.of(configuration), snapshot.active());
        assertEquals(Set.of(configuration), snapshot.bindings().keySet());
        assertTrue(snapshot.pending().isEmpty());
        transformer.processor.pendingConfigs.add(configuration);
        assertFalse(snapshot.sameProcessor(discovery.configurationSnapshot(transformer)));
        transformer.processor.configs.clear();
        assertEquals(List.of(configuration), snapshot.active());
        assertEquals(Set.of(configuration), snapshot.bindings().keySet());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.active().clear());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.bindings().clear());
    }

    @Test
    void rejectsAProcessorCollectionChangedWhileBindingsAreRead() {
        var transformer = new Transformer();
        transformer.processor.configs.add(configuration(() -> transformer.processor.configs.clear()));
        var failure = assertThrows(IllegalStateException.class,
                () -> new MixinDiscovery().configurationSnapshot(transformer));
        assertTrue(failure.getMessage().contains("MIXIN_CONFIGURATION_CHANGED"));
    }

    @Test
    void comparesConfigurationIdentitiesEvenWhenEqualsMatches() {
        Object first = new String("configuration");
        Object second = new String("configuration");
        Object processor = new Object();
        var snapshot = new MixinDiscovery.ConfigurationSnapshot(processor, List.of(first), List.of(), java.util.Map.of());
        var changed = new MixinDiscovery.ConfigurationSnapshot(processor, List.of(second), List.of(), java.util.Map.of());
        assertFalse(snapshot.sameProcessor(changed));
    }

    public interface TargetBindings {
        List<?> getMixinsFor(String target);
    }

    private static IMixinConfig configuration(Runnable read) {
        return (IMixinConfig) Proxy.newProxyInstance(MixinDiscoveryTest.class.getClassLoader(),
                new Class<?>[] {IMixinConfig.class, TargetBindings.class}, (proxy, method, arguments) -> switch (method.getName()) {
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == arguments[0];
                    case "getTargets" -> {
                        read.run();
                        yield Set.of("sample.Subject");
                    }
                    case "getMixinsFor" -> List.of();
                    case "getPriority" -> 1000;
                    case "getEnvironment" -> null;
                    case "getMixinPackage" -> "sample.mixin";
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static final class Processor {
        private final List<Object> configs = new ArrayList<>();
        private final List<Object> pendingConfigs = new ArrayList<>();
    }

    private static final class Transformer {
        private Processor processor = new Processor();
    }
}
