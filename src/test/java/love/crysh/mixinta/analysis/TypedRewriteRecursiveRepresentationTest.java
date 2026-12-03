package love.crysh.mixinta.analysis;

import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.diagnostic.TypedOverwriteException;
import love.crysh.mixinta.testsupport.BytecodeFixtures;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TypedRewriteRecursiveRepresentationTest {
    private static final String ROOT = """
            @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(JII)J", remap=false, recursion=true)
            public static Pos run(Pos value, double delta, int count) { return null; }
            """;
    private static final String RULE = """
            @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ALGORITHM,
                method="sample.Legacy.shift(JI)J")
            private static Pos shift(Pos value, double delta) { return new Pos(value.value() + Math.round(delta)); }
            """;

    private static Map<String, String> types(String worker) {
        return Map.of(
                "sample.Pos", "package sample; public record Pos(long value) { public long packed() { return value; } }",
                "sample.Legacy", "package sample; public final class Legacy { public static long shift(long value, int delta) { return value + delta; } }",
                "sample.Worker", "package sample; public final class Worker { " + worker + " }");
    }

    @Test
    void migratesCrossClassNumericParametersAndReturns() throws Exception {
        var output = BytecodeFixtures.fixture("public static int run(int value) { return Worker.half(value); }", """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(I)I", recursion=true, remap=false)
                public static double run(double value) { return 0; }
                """, Map.of("sample.Worker", "package sample; public class Worker { public static int half(int value) { return value / 2; } }")).transform();
        BytecodeFixtures.verify(output);
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Worker")), "half", "(D)D"));
        assertEquals(1.75d, BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("run", double.class).invoke(null, 3.5d));
    }

    @Test
    void migratesMixedCrossClassLoopAndBridgesPrivateAlgorithm() throws Exception {
        var output = BytecodeFixtures.fixture("""
                public static long run(long value, int delta, int count) { return Worker.walk(value, delta / 2, count); }
                """, ROOT + RULE, types("""
                public static long walk(long value, int delta, int count) {
                    long result = value;
                    for (int index = 0; index < count; index++) result = Legacy.shift(result, delta);
                    return result;
                }
                """)).transform();
        BytecodeFixtures.verify(output);
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Worker")), "walk", "(Lsample/Pos;DI)Lsample/Pos;"));
        assertTrue(ClassFiles.read(output.get("sample/Subject")).methods.stream().anyMatch(method -> method.name.startsWith("mixinta$rule$")));
        assertEquals(11, outputValue(output, 7, 3, 2));
    }

    @Test
    void bindsAlgorithmFromAnotherMixin() throws Exception {
        Map<String, String> sources = new LinkedHashMap<>(types("""
                public static long walk(long value, int delta, int count) { return Legacy.shift(value, delta); }
                """));
        sources.put("sample.Rules", "package sample; public final class Rules { }");
        sources.put("sample.RulesMixin", """
                package sample;
                @org.spongepowered.asm.mixin.Mixin(value=Rules.class, remap=false)
                public class RulesMixin {
                """ + RULE.replace("method=\"sample.Legacy", "migration=\"sample.SubjectMixin.run(Lsample/Pos;DI)Lsample/Pos;\", method=\"sample.Legacy") + "}");
        var output = BytecodeFixtures.fixture("public static long run(long value,int delta,int count) { return Worker.walk(value,delta,count); }", ROOT, sources).transform();
        BytecodeFixtures.verify(output);
        assertEquals(10, outputValue(output, 7, 3, 1));
    }

    @Test
    void infersAResultWithoutChangedArguments() throws Exception {
        var fixture = BytecodeFixtures.fixture("public static long run() { return Worker.make(); }", """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run()J",recursion=true,remap=false)
                public static Pos run() { return null; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,method="sample.Pos.packed()J")
                private static Pos keep(Pos value) { return value; }
                """, types("public static long make() { return new Pos(17).packed(); }"));
        var prepared = fixture.prepare();
        assertFalse(prepared.parameterRewrites().getFirst().representationRules().isEmpty(), prepared.parameterRewrites().toString());
        var output = prepared.analyze(BytecodeFixtures.mergeForCoreTest(fixture,prepared)).apply();
        BytecodeFixtures.verify(output);
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Worker")), "make", "()Lsample/Pos;"));
        ClassLoader loader = BytecodeFixtures.loader(output);
        Object result = loader.loadClass("sample.Subject").getMethod("run").invoke(null);
        assertEquals(17L, result.getClass().getMethod("value").invoke(result));
    }

    @Test
    void rejectsAnUnprovenConstantReturnBranch() {
        var fixture = BytecodeFixtures.fixture("public static long run(long value,int delta,int count) { return Worker.walk(value,delta,count); }", ROOT + RULE,
                types("public static long walk(long value,int delta,int count) { return count == 0 ? 0L : Legacy.shift(value,delta); }"));
        assertThrows(TypedOverwriteException.class, fixture::transform);
    }

    @Test
    void propagatesSyntheticReturnsIntoAnExternalList() throws Exception {
        var output = BytecodeFixtures.fixture("""
                public static long run(long value) { return Worker.keep(value); }
                public static long external() {
                    java.util.List<Long> values = new java.util.ArrayList<>();
                    values.add(Worker.keep(new Pos(19).packed()));
                    return values.get(0);
                }
                """, """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(J)J", recursion=true, remap=false)
                public static Pos run(Pos value) { return null; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE, method="sample.Pos.packed()J")
                private static Pos keepRule(Pos value) { return value; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.READ)
                private static Pos read(Pos value) { return java.util.Objects.requireNonNull(value); }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ENCODE)
                private static long encode(Pos value) { return value.value(); }
                """, types("public static long keep(long value) { return value; }")).transform();
        BytecodeFixtures.verify(output);
        Object value = BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("external").invoke(null);
        assertEquals(19L, value);
        assertTrue(ClassFiles.read(output.get("sample/Subject")).methods.stream().filter(method -> method.name.equals("external"))
                .flatMap(method -> method.localVariables.stream()).anyMatch(local -> "Ljava/util/List<Lsample/Pos;>;".equals(local.signature)));
    }

    @Test
    void solvesMixedSelfRecursionWithoutUsingTheOldReturnAsASeed() throws Exception {
        var output = BytecodeFixtures.fixture("public static long run(long value,int delta,int count) { return Worker.walk(value,delta,count); }", ROOT + RULE,
                types("""
                public static long walk(long value, int delta, int count) {
                    if (count == 0) return Legacy.shift(value, delta);
                    return walk(value, delta, count - 1);
                }
                """)).transform();
        BytecodeFixtures.verify(output);
        assertEquals(10, outputValue(output, 7, 3, 2));
    }

    @Test
    void keepsAnUnrelatedLongParameterAtItsOriginalType() {
        var output = BytecodeFixtures.fixture("public static long run(long value,long mask) { return Worker.keep(value,mask); }", """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(JJ)J", recursion=true, remap=false)
                public static Pos run(Pos value,long mask) { return null; }
                """, types("public static long keep(long value,long mask) { return mask == 0 ? value : value; }")).transform();
        BytecodeFixtures.verify(output);
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Worker")), "keep", "(Lsample/Pos;J)Lsample/Pos;"));
    }

    @Test
    void rejectsDifferentRootAlgorithmsRegardlessOfDiscoveryOrder() {
        for (boolean reverse : new boolean[]{false, true}) {
            String rootKey = "sample.SubjectMixin.run(Lsample/Pos;DI)Lsample/Pos;";
            String otherKey = "sample.SubjectMixin.other(Lsample/Pos;DI)Lsample/Pos;";
            String first = ROOT + RULE.replace("method=\"sample.Legacy", "migration=\"" + rootKey + "\", method=\"sample.Legacy");
            String second = ROOT.replace("run(JII)", "other(JII)").replace("Pos run(", "Pos other(")
                    + RULE.replace("Pos shift(", "Pos shiftOther(").replace("Math.round(delta)", "Math.round(delta) + 100")
                    .replace("method=\"sample.Legacy", "migration=\"" + otherKey + "\", method=\"sample.Legacy");
            var fixture = BytecodeFixtures.fixture("""
                    public static long run(long value,int delta,int count) { return Worker.walk(value,delta,count); }
                    public static long other(long value,int delta,int count) { return Worker.walk(value,delta,count); }
                    """, reverse ? second + first : first + second,
                    types("public static long walk(long value,int delta,int count) { return Legacy.shift(value,delta); }"));
            var failure = assertThrows(TypedOverwriteException.class, fixture::transform);
            assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("RECURSIVE_RULE_CONFLICT")), failure.getMessage());
        }
    }

    @Test
    void recordsRepresentationRequirementsIntroducedByANumericRoot() {
        var fixture = BytecodeFixtures.fixture("public static void run(int value) { Worker.make(value); }", """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(I)V",recursion=true,remap=false)
                public static void run(double value) { }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ALGORITHM,method="sample.Legacy.make(I)J")
                private static Pos make(double value) { return new Pos(Math.round(value)); }
                """, Map.of(
                "sample.Pos", "package sample; public record Pos(long value) {}",
                "sample.Legacy", "package sample; public class Legacy { public static long make(int value) { return value; } }",
                "sample.Worker", "package sample; public class Worker { public static long make(int value) { return Legacy.make(value); } }"));
        var prepared = fixture.prepare();
        assertFalse(prepared.hasRepresentationMigrations());
        var plan = prepared.analyze(BytecodeFixtures.mergeForCoreTest(fixture, prepared));
        assertTrue(plan.hasRepresentationMigrations());
        BytecodeFixtures.verify(plan.apply());
    }

    @Test
    void validatesBoundaryRulesInEachRootScope() {
        String declarations = """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(J)Ljava/lang/String;",recursion=true,remap=false)
                public static String run(Pos value) { return null; }
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="other(J)Ljava/lang/String;",recursion=true,remap=false)
                public static String other(Pos value) { return null; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ENCODE,
                    migration="sample.SubjectMixin.run(Lsample/Pos;)Ljava/lang/String;")
                private static long encode(Pos value) { return value.value(); }
                """;
        var fixture = BytecodeFixtures.fixture("""
                public static String run(long value) { return Worker.format(value); }
                public static String other(long value) { return Worker.format(value); }
                """, declarations, types("public static String format(long value) { return Long.toHexString(value); }"));
        var failure = assertThrows(TypedOverwriteException.class, fixture::transform);
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.failureDetail().contains("SubjectMixin.other")), failure.getMessage());
    }

    @Test
    void revalidatesSharedRulesWhenAnotherRootArrivesThroughALongerPath() throws Exception {
        String rootKey = "sample.SubjectMixin.run(Lsample/Pos;DI)Lsample/Pos;";
        String otherKey = "sample.SubjectMixin.other(Lsample/Pos;DI)Lsample/Pos;";
        String shared = RULE.replace("method=\"sample.Legacy", "migration=\"" + rootKey + "\", method=\"sample.Legacy")
                .replace("private static Pos shift", """
                        @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ALGORITHM,
                            migration="%s",method="sample.Legacy.shift(JI)J")
                        private static Pos shift
                        """.formatted(otherKey).stripTrailing());
        var output = BytecodeFixtures.fixture("""
                public static long run(long value,int delta,int count) { return Worker.walk(value,delta,count); }
                public static long other(long value,int delta,int count) { return Worker.relay(value,delta,count); }
                """, ROOT + ROOT.replace("run(JII)", "other(JII)").replace("Pos run(", "Pos other(") + shared,
                types("""
                public static long relay(long value,int delta,int count) { return walk(value,delta,count); }
                public static long walk(long value,int delta,int count) { return Legacy.shift(value,delta); }
                """)).transform();
        BytecodeFixtures.verify(output);
        assertEquals(10, outputValue(output,7,3,1));
    }

    @Test
    void evaluatesMixedArgumentsOnceInTheirOriginalOrder() throws Exception {
        var output = BytecodeFixtures.fixture("public static long run(long value,int delta,int count) { return Worker.walk(value,delta,count); }", ROOT + RULE,
                types("""
                public static int visits;
                private static int next(int delta) { visits++; return delta; }
                public static long walk(long value,int delta,int count) {
                    for (int index=0; index<count; index++) value = Legacy.shift(value,next(delta));
                    return value;
                }
                """)).transform();
        BytecodeFixtures.verify(output);
        ClassLoader loader = BytecodeFixtures.loader(output);
        Class<?> pos = loader.loadClass("sample.Pos");
        Object result = loader.loadClass("sample.Subject").getMethod("run",pos,double.class,int.class)
                .invoke(null,pos.getConstructor(long.class).newInstance(7L),3d,2);
        assertEquals(13L,pos.getMethod("value").invoke(result));
        assertEquals(2,loader.loadClass("sample.Worker").getField("visits").get(null));
    }

    @Test
    void resolvesTheActualOwnerOfAnInheritedStaticMethod() throws Exception {
        Map<String, String> sources = new LinkedHashMap<>(types("public static long keep(long value) { return value; }"));
        sources.put("sample.Worker", "package sample; public class Worker { public static long keep(long value) { return value; } }");
        sources.put("sample.Child", "package sample; public final class Child extends Worker { }");
        var output = BytecodeFixtures.fixture("public static long run(long value) { return Child.keep(value); }", """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(J)J",recursion=true,remap=false)
                public static Pos run(Pos value) { return null; }
                """, sources).transform();
        BytecodeFixtures.verify(output);
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Worker")),"keep","(Lsample/Pos;)Lsample/Pos;"));
    }

    @Test
    void replaysCrossClassBridgesWithoutChangingInput() {
        var fixture = BytecodeFixtures.fixture("public static long run(long value,int delta,int count) { return Worker.walk(value,delta,count); }", ROOT + RULE,
                types("public static long walk(long value,int delta,int count) { return Legacy.shift(value,delta); }"));
        var prepared = fixture.prepare();
        var physical = BytecodeFixtures.mergeForCoreTest(fixture,prepared);
        Map<String, byte[]> original = ClassFiles.snapshot(physical);
        var plan = prepared.analyze(physical);
        original.forEach((name, bytes) -> assertArrayEquals(bytes,physical.get(name)));
        var first = plan.apply();
        var second = plan.apply();
        first.forEach((name, bytes) -> assertArrayEquals(bytes,second.get(name),name));
        BytecodeFixtures.verify(first);
    }

    @Test
    void solvesAMixedRecursiveComponentAcrossClasses() throws Exception {
        Map<String, String> sources = new LinkedHashMap<>(types("""
                public static long walk(long value,int delta,int count) {
                    if (count == 0) return Legacy.shift(value,delta);
                    return Relay.walk(value,delta,count - 1);
                }
                """));
        sources.put("sample.Relay", """
                package sample;
                public final class Relay {
                    public static long walk(long value,int delta,int count) { return Worker.walk(value,delta,count); }
                }
                """);
        var output = BytecodeFixtures.fixture("public static long run(long value,int delta,int count) { return Worker.walk(value,delta,count); }", ROOT + RULE,sources).transform();
        BytecodeFixtures.verify(output);
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Relay")),"walk","(Lsample/Pos;DI)Lsample/Pos;"));
        assertEquals(10,outputValue(output,7,3,3));
    }

    @Test
    void rejectsAPublicHelperInAnInaccessibleCarrier() {
        Map<String, String> sources = new LinkedHashMap<>(types("public static long walk(long value,int delta,int count) { return Legacy.shift(value,delta); }"));
        sources.put("hidden.Rules", "package hidden; final class Rules { }");
        sources.put("hidden.RulesMixin", """
                package hidden;
                @org.spongepowered.asm.mixin.Mixin(value=Rules.class,remap=false)
                public class RulesMixin {
                    @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ALGORITHM,
                        migration="sample.SubjectMixin.run(Lsample/Pos;DI)Lsample/Pos;",method="sample.Legacy.shift(JI)J")
                    public static sample.Pos shift(sample.Pos value,double delta) { return value; }
                }
                """);
        var fixture = BytecodeFixtures.fixture("public static long run(long value,int delta,int count) { return Worker.walk(value,delta,count); }",ROOT,sources);
        var failure = assertThrows(TypedOverwriteException.class,fixture::transform);
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("RULE_HELPER_INACCESSIBLE")),failure.getMessage());
    }

    @Test
    void acceptsASubtypeProducerForAnInterfaceReturnDemand() throws Exception {
        var output = BytecodeFixtures.fixture("public static long run() { return Worker.make(); }", """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run()J",recursion=true,remap=false)
                public static Value run() { return null; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,method="sample.Pos.packed()J")
                private static Pos keep(Pos value) { return value; }
                """,Map.of(
                "sample.Value","package sample; public interface Value { long value(); }",
                "sample.Pos","package sample; public record Pos(long value) implements Value { public long packed() { return value; } }",
                "sample.Worker","package sample; public class Worker { public static long make() { return new Pos(23).packed(); } }")).transform();
        BytecodeFixtures.verify(output);
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Worker")),"make","()Lsample/Value;"));
        Object result = BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("run").invoke(null);
        assertEquals(23L,result.getClass().getMethod("value").invoke(result));
    }

    @Test
    void preservesAnAccessibleSymbolicOwnerForAnInheritedTarget() throws Exception {
        var output = BytecodeFixtures.fixture("public static long run(long value) { return hidden.PublicChild.keep(value); }", """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(J)J",recursion=true,remap=false)
                public static Pos run(Pos value) { return null; }
                """,Map.of(
                "sample.Pos","package sample; public record Pos(long value) {}",
                "hidden.PublicChild","package hidden; class Parent { public static long keep(long value) { return value; } } public class PublicChild extends Parent { }")).transform();
        BytecodeFixtures.verify(output);
        ClassLoader loader = BytecodeFixtures.loader(output);
        Class<?> pos = loader.loadClass("sample.Pos");
        Object value = pos.getConstructor(long.class).newInstance(29L);
        assertSame(value,loader.loadClass("sample.Subject").getMethod("run",pos).invoke(null,value));
    }

    @Test
    void rejectsAnAlgorithmOverlappingAnEqualDescriptorOverwrite() {
        var fixture = BytecodeFixtures.fixture("""
                public static long run(long value) { return route(value); }
                private static long route(long value) { return value; }
                ""","""
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(J)J",recursion=true,remap=false)
                public static Pos run(Pos value) { return null; }
                @TypedOverwrite(method="route(J)J")
                private static long route(long value) { return value + 100; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ALGORITHM,method="sample.Subject.route(J)J")
                private static Pos routePosition(Pos value) { return value; }
                """,types(""));
        var failure = assertThrows(TypedOverwriteException.class,fixture::transform);
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("ALGORITHM_TARGET_CONFLICT")),failure.getMessage());
    }

    @Test
    void sharesTemporarySlotsForNumericCastsAndReferenceEncoding() throws Exception {
        var output = BytecodeFixtures.fixture("public static String run(long value,int radix) { return Long.toString(value,radix); }","""
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(JI)Ljava/lang/String;",recursion=true,remap=false)
                public static String run(Pos value,double radix) { return null; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ENCODE)
                private static long encode(Pos value) { return value.value(); }
                """,types("")).transform();
        BytecodeFixtures.verify(output);
        ClassLoader loader = BytecodeFixtures.loader(output);
        Class<?> pos = loader.loadClass("sample.Pos");
        Object result = loader.loadClass("sample.Subject").getMethod("run",pos,double.class)
                .invoke(null,pos.getConstructor(long.class).newInstance(31L),16.9d);
        assertEquals("1f",result);
    }

    @Test
    void assignsMixedStackShufflesToOneCompletePlan() throws Exception {
        Map<String, String> sources = new LinkedHashMap<>(types(""));
        sources.put("sample.Legacy","""
                package sample;
                public final class Legacy {
                    public static long shift(long value,int delta) { return value + delta; }
                    public static String format(int radix,long value) { return Long.toString(value,radix); }
                }
                """);
        var output = BytecodeFixtures.fixture("""
                public static String run(long value,int radix) {
                    long local;
                    return Legacy.format(radix,local = Legacy.shift(value,radix));
                }
                ""","""
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(JI)Ljava/lang/String;",recursion=true,remap=false)
                public static String run(Pos value,double radix) { return null; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ENCODE)
                private static long encode(Pos value) { return value.value(); }
                """ + RULE,sources).transform();
        BytecodeFixtures.verify(output);
        ClassLoader loader = BytecodeFixtures.loader(output);
        Class<?> pos = loader.loadClass("sample.Pos");
        Object result = loader.loadClass("sample.Subject").getMethod("run",pos,double.class)
                .invoke(null,pos.getConstructor(long.class).newInstance(7L),10d);
        assertEquals("17",result);
    }

    @Test
    void propagatesReturnDemandsIntoSyntheticParametersAndDiscardsWideSourceArguments() throws Exception {
        var output = BytecodeFixtures.fixture("public static long run(int value) { return Worker.keep(new Pos(37).packed(value)); }","""
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(I)J",recursion=true,remap=false)
                public static Pos run(double value) { return null; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,method="sample.Pos.packed(I)J")
                private static Pos keepRule(Pos value) { return value; }
                """,Map.of(
                "sample.Pos","package sample; public record Pos(long value) { public long packed(int unused) { return value; } }",
                "sample.Worker","package sample; public class Worker { public static long keep(long value) { return value; } }")).transform();
        BytecodeFixtures.verify(output);
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Worker")),"keep","(Lsample/Pos;)Lsample/Pos;"));
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Pos")),"packed","(I)J"));
        assertNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Pos")),"packed","(D)J"));
        assertFalse(java.util.Arrays.stream(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")),"run","(D)Lsample/Pos;")
                .instructions.toArray()).anyMatch(instruction -> instruction.getOpcode() == org.objectweb.asm.Opcodes.D2I));
        Object result = BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("run",double.class).invoke(null,2.5d);
        assertEquals(37L,result.getClass().getMethod("value").invoke(result));
    }

    @Test
    void sharesTheSameSourceAndEncoderAcrossMultipleRootBindings() throws Exception {
        var output = BytecodeFixtures.fixture("""
                public static long run(long value) { return Worker.keep(value); }
                public static long other(long value) { return Worker.keep(value); }
                public static long external() { return Worker.keep(new Pos(41).packed()); }
                ""","""
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(J)J",recursion=true,remap=false)
                public static Pos run(Pos value) { return null; }
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="other(J)J",recursion=true,remap=false)
                public static Pos other(Pos value) { return null; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,method="sample.Pos.packed()J",
                    migration="sample.SubjectMixin.run(Lsample/Pos;)Lsample/Pos;")
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,method="sample.Pos.packed()J",
                    migration="sample.SubjectMixin.other(Lsample/Pos;)Lsample/Pos;")
                private static Pos keepRule(Pos value) { return value; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ENCODE,
                    migration="sample.SubjectMixin.run(Lsample/Pos;)Lsample/Pos;")
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ENCODE,
                    migration="sample.SubjectMixin.other(Lsample/Pos;)Lsample/Pos;")
                private static long encode(Pos value) { return value.value(); }
                """,types("public static long keep(long value) { return value; }")).transform();
        BytecodeFixtures.verify(output);
        assertEquals(41L,BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("external").invoke(null));
    }

    private static long outputValue(Map<String, byte[]> output, long value, double delta, int count) throws Exception {
        ClassLoader loader = BytecodeFixtures.loader(output);
        Class<?> pos = loader.loadClass("sample.Pos");
        Object result = loader.loadClass("sample.Subject").getMethod("run", pos, double.class, int.class)
                .invoke(null, pos.getConstructor(long.class).newInstance(value), delta, count);
        return (long) pos.getMethod("value").invoke(result);
    }
}
