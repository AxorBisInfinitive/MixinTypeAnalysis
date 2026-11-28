package love.crysh.mixinta.analysis;

import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.diagnostic.TypedOverwriteException;
import love.crysh.mixinta.testsupport.BytecodeFixtures;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.MethodInsnNode;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DispatchPremisesTest {
    @ParameterizedTest
    @ValueSource(strings = {"removed", "retained", "static", "private", "method-final", "unchanged", "new-final", "widen-final", "inherited"})
    void rechecksTheDispatchGuaranteesUsedDuringPreparation(String scenario) throws Exception {
        boolean unchanged = scenario.equals("unchanged") || scenario.equals("new-final") || scenario.equals("method-final") || scenario.equals("widen-final");
        boolean privateMethod = scenario.equals("private") || scenario.equals("widen-final");
        String originalFlags = scenario.equals("static") ? "public static " : scenario.equals("widen-final") ? "private final "
                : privateMethod ? "private " : scenario.equals("method-final") || scenario.equals("inherited") ? "public final " : "public ";
        String implementationFlags = scenario.equals("static") ? "public static " : scenario.equals("private") ? "private "
                : scenario.equals("new-final") || scenario.equals("widen-final") ? "public final " : "public ";
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.Subject", "package sample;public final class Subject {" + originalFlags + "int value(int x){return 1;}public int run(){return value(3);}}",
                "sample.SubjectMixin", "package sample;@org.spongepowered.asm.mixin.Mixin(Subject.class)public class SubjectMixin {"
                        + "@love.crysh.mixinta.anno.TypedOverwrite(method=\"value(I)I\")" + implementationFlags
                        + "int value(" + (unchanged ? "int" : "double") + " x){return 2;}}")));
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var subject = ClassFiles.read(input.get("sample/Subject"));
        if (!scenario.equals("retained") && !scenario.equals("inherited")) subject.access &= ~Opcodes.ACC_FINAL;
        if (scenario.equals("inherited")) {
            input.putAll(BytecodeFixtures.compile(Map.of("sample.Parent", "package sample;public class Parent {public int value(int x){return 77;}}")));
            subject.superName = "sample/Parent";
            for (var instruction : ClassFiles.findMethod(subject, "<init>", "()V").instructions) {
                if (instruction instanceof MethodInsnNode call && call.name.equals("<init>")) call.owner = subject.superName;
            }
        }
        input.put(subject.name, ClassFiles.write(subject));
        var baseline = BytecodeFixtures.loader(input).loadClass("sample.Subject");
        assertEquals(1, baseline.getMethod("run").invoke(baseline.getConstructor().newInstance()));
        var before = ClassFiles.snapshot(input);
        if (scenario.equals("removed") || scenario.equals("new-final") || scenario.equals("widen-final") || scenario.equals("inherited")) {
            var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(input));
            String code = scenario.equals("inherited") ? "OVERRIDE_CHAIN_NOT_IMPLEMENTED" : "TARGET_CHANGED_AFTER_PREPARATION";
            assertTrue(failure.getMessage().contains(code), failure.getMessage());
            if (!scenario.equals("inherited")) assertTrue(failure.getMessage().contains("lost the final guarantee"), failure.getMessage());
        } else {
            var plan = prepared.analyze(input);
            var output = plan.apply();
            var owner = BytecodeFixtures.loader(output).loadClass("sample.Subject");
            assertEquals(2, owner.getMethod("run").invoke(owner.getConstructor().newInstance()));
            output.forEach((name, bytes) -> assertArrayEquals(bytes, plan.apply().get(name)));
            BytecodeFixtures.verify(output);
        }
        before.forEach((name, bytes) -> assertArrayEquals(bytes, input.get(name)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"primitive", "representation"})
    void rejectsLostFinalDispatchBeforeUsingSubclassBodies(String scenario) throws Exception {
        boolean representation = scenario.equals("representation");
        String oldType = representation ? "long" : "int";
        String descriptor = representation ? "J" : "I";
        String argument = representation ? "new Pos(3).asLong()" : "3";
        var sources = new java.util.LinkedHashMap<String, String>();
        sources.put("sample.Subject", "package sample;public final class Subject {public int value(" + oldType + " x){return 1;}}");
        sources.put("sample.Caller", "package sample;public class Caller {public static int run(){Subject value=new Subject();return value.value(" + argument + ");}}");
        sources.put("sample.Pos", "package sample;public record Pos(long value){public long asLong(){return value;}}");
        sources.put("sample.SubjectMixin", "package sample;@org.spongepowered.asm.mixin.Mixin(Subject.class)public class SubjectMixin {"
                + "@love.crysh.mixinta.anno.TypedOverwrite(method=\"value(" + descriptor + ")I\""
                + (representation ? ",parameters=@love.crysh.mixinta.anno.ParameterMigration(parameter=0,rules=SubjectMixin.class)" : "")
                + ")public int value(" + (representation ? "Pos" : "double") + " x){return 2;}"
                + (representation ? """
                    @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,method="sample.Pos.asLong()J")
                    private static Pos keep(Pos value){return value;}
                    @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.READ)
                    private static Pos read(Pos value){return java.util.Objects.requireNonNull(value);}
                    """ : "") + "}");
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(sources));
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var children = BytecodeFixtures.compile(Map.of(
                "sample.Subject", sources.get("sample.Subject").replace("final class", "class"),
                "sample.Pos", sources.get("sample.Pos"),
                "sample.Child", "package sample;public class Child extends Subject {public int value(" + oldType + " x){return 77;}}",
                "sample.Caller", "package sample;public class Caller {public static int run(){Subject value=new Child();return value.value(" + argument + ");}}"));
        var subject = ClassFiles.read(input.get("sample/Subject"));
        subject.access &= ~Opcodes.ACC_FINAL;
        input.put(subject.name, ClassFiles.write(subject));
        input.put("sample/Child", children.get("sample/Child"));
        input.put("sample/Caller", children.get("sample/Caller"));
        assertEquals(77, BytecodeFixtures.loader(input).loadClass("sample.Caller").getMethod("run").invoke(null));
        var before = ClassFiles.snapshot(input);
        var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(input));
        assertTrue(failure.getMessage().contains("TARGET_CHANGED_AFTER_PREPARATION"), failure.getMessage());
        before.forEach((name, bytes) -> assertArrayEquals(bytes, input.get(name)));
    }
}
