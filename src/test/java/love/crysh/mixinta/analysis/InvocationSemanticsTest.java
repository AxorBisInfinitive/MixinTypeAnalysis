package love.crysh.mixinta.analysis;

import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.diagnostic.TypedOverwriteException;
import love.crysh.mixinta.testsupport.BytecodeFixtures;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class InvocationSemanticsTest {
    @ParameterizedTest
    @ValueSource(strings = {"direct", "handle", "condy", "independent"})
    void normalizesTheSelectedTemporaryWhenTheSymbolDeclaresAnIndependentAncestor(String scenario) throws Exception {
        boolean independent = scenario.equals("independent");
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.Parent", "package sample;public class Parent {public int placeholder(){return 9;}}",
                "sample.Subject", "package sample;public class Subject extends Parent {public int value(){return 1;}}",
                "sample.Caller", "package sample;public class Caller extends " + (independent ? "Parent" : "Subject")
                        + " {public int invoke(){return super." + (independent ? "placeholder" : "value")
                        + "();}public static int run(){return new Caller().invoke();}}",
                "sample.Bootstrap", """
                        package sample;public class Bootstrap{
                            public static Object constant(java.lang.invoke.MethodHandles.Lookup lookup,String name,Class<?> type,java.lang.invoke.MethodHandle handle){return handle;}
                        }
                        """,
                "sample.SubjectMixin", """
                        package sample;@org.spongepowered.asm.mixin.Mixin(Subject.class)public class SubjectMixin{
                            @love.crysh.mixinta.anno.TypedOverwrite public int value(){return 2;}
                        }
                        """)));
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        String staged = prepared.bindings().getFirst().staged().name();
        var parent = ClassFiles.read(input.get("sample/Parent"));
        ClassFiles.findMethod(parent, "placeholder", "()I").name = staged;
        input.put(parent.name, ClassFiles.write(parent));
        var caller = ClassFiles.read(input.get("sample/Caller"));
        var invoke = ClassFiles.findMethod(caller, "invoke", "()I");
        for (var instruction : invoke.instructions.toArray()) {
            if (!(instruction instanceof MethodInsnNode call)) continue;
            call.owner = parent.name;
            call.name = staged;
            if (scenario.equals("handle") || scenario.equals("condy")) {
                Object constant = new Handle(Opcodes.H_INVOKESPECIAL, parent.name, staged, "()I", false);
                if (scenario.equals("condy")) constant = new ConstantDynamic("handle", "Ljava/lang/invoke/MethodHandle;",
                        new Handle(Opcodes.H_INVOKESTATIC, "sample/Bootstrap", "constant",
                                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;Ljava/lang/invoke/MethodHandle;)Ljava/lang/Object;", false), constant);
                invoke.instructions.insertBefore(call, new LdcInsnNode(constant));
                invoke.instructions.insertBefore(call, new InsnNode(Opcodes.SWAP));
                invoke.instructions.set(call, new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandle", "invokeExact", "(Lsample/Caller;)I", false));
                invoke.maxStack = 2;
            }
        }
        input.put(caller.name, ClassFiles.write(caller));
        var before = ClassFiles.snapshot(input);
        int expected = independent ? 9 : 2;
        assertEquals(expected, BytecodeFixtures.loader(input).loadClass("sample.Caller").getMethod("run").invoke(null));
        var plan = prepared.analyze(input);
        var output = plan.apply();
        assertEquals(expected, BytecodeFixtures.loader(output).loadClass("sample.Caller").getMethod("run").invoke(null));
        assertEquals(!independent, plan.modifiedClasses().contains(caller.name));
        before.forEach((name, bytes) -> assertArrayEquals(bytes, input.get(name)));
        output.forEach((name, bytes) -> assertArrayEquals(bytes, plan.apply().get(name)));
        BytecodeFixtures.verify(output);
    }

    @org.junit.jupiter.api.Test
    void verifiesReplacementReturnTypesBeforePublishing() {
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.Subject", "package sample; public class Subject {public static String value(){return \"old\";}}",
                "sample.SubjectMixin", """
                        package sample; @org.spongepowered.asm.mixin.Mixin(Subject.class) public class SubjectMixin {
                            @love.crysh.mixinta.anno.TypedOverwrite public static String value(){return "new";}
                        }
                        """)));
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var subject = ClassFiles.read(input.get("sample/Subject"));
        var binding = prepared.bindings().getFirst();
        var method = ClassFiles.findMethod(subject, binding.staged().name(), binding.staged().descriptor());
        method.instructions.clear();
        method.localVariables = null;
        method.instructions.add(new TypeInsnNode(Opcodes.NEW, "java/lang/Object"));
        method.instructions.add(new InsnNode(Opcodes.DUP));
        method.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false));
        method.instructions.add(new InsnNode(Opcodes.ARETURN));
        method.maxStack = 2;
        input.put(subject.name, ClassFiles.write(subject));
        var before = ClassFiles.snapshot(input);
        var plan = prepared.analyze(input);
        var failure = assertThrows(TypedOverwriteException.class, plan::apply);
        assertTrue(failure.getMessage().contains("OUTPUT_VERIFICATION_FAILED"), failure.getMessage());
        before.forEach((name, bytes) -> assertArrayEquals(bytes, input.get(name)));
    }

    @org.junit.jupiter.api.Test
    void rejectsUsesOfThisBeforeTheSuperConstructor() {
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.Subject", "package sample; public class Subject {public int value(){return 1;}}",
                "sample.Caller", "package sample; public class Caller extends Subject {public Caller(){super();value();}}",
                "sample.SubjectMixin", """
                        package sample; @org.spongepowered.asm.mixin.Mixin(Subject.class) public class SubjectMixin {
                            @love.crysh.mixinta.anno.TypedOverwrite public int value(){return 2;}
                        }
                        """)));
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var caller = ClassFiles.read(input.get("sample/Caller"));
        var constructor = ClassFiles.findMethod(caller, "<init>", "()V");
        for (var instruction : constructor.instructions.toArray()) {
            if (instruction instanceof MethodInsnNode call && call.name.equals("<init>")) {
                constructor.instructions.remove(call.getPrevious());
                constructor.instructions.remove(call);
            }
        }
        input.put(caller.name, ClassFiles.write(caller));
        var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(input));
        assertTrue(failure.getMessage().contains("INVALID_CALLER_BYTECODE"), failure.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"direct", "handle", "condy", "subclass-overload", "interface-owner"})
    void normalizesInheritedTemporaryReferencesUsingTheirFrozenDeclarations(String scenario) throws Exception {
        boolean isInterface = scenario.equals("interface-owner");
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("sample.Subject", "package sample; public " + (isInterface ? "interface" : "class")
                + " Subject {public " + (isInterface ? "default" : "static") + " int value(){return 1;}}");
        sources.put("sample.Middle", "package sample; public class Middle " + (isInterface ? "implements" : "extends")
                + " Subject {" + (scenario.equals("subclass-overload") ? "public static int value(){return 99;}" : "") + "}");
        sources.put("sample.Caller", "package sample; public class Caller {public static int run(){return "
                + (isInterface ? "new Middle()" : "Middle") + ".value();}}");
        sources.put("sample.SubjectMixin", "package sample; @org.spongepowered.asm.mixin.Mixin(Subject.class) public "
                + (isInterface ? "interface" : "class") + " SubjectMixin {@love.crysh.mixinta.anno.TypedOverwrite public "
                + (isInterface ? "default" : "static") + " int value(){return 2;}}");
        sources.put("sample.Bootstrap", """
                package sample; public class Bootstrap {
                    public static Object constant(java.lang.invoke.MethodHandles.Lookup lookup,String name,Class<?> type,java.lang.invoke.MethodHandle handle){return handle;}
                }
                """);
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(sources));
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        String staged = prepared.bindings().getFirst().staged().name();
        var caller = ClassFiles.read(input.get("sample/Caller"));
        var run = ClassFiles.findMethod(caller, "run", "()I");
        for (var instruction : run.instructions.toArray()) {
            if (!(instruction instanceof MethodInsnNode call) || !call.name.equals("value")) continue;
            if (scenario.equals("handle") || scenario.equals("condy")) {
                Object constant = new Handle(Opcodes.H_INVOKESTATIC, "sample/Middle", staged, "()I", false);
                if (scenario.equals("condy")) constant = new ConstantDynamic("handle", "Ljava/lang/invoke/MethodHandle;",
                        new Handle(Opcodes.H_INVOKESTATIC, "sample/Bootstrap", "constant",
                                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;Ljava/lang/invoke/MethodHandle;)Ljava/lang/Object;", false), constant);
                run.instructions.insertBefore(call, new LdcInsnNode(constant));
                run.instructions.set(call, new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandle", "invokeExact", "()I", false));
            } else call.name = staged;
        }
        input.put(caller.name, ClassFiles.write(caller));
        var before = ClassFiles.snapshot(input);
        var plan = prepared.analyze(input);
        var output = plan.apply();
        assertTrue(plan.modifiedClasses().contains(caller.name));
        assertEquals(2, BytecodeFixtures.loader(output).loadClass("sample.Caller").getMethod("run").invoke(null));
        output.forEach((name, bytes) -> {
            for (var method : ClassFiles.read(bytes).methods) {
                love.crysh.mixinta.bytecode.MethodReferences.inspect(method, reference -> assertNotEquals(staged, reference.symbol().name()));
            }
            assertArrayEquals(bytes, plan.apply().get(name));
        });
        if (isInterface) {
            for (var instruction : ClassFiles.findMethod(ClassFiles.read(output.get(caller.name)), "run", "()I").instructions) {
                if (instruction instanceof MethodInsnNode call && call.name.equals("value")) {
                    assertEquals(Opcodes.INVOKEVIRTUAL, call.getOpcode());
                    assertEquals("sample/Middle", call.owner);
                    assertFalse(call.itf);
                }
            }
        }
        before.forEach((name, bytes) -> assertArrayEquals(bytes, input.get(name)));
        BytecodeFixtures.verify(output);
    }

    @ParameterizedTest
    @ValueSource(strings = {"static-argument", "uninitialized-receiver", "uninitialized-argument", "different-new", "wrong-constructor", "initialized-alias", "null-argument"})
    void validatesReferenceArgumentsAndObjectInitialization(String scenario) throws Exception {
        boolean staticCall = scenario.equals("static-argument") || scenario.equals("null-argument") || scenario.equals("uninitialized-argument");
        String parameters = scenario.equals("uninitialized-argument") ? "Subject value" : staticCall ? "String value" : "";
        String body = staticCall ? "return Subject.value(" + (scenario.equals("uninitialized-argument") ? "new Subject()"
                : scenario.equals("null-argument") ? "null" : "\"x\"") + ");"
                : "Subject value=new Subject();Subject alias=value;return alias.value();";
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.Subject", "package sample; public class Subject {public " + (staticCall ? "static " : "") + "int value(" + parameters + "){return 1;}}",
                "sample.Caller", "package sample; public class Caller {public static int run(){" + body + "}}",
                "sample.SubjectMixin", "package sample; @org.spongepowered.asm.mixin.Mixin(Subject.class) public class SubjectMixin {"
                        + "@love.crysh.mixinta.anno.TypedOverwrite public " + (staticCall ? "static " : "") + "int value(" + parameters + "){return 2;}}")));
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var caller = ClassFiles.read(input.get("sample/Caller"));
        var run = ClassFiles.findMethod(caller, "run", "()I");
        if (scenario.equals("different-new")) {
            run.instructions.clear();
            run.localVariables = null;
            run.instructions.add(new TypeInsnNode(Opcodes.NEW, "sample/Subject"));
            run.instructions.add(new InsnNode(Opcodes.DUP));
            run.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ASTORE, 0));
            run.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "sample/Subject", "<init>", "()V", false));
            run.instructions.add(new TypeInsnNode(Opcodes.NEW, "sample/Subject"));
            run.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "sample/Subject", "value", "()I", false));
            run.instructions.add(new InsnNode(Opcodes.IRETURN));
        } else for (var instruction : run.instructions.toArray()) {
            if (scenario.startsWith("uninitialized") && (instruction.getOpcode() == Opcodes.DUP
                    || instruction instanceof MethodInsnNode call && call.name.equals("<init>"))) run.instructions.remove(instruction);
            if (scenario.equals("wrong-constructor") && instruction instanceof MethodInsnNode call && call.name.equals("<init>")) call.owner = "java/lang/Object";
            if (scenario.equals("static-argument") && instruction instanceof LdcInsnNode) {
                var value = new InsnList();
                value.add(new TypeInsnNode(Opcodes.NEW, "java/lang/Object"));
                value.add(new InsnNode(Opcodes.DUP));
                value.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false));
                run.instructions.insertBefore(instruction, value);
                run.instructions.remove(instruction);
                run.maxStack = 2;
            }
        }
        input.put(caller.name, ClassFiles.write(caller));
        var before = ClassFiles.snapshot(input);
        if (scenario.equals("initialized-alias") || scenario.equals("null-argument")) {
            var output = prepared.analyze(input).apply();
            assertEquals(2, BytecodeFixtures.loader(output).loadClass("sample.Caller").getMethod("run").invoke(null));
            BytecodeFixtures.verify(output);
        } else {
            var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(input));
            assertTrue(failure.diagnostics().stream().anyMatch(problem -> problem.code().equals("INVALID_CALLER_BYTECODE")
                    && problem.method().owner().equals("sample/Caller")), failure.getMessage());
        }
        before.forEach((name, bytes) -> assertArrayEquals(bytes, input.get(name)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"unmodeled-override", "modeled-override", "inherited"})
    void selectsTheActualSpecialContainerBody(String scenario) throws Exception {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("sample.Pos", "package sample; public record Pos(long value){public long asLong(){return value;}}");
        sources.put("sample.A", """
                package sample; public class A {public java.util.Queue<Long> make(){
                    var queue=new java.util.ArrayDeque<Long>(); queue.add(new Pos(12).asLong()); return queue;
                }}
                """);
        sources.put("sample.B", "package sample; public class B extends A {" + (scenario.equals("inherited") ? "" : """
                public java.util.Queue<Long> make(){
                    var queue=new java.util.ArrayDeque<Long>(); queue.add(%s); return queue;
                }
                """.formatted(scenario.equals("modeled-override") ? "new Pos(42).asLong()" : "42L")) + "}");
        sources.put("sample.C", "package sample; public class C extends B {public int run(){return Subject.lookup(super.make().poll());}}");
        sources.put("sample.Subject", "package sample; public class Subject {public static int lookup(long value){return (int)value;}}");
        sources.put("sample.SubjectMixin", """
                package sample; @org.spongepowered.asm.mixin.Mixin(Subject.class) public class SubjectMixin {
                    @love.crysh.mixinta.anno.TypedOverwrite(method="lookup(J)I")
                    public static int lookup(Pos value){return (int)value.value();}
                }
                """);
        sources.put("sample.AMixin", """
                package sample; @org.spongepowered.asm.mixin.Mixin(A.class) public class AMixin {
                    @love.crysh.mixinta.anno.TypedOverwrite public java.util.Queue<Long> make(){
                        var queue=new java.util.ArrayDeque<Long>(); queue.add(new Pos(12).asLong()); return queue;
                    }
                }
                """);
        sources.put("sample.Rules", """
                package sample; @org.spongepowered.asm.mixin.Mixin(Subject.class) public class Rules {
                    @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,method="sample.Pos.asLong()J",
                        overwrite="sample.SubjectMixin.lookup(Lsample/Pos;)I")
                    public static Pos keep(Pos value){return value;}
                    @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.READ,
                        overwrite="sample.SubjectMixin.lookup(Lsample/Pos;)I")
                    public static Pos read(Pos value){return java.util.Objects.requireNonNull(value);}
                }
                """);
        var bytes = BytecodeFixtures.compile(sources);
        var caller = ClassFiles.read(bytes.get("sample/C"));
        for (var instruction : ClassFiles.findMethod(caller, "run", "()I").instructions) {
            if (instruction instanceof MethodInsnNode call && call.name.equals("make")) call.owner = "sample/A";
        }
        bytes.put(caller.name, ClassFiles.write(caller));
        var fixture = BytecodeFixtures.split(bytes);
        var original = BytecodeFixtures.loader(fixture.originals()).loadClass("sample.C");
        int expected = scenario.equals("inherited") ? 12 : 42;
        assertEquals(expected, original.getMethod("run").invoke(original.getConstructor().newInstance()));
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var snapshot = ClassFiles.snapshot(input);
        if (scenario.equals("unmodeled-override")) {
            var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(input));
            assertTrue(failure.diagnostics().stream().anyMatch(problem -> problem.code().equals("MISSING_PRODUCER_RULE")
                    && problem.method().owner().equals("sample/B")), failure.getMessage());
        } else {
            var plan = prepared.analyze(input);
            var output = plan.apply();
            var type = BytecodeFixtures.loader(output).loadClass("sample.C");
            assertEquals(expected, type.getMethod("run").invoke(type.getConstructor().newInstance()));
            BytecodeFixtures.verify(output);
            output.forEach((name, value) -> assertArrayEquals(value, plan.apply().get(name)));
        }
        snapshot.forEach((name, value) -> assertArrayEquals(value, input.get(name)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"direct", "handle", "condy"})
    void rejectsInheritedInterfaceStaticReferences(String scenario) {
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.Subject", "package sample; public interface Subject {static int value(){return 1;}}",
                "sample.Middle", "package sample; public interface Middle extends Subject {}",
                "sample.Caller", "package sample; public class Caller {public static int run(){return Subject.value();}}",
                "sample.SubjectMixin", """
                        package sample; @org.spongepowered.asm.mixin.Mixin(Subject.class) public interface SubjectMixin {
                            @love.crysh.mixinta.anno.TypedOverwrite static int value(){return 2;}
                        }
                        """)));
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var caller = ClassFiles.read(input.get("sample/Caller"));
        var run = ClassFiles.findMethod(caller, "run", "()I");
        if (scenario.equals("direct")) {
            for (var instruction : run.instructions) {
                if (instruction instanceof MethodInsnNode call && call.name.equals("value")) call.owner = "sample/Middle";
            }
        } else {
            Object constant = new Handle(Opcodes.H_INVOKESTATIC, "sample/Middle", "value", "()I", true);
            if (scenario.equals("condy")) constant = new ConstantDynamic("nested", "Ljava/lang/Object;",
                    new Handle(Opcodes.H_INVOKESTATIC, "java/lang/invoke/ConstantBootstraps", "nullConstant",
                            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;", false), constant);
            var extra = new InsnList();
            extra.add(new LdcInsnNode(constant));
            extra.add(new InsnNode(Opcodes.POP));
            run.instructions.insert(extra);
        }
        input.put(caller.name, ClassFiles.write(caller));
        var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(input));
        assertTrue(failure.diagnostics().stream().anyMatch(problem -> problem.code().equals("INVALID_INVOCATION_FORM")
                && problem.message().contains("sample/Middle.value()I")), failure.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"object", "primitive", "subclass", "null"})
    void verifiesPublicVirtualReceiversEvenWithoutCallerEdits(String scenario) throws Exception {
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.Subject", "package sample; public class Subject {public int value(){return 1;}}",
                "sample.Child", "package sample; public class Child extends Subject {}",
                "sample.Caller", "package sample; public class Caller {public static int run(){return "
                        + (scenario.equals("null") ? "((Subject)null)" : "new Child()") + ".value();}}",
                "sample.SubjectMixin", """
                        package sample; @org.spongepowered.asm.mixin.Mixin(Subject.class) public class SubjectMixin {
                            @love.crysh.mixinta.anno.TypedOverwrite public int value(){return 2;}
                        }
                        """)));
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var caller = ClassFiles.read(input.get("sample/Caller"));
        var run = ClassFiles.findMethod(caller, "run", "()I");
        for (var instruction : run.instructions.toArray()) {
            if (instruction instanceof MethodInsnNode call && call.name.equals("value")) call.owner = "sample/Subject";
            if (scenario.equals("object")) {
                if (instruction instanceof TypeInsnNode type && type.getOpcode() == Opcodes.NEW) type.desc = "java/lang/Object";
                if (instruction instanceof MethodInsnNode call && call.name.equals("<init>")) call.owner = "java/lang/Object";
            } else if (scenario.equals("primitive") && !(instruction instanceof MethodInsnNode call && call.name.equals("value"))
                    && instruction.getOpcode() >= 0 && instruction.getOpcode() != Opcodes.IRETURN) {
                run.instructions.remove(instruction);
            }
        }
        if (scenario.equals("primitive")) run.instructions.insert(new InsnNode(Opcodes.ICONST_1));
        input.put(caller.name, ClassFiles.write(caller));
        if (scenario.equals("object") || scenario.equals("primitive")) {
            var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(input));
            assertTrue(failure.getMessage().contains("INVALID_CALLER_BYTECODE"), failure.getMessage());
        } else {
            var plan = prepared.analyze(input);
            var output = plan.apply();
            assertFalse(plan.modifiedClasses().contains("sample/Caller"));
            var type = BytecodeFixtures.loader(output).loadClass("sample.Caller");
            if (scenario.equals("subclass")) assertEquals(2, type.getMethod("run").invoke(null));
            else assertInstanceOf(NullPointerException.class, assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> type.getMethod("run").invoke(null)).getCause());
            BytecodeFixtures.verify(output);
        }
    }
}
