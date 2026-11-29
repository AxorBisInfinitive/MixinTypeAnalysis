package love.crysh.mixinta.analysis;

import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.diagnostic.TypedOverwriteException;
import love.crysh.mixinta.testsupport.BytecodeFixtures;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TypedReturnMigrationTest {
    @Test
    void propagatesWidenedReturnThroughLocalAndPrimitiveBoxing() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                public static int value() { return 7; }
                public static Object boxed() {
                    int result = value();
                    return Integer.valueOf(result);
                }
                """, """
                @TypedOverwrite(method = "value()I")
                public static long value() { return 4294967294L; }
                """);

        var output = fixture.transform();

        BytecodeFixtures.verify(output);
        Object boxed = BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("boxed").invoke(null);
        assertInstanceOf(Long.class, boxed);
        assertEquals(4294967294L, boxed);
        var subject = ClassFiles.read(output.get("sample/Subject"));
        var boxedMethod = ClassFiles.findMethod(subject, "boxed", "()Ljava/lang/Object;");
        boolean foundLongBoxing = false;
        for (var instruction : boxedMethod.instructions) {
            if (instruction instanceof MethodInsnNode call && call.name.equals("valueOf")) {
                assertEquals("java/lang/Long", call.owner);
                assertEquals("(J)Ljava/lang/Long;", call.desc);
                foundLongBoxing = true;
            }
            assertTrue(instruction.getOpcode() != Opcodes.L2I);
        }
        assertTrue(foundLongBoxing);
    }

    @Test
    void propagatesWidenedReturnIntoSlf4jPlaceholderArgument() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("Subject");
                public static int value(int a, int b) { return a + b; }
                public static void run() {
                    int result = value(2147483647, 2147483647);
                    LOGGER.info("Result: {}", result);
                }
                """, """
                @TypedOverwrite(method = "value(II)I")
                public static long value(long a, long b) { return a + b; }
                """);

        var output = fixture.transform();

        BytecodeFixtures.verify(output);
        var subject = ClassFiles.read(output.get("sample/Subject"));
        var run = ClassFiles.findMethod(subject, "run", "()V");
        boolean foundMigratedCall = false;
        boolean foundLongBoxing = false;
        for (var instruction : run.instructions) {
            if (instruction instanceof MethodInsnNode call && call.name.equals("value")) {
                assertEquals("(JJ)J", call.desc);
                foundMigratedCall = true;
            }
            if (instruction instanceof MethodInsnNode call && call.name.equals("valueOf")) {
                assertEquals("java/lang/Long", call.owner);
                assertEquals("(J)Ljava/lang/Long;", call.desc);
                foundLongBoxing = true;
            }
            assertTrue(instruction.getOpcode() != Opcodes.L2I);
        }
        assertTrue(foundMigratedCall);
        assertTrue(foundLongBoxing);
    }

    @Test
    void rejectsUnsupportedConsumerAfterLocalPropagation() {
        var fixture = BytecodeFixtures.fixture("""
                public static int value() { return 7; }
                public static String formatted() {
                    int result = value();
                    return Integer.toString(result);
                }
                """, """
                @TypedOverwrite(method = "value()I")
                public static long value() { return 7L; }
                """);

        var failure = assertThrows(TypedOverwriteException.class, fixture::transform);

        assertTrue(failure.diagnostics().stream().anyMatch(
                diagnostic -> diagnostic.code().equals("UNSUPPORTED_RETURN_CONSUMER")));
    }

    @Test
    void widensImplementationReturnAndCastsAtDirectCallSites() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                public static int value() { return 7; }
                public static int run() { return value() + 1; }
                """, """
                @TypedOverwrite(method = "value()I")
                public static long value() { return 7L; }
                """);

        var output = fixture.transform();

        BytecodeFixtures.verify(output);
        var loader = BytecodeFixtures.loader(output);
        assertEquals(8, loader.loadClass("sample.Subject").getMethod("run").invoke(null));
        var subject = ClassFiles.read(output.get("sample/Subject"));
        assertTrue(ClassFiles.findMethod(subject, "value", "()I") == null);
        assertTrue(ClassFiles.findMethod(subject, "value", "()J") != null);
        var run = ClassFiles.findMethod(subject, "run", "()I");
        var instructions = run.instructions.toArray();
        int callIndex = -1;
        for (int index = 0; index < instructions.length; index++) {
            if (instructions[index] instanceof MethodInsnNode call && call.name.equals("value")) {
                assertEquals("()J", call.desc);
                callIndex = index;
            }
        }
        assertTrue(callIndex >= 0);
        assertInstanceOf(InsnNode.class, instructions[callIndex + 1]);
        assertEquals(Opcodes.L2I, instructions[callIndex + 1].getOpcode());
    }

    @Test
    void widensOldLongReturnFromNewIntImplementation() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                public static long value() { return 7L; }
                public static long run() { return value() + 1L; }
                """, """
                @TypedOverwrite(method = "value()J")
                public static int value() { return 7; }
                """);

        var output = fixture.transform();

        BytecodeFixtures.verify(output);
        var loader = BytecodeFixtures.loader(output);
        assertEquals(8L, loader.loadClass("sample.Subject").getMethod("run").invoke(null));
        var run = ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")), "run", "()J");
        var instructions = run.instructions.toArray();
        for (int index = 0; index < instructions.length; index++) {
            if (instructions[index] instanceof MethodInsnNode call && call.name.equals("value")) {
                assertEquals("()I", call.desc);
                assertEquals(Opcodes.I2L, instructions[index + 1].getOpcode());
                return;
            }
        }
        throw new AssertionError("Migrated invocation was not found");
    }

    @Test
    void adaptsReturnWhenReferenceParameterMigrationUsesItsOwnCallPlan() throws Exception {
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.Subject", """
                        package sample;
                        public final class Subject {
                            public static int value(long packed) { return (int) packed; }
                            public static int run() { return value(new Pos(7).asLong()); }
                        }
                        """,
                "sample.Pos", "package sample; public record Pos(long value) { public long asLong() { return value; } }",
                "sample.SubjectMixin", """
                        package sample;
                        @org.spongepowered.asm.mixin.Mixin(value = Subject.class, remap = false)
                        public class SubjectMixin {
                            @love.crysh.mixinta.anno.TypedOverwrite(method = "value(J)I", parameters = {
                                @love.crysh.mixinta.anno.ParameterMigration(parameter = 0, rules = SubjectMixin.class)
                            })
                            public static long value(Pos position) { return position.value(); }

                            @love.crysh.mixinta.anno.TypeRule(
                                value = love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                                method = "sample.Pos.asLong()J")
                            public static Pos keep(Pos value) { return value; }

                            @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.READ)
                            public static Pos read(Pos value) { return java.util.Objects.requireNonNull(value); }

                            @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.ENCODE)
                            public static long encode(Pos value) { return value.value(); }
                        }
                        """)));

        var output = fixture.transform();

        BytecodeFixtures.verify(output);
        var loader = BytecodeFixtures.loader(output);
        assertEquals(7, loader.loadClass("sample.Subject").getMethod("run").invoke(null));
        var subject = ClassFiles.read(output.get("sample/Subject"));
        assertTrue(ClassFiles.findMethod(subject, "value", "(Lsample/Pos;)J") != null);
        var run = ClassFiles.findMethod(subject, "run", "()I");
        var instructions = run.instructions.toArray();
        for (int index = 0; index < instructions.length; index++) {
            if (instructions[index] instanceof MethodInsnNode call && call.name.equals("value")) {
                assertEquals("(Lsample/Pos;)J", call.desc);
                assertEquals(Opcodes.L2I, instructions[index + 1].getOpcode());
                return;
            }
        }
        throw new AssertionError("Migrated invocation was not found");
    }

    @Test
    void adaptsInheritedStaticCallUsingTheResolvedDeclaringClass() throws Exception {
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.Parent", "package sample; public class Parent { public static int value() { return 4; } }",
                "sample.Child", """
                        package sample;
                        public final class Child extends Parent {
                            public static int run() { return Child.value() + 1; }
                        }
                        """,
                "sample.ParentMixin", """
                        package sample;
                        @org.spongepowered.asm.mixin.Mixin(value = Parent.class, remap = false)
                        public class ParentMixin {
                            @love.crysh.mixinta.anno.TypedOverwrite(method = "value()I")
                            public static long value() { return 4L; }
                        }
                        """)));
        var output = fixture.transform();

        BytecodeFixtures.verify(output);
        assertEquals(5, BytecodeFixtures.loader(output).loadClass("sample.Child").getMethod("run").invoke(null));
        var run = ClassFiles.findMethod(ClassFiles.read(output.get("sample/Child")), "run", "()I");
        for (var instruction : run.instructions) {
            if (instruction instanceof MethodInsnNode call && call.name.equals("value")) {
                assertEquals("sample/Parent", call.owner);
                assertEquals("()J", call.desc);
                assertEquals(Opcodes.L2I, instruction.getNext().getOpcode());
                return;
            }
        }
        throw new AssertionError("Migrated inherited invocation was not found");
    }

    @Test
    void rejectsNonNumericReturnMigration() {
        assertUnsupportedReturn("public static int value() { return 7; }",
                "@TypedOverwrite(method = \"value()I\") public static Integer value() { return 7; }");
        assertUnsupportedReturn("public static int value() { return 7; }",
                "@TypedOverwrite(method = \"value()I\") public static boolean value() { return true; }");
        assertUnsupportedReturn("public static int value() { return 7; }",
                "@TypedOverwrite(method = \"value()I\") public static void value() { }");
        assertUnsupportedReturn("public static void value() { }",
                "@TypedOverwrite(method = \"value()V\") public static int value() { return 7; }");
    }

    @Test
    void rejectsMethodHandleReferencesToMigratedReturn() {
        var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(Map.of(
                "sample.Subject", """
                        package sample;
                        public final class Subject {
                            public static int value() { return 7; }
                            public static java.util.function.IntSupplier supplier() { return Subject::value; }
                        }
                        """,
                "sample.SubjectMixin", """
                        package sample;
                        @org.spongepowered.asm.mixin.Mixin(value = Subject.class, remap = false)
                        public class SubjectMixin {
                            @love.crysh.mixinta.anno.TypedOverwrite(method = "value()I")
                            public static long value() { return 7L; }
                        }
                        """)));
        var prepared = fixture.prepare();

        var failure = assertThrows(TypedOverwriteException.class,
                () -> prepared.analyze(BytecodeFixtures.mergeForCoreTest(fixture, prepared)));

        assertTrue(failure.diagnostics().stream().anyMatch(
                diagnostic -> diagnostic.code().equals("METHOD_HANDLE_NOT_IMPLEMENTED")));
    }

    private static void assertUnsupportedReturn(String original, String implementation) {
        var fixture = BytecodeFixtures.fixture(original, implementation);

        var failure = assertThrows(TypedOverwriteException.class, fixture::prepare);

        assertTrue(failure.diagnostics().stream().anyMatch(
                diagnostic -> diagnostic.code().equals("RETURN_TYPE_NOT_IMPLEMENTED")));
    }
}
