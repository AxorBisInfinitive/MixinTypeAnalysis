package love.crysh.mixinta.analysis;

import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.diagnostic.TypedOverwriteException;
import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.testsupport.BytecodeFixtures;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

import java.lang.reflect.InvocationTargetException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class TypedContainerTest {
    @Test
    void propagatesReturnedContainerThroughPrivateHelper() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                private static java.util.Queue<Long> build() {
                    java.util.Queue<Long> values = new java.util.ArrayDeque<>();
                    values.add(new sample.BlockPos(42).asLong());
                    return values;
                }
                private static java.util.Queue<Long> load() { return build(); }
                private static int lookup(long value) { return (int)value; }
                public static int run() { return lookup(load().poll()); }
                """, """
                @TypedOverwrite(method="load()Ljava/util/Queue;",
                    returns=@love.crysh.mixinta.anno.ReturnMigration(rules=SubjectMixin.class))
                private static java.util.Queue<sample.BlockPos> load() { return (java.util.Queue) build(); }
                @org.spongepowered.asm.mixin.Shadow
                private static native java.util.Queue<Long> build();
                @TypedOverwrite(method="lookup(J)I", parameters=@love.crysh.mixinta.anno.ParameterMigration(parameter=0, rules=SubjectMixin.class))
                private static int lookup(sample.BlockPos value) { return (int)value.value(); }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                    method="sample.BlockPos.asLong()J")
                public static sample.BlockPos keep(sample.BlockPos value) { return java.util.Objects.requireNonNull(value); }
                @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.READ)
                public static sample.BlockPos read(sample.BlockPos value) { return java.util.Objects.requireNonNull(value); }
                """, Map.of("sample.BlockPos",
                        "package sample; public record BlockPos(long value) { public long asLong() { return value; } }"));

        var output = fixture.transform();

        BytecodeFixtures.verify(output);
        var subject = ClassFiles.read(output.get("sample/Subject"));
        assertEquals("()Ljava/util/Queue<Lsample/BlockPos;>;",
                ClassFiles.findMethod(subject, "build", "()Ljava/util/Queue;").signature);
        assertEquals(42, BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("run").invoke(null));
    }

    @Test
    void propagatesReturnedContainerStorageFromAParameter() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                private static java.util.Queue<Long> load(java.util.Queue<Long> values) { return values; }
                public static int run() {
                    java.util.Queue<Long> values = new java.util.ArrayDeque<>();
                    values.add(new sample.BlockPos(42).asLong());
                    return load(values).size();
                }
                """, """
                @TypedOverwrite(method="load(Ljava/util/Queue;)Ljava/util/Queue;",
                    returns=@love.crysh.mixinta.anno.ReturnMigration(rules=SubjectMixin.class))
                private static java.util.Queue<sample.BlockPos> load(java.util.Queue<sample.BlockPos> values) { return values; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                    method="sample.BlockPos.asLong()J")
                public static sample.BlockPos keep(sample.BlockPos value) { return java.util.Objects.requireNonNull(value); }
                """, Map.of("sample.BlockPos",
                        "package sample; public record BlockPos(long value) { public long asLong() { return value; } }"));

        var output = fixture.transform();

        BytecodeFixtures.verify(output);
        var subject = ClassFiles.read(output.get("sample/Subject"));
        assertEquals("(Ljava/util/Queue<Lsample/BlockPos;>;)Ljava/util/Queue<Lsample/BlockPos;>;",
                ClassFiles.findMethod(subject, "load", "(Ljava/util/Queue;)Ljava/util/Queue;").signature);
        assertEquals(1, BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("run").invoke(null));
    }

    @Test
    void mergesContainerSignatureChangesAcrossParametersAndReturn() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                public static int sources;
                public static sample.BlockPos position(long value) { sources++; return new sample.BlockPos(value); }
                private static java.util.Queue<Long> choose(boolean flag, java.util.Queue<Long> left,
                        java.util.Queue<Long> right) { return flag ? left : right; }
                private static int lookup(long value) { return (int)value; }
                public static long run(boolean flag) {
                    java.util.Queue<Long> left = new java.util.ArrayDeque<>();
                    java.util.Queue<Long> right = new java.util.ArrayDeque<>();
                    left.add(position(12).asLong());
                    right.add(position(34).asLong());
                    return lookup(choose(flag, left, right).poll());
                }
                """, """
                @TypedOverwrite(method="choose(ZLjava/util/Queue;Ljava/util/Queue;)Ljava/util/Queue;",
                    returns=@love.crysh.mixinta.anno.ReturnMigration(rules=SubjectMixin.class))
                private static java.util.Queue<sample.BlockPos> choose(boolean flag, java.util.Queue<sample.BlockPos> left,
                        java.util.Queue<sample.BlockPos> right) { return flag ? left : right; }
                @TypedOverwrite(method="lookup(J)I", parameters=@love.crysh.mixinta.anno.ParameterMigration(parameter=0, rules=SubjectMixin.class))
                private static int lookup(sample.BlockPos value) { return (int)value.value(); }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                    method="sample.BlockPos.asLong()J")
                public static sample.BlockPos keep(sample.BlockPos value) { return java.util.Objects.requireNonNull(value); }
                @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.READ)
                public static sample.BlockPos read(sample.BlockPos value) { return java.util.Objects.requireNonNull(value); }
                """, Map.of("sample.BlockPos",
                        "package sample; public record BlockPos(long value) { public long asLong() { return value; } }"));

        var output = fixture.transform();

        BytecodeFixtures.verify(output);
        var subject = ClassFiles.read(output.get("sample/Subject"));
        assertEquals("(ZLjava/util/Queue<Lsample/BlockPos;>;Ljava/util/Queue<Lsample/BlockPos;>;)Ljava/util/Queue<Lsample/BlockPos;>;",
                ClassFiles.findMethod(subject, "choose", "(ZLjava/util/Queue;Ljava/util/Queue;)Ljava/util/Queue;").signature);
    }

    @Test
    void migratesContainerReturnedFromTypedOverwriteAndPreservesGenericSignatures() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                private static BlockPos position() { return new BlockPos(42); }
                private static java.util.Queue<Long> load() {
                    java.util.Queue<Long> values = new java.util.ArrayDeque<>();
                    values.add(position().asLong());
                    return values;
                }
                private static int lookup(long value) { return (int)value; }
                public static int run() {
                    java.util.Queue<Long> values = load();
                    return lookup(values.poll());
                }
                """, """
                @TypedOverwrite(method="load()Ljava/util/Queue;",
                    returns=@love.crysh.mixinta.anno.ReturnMigration(rules=SubjectMixin.class))
                private static java.util.Queue<BlockPos> load() {
                    java.util.Queue<BlockPos> values = new java.util.ArrayDeque<>();
                    values.add(new BlockPos(42));
                    return values;
                }
                @TypedOverwrite(method="lookup(J)I",
                    parameters=@love.crysh.mixinta.anno.ParameterMigration(parameter=0, rules=SubjectMixin.class))
                private static int lookup(BlockPos value) { return (int)value.value(); }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                    method="sample.BlockPos.asLong()J")
                public static BlockPos keep(BlockPos value) { return java.util.Objects.requireNonNull(value); }
                @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.READ)
                public static BlockPos read(BlockPos value) { return java.util.Objects.requireNonNull(value); }
                """, Map.of("sample.BlockPos",
                        "package sample; public record BlockPos(long value) { public long asLong() { return value; } }"));

        var preparation = fixture.prepare();
        var afterMixins = BytecodeFixtures.mergeForCoreTest(fixture, preparation);
        var subjectAfterMixins = ClassFiles.read(afterMixins.get("sample/Subject"));
        ClassFiles.findMethod(subjectAfterMixins, "load", "()Ljava/util/Queue;").signature = null;
        afterMixins.put("sample/Subject", ClassFiles.write(subjectAfterMixins));
        var output = preparation.analyze(afterMixins).apply();

        BytecodeFixtures.verify(output);
        var loader = BytecodeFixtures.loader(output);
        assertEquals(42, loader.loadClass("sample.Subject").getMethod("run").invoke(null));
        var subject = ClassFiles.read(output.get("sample/Subject"));
        assertEquals("()Ljava/util/Queue<Lsample/BlockPos;>;",
                ClassFiles.findMethod(subject, "load", "()Ljava/util/Queue;").signature);
        MethodNode run = ClassFiles.findMethod(subject, "run", "()I");
        assertTrue(Arrays.stream(run.instructions.toArray()).anyMatch(instruction -> instruction instanceof MethodInsnNode call
                && call.owner.equals("sample/Subject") && call.name.equals("lookup")
                && call.desc.equals("(Lsample/BlockPos;)I")));
        assertTrue(Arrays.stream(run.instructions.toArray()).noneMatch(instruction -> instruction instanceof MethodInsnNode call
                && call.owner.equals("java/lang/Long") && call.name.equals("longValue")));
    }

    @Test
    void rejectsReturnContainerExposedByPublicTargetMethod() {
        var fixture = BytecodeFixtures.fixture("""
                public static java.util.Queue<Long> load() { return new java.util.ArrayDeque<>(); }
                """, """
                @TypedOverwrite(method="load()Ljava/util/Queue;",
                    returns=@love.crysh.mixinta.anno.ReturnMigration(rules=SubjectMixin.class))
                public static java.util.Queue<BlockPos> load() { return new java.util.ArrayDeque<>(); }
                """, Map.of("sample.BlockPos", "package sample; public record BlockPos(long value) { }"));

        var failure = assertThrows(TypedOverwriteException.class, fixture::prepare);

        assertTrue(failure.diagnostics().stream().anyMatch(value -> value.code().equals("UNSUPPORTED_RETURN_CONTAINER_USE")));
    }

    @Test
    void rejectsSelectedContainerPassedToUnresolvedPublicMethodBoundary() {
        var fixture = BytecodeFixtures.fixture("""
                private static java.util.Queue<Long> load() {
                    java.util.Queue<Long> values = new java.util.ArrayDeque<>();
                    values.add(42L);
                    return values;
                }
                public static native void accept(java.util.Queue<Long> values);
                public static int run() {
                    java.util.Queue<Long> values = load();
                    accept(values);
                    return values.size();
                }
                """, """
                @TypedOverwrite(method="load()Ljava/util/Queue;",
                    returns=@love.crysh.mixinta.anno.ReturnMigration(rules=SubjectMixin.class))
                private static java.util.Queue<BlockPos> load() {
                    java.util.Queue<BlockPos> values = new java.util.ArrayDeque<>();
                    values.add(new BlockPos(42));
                    return values;
                }
                """, Map.of("sample.BlockPos", "package sample; public record BlockPos(long value) { }"));
        byte[] subjectBeforeAnalysis = fixture.originals().get("sample/Subject").clone();

        var failure = assertThrows(TypedOverwriteException.class, fixture::transform);

        assertTrue(failure.diagnostics().stream().anyMatch(value -> value.code().equals("UNSUPPORTED_RETURN_CONTAINER_USE")));
        assertArrayEquals(subjectBeforeAnalysis, fixture.originals().get("sample/Subject"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"public", "protected", ""})
    void rejectsSelectedContainerPassedAcrossEveryNonPrivateVisibilityBoundary(String visibility) {
        String boundary = visibility.isEmpty() ? "static" : visibility + " static";
        var fixture = BytecodeFixtures.fixture("""
                private static java.util.Queue<Long> load() {
                    java.util.Queue<Long> values = new java.util.ArrayDeque<>();
                    values.add(42L);
                    return values;
                }
                %s void accept(java.util.Queue<Long> values) { values.size(); }
                public static int run() {
                    java.util.Queue<Long> values = load();
                    accept(values);
                    return values.size();
                }
                """.formatted(boundary), """
                @TypedOverwrite(method="load()Ljava/util/Queue;",
                    returns=@love.crysh.mixinta.anno.ReturnMigration(rules=SubjectMixin.class))
                private static java.util.Queue<BlockPos> load() {
                    java.util.Queue<BlockPos> values = new java.util.ArrayDeque<>();
                    values.add(new BlockPos(42));
                    return values;
                }
                """, Map.of("sample.BlockPos", "package sample; public record BlockPos(long value) { }"));
        byte[] input = fixture.originals().get("sample/Subject").clone();

        TypedOverwriteException failure = assertThrows(TypedOverwriteException.class, fixture::transform);

        assertTrue(failure.diagnostics().stream().anyMatch(value -> value.code().equals("UNSUPPORTED_RETURN_CONTAINER_USE")));
        assertArrayEquals(input, fixture.originals().get("sample/Subject"));
    }

    @Test
    void allowsSelectedContainerPassedOnlyAcrossPrivateHelperBoundary() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                private static java.util.Queue<Long> load() {
                    java.util.Queue<Long> values = new java.util.ArrayDeque<>();
                    values.add(42L);
                    return values;
                }
                private static int consume(java.util.Queue<Long> values) { return values.size(); }
                public static int run() { return consume(load()); }
                """, """
                @TypedOverwrite(method="load()Ljava/util/Queue;",
                    returns=@love.crysh.mixinta.anno.ReturnMigration(rules=SubjectMixin.class))
                private static java.util.Queue<BlockPos> load() {
                    java.util.Queue<BlockPos> values = new java.util.ArrayDeque<>();
                    values.add(new BlockPos(42));
                    return values;
                }
                """, Map.of("sample.BlockPos", "package sample; public record BlockPos(long value) { }"));

        var output = fixture.transform();

        BytecodeFixtures.verify(output);
        assertEquals(1, BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("run").invoke(null));
    }

    @Test
    void rejectsReturnedStorageEscapingThroughNonPrivateHelperReturn() {
        var fixture = BytecodeFixtures.fixture("""
                private static java.util.Queue<Long> load() {
                    java.util.Queue<Long> values = new java.util.ArrayDeque<>();
                    values.add(42L);
                    return values;
                }
                public static java.util.Queue<Long> expose() { return load(); }
                public static int run() { return expose().size(); }
                """, """
                @TypedOverwrite(method="load()Ljava/util/Queue;",
                    returns=@love.crysh.mixinta.anno.ReturnMigration(rules=SubjectMixin.class))
                private static java.util.Queue<BlockPos> load() {
                    java.util.Queue<BlockPos> values = new java.util.ArrayDeque<>();
                    values.add(new BlockPos(42));
                    return values;
                }
                """, Map.of("sample.BlockPos", "package sample; public record BlockPos(long value) { }"));
        byte[] before = fixture.originals().get("sample/Subject").clone();

        TypedOverwriteException failure = assertThrows(TypedOverwriteException.class, fixture::transform);

        assertTrue(failure.diagnostics().stream().anyMatch(value -> value.code().equals("UNSUPPORTED_RETURN_CONTAINER_USE")
                && value.method().name().equals("expose")));
        assertArrayEquals(before, fixture.originals().get("sample/Subject"));
    }

    @Test
    void rejectsReturnedStoragePassedThroughInterfaceDispatch() {
        var fixture = BytecodeFixtures.fixture("""
                private interface Sink { void accept(java.util.Queue<Long> values); }
                private static java.util.Queue<Long> load() {
                    java.util.Queue<Long> values = new java.util.ArrayDeque<>();
                    values.add(42L);
                    return values;
                }
                private static void send(Sink sink) { sink.accept(load()); }
                public static int run() { send(values -> values.size()); return 1; }
                """, """
                @TypedOverwrite(method="load()Ljava/util/Queue;",
                    returns=@love.crysh.mixinta.anno.ReturnMigration(rules=SubjectMixin.class))
                private static java.util.Queue<BlockPos> load() {
                    java.util.Queue<BlockPos> values = new java.util.ArrayDeque<>();
                    values.add(new BlockPos(42));
                    return values;
                }
                """, Map.of("sample.BlockPos", "package sample; public record BlockPos(long value) { }"));
        byte[] before = fixture.originals().get("sample/Subject").clone();

        TypedOverwriteException failure = assertThrows(TypedOverwriteException.class, fixture::transform);

        assertTrue(failure.diagnostics().stream().anyMatch(value -> value.code().equals("UNSUPPORTED_RETURN_CONTAINER_USE")
                || value.code().equals("UNRESOLVED_RETURN_CONTAINER")));
        assertArrayEquals(before, fixture.originals().get("sample/Subject"));
    }

    @Test
    void propagatesReturnedStorageThroughRecursivePrivateHelper() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                private static java.util.Queue<Long> recurse(java.util.Queue<Long> values, int depth) {
                    return depth == 0 ? values : recurse(values, depth - 1);
                }
                private static java.util.Queue<Long> load() {
                    java.util.Queue<Long> values = new java.util.ArrayDeque<>();
                    values.add(42L);
                    return recurse(values, 3);
                }
                public static int run() { return load().size(); }
                """, """
                @TypedOverwrite(method="load()Ljava/util/Queue;",
                    returns=@love.crysh.mixinta.anno.ReturnMigration(rules=SubjectMixin.class))
                private static java.util.Queue<BlockPos> load() {
                    java.util.Queue<BlockPos> values = new java.util.ArrayDeque<>();
                    values.add(new BlockPos(42));
                    return recurse(values, 3);
                }
                @org.spongepowered.asm.mixin.Shadow
                private static native java.util.Queue recurse(java.util.Queue values, int depth);
                """, Map.of("sample.BlockPos", "package sample; public record BlockPos(long value) { }"));

        var output = fixture.transform();

        BytecodeFixtures.verify(output);
        var subject = ClassFiles.read(output.get("sample/Subject"));
        assertEquals("(Ljava/util/Queue<Lsample/BlockPos;>;I)Ljava/util/Queue<Lsample/BlockPos;>;",
                ClassFiles.findMethod(subject, "recurse", "(Ljava/util/Queue;I)Ljava/util/Queue;").signature);
        assertEquals(1, BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("run").invoke(null));
    }

    @Test
    void rejectsUnknownSourceMergedWithReturnedStorage() {
        var fixture = BytecodeFixtures.fixture("""
                private static native java.util.Queue<Long> unknown();
                private static java.util.Queue<Long> load(boolean flag) {
                    java.util.Queue<Long> values = new java.util.ArrayDeque<>();
                    values.add(42L);
                    return flag ? values : unknown();
                }
                """, """
                @TypedOverwrite(method="load(Z)Ljava/util/Queue;",
                    returns=@love.crysh.mixinta.anno.ReturnMigration(rules=SubjectMixin.class))
                private static java.util.Queue<BlockPos> load(boolean flag) {
                    java.util.Queue<BlockPos> values = new java.util.ArrayDeque<>();
                    values.add(new BlockPos(42));
                    return flag ? values : (java.util.Queue<BlockPos>) (java.util.Queue<?>) unknown();
                }
                @org.spongepowered.asm.mixin.Shadow
                private static native java.util.Queue<Long> unknown();
                """, Map.of("sample.BlockPos", "package sample; public record BlockPos(long value) { }"));

        var failure = assertThrows(TypedOverwriteException.class, fixture::transform);

        assertTrue(failure.diagnostics().stream().anyMatch(value -> value.code().equals("UNRESOLVED_RETURN_CONTAINER")));
    }

    @Test
    void preservesNullBranchWhenMigratingReturnedContainer() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                private static java.util.Queue<Long> load(boolean flag) {
                    java.util.Queue<Long> values = new java.util.ArrayDeque<>();
                    values.add(42L);
                    return flag ? values : null;
                }
                public static int run(boolean flag) {
                    java.util.Queue<Long> values = load(flag);
                    return values == null ? -1 : values.size();
                }
                """, """
                @TypedOverwrite(method="load(Z)Ljava/util/Queue;",
                    returns=@love.crysh.mixinta.anno.ReturnMigration(rules=SubjectMixin.class))
                private static java.util.Queue<BlockPos> load(boolean flag) {
                    java.util.Queue<BlockPos> values = new java.util.ArrayDeque<>();
                    values.add(new BlockPos(42));
                    return flag ? values : null;
                }
                """, Map.of("sample.BlockPos", "package sample; public record BlockPos(long value) { }"));

        var output = fixture.transform();

        BytecodeFixtures.verify(output);
        var subject = BytecodeFixtures.loader(output).loadClass("sample.Subject");
        assertEquals(1, subject.getMethod("run", boolean.class).invoke(null, true));
        assertEquals(-1, subject.getMethod("run", boolean.class).invoke(null, false));
    }

    @Test
    void reportsMissingSourceForOldRepresentationWrittenToReturnedContainer() {
        var fixture = BytecodeFixtures.fixture("""
                private static java.util.Queue<Long> load() {
                    java.util.Queue<Long> values = new java.util.ArrayDeque<>();
                    values.add(42L);
                    return values;
                }
                """, """
                @TypedOverwrite(method="load()Ljava/util/Queue;",
                    returns=@love.crysh.mixinta.anno.ReturnMigration(rules=SubjectMixin.class))
                private static java.util.Queue<BlockPos> load() {
                    java.util.Queue values = new java.util.ArrayDeque();
                    values.add(42L);
                    return values;
                }
                @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.READ)
                public static BlockPos read(BlockPos value) { return java.util.Objects.requireNonNull(value); }
                """, Map.of("sample.BlockPos", "package sample; public record BlockPos(long value) { }"));

        var failure = assertThrows(TypedOverwriteException.class, fixture::transform);

        assertTrue(failure.diagnostics().stream().anyMatch(value -> value.code().equals("MISSING_PRODUCER_RULE")));
    }

    @Test
    void rejectsUnknownObservationOfReturnedContainer() {
        var fixture = BytecodeFixtures.fixture("""
                private static java.util.Queue<Long> load() {
                    java.util.Queue<Long> values = new java.util.ArrayDeque<>();
                    values.add(42L);
                    values.contains(42L);
                    return values;
                }
                """, """
                @TypedOverwrite(method="load()Ljava/util/Queue;",
                    returns=@love.crysh.mixinta.anno.ReturnMigration(rules=SubjectMixin.class))
                private static java.util.Queue<BlockPos> load() {
                    java.util.Queue values = new java.util.ArrayDeque();
                    values.add(new BlockPos(42));
                    values.contains(42L);
                    return values;
                }
                @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.READ)
                public static BlockPos read(BlockPos value) { return java.util.Objects.requireNonNull(value); }
                """, Map.of("sample.BlockPos", "package sample; public record BlockPos(long value) { }"));

        var failure = assertThrows(TypedOverwriteException.class, fixture::transform);

        assertTrue(failure.diagnostics().stream().anyMatch(value -> value.code().equals("UNKNOWN_CONTAINER_USE")));
    }

    @Test
    void reportsUnavailableReturnContainerSignatureWhenTheGenericElementIsMissing() {
        var fixture = BytecodeFixtures.fixture("""
                private static java.util.Queue load() { return new java.util.ArrayDeque(); }
                """, """
                @TypedOverwrite(method="load()Ljava/util/Queue;",
                    returns=@love.crysh.mixinta.anno.ReturnMigration(rules=SubjectMixin.class))
                private static java.util.Queue load() { return new java.util.ArrayDeque(); }
                """, Map.of("sample.BlockPos", "package sample; public record BlockPos(long value) { }"));

        var failure = assertThrows(TypedOverwriteException.class, fixture::prepare);

        assertTrue(failure.diagnostics().stream().anyMatch(value -> value.code().equals("RETURN_CONTAINER_SIGNATURE_UNAVAILABLE")));
    }

    @Test
    void identifiesWhichReturnSignatureIsUnavailable() {
        var originalFixture = returnSignatureFixture();
        var originals = new java.util.LinkedHashMap<>(originalFixture.originals());
        var original = ClassFiles.read(originals.get("sample/Subject"));
        ClassFiles.findMethod(original, "load", "()Ljava/util/Queue;").signature = null;
        originals.put("sample/Subject", ClassFiles.write(original));
        Map<String, byte[]> originalInput = ClassFiles.snapshot(originals);

        var originalFailure = assertThrows(TypedOverwriteException.class,
                () -> new BytecodeFixtures.Fixture(originals, originalFixture.mixins()).prepare());
        var originalDiagnostic = originalFailure.diagnostics().stream()
                .filter(value -> value.code().equals("RETURN_CONTAINER_SIGNATURE_UNAVAILABLE")).findFirst().orElseThrow();
        assertTrue(originalDiagnostic.message().contains("Original target method"));
        assertEquals(List.of(new MethodKey("sample/Subject", "load", "()Ljava/util/Queue;")),
                originalDiagnostic.signatureContext().targetMethods());
        assertEquals(List.of(new MethodKey("sample/SubjectMixin", "load", "()Ljava/util/Queue;")),
                originalDiagnostic.signatureContext().implementationMethods());
        assertEquals(love.crysh.mixinta.diagnostic.SignatureDiagnosticContext.SignatureSource.ORIGINAL_TARGET,
                originalDiagnostic.signatureContext().signatureSource());
        assertTrue(originalFailure.format(love.crysh.mixinta.diagnostic.DiagnosticVerbosity.NORMAL).contains("Signature:"));
        assertTrue(originalFailure.format(love.crysh.mixinta.diagnostic.DiagnosticVerbosity.VERBOSE)
                .contains("Signature source: original target"));
        originalInput.forEach((name, bytes) -> assertArrayEquals(bytes, originals.get(name)));

        var implementationFixture = returnSignatureFixture();
        var mixins = new java.util.LinkedHashMap<>(implementationFixture.mixins());
        var mixin = ClassFiles.read(mixins.get("sample/SubjectMixin"));
        ClassFiles.findMethod(mixin, "load", "()Ljava/util/Queue;").signature = null;
        mixins.put("sample/SubjectMixin", ClassFiles.write(mixin));
        Map<String, byte[]> implementationInput = ClassFiles.snapshot(mixins);

        var implementationFailure = assertThrows(TypedOverwriteException.class,
                () -> new BytecodeFixtures.Fixture(implementationFixture.originals(), mixins).prepare());
        var implementationDiagnostic = implementationFailure.diagnostics().stream()
                .filter(value -> value.code().equals("RETURN_CONTAINER_SIGNATURE_UNAVAILABLE")).findFirst().orElseThrow();
        assertTrue(implementationDiagnostic.message().contains("Mixin implementation"));
        assertEquals(love.crysh.mixinta.diagnostic.SignatureDiagnosticContext.SignatureSource.FROZEN_MIXIN_IMPLEMENTATION,
                implementationDiagnostic.signatureContext().signatureSource());
        assertTrue(implementationFailure.format(love.crysh.mixinta.diagnostic.DiagnosticVerbosity.VERBOSE)
                .contains("Signature source: frozen Mixin implementation"));
        implementationInput.forEach((name, bytes) -> assertArrayEquals(bytes, mixins.get(name)));
    }

    static Stream<String> sequentialOperations() {
        return Stream.of(
                "java.util.Queue<Long> q = new java.util.ArrayDeque<>(4); q.offer(position(12).asLong()); return lookup(q.poll());",
                "java.util.ArrayDeque<Long> q = new java.util.ArrayDeque<>(); q.add(position(12).asLong()); return lookup(q.peek()) + lookup(q.remove());",
                "java.util.Deque<Long> q = new java.util.LinkedList<>(); q.push(position(12).asLong()); return lookup(q.element()) + lookup(q.pop());",
                "java.util.Deque<Long> q = new java.util.ArrayDeque<>(); q.offerFirst(position(12).asLong()); q.offerLast(position(3).asLong()); return lookup(q.peekFirst()) + lookup(q.peekLast()) + lookup(q.pollFirst()) + lookup(q.pollLast());",
                "java.util.LinkedList<Long> q = new java.util.LinkedList<>(); q.addFirst(position(12).asLong()); q.addLast(position(3).asLong()); return lookup(q.getFirst()) + lookup(q.getLast()) + lookup(q.removeFirst()) + lookup(q.removeLast());",
                "java.util.List<Long> q = new java.util.ArrayList<>(4); q.add(position(12).asLong()); q.add(0, position(3).asLong()); return lookup(q.get(0)) + lookup(q.remove(1));",
                "java.util.ArrayList<Long> q = new java.util.ArrayList<>(); q.add(position(12).asLong()); return lookup(q.get(0)) + lookup(q.remove(0));",
                "java.util.List<Long> q = new java.util.LinkedList<>(); q.add(position(12).asLong()); long previous = q.set(0, position(3).asLong()); return lookup(previous) + lookup(q.get(0));",
                "java.util.List<Long> q = new java.util.ArrayList<>(); q.add(position(12).asLong()); q.set(0, position(3).asLong()); return lookup(q.get(0));",
                "java.util.Queue<Long> q = new java.util.ArrayDeque<>(); q.add(position(12).asLong()); int size = q.size(); boolean empty = q.isEmpty(); return lookup(q.poll()) + size + (empty ? 1 : 0);",
                "java.util.Queue<Long> q = new java.util.ArrayDeque<>(); q.add(position(12).asLong()); q.clear(); if (flag) q.add(position(3).asLong()); return lookup(q.poll());",
                "java.util.List<Long> q = new java.util.ArrayList<>(); q.add(position(12).asLong()); q.clear(); if (flag) q.add(position(3).asLong()); return lookup(q.get(0));",
                "java.util.Queue<Long> q = new java.util.LinkedList<>(); q.add(flag ? position(12).asLong() : null); return lookup(q.poll());",
                "java.util.Queue<Long> q = new java.util.ArrayDeque<>(); q.add(flag ? position(12).asLong() : null); return lookup(q.poll());",
                "java.util.Queue<Long> q = new java.util.ArrayDeque<>(); if (flag) q.add(position(12).asLong()); return lookup(q.remove());",
                "java.util.Deque<Long> q = new java.util.ArrayDeque<>(); if (flag) q.push(position(12).asLong()); return lookup(q.pop());",
                "java.util.Queue<Long> q = new java.util.ArrayDeque<>(); if (flag) q.add(position(12).asLong()); return lookup(q.element());"
        );
    }

    @ParameterizedTest
    @MethodSource("sequentialOperations")
    void preservesSequentialOperationResultsExceptionsAndSourceEvaluations(String body) throws Exception {
        var fixture = fixture(body);
        var output = fixture.transform();
        BytecodeFixtures.verify(output);
        assertEquivalent(fixture.originals(), output);
        MethodNode run = run(output);
        assertEquals(0, longCalls(run, "valueOf"));
        assertEquals(0, longCalls(run, "longValue"));
        assertTrue(Arrays.stream(run.instructions.toArray()).anyMatch(instruction -> instruction instanceof TypeInsnNode cast
                && cast.getOpcode() == Opcodes.CHECKCAST && cast.desc.equals("sample/BlockPos")));
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")),
                "lookup", "(Lsample/BlockPos;)I"));
    }

    @Test
    void keepsIndependentStorageAndMigratesMergedReceiverAliases() throws Exception {
        var fixture = fixture("""
                java.util.Queue<Long> first = new java.util.ArrayDeque<>();
                java.util.Queue<Long> second = new java.util.LinkedList<>();
                java.util.Queue<Long> unrelated = new java.util.ArrayDeque<>();
                unrelated.add(7L);
                java.util.Queue<Long> alias = flag ? first : second;
                alias.add(position(12).asLong());
                return lookup(alias.poll()) + unrelated.poll();
                """);
        var output = fixture.transform();
        BytecodeFixtures.verify(output);
        assertEquivalent(fixture.originals(), output);
        assertEquals(1, longCalls(run(output), "valueOf"));
        assertEquals(1, longCalls(run(output), "longValue"));
    }

    @Test
    void expandsSharedReadDemandAcrossAllPossibleReceivers() throws Exception {
        var fixture = fixture("""
                java.util.Queue<Long> first = new java.util.ArrayDeque<>();
                java.util.Queue<Long> second = new java.util.ArrayDeque<>();
                first.add(position(12).asLong());
                second.add(position(3).asLong());
                int value = lookup(first.peek());
                java.util.Queue<Long> alias = flag ? first : second;
                return value + legacy(alias.poll());
                """);
        var output = fixture.transform();
        BytecodeFixtures.verify(output);
        assertEquivalent(fixture.originals(), output);
        assertEquals(0, longCalls(run(output), "valueOf"));
    }

    @Test
    void containerNullReceiverKeepsItsException() throws Exception {
        var fixture = fixture("""
                java.util.Queue<Long> queue = flag ? new java.util.ArrayDeque<>() : null;
                queue.add(position(12).asLong());
                return lookup(queue.poll());
                """);
        var output = fixture.transform();
        BytecodeFixtures.verify(output);
        assertEquivalent(fixture.originals(), output);
    }

    @Test
    void rejectsUnknownElementObservationWithoutChangingInput() {
        var fixture = fixture("""
                java.util.Queue<Long> queue = new java.util.ArrayDeque<>();
                queue.add(position(12).asLong());
                boolean contains = queue.contains(12L);
                return lookup(queue.poll()) + (contains ? 1 : 0);
                """);
        Map<String, byte[]> before = ClassFiles.snapshot(fixture.originals());
        var failure = assertThrows(TypedOverwriteException.class, fixture::transform);
        assertTrue(failure.diagnostics().stream().anyMatch(value -> value.code().equals("UNKNOWN_CONTAINER_USE")));
        before.forEach((name, bytes) -> assertArrayEquals(bytes, fixture.originals().get(name)));
    }

    @Test
    void retainsUnknownOriginsInMergedContainerReceivers() {
        var fixture = fixture("""
                java.util.Queue<Long> first = new java.util.ArrayDeque<>();
                first.add(position(12).asLong());
                java.util.Queue<Long> alias = flag ? first : external();
                return lookup(alias.poll());
                """);
        var failure = assertThrows(TypedOverwriteException.class, fixture::transform);
        assertTrue(failure.diagnostics().stream().anyMatch(value -> value.code().equals("UNRESOLVED_CONTAINER")));
    }

    static BytecodeFixtures.Fixture fixture(String body) {
        return fixture(body, "");
    }

    static BytecodeFixtures.Fixture fixture(String body, String members) {
        return BytecodeFixtures.fixture("""
                public static int sources;
                public static BlockPos position(long value) { sources++; return new BlockPos(value); }
                public static native java.util.Queue<Long> external();
                public static int lookup(long value) { return (int)value; }
                public static long legacy(long value) { return value; }
                public static long run(boolean flag) {
                """ + body + "}" + members, """
                @TypedOverwrite(method="lookup(J)I", parameters=@love.crysh.mixinta.anno.ParameterMigration(parameter=0, rules=SubjectMixin.class))
                public static int lookup(BlockPos value) { return (int)value.value(); }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE, method="sample.BlockPos.asLong()J")
                public static BlockPos keep(BlockPos value) { return java.util.Objects.requireNonNull(value); }
                @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.READ)
                public static BlockPos read(BlockPos value) { return java.util.Objects.requireNonNull(value); }
                @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.ENCODE)
                public static long encode(BlockPos value) { return value.value(); }
                """, Map.of("sample.BlockPos", "package sample; public record BlockPos(long value) { public long asLong() { return value; } }"));
    }

    static MethodNode run(Map<String, byte[]> classes) {
        return ClassFiles.findMethod(ClassFiles.read(classes.get("sample/Subject")), "run", "(Z)J");
    }

    private static long longCalls(MethodNode method, String name) {
        return Arrays.stream(method.instructions.toArray()).filter(instruction -> instruction instanceof MethodInsnNode call
                && call.owner.equals("java/lang/Long") && call.name.equals(name)).count();
    }

    static void assertEquivalent(Map<String, byte[]> original, Map<String, byte[]> output) throws Exception {
        for (boolean flag : new boolean[]{true, false}) {
            assertEquals(execute(original, flag), execute(output, flag));
        }
    }

    private record Outcome(Object value, String exception, int sources) {
    }

    private static Outcome execute(Map<String, byte[]> classes, boolean flag) throws Exception {
        Class<?> subject = BytecodeFixtures.loader(classes).loadClass("sample.Subject");
        try {
            Object value = subject.getMethod("run", boolean.class).invoke(null, flag);
            return new Outcome(value, "", subject.getField("sources").getInt(null));
        } catch (InvocationTargetException failure) {
            return new Outcome(null, failure.getCause().getClass().getName(), subject.getField("sources").getInt(null));
        }
    }

    private static BytecodeFixtures.Fixture returnSignatureFixture() {
        return BytecodeFixtures.fixture("""
                private static java.util.Queue<Long> load() { return new java.util.ArrayDeque<>(); }
                """, """
                @TypedOverwrite(method="load()Ljava/util/Queue;",
                    returns=@love.crysh.mixinta.anno.ReturnMigration(rules=SubjectMixin.class))
                private static java.util.Queue<sample.BlockPos> load() { return new java.util.ArrayDeque<>(); }
                """, Map.of("sample.BlockPos", "package sample; public record BlockPos(long value) { }"));
    }
}
