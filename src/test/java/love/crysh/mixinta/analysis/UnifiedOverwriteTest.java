package love.crysh.mixinta.analysis;

import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.diagnostic.TypedOverwriteException;
import love.crysh.mixinta.testsupport.BytecodeFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.MethodInsnNode;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class UnifiedOverwriteTest {
    @ParameterizedTest
    @ValueSource(strings = {"primitive", "reference", "hidden-overload"})
    void preservesAccessibleInheritedOwnersWithoutRetargetingToHiddenOverloads(String scenario) throws Exception {
        boolean reference = scenario.equals("reference");
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("hidden.Parent", "package hidden; class Parent {public static int value("
                + (reference ? "long" : "int") + " x){return (int)x;}}");
        sources.put("hidden.Subject", "package hidden; public class Subject extends Parent {"
                + (scenario.equals("hidden-overload") ? "public static int value(double x){return 99;}" : "") + "}");
        sources.put("caller.Caller", "package caller; public class Caller {public static int run(){return hidden.Subject.value("
                + (reference ? "new api.Pos(3).asLong()" : "3") + ");}}");
        sources.put("api.Pos", "package api; public record Pos(long value){public long asLong(){return value;}}");
        sources.put("rules.Rules", """
                package rules; public class Rules {
                    @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE, method="api.Pos.asLong()J")
                    public static api.Pos keep(api.Pos value){return value;}
                    @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.READ)
                    public static api.Pos read(api.Pos value){return java.util.Objects.requireNonNull(value);}
                }
                """);
        sources.put("hidden.ParentMixin", """
                package hidden; @org.spongepowered.asm.mixin.Mixin(Parent.class) public class ParentMixin {
                    @love.crysh.mixinta.anno.TypedOverwrite(method="value(%s)I"%s)
                    public static int value(%s x){return %s+1;}
                }
                """.formatted(reference ? "J" : "I", reference
                        ? ", parameters=@love.crysh.mixinta.anno.ParameterMigration(parameter=0,rules=rules.Rules.class)" : "",
                        reference ? "api.Pos" : "double", reference ? "(int)x.value()" : "(int)x"));
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(sources));
        assertEquals(3, BytecodeFixtures.loader(fixture.originals()).loadClass("caller.Caller").getMethod("run").invoke(null));
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var before = ClassFiles.snapshot(input);
        var plan = prepared.analyze(input);
        if (scenario.equals("hidden-overload")) {
            var failure = assertThrows(TypedOverwriteException.class, plan::apply);
            assertTrue(failure.diagnostics().stream().anyMatch(problem -> problem.code().equals("INVALID_INVOCATION_FORM")
                    && problem.message().contains("inaccessible owner hidden/Parent")), failure.getMessage());
        } else {
            var output = plan.apply();
            assertEquals(4, BytecodeFixtures.loader(output).loadClass("caller.Caller").getMethod("run").invoke(null));
            var run = ClassFiles.findMethod(ClassFiles.read(output.get("caller/Caller")), "run", "()I");
            for (var instruction : run.instructions) {
                if (instruction instanceof MethodInsnNode call && call.name.equals("value")) assertEquals("hidden/Subject", call.owner);
            }
            BytecodeFixtures.verify(output);
            output.forEach((name, bytes) -> assertArrayEquals(bytes, plan.apply().get(name)));
        }
        before.forEach((name, bytes) -> assertArrayEquals(bytes, input.get(name)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"unrelated", "receiver", "handle", "condy", "indirect-interface"})
    void rejectsSpecialInvocationsWithInvalidCallerContexts(String scenario) {
        boolean indirect = scenario.equals("indirect-interface");
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("sample.Subject", indirect
                ? "package sample; public interface Subject {default int value(){return 1;}}"
                : "package sample; public class Subject {public int value(){return 1;}}");
        sources.put("sample.Middle", "package sample; public interface Middle extends " + (indirect ? "Subject" : "java.io.Serializable") + " {}");
        sources.put("sample.Caller", "package sample; public class Caller "
                + (indirect ? "implements Middle" : scenario.equals("receiver") ? "extends Subject" : "")
                + " {public static int run(){return new " + (indirect ? "Caller" : "Subject") + "().value();}}");
        sources.put("sample.SubjectMixin", """
                package sample; @org.spongepowered.asm.mixin.Mixin(Subject.class) public class SubjectMixin {
                    @love.crysh.mixinta.anno.TypedOverwrite public int value(){return 2;}
                }
                """);
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(sources));
        var prepared = fixture.prepare();
        var physical = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var caller = ClassFiles.read(physical.get("sample/Caller"));
        var run = ClassFiles.findMethod(caller, "run", "()I");
        if (scenario.equals("handle") || scenario.equals("condy")) {
            Object constant = new org.objectweb.asm.Handle(Opcodes.H_INVOKESPECIAL, "sample/Subject", "value", "()I", false);
            if (scenario.equals("condy")) constant = new org.objectweb.asm.ConstantDynamic("nested", "Ljava/lang/Object;",
                    new org.objectweb.asm.Handle(Opcodes.H_INVOKESTATIC, "java/lang/invoke/ConstantBootstraps", "nullConstant",
                            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;", false), constant);
            var instructions = new org.objectweb.asm.tree.InsnList();
            instructions.add(new org.objectweb.asm.tree.LdcInsnNode(constant));
            instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.POP));
            run.instructions.insert(instructions);
        } else {
            for (var instruction : run.instructions) {
                if (instruction instanceof MethodInsnNode call && call.name.equals("value")) {
                    call.owner = "sample/Subject";
                    call.setOpcode(Opcodes.INVOKESPECIAL);
                    call.itf = indirect;
                }
            }
        }
        physical.put(caller.name, ClassFiles.write(caller));
        var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(physical));
        assertTrue(failure.diagnostics().stream().anyMatch(problem -> problem.code().equals("INVALID_INVOCATION_FORM")
                && problem.method().owner().equals("sample/Caller") && problem.message().contains("invokespecial")), failure.getMessage());
        if (scenario.equals("condy")) assertTrue(failure.getMessage().contains("ldc/argument/0"));
        if (scenario.equals("receiver")) assertTrue(failure.getMessage().contains("receiver"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"super", "direct-interface", "private-nest", "invalid-nest", "foreign-nest", "protected", "protected-receiver"})
    void preservesLegalSpecialAndPrivateAccessAndRejectsInvalidReceivers(String scenario) throws Exception {
        boolean directInterface = scenario.equals("direct-interface");
        boolean nest = scenario.endsWith("nest");
        boolean protectedMethod = scenario.startsWith("protected");
        String modifier = nest ? "private" : protectedMethod ? "protected" : "public";
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("outside.Host", "package outside; public class Host {}");
        sources.put("sample.Subject", "package sample; public " + (directInterface ? "interface" : "class") + " Subject {"
                + (directInterface ? "default" : modifier) + " int value(){return 1;}"
                + (nest ? "public static class Caller {public static int run(){return new Subject().value();}}" : "") + "}");
        String caller = nest ? "sample/Subject$Caller" : protectedMethod ? "other/Caller" : "sample/Caller";
        if (!nest) sources.put(caller.replace('/', '.'), "package " + (protectedMethod ? "other" : "sample")
                + "; public class Caller " + (directInterface ? "implements" : "extends") + " sample.Subject {"
                + "public int invoke(){return " + (directInterface ? "sample.Subject.super" : "super") + ".value();}"
                + "public static int run(){return new Caller()." + (scenario.equals("protected-receiver") ? "value" : "invoke") + "();}}");
        sources.put("sample.SubjectMixin", "package sample; @org.spongepowered.asm.mixin.Mixin(Subject.class) public class SubjectMixin {"
                + "@love.crysh.mixinta.anno.TypedOverwrite " + modifier + " int value(){return 2;}}");
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(sources));
        var prepared = fixture.prepare();
        var physical = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        if (scenario.equals("invalid-nest")) {
            var node = ClassFiles.read(physical.get("sample/Subject"));
            node.nestMembers.clear();
            physical.put(node.name, ClassFiles.write(node));
        } else if (scenario.equals("foreign-nest")) {
            for (String name : java.util.List.of("sample/Subject", caller)) {
                var node = ClassFiles.read(physical.get(name));
                node.nestHostClass = "outside/Host";
                node.nestMembers = null;
                physical.put(name, ClassFiles.write(node));
            }
            var host = ClassFiles.read(physical.get("outside/Host"));
            host.nestMembers = java.util.List.of("sample/Subject", caller);
            physical.put(host.name, ClassFiles.write(host));
        } else if (scenario.equals("protected-receiver")) {
            var node = ClassFiles.read(physical.get(caller));
            var run = ClassFiles.findMethod(node, "run", "()I");
            for (var instruction : run.instructions) {
                if (instruction instanceof org.objectweb.asm.tree.TypeInsnNode type && type.getOpcode() == Opcodes.NEW) type.desc = "sample/Subject";
                if (instruction instanceof MethodInsnNode call) call.owner = "sample/Subject";
            }
            physical.put(node.name, ClassFiles.write(node));
        }
        if (scenario.equals("invalid-nest") || scenario.equals("foreign-nest") || scenario.equals("protected-receiver")) {
            var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(physical));
            assertTrue(failure.getMessage().contains("INVALID_INVOCATION_FORM"), failure.getMessage());
        } else {
            var output = prepared.analyze(physical).apply();
            assertEquals(2, BytecodeFixtures.loader(output).loadClass(caller.replace('/', '.')).getMethod("run").invoke(null));
            BytecodeFixtures.verify(output);
        }
    }

    @Test
    void rejectsMigratedDescriptorsThatOverrideAnExistingFinalAncestor() {
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.Parent", "package sample; public class Parent {public final int value(double x){return 1;}}",
                "sample.Subject", "package sample; public class Subject extends Parent {public final int value(int x){return 2;}}",
                "sample.SubjectMixin", """
                        package sample; @org.spongepowered.asm.mixin.Mixin(Subject.class) public class SubjectMixin {
                            @love.crysh.mixinta.anno.TypedOverwrite(method="value(I)I") public final int value(double x){return 3;}
                        }
                        """)));
        var prepared = fixture.prepare();
        var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(BytecodeFixtures.mergeForCoreTest(fixture, prepared)));
        assertTrue(failure.diagnostics().stream().anyMatch(problem -> problem.code().equals("FINAL_OVERRIDE_CONFLICT")
                && problem.message().contains("sample/Parent.value(D)I")), failure.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"new-final", "visibility", "merged-child"})
    void rejectsFinalOverrideConflictsBeforePublishing(String scenario) {
        String original = scenario.equals("visibility") ? "final int value(){return 1;}" : "public int value(){return 1;}";
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.Subject", "package sample; public class Subject {" + original + "}",
                "child.Child", "package child; public class Child extends sample.Subject {"
                        + (scenario.equals("merged-child") ? "" : "public int value(){return 3;}") + "}",
                "sample.SubjectMixin", """
                        package sample; @org.spongepowered.asm.mixin.Mixin(Subject.class) public class SubjectMixin {
                            @love.crysh.mixinta.anno.TypedOverwrite public final int value(){return 2;}
                        }
                        """)));
        var prepared = fixture.prepare();
        assertEquals(java.util.Set.of(new love.crysh.mixinta.model.MethodKey("sample/Subject", "value", "()I")), prepared.finalizedMethods());
        var physical = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        if (scenario.equals("merged-child")) {
            var child = ClassFiles.read(physical.get("child/Child"));
            var body = ClassFiles.findMethod(ClassFiles.read(fixture.originals().get("sample/Subject")), "value", "()I");
            child.methods.add(body);
            physical.put(child.name, ClassFiles.write(child));
        }
        var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(physical));
        assertTrue(failure.diagnostics().stream().anyMatch(problem -> problem.code().equals("FINAL_OVERRIDE_CONFLICT")
                && problem.method().owner().equals("child/Child") && problem.message().contains("sample/Subject.value()I")), failure.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"overload", "other-package", "static", "private", "closed-class"})
    void preservesLegalFinalDeclarations(String scenario) throws Exception {
        String modifier = switch (scenario) {
            case "static" -> "public static ";
            case "private" -> "private ";
            case "other-package" -> "";
            default -> "public ";
        };
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("sample.Subject", "package sample; public " + (scenario.equals("closed-class") ? "final " : "")
                + "class Subject {" + modifier + "int value(){return 1;}}");
        if (!scenario.equals("closed-class")) sources.put("child.Child", "package child; public class Child extends sample.Subject {"
                + (scenario.equals("other-package") ? "public int value(){return 3;}" : "public int value(int x){return x;}") + "}");
        sources.put("sample.SubjectMixin", "package sample; @org.spongepowered.asm.mixin.Mixin(Subject.class) public class SubjectMixin {"
                + "@love.crysh.mixinta.anno.TypedOverwrite " + modifier + "final int value(){return 2;}}");
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(sources));
        var prepared = fixture.prepare();
        assertEquals(scenario.equals("overload") || scenario.equals("other-package"), !prepared.finalizedMethods().isEmpty());
        var output = prepared.analyze(BytecodeFixtures.mergeForCoreTest(fixture, prepared)).apply();
        var type = BytecodeFixtures.loader(output).loadClass("sample.Subject");
        var value = type.getDeclaredMethod("value");
        value.setAccessible(true);
        assertTrue(java.lang.reflect.Modifier.isFinal(value.getModifiers()));
        assertEquals(2, value.invoke(scenario.equals("static") ? null : type.getConstructor().newInstance()));
        BytecodeFixtures.verify(output);
    }

    @ParameterizedTest
    @ValueSource(strings = {"virtual", "special", "interface", "flag", "handle", "condy", "unchanged-handle", "static"})
    void rejectsInvalidInvocationFormsForBoundTargets(String scenario) {
        boolean unchanged = scenario.equals("unchanged-handle");
        String modifier = scenario.equals("static") ? "" : "static ";
        var fixture = BytecodeFixtures.fixture("public " + modifier + "int value(int x){return x;} public static int run(){return new Subject().value(3);}",
                "@TypedOverwrite public " + modifier + "int value(" + (unchanged ? "int" : "double") + " x){return (int)x+1;}");
        var prepared = fixture.prepare();
        var physical = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var node = ClassFiles.read(physical.get("sample/Subject"));
        var run = ClassFiles.findMethod(node, "run", "()I");
        if (scenario.contains("handle") || scenario.equals("condy")) {
            Object constant = new org.objectweb.asm.Handle(Opcodes.H_INVOKEVIRTUAL, node.name, "value", "(I)I", false);
            if (scenario.equals("condy")) constant = new org.objectweb.asm.ConstantDynamic("nested", "Ljava/lang/Object;",
                    new org.objectweb.asm.Handle(Opcodes.H_INVOKESTATIC, "java/lang/invoke/ConstantBootstraps", "nullConstant",
                            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;", false), constant);
            var inserted = new org.objectweb.asm.tree.InsnList();
            inserted.add(new org.objectweb.asm.tree.LdcInsnNode(constant));
            inserted.add(new org.objectweb.asm.tree.InsnNode(Opcodes.POP));
            run.instructions.insert(inserted);
        } else {
            for (var instruction : run.instructions.toArray()) {
                if (instruction instanceof MethodInsnNode call && call.name.equals("value")) {
                    if (scenario.equals("flag")) call.itf = true;
                    else if (scenario.equals("static")) {
                        for (var receiver : run.instructions.toArray()) {
                            if (receiver instanceof org.objectweb.asm.tree.TypeInsnNode || receiver.getOpcode() == Opcodes.DUP
                                    || receiver instanceof MethodInsnNode init && init.name.equals("<init>")) run.instructions.remove(receiver);
                        }
                        call.setOpcode(Opcodes.INVOKESTATIC);
                    } else {
                        for (var discard : run.instructions.toArray()) if (discard.getOpcode() == Opcodes.POP) run.instructions.remove(discard);
                        call.setOpcode(switch (scenario) {
                            case "special" -> Opcodes.INVOKESPECIAL;
                            case "interface" -> Opcodes.INVOKEINTERFACE;
                            default -> Opcodes.INVOKEVIRTUAL;
                        });
                        call.itf = scenario.equals("interface");
                    }
                }
            }
        }
        physical.put(node.name, ClassFiles.write(node));
        var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(physical));
        assertTrue(failure.diagnostics().stream().anyMatch(problem -> problem.code().equals("INVALID_INVOCATION_FORM")
                && problem.instruction() >= 0 && problem.message().contains("sample/Subject.value(I)I")), failure.getMessage());
        if (scenario.equals("condy")) assertTrue(failure.getMessage().contains("ldc/argument/0"));
    }

    @Test
    void rejectsFinalInterfaceImplementations() {
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.Subject", "package sample; public interface Subject {default int value(){return 1;}}",
                "sample.SubjectMixin", """
                        package sample; @org.spongepowered.asm.mixin.Mixin(Subject.class) public class SubjectMixin {
                            @love.crysh.mixinta.anno.TypedOverwrite public final int value(){return 2;}
                        }
                        """)));
        var prepared = fixture.prepare();
        var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(BytecodeFixtures.mergeForCoreTest(fixture, prepared)));
        assertTrue(failure.diagnostics().stream().anyMatch(problem -> problem.code().equals("INVALID_IMPLEMENTATION_ACCESS")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void installsMergedBehaviorFlagsAndRestoresPreparationFlags(boolean initiallySynchronized) throws Exception {
        var fixture = BytecodeFixtures.fixture("protected static final int value(){return 1;}",
                "@TypedOverwrite protected static " + (initiallySynchronized ? "synchronized " : "") + "int value(){return 2;}");
        var prepared = fixture.prepare();
        var physical = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var binding = prepared.bindings().getFirst();
        var node = ClassFiles.read(physical.get(binding.original().owner()));
        var method = ClassFiles.findMethod(node, binding.staged().name(), binding.staged().descriptor());
        assertNotEquals(0, method.access & Opcodes.ACC_SYNTHETIC);
        method.access ^= Opcodes.ACC_SYNCHRONIZED;
        physical.put(node.name, ClassFiles.write(node));
        var before = ClassFiles.snapshot(physical);
        var plan = prepared.analyze(physical);
        var output = plan.apply();
        var installed = ClassFiles.findMethod(ClassFiles.read(output.get(node.name)), "value", "()I");
        assertEquals(!initiallySynchronized, (installed.access & Opcodes.ACC_SYNCHRONIZED) != 0);
        assertNotEquals(0, installed.access & Opcodes.ACC_FINAL);
        assertNotEquals(0, installed.access & Opcodes.ACC_PROTECTED);
        assertEquals(0, installed.access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC));
        BytecodeFixtures.verify(output);
        var reflected = BytecodeFixtures.loader(output).loadClass("sample.Subject").getDeclaredMethod("value");
        reflected.setAccessible(true);
        assertEquals(2, reflected.invoke(null));
        output.forEach((name, bytes) -> assertArrayEquals(bytes, plan.apply().get(name)));
        before.forEach((name, bytes) -> assertArrayEquals(bytes, physical.get(name)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"static", "visibility", "final", "abstract", "native", "empty"})
    void rejectsInvalidMergedImplementationStructure(String change) {
        var fixture = BytecodeFixtures.fixture("public static int value(){return 1;}",
                "@TypedOverwrite public static int value(){return 2;}");
        var prepared = new TypedOverwriteAnalyzer().prepareRuntime(fixture.originals(), fixture.mixins(),
                Map.of("sample/SubjectMixin", java.util.List.of("sample/Subject")));
        var physical = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var binding = prepared.bindings().getFirst();
        var node = ClassFiles.read(physical.get(binding.original().owner()));
        var method = ClassFiles.findMethod(node, binding.staged().name(), binding.staged().descriptor());
        switch (change) {
            case "static" -> method.access &= ~Opcodes.ACC_STATIC;
            case "visibility" -> method.access = (method.access & ~Opcodes.ACC_PUBLIC) | Opcodes.ACC_PRIVATE;
            case "final" -> method.access |= Opcodes.ACC_FINAL;
            case "abstract" -> method.access |= Opcodes.ACC_ABSTRACT;
            case "native" -> method.access |= Opcodes.ACC_NATIVE;
            case "empty" -> method.instructions.clear();
            default -> throw new AssertionError(change);
        }
        physical.put(node.name, ClassFiles.write(node));
        String code = switch (change) {
            case "static", "visibility", "final" -> "IMPLEMENTATION_ACCESS_CHANGED";
            default -> "MISSING_IMPLEMENTATION";
        };
        var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(physical));
        assertTrue(failure.diagnostics().stream().anyMatch(problem -> problem.code().equals(code)), failure.getMessage());
    }

    @Test
    void rejectsSynchronizedInterfaceImplementations() {
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.Subject", "package sample; public interface Subject{default int value(){return 1;}}",
                "sample.SubjectMixin", """
                        package sample; @org.spongepowered.asm.mixin.Mixin(Subject.class) public interface SubjectMixin {
                            @love.crysh.mixinta.anno.TypedOverwrite default int value(){return 2;}
                        }
                        """)));
        var prepared = fixture.prepare();
        var physical = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var binding = prepared.bindings().getFirst();
        var node = ClassFiles.read(physical.get(binding.original().owner()));
        ClassFiles.findMethod(node, binding.staged().name(), binding.staged().descriptor()).access |= Opcodes.ACC_SYNCHRONIZED;
        physical.put(node.name, ClassFiles.write(node));
        var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(physical));
        assertTrue(failure.diagnostics().stream().anyMatch(problem -> problem.code().equals("INVALID_IMPLEMENTATION_ACCESS")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"entry", "factory"})
    void analyzesSurvivingBodiesAndFactorySummariesInAMixedBatch(String scenario) throws Exception {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("sample.BlockPos", "package sample; public record BlockPos(long value){public long asLong(){return value;}}");
        sources.put("sample.Subject", "package sample; public final class Subject {public static int lookup(long value){return 77;}}");
        String body = "java.util.Queue<Long> values=Factory.make(); values.add(new BlockPos(12).asLong()); return Subject.lookup(values.poll());";
        sources.put("sample.Factory", "package sample; public class Factory {"
                + "public static java.util.Queue<Long> make(){return new java.util.ArrayDeque<>(java.util.List.of(777L));}"
                + "public static int entry(){return 77;} }");
        if (scenario.equals("entry")) {
            sources.put("sample.Factory", "package sample; public class Factory {public static int entry(){return 77;}}");
            body = "java.util.Queue<Long> values=new java.util.ArrayDeque<>(); values.add(new BlockPos(12).asLong()); return Subject.lookup(values.poll());";
        }
        sources.put("sample.Client", "package sample; public class Client {public static int run(){"
                + (scenario.equals("entry") ? "return Factory.entry();" : body) + "}}");
        sources.put("sample.FactoryMixin", "package sample; @org.spongepowered.asm.mixin.Mixin(Factory.class) public class FactoryMixin {"
                + "@love.crysh.mixinta.anno.TypedOverwrite "
                + (scenario.equals("entry") ? "public static int entry(){" + body + "}"
                        : "public static java.util.Queue<Long> make(){return new java.util.ArrayDeque<>();}") + "}");
        sources.put("sample.SubjectMixin", """
                package sample;
                import love.crysh.mixinta.anno.*;
                @org.spongepowered.asm.mixin.Mixin(Subject.class) public class SubjectMixin {
                    @TypedOverwrite(method="lookup(J)I", parameters=@ParameterMigration(parameter=0,rules=SubjectMixin.class))
                    public static int lookup(BlockPos value){return (int)value.value();}
                    @TypeRule(value=TypeRule.Kind.SOURCE,method="sample.BlockPos.asLong()J")
                    private static BlockPos keep(BlockPos value){return value;}
                    @TypeRule(TypeRule.Kind.READ)
                    private static BlockPos read(BlockPos value){return java.util.Objects.requireNonNull(value);}
                }
                """);
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(sources));
        var prepared = fixture.prepare();
        var physical = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var before = ClassFiles.snapshot(physical);
        var plan = prepared.analyze(physical);
        var output = plan.apply();
        BytecodeFixtures.verify(output);
        assertEquals(12, BytecodeFixtures.loader(output).loadClass("sample.Client").getMethod("run").invoke(null));
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")), "lookup", "(Lsample/BlockPos;)I"));
        assertNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")), "lookup", "(J)I"));
        for (String owner : new String[] {"sample/Client", "sample/Factory"}) {
            for (var method : ClassFiles.read(output.get(owner)).methods) {
                for (var instruction : method.instructions) {
                    assertFalse(instruction instanceof MethodInsnNode call && call.owner.equals("java/lang/Long"));
                }
            }
        }
        before.forEach((name, bytes) -> assertArrayEquals(bytes, physical.get(name)));
        output.forEach((name, bytes) -> assertArrayEquals(bytes, plan.apply().get(name)));
    }

    @Test
    void freezesHiddenStaticTargetBeforeDeletingItsOldDescriptor() throws Exception {
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.Parent", "package sample; public class Parent {public static int div(int x){return 100;}}",
                "sample.Subject", "package sample; public class Subject extends Parent {public static int div(int x){return 200;} public static int run(){return div(5);}}",
                "sample.SubjectMixin", """
                        package sample;
                        @org.spongepowered.asm.mixin.Mixin(Subject.class) public class SubjectMixin {
                            @love.crysh.mixinta.anno.TypedOverwrite(method="div(I)I")
                            public static int div(double value){return (int)value+1;}
                        }
                        """)));
        var output = fixture.transform();
        assertEquals(6, BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("run").invoke(null));
    }

    @Test
    void rejectsOrdinaryInjectionChangesForUnchangedDescriptors() {
        var fixture = BytecodeFixtures.fixture("public static int value(){return 1;}",
                "@TypedOverwrite public static int value(){return 2;}");
        var prepared = fixture.prepare();
        var physical = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var node = ClassFiles.read(physical.get("sample/Subject"));
        ClassFiles.findMethod(node, "value", "()I").instructions.insert(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.NOP));
        physical.put(node.name, ClassFiles.write(node));
        var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(physical));
        assertTrue(failure.diagnostics().stream().anyMatch(problem -> problem.code().equals("TARGET_CHANGED_AFTER_PREPARATION")));
    }

    @Test
    void keepsTheBoundOwnerWhenASubclassHasTheNewReferenceOverload() throws Exception {
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.BlockPos", "package sample; public record BlockPos(long value){public long asLong(){return value;}}",
                "sample.Parent", "package sample; public class Parent{public static int lookup(long value){return 77;}}",
                "sample.Subject", """
                        package sample; public class Subject extends Parent {
                            public static int lookup(BlockPos value){return 999;}
                            public static int run(){return Subject.lookup(new BlockPos(12).asLong());}
                        }
                        """,
                "sample.ParentMixin", """
                        package sample;
                        import love.crysh.mixinta.anno.*;
                        @org.spongepowered.asm.mixin.Mixin(Parent.class) public class ParentMixin {
                            @TypedOverwrite(method="lookup(J)I",parameters=@ParameterMigration(parameter=0,rules=ParentMixin.class))
                            public static int lookup(BlockPos value){return (int)value.value();}
                            @TypeRule(value=TypeRule.Kind.SOURCE,method="sample.BlockPos.asLong()J")
                            private static BlockPos keep(BlockPos value){return value;}
                            @TypeRule(TypeRule.Kind.READ)
                            private static BlockPos read(BlockPos value){return java.util.Objects.requireNonNull(value);}
                        }
                        """)));
        var output = fixture.transform();
        assertEquals(12, BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("run").invoke(null));
        BytecodeFixtures.verify(output);
    }
}
