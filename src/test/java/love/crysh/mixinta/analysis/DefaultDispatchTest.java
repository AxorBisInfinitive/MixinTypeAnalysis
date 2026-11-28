package love.crysh.mixinta.analysis;

import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.diagnostic.TypedOverwriteException;
import love.crysh.mixinta.testsupport.BytecodeFixtures;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DefaultDispatchTest {
    @ParameterizedTest
    @ValueSource(strings = {"abstract-class", "protected-abstract-class", "class-override", "abstract-interface", "concrete-interface", "shadowed-conflict"})
    void requiresAnExecutableImplementationForConcreteDefaultReceivers(String scenario) throws Exception {
        boolean interfaceCase = scenario.endsWith("interface") || scenario.equals("shadowed-conflict");
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.Subject", "package sample;public interface Subject {private int value(){return 1;}default int run(){return value();}}",
                "sample.Base", "package sample;public class Base {public int value(){return 7;}}",
                "sample.Mask", "package sample;public interface Mask extends Subject {}",
                "sample.Other", "package sample;public interface Other {default int value(){return 8;}}",
                "sample.Third", "package sample;public interface Third {default int value(){return 9;}}",
                "sample.Child", "package sample;public class Child " + (interfaceCase ? "implements Mask" : "extends Base implements Subject")
                        + " {" + (scenario.equals("class-override") ? "public int value(){return 6;}" : "") + "}",
                "sample.SubjectMixin", """
                        package sample;@org.spongepowered.asm.mixin.Mixin(Subject.class)public interface SubjectMixin {
                            @love.crysh.mixinta.anno.TypedOverwrite default int value(){return 2;}
                        }
                        """)));
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        String selected = interfaceCase ? "sample/Mask" : "sample/Base";
        var owner = ClassFiles.read(input.get(selected));
        if (interfaceCase) {
            var method = new org.objectweb.asm.tree.MethodNode(org.objectweb.asm.Opcodes.ACC_PUBLIC
                    | (scenario.equals("concrete-interface") ? 0 : org.objectweb.asm.Opcodes.ACC_ABSTRACT), "value", "()I", null, null);
            if (scenario.equals("concrete-interface")) {
                method.instructions.add(new org.objectweb.asm.tree.IntInsnNode(org.objectweb.asm.Opcodes.BIPUSH, 6));
                method.instructions.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.IRETURN));
                method.maxStack = 1;
                method.maxLocals = 1;
            }
            owner.methods.add(method);
        } else {
            owner.access |= org.objectweb.asm.Opcodes.ACC_ABSTRACT;
            var method = ClassFiles.findMethod(owner, "value", "()I");
            method.access = org.objectweb.asm.Opcodes.ACC_ABSTRACT | (scenario.startsWith("protected")
                    ? org.objectweb.asm.Opcodes.ACC_PROTECTED : org.objectweb.asm.Opcodes.ACC_PUBLIC);
            method.instructions.clear();
            method.localVariables = null;
            method.tryCatchBlocks.clear();
        }
        input.put(selected, ClassFiles.write(owner));
        if (scenario.equals("shadowed-conflict")) {
            var child = ClassFiles.read(input.get("sample/Child"));
            child.interfaces.add("sample/Other");
            child.interfaces.add("sample/Third");
            input.put(child.name, ClassFiles.write(child));
        }
        var baseline = BytecodeFixtures.loader(input).loadClass("sample.Child");
        assertEquals(1, baseline.getMethod("run").invoke(baseline.getConstructor().newInstance()));
        var before = ClassFiles.snapshot(input);
        if (scenario.equals("class-override") || scenario.equals("concrete-interface")) {
            var plan = prepared.analyze(input);
            var output = plan.apply();
            var child = BytecodeFixtures.loader(output).loadClass("sample.Child");
            assertEquals(6, child.getMethod("run").invoke(child.getConstructor().newInstance()));
            output.forEach((name, bytes) -> assertArrayEquals(bytes, plan.apply().get(name)));
            BytecodeFixtures.verify(output);
        } else {
            var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(input));
            String code = scenario.startsWith("protected") ? "DEFAULT_METHOD_ACCESS_CONFLICT"
                    : scenario.equals("shadowed-conflict") ? "DEFAULT_METHOD_CONFLICT" : "DEFAULT_METHOD_ABSTRACT_CONFLICT";
            assertTrue(failure.getMessage().contains(code), failure.getMessage());
            assertTrue(failure.diagnostics().stream().anyMatch(problem -> problem.method().owner().equals("sample/Child")));
            assertTrue(failure.getMessage().contains((scenario.equals("shadowed-conflict") ? "sample/Other" : selected) + ".value()I"), failure.getMessage());
        }
        before.forEach((name, bytes) -> assertArrayEquals(bytes, input.get(name)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"protected-direct", "package-direct", "protected-inherited", "package-inherited",
            "protected-cross-package", "package-cross-package", "private-inherited", "public-inherited", "public-override", "nonpublic-owner"})
    void verifiesClassMethodAccessAfterIntroducingAnInterfaceDefault(String scenario) throws Exception {
        boolean direct = scenario.endsWith("direct");
        boolean nonpublicOwner = scenario.equals("nonpublic-owner");
        String basePackage = scenario.endsWith("cross-package") ? "other" : "sample";
        String visibility = scenario.startsWith("protected") || scenario.equals("public-override") ? "protected "
                : scenario.startsWith("package") ? "" : scenario.startsWith("private") ? "private " : "public ";
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("sample.Subject", "package sample;public interface Subject {private int value(){return 1;}default int run(){return value();}}");
        sources.put(basePackage + ".Base", "package " + basePackage + ";" + (nonpublicOwner ? "" : "public ")
                + "class Base {" + visibility + "int value(){return 7;}}");
        sources.put("sample.Bridge", "package sample;public class Bridge extends " + basePackage + ".Base {}");
        String receiver = nonpublicOwner ? "sample.child.Child" : "sample.Child";
        String selectedOwner = direct ? "sample/Child" : basePackage.replace('.', '/') + "/Base";
        sources.put(receiver, "package " + (nonpublicOwner ? "sample.child" : "sample") + ";public class Child "
                + (direct ? "" : "extends " + (nonpublicOwner ? "sample.Bridge" : basePackage + ".Base") + " ")
                + "implements sample.Subject {" + (direct ? visibility + "int value(){return 7;}"
                    : scenario.equals("public-override") ? "public int value(){return 7;}" : "") + "}");
        sources.put("sample.SubjectMixin", """
                package sample;@org.spongepowered.asm.mixin.Mixin(Subject.class)public interface SubjectMixin {
                    @love.crysh.mixinta.anno.TypedOverwrite default int value(){return 2;}
                }
                """);
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(sources));
        var baseline = BytecodeFixtures.loader(fixture.originals()).loadClass(receiver);
        assertEquals(1, baseline.getMethod("run").invoke(baseline.getConstructor().newInstance()));
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var before = ClassFiles.snapshot(input);
        boolean rejected = scenario.startsWith("protected") || scenario.startsWith("package");
        if (rejected) {
            var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(input));
            assertTrue(failure.getMessage().contains("DEFAULT_METHOD_ACCESS_CONFLICT"), failure.getMessage());
            assertTrue(failure.diagnostics().stream().anyMatch(diagnostic ->
                    new love.crysh.mixinta.model.MethodKey("sample/Child", "value", "()I").equals(diagnostic.method())), failure.getMessage());
            assertTrue(failure.getMessage().contains(selectedOwner + ".value()I"), failure.getMessage());
            assertTrue(failure.getMessage().contains("must be public"), failure.getMessage());
        } else {
            var plan = prepared.analyze(input);
            var output = plan.apply();
            var child = BytecodeFixtures.loader(output).loadClass(receiver);
            assertEquals(scenario.startsWith("private") ? 2 : 7, child.getMethod("run").invoke(child.getConstructor().newInstance()));
            output.forEach((name, bytes) -> assertArrayEquals(bytes, plan.apply().get(name)));
            BytecodeFixtures.verify(output);
        }
        before.forEach((name, bytes) -> assertArrayEquals(bytes, input.get(name)));
    }

    @org.junit.jupiter.api.Test
    void collectsAccessConflictsForEveryAffectedReceiver() {
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.Subject", "package sample;public interface Subject {private int value(){return 1;}}",
                "sample.First", "package sample;public class First implements Subject {protected int value(){return 7;}}",
                "sample.Second", "package sample;public class Second implements Subject {int value(){return 8;}}",
                "sample.SubjectMixin", """
                        package sample;@org.spongepowered.asm.mixin.Mixin(Subject.class)public interface SubjectMixin {
                            @love.crysh.mixinta.anno.TypedOverwrite default int value(){return 2;}
                        }
                        """)));
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(input));
        assertEquals(2, failure.diagnostics().size(), failure.getMessage());
        assertTrue(failure.diagnostics().stream().allMatch(diagnostic -> diagnostic.code().equals("DEFAULT_METHOD_ACCESS_CONFLICT")));
        assertEquals(java.util.List.of("sample/First", "sample/Second"),
                failure.diagnostics().stream().map(diagnostic -> diagnostic.method().owner()).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"conflict", "class-override", "inherited-class", "subinterface", "single-default", "abstract-source", "unchanged-default"})
    void verifiesDispatchAfterIntroducingAnInterfaceDefault(String scenario) throws Exception {
        Map<String, String> sources = new LinkedHashMap<>();
        String original = scenario.equals("abstract-source") ? "int value();"
                : scenario.equals("unchanged-default") ? "default int value(){return 1;}" : "private int value(){return 1;}";
        sources.put("sample.Subject", "package sample;public interface Subject {" + original + "}");
        sources.put("sample.Other", "package sample;public interface Other {default int value(){return 77;}}");
        sources.put("sample.Base", "package sample;public class Base {public int value(){return 8;}}");
        sources.put("sample.Better", "package sample;public interface Better extends Subject,Other {default int value(){return 6;}}");
        String child = switch (scenario) {
            case "class-override", "abstract-source", "unchanged-default" -> "implements Subject,Other {public int value(){return 7;}}";
            case "inherited-class" -> "extends Base implements Subject,Other {}";
            case "subinterface" -> "implements Better {}";
            case "single-default" -> "implements Subject {}";
            default -> "implements Subject,Other {}";
        };
        sources.put("sample.Child", "package sample;public class Child " + child);
        sources.put("sample.SubjectMixin", """
                package sample;@org.spongepowered.asm.mixin.Mixin(Subject.class)public interface SubjectMixin {
                    @love.crysh.mixinta.anno.TypedOverwrite default int value(){return 2;}
                }
                """);
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(sources));
        var prepared = fixture.prepare();
        assertEquals(!scenario.equals("unchanged-default"), !prepared.introducedDefaultMethods().isEmpty());
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var before = ClassFiles.snapshot(input);
        if (scenario.equals("conflict")) {
            var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(input));
            assertTrue(failure.getMessage().contains("DEFAULT_METHOD_CONFLICT"), failure.getMessage());
            assertTrue(failure.getMessage().contains("sample/Other.value()I"), failure.getMessage());
            assertTrue(failure.getMessage().contains("sample/Subject.value()I"), failure.getMessage());
        } else {
            var plan = prepared.analyze(input);
            var output = plan.apply();
            var receiver = BytecodeFixtures.loader(output).loadClass("sample.Child");
            int expected = switch (scenario) {
                case "inherited-class" -> 8;
                case "subinterface" -> 6;
                case "single-default" -> 2;
                default -> 7;
            };
            assertEquals(expected, receiver.getMethod("value").invoke(receiver.getConstructor().newInstance()));
            output.forEach((name, bytes) -> assertArrayEquals(bytes, plan.apply().get(name)));
            BytecodeFixtures.verify(output);
        }
        before.forEach((name, bytes) -> assertArrayEquals(bytes, input.get(name)));
    }
}
