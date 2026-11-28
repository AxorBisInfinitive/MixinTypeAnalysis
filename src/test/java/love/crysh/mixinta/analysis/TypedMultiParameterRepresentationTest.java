package love.crysh.mixinta.analysis;

import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.diagnostic.TypedOverwriteException;
import love.crysh.mixinta.testsupport.BytecodeFixtures;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.tree.MethodInsnNode;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TypedMultiParameterRepresentationTest {
    @Test
    void migratesTwoParametersWithOneRuleClass() throws Exception {
        var fixture = sameRepresentationFixture("");
        var prepared = fixture.prepare();
        var output = prepared.analyze(BytecodeFixtures.mergeForCoreTest(fixture, prepared)).apply();

        BytecodeFixtures.verify(output);
        var loader = BytecodeFixtures.loader(output);
        assertEquals(15, loader.loadClass("sample.Subject").getMethod("run").invoke(null));
        var subject = ClassFiles.read(output.get("sample/Subject"));
        assertNull(ClassFiles.findMethod(subject, "combine", "(JJ)I"));
        assertTrue(ClassFiles.findMethod(subject, "combine", "(Lsample/BlockPos;Lsample/BlockPos;)I") != null);
        var run = ClassFiles.findMethod(subject, "run", "()I");
        assertTrue(java.util.Arrays.stream(run.instructions.toArray()).anyMatch(instruction ->
                instruction instanceof MethodInsnNode call && call.name.equals("combine")
                        && call.desc.equals("(Lsample/BlockPos;Lsample/BlockPos;)I")));
    }

    @Test
    void preservesReceiverAndUnmigratedWideArgumentAtTheSameCallSite() throws Exception {
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.Subject", "package sample; public final class Subject { "
                        + "public int combine(long first,double factor,long second){return (int)(first*factor+second);} "
                        + "public static int run(){return new Subject().combine(new BlockPos(4).asLong(),2.5,new BlockPos(2).asLong());} }",
                "sample.BlockPos", "package sample; public record BlockPos(long value){public long asLong(){return value;}}",
                "sample.SubjectMixin", """
                        package sample;
                        @org.spongepowered.asm.mixin.Mixin(value=Subject.class,remap=false)
                        public class SubjectMixin {
                            @love.crysh.mixinta.anno.TypedOverwrite(method="combine(JDJ)I", parameters={
                                @love.crysh.mixinta.anno.ParameterMigration(parameter=0,rules=SubjectMixin.class),
                                @love.crysh.mixinta.anno.ParameterMigration(parameter=2,rules=SubjectMixin.class)
                            })
                            public int combine(BlockPos first,double factor,BlockPos second){
                                return (int)(first.value()*factor+second.value());
                            }
                            @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                                method="sample.BlockPos.asLong()J")
                            public static BlockPos keep(BlockPos value){return value;}
                            @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.READ)
                            public static BlockPos read(BlockPos value){return java.util.Objects.requireNonNull(value);}
                            @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.ENCODE)
                            public static long encode(BlockPos value){return value.value();}
                        }
                        """)));
        var prepared = fixture.prepare();
        var output = prepared.analyze(BytecodeFixtures.mergeForCoreTest(fixture, prepared)).apply();

        BytecodeFixtures.verify(output);
        assertEquals(12, BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("run").invoke(null));
        var subject = ClassFiles.read(output.get("sample/Subject"));
        assertTrue(ClassFiles.findMethod(subject, "combine", "(Lsample/BlockPos;DLsample/BlockPos;)I") != null);
    }

    @Test
    void migratesDifferentParameterRepresentationsWithSeparateRuleMixins() throws Exception {
        var fixture = differentRepresentationFixture(
                "return combine(new BlockPos(12).asLong(), new OtherPos(3).asLong());", "OtherPos");
        var prepared = fixture.prepare();
        var output = prepared.analyze(BytecodeFixtures.mergeForCoreTest(fixture, prepared)).apply();

        BytecodeFixtures.verify(output);
        assertEquals(15, BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("run").invoke(null));
        var subject = ClassFiles.read(output.get("sample/Subject"));
        assertTrue(ClassFiles.findMethod(subject, "combine", "(Lsample/BlockPos;Lsample/OtherPos;)I") != null);
    }

    @Test
    void rejectsOneValueRequiredAsTwoRepresentations() {
        var fixture = differentRepresentationFixture(
                "long packed=new BlockPos(12).asLong(); return combine(packed,packed);", "BlockPos");
        var prepared = fixture.prepare();
        var inputs = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(inputs));
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("VALUE_FACT_CONFLICT")));
        assertTrue(failure.diagnostics().stream().flatMap(diagnostic -> diagnostic.migrations().stream())
                .anyMatch(migration -> migration.parameter() == 0));
        assertTrue(failure.diagnostics().stream().flatMap(diagnostic -> diagnostic.migrations().stream())
                .anyMatch(migration -> migration.parameter() == 1));
    }

    @Test
    void reportsInvalidContainerRuleOnceForSharedRuleClass() {
        var fixture = sameRepresentationFixture("""
                @love.crysh.mixinta.anno.ContainerRule(method="sample.Missing.get()I",
                    operation=love.crysh.mixinta.anno.ContainerRule.Operation.OBSERVE)
                """);

        var failure = assertThrows(TypedOverwriteException.class, fixture::prepare);

        assertEquals(1, failure.diagnostics().stream()
                .filter(diagnostic -> diagnostic.code().equals("INVALID_CONTAINER_RULE")).count());
    }

    private static BytecodeFixtures.Fixture sameRepresentationFixture(String classAnnotations) {
        return BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.Subject", "package sample; public final class Subject { "
                        + "public static int combine(long first,long second){return (int)(first+second);} "
                        + "public static int run(){return combine(new BlockPos(12).asLong(),new BlockPos(3).asLong());} }",
                "sample.BlockPos", "package sample; public record BlockPos(long value){public long asLong(){return value;}}",
                "sample.SubjectMixin", """
                        package sample;
                        @org.spongepowered.asm.mixin.Mixin(value=Subject.class,remap=false)
                        %s
                        public class SubjectMixin {
                            @love.crysh.mixinta.anno.TypedOverwrite(method="combine(JJ)I", parameters={
                                @love.crysh.mixinta.anno.ParameterMigration(parameter=0,rules=SubjectMixin.class),
                                @love.crysh.mixinta.anno.ParameterMigration(parameter=1,rules=SubjectMixin.class)
                            })
                            public static int combine(BlockPos first,BlockPos second){return (int)(first.value()+second.value());}
                            @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                                method="sample.BlockPos.asLong()J")
                            public static BlockPos keep(BlockPos value){return value;}
                            @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.READ)
                            public static BlockPos read(BlockPos value){return java.util.Objects.requireNonNull(value);}
                            @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.ENCODE)
                            public static long encode(BlockPos value){return value.value();}
                        }
                        """.formatted(classAnnotations))));
    }

    private static BytecodeFixtures.Fixture differentRepresentationFixture(String runBody, String secondSource) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("sample.Subject", "package sample; public final class Subject { "
                + "public static int combine(long first,long second){return (int)(first+second);} "
                + "public static int run(){" + runBody + "} }");
        sources.put("sample.BlockPos", "package sample; public record BlockPos(long value){public long asLong(){return value;}}");
        sources.put("sample.OtherPos", "package sample; public record OtherPos(long value){public long asLong(){return value;}}");
        sources.put("sample.SubjectMixin", """
                package sample;
                @org.spongepowered.asm.mixin.Mixin(value=Subject.class,remap=false)
                public class SubjectMixin {
                    @love.crysh.mixinta.anno.TypedOverwrite(method="combine(JJ)I", parameters={
                        @love.crysh.mixinta.anno.ParameterMigration(parameter=0,rules=BlockPosRules.class),
                        @love.crysh.mixinta.anno.ParameterMigration(parameter=1,rules=OtherPosRules.class)
                    })
                    public static int combine(BlockPos first,OtherPos second){return (int)(first.value()+second.value());}
                }
                """);
        sources.put("sample.BlockPosRules", rulesMixin("BlockPos", "BlockPos"));
        sources.put("sample.OtherPosRules", rulesMixin("OtherPos", secondSource));
        return BytecodeFixtures.split(BytecodeFixtures.compile(sources));
    }

    private static String rulesMixin(String representation, String sourceType) {
        return """
                package sample;
                @org.spongepowered.asm.mixin.Mixin(value=Subject.class,remap=false)
                public class %sRules {
                    @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                        method="sample.%s.asLong()J")
                    public static %s keep(%s value){return new %s(value.value());}
                    @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.READ)
                    public static %s read(%s value){return java.util.Objects.requireNonNull(value);}
                    @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.ENCODE)
                    public static long encode(%s value){return value.value();}
                }
                """.formatted(representation, sourceType, representation, sourceType, representation, representation,
                        representation, representation);
    }
}
