package love.crysh.mixinta.runtime;

import love.crysh.mixinta.analysis.AnalysisMetrics;
import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.testsupport.BytecodeFixtures;
import love.crysh.mixinta.testsupport.LogCapture;
import org.apache.logging.log4j.core.LogEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class TypedOverwriteRuntimeTest {
    @TempDir Path directory;

    @Test
    void rejectsLateReferencesToASyntheticRecursiveTargetAndRetainsFailure() throws Exception {
        var migration = BytecodeFixtures.fixture("""
                public static int run(int value) { return inner(value); }
                public static int inner(int value) { return value / 2; }
                """, """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(I)I", remap=false, recursion=true)
                public static double run(double value) { return 0d; }
                """, Map.of("sample.Late", "package sample; public class Late { public static int run() { return Subject.inner(3); } }"));
        byte[] late = migration.originals().remove("sample/Late");
        var prepared = migration.prepare();
        var physical = BytecodeFixtures.mergeForCoreTest(migration, prepared);
        var plan = prepared.analyze(physical);
        var output = plan.apply();
        try (var fixture = new Fixture(directory)) {
            fixture.set("result", new RuntimeSnapshot(migration.originals(), physical, output,
                    plan.modifiedClasses(), plan.retiredMethods()));
            fixture.set("completionReported", true);
            fixture.set("batchEnvironment", null);
            var failure = assertThrows(IllegalStateException.class, () -> publishDefinition("sample/Late", late));
            assertTrue(failure.getCause().getMessage().contains("LATE_OLD_DESCRIPTOR"));
            assertTrue(failure.getCause().getMessage().contains("sample/Subject.inner(I)I"));
            fixture.verifyFailure(failure.getCause());
        }
    }

    @Test
    void usesPublishedRepresentationRequirementsForLateDefinitionsAndRetainsFailure() throws Exception {
        var migration = BytecodeFixtures.fixture("public static void run(int value) { Worker.make(value); }", """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(I)V",recursion=true,remap=false)
                public static void run(double value) { }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ALGORITHM,method="sample.Legacy.make(I)J")
                private static Pos make(double value) { return new Pos(Math.round(value)); }
                """, Map.of(
                "sample.Pos", "package sample; public record Pos(long value) {}",
                "sample.Legacy", "package sample; public class Legacy { public static long make(int value) { return value; } }",
                "sample.Worker", "package sample; public class Worker { public static long make(int value) { return Legacy.make(value); } }"));
        var prepared = migration.prepare();
        assertFalse(prepared.hasRepresentationMigrations());
        var physical = BytecodeFixtures.mergeForCoreTest(migration, prepared);
        var plan = prepared.analyze(physical);
        assertTrue(plan.hasRepresentationMigrations());
        byte[] late = BytecodeFixtures.compile(Map.of("sample.Late", "package sample; public class Late { }")).get("sample/Late");
        try (var fixture = new Fixture(directory)) {
            fixture.set("result", new RuntimeSnapshot(migration.originals(), physical, plan.apply(),
                    plan.modifiedClasses(), plan.retiredMethods(), Map.of(), Map.of(), Set.of(), Set.of(), plan.hasRepresentationMigrations()));
            fixture.set("completionReported", true);
            fixture.set("batchEnvironment", null);
            var failure = assertThrows(IllegalStateException.class, () -> publishDefinition("sample/Late", late));
            assertTrue(failure.getCause().getMessage().contains("LATE_REPRESENTATION_BOUNDARY"), failure.getMessage());
            fixture.verifyFailure(failure.getCause());
        }
    }

    @Test
    void rejectsLateFinalOverridesAndRetainsTheFirstFailure() throws Exception {
        var bytes = BytecodeFixtures.compile(Map.of(
                "sample.Subject", "package sample; public class Subject {public int value(){return 1;}}",
                "child.Child", "package child; public class Child extends sample.Subject {public int value(){return 3;}}"));
        var subject = love.crysh.mixinta.bytecode.ClassFiles.read(bytes.get("sample/Subject"));
        love.crysh.mixinta.bytecode.ClassFiles.findMethod(subject, "value", "()I").access |= org.objectweb.asm.Opcodes.ACC_FINAL;
        var finalMethod = new MethodKey(subject.name, "value", "()I");
        try (var fixture = new Fixture(directory)) {
            fixture.set("result", new RuntimeSnapshot(Map.of(subject.name, bytes.get(subject.name)),
                    Map.of(subject.name, bytes.get(subject.name)), Map.of(subject.name, love.crysh.mixinta.bytecode.ClassFiles.write(subject)),
                    Set.of(subject.name), Set.of(), Map.of(), Map.of(), Set.of(finalMethod)));
            fixture.set("completionReported", true);
            fixture.set("batchEnvironment", null);
            var failure = assertThrows(IllegalStateException.class, () -> publishDefinition("child/Child", bytes.get("child/Child")));
            assertTrue(failure.getCause().getMessage().contains("FINAL_OVERRIDE_CONFLICT"));
            assertTrue(failure.getCause().getMessage().contains("sample/Subject.value()I"));
            fixture.verifyFailure(failure.getCause());
        }
    }

    @Test
    void retainsPublishedDefinitionFailuresForConcurrentObservers() throws Exception {
        try (var fixture = new Fixture(directory); var executor = Executors.newFixedThreadPool(2)) {
            MethodKey temporary = new MethodKey("sample/Subject", "mixinta$overwrite$value", "()I");
            fixture.set("result", new RuntimeSnapshot(Map.of(), Map.of(), Map.of(), Set.of(), Set.of(),
                    Map.of(temporary, new MethodKey("sample/Subject", "value", "()I")), Map.of()));
            fixture.set("completionReported", true);
            fixture.set("batchEnvironment", null);
            fixture.set("batchTransformer", java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] {org.spongepowered.asm.mixin.transformer.IMixinTransformer.class},
                    (proxy, method, arguments) -> { throw new UnsupportedOperationException(method.getName()); }));
            byte[] bytes = BytecodeFixtures.compile(Map.of("sample.GeneratedLate", "package sample; public class GeneratedLate {}"))
                    .get("sample/GeneratedLate");
            var start = new CountDownLatch(1);
            var observers = new java.util.ArrayList<java.util.concurrent.Future<IllegalStateException>>();
            for (int observer = 0; observer < 2; observer++) {
                observers.add(executor.submit(() -> {
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    return assertThrows(IllegalStateException.class, () -> publishDefinition("sample/GeneratedLate", bytes));
                }));
            }
            start.countDown();
            var first = observers.getFirst().get(5, TimeUnit.SECONDS);
            var second = observers.getLast().get(5, TimeUnit.SECONDS);
            assertSame(first.getCause(), second.getCause());
            assertTrue(first.getCause().getMessage().contains("GENERATED_NORMALIZATION_FAILED"));
            assertTrue(first.getMessage().contains("phase=READY outputsPublished=true"));
            var repeated = assertThrows(IllegalStateException.class, () -> publishDefinition("sample/Subject", bytes));
            assertSame(first.getCause(), repeated.getCause());
            fixture.verifyFailure(first.getCause());
            assertTrue(fixture.metrics().getFirst().contains("outputsPublished=true"));
        }
    }

    @Test
    void letsUntrackedMixinGenerationPassAfterAnUnpublishedFailure() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.set("result", null);
            var cause = new IllegalStateException("analysis failed before publication");
            retain(cause);
            byte[] input = {1, 2, 3};
            Object[] event = {null, "com.sun.java.swing.plaf.windows.WindowsLookAndFeel", "generation", new Object()};

            assertNull(transformEvent(event, input));
            assertSame(cause, failureCause());
            assertEquals("FAILED", field("phase").get(null).toString());

            fixture.participants.add("sample/GeneratedParticipant");
            event[1] = "sample.GeneratedParticipant";
            var rejected = assertThrows(IllegalStateException.class, () -> transformEvent(event, input));
            assertSame(cause, rejected.getCause());
            fixture.verifyFailure(cause);
        }
    }

    @Test
    void letsUntrackedGenerationHookPassAfterAnUnpublishedFailure() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.set("result", null);
            var cause = new IllegalStateException("analysis failed before publication");
            retain(cause);
            Object[] event = {"generation", new Object(), new Object(),
                    "com.sun.java.swing.plaf.windows.WindowsLookAndFeel", new org.objectweb.asm.tree.ClassNode(), false};

            assertEquals(false, prepareEvent(event));
            assertSame(cause, failureCause());

            fixture.participants.add("sample/GeneratedParticipant");
            event[3] = "sample.GeneratedParticipant";
            var rejected = assertThrows(IllegalStateException.class, () -> prepareEvent(event));
            assertSame(cause, rejected.getCause());
            fixture.verifyFailure(cause);
        }
    }

    @Test
    void letsUnrelatedDefinitionsPassAfterAnUnpublishedFailure() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.set("result", null);
            var bytes = BytecodeFixtures.compile(Map.of(
                    "sample.Unrelated", "package sample; public class Unrelated {}",
                    "sample.Participant", "package sample; public class Participant {}"));
            var cause = new IllegalStateException("analysis failed before publication");
            retain(cause);

            assertDoesNotThrow(() -> publishDefinition("sample/Unrelated", bytes.get("sample/Unrelated")));
            fixture.participants.add("sample/Participant");
            var rejected = assertThrows(IllegalStateException.class,
                    () -> publishDefinition("sample/Participant", bytes.get("sample/Participant")));
            assertSame(cause, rejected.getCause());
            fixture.verifyFailure(cause);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void freezesGeneratedRegistrationsBeforeAtomicPublication(boolean duplicate) throws Exception {
        try (var fixture = new Fixture(directory)) {
            var info = (org.spongepowered.asm.service.ISyntheticClassInfo) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {org.spongepowered.asm.service.ISyntheticClassInfo.class},
                    (proxy, method, arguments) -> switch (method.getName()) {
                        case "getName", "getClassName" -> "sample/Generated";
                        case "getMixin" -> null;
                        case "isLoaded" -> false;
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
            var source = new GeneratedClassSources.Source(info, info.getName(), "generator", "", "", info.getName(), "");
            fixture.set("generatedSources", duplicate ? Map.of(info.getName(), source) : Map.of());
            fixture.set("generatedSealed", true);
            fixture.set("definitionVersion", 0L);
            Field phase = field("phase");
            @SuppressWarnings({"rawtypes", "unchecked"})
            Object analyzing = Enum.valueOf((Class) phase.getType(), "ANALYZING");
            fixture.set("phase", analyzing);
            var callback = TypedOverwriteRuntime.class.getDeclaredMethod("prepareMixin", Object.class);
            callback.setAccessible(true);
            Object event = new Object[] {"generated", new Object(), info};
            if (duplicate) {
                assertDoesNotThrow(() -> callback.invoke(null, event));
                assertNull(field("failure").get(null));
            } else {
                var failed = assertThrows(InvocationTargetException.class, () -> callback.invoke(null, event));
                assertTrue(failed.getCause().getCause().getMessage().contains("GENERATED_SOURCES_CHANGED"));
                fixture.verifyFailure(failed.getCause().getCause());
            }
        }
    }

    @Test
    void keepsPhaseChangesWhenTheLogAppenderThrows() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.failAllLogs = true;
            Field phase = field("phase");
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object inactive = Enum.valueOf((Class) phase.getType(), "INACTIVE");
            var transition = TypedOverwriteRuntime.class.getDeclaredMethod("transition", phase.getType());
            transition.setAccessible(true);
            assertDoesNotThrow(() -> transition.invoke(null, inactive));
            assertEquals("INACTIVE", phase.get(null).toString());
            assertNull(field("failure").get(null));
        }
    }

    @Test
    void retainsUncheckedResourceResolutionFailures() throws Exception {
        try (var fixture = new Fixture(directory)) {
            var unavailable = new SecurityException("source access denied");
            URL resource = directory.resolve("sample/Outer.class").toUri().toURL();
            fixture.loader.resolve = name -> resource;
            Set<Path> roots = new java.util.AbstractSet<>() {
                @Override public boolean contains(Object value) { throw unavailable; }
                @Override public java.util.Iterator<Path> iterator() { return Set.of(directory).iterator(); }
                @Override public int size() { return 1; }
            };
            fixture.set("sourceState", new KnotClassSources.State(roots, Map.of(), Set.of()));
            var failure = assertThrows(IllegalStateException.class, () -> checkSource("sample/Outer"));
            assertSame(unavailable, failure.getCause().getCause());
            fixture.verifyFailure(failure.getCause());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void settlesAllNestedTimersBeforeReportingFailure(boolean preprocessing) throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.loader.resolve = name -> {
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(25));
                return fixture.changed;
            };
            String method = preprocessing ? "readInput" : "checkSource";
            var failure = assertThrows(IllegalStateException.class, () -> invoke(method, "sample/Outer"));
            fixture.verifyFailure(failure.getCause());
            fixture.verifyTiming(AnalysisMetrics.Stage.PREMISES);
            if (preprocessing) fixture.verifyTiming(AnalysisMetrics.Stage.PREPROCESS);
        }
    }

    @Test
    void settlesOuterChecksWhenTheFailureLoggerThrows() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.failLogger = true;
            fixture.loader.resolve = name -> {
                if (name.equals("sample/Outer.class")) {
                    assertThrows(IllegalStateException.class, () -> checkSource("sample/Inner"));
                    assertTrue(fixture.metrics().isEmpty());
                }
                return fixture.changed;
            };
            var failure = assertThrows(IllegalStateException.class, () -> checkSource("sample/Outer"));
            assertTrue(failure.getCause().getMessage().contains("sample/Inner"));
            fixture.verifyFailure(failure.getCause());
            fixture.verifyTiming(AnalysisMetrics.Stage.PREMISES);
        }
    }

    @Test
    void waitsForConcurrentChecksToSettle() throws Exception {
        try (var fixture = new Fixture(directory); var executor = Executors.newFixedThreadPool(2)) {
            var entered = new CountDownLatch(1);
            var released = new CountDownLatch(1);
            fixture.loader.resolve = name -> {
                if (name.equals("sample/Outer.class")) {
                    entered.countDown();
                    try {
                        if (!released.await(5, TimeUnit.SECONDS)) throw new AssertionError("Check was not released");
                    } catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                }
                return fixture.changed;
            };
            var outer = executor.submit(() -> assertThrows(IllegalStateException.class, () -> checkSource("sample/Outer")));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var inner = executor.submit(() -> assertThrows(IllegalStateException.class, () -> checkSource("sample/Inner")));
                var failure = inner.get(5, TimeUnit.SECONDS);
                assertTrue(fixture.metrics().isEmpty());
                released.countDown();
                assertSame(failure.getCause(), outer.get(5, TimeUnit.SECONDS).getCause());
                fixture.verifyFailure(failure.getCause());
                fixture.verifyTiming(AnalysisMetrics.Stage.PREMISES);
            } finally {
                released.countDown();
                outer.get(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void waitsForTheOwnerToFinishAfterChecksSettle() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.set("owner", Thread.currentThread());
            var failure = assertThrows(IllegalStateException.class, () -> checkSource("sample/Outer"));
            assertTrue(fixture.metrics().isEmpty());
            invoke("releaseOwner");
            fixture.verifyFailure(failure.getCause());
            fixture.verifyTiming(AnalysisMetrics.Stage.PREMISES);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void measuresTheWholeDefinitionSourceCheck(boolean invalid) throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.loader.resolve = name -> resource(directory, name);
            fixture.frozenInputs.add("sample/Outer");
            var metrics = (AnalysisMetrics) field("METRICS").get(null);
            long before = metrics.nanos().getOrDefault(AnalysisMetrics.Stage.PREMISES, 0L);
            long checks = metrics.count(AnalysisMetrics.Count.SOURCE_CHECKS);
            var elapsed = new java.util.concurrent.atomic.AtomicLong();
            var source = delayedSource(directory, () -> {
                assertEquals(1, field("activeChecks").get(null));
                long started = System.nanoTime();
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(25));
                elapsed.addAndGet(System.nanoTime() - started);
            }, invalid);
            if (invalid) {
                var failure = assertThrows(IllegalStateException.class, () -> checkDefinition(fixture.loader, source));
                fixture.verifyFailure(failure.getCause());
            } else {
                assertDoesNotThrow(() -> checkDefinition(fixture.loader, source));
                assertNull(field("failure").get(null));
            }
            assertTrue(metrics.nanos().get(AnalysisMetrics.Stage.PREMISES) - before >= elapsed.get());
            assertEquals(checks + 1, metrics.count(AnalysisMetrics.Count.SOURCE_CHECKS));
            assertEquals(0, field("activeChecks").get(null));
            fixture.verifyTiming(AnalysisMetrics.Stage.PREMISES);
        }
    }

    @Test
    void keepsDefinitionChecksActiveUntilAConcurrentFailureSettles() throws Exception {
        try (var fixture = new Fixture(directory); var executor = Executors.newSingleThreadExecutor()) {
            fixture.loader.resolve = name -> name.equals("sample/Outer.class") ? resource(directory, name) : fixture.changed;
            fixture.frozenInputs.add("sample/Outer");
            var entered = new CountDownLatch(1);
            var released = new CountDownLatch(1);
            var domain = delayedSource(directory, () -> {
                entered.countDown();
                assertTrue(released.await(5, TimeUnit.SECONDS));
            }, false);
            var definition = executor.submit(() -> assertThrows(IllegalStateException.class,
                    () -> checkDefinition(fixture.loader, domain)));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var stopped = assertThrows(IllegalStateException.class, () -> checkSource("sample/Inner"));
                assertTrue(fixture.metrics().isEmpty());
                released.countDown();
                var rejected = definition.get(5, TimeUnit.SECONDS);
                assertSame(stopped.getCause(), rejected.getCause());
                fixture.verifyFailure(stopped.getCause());
                fixture.verifyTiming(AnalysisMetrics.Stage.PREMISES);
            } finally {
                released.countDown();
                definition.get(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void measuresAlreadyDefinedSourcesBeforeReportingFailure() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.loader.resolve = name -> resource(directory, name);
            fixture.frozenInputs.add("sample/Outer");
            var metrics = (AnalysisMetrics) field("METRICS").get(null);
            long before = metrics.nanos().getOrDefault(AnalysisMetrics.Stage.PREMISES, 0L);
            var elapsed = new java.util.concurrent.atomic.AtomicLong();
            var armed = new java.util.concurrent.atomic.AtomicBoolean();
            var domain = delayedSource(directory, () -> {
                if (!armed.get()) return;
                assertEquals(1, field("activeChecks").get(null));
                long started = System.nanoTime();
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(25));
                elapsed.addAndGet(System.nanoTime() - started);
            }, true);
            byte[] bytes = love.crysh.mixinta.testsupport.BytecodeFixtures.compile(
                    Map.of("sample.Outer", "package sample; public class Outer {}" )).get("sample/Outer");
            Class<?> type = fixture.loader.define(bytes, domain.getCodeSource());
            armed.set(true);
            @SuppressWarnings("unchecked")
            var existing = (Map<String, Class<?>>) field("EXISTING").get(null);
            Class<?> previous = existing.put("sample/Outer", type);
            try {
                var rejected = assertThrows(IllegalStateException.class, () -> invoke("checkSources"));
                fixture.verifyFailure(rejected.getCause());
                assertTrue(elapsed.get() > 0);
                assertTrue(metrics.nanos().get(AnalysisMetrics.Stage.PREMISES) - before >= elapsed.get());
                fixture.verifyTiming(AnalysisMetrics.Stage.PREMISES);
            } finally {
                if (previous == null) existing.remove("sample/Outer");
                else existing.put("sample/Outer", previous);
            }
        }
    }

    private static URL resource(Path root, String name) {
        try { return root.resolve(name).toUri().toURL(); }
        catch (java.net.MalformedURLException failure) { throw new AssertionError(failure); }
    }

    private static java.security.ProtectionDomain delayedSource(Path root, org.junit.jupiter.api.function.Executable action,
            boolean invalid) throws Exception {
        String location = invalid ? "file:/invalid?query" : root.toUri().toString();
        URL url = new URL(null, location, new java.net.URLStreamHandler() {
            @Override protected java.net.URLConnection openConnection(URL resource) { throw new UnsupportedOperationException(); }
            @Override protected String toExternalForm(URL resource) {
                try { action.execute(); }
                catch (Throwable failure) { throw new AssertionError(failure); }
                return location;
            }
        });
        return new java.security.ProtectionDomain(new java.security.CodeSource(url, (java.security.cert.Certificate[]) null), null);
    }

    private static void checkDefinition(ClassLoader loader, java.security.ProtectionDomain domain) throws Exception {
        var method = TypedOverwriteRuntime.class.getDeclaredMethod("checkDefinition", String.class, ClassLoader.class,
                java.security.ProtectionDomain.class);
        method.setAccessible(true);
        try { method.invoke(null, "sample/Outer", loader, domain); }
        catch (InvocationTargetException wrapped) {
            if (wrapped.getCause() instanceof Exception failure) throw failure;
            throw new AssertionError(wrapped.getCause());
        }
    }

    private static void publishDefinition(String name, byte[] bytes) throws Exception {
        var method = TypedOverwriteRuntime.class.getDeclaredMethod("publishedClass", ClassLoader.class, Object[].class);
        method.setAccessible(true);
        try { method.invoke(null, TypedOverwriteRuntime.class.getClassLoader(), new Object[] {name, bytes}); }
        catch (InvocationTargetException wrapped) {
            if (wrapped.getCause() instanceof Exception failure) throw failure;
            if (wrapped.getCause() instanceof Error failure) throw failure;
            throw new AssertionError(wrapped.getCause());
        }
    }

    private static byte[] transformEvent(Object[] arguments, byte[] input) throws Exception {
        var method = TypedOverwriteRuntime.class.getDeclaredMethod("transformEvent", Object[].class, byte[].class);
        method.setAccessible(true);
        try { return (byte[]) method.invoke(null, arguments, input); }
        catch (InvocationTargetException wrapped) {
            if (wrapped.getCause() instanceof Exception failure) throw failure;
            if (wrapped.getCause() instanceof Error failure) throw failure;
            throw new AssertionError(wrapped.getCause());
        }
    }

    private static Object prepareEvent(Object[] event) throws Exception {
        var method = TypedOverwriteRuntime.class.getDeclaredMethod("prepareMixin", Object.class);
        method.setAccessible(true);
        try { return method.invoke(null, (Object) event); }
        catch (InvocationTargetException wrapped) {
            if (wrapped.getCause() instanceof Exception failure) throw failure;
            if (wrapped.getCause() instanceof Error failure) throw failure;
            throw new AssertionError(wrapped.getCause());
        }
    }

    private static void retain(Throwable cause) throws Exception {
        var method = TypedOverwriteRuntime.class.getDeclaredMethod("retain", Throwable.class);
        method.setAccessible(true);
        method.invoke(null, cause);
    }

    private static Throwable failureCause() throws Exception {
        Object failure = field("failure").get(null);
        var cause = failure.getClass().getDeclaredMethod("cause");
        cause.setAccessible(true);
        return (Throwable) cause.invoke(failure);
    }

    private static Object invoke(String name, String... arguments) throws Exception {
        Class<?>[] types = new Class<?>[arguments.length];
        java.util.Arrays.fill(types, String.class);
        var method = TypedOverwriteRuntime.class.getDeclaredMethod(name, types);
        method.setAccessible(true);
        try {
            return method.invoke(null, (Object[]) arguments);
        } catch (InvocationTargetException wrapped) {
            if (wrapped.getCause() instanceof Exception failure) throw failure;
            if (wrapped.getCause() instanceof Error failure) throw failure;
            throw new AssertionError(wrapped.getCause());
        }
    }

    private static void checkSource(String name) throws Exception { invoke("checkSource", name); }

    private static Field field(String name) throws Exception {
        var field = TypedOverwriteRuntime.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static final class Fixture implements AutoCloseable {
        final FakeKnot loader;
        final URL changed;
        final List<String> events = new CopyOnWriteArrayList<>();
        final Map<Field, Object> saved = new LinkedHashMap<>();
        final Set<String> frozenInputs;
        final Set<String> frozenBefore;
        final Set<String> participants;
        final Set<String> participantsBefore;
        boolean failLogger;
        boolean failAllLogs;
        final LogCapture logs = new LogCapture(event -> capture(event));

        Fixture(Path directory) throws Exception {
            @SuppressWarnings("unchecked")
            var frozen = (Set<String>) field("FROZEN_INPUTS").get(null);
            frozenInputs = frozen;
            frozenBefore = Set.copyOf(frozen);
            @SuppressWarnings("unchecked")
            var currentParticipants = (Set<String>) field("PARTICIPANTS").get(null);
            participants = currentParticipants;
            participantsBefore = Set.copyOf(currentParticipants);
            participants.clear();
            loader = new FakeKnot(directory);
            changed = directory.resolve("changed/sample/Outer.class").toUri().toURL();
            loader.resolve = name -> changed;
            var sources = new KnotClassSources(loader);
            var state = sources.state();
            Map<String, ClassSourceIndex.Source> inputs = new LinkedHashMap<>();
            for (String name : List.of("sample/Outer", "sample/Inner")) {
                inputs.put(name, new ClassSourceIndex.Source(name, directory.resolve(name + ".class").toUri().toURL(),
                        directory, loader, ClassSourceIndex.Status.DISCOVERED));
            }
            set("classSources", sources);
            set("sourceState", state);
            set("sourceIndex", new ClassSourceIndex(inputs));
            set("premises", new BatchPremises(null, new Object(), state,
                    new MixinDiscovery.ConfigurationSnapshot(new Object(), List.of(), List.of(), Map.of()), inputs));
            set("failure", null);
            set("owner", null);
            set("batchStarted", System.nanoTime());
            set("completionReported", false);
            set("failureReported", false);
            set("inputMetricsRecorded", false);
            set("activeChecks", 0);
            Field phase = field("phase");
            @SuppressWarnings({"rawtypes", "unchecked"})
            Object ready = Enum.valueOf((Class) phase.getType(), "READY");
            set("phase", ready);
        }

        private void capture(LogEvent event) {
            if (!event.getLoggerName().startsWith("mixinta.runtime")) return;
            String message = event.getMessage().getFormattedMessage();
            events.add(message);
            if (failAllLogs || failLogger && message.equals("MixinTA failure retained")) {
                throw new IllegalStateException("test log appender failed");
            }
        }

        void set(String name, Object value) throws Exception {
            Field target = field(name);
            if (!saved.containsKey(target)) saved.put(target, target.get(null));
            target.set(null, value);
        }

        List<String> metrics() {
            return events.stream().filter(event -> event.startsWith("MixinTA metrics ")).toList();
        }

        void verifyFailure(Throwable cause) throws Exception {
            for (int attempt = 0; attempt < 2; attempt++) {
                var repeated = assertThrows(IllegalStateException.class, TypedOverwriteRuntime::initialize);
                assertSame(cause, repeated.getCause());
            }
            assertEquals("FAILED", field("phase").get(null).toString());
            assertEquals(0, field("activeChecks").get(null));
            assertEquals(1, events.stream().filter(event -> event.equals("MixinTA failure retained")).count());
            assertEquals(1, metrics().size());
            assertTrue(metrics().getFirst().contains(" status=FAILED "));
        }

        void verifyTiming(AnalysisMetrics.Stage stage) throws Exception {
            var metrics = (AnalysisMetrics) field("METRICS").get(null);
            long elapsed = metrics.nanos().getOrDefault(stage, 0L) / 1_000_000;
            assertTrue(metrics().getFirst().contains(" " + stage.name() + "_MS=" + elapsed + " "), metrics().toString());
        }

        @Override public void close() throws Exception {
            logs.close();
            for (var entry : saved.entrySet()) entry.getKey().set(null, entry.getValue());
            frozenInputs.clear();
            frozenInputs.addAll(frozenBefore);
            participants.clear();
            participants.addAll(participantsBefore);
            loader.close();
        }
    }

    private static final class Delegate {
        private final Set<Path> codeSources;
        private final Map<Path, String[]> allowedPrefixes = Map.of();
        private final Set<Path> validParentCodeSources = Set.of();
        Delegate(Path root) { codeSources = Set.of(root); }
    }

    private static final class FakeKnot extends URLClassLoader {
        private final Delegate delegate;
        volatile Function<String, URL> resolve;
        FakeKnot(Path root) {
            super(new URL[0], null);
            delegate = new Delegate(root);
        }
        public Object getDelegate() { return delegate; }
        public URL findResourceFwd(String name) { return resolve.apply(name); }
        Class<?> define(byte[] bytes, java.security.CodeSource source) {
            return defineClass("sample.Outer", bytes, 0, bytes.length, source);
        }
    }
}
