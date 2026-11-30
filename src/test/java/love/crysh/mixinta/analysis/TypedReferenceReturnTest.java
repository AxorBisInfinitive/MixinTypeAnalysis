package love.crysh.mixinta.analysis;

import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.diagnostic.TypedOverwriteException;
import love.crysh.mixinta.testsupport.BytecodeFixtures;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TypedReferenceReturnTest {
    private static final String LOOKUP = """
            @love.crysh.mixinta.anno.TypedOverwrite(method="lookup(J)J", parameters=
                @love.crysh.mixinta.anno.ParameterMigration(parameter=0,rules=SubjectMixin.class))
            public static long lookup(BlockPos value) { return value.value(); }
            """;

    @Test
    void sharesOneContainerAnalysisAcrossOneHundredReturnCalls() throws Exception {
        String writes = java.util.stream.IntStream.range(0, 100)
                .mapToObj(index -> "values.add(position(" + (4294967296L + index) + "L));")
                .collect(java.util.stream.Collectors.joining());
        var fixture = fixture("java.util.Queue<Long> values=new java.util.ArrayDeque<>();" + writes
                + "long result=0;while(!values.isEmpty())result+=lookup(values.remove());return result;", LOOKUP, true);
        var prepared = fixture.prepare();
        var metrics = new AnalysisMetrics();
        var output = prepared.analyze(BytecodeFixtures.mergeForCoreTest(fixture, prepared), metrics).apply();
        BytecodeFixtures.verify(output);
        assertEquals(429496734550L, run(output));
        assertEquals(metrics.count(AnalysisMetrics.Count.ANALYZED_METHODS), metrics.count(AnalysisMetrics.Count.SUMMARY_CONTEXTS));
    }

    @Test
    void propagatesReferenceReturnIntoAnOverwrittenParameter() throws Exception {
        var output = transform(fixture("long value=position(4294967297L); return lookup(value);", LOOKUP, true));
        assertEquals(4294967297L, run(output));
        var subject = ClassFiles.read(output.get("sample/Subject"));
        assertTrue(ClassFiles.findMethod(subject, "position", "(J)Lsample/BlockPos;") != null);
        assertTrue(ClassFiles.findMethod(subject, "position", "(J)J") == null);
    }

    @Test
    void encodesOnlyTheLegacyUseAndPreservesTheReferenceForOtherConsumers() throws Exception {
        var output = transform(fixture("long value=position(4294967297L); long encoded=legacy(value); return lookup(value)+encoded;", LOOKUP, true));
        assertEquals(4294967298L, run(output));
        var loader = BytecodeFixtures.loader(output);
        loader.loadClass("sample.Subject").getMethod("run").invoke(null);
        assertEquals(1, loader.loadClass("sample.Subject").getField("calls").get(null));
    }

    @Test
    void retainsTheOriginalReturnAbiAtAnUnchangedCaller() throws Exception {
        assertEquals(1L, run(transform(fixture("long value=position(4294967297L); return value;", "", true))));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return legacy(flag?position(4294967297L):5L);",
            "return flag?position(4294967297L):5L;",
            "return (flag?position(4294967297L):5L)+2L;",
            "return (flag?position(4294967297L):5L)==2L?1L:0L;"
    })
    void rejectsMixedStackMergesDuringAnalysis(String body) {
        var fixture = fixture(body, "", true, "public static boolean flag;", null);
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var before = ClassFiles.snapshot(input);
        var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(input));
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("MISSING_PRODUCER_RULE")),
                failure.getMessage());
        before.forEach((name, bytes) -> org.junit.jupiter.api.Assertions.assertArrayEquals(bytes, input.get(name)));
    }

    @Test
    void propagatesAStackMergeToTheOtherBranchSourceRule() throws Exception {
        var fixture = fixture("return legacy(flag?position(4294967297L):other(4294967298L));", """
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                    method="sample.Subject.other(J)J", binding=love.crysh.mixinta.anno.TypeRule.Binding.ARGUMENT)
                public static BlockPos source(long value){return new BlockPos(value);}
                """, true, "public static boolean flag; private static long other(long value){return (int)value;}", null);
        var output = transform(fixture);
        var subject = BytecodeFixtures.loader(output).loadClass("sample.Subject");
        assertEquals(2L, subject.getMethod("run").invoke(null));
        subject.getField("flag").setBoolean(null, true);
        assertEquals(1L, subject.getMethod("run").invoke(null));
        assertTrue(ClassFiles.read(output.get("sample/Subject")).methods.stream().filter(method -> method.name.equals("run"))
                .flatMap(method -> java.util.Arrays.stream(method.instructions.toArray()))
                .anyMatch(instruction -> instruction instanceof MethodInsnNode call && call.name.equals("source")));
    }

    @Test
    void combinesNumericParameterConversionWithAReferenceReturn() throws Exception {
        var fixture = fixture("return lookup(position(4294967297L));", LOOKUP, true, "",
                "public static BlockPos position(double value){return new BlockPos((long)value);}");
        assertEquals(4294967297L, run(transform(fixture)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"virtual", "special", "private"})
    void preservesInstanceReturnInvocationBinding(String invocation) throws Exception {
        boolean privateTarget = invocation.equals("private");
        String expression = privateTarget ? "new Subject().position(4294967297L)"
                : invocation.equals("special") ? "new Child().call()" : "new Child().position(4294967297L)";
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.Subject", "package sample; public class Subject { "
                        + (privateTarget ? "private" : "public final") + " long position(long value){return (int)value;}"
                        + "public static long run(){return " + expression + ";}}",
                "sample.Child", "package sample; public final class Child extends Subject {"
                        + (invocation.equals("special") ? "public long call(){return super.position(4294967297L);}" : "") + "}",
                "sample.BlockPos", "package sample; public record BlockPos(long value){}",
                "sample.SubjectMixin", """
                        package sample;
                        @org.spongepowered.asm.mixin.Mixin(value=Subject.class,remap=false)
                        public class SubjectMixin {
                            @love.crysh.mixinta.anno.TypedOverwrite(method="position(J)J",
                                returns=@love.crysh.mixinta.anno.ReturnMigration(rules=SubjectMixin.class))
                            %s BlockPos position(long value){return new BlockPos(value);}
                            @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.ENCODE)
                            public static long encode(BlockPos value){return (int)value.value();}
                        }
                        """.formatted(privateTarget ? "private" : "public final"))));
        assertEquals(1L, run(transform(fixture)));
    }

    @ParameterizedTest
    @CsvSource({"65530,true", "65531,false", "65532,false"})
    void checksTheCombinedLocalCapacityOfReferenceAndNumericAdapters(int locals, boolean fits) throws Exception {
        var fixture = fixture("return position(1L)+2L;", "", true, "",
                "public static BlockPos position(double value){return new BlockPos((long)value);}");
        var subject = ClassFiles.read(fixture.originals().get("sample/Subject"));
        ClassFiles.findMethod(subject, "run", "()J").maxLocals = locals;
        ClassWriter writer = new ClassWriter(0);
        subject.accept(writer);
        fixture.originals().put("sample/Subject", writer.toByteArray());
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var before = ClassFiles.snapshot(input);
        if (fits) {
            var output = prepared.analyze(input).apply();
            BytecodeFixtures.verify(output);
            assertEquals(3L, run(output));
            assertEquals(65535, ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")), "run", "()J").maxLocals);
            before.forEach((name, bytes) -> org.junit.jupiter.api.Assertions.assertArrayEquals(bytes, input.get(name)));
            return;
        }
        var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(input));
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("LOCAL_VARIABLE_LIMIT")),
                failure.getMessage());
        before.forEach((name, bytes) -> org.junit.jupiter.api.Assertions.assertArrayEquals(bytes, input.get(name)));
    }

    @Test
    void countsReusedNumericArgumentTemporariesOncePerCaller() throws Exception {
        var fixture = fixture("return position(1L)+position(2L);", "", true, "",
                "public static BlockPos position(double value){return new BlockPos((long)value);}");
        var subject = ClassFiles.read(fixture.originals().get("sample/Subject"));
        ClassFiles.findMethod(subject, "run", "()J").maxLocals = 65531;
        ClassWriter writer = new ClassWriter(0);
        subject.accept(writer);
        fixture.originals().put("sample/Subject", writer.toByteArray());
        var output = transform(fixture);
        assertEquals(3L, run(output));
        assertEquals(65535, ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")), "run", "()J").maxLocals);
    }

    @Test
    void combinesMultipleReferenceParametersAndAReferenceReturnAtOneInvocation() throws Exception {
        var fixture = fixture("return lookup(merge(position(4294967297L),position(4294967298L)));", LOOKUP + """
                @love.crysh.mixinta.anno.TypedOverwrite(method="merge(JJ)J", parameters={
                    @love.crysh.mixinta.anno.ParameterMigration(parameter=0,rules=SubjectMixin.class),
                    @love.crysh.mixinta.anno.ParameterMigration(parameter=1,rules=SubjectMixin.class)},
                    returns=@love.crysh.mixinta.anno.ReturnMigration(rules=SubjectMixin.class))
                public static BlockPos merge(BlockPos first,BlockPos second){return new BlockPos(first.value()+second.value());}
                """, true, "private static long merge(long first,long second){return first+second;}", null);
        assertEquals(8589934595L, run(transform(fixture)));
    }

    @Test
    void validatesRecursiveCallsAndTheNewImplementationReturn() throws Exception {
        var fixture = fixture("return lookup(position(3L));", LOOKUP, true, "",
                "public static BlockPos position(long value){return value==0?new BlockPos(4294967297L):position(value-1);}");
        assertEquals(4294967297L, run(transform(fixture)));
    }

    @Test
    void permitsTypedReferenceOperationsWrittenInsideTheReplacementBody() throws Exception {
        var fixture = fixture("return lookup(position(3L));", LOOKUP, true, "",
                "public static BlockPos position(long value){return value==0?new BlockPos(4294967297L):new BlockPos(position(value-1).value()+1);}");
        assertEquals(4294967300L, run(transform(fixture)));
    }

    @Test
    void followsReferenceReturnsAcrossMutuallyRecursiveReplacements() throws Exception {
        var fixture = fixture("return lookup(position(5L));", LOOKUP + """
                @love.crysh.mixinta.anno.TypedOverwrite(method="other(J)J",returns=
                    @love.crysh.mixinta.anno.ReturnMigration(rules=SubjectMixin.class))
                public static BlockPos other(long value){return value==0?new BlockPos(4294967297L):position(value-1);}
                """, true, "private static long other(long value){return value;}",
                "public static BlockPos position(long value){return value==0?new BlockPos(4294967297L):other(value-1);}");
        assertEquals(4294967297L, run(transform(fixture)));
    }

    @Test
    void combinesReferenceReturnAndReturnedContainerElementMigrations() throws Exception {
        var fixture = fixture("return lookup(load().remove());", LOOKUP + """
                @love.crysh.mixinta.anno.TypedOverwrite(method="load()Ljava/util/Queue;",returns=
                    @love.crysh.mixinta.anno.ReturnMigration(rules=SubjectMixin.class))
                private static java.util.Queue<BlockPos> load(){
                    java.util.Queue<BlockPos> values=new java.util.ArrayDeque<>();
                    values.add(position(4294967297L));
                    return values;
                }
                """, true, "private static java.util.Queue<Long> load(){java.util.Queue<Long> values=new java.util.ArrayDeque<>();values.add(position(1L));return values;}", null);
        var output = transform(fixture);
        assertEquals(4294967297L, run(output));
        var load = ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")), "load", "()Ljava/util/Queue;");
        assertEquals("()Ljava/util/Queue<Lsample/BlockPos;>;", load.signature);
    }

    @Test
    void reportsConflictingReturnEncodersAtOneMergedUse() {
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.Subject", "package sample; public final class Subject { public static boolean flag; public static long first(){return 1;} public static long second(){return 2;} private static long legacy(long value){return value;} public static long run(){return legacy(flag?first():second());}}",
                "sample.BlockPos", "package sample; public record BlockPos(long value){}",
                "sample.FirstRules", "package sample; public class FirstRules { @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.ENCODE) public static long encode(BlockPos value){return value.value()+10;} }",
                "sample.SecondRules", "package sample; public class SecondRules { @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.ENCODE) public static long encode(BlockPos value){return value.value()+20;} }",
                "sample.SubjectMixin", """
                        package sample;
                        @org.spongepowered.asm.mixin.Mixin(value=Subject.class,remap=false)
                        public class SubjectMixin {
                            @love.crysh.mixinta.anno.TypedOverwrite(method="first()J",returns=@love.crysh.mixinta.anno.ReturnMigration(rules=FirstRules.class))
                            public static BlockPos first(){return new BlockPos(100);}
                            @love.crysh.mixinta.anno.TypedOverwrite(method="second()J",returns=@love.crysh.mixinta.anno.ReturnMigration(rules=SecondRules.class))
                            public static BlockPos second(){return new BlockPos(200);}
                        }
                        """)));
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var before = ClassFiles.snapshot(input);
        var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(input));
        var diagnostic = failure.diagnostics().stream().filter(value -> value.code().equals("REPRESENTATION_RULE_CONFLICT"))
                .findFirst().orElseThrow(() -> new AssertionError(failure.getMessage()));
        assertEquals(2, diagnostic.migrations().size());
        assertTrue(diagnostic.migrations().stream().allMatch(value ->
                value.kind() == love.crysh.mixinta.model.MigrationKind.RETURN_VALUE));
        before.forEach((name, bytes) -> org.junit.jupiter.api.Assertions.assertArrayEquals(bytes, input.get(name)));
    }

    @Test
    void permitsTwoDifferentEncodersAtTheSameArithmeticInstruction() throws Exception {
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.Subject", "package sample; public final class Subject { public static long first(){return 1;} public static long second(){return 2;} public static long run(){return first()+second();}}",
                "sample.BlockPos", "package sample; public record BlockPos(long value){}",
                "sample.OtherPos", "package sample; public record OtherPos(long value){}",
                "sample.FirstRules", "package sample; public class FirstRules { @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.ENCODE) public static long encode(BlockPos value){return value.value()+10;} }",
                "sample.SecondRules", "package sample; public class SecondRules { @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.ENCODE) public static long encode(OtherPos value){return value.value()+20;} }",
                "sample.SubjectMixin", """
                        package sample;
                        @org.spongepowered.asm.mixin.Mixin(value=Subject.class,remap=false)
                        public class SubjectMixin {
                            @love.crysh.mixinta.anno.TypedOverwrite(method="first()J",returns=@love.crysh.mixinta.anno.ReturnMigration(rules=FirstRules.class))
                            public static BlockPos first(){return new BlockPos(100);}
                            @love.crysh.mixinta.anno.TypedOverwrite(method="second()J",returns=@love.crysh.mixinta.anno.ReturnMigration(rules=SecondRules.class))
                            public static OtherPos second(){return new OtherPos(200);}
                        }
                        """)));
        assertEquals(330L, run(transform(fixture)));
    }

    @Test
    void rejectsAConflictingSourceReplacement() {
        var fixture = fixture("return lookup(position(1));", LOOKUP + """
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                    method="sample.Subject.position(J)J", binding=love.crysh.mixinta.anno.TypeRule.Binding.ARGUMENT)
                public static BlockPos source(long value){return new BlockPos(value);}
                """, true);
        var prepared = fixture.prepare();
        var failure = assertThrows(TypedOverwriteException.class,
                () -> prepared.analyze(BytecodeFixtures.mergeForCoreTest(fixture, prepared)));
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("RETURN_SOURCE_RULE_CONFLICT")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"return lookup(legacy(4294967297L));", "long value=legacy(4294967297L);return lookup(value);"})
    void rejectsSourceReplacementOverlappingANumericTargetMigration(String body) {
        assertSourceTargetConflict(body, "public static double legacy(long value){return value+0.5;}",
                "RETURN_SOURCE_RULE_CONFLICT");
    }

    @ParameterizedTest
    @ValueSource(strings = {"return lookup(legacy(4294967297L));", "long value=legacy(4294967297L);return lookup(value);"})
    void rejectsSourceReplacementOverlappingAParameterDescriptorMigration(String body) {
        assertSourceTargetConflict(body, "public static long legacy(double value){return (long)value;}",
                "SOURCE_TARGET_RULE_CONFLICT");
    }

    @Test
    void doesNotTreatAnUnusedSourceRuleAsATargetConflict() throws Exception {
        var fixture = fixture("return legacy(7L);", """
                @love.crysh.mixinta.anno.TypedOverwrite(method="legacy(J)J")
                public static double legacy(long value){return value+0.5;}
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                    method="sample.Subject.legacy(J)J",binding=love.crysh.mixinta.anno.TypeRule.Binding.ARGUMENT)
                public static BlockPos source(long value){return new BlockPos(value);}
                """, true);
        assertEquals(7L, run(transform(fixture)));
    }

    private static void assertSourceTargetConflict(String body, String implementation, String code) {
        var fixture = fixture(body, LOOKUP + """
                @love.crysh.mixinta.anno.TypedOverwrite(method="legacy(J)J")
                %s
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                    method="sample.Subject.legacy(J)J",binding=love.crysh.mixinta.anno.TypeRule.Binding.ARGUMENT)
                public static BlockPos source(long value){return new BlockPos(value);}
                """.formatted(implementation), true);
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var before = ClassFiles.snapshot(input);
        var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(input));
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals(code)),
                failure.getMessage());
        before.forEach((name, bytes) -> org.junit.jupiter.api.Assertions.assertArrayEquals(bytes, input.get(name)));
    }

    @Test
    void preservesAssignmentCopiesAndDiscards() throws Exception {
        var fixture = fixture("position(9L); long first,second; first=second=position(4294967297L); return lookup(first)+lookup(second);", LOOKUP, true);
        assertEquals(8589934594L, run(transform(fixture)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"java.util.List<Long>", "java.util.Map<String,Long>"})
    void updatesContainerHelperSignatures(String type) throws Exception {
        boolean map = type.startsWith("java.util.Map");
        String body = map
                ? "java.util.Map<String,Long> values=new java.util.HashMap<>(); values.put(\"key\",position(4294967297L)); return consume(values);"
                : "java.util.List<Long> values=new java.util.ArrayList<>(); values.add(position(4294967297L)); return consume(values);";
        String read = map ? "values.get(\"key\")" : "values.get(0)";
        var output = transform(fixture(body, LOOKUP, true,
                "private static long consume(" + type + " values){return lookup(" + read + ");}", null));
        assertEquals(4294967297L, run(output));
        var method = ClassFiles.read(output.get("sample/Subject")).methods.stream().filter(candidate -> candidate.name.equals("consume")).findFirst().orElseThrow();
        assertTrue(method.signature.contains("Lsample/BlockPos;"), method.signature);
    }

    @Test
    void rejectsAnOldScalarHelperWritingIntoMigratedStorage() {
        var fixture = fixture("java.util.Queue<Long> values=new java.util.ArrayDeque<>(); values.add(position(1)); put(values,position(2)); return values.remove();",
                "", true, "private static void put(java.util.Queue<Long> values,long value){values.add(value);}", null);
        var prepared = fixture.prepare();
        var failure = assertThrows(TypedOverwriteException.class,
                () -> prepared.analyze(BytecodeFixtures.mergeForCoreTest(fixture, prepared)));
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.method() != null && diagnostic.method().name().equals("put")));
    }

    @Test
    void connectsAnExplicitParameterMigrationOnAContainerWriter() throws Exception {
        var fixture = fixture("java.util.Queue<Long> values=new java.util.ArrayDeque<>(); put(values,position(4294967297L)); return lookup(values.remove());",
                LOOKUP + """
                @love.crysh.mixinta.anno.TypedOverwrite(method="put(Ljava/util/Queue;J)V",parameters=
                    @love.crysh.mixinta.anno.ParameterMigration(parameter=1,rules=SubjectMixin.class))
                private static void put(java.util.Queue<Long> values,BlockPos value){values.add(value.asLong());}
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                    method="sample.BlockPos.asLong()J")
                public static BlockPos keep(BlockPos value){return value;}
                """, true, "private static void put(java.util.Queue<Long> values,long value){values.add(value);}", null);
        assertEquals(4294967297L, run(transform(fixture)));
    }

    @Test
    void preservesACompatibleObjectElementSignature() throws Exception {
        var output = transform(fixture("java.util.List<Object> values=new java.util.ArrayList<>(); values.add(position(4294967297L)); return lookup((Long)values.get(0));", LOOKUP, true));
        assertEquals(4294967297L, run(output));
        var method = ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")), "run", "()J");
        assertTrue(method.localVariables.stream().anyMatch(local -> "Ljava/util/List<Ljava/lang/Object;>;".equals(local.signature)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"values", "entries", "sublist", "iterator", "recursive-helper"})
    void propagatesThroughDerivedViewsAndPrivateReturnHelpers(String scenario) throws Exception {
        String body = switch (scenario) {
            case "values" -> "java.util.Map<String,Long> values=new java.util.HashMap<>(); values.put(\"key\",position(4294967297L)); java.util.Collection<Long> view=values.values(); return lookup(view.iterator().next());";
            case "entries" -> "java.util.Map<String,Long> values=new java.util.HashMap<>(); values.put(\"key\",position(4294967297L)); java.util.Map.Entry<String,Long> entry=values.entrySet().iterator().next(); return lookup(entry.getValue());";
            case "sublist" -> "java.util.List<Long> values=new java.util.ArrayList<>(); values.add(position(4294967297L)); java.util.List<Long> view=values.subList(0,1); return lookup(view.get(0));";
            case "iterator" -> "java.util.List<Long> values=new java.util.ArrayList<>(); values.add(position(4294967297L)); return consume(values.iterator());";
            case "recursive-helper" -> "java.util.List<Long> values=create(2); values.add(position(4294967297L)); return lookup(values.get(0));";
            default -> throw new IllegalArgumentException(scenario);
        };
        String extra = scenario.equals("iterator") ? "private static long consume(java.util.Iterator<Long> values){return lookup(values.next());}"
                : scenario.equals("recursive-helper") ? "private static java.util.List<Long> create(int depth){return depth==0?new java.util.ArrayList<>():create(depth-1);}"
                : "";
        assertEquals(4294967297L, run(transform(fixture(body, LOOKUP, true, extra, null))));
    }

    @Test
    void propagatesThroughAnExplicitCustomContainerContract() throws Exception {
        var fixture = fixture("Box<Long> values=new Box<>(); values.put(position(4294967297L)); return lookup(values.get());", LOOKUP, true);
        var mixin = ClassFiles.read(fixture.mixins().get("sample/SubjectMixin"));
        var annotations = new org.objectweb.asm.tree.AnnotationNode("Llove/crysh/mixinta/anno/ContainerRule$List;");
        List<org.objectweb.asm.tree.AnnotationNode> contracts = new java.util.ArrayList<>();
        for (String[] contract : List.of(new String[]{"sample.Box.<init>()V", "ALLOCATE"},
                new String[]{"sample.Box.put(Ljava/lang/Object;)V", "WRITE"}, new String[]{"sample.Box.get()Ljava/lang/Object;", "READ"})) {
            var annotation = new org.objectweb.asm.tree.AnnotationNode("Llove/crysh/mixinta/anno/ContainerRule;");
            annotation.values = new java.util.ArrayList<>(List.of("method", contract[0], "operation",
                    new String[]{"Llove/crysh/mixinta/anno/ContainerRule$Operation;", contract[1]}));
            if (contract[1].equals("WRITE")) annotation.values.addAll(List.of("parameter", 0));
            contracts.add(annotation);
        }
        annotations.values = new java.util.ArrayList<>(List.of("value", contracts));
        if (mixin.visibleAnnotations == null) mixin.visibleAnnotations = new java.util.ArrayList<>();
        mixin.visibleAnnotations.add(annotations);
        ClassWriter writer = new ClassWriter(0);
        mixin.accept(writer);
        fixture.mixins().put("sample/SubjectMixin", writer.toByteArray());
        assertEquals(4294967297L, run(transform(fixture)));
    }

    @Test
    void keepsEncoderCallsInsideTheOriginalTryCatchRegion() throws Exception {
        var fixture = fixture("try{long value=position(7); return value+2;}catch(NullPointerException expected){return 23;}",
                "", true, "", "public static BlockPos position(long value){return null;}");
        assertEquals(23L, run(transform(fixture)));
    }

    @Test
    void rejectsAnOpaqueObjectConsumerOfTheOldBoxedValue() {
        var fixture = fixture("Object value=position(7); inspect(value); return 1;", "", true,
                "private static void inspect(Object value){if(value instanceof Long)calls++;}", null);
        var prepared = fixture.prepare();
        var failure = assertThrows(TypedOverwriteException.class,
                () -> prepared.analyze(BytecodeFixtures.mergeForCoreTest(fixture, prepared)));
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("UNSUPPORTED_REFERENCE_USE")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"java.util.ArrayList", "java.util.ArrayDeque", "java.util.LinkedList"})
    void returnDeclarationAloneStartsContainerPropagation(String container) throws Exception {
        String store = container.equals("java.util.ArrayList")
                ? "java.util.List<Long> values=new java.util.ArrayList<>(); values.add(value); return values.get(0);"
                : "java.util.Queue<Long> values=new " + container + "<>(); values.add(value); return values.remove();";
        var output = transform(fixture("long value=position(4294967297L);" + store, "", true));
        assertEquals(1L, run(output));
        var run = ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")), "run", "()J");
        assertTrue(run.localVariables.stream().anyMatch(local -> local.signature != null && local.signature.contains("Lsample/BlockPos;")));
        assertFalse(java.util.Arrays.stream(run.instructions.toArray()).anyMatch(instruction ->
                instruction instanceof MethodInsnNode call && call.owner.equals("java/lang/Long")));
    }

    @Test
    void propagatesThroughMapValuesAndKeepsTheInputKeyType() throws Exception {
        var output = transform(fixture("java.util.Map<String,Long> values=new java.util.HashMap<>();"
                + "values.put(\"key\",position(4294967297L)); return lookup(values.get(\"key\"));", LOOKUP, true));
        assertEquals(4294967297L, run(output));
    }

    @Test
    void keepsPreviousDynamicResultsInsideALoop() throws Exception {
        var output = transform(fixture("long current=position(4294967297L); long sum=0;"
                + "for(int i=0;i<3;i++){long previous=current; current=position(4294967298L+i); sum+=lookup(previous);} return sum;", LOOKUP, true));
        assertEquals(12884901894L, run(output));
    }

    @ParameterizedTest
    @CsvSource({"value ^ 3L,2", "value + 4L,5", "value - 3L,-2", "value * 7L,7",
            "value / 1L,1", "value % 2L,1", "value & 3L,1", "value | 2L,3",
            "value << 2,4", "value >> 1,0", "value >>> 1,0", "-value,-1", "(int)value,1"})
    void encodesLongOperationsAtTheirOperands(String expression, long expected) throws Exception {
        assertEquals(expected, run(transform(fixture("long value=position(4294967297L); return " + expression + ";", "", true))));
    }

    @Test
    void rejectsAnArithmeticResultRequiredAsAReference() {
        var fixture = fixture("long value=position(4294967297L); return lookup(value ^ 3L);", LOOKUP, true);
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(input));
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("MISSING_PRODUCER_RULE")));
    }

    @Test
    void reportsMissingEncoderWithTheReturnValueContext() {
        var fixture = fixture("long value=position(1L); return value ^ 2L;", "", false);
        var prepared = fixture.prepare();
        var failure = assertThrows(TypedOverwriteException.class,
                () -> prepared.analyze(BytecodeFixtures.mergeForCoreTest(fixture, prepared)));
        assertTrue(failure.getMessage().contains("return value: long -> BlockPos"), failure.getMessage());
        assertTrue(failure.getMessage().contains("operand=0"), failure.getMessage());
    }

    @Test
    void keepsNullableReturnsUntilAnExplicitReadBoundary() throws Exception {
        var fixture = fixture("position(1); return 7L;", "", false, "", "public static BlockPos position(long value){return null;}");
        assertEquals(7L, run(transform(fixture)));
    }

    @Test
    void rejectsMixedOldAndNewContainerWritesWithoutARepresentationRule() {
        var fixture = fixture("java.util.Queue<Long> values=new java.util.ArrayDeque<>(); values.add(position(1)); values.add(3L); return values.remove();", "", true);
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        Map<String, byte[]> before = ClassFiles.snapshot(input);
        var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(input));
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("MISSING_PRODUCER_RULE")));
        before.forEach((name, bytes) -> org.junit.jupiter.api.Assertions.assertArrayEquals(bytes, input.get(name)));
    }

    @Test
    void rejectsAnUnknownContainerSourceMergedWithAKnownStorage() {
        var fixture = fixture("java.util.Queue<Long> local=new java.util.ArrayDeque<>(); java.util.Queue<Long> selected=flag?local:external; selected.add(position(1)); return lookup(local.remove());",
                LOOKUP, true, "public static boolean flag; public static java.util.Queue<Long> external;", null);
        var prepared = fixture.prepare();
        var failure = assertThrows(TypedOverwriteException.class,
                () -> prepared.analyze(BytecodeFixtures.mergeForCoreTest(fixture, prepared)));
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("UNRESOLVED_CONTAINER")));
    }

    @Test
    void rejectsNonPrivateContainerHelperBoundaries() {
        var fixture = fixture("java.util.List<Long> values=new java.util.ArrayList<>(); values.add(position(1)); return consume(values);", LOOKUP, true,
                "public static long consume(java.util.List<Long> values){return lookup(values.get(0));}", null);
        var prepared = fixture.prepare();
        var failure = assertThrows(TypedOverwriteException.class,
                () -> prepared.analyze(BytecodeFixtures.mergeForCoreTest(fixture, prepared)));
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("UNSUPPORTED_RETURN_CONTAINER_USE")));
    }

    @Test
    void retainsNullUnboxingFailureAtTheReadHelper() throws Exception {
        var fixture = fixture("java.util.Queue<Long> values=new java.util.LinkedList<>(); values.add(position(1)); try{return values.poll();}catch(NullPointerException failure){return 9;}",
                "", true, "", "public static BlockPos position(long value){return null;}");
        var output = transform(fixture);
        assertEquals(9L, run(output));
    }

    @Test
    void reportsLocalCapacityBeforeApplyingStackAdaptation() {
        var fixture = fixture("long first,second;first=second=position(1);return lookup(first)+lookup(second);", LOOKUP, true);
        var subject = ClassFiles.read(fixture.originals().get("sample/Subject"));
        ClassFiles.findMethod(subject, "run", "()J").maxLocals = 65535;
        ClassWriter writer = new ClassWriter(0);
        subject.accept(writer);
        fixture.originals().put("sample/Subject", writer.toByteArray());
        var prepared = fixture.prepare();
        var failure = assertThrows(TypedOverwriteException.class,
                () -> prepared.analyze(BytecodeFixtures.mergeForCoreTest(fixture, prepared)));
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("LOCAL_VARIABLE_LIMIT")));
    }

    @Test
    void preservesSlotReuseWithoutDebugMetadata() throws Exception {
        var fixture = fixture("long result=0;{long value=position(4294967297L);result=lookup(value);} {double value=3.5; result+=(long)value;}return result;", LOOKUP, true);
        var subject = ClassFiles.read(fixture.originals().get("sample/Subject"));
        subject.methods.forEach(method -> method.localVariables = null);
        ClassWriter writer = new ClassWriter(0);
        subject.accept(writer);
        fixture.originals().put("sample/Subject", writer.toByteArray());
        assertEquals(4294967300L, run(transform(fixture)));
    }

    @Test
    void requiresAnExplicitReturnDeclaration() {
        var fixture = fixture("return position(1);", "", true);
        var mixin = ClassFiles.read(fixture.mixins().get("sample/SubjectMixin"));
        var method = mixin.methods.stream().filter(candidate -> candidate.name.equals("position")).findFirst().orElseThrow();
        var annotation = method.visibleAnnotations.stream().filter(value -> value.desc.endsWith("/TypedOverwrite;")).findFirst().orElseThrow();
        int returns = annotation.values.indexOf("returns");
        annotation.values.remove(returns + 1);
        annotation.values.remove(returns);
        ClassWriter writer = new ClassWriter(0);
        mixin.accept(writer);
        fixture.mixins().put("sample/SubjectMixin", writer.toByteArray());
        var failure = assertThrows(TypedOverwriteException.class, fixture::prepare);
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("MISSING_RETURN_VALUE_MIGRATION")));
    }

    @Test
    void reportsDuplicateReturnValueDeclarationsInTheScalarContext() {
        var fixture = fixture("return position(1);", "", true);
        var mixin = ClassFiles.read(fixture.mixins().get("sample/SubjectMixin"));
        var method = mixin.methods.stream().filter(candidate -> candidate.name.equals("position")).findFirst().orElseThrow();
        var annotation = method.visibleAnnotations.stream().filter(value -> value.desc.endsWith("/TypedOverwrite;")).findFirst().orElseThrow();
        int returns = annotation.values.indexOf("returns") + 1;
        var declaration = ((List<?>) annotation.values.get(returns)).getFirst();
        annotation.values.set(returns, List.of(declaration, declaration));
        ClassWriter writer = new ClassWriter(0);
        mixin.accept(writer);
        fixture.mixins().put("sample/SubjectMixin", writer.toByteArray());
        var failure = assertThrows(TypedOverwriteException.class, fixture::prepare);
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("INVALID_RETURN_VALUE_MIGRATION")),
                failure.getMessage());
        assertFalse(failure.getMessage().contains("return container"), failure.getMessage());
    }

    @Test
    void reportsInvalidReturnRulesWithoutAGenericSignatureContext() {
        var fixture = fixture("return position(1);", "", true);
        var mixin = ClassFiles.read(fixture.mixins().get("sample/SubjectMixin"));
        var encoder = mixin.methods.stream().filter(method -> method.name.equals("encode")).findFirst().orElseThrow();
        encoder.access &= ~Opcodes.ACC_STATIC;
        ClassWriter writer = new ClassWriter(0);
        mixin.accept(writer);
        fixture.mixins().put("sample/SubjectMixin", writer.toByteArray());
        var failure = assertThrows(TypedOverwriteException.class, fixture::prepare);
        var diagnostic = failure.diagnostics().stream().filter(value -> value.code().equals("INVALID_RETURN_VALUE_MIGRATION"))
                .findFirst().orElseThrow();
        assertTrue(diagnostic.signatureContext() == null);
        assertTrue(failure.getMessage().contains("return value: long -> BlockPos"), failure.getMessage());
    }

    @ParameterizedTest
    @MethodSource("stackShapes")
    void rewritesStackPermutationsUsingTheOriginalLogicalValues(StackShape shape) throws Exception {
        var fixture = fixture("return 7;", "", true,
                "public static long trace; private static void putLong(long value){trace=trace*10+value;} private static void putInt(int value){trace=trace*10+value;}", null);
        var subject = ClassFiles.read(fixture.originals().get("sample/Subject"));
        var method = ClassFiles.findMethod(subject, "run", "()J");
        method.instructions.clear();
        method.localVariables.clear();
        method.tryCatchBlocks.clear();
        for (char value : shape.inputs().toCharArray()) {
            switch (value) {
                case 'R' -> {
                    method.instructions.add(new LdcInsnNode(4294967297L));
                    method.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "sample/Subject", "position", "(J)J", false));
                }
                case 'J' -> method.instructions.add(new LdcInsnNode(5L));
                case 'I' -> method.instructions.add(new LdcInsnNode(3));
                default -> throw new IllegalArgumentException(shape.inputs());
            }
        }
        method.instructions.add(new InsnNode(shape.opcode()));
        long expected = 0;
        for (int index = shape.output().length() - 1; index >= 0; index--) {
            char value = shape.output().charAt(index);
            expected = expected * 10 + (value == 'R' ? 1 : value == 'J' ? 5 : 3);
            method.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "sample/Subject", value == 'I' ? "putInt" : "putLong",
                    value == 'I' ? "(I)V" : "(J)V", false));
        }
        method.instructions.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETSTATIC, "sample/Subject", "trace", "J"));
        method.instructions.add(new InsnNode(Opcodes.LRETURN));
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        subject.accept(writer);
        fixture.originals().put("sample/Subject", writer.toByteArray());
        assertEquals(expected, run(transform(fixture)), shape.toString());
    }

    private record StackShape(int opcode, String inputs, String output) { }

    private static Stream<StackShape> stackShapes() {
        return Stream.of(
                new StackShape(Opcodes.POP2, "R", ""),
                new StackShape(Opcodes.DUP2, "R", "RR"),
                new StackShape(Opcodes.DUP_X2, "RI", "IRI"),
                new StackShape(Opcodes.DUP2_X1, "IR", "RIR"),
                new StackShape(Opcodes.DUP2_X2, "JR", "RJR"),
                new StackShape(Opcodes.DUP2_X2, "RJ", "JRJ"),
                new StackShape(Opcodes.DUP2_X2, "IIR", "RIIR"),
                new StackShape(Opcodes.DUP2_X2, "RII", "IIRII"));
    }

    private static BytecodeFixtures.Fixture fixture(String body, String extraMixin, boolean encoder) {
        return fixture(body, extraMixin, encoder, "", null);
    }

    private static BytecodeFixtures.Fixture fixture(String body, String extraMixin, boolean encoder,
            String subjectMethods, String implementation) {
        String encoding = encoder ? """
                @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.ENCODE)
                public static long encode(BlockPos value) { return value.asLong(); }
                """ : "";
        return BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.Subject", "package sample; public final class Subject { public static int calls;"
                        + "private static long position(long value){calls++;return (int)value;}"
                        + "private static long lookup(long value){return value;}"
                        + "private static long legacy(long value){return value;}"
                        + subjectMethods
                        + "public static long run(){" + body + "}}",
                "sample.BlockPos", "package sample; public record BlockPos(long value){public long asLong(){return (int)value;}}",
                "sample.Box", "package sample; public final class Box<T>{private T value; public Box(){} public void put(T value){this.value=value;} public T get(){return value;}}",
                "sample.SubjectMixin", """
                        package sample;
                        @org.spongepowered.asm.mixin.Mixin(value=Subject.class,remap=false)
                        public class SubjectMixin {
                            @love.crysh.mixinta.anno.TypedOverwrite(method="position(J)J", returns=
                                @love.crysh.mixinta.anno.ReturnMigration(rules=SubjectMixin.class))
                            %s
                            @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.READ)
                            public static BlockPos read(BlockPos value){return java.util.Objects.requireNonNull(value);}
                            %s
                            %s
                        }
                        """.formatted(implementation == null
                                ? "public static BlockPos position(long value){Subject.calls++;return new BlockPos(value);}" : implementation,
                                encoding, extraMixin))));
    }

    private static Map<String, byte[]> transform(BytecodeFixtures.Fixture fixture) {
        var prepared = fixture.prepare();
        var output = prepared.analyze(BytecodeFixtures.mergeForCoreTest(fixture, prepared)).apply();
        BytecodeFixtures.verify(output);
        return output;
    }

    private static Object run(Map<String, byte[]> output) throws Exception {
        return BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("run").invoke(null);
    }
}
