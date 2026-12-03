package love.crysh.mixinta.analysis;

import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.diagnostic.TypedOverwriteException;
import love.crysh.mixinta.testsupport.BytecodeFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TypedRewriteRecursiveContainerTest {
    private static final String ROOT = """
            @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(J)J", recursion=true, remap=false)
            public static Pos run(Pos value) { return null; }
            @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.READ)
            private static Pos read(Pos value) { return java.util.Objects.requireNonNull(value); }
            @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ENCODE)
            private static long encode(Pos value) { return value.value(); }
            """;
    private static final String LIST = """
            java.util.List<Long> values = new java.util.ArrayList<>();
            values.add(value);
            """;

    private static Map<String, String> types(String worker) {
        return Map.of("sample.Pos", "package sample; public record Pos(long value) {}",
                "sample.Worker", "package sample; public class Worker { " + worker + " }");
    }

    @Test
    void preservesReferenceAssignmentsDuringNumericMigration() throws Exception {
        var output = BytecodeFixtures.fixture("""
                public static int run(int value, String label, String[] labels) {
                    Worker.accept(label, labels, null, value);
                    return value;
                }
                """, """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(ILjava/lang/String;[Ljava/lang/String;)I", recursion=true, remap=false)
                public static double run(double value, String label, String[] labels) { return 0; }
                """, Map.of("sample.Worker", """
                package sample; public class Worker {
                    public static void accept(Object label, Object[] labels, String missing, double value) {
                        if (!label.equals("test") || labels.length != 1 || missing != null || value != 3.5d) throw new AssertionError();
                    }
                }
                """)).transform();
        BytecodeFixtures.verify(output);
        assertEquals(3.5d, BytecodeFixtures.loader(output).loadClass("sample.Subject")
                .getMethod("run", double.class, String.class, String[].class)
                .invoke(null, 3.5d, "test", new String[]{"value"}));
    }

    @Test
    void propagatesAListReadIntoARecursiveHelper() throws Exception {
        var output = BytecodeFixtures.fixture("public static long run(long value) { " + LIST
                + " return Worker.keep(values.get(0)); }", ROOT,
                types("public static long keep(long value) { return value; }")).transform();
        assertReferenceResult(output);
    }

    @Test
    void propagatesThroughAListInsideASyntheticHelper() throws Exception {
        var output = BytecodeFixtures.fixture("public static long run(long value) { return Worker.keep(value); }", ROOT,
                types("public static long keep(long value) { " + LIST + " return values.get(0); }")).transform();
        assertReferenceResult(output);
    }

    @Test
    void reportsTheReadRuleAtTheOriginalContainerLocation() {
        var fixture = BytecodeFixtures.fixture("public static long run(long value) { " + LIST
                + " return Worker.keep(values.get(0)); }",
                ROOT.replace("@love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.READ)", ""),
                types("public static long keep(long value) { return value; }"));
        var failure = assertThrows(TypedOverwriteException.class, fixture::transform);
        assertTrue(failure.diagnostics().stream().anyMatch(issue -> issue.code().equals("MISSING_READ_RULE")), failure.getMessage());
        assertTrue(failure.diagnostics().stream().noneMatch(issue -> issue.code().equals("RECURSIVE_ANALYSIS_DID_NOT_CONVERGE")), failure.getMessage());
    }

    @Test
    void propagatesNumericElementsIntoARecursiveHelper() throws Exception {
        var output = BytecodeFixtures.fixture("""
                public static int run(int value) {
                    java.util.List<Integer> values = new java.util.ArrayList<>();
                    values.add(value);
                    return Worker.half(values.get(0));
                }
                """, """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(I)I", recursion=true, remap=false)
                public static double run(double value) { return 0; }
                """, Map.of("sample.Worker", "package sample; public class Worker { public static int half(int value) { return value / 2; } }")).transform();
        BytecodeFixtures.verify(output);
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Worker")), "half", "(D)D"));
        assertEquals(1.75d, BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("run", double.class).invoke(null, 3.5d));
    }

    @ParameterizedTest
    @ValueSource(strings = {"queue", "map"})
    void propagatesNumericElementsThroughOtherStorageChannels(String container) throws Exception {
        String storage = container.equals("queue") ? """
                java.util.Queue<Integer> values = new java.util.ArrayDeque<>();
                values.add(value);
                return Worker.half(values.remove());
                """ : """
                java.util.Map<String,Integer> values = new java.util.HashMap<>();
                values.put("key",value);
                return Worker.half(values.get("key"));
                """;
        var output = BytecodeFixtures.fixture("public static int run(int value) { " + storage + " }", """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(I)I", recursion=true, remap=false)
                public static double run(double value) { return 0; }
                """, Map.of("sample.Worker", "package sample; public class Worker { public static int half(int value) { return value / 2; } }")).transform();
        BytecodeFixtures.verify(output);
        assertEquals(1.75d, BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("run", double.class).invoke(null, 3.5d));
    }

    @Test
    void sharesArgumentStorageForReferenceEncodingNumericCastsAndOrdinaryReferences() throws Exception {
        var output = BytecodeFixtures.fixture("""
                public static String run(long value,int radix,String label) { return Worker.render(value,radix,label); }
                """, """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(JILjava/lang/String;)Ljava/lang/String;", remap=false)
                public static String run(Pos value,double radix,String label) { return null; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ENCODE)
                private static long encode(Pos value) { return value.value(); }
                """, types("public static String render(long value,int radix,Object label) { return label + Long.toString(value,radix); }")).transform();
        BytecodeFixtures.verify(output);
        ClassLoader loader = BytecodeFixtures.loader(output);
        Class<?> pos = loader.loadClass("sample.Pos");
        assertEquals("value=1f", loader.loadClass("sample.Subject").getMethod("run",pos,double.class,String.class)
                .invoke(null,pos.getConstructor(long.class).newInstance(31L),16.9d,"value="));
    }

    @Test
    void rewritesAnEqualDescriptorConsumerReachedThroughSharedStorage() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                public static String observed;
                public static long run(long value) {
                """ + LIST + """
                    consume(values);
                    return value;
                }
                private static void consume(java.util.List<Long> values) {
                    observed = Long.toString(values.get(0));
                }
                """, ROOT, types(""));
        var prepared = fixture.prepare();
        var plan = prepared.analyze(BytecodeFixtures.mergeForCoreTest(fixture, prepared));
        assertTrue(plan.retiredMethods().stream().noneMatch(method -> method.name().equals("consume")));
        var output = plan.apply();
        BytecodeFixtures.verify(output);
        var consume = ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")), "consume", "(Ljava/util/List;)V");
        assertNotNull(consume);
        assertEquals("(Ljava/util/List<Lsample/Pos;>;)V", consume.signature);
        ClassLoader loader = BytecodeFixtures.loader(output);
        Class<?> pos = loader.loadClass("sample.Pos");
        Object value = pos.getConstructor(long.class).newInstance(17L);
        Class<?> subject = loader.loadClass("sample.Subject");
        assertEquals(value, subject.getMethod("run", pos).invoke(null, value));
        assertEquals("17", subject.getField("observed").get(null));
        assertEquals(output.keySet(), plan.apply().keySet());
        output.forEach((name, bytes) -> assertArrayEquals(bytes, plan.apply().get(name)));
    }

    @Test
    void propagatesAContainerArgumentIntoTheCalleeReturn() throws Exception {
        var output = BytecodeFixtures.fixture("public static long run(long value) { " + LIST
                + " return keep(values); } private static long keep(java.util.List<Long> values) { return values.get(0); }",
                ROOT, types("" )).transform();
        BytecodeFixtures.verify(output);
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")), "keep", "(Ljava/util/List;)Lsample/Pos;"));
        ClassLoader loader = BytecodeFixtures.loader(output);
        Class<?> pos = loader.loadClass("sample.Pos");
        Object value = pos.getConstructor(long.class).newInstance(17L);
        assertEquals(value, loader.loadClass("sample.Subject").getMethod("run", pos).invoke(null, value));
    }

    @Test
    void propagatesAReturnOnlyDemandBackThroughACalleeContainerRead() throws Exception {
        var output = BytecodeFixtures.fixture("""
                public static long run() {
                    java.util.List<Long> values = new java.util.ArrayList<>();
                    values.add(new Pos(17).packed());
                    return consume(values);
                }
                private static long consume(java.util.List<Long> values) { return values.get(0); }
                """, """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run()J", recursion=true, remap=false)
                public static Pos run() { return null; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,method="sample.Pos.packed()J")
                private static Pos keep(Pos value) { return value; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.READ)
                private static Pos read(Pos value) { return java.util.Objects.requireNonNull(value); }
                """, Map.of("sample.Pos", "package sample; public record Pos(long value) { public long packed() { return value; } }")).transform();
        BytecodeFixtures.verify(output);
        assertEquals("(Ljava/util/List<Lsample/Pos;>;)Lsample/Pos;",
                ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")),"consume","(Ljava/util/List;)Lsample/Pos;").signature);
        Object value = BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("run").invoke(null);
        assertEquals(17L, value.getClass().getMethod("value").invoke(value));
    }

    @Test
    void requiresAProducerForAReturnOnlyContainerDemand() {
        var fixture = BytecodeFixtures.fixture("""
                public static long run() {
                    java.util.List<Long> values = new java.util.ArrayList<>();
                    values.add(0L);
                    return consume(values);
                }
                private static long consume(java.util.List<Long> values) { return values.get(0); }
                """, """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run()J", recursion=true, remap=false)
                public static Pos run() { return null; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.READ)
                private static Pos read(Pos value) { return java.util.Objects.requireNonNull(value); }
                """, types(""));
        var failure = assertThrows(TypedOverwriteException.class, fixture::transform);
        assertTrue(failure.diagnostics().stream().anyMatch(issue -> issue.code().equals("MISSING_PRODUCER_RULE")), failure.getMessage());
    }

    @Test
    void propagatesNumericStorageIntoAnUnchangedContainerParameter() throws Exception {
        var output = BytecodeFixtures.fixture("""
                public static int run(int value) {
                    java.util.List<Integer> values = new java.util.ArrayList<>();
                    values.add(value);
                    return half(values);
                }
                private static int half(java.util.List<Integer> values) { return values.get(0) / 2; }
                """, """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(I)I", recursion=true, remap=false)
                public static double run(double value) { return 0; }
                """, Map.of()).transform();
        BytecodeFixtures.verify(output);
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")), "half", "(Ljava/util/List;)D"));
        assertEquals(1.75d, BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("run", double.class).invoke(null, 3.5d));
    }

    @Test
    void rejectsAnUnprovenWriteThroughAnAlias() {
        var fixture = BytecodeFixtures.fixture("public static long run(long value) { " + LIST
                + " java.util.List<Long> alias=values; alias.add(0L); return Worker.keep(values.get(0)); }", ROOT,
                types("public static long keep(long value) { return value; }"));
        var failure = assertThrows(TypedOverwriteException.class, fixture::transform);
        assertTrue(failure.diagnostics().stream().anyMatch(issue -> issue.code().equals("MISSING_PRODUCER_RULE")), failure.getMessage());
    }

    @Test
    void propagatesAQueueReadIntoARecursiveHelper() throws Exception {
        var output = BytecodeFixtures.fixture("""
                public static long run(long value) {
                    java.util.Queue<Long> values = new java.util.ArrayDeque<>();
                    values.add(value);
                    return Worker.keep(values.remove());
                }
                """, ROOT, types("public static long keep(long value) { return value; }")).transform();
        assertReferenceValue(output);
    }

    @Test
    void migratesMapValuesWhilePreservingKeys() throws Exception {
        var output = BytecodeFixtures.fixture("""
                public static long run(long value) {
                    java.util.Map<String,Long> values = new java.util.HashMap<>();
                    values.put("key",value);
                    return Worker.keep(values.get("key"));
                }
                """, ROOT, types("public static long keep(long value) { return value; }")).transform();
        assertReferenceValue(output);
        assertTrue(ClassFiles.read(output.get("sample/Subject")).methods.stream()
                .filter(method -> method.localVariables != null).flatMap(method -> method.localVariables.stream())
                .anyMatch(local -> "Ljava/util/Map<Ljava/lang/String;Lsample/Pos;>;".equals(local.signature)));
    }

    @Test
    void propagatesThroughACustomContainerContract() throws Exception {
        var sources = new java.util.LinkedHashMap<>(types("public static long keep(long value) { return value; }"));
        sources.put("sample.Box", """
                package sample; public final class Box<T> {
                    private T value;
                    public Box() {}
                    public void put(T value) { this.value = value; }
                    public T get() { return value; }
                }
                """);
        var fixture = BytecodeFixtures.fixture("""
                public static long run(long value) {
                    Box<Long> values = new Box<>();
                    values.put(value);
                    return Worker.keep(values.get());
                }
                """, ROOT, sources);
        String contracts = """
                @love.crysh.mixinta.anno.ContainerRule(method="sample.Box.<init>()V", operation=love.crysh.mixinta.anno.ContainerRule.Operation.ALLOCATE)
                @love.crysh.mixinta.anno.ContainerRule(method="sample.Box.put(Ljava/lang/Object;)V", operation=love.crysh.mixinta.anno.ContainerRule.Operation.WRITE, parameter=0)
                @love.crysh.mixinta.anno.ContainerRule(method="sample.Box.get()Ljava/lang/Object;", operation=love.crysh.mixinta.anno.ContainerRule.Operation.READ)
                """;
        var mixins = new java.util.LinkedHashMap<>(fixture.mixins());
        var mixin = ClassFiles.read(mixins.get("sample/SubjectMixin"));
        var annotated = BytecodeFixtures.compile(Map.of("sample.Contracts", "package sample; " + contracts + " public class Contracts {}"));
        var annotations = ClassFiles.read(annotated.get("sample/Contracts")).visibleAnnotations;
        if (mixin.visibleAnnotations == null) mixin.visibleAnnotations = new java.util.ArrayList<>();
        mixin.visibleAnnotations.addAll(annotations);
        mixins.put(mixin.name, ClassFiles.write(mixin));
        assertReferenceValue(new BytecodeFixtures.Fixture(fixture.originals(), mixins).transform());
    }

    @Test
    void retainsOriginalEvidenceAndInputAfterAMissingNestedRead() {
        var fixture = BytecodeFixtures.fixture("public static long run(long value) { return Worker.keep(value); }",
                ROOT.replace("@love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.READ)", ""),
                types("public static long keep(long value) { " + LIST + " return values.get(0); }"));
        var before = ClassFiles.snapshot(fixture.originals());
        var failure = assertThrows(TypedOverwriteException.class, fixture::transform);
        var issue = failure.diagnostics().stream().filter(value -> value.code().equals("MISSING_READ_RULE")).findFirst().orElseThrow();
        assertEquals("sample/Worker", issue.method().owner());
        assertTrue(issue.instruction() >= 0);
        var edges = issue.migrations().stream().flatMap(requirement -> requirement.dependencies().stream()).toList();
        assertTrue(edges.stream().anyMatch(edge -> edge.fromPoint().method().owner().equals("sample/Subject")), failure.getMessage());
        assertTrue(edges.stream().anyMatch(edge -> edge.fromPoint().method().owner().equals("sample/Worker")), failure.getMessage());
        before.forEach((name, bytes) -> assertArrayEquals(bytes, fixture.originals().get(name)));
    }

    @Test
    void keepsNumericContainerFeedbackWhenAConsumerIsVisitedBeforeItsProducer() throws Exception {
        var output = BytecodeFixtures.fixture("""
                public static int run(int value) { return consume(produce(value)); }
                private static int consume(java.util.List<Integer> values) { return values.get(0) / 2; }
                private static java.util.List<Integer> produce(int value) {
                    java.util.List<Integer> values = new java.util.ArrayList<>();
                    values.add(value);
                    return values;
                }
                """, """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(I)I", recursion=true, remap=false)
                public static double run(double value) { return 0; }
                """, Map.of()).transform();
        BytecodeFixtures.verify(output);
        assertEquals(1.75d, BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("run", double.class).invoke(null, 3.5d));
    }

    @Test
    void acceptsAWrapperClassAsAnExplicitReferenceRepresentation() throws Exception {
        var output = BytecodeFixtures.fixture("public static long run(long value) { " + LIST
                + " return Worker.keep(values.get(0)); }", """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(J)J", recursion=true, remap=false)
                public static Long run(Long value) { return null; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.READ)
                private static Long read(Long value) { return java.util.Objects.requireNonNull(value); }
                """, Map.of("sample.Worker", "package sample; public class Worker { public static long keep(long value) { return value; } }")).transform();
        BytecodeFixtures.verify(output);
        assertEquals(17L, BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("run", Long.class).invoke(null, Long.valueOf(17)));
    }

    @Test
    void isolatesAMissingReadRuleWithinItsRoot() {
        String declarations = """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(J)J", recursion=true, remap=false)
                public static Pos run(Pos value) { return null; }
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="other(J)J", recursion=true, remap=false)
                public static Pos other(Pos value) { return null; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.READ,
                    migration="sample.SubjectMixin.run(Lsample/Pos;)Lsample/Pos;")
                private static Pos read(Pos value) { return java.util.Objects.requireNonNull(value); }
                """;
        var fixture = BytecodeFixtures.fixture("""
                public static long run(long value) { return Worker.keep(value); }
                public static long other(long value) { return Worker.keep(value); }
                """, declarations, types("public static long keep(long value) { " + LIST + " return values.get(0); }"));
        var failure = assertThrows(TypedOverwriteException.class, fixture::transform);
        assertTrue(failure.diagnostics().stream().anyMatch(issue -> issue.code().equals("MISSING_READ_RULE")), failure.getMessage());
        assertTrue(failure.getMessage().contains("other"), failure.getMessage());
        var complete = BytecodeFixtures.fixture("""
                public static long run(long value) { return Worker.keep(value); }
                public static long other(long value) { return Worker.keep(value); }
                """, declarations.replace("private static Pos read", """
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.READ,
                    migration="sample.SubjectMixin.other(Lsample/Pos;)Lsample/Pos;")
                private static Pos read
                """), types("public static long keep(long value) { " + LIST + " return values.get(0); }"));
        BytecodeFixtures.verify(complete.transform());
    }

    private static void assertReferenceValue(Map<String, byte[]> output) throws Exception {
        BytecodeFixtures.verify(output);
        ClassLoader loader = BytecodeFixtures.loader(output);
        Class<?> pos = loader.loadClass("sample.Pos");
        Object value = pos.getConstructor(long.class).newInstance(17L);
        assertEquals(value, loader.loadClass("sample.Subject").getMethod("run", pos).invoke(null, value));
    }

    private static void assertReferenceResult(Map<String, byte[]> output) throws Exception {
        BytecodeFixtures.verify(output);
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Worker")), "keep", "(Lsample/Pos;)Lsample/Pos;"));
        ClassLoader loader = BytecodeFixtures.loader(output);
        Class<?> pos = loader.loadClass("sample.Pos");
        Object value = pos.getConstructor(long.class).newInstance(17L);
        assertEquals(value, loader.loadClass("sample.Subject").getMethod("run", pos).invoke(null, value));
        assertTrue(output.values().stream().map(ClassFiles::read).flatMap(owner -> owner.methods.stream())
                .filter(method -> method.localVariables != null).flatMap(method -> method.localVariables.stream())
                .anyMatch(local -> "Ljava/util/List<Lsample/Pos;>;".equals(local.signature)));
    }
}
