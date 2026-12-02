package love.crysh.mixinta.analysis;

import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.diagnostic.TypedOverwriteException;
import love.crysh.mixinta.testsupport.BytecodeFixtures;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TypedReturnMigrationTest {
    @ParameterizedTest
    @ValueSource(strings = {"mixed-write", "narrow-read"})
    void rejectsIncompatibleContainerWritesAndReads(String scenario) {
        String body = scenario.equals("mixed-write") ? """
                java.util.List<Integer> values = new java.util.ArrayList<>();
                values.add(value());
                values.add(2);
                return (Integer) values.get(0);
                """ : """
                java.util.List<Integer> values = new java.util.ArrayList<>();
                values.add(value());
                int result = values.get(0);
                return Integer.valueOf(result);
                """;
        var fixture = BytecodeFixtures.fixture("""
                public static int value() { return 7; }
                public static Object run() {
                %s
                }
                """.formatted(body), """
                @TypedOverwrite(method = "value()I")
                public static long value() { return 4294967294L; }
                """);

        var failure = assertThrows(TypedOverwriteException.class, fixture::transform);

        String expected = scenario.equals("mixed-write")
                ? "PRIMITIVE_RETURN_CONTAINER_WRITE_CONFLICT" : "PRIMITIVE_RETURN_CONTAINER_READ_UNSUPPORTED";
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals(expected)));
    }

    @Test
    void rejectsPrimitiveContainerPropagationWhenWholeProgramContainerFlowFails() {
        var fixture = BytecodeFixtures.fixture("""
                public static int value() { return 7; }
                public static Object run() {
                    java.util.List<Integer> values = new java.util.ArrayList<>();
                    values.add(value());
                    return (Integer) values.get(0);
                }
                """, """
                @TypedOverwrite(method = "value()I")
                public static long value() { return 4294967294L; }
                """);
        ClassWriter malformed = new ClassWriter(0);
        malformed.visit(Opcodes.V25, Opcodes.ACC_PUBLIC, "sample/Unrelated", null, "java/lang/Object", null);
        var method = malformed.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "broken", "()V", null, null);
        method.visitCode();
        method.visitInsn(Opcodes.POP);
        method.visitInsn(Opcodes.RETURN);
        method.visitMaxs(1, 0);
        method.visitEnd();
        malformed.visitEnd();
        fixture.originals().put("sample/Unrelated", malformed.toByteArray());

        var failure = assertThrows(TypedOverwriteException.class, fixture::transform);

        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic ->
                diagnostic.code().equals("UNRESOLVED_PRIMITIVE_RETURN_CONTAINER")
                        && diagnostic.message().contains("method dataflow failed")));
    }

    @Test
    void updatesPrivateHelperContainerSignaturesAndReads() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                public static int value() { return 7; }
                private static Object consume(java.util.List<Integer> values) {
                    return (Integer) values.get(0);
                }
                public static Object run() {
                    java.util.List<Integer> values = new java.util.ArrayList<>();
                    values.add(value());
                    return consume(values);
                }
                """, """
                @TypedOverwrite(method = "value()I")
                public static long value() { return 4294967294L; }
                """);

        var output = fixture.transform();

        BytecodeFixtures.verify(output);
        Object result = BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("run").invoke(null);
        assertInstanceOf(Long.class, result);
        assertEquals(4294967294L, result);
        var subject = ClassFiles.read(output.get("sample/Subject"));
        var consume = ClassFiles.findMethod(subject, "consume", "(Ljava/util/List;)Ljava/lang/Object;");
        assertEquals("(Ljava/util/List<Ljava/lang/Long;>;)Ljava/lang/Object;", consume.signature);
    }

    @ParameterizedTest
    @ValueSource(strings = {"array-deque", "linked-list", "map-values", "map-values-iterator", "map-keys",
            "map-entry-key", "map-entry-value", "list-unbox", "number-supertype"})
    void propagatesWidenedReturnsAcrossContainerChannels(String scenario) throws Exception {
        String body = switch (scenario) {
            case "array-deque" -> """
                    java.util.Queue<Integer> values = new java.util.ArrayDeque<>();
                    values.add(value());
                    return (Integer) values.peek();
                    """;
            case "linked-list" -> """
                    java.util.Deque<Integer> values = new java.util.LinkedList<>();
                    values.addFirst(value());
                    return (Integer) values.removeLast();
                    """;
            case "map-values" -> """
                    java.util.Map<String, Integer> values = new java.util.HashMap<>();
                    values.put("key", value());
                    return (Integer) values.get("key");
                    """;
            case "map-values-iterator" -> """
                    java.util.Map<String, Integer> values = new java.util.HashMap<>();
                    values.put("key", value());
                    return (Integer) values.values().iterator().next();
                    """;
            case "map-keys" -> """
                    java.util.Map<Integer, String> values = new java.util.HashMap<>();
                    values.put(value(), "value");
                    java.util.Set<Integer> keys = values.keySet();
                    return (Integer) keys.iterator().next();
                    """;
            case "map-entry-key" -> """
                    java.util.Map<Integer, String> values = new java.util.HashMap<>();
                    values.put(value(), "value");
                    java.util.Map.Entry<Integer, String> entry = values.entrySet().iterator().next();
                    return (Integer) entry.getKey();
                    """;
            case "map-entry-value" -> """
                    java.util.Map<String, Integer> values = new java.util.HashMap<>();
                    values.put("key", value());
                    java.util.Map.Entry<String, Integer> entry = values.entrySet().iterator().next();
                    return (Integer) entry.getValue();
                    """;
            case "list-unbox" -> """
                    java.util.List<Integer> values = new java.util.ArrayList<>();
                    values.add(value());
                    long result = values.get(0);
                    return Long.valueOf(result);
                    """;
            case "number-supertype" -> """
                    java.util.List<Number> values = new java.util.ArrayList<>();
                    values.add(value());
                    values.add(2);
                    return values.get(0);
                    """;
            default -> throw new IllegalArgumentException(scenario);
        };
        var fixture = BytecodeFixtures.fixture("""
                public static int value() { return 7; }
                public static Object run() {
                %s
                }
                """.formatted(body), """
                @TypedOverwrite(method = "value()I")
                public static long value() { return 4294967294L; }
                """);

        var output = fixture.transform();

        BytecodeFixtures.verify(output);
        Object result = BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("run").invoke(null);
        assertInstanceOf(Long.class, result);
        assertEquals(4294967294L, result);
        var subject = ClassFiles.read(output.get("sample/Subject"));
        var run = ClassFiles.findMethod(subject, "run", "()Ljava/lang/Object;");
        String expectedSignature = switch (scenario) {
            case "array-deque" -> "Ljava/util/Queue<Ljava/lang/Long;>;";
            case "linked-list" -> "Ljava/util/Deque<Ljava/lang/Long;>;";
            case "map-values", "map-values-iterator", "map-entry-value" -> "Ljava/util/Map<Ljava/lang/String;Ljava/lang/Long;>;";
            case "map-keys", "map-entry-key" -> "Ljava/util/Map<Ljava/lang/Long;Ljava/lang/String;>;";
            case "list-unbox" -> "Ljava/util/List<Ljava/lang/Long;>;";
            case "number-supertype" -> "Ljava/util/List<Ljava/lang/Number;>;";
            default -> throw new IllegalArgumentException(scenario);
        };
        assertEquals(expectedSignature, run.localVariables.stream().filter(local -> local.name.equals("values"))
                .findFirst().orElseThrow().signature);
        if (scenario.equals("map-keys")) {
            assertEquals("Ljava/util/Set<Ljava/lang/Long;>;", run.localVariables.stream()
                    .filter(local -> local.name.equals("keys")).findFirst().orElseThrow().signature);
        }
        if (scenario.equals("map-entry-key")) {
            assertEquals("Ljava/util/Map$Entry<Ljava/lang/Long;Ljava/lang/String;>;", run.localVariables.stream()
                    .filter(local -> local.name.equals("entry")).findFirst().orElseThrow().signature);
        }
        if (!scenario.equals("number-supertype")) {
            assertTrue(java.util.Arrays.stream(run.instructions.toArray()).anyMatch(instruction ->
                    instruction instanceof org.objectweb.asm.tree.TypeInsnNode cast
                            && cast.getOpcode() == Opcodes.CHECKCAST && cast.desc.equals("java/lang/Long")));
        }
        if (scenario.equals("list-unbox")) {
            assertTrue(java.util.Arrays.stream(run.instructions.toArray()).noneMatch(instruction -> instruction.getOpcode() == Opcodes.I2L));
            assertTrue(java.util.Arrays.stream(run.instructions.toArray()).anyMatch(instruction ->
                    instruction instanceof MethodInsnNode call && call.owner.equals("java/lang/Long")
                            && call.name.equals("longValue") && call.desc.equals("()J")));
        }
    }

    @Test
    void propagatesWidenedReturnThroughContainerStorageAndRead() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                public static int value() { return 2147483647; }
                public static Object run() {
                    java.util.List<Integer> values = new java.util.ArrayList<>();
                    values.add(value());
                    return (Integer) values.get(0);
                }
                """, """
                @TypedOverwrite(method = "value()I")
                public static long value() { return 4294967294L; }
                """);

        var output = fixture.transform();

        BytecodeFixtures.verify(output);
        Object result = BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("run").invoke(null);
        assertInstanceOf(Long.class, result);
        assertEquals(4294967294L, result);
        var subject = ClassFiles.read(output.get("sample/Subject"));
        var run = ClassFiles.findMethod(subject, "run", "()Ljava/lang/Object;");
        var values = run.localVariables.stream().filter(local -> local.name.equals("values")).findFirst().orElseThrow();
        assertEquals("Ljava/util/List<Ljava/lang/Long;>;", values.signature);
        boolean foundLongCast = false;
        for (var instruction : run.instructions) {
            if (instruction instanceof org.objectweb.asm.tree.TypeInsnNode cast && cast.getOpcode() == Opcodes.CHECKCAST) {
                assertEquals("java/lang/Long", cast.desc);
                foundLongCast = true;
            }
        }
        assertTrue(foundLongCast);
    }

    @Test
    void migratesCharacterContainerElementsWithPrimitiveReturn() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                public static char value() { return 'A'; }
                public static Object run() {
                    java.util.List<Character> values = new java.util.ArrayList<>();
                    values.add(value());
                    return (Character) values.get(0);
                }
                """, """
                @TypedOverwrite(method = "value()C")
                public static long value() { return 4294967294L; }
                """);

        var output = fixture.transform();

        BytecodeFixtures.verify(output);
        Object result = BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod("run").invoke(null);
        assertInstanceOf(Long.class, result);
        assertEquals(4294967294L, result);
        var subject = ClassFiles.read(output.get("sample/Subject"));
        var run = ClassFiles.findMethod(subject, "run", "()Ljava/lang/Object;");
        assertEquals("Ljava/util/List<Ljava/lang/Long;>;", run.localVariables.stream()
                .filter(local -> local.name.equals("values")).findFirst().orElseThrow().signature);
    }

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
                            @love.crysh.mixinta.anno.TypedOverwrite(method = "value(J)I")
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
