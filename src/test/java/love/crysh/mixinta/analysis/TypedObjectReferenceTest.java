package love.crysh.mixinta.analysis;

import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.diagnostic.TypedOverwriteException;
import love.crysh.mixinta.testsupport.BytecodeFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.tree.MethodInsnNode;

import java.util.Arrays;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TypedObjectReferenceTest {
    private static final String ANNO = "love.crysh.mixinta.anno.";
    private static final Map<String, String> TYPES = Map.of(
            "sample.Positions", """
                    package sample;
                    record BlockDelta(int blocks) {}
                    record SectionDelta(int sections) {}
                    record BlockPos(int x) {
                        BlockPos shift(BlockDelta d) { return new BlockPos(x + d.blocks()); }
                        int blockOnly() { return x & 15; }
                    }
                    record SectionPos(int x) {
                        SectionPos shift(SectionDelta d) { return new SectionPos(x + d.sections()); }
                        BlockPos shift(BlockDelta d) { return new BlockPos(x * 16 + d.blocks()); }
                    }
                    final class Inputs {
                        int starts, deltas;
                        BlockDelta last;
                        BlockPos start() { starts++; return new BlockPos(32); }
                        SectionPos startSection() { starts++; return new SectionPos(2); }
                        BlockDelta nextDelta() { deltas++; return last = new BlockDelta(16); }
                        SectionDelta nextSectionDelta() { deltas++; return new SectionDelta(1); }
                        void audit(BlockDelta delta) { if (last != delta) throw new AssertionError(); }
                    }
                    """);
    private static final String SUBJECT = """
            public static String run() {
                var in = new Inputs();
                int x = walk(in.start(), in).x();
                return x + "/" + in.starts + "/" + in.deltas;
            }
            static BlockPos walk(BlockPos pos, Inputs in) { return pos.shift(in.nextDelta()); }
            """;
    private static final String DESC = "walk(Lsample/BlockPos;Lsample/Inputs;)Lsample/BlockPos;";
    private static final String START = rule("SOURCE", "sample.Inputs.start()Lsample/BlockPos;", "",
            "SectionPos start(Inputs in) { return in.startSection(); }");
    private static final String DELTA = rule("SOURCE", "sample.Inputs.nextDelta()Lsample/BlockDelta;", "",
            "SectionDelta delta(Inputs in) { return in.nextSectionDelta(); }");

    @Test
    void overwriteRebindsCallerResultAndProducer() throws Exception {
        var fixture = fixture(SUBJECT, "TypedOverwrite", "return pos.shift(in.nextSectionDelta());", START);
        assertEquals("48/1/1", invoke(fixture.originals()));
        var output = fixture.transform();
        assertEquals("3/1/1", invoke(output));
        assertTrue(hasCall(output, "run", "()Ljava/lang/String;", "sample/SectionPos", "x", "()I"));
        assertFalse(hasCall(output, "run", "()Ljava/lang/String;", "sample/BlockPos", "x", "()I"));
    }

    @Test
    void rewriteSelectsChangedDescriptorOnlyWhenEveryConsumerIsSatisfied() throws Exception {
        var fixture = fixture(SUBJECT, "TypedRewriteParameter", "throw new AssertionError();", START + DELTA);
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        byte[] before = input.get("sample/Subject").clone();
        var plan = prepared.analyze(input);
        var output = plan.apply();
        BytecodeFixtures.verify(output);
        assertTrue(plan.hasRepresentationMigrations());
        assertArrayEquals(before, input.get("sample/Subject"));
        assertArrayEquals(output.get("sample/Subject"), plan.apply().get("sample/Subject"));
        assertEquals("3/1/1", invoke(output));
        assertTrue(hasCall(output, "walk", "(Lsample/SectionPos;Lsample/Inputs;)Lsample/SectionPos;",
                "sample/SectionPos", "shift", "(Lsample/SectionDelta;)Lsample/SectionPos;"));
    }

    @Test
    void missingSourceFailsInAnalysisWithoutEditingInput() {
        var fixture = fixture(SUBJECT, "TypedRewriteParameter", "return null;", START);
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        byte[] before = input.get("sample/Subject").clone();
        var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(input));
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("UNRESOLVED_REFERENCE_USE")
                && diagnostic.message().contains("SectionDelta")), failure::getMessage);
        assertArrayEquals(before, input.get("sample/Subject"));
    }

    @Test
    void useAdaptationKeepsProducerIdentityAndDoesNotExecuteSource() throws Exception {
        String shared = SUBJECT.replace("return pos.shift(in.nextDelta());", """
                BlockDelta delta = in.nextDelta();
                in.audit(delta);
                return pos.shift(delta);
                """);
        String adapt = rule("ADAPT", "sample.BlockPos.shift(Lsample/BlockDelta;)Lsample/BlockPos;",
                ",binding=" + ANNO + "TypeRule.Binding.ARGUMENT",
                "SectionDelta adaptDelta(BlockDelta delta) { return new SectionDelta(delta.blocks() / 16); }");
        var output = fixture(shared, "TypedRewriteParameter", "return null;", START + DELTA + adapt).transform();
        assertEquals("3/1/1", invoke(output));
        assertTrue(hasCall(output, "walk", "(Lsample/SectionPos;Lsample/Inputs;)Lsample/SectionPos;",
                "sample/Inputs", "nextDelta", "()Lsample/BlockDelta;"));
    }

    @Test
    void instanceAlgorithmKeepsOriginalNullCheckAfterArgumentEvaluation() throws Exception {
        String method = """
                public static String run() {
                    Inputs in = new Inputs();
                    try { walk(null, in); } catch (NullPointerException expected) { return "null/" + in.deltas; }
                    throw new AssertionError();
                }
                static BlockPos walk(BlockPos pos, Inputs in) { return pos.shift(in.nextDelta()); }
                """;
        String algorithm = rule("ALGORITHM", "sample.BlockPos.shift(Lsample/BlockDelta;)Lsample/BlockPos;", "",
                "SectionPos shift(SectionPos pos, BlockDelta delta) { throw new AssertionError(); }");
        assertEquals("null/1", invoke(fixture(method, "TypedRewriteParameter", "return null;", algorithm).transform()));
    }

    @Test
    void discardedResultStillChangesCallDescriptorAndRequiresReturnProof() throws Exception {
        String subject = """
                public static String run() { Inputs in = new Inputs(); load(in); return "" + in.starts; }
                static BlockPos load(Inputs in) { return in.start(); }
                """;
        String declaration = "@" + ANNO + "TypedRewriteParameter(method=\"load(Lsample/Inputs;)Lsample/BlockPos;\",remap=false)"
                + " static SectionPos load(Inputs in) { return null; } ";
        var output = BytecodeFixtures.fixture(subject, declaration + START, TYPES).transform();
        assertEquals("1", invoke(output));
        assertTrue(hasCall(output, "run", "()Ljava/lang/String;", "sample/Subject", "load", "(Lsample/Inputs;)Lsample/SectionPos;"));
        assertThrows(TypedOverwriteException.class, () -> BytecodeFixtures.fixture(subject, declaration, TYPES).transform());
    }

    @Test
    void recursiveHelperFeedsArgumentDemandBackToItsCaller() throws Exception {
        String subject = SUBJECT.replace("return pos.shift(in.nextDelta());",
                "return step(pos, in.nextDelta());")
                + " static BlockPos step(BlockPos pos, BlockDelta delta) { return pos.shift(delta); }";
        assertThrows(TypedOverwriteException.class, () -> fixture(subject, "TypedRewriteParameter", "return null;", START + DELTA).transform());
        var output = recursive(subject).transform();
        assertEquals("3/1/1", invoke(output));
        assertTrue(hasCall(output, "step", "(Lsample/SectionPos;Lsample/SectionDelta;)Lsample/SectionPos;",
                "sample/SectionPos", "shift", "(Lsample/SectionDelta;)Lsample/SectionPos;"));
        String otherCaller = subject + " static BlockPos preview() { return step(new BlockPos(32), new BlockDelta(16)); }";
        var error = assertThrows(TypedOverwriteException.class, () -> recursive(otherCaller).transform());
        assertTrue(error.getMessage().contains("preview"), error::getMessage);
    }

    @Test
    void mutuallyRecursiveReturnsRequireAnIndependentProducer() throws Exception {
        String subject = SUBJECT.replace("return pos.shift(in.nextDelta());",
                "return first(pos, in, 2);")
                + """
                static BlockPos first(BlockPos pos, Inputs in, int n) {
                    return n == 0 ? pos.shift(in.nextDelta()) : second(pos, in, n - 1);
                }
                static BlockPos second(BlockPos pos, Inputs in, int n) { return first(pos, in, n); }
                """;
        assertEquals("3/1/1", invoke(recursive(subject).transform()));
        String cycle = subject.replace("n == 0 ? pos.shift(in.nextDelta()) : second(pos, in, n - 1)", "second(pos, in, n)");
        var error = assertThrows(TypedOverwriteException.class, () -> recursive(cycle).transform());
        assertTrue(error.diagnostics().stream().anyMatch(d -> d.code().equals("UNPROVEN_RECURSIVE_REFERENCE_RETURN")), error::getMessage);
    }

    @Test
    void explicitReferenceAlgorithmDoesNotMigrateTheOldHelper() throws Exception {
        String subject = SUBJECT.replace("return pos.shift(in.nextDelta());", "return step(pos, in.nextDelta());")
                + " static BlockPos step(BlockPos pos, BlockDelta delta) { return pos.shift(delta); }"
                + " public static int preview() { return step(new BlockPos(32), new BlockDelta(16)).x(); }";
        String algorithm = rule("ALGORITHM", "sample.Subject.step(Lsample/BlockPos;Lsample/BlockDelta;)Lsample/BlockPos;", "",
                "SectionPos stepNew(SectionPos pos, BlockDelta delta) { return pos.shift(new SectionDelta(delta.blocks() / 16)); }");
        var output = BytecodeFixtures.fixture(subject, "@" + ANNO + "TypedRewriteParameter(method=\"" + DESC + "\",remap=false,recursion=true)"
                + " static SectionPos walk(SectionPos pos, Inputs in) { return null; } " + START + algorithm, TYPES).transform();
        assertEquals("3/1/1", invoke(output));
        assertEquals(48, BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("preview").invoke(null));
    }

    @Test
    void comparesSuccessfulLocalBranchWithConditionalHelperContract() throws Exception {
        String subject = SUBJECT.replace("pos.shift(in.nextDelta())", "pos.route(pick(in))")
                + " private static BlockDelta pick(Inputs in) { return in.nextDelta(); }";
        String routes = """
                SectionPos route(BlockDelta d) { return new SectionPos(x + d.blocks()); }
                SectionPos route(SectionDelta d) { return new SectionPos(x + d.sections()); }
                """;
        var types = routes(routes);
        var fixture = recursive(subject, types);
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        byte[] before = input.get("sample/Subject").clone();
        var ambiguous = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(input));
        assertTrue(ambiguous.diagnostics().stream().anyMatch(d -> d.code().equals("AMBIGUOUS_RECURSIVE_REFERENCE_MIGRATION")),
                ambiguous::getMessage);
        assertArrayEquals(before, input.get("sample/Subject"));

        var output = assertReplay(recursive(subject + " static void preview(Inputs in) { in.audit(pick(in)); }", types));
        assertEquals("18/1/1", invoke(output));
        assertTrue(hasCall(output, "walk", "(Lsample/SectionPos;Lsample/Inputs;)Lsample/SectionPos;",
                "sample/Subject", "pick", "(Lsample/Inputs;)Lsample/BlockDelta;"));
        assertFalse(hasCall(output, "walk", "(Lsample/SectionPos;Lsample/Inputs;)Lsample/SectionPos;",
                "sample/Subject", "pick", "(Lsample/Inputs;)Lsample/SectionDelta;"));
    }

    @Test
    void prefersSameDescriptorWhenTheOtherBranchOnlyAddsADerivedHelper() throws Exception {
        String subject = SUBJECT.replace("pos.shift(in.nextDelta())", "pos.route(pick(in))")
                + " private static BlockDelta pick(Inputs in) { return in.nextDelta(); }";
        String routes = """
                BlockPos route(BlockDelta d) { return new BlockPos(x + d.blocks()); }
                SectionPos route(SectionDelta d) { return new SectionPos(x + d.sections()); }
                """;
        String declaration = "@" + ANNO + "TypedRewriteParameter(method=\"" + DESC + "\",remap=false,recursion=true)"
                + " static BlockPos walk(SectionPos pos, Inputs in) { return null; } ";
        var output = assertReplay(BytecodeFixtures.fixture(subject, declaration + START + DELTA, routes(routes)));
        assertEquals("18/1/1", invoke(output));
        assertTrue(hasCall(output, "walk", "(Lsample/SectionPos;Lsample/Inputs;)Lsample/BlockPos;",
                "sample/SectionPos", "route", "(Lsample/BlockDelta;)Lsample/BlockPos;"));
    }

    private static Map<String, String> routes(String alternatives) {
        var types = new java.util.HashMap<>(TYPES);
        types.computeIfPresent("sample.Positions", (key, text) -> text
                .replace("int blockOnly()", "BlockPos route(BlockDelta d) { return shift(d); } int blockOnly()")
                .replace("record SectionPos(int x) {", "record SectionPos(int x) {" + alternatives));
        return types;
    }

    @Test
    void changesInterfaceInvocationFormAndKeepsNumericArgumentOrder() throws Exception {
        String subject = """
                public static String run() { return "" + measure(new Inputs().start(), 3); }
                static int measure(BlockPos pos, int multiplier) { return pos.x() * multiplier; }
                """;
        var types = new java.util.HashMap<>(TYPES);
        types.put("sample.Coordinate", "package sample; interface Coordinate { int x(); }");
        types.computeIfPresent("sample.Positions", (key, text) -> text.replace("record SectionPos(int x) {",
                "record SectionPos(int x) implements Coordinate {"));
        String rewrite = "@" + ANNO + "TypedRewriteParameter(method=\"measure(Lsample/BlockPos;I)I\",remap=false)"
                + " static int measure(Coordinate pos, int multiplier) { return 0; } ";
        String source = rule("SOURCE", "sample.Inputs.start()Lsample/BlockPos;", "",
                "Coordinate start(Inputs in) { return in.startSection(); }");
        var output = BytecodeFixtures.fixture(subject, rewrite + source, types).transform();
        assertEquals("6", invoke(output));
        assertTrue(hasCall(output, "measure", "(Lsample/Coordinate;I)I", "sample/Coordinate", "x", "()I"));
        String overwrite = "@" + ANNO + "TypedOverwrite(method=\"measure(Lsample/BlockPos;I)I\",remap=false)"
                + " static long measure(Coordinate pos, long multiplier) { return pos.x() * multiplier; } ";
        assertEquals("6", invoke(BytecodeFixtures.fixture(subject, overwrite + source, types).transform()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"TypedOverwrite", "TypedRewriteParameter"})
    void combinesReferenceAndEncodedParametersAtOneInvocation(String annotation) throws Exception {
        String subject = """
                private static long packed(Inputs in) { return in.nextDelta().blocks(); }
                private static int legacy(long value) { return (int) value; }
                static BlockPos walk(BlockPos pos, long value) { return new BlockPos(pos.x() + legacy(value)); }
                public static String run() {
                    var in = new Inputs();
                    var pos = walk(in.start(), packed(in));
                    return pos.x() + "/" + in.starts + "/" + in.deltas;
                }
                """;
        String body = annotation.equals("TypedOverwrite") ? "return new SectionPos(pos.x() + delta.sections());" : "return null;";
        String declaration = "@" + ANNO + annotation + "(method=\"walk(Lsample/BlockPos;J)Lsample/BlockPos;\",remap=false)"
                + " static SectionPos walk(SectionPos pos, SectionDelta delta) { " + body + " } ";
        String rules = START + rule("SOURCE", "sample.Subject.packed(Lsample/Inputs;)J",
                ",binding=" + ANNO + "TypeRule.Binding.ARGUMENT", "SectionDelta packed(Inputs in) { return in.nextSectionDelta(); }")
                + rule("SOURCE", "sample.Subject.make(I)Lsample/BlockPos;", ",binding=" + ANNO + "TypeRule.Binding.ARGUMENT",
                        "SectionPos make(int x) { return new SectionPos(x); }");
        if (annotation.equals("TypedRewriteParameter")) {
            rules += rule("ALGORITHM", "sample.Subject.legacy(J)I", "", "int legacy(SectionDelta d) { return d.sections(); }");
        }
        subject = subject.replace("new BlockPos(pos.x() + legacy(value))", "make(pos.x() + legacy(value))")
                + " private static BlockPos make(int x) { return new BlockPos(x); }";
        var fixture = BytecodeFixtures.fixture(subject, declaration + rules, TYPES);
        var output = assertReplay(fixture);
        assertEquals("3/1/1", invoke(output));
        assertTrue(hasCall(output, "run", "()Ljava/lang/String;", "sample/Subject", "walk",
                "(Lsample/SectionPos;Lsample/SectionDelta;)Lsample/SectionPos;"));
        assertTrue(hasCall(output, "run", "()Ljava/lang/String;", "sample/SectionPos", "x", "()I"));
    }

    @Test
    void combinesReferenceAndEncodingOnOneInferredHelperSignature() throws Exception {
        String subject = """
                private static long packed(Inputs in) { return in.nextDelta().blocks(); }
                private static int legacy(long value) { return (int) value; }
                private static int step(BlockPos pos, long value) { return pos.x() + legacy(value); }
                static int walk(BlockPos pos, long value) { return step(pos, value); }
                public static String run() {
                    var in = new Inputs();
                    return "" + walk(in.start(), packed(in));
                }
                """;
        String declaration = "@" + ANNO + "TypedRewriteParameter(method=\"walk(Lsample/BlockPos;J)I\",remap=false,recursion=true)"
                + " static int walk(SectionPos pos, SectionDelta delta) { return 0; } ";
        String rules = START + rule("SOURCE", "sample.Subject.packed(Lsample/Inputs;)J",
                ",binding=" + ANNO + "TypeRule.Binding.ARGUMENT", "SectionDelta packed(Inputs in) { return in.nextSectionDelta(); }")
                + rule("ALGORITHM", "sample.Subject.legacy(J)I", "", "int legacy(SectionDelta delta) { return delta.sections(); }");
        var output = assertReplay(BytecodeFixtures.fixture(subject, declaration + rules, TYPES));
        assertEquals("3", invoke(output));
        assertTrue(hasCall(output, "walk", "(Lsample/SectionPos;Lsample/SectionDelta;)I", "sample/Subject", "step",
                "(Lsample/SectionPos;Lsample/SectionDelta;)I"));
        assertTrue(hasCall(output, "step", "(Lsample/SectionPos;Lsample/SectionDelta;)I", "sample/SectionPos", "x", "()I"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"TypedOverwrite", "TypedRewriteParameter"})
    void combinesReferenceParameterAndEncodedReturn(String annotation) throws Exception {
        String subject = """
                private static long packed(int x) { return x; }
                static long read(BlockPos pos) { return packed(pos.x()); }
                public static String run() { return "" + (read(new Inputs().start()) + 9L); }
                """;
        String declaration = "@" + ANNO + annotation + "(method=\"read(Lsample/BlockPos;)J\",remap=false)"
                + " static SectionDelta read(SectionPos pos) { return new SectionDelta(pos.x()); } ";
        String rules = START + rule("SOURCE", "sample.Subject.packed(I)J", ",binding=" + ANNO + "TypeRule.Binding.ARGUMENT",
                "SectionDelta packed(int x) { return new SectionDelta(x); }")
                + "@" + ANNO + "TypeRule(" + ANNO + "TypeRule.Kind.ENCODE)"
                + " private static long encode(SectionDelta delta) { return delta.sections(); }";
        var output = assertReplay(BytecodeFixtures.fixture(subject, declaration + rules, TYPES));
        assertEquals("11", invoke(output));
        assertTrue(hasCall(output, "run", "()Ljava/lang/String;", "sample/Subject", "read", "(Lsample/SectionPos;)Lsample/SectionDelta;"));
    }

    @Test
    void encodingConstraintsEliminateAnOtherwiseCompatibleReferenceAction() throws Exception {
        var types = new java.util.HashMap<>(TYPES);
        types.computeIfPresent("sample.Positions", (key, text) -> text.replace("BlockPos start() {",
                "BlockPos startWith(long ignored) { return start(); } BlockPos start() {"));
        String subject = """
                static int effects;
                static long packed() { return ++effects; }
                static int read(BlockPos pos) { return pos.x(); }
                public static String run() {
                    var in = new Inputs();
                    int x = read(in.startWith(packed()));
                    return x + "/" + effects + "/" + in.starts;
                }
                """;
        String declarations = """
                @love.crysh.mixinta.anno.TypedOverwrite(method="packed()J",remap=false)
                static SectionDelta packed() { return new SectionDelta(++Subject.effects); }
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="read(Lsample/BlockPos;)I",remap=false)
                static int read(SectionPos pos) { return 0; }
                """;
        String root = ",migration=\"sample.SubjectMixin.read(Lsample/SectionPos;)I\"";
        String rules = rule("SOURCE", "sample.Inputs.startWith(J)Lsample/BlockPos;", root,
                "SectionPos replace(Inputs in) { return in.startSection(); }")
                + rule("ADAPT", "sample.Subject.read(Lsample/BlockPos;)I", root + ",binding=" + ANNO + "TypeRule.Binding.ARGUMENT",
                        "SectionPos adapt(BlockPos pos) { return new SectionPos(99); }");
        var output = assertReplay(BytecodeFixtures.fixture(subject, declarations + rules, types));
        assertEquals("2/1/1", invoke(output));
        assertFalse(hasCall(output, "run", "()Ljava/lang/String;", "sample/Inputs", "startWith", "(J)Lsample/BlockPos;"));
    }

    @Test
    void adaptsReferenceOperandAfterEvaluatingTheEncodedOperand() throws Exception {
        String subject = """
                static int trace;
                private static long packed(Inputs in) { trace = trace * 10 + 2; return in.nextDelta().blocks(); }
                static int read(long value, BlockPos pos) { return (int) value + pos.x(); }
                public static String run() {
                    var in = new Inputs();
                    int x = read(packed(in), in.start());
                    return x + "/" + trace;
                }
                """;
        String declaration = "@" + ANNO + "TypedOverwrite(method=\"read(JLsample/BlockPos;)I\",remap=false)"
                + " static int read(SectionDelta delta, SectionPos pos) { Subject.trace = Subject.trace * 10 + 4; return delta.sections() + pos.x(); } ";
        String rules = rule("SOURCE", "sample.Subject.packed(Lsample/Inputs;)J", ",binding=" + ANNO + "TypeRule.Binding.ARGUMENT",
                "SectionDelta packed(Inputs in) { Subject.trace = Subject.trace * 10 + 2; return in.nextSectionDelta(); }")
                + rule("ADAPT", "sample.Subject.read(JLsample/BlockPos;)I",
                        ",binding=" + ANNO + "TypeRule.Binding.ARGUMENT,parameter=1",
                        "SectionPos adapt(BlockPos pos) { Subject.trace = Subject.trace * 10 + 3; return new SectionPos(pos.x() / 16); }");
        var output = assertReplay(BytecodeFixtures.fixture(subject, declaration + rules, TYPES));
        assertEquals("3/234", invoke(output));
    }

    @ParameterizedTest
    @CsvSource({"TypedOverwrite,false", "TypedRewriteParameter,false", "TypedOverwrite,true", "TypedRewriteParameter,true"})
    void combinesReferenceParameterAndGenericReturnElements(String annotation, boolean encodedParameter) throws Exception {
        String oldArguments = encodedParameter ? "Lsample/BlockPos;J" : "Lsample/BlockPos;";
        String newArguments = encodedParameter ? "Lsample/SectionPos;Lsample/SectionDelta;" : "Lsample/SectionPos;";
        String subject = """
                private static long packed(int x) { return x; }
                private static java.util.Queue<Long> read(BlockPos pos%s) {
                    java.util.Queue<Long> values = new java.util.ArrayDeque<>();
                    values.add(packed(pos.x()));
                    %s
                    return values;
                }
                private static int element(long value) { return (int) value; }
                public static String run() {
                    var values = read(new Inputs().start()%s);
                    return "" + (element(values.remove())%s);
                }
                """.formatted(encodedParameter ? ", long extra" : "", encodedParameter ? "values.add(extra);" : "",
                        encodedParameter ? ", packed(5)" : "", encodedParameter ? " + element(values.remove())" : "");
        String declaration = "@" + ANNO + annotation + "(method=\"read(" + oldArguments + ")Ljava/util/Queue;\",remap=false)"
                + " private static java.util.Queue<SectionDelta> read(SectionPos pos" + (encodedParameter ? ", SectionDelta extra" : "") + ") { "
                + "var out = new java.util.ArrayDeque<SectionDelta>(); out.add(new SectionDelta(pos.x())); "
                + (encodedParameter ? "out.add(extra); " : "") + "return out; } "
                + "@" + ANNO + "TypedOverwrite(method=\"element(J)I\",remap=false)"
                + " private static int element(SectionDelta delta) { return delta.sections(); } ";
        String selector = annotation.equals("TypedOverwrite") ? "overwrite" : "migration";
        String start = rule("SOURCE", "sample.Inputs.start()Lsample/BlockPos;",
                "," + selector + "=\"sample.SubjectMixin.read(" + newArguments + ")Ljava/util/Queue;\"",
                "SectionPos start(Inputs in) { return in.startSection(); }");
        String rules = start + rule("SOURCE", "sample.Subject.packed(I)J", ",binding=" + ANNO + "TypeRule.Binding.ARGUMENT",
                "SectionDelta packed(int x) { return new SectionDelta(x); }")
                + "@" + ANNO + "TypeRule(" + ANNO + "TypeRule.Kind.READ)"
                + " private static SectionDelta readElement(SectionDelta delta) { return java.util.Objects.requireNonNull(delta); }";
        var output = assertReplay(BytecodeFixtures.fixture(subject, declaration + rules, TYPES));
        assertEquals(encodedParameter ? "7" : "2", invoke(output));
        var method = ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")), "read", "(" + newArguments + ")Ljava/util/Queue;");
        assertEquals("(" + newArguments + ")Ljava/util/Queue<Lsample/SectionDelta;>;", method.signature);
        assertFalse(hasCall(output, "run", "()Ljava/lang/String;", "java/lang/Long", "longValue", "()J"));
    }

    private static Map<String, byte[]> assertReplay(BytecodeFixtures.Fixture fixture) {
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        byte[] before = input.get("sample/Subject").clone();
        var plan = prepared.analyze(input);
        var output = plan.apply();
        BytecodeFixtures.verify(output);
        assertArrayEquals(before, input.get("sample/Subject"));
        assertArrayEquals(output.get("sample/Subject"), plan.apply().get("sample/Subject"));
        return output;
    }

    private static BytecodeFixtures.Fixture recursive(String subject) {
        return recursive(subject, TYPES);
    }

    private static BytecodeFixtures.Fixture recursive(String subject, Map<String, String> types) {
        return BytecodeFixtures.fixture(subject, "@" + ANNO + "TypedRewriteParameter(method=\"" + DESC + "\",remap=false,recursion=true)"
                + " static SectionPos walk(SectionPos pos, Inputs in) { return null; } " + START + DELTA, types);
    }

    private static BytecodeFixtures.Fixture fixture(String subject, String annotation, String body, String rules) {
        return BytecodeFixtures.fixture(subject, "@" + ANNO + annotation + "(method=\"" + DESC + "\",remap=false)"
                + " static SectionPos walk(SectionPos pos, Inputs in) { " + body + " } " + rules, TYPES);
    }

    private static String rule(String kind, String operation, String options, String body) {
        return "@" + ANNO + "TypeRule(value=" + ANNO + "TypeRule.Kind." + kind + ",method=\"" + operation + "\"" + options + ")"
                + " private static " + body + " ";
    }

    private static String invoke(Map<String, byte[]> classes) throws Exception {
        return (String) BytecodeFixtures.loader(classes).loadClass("sample.Subject").getMethod("run").invoke(null);
    }

    private static boolean hasCall(Map<String, byte[]> output, String name, String desc, String owner, String called, String type) {
        var method = ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")), name, desc);
        return Arrays.stream(method.instructions.toArray()).anyMatch(node -> node instanceof MethodInsnNode call
                && owner.equals(call.owner) && called.equals(call.name) && type.equals(call.desc));
    }
}
