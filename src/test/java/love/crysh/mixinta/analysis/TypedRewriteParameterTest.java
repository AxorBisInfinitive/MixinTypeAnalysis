package love.crysh.mixinta.analysis;

import love.crysh.mixinta.analysis.declaration.MixinAnnotations;
import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.diagnostic.TypedOverwriteException;
import love.crysh.mixinta.testsupport.BytecodeFixtures;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TypedRewriteParameterTest {
    private static final Map<String, String> TYPES = Map.of(
            "sample.Pos", "package sample; public record Pos(long value) { public long packed(){return value;} }",
            "sample.Other", "package sample; public record Other(long value) {}",
            "sample.Legacy", "package sample; public final class Legacy { public static long add(long a,long b){return a+b;} public static long create(){return 7;} }");
    private static final String DECLARATION = """
            @love.crysh.mixinta.anno.TypedRewriteParameter(method="add(JJI)J",remap=false)
            private static Pos add(Pos a, Pos b, int count){return null;}
            """;
    private static final String ALGORITHM = """
            @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ALGORITHM,
                    method="sample.Legacy.add(JJ)J")
            private static Pos addPositions(Pos a,Pos b){return new Pos(a.value()+b.value());}
            """;
    private static final String SOURCE = """
            @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                    method="sample.Pos.packed()J")
            private static Pos keep(Pos value){return value;}
            """;

    @Test
    void propagatesAlgorithmResultsAcrossLoopAndBranches() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                private static long add(long a,long b,int count){
                    long result=a;
                    for(int i=0;i<count;i++){
                        if((i&1)==0) result=Legacy.add(result,b);
                        else result=Legacy.add(b,result);
                    }
                    return result;
                }
                """, DECLARATION + ALGORITHM, TYPES);
        var preparation = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, preparation);
        byte[] unchanged = input.get("sample/Subject").clone();
        var plan = preparation.analyze(input);
        var output = plan.apply();
        BytecodeFixtures.verify(output);
        assertArrayEquals(unchanged, input.get("sample/Subject"));
        assertArrayEquals(output.get("sample/Subject"), plan.apply().get("sample/Subject"));
        assertEquals(35L, invoke(output, "add", 7L, 4L, 7));
        assertEquals(7L, invoke(output, "add", 7L, 4L, 0));
        var transformed = ClassFiles.read(output.get("sample/Subject"));
        var method = ClassFiles.findMethod(transformed, "add", "(Lsample/Pos;Lsample/Pos;I)Lsample/Pos;");
        assertNotNull(ClassFiles.annotation(method.visibleAnnotations, MixinAnnotations.TYPED_REWRITE_PARAMETER));
        assertTrue(Arrays.stream(method.instructions.toArray()).anyMatch(instruction -> instruction.getOpcode() == Opcodes.ARETURN));
        assertFalse(Arrays.stream(method.instructions.toArray()).filter(MethodInsnNode.class::isInstance)
                .map(MethodInsnNode.class::cast).anyMatch(call -> call.owner.equals("sample/Legacy")));
    }

    @Test
    void activatesAProducerFromReturnDemandWithoutChangingParameters() throws Exception {
        var fixture = BytecodeFixtures.fixture("private static long create(){return Legacy.create();}", """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="create()J",remap=false)
                private static Pos create(){return null;}
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ALGORITHM,
                        method="sample.Legacy.create()J")
                private static Pos createPosition(){return new Pos(123456789L);}
                """, TYPES);
        var output = fixture.transform();
        BytecodeFixtures.verify(output);
        var loader = BytecodeFixtures.loader(output);
        var method = loader.loadClass("sample.Subject").getDeclaredMethod("create");
        method.setAccessible(true);
        Object value = method.invoke(null);
        assertEquals(123456789L, value.getClass().getMethod("value").invoke(value));
    }

    @Test
    void returnsMigratedParameterDirectlyThroughFinally() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                public static int visits;
                private static long add(long a,long b,int count){
                    try { if(count==0)return a; return b; }
                    finally {visits++;}
                }
                """, DECLARATION, TYPES);
        var output = fixture.transform();
        BytecodeFixtures.verify(output);
        assertEquals(9L, invoke(output, "add", 7L, 9L, 1));
    }

    @Test
    void propagatesNewReturnToAnExistingTypedOverwriteConsumer() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                private static long add(long a,long b,int count){long result=Legacy.add(a,b);return result;}
                private static String format(long value){return Long.toString(value);}
                public static String run(){long value=add(new Pos(2147483648L).packed(),new Pos(4).packed(),0);return format(value);}
                """, DECLARATION + ALGORITHM + SOURCE + """
                @TypedOverwrite(method="format(J)Ljava/lang/String;")
                private static String format(Pos value){return Long.toString(value.value());}
                """, TYPES);
        var output = fixture.transform();
        BytecodeFixtures.verify(output);
        assertEquals("2147483652", BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("run").invoke(null));
    }

    @Test
    void rejectsAnUncoveredReturnBranchBeforePublishing() {
        var fixture = BytecodeFixtures.fixture("private static long add(long a,long b,int count){if(count==0)return a;return 0L;}",
                DECLARATION, TYPES);
        var preparation = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, preparation);
        byte[] before = input.get("sample/Subject").clone();
        var failure = assertThrows(TypedOverwriteException.class, () -> preparation.analyze(input));
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("MIXED_PARAMETER_REWRITE_SOURCE")));
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> !diagnostic.propagation().isEmpty()
                && diagnostic.migrations().stream().anyMatch(requirement ->
                        requirement.kind() == love.crysh.mixinta.model.MigrationKind.RETURN_VALUE)));
        assertArrayEquals(before, input.get("sample/Subject"));
    }

    @Test
    void encodesAnExplicitLongReturnBoundary() throws Exception {
        var fixture = BytecodeFixtures.fixture("private static long add(long a,long b){return Legacy.add(a,b);}", """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="add(JJ)J",remap=false)
                private static long add(Pos a,Pos b){return 0;}
                """ + ALGORITHM + """
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ENCODE)
                private static long encode(Pos value){return value.value();}
                """, TYPES);
        var output = fixture.transform();
        BytecodeFixtures.verify(output);
        var loader = BytecodeFixtures.loader(output);
        Class<?> pos = loader.loadClass("sample.Pos");
        var method = loader.loadClass("sample.Subject").getDeclaredMethod("add", pos, pos);
        method.setAccessible(true);
        assertEquals(16L, method.invoke(null, pos.getConstructor(long.class).newInstance(7L), pos.getConstructor(long.class).newInstance(9L)));
    }

    @Test
    void selectsIntermediateRepresentationFromTheNextHelperInput() throws Exception {
        Map<String, String> types = new LinkedHashMap<>(TYPES);
        types.put("sample.Legacy", """
                package sample;
                public final class Legacy {
                    public static long add(long a, long b) { return a + b; }
                    public static long finish(long value) { return value; }
                }
                """);
        var fixture = BytecodeFixtures.fixture("""
                private static long add(long a, long b, int count) {
                    long intermediate = Legacy.add(a, b);
                    return Legacy.finish(intermediate);
                }
                """, DECLARATION + ALGORITHM + """
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ALGORITHM,
                        method="sample.Legacy.add(JJ)J")
                private static Other combine(Pos a, Pos b) { return new Other(a.value() + b.value() + 100); }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ALGORITHM,
                        method="sample.Legacy.finish(J)J")
                private static Pos finish(Other value) { return new Pos(value.value() + 1000); }
                """, types);
        var output = fixture.transform();
        BytecodeFixtures.verify(output);
        assertEquals(1116L, invoke(output, "add", 7, 9, 0));
    }

    @Test
    void reportsAlgorithmAmbiguityAfterConstraintsConverge() {
        var fixture = BytecodeFixtures.fixture(
                "private static long add(long a, long b, int count) { return Legacy.add(a, b); }",
                DECLARATION + ALGORITHM + """
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ALGORITHM,
                        method="sample.Legacy.add(JJ)J")
                private static Pos another(Pos a, Pos b) { return a; }
                """, TYPES);
        var failure = assertThrows(TypedOverwriteException.class, fixture::transform);
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic ->
                diagnostic.code().equals("AMBIGUOUS_PARAMETER_REWRITE_OPERATION")));
    }

    @Test
    void activatesSourceInsideTheBodyAndReplaysInsertedInstructions() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                private static long add(long a, long b, int count) {
                    long extra = new Pos(13).packed();
                    return Legacy.add(Legacy.add(a, b), extra);
                }
                """, DECLARATION + ALGORITHM + SOURCE, TYPES);
        var preparation = fixture.prepare();
        var plan = preparation.analyze(BytecodeFixtures.mergeForCoreTest(fixture, preparation));
        var output = plan.apply();
        BytecodeFixtures.verify(output);
        assertArrayEquals(output.get("sample/Subject"), plan.apply().get("sample/Subject"));
        assertEquals(29L, invoke(output, "add", 7, 9, 0));
    }

    @Test
    void rewritesMutuallyRecursiveTargetsUsingFrozenContracts() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                private static long add(long a, long b, int count) {
                    if (count == 0) return a;
                    return other(Legacy.add(a, b), b, count - 1);
                }
                private static long other(long a, long b, int count) {
                    if (count == 0) return a;
                    return add(Legacy.add(a, b), b, count - 1);
                }
                """, DECLARATION + """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="other(JJI)J", remap=false)
                private static Pos other(Pos a, Pos b, int count) { return null; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ALGORITHM,
                        migration="sample.SubjectMixin.add(Lsample/Pos;Lsample/Pos;I)Lsample/Pos;",
                        method="sample.Legacy.add(JJ)J")
                private static Pos forAdd(Pos a, Pos b) { return new Pos(a.value() + b.value()); }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ALGORITHM,
                        migration="sample.SubjectMixin.other(Lsample/Pos;Lsample/Pos;I)Lsample/Pos;",
                        method="sample.Legacy.add(JJ)J")
                private static Pos forOther(Pos a, Pos b) { return new Pos(a.value() + b.value()); }
                """, TYPES);
        var output = fixture.transform();
        BytecodeFixtures.verify(output);
        assertEquals(35L, invoke(output, "add", 7, 4, 7));
    }

    @Test
    void keepsImplicitRulesLocalToTheirOwnMigrationMixin() throws Exception {
        var first = BytecodeFixtures.fixture(
                "private static long add(long a, long b, int count) { return Legacy.add(a, b); }",
                DECLARATION + ALGORITHM.replace("a.value()+b.value()", "a.value()+b.value()+100"), TYPES);
        assertEquals(107L, invoke(first.transform(), "add", 7, 0, 0));
        Map<String, String> sources = Map.of(
                "sample.Second", """
                        package sample;
                        public final class Second {
                            private static long add(long a, long b, int count) { return Legacy.add(a, b); }
                        }
                        """,
                "sample.SecondMixin", """
                        package sample;
                        @org.spongepowered.asm.mixin.Mixin(value=Second.class, remap=false)
                        public class SecondMixin {
                            @love.crysh.mixinta.anno.TypedRewriteParameter(method="add(JJI)J", remap=false)
                            private static Pos add(Pos a, Pos b, int count) { return null; }
                            @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ALGORITHM,
                                    method="sample.Legacy.add(JJ)J")
                            private static Pos sum(Pos a, Pos b) { return new Pos(a.value() + b.value() + 200); }
                        }
                        """,
                "sample.Pos", TYPES.get("sample.Pos"),
                "sample.Legacy", TYPES.get("sample.Legacy"));
        var second = BytecodeFixtures.split(BytecodeFixtures.compile(sources));
        Map<String, byte[]> originals = new LinkedHashMap<>(first.originals());
        originals.putAll(second.originals());
        Map<String, byte[]> mixins = new LinkedHashMap<>(first.mixins());
        mixins.putAll(second.mixins());
        for (boolean reversed : List.of(false, true)) {
            Map<String, byte[]> orderedMixins = new LinkedHashMap<>();
            var entries = new ArrayList<>(mixins.entrySet());
            if (reversed) java.util.Collections.reverse(entries);
            entries.forEach(entry -> orderedMixins.put(entry.getKey(), entry.getValue()));
            var output = new BytecodeFixtures.Fixture(originals, orderedMixins).transform();
            BytecodeFixtures.verify(output);
            var loader = BytecodeFixtures.loader(output);
            Class<?> pos = loader.loadClass("sample.Pos");
            for (String name : List.of("sample.Subject", "sample.Second")) {
                var method = loader.loadClass(name).getDeclaredMethod("add", pos, pos, int.class);
                method.setAccessible(true);
                Object result = method.invoke(null, pos.getConstructor(long.class).newInstance(7L),
                        pos.getConstructor(long.class).newInstance(0L), 0);
                assertEquals(name.equals("sample.Subject") ? 107L : 207L,
                        result.getClass().getMethod("value").invoke(result), name + " reversed=" + reversed);
            }
        }
    }

    @Test
    void rejectsAnAlgorithmBindingToAMissingDeclaration() {
        var fixture = BytecodeFixtures.fixture(
                "private static long add(long a, long b, int count) { return a; }",
                DECLARATION + ALGORITHM.replace("method=\"sample.Legacy.add(JJ)J\"",
                        "migration=\"sample.SubjectMixin.missing()Lsample/Pos;\", method=\"sample.Legacy.add(JJ)J\""), TYPES);
        var failure = assertThrows(TypedOverwriteException.class, fixture::prepare);
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("INVALID_RULE_BINDING")));
    }

    @Test
    void relocatesReusedWideParameterHalfAndMigratesStackShuffles() throws Exception {
        var fixture = BytecodeFixtures.fixture(
                "private static long add(long a, long b, int count) { return Legacy.add(a, b); }",
                DECLARATION + ALGORITHM, TYPES);
        var node = ClassFiles.read(fixture.originals().get("sample/Subject"));
        var method = ClassFiles.findMethod(node, "add", "(JJI)J");
        method.instructions.clear();
        method.localVariables = null;
        method.instructions.add(new VarInsnNode(Opcodes.LLOAD, 0));
        method.instructions.add(new InsnNode(Opcodes.DUP2));
        method.instructions.add(new InsnNode(Opcodes.POP2));
        method.instructions.add(new InsnNode(Opcodes.ICONST_1));
        method.instructions.add(new VarInsnNode(Opcodes.ISTORE, 1));
        method.instructions.add(new VarInsnNode(Opcodes.LLOAD, 2));
        method.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "sample/Legacy", "add", "(JJ)J", false));
        method.instructions.add(new InsnNode(Opcodes.LRETURN));
        Map<String, byte[]> originals = new LinkedHashMap<>(fixture.originals());
        originals.put(node.name, ClassFiles.write(node));
        var output = new BytecodeFixtures.Fixture(originals, fixture.mixins()).transform();
        BytecodeFixtures.verify(output);
        assertEquals(16L, invoke(output, "add", 7, 9, 0));
    }

    @Test
    void preservesAnOrdinaryLongAfterReferenceSlotReuse() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                public static long observed;
                private static long add(long a, long b, int count) {
                    {
                        long temporary = Legacy.add(a, b);
                        b = temporary;
                    }
                    {
                        long ordinary = 1234L;
                        observed = ordinary;
                    }
                    return b;
                }
                """, DECLARATION + ALGORITHM, TYPES);
        var output = fixture.transform();
        BytecodeFixtures.verify(output);
        assertEquals(16L, invoke(output, "add", 7, 9, 0));
    }

    @Test
    void usesAnExplicitAlgorithmRuleFromAnotherMixin() throws Exception {
        Map<String, String> types = new LinkedHashMap<>(TYPES);
        types.put("sample.RuleMixin", """
                package sample;
                @org.spongepowered.asm.mixin.Mixin(value=Subject.class, remap=false)
                public class RuleMixin {
                    @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ALGORITHM,
                            migration="sample.SubjectMixin.add(Lsample/Pos;Lsample/Pos;I)Lsample/Pos;",
                            method="sample.Legacy.add(JJ)J")
                    private static Pos combine(Pos a, Pos b) { return new Pos(a.value() + b.value()); }
                }
                """);
        var fixture = BytecodeFixtures.fixture(
                "private static long add(long a, long b, int count) { return Legacy.add(a, b); }",
                DECLARATION, types);
        var output = fixture.transform();
        BytecodeFixtures.verify(output);
        assertEquals(16L, invoke(output, "add", 7, 9, 0));
    }

    @Test
    void usesExplicitEncodersForAnUnchangedCallBoundary() throws Exception {
        var fixture = BytecodeFixtures.fixture(
                "private static long add(long a, long b) { return Legacy.add(a, b); }", """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="add(JJ)J", remap=false)
                private static long add(Pos a, Pos b) { return 0; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ENCODE)
                private static long encode(Pos value) { return value.value(); }
                """, TYPES);
        var output = fixture.transform();
        BytecodeFixtures.verify(output);
        var loader = BytecodeFixtures.loader(output);
        Class<?> pos = loader.loadClass("sample.Pos");
        var method = loader.loadClass("sample.Subject").getDeclaredMethod("add", pos, pos);
        method.setAccessible(true);
        assertEquals(16L, method.invoke(null, pos.getConstructor(long.class).newInstance(7L),
                pos.getConstructor(long.class).newInstance(9L)));
    }

    @Test
    void requiresAnEncoderForAnUnchangedLongReturn() {
        var fixture = BytecodeFixtures.fixture(
                "private static long add(long a, long b) { return Legacy.add(a, b); }", """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="add(JJ)J", remap=false)
                private static long add(Pos a, Pos b) { return 0; }
                """ + ALGORITHM, TYPES);
        var failure = assertThrows(TypedOverwriteException.class, fixture::transform);
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("MISSING_ENCODE_RULE")));
    }

    @Test
    void rejectsAHelperMergedFromAnotherSourceDespiteMatchingRuleId() {
        var fixture = BytecodeFixtures.fixture(
                "private static long add(long a, long b, int count) { return Legacy.add(a, b); }",
                DECLARATION + ALGORITHM, TYPES);
        var preparation = fixture.prepare();
        var input = new LinkedHashMap<>(BytecodeFixtures.mergeForCoreTest(fixture, preparation));
        var node = ClassFiles.read(input.get("sample/Subject"));
        var helper = node.methods.stream().filter(method -> method.name.equals("addPositions")).findFirst().orElseThrow();
        var merged = new AnnotationNode(MixinAnnotations.MERGED);
        merged.values = new ArrayList<>(List.of("mixin", "sample.UnrelatedMixin"));
        helper.visibleAnnotations.add(merged);
        input.put(node.name, ClassFiles.write(node));
        var failure = assertThrows(TypedOverwriteException.class, () -> preparation.analyze(input));
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic ->
                diagnostic.code().equals("ALGORITHM_HELPER_UNAVAILABLE")));
    }

    @Test
    void rejectsARewriteAndOverwriteWithTheSameFinalSignature() {
        var fixture = BytecodeFixtures.fixture("""
                private static long add(long a, long b, int count) { return Legacy.add(a, b); }
                private static long add(long a, int b, int count) { return a; }
                """, DECLARATION + ALGORITHM + """
                @TypedOverwrite(method="add(JII)J")
                private static Pos add(Pos a, Pos b, int count) { return a; }
                """.replace("private static Pos add", "private static Pos replacement"), TYPES);
        // 直接构造重复身份，验证准备阶段在方法投影前统一检查新签名。
        var nodes = ClassFiles.read(fixture.mixins().get("sample/SubjectMixin"));
        nodes.methods.stream().filter(method -> method.name.equals("replacement")).forEach(method -> method.name = "add");
        Map<String, byte[]> mixins = new LinkedHashMap<>(fixture.mixins());
        mixins.put(nodes.name, ClassFiles.write(nodes));
        var failure = assertThrows(TypedOverwriteException.class,
                () -> new TypedOverwriteAnalyzer().prepare(fixture.originals(), mixins));
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("SIGNATURE_COLLISION")));
    }

    @Test
    void infersDistinctLocalBindingsFromRepresentationSignatures() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                private static long add(long a, long b, int count) { return Legacy.add(a, b); }
                private static long create() { return Legacy.create(); }
                """, DECLARATION + ALGORITHM + """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="create()J", remap=false)
                private static Other create() { return null; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ALGORITHM,
                        method="sample.Legacy.create()J")
                private static Other makeOther() { return new Other(1234); }
                """, TYPES);
        var output = fixture.transform();
        BytecodeFixtures.verify(output);
        assertEquals(16L, invoke(output, "add", 7, 9, 0));
        var loader = BytecodeFixtures.loader(output);
        var method = loader.loadClass("sample.Subject").getDeclaredMethod("create");
        method.setAccessible(true);
        Object value = method.invoke(null);
        assertEquals(1234L, value.getClass().getMethod("value").invoke(value));
    }

    @Test
    void preservesInstanceReceiverAndRelocatesItsLocals() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                private int visits;
                private long add(long a, long b, int count) {
                    visits++;
                    long result = a;
                    for (int index = 0; index < count; index++) result = Legacy.add(result, b);
                    return result;
                }
                """, DECLARATION.replace("private static Pos add", "private Pos add") + ALGORITHM, TYPES);
        var output = fixture.transform();
        BytecodeFixtures.verify(output);
        var loader = BytecodeFixtures.loader(output);
        Class<?> subject = loader.loadClass("sample.Subject");
        Class<?> pos = loader.loadClass("sample.Pos");
        Object instance = subject.getConstructor().newInstance();
        var method = subject.getDeclaredMethod("add", pos, pos, int.class);
        method.setAccessible(true);
        Object result = method.invoke(instance, pos.getConstructor(long.class).newInstance(7),
                pos.getConstructor(long.class).newInstance(4), 7);
        assertEquals(35L, result.getClass().getMethod("value").invoke(result));
        var visits = subject.getDeclaredField("visits");
        visits.setAccessible(true);
        assertEquals(1, visits.get(instance));
    }

    @Test
    void resolvesAnOverwrittenConsumerBeforeItsOriginalDeclarationIsRemoved() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                private static long add(long a, long b, int count) { return route(a, b); }
                private static long route(long a, long b) { return a + b; }
                """, DECLARATION + """
                @TypedOverwrite(method="route(JJ)J")
                private static Pos route(Pos a, Pos b) { return new Pos(a.value() + b.value()); }
                """, TYPES);
        var output = fixture.transform();
        BytecodeFixtures.verify(output);
        assertEquals(16L, invoke(output, "add", 7, 9, 0));
    }

    @Test
    void splitsOneDebugLocalAcrossReferenceAndLongDefinitions() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                public static long observed;
                private static long add(long a, long b, int count) {
                    long temporary = a;
                    b = Legacy.add(temporary, b);
                    temporary = 1234L;
                    observed = temporary;
                    return b;
                }
                """, DECLARATION + ALGORITHM, TYPES);
        var output = fixture.transform();
        BytecodeFixtures.verify(output);
        var transformed = ClassFiles.read(output.get("sample/Subject"));
        var add = ClassFiles.findMethod(transformed, "add", "(Lsample/Pos;Lsample/Pos;I)Lsample/Pos;");
        var entries = add.localVariables.stream().filter(variable -> variable.name.equals("temporary")).toList();
        assertEquals(List.of("Lsample/Pos;", "J"), entries.stream().map(variable -> variable.desc).toList());
        assertEquals(entries.getFirst().end, entries.getLast().start);
        var loader = BytecodeFixtures.loader(output);
        Class<?> subject = loader.loadClass("sample.Subject");
        Class<?> pos = loader.loadClass("sample.Pos");
        var method = subject.getDeclaredMethod("add", pos, pos, int.class);
        method.setAccessible(true);
        Object value = method.invoke(null, pos.getConstructor(long.class).newInstance(7L),
                pos.getConstructor(long.class).newInstance(9L), 0);
        assertEquals(16L, value.getClass().getMethod("value").invoke(value));
        assertEquals(1234L, subject.getField("observed").get(null));
    }

    @Test
    void doesNotMigrateAnUnchangedProducerResultAtAnEncodedBoundary() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                public static long observed;
                private static long add(long a, long b, int count) {
                    long result = Legacy.add(a, b);
                    observed = result;
                    return a;
                }
                """, DECLARATION + """
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ENCODE)
                private static long encode(Pos value) { return value.value(); }
                """, TYPES);
        var output = fixture.transform();
        BytecodeFixtures.verify(output);
        assertEquals(7L, invoke(output, "add", 7, 9, 0));
    }

    @Test
    void mergesCompatibleReferenceSubtypesAtALocalAndReturn() throws Exception {
        Map<String, String> types = new LinkedHashMap<>(TYPES);
        types.put("sample.Base", "package sample; public class Base { public final long value; public Base(long value) { this.value = value; } }");
        types.put("sample.Pos", "package sample; public final class Pos extends Base { public Pos(long value) { super(value); } }");
        types.put("sample.Other", "package sample; public final class Other extends Base { public Other(long value) { super(value); } }");
        var fixture = BytecodeFixtures.fixture("""
                private static long choose(long a, long b, boolean first) {
                    long value;
                    if (first) value = a;
                    else value = b;
                    return value;
                }
                """, """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="choose(JJZ)J", remap=false)
                private static Base choose(Pos a, Other b, boolean first) { return null; }
                """, types);
        var output = fixture.transform();
        BytecodeFixtures.verify(output);
        var loader = BytecodeFixtures.loader(output);
        Class<?> pos = loader.loadClass("sample.Pos");
        Class<?> other = loader.loadClass("sample.Other");
        var method = loader.loadClass("sample.Subject").getDeclaredMethod("choose", pos, other, boolean.class);
        method.setAccessible(true);
        Object a = pos.getConstructor(long.class).newInstance(7L);
        Object b = other.getConstructor(long.class).newInstance(9L);
        assertEquals(a, method.invoke(null, a, b, true));
        assertEquals(b, method.invoke(null, a, b, false));
    }

    @Test
    void returnsReferenceSubtypesThroughACommonInterface() throws Exception {
        Map<String, String> types = new LinkedHashMap<>(TYPES);
        types.put("sample.Value", "package sample; public interface Value { long value(); }");
        types.put("sample.Pos", "package sample; public record Pos(long value) implements Value {}");
        types.put("sample.Other", "package sample; public record Other(long value) implements Value {}");
        var fixture = BytecodeFixtures.fixture(
                "private static long choose(long a, long b, boolean first) { return first ? a : b; }", """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="choose(JJZ)J", remap=false)
                private static Value choose(Pos a, Other b, boolean first) { return null; }
                """, types);
        var output = fixture.transform();
        BytecodeFixtures.verify(output);
        var loader = BytecodeFixtures.loader(output);
        Class<?> pos = loader.loadClass("sample.Pos");
        Class<?> other = loader.loadClass("sample.Other");
        var method = loader.loadClass("sample.Subject").getDeclaredMethod("choose", pos, other, boolean.class);
        method.setAccessible(true);
        Object a = pos.getConstructor(long.class).newInstance(7L);
        Object b = other.getConstructor(long.class).newInstance(9L);
        assertEquals(a, method.invoke(null, a, b, true));
        assertEquals(b, method.invoke(null, a, b, false));
    }

    @Test
    void matchesAnInheritedStaticOperationByItsFrozenDeclaration() throws Exception {
        Map<String, String> types = new LinkedHashMap<>(TYPES);
        types.put("sample.Legacy", "package sample; public class Legacy { public static long add(long a, long b) { return a + b; } }");
        types.put("sample.Child", "package sample; public final class Child extends Legacy {}");
        var fixture = BytecodeFixtures.fixture(
                "private static long add(long a, long b, int count) { return Child.add(a, b); }",
                DECLARATION + ALGORITHM, types);
        var output = fixture.transform();
        BytecodeFixtures.verify(output);
        assertEquals(16L, invoke(output, "add", 7, 9, 0));
    }

    @Test
    void preservesMigratedDiscardedSourceOperandsAndTheirEvaluation() throws Exception {
        Map<String, String> types = new LinkedHashMap<>(TYPES);
        types.put("sample.Pos", """
                package sample;
                public record Pos(long value) {
                    public long packed(long unused) { return value; }
                }
                """);
        var fixture = BytecodeFixtures.fixture("""
                public static int visits;
                private static Pos position() { visits++; return new Pos(13); }
                private static long add(long a, long b, int count) {
                    long extra = position().packed(a);
                    return Legacy.add(extra, b);
                }
                """, DECLARATION + ALGORITHM + """
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                        method="sample.Pos.packed(J)J")
                private static Pos keep(Pos value) { return value; }
                """, types);
        var output = fixture.transform();
        BytecodeFixtures.verify(output);
        var loader = BytecodeFixtures.loader(output);
        Class<?> subject = loader.loadClass("sample.Subject");
        Class<?> pos = loader.loadClass("sample.Pos");
        var method = subject.getDeclaredMethod("add", pos, pos, int.class);
        method.setAccessible(true);
        Object result = method.invoke(null, pos.getConstructor(long.class).newInstance(7L),
                pos.getConstructor(long.class).newInstance(9L), 0);
        assertEquals(22L, result.getClass().getMethod("value").invoke(result));
        assertEquals(1, subject.getField("visits").get(null));
    }

    @Test
    void aggregatesAMissingAlgorithmOwnerAsADeclarationDiagnostic() {
        var fixture = BytecodeFixtures.fixture(
                "private static long add(long a, long b, int count) { return Legacy.add(a, b); }",
                DECLARATION + ALGORITHM.replace("sample.Legacy.add(JJ)J", "sample.Missing.add(JJ)J"), TYPES);
        var failure = assertThrows(TypedOverwriteException.class, fixture::prepare);
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("MISSING_HIERARCHY")));
    }

    @Test
    void rejectsARetiredMethodHandleInsideThePreservedBody() {
        var fixture = BytecodeFixtures.fixture("""
                private static long add(long a, long b, int count) {
                    java.util.function.LongBinaryOperator operator = Subject::route;
                    return Legacy.add(a, b);
                }
                private static long route(long a, long b) { return a + b; }
                """, DECLARATION + ALGORITHM + """
                @TypedOverwrite(method="route(JJ)J")
                private static Pos route(Pos a, Pos b) { return new Pos(a.value() + b.value()); }
                """, TYPES);
        var preparation = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, preparation);
        byte[] unchanged = input.get("sample/Subject").clone();
        var failure = assertThrows(TypedOverwriteException.class, () -> preparation.analyze(input));
        var issue = failure.diagnostics().stream().filter(diagnostic -> diagnostic.code().equals("METHOD_HANDLE_NOT_IMPLEMENTED"))
                .findFirst().orElseThrow(() -> new AssertionError(failure.toString()));
        assertEquals("(JJI)J", issue.method().descriptor());
        var original = ClassFiles.findMethod(ClassFiles.read(unchanged), "add", "(JJI)J");
        assertEquals(Opcodes.INVOKEDYNAMIC, original.instructions.get(issue.instruction()).getOpcode());
        assertArrayEquals(unchanged, input.get("sample/Subject"));
    }

    private static long invoke(Map<String, byte[]> classes, String name, long a, long b, int count) throws Exception {
        var loader = BytecodeFixtures.loader(classes);
        Class<?> pos = loader.loadClass("sample.Pos");
        var method = loader.loadClass("sample.Subject").getDeclaredMethod(name, pos, pos, int.class);
        method.setAccessible(true);
        Object result = method.invoke(null, pos.getConstructor(long.class).newInstance(a),
                pos.getConstructor(long.class).newInstance(b), count);
        return (long) result.getClass().getMethod("value").invoke(result);
    }
}
