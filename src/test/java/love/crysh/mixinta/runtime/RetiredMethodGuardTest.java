package love.crysh.mixinta.runtime;

import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.bytecode.ClassByteSource;
import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.testsupport.BytecodeFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class RetiredMethodGuardTest {
    @ParameterizedTest
    @ValueSource(strings = {"class", "interface", "class-override", "interface-override"})
    void rejectsAbstractImplementationsForLateConcreteReceivers(String scenario) throws Exception {
        boolean interfaceCase = scenario.startsWith("interface");
        var originals = BytecodeFixtures.compile(Map.of(
                "sample.Subject", "package sample;public interface Subject {private int value(){return 1;}default int run(){return value();}}",
                "sample.Base", "package sample;public class Base {public int value(){return 7;}}",
                "sample.Mask", "package sample;public interface Mask extends Subject {}",
                "sample.Late", "package sample;public class Late " + (interfaceCase ? "implements Mask" : "extends Base implements Subject")
                        + " {" + (scenario.endsWith("override") ? "public int value(){return 6;}" : "") + "}"));
        var inputs = new java.util.LinkedHashMap<>(originals);
        String selected = interfaceCase ? "sample/Mask" : "sample/Base";
        var owner = ClassFiles.read(inputs.get(selected));
        if (interfaceCase) owner.methods.add(new org.objectweb.asm.tree.MethodNode(
                org.objectweb.asm.Opcodes.ACC_PUBLIC | org.objectweb.asm.Opcodes.ACC_ABSTRACT, "value", "()I", null, null));
        else {
            owner.access |= org.objectweb.asm.Opcodes.ACC_ABSTRACT;
            var method = ClassFiles.findMethod(owner, "value", "()I");
            method.access |= org.objectweb.asm.Opcodes.ACC_ABSTRACT;
            method.instructions.clear();
            method.localVariables = null;
            method.tryCatchBlocks.clear();
        }
        inputs.put(selected, ClassFiles.write(owner));
        byte[] late = inputs.remove("sample/Late");
        var outputs = BytecodeFixtures.compile(Map.of("sample.Subject", "package sample;public interface Subject {default int value(){return 2;}default int run(){return value();}}"));
        var method = new MethodKey("sample/Subject", "value", "()I");
        var snapshot = new RuntimeSnapshot(inputs, inputs, outputs, Set.of(method.owner()), Set.of(), Map.of(), Map.of(), Set.of(), Set.of(method));
        if (scenario.endsWith("override")) {
            assertDoesNotThrow(() -> RetiredMethodGuard.check(snapshot, "sample/Late", late, ClassByteSource.from(getClass().getClassLoader()),
                    (code, message) -> new IllegalStateException(code + " " + message)));
            var finalClasses = new java.util.LinkedHashMap<>(inputs);
            finalClasses.putAll(outputs);
            finalClasses.put("sample/Late", late);
            var child = BytecodeFixtures.loader(finalClasses).loadClass("sample.Late");
            assertEquals(6, child.getMethod("run").invoke(child.getConstructor().newInstance()));
        } else {
            var failure = assertThrows(IllegalStateException.class, () -> RetiredMethodGuard.check(snapshot, "sample/Late", late,
                    ClassByteSource.from(getClass().getClassLoader()), (code, message) -> new IllegalStateException(code + " " + message)));
            assertTrue(failure.getMessage().contains("DEFAULT_METHOD_ABSTRACT_CONFLICT"), failure.getMessage());
            assertTrue(failure.getMessage().contains(selected + ".value()I"), failure.getMessage());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"protected-direct", "package-direct", "protected-inherited", "package-cross-package",
            "private-inherited", "public-inherited", "public-override", "abstract-receiver"})
    void checksClassMethodAccessForLateDefaultReceivers(String scenario) throws Exception {
        boolean direct = scenario.endsWith("direct");
        String basePackage = scenario.equals("package-cross-package") ? "other" : "sample";
        String visibility = scenario.startsWith("package") ? "" : scenario.startsWith("private") ? "private "
                : scenario.equals("public-inherited") ? "public " : "protected ";
        var originals = BytecodeFixtures.compile(Map.of(
                "sample.Subject", "package sample;public interface Subject {private int value(){return 1;}default int run(){return value();}}",
                basePackage + ".Base", "package " + basePackage + ";public class Base {" + visibility + "int value(){return 7;}}",
                "sample.Late", "package sample;public " + (scenario.equals("abstract-receiver") ? "abstract " : "")
                        + "class Late " + (direct ? "" : "extends " + basePackage + ".Base ") + "implements Subject {"
                        + (direct ? visibility + "int value(){return 7;}" : scenario.equals("public-override") ? "public int value(){return 7;}" : "") + "}"));
        var outputs = BytecodeFixtures.compile(Map.of("sample.Subject", "package sample;public interface Subject {default int value(){return 2;}default int run(){return value();}}"));
        var method = new MethodKey("sample/Subject", "value", "()I");
        var inputs = new java.util.LinkedHashMap<>(originals);
        byte[] late = inputs.remove("sample/Late");
        var snapshot = new RuntimeSnapshot(inputs, inputs, outputs, Set.of(method.owner()), Set.of(), Map.of(), Map.of(), Set.of(), Set.of(method));
        boolean rejected = scenario.startsWith("protected") || scenario.startsWith("package");
        if (rejected) {
            var failure = assertThrows(IllegalStateException.class, () -> RetiredMethodGuard.check(snapshot, "sample/Late", late,
                    ClassByteSource.from(getClass().getClassLoader()), (code, message) -> new IllegalStateException(code + " " + message)));
            assertTrue(failure.getMessage().contains("DEFAULT_METHOD_ACCESS_CONFLICT"), failure.getMessage());
            assertTrue(failure.getMessage().contains("sample/Late.value()I"), failure.getMessage());
            assertTrue(failure.getMessage().contains((direct ? "sample/Late" : basePackage + "/Base") + ".value()I"), failure.getMessage());
        } else {
            assertDoesNotThrow(() -> RetiredMethodGuard.check(snapshot, "sample/Late", late,
                    ClassByteSource.from(getClass().getClassLoader()), (code, message) -> new IllegalStateException(code + " " + message)));
            var finalClasses = new java.util.LinkedHashMap<>(originals);
            finalClasses.putAll(outputs);
            var receiver = BytecodeFixtures.loader(finalClasses).loadClass("sample.Late");
            if (!scenario.equals("abstract-receiver")) {
                assertEquals(scenario.startsWith("private") ? 2 : 7, receiver.getMethod("run").invoke(receiver.getConstructor().newInstance()));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"conflict", "class-override", "abstract-receiver"})
    void checksIntroducedDefaultsAgainstThePublishedHierarchyForLateReceivers(String scenario) throws Exception {
        var originals = BytecodeFixtures.compile(Map.of(
                "sample.Subject", "package sample;public interface Subject {private int value(){return 1;}}",
                "sample.Other", "package sample;public interface Other {default int value(){return 77;}}",
                "sample.Late", "package sample;public " + (scenario.equals("abstract-receiver") ? "abstract " : "")
                        + "class Late implements Subject,Other {" + (scenario.equals("class-override") ? "public int value(){return 7;}" : "") + "}"));
        var outputs = BytecodeFixtures.compile(Map.of("sample.Subject", "package sample;public interface Subject {default int value(){return 2;}}"));
        var method = new MethodKey("sample/Subject", "value", "()I");
        var inputs = Map.of("sample/Subject", originals.get("sample/Subject"), "sample/Other", originals.get("sample/Other"));
        var snapshot = new RuntimeSnapshot(inputs, inputs, outputs, Set.of(method.owner()), Set.of(), Map.of(), Map.of(), Set.of(), Set.of(method));
        if (scenario.equals("conflict")) {
            var failure = assertThrows(IllegalStateException.class, () -> RetiredMethodGuard.check(snapshot, "sample/Late", originals.get("sample/Late"),
                    ClassByteSource.from(getClass().getClassLoader()), (code, message) -> new IllegalStateException(code + " " + message)));
            assertTrue(failure.getMessage().contains("DEFAULT_METHOD_CONFLICT"), failure.getMessage());
            assertTrue(failure.getMessage().contains("sample/Other.value()I"), failure.getMessage());
            assertTrue(failure.getMessage().contains("sample/Subject.value()I"), failure.getMessage());
        } else {
            assertDoesNotThrow(() -> RetiredMethodGuard.check(snapshot, "sample/Late", originals.get("sample/Late"),
                    ClassByteSource.from(getClass().getClassLoader()), (code, message) -> new IllegalStateException(code + " " + message)));
            var finalClasses = new java.util.LinkedHashMap<>(originals);
            finalClasses.putAll(outputs);
            var receiver = BytecodeFixtures.loader(finalClasses).loadClass("sample.Late");
            if (scenario.equals("class-override")) assertEquals(7, receiver.getMethod("value").invoke(receiver.getConstructor().newInstance()));
        }
        assertEquals(Set.of(method), snapshot.introducedDefaultMethods());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.introducedDefaultMethods().clear());
    }

    @Test
    void keepsOriginalReferenceResolutionWhenFinalHierarchyUsesTheNewDescriptor() {
        var originals = BytecodeFixtures.compile(Map.of(
                "sample.Subject", "package sample; public class Subject {public final int value(int x){return x;}}",
                "sample.Late", "package sample; public class Late {public static int run(){return new Subject().value(3);}}"));
        var outputs = BytecodeFixtures.compile(Map.of("sample.Subject",
                "package sample; public class Subject {public final int value(double x){return (int)x+1;}}"));
        var retired = new MethodKey("sample/Subject", "value", "(I)I");
        var replacement = new MethodKey("sample/Subject", "value", "(D)I");
        var snapshot = new RuntimeSnapshot(Map.of(retired.owner(), originals.get(retired.owner())),
                Map.of(retired.owner(), originals.get(retired.owner())), outputs, Set.of(retired.owner()), Set.of(retired),
                Map.of(), Map.of(), Set.of(replacement));
        var failure = assertThrows(IllegalStateException.class, () -> RetiredMethodGuard.check(snapshot, "sample/Late",
                originals.get("sample/Late"), ClassByteSource.from(getClass().getClassLoader()),
                (code, message) -> new IllegalStateException(code + " " + message)));
        assertTrue(failure.getMessage().contains("LATE_OLD_DESCRIPTOR"), failure.getMessage());
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(snapshot.outputOf(retired.owner())), "value", "(D)I"));
    }
}
