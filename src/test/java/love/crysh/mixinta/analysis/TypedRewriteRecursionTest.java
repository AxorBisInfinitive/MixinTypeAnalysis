package love.crysh.mixinta.analysis;

import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.diagnostic.TypedOverwriteException;
import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.testsupport.BytecodeFixtures;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.MethodInsnNode;

import java.util.Arrays;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TypedRewriteRecursionTest {
    private static final String ROOT = """
            @love.crysh.mixinta.anno.TypedRewriteParameter(method="display(II)Ljava/lang/Object;", remap=false, recursion=true)
            public static Object display(double value, int count) { return null; }
            """;

    private static final String BODY = """
            public static Object display(int value, int count) {
                int result = accumulate(value, count);
                return Integer.valueOf(result);
            }
            private static int accumulate(int value, int count) {
                int result = value / 2;
                for (int index = 0; index < count; index++) {
                    if ((index & 1) == 0) result = result + 1;
                    else result = result + 2;
                }
                return result;
            }
            """;

    @Test
    void discoversTheMainHelperAndPublishesItsReturnAndAllCallSites() throws Exception {
        var fixture = BytecodeFixtures.fixture(BODY + """
                public static Object ordinary() { return Integer.valueOf(accumulate(3, 0)); }
                """, ROOT);
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        byte[] unchanged = input.get("sample/Subject").clone();
        var plan = prepared.analyze(input);
        var output = plan.apply();

        BytecodeFixtures.verify(output);
        assertEquals(4.5d, invoke(output, "display", new Class<?>[]{double.class, int.class}, 1d, 3));
        assertEquals(1.5d, invoke(output, "ordinary", new Class<?>[0]));
        var subject = ClassFiles.read(output.get("sample/Subject"));
        var helper = ClassFiles.findMethod(subject, "accumulate", "(DI)D");
        assertNotNull(helper);
        assertNull(ClassFiles.findMethod(subject, "accumulate", "(II)I"));
        assertTrue(Arrays.stream(helper.instructions.toArray()).anyMatch(instruction -> instruction.getOpcode() == Opcodes.DDIV));
        assertTrue(plan.retiredMethods().contains(new MethodKey("sample/Subject", "accumulate", "(II)I")));
        assertArrayEquals(unchanged, input.get("sample/Subject"));
        assertArrayEquals(output.get("sample/Subject"), plan.apply().get("sample/Subject"));
        assertArrayEquals(output.get("sample/Subject"), prepared.analyze(input).apply().get("sample/Subject"));
    }

    @Test
    void retainsTheFixedCallBoundaryWhenRecursionIsDisabled() throws Exception {
        var output = BytecodeFixtures.fixture(BODY, ROOT.replace(
                ", recursion=true", "")).transform();
        BytecodeFixtures.verify(output);
        assertEquals(1, invoke(output, "display", new Class<?>[]{double.class, int.class}, 3d, 0));
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")), "accumulate", "(II)I"));
    }

    @Test
    void propagatesAcrossMultipleHelpersAndBackIntoTheirCallers() throws Exception {
        var output = BytecodeFixtures.fixture("""
                public static int run(int value) { return first(value); }
                private static int first(int value) { return second(value) + 1; }
                private static int second(int value) { return third(value) * 2; }
                private static int third(int value) { return value / 2; }
                """, numericRoot("run", "(I)I", "double", "double value")).transform();
        BytecodeFixtures.verify(output);
        assertEquals(4.5d, invoke(output, "run", new Class<?>[]{double.class}, 3.5d));
        for (String name : new String[]{"first", "second", "third"}) {
            assertNotNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")), name, "(D)D"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"byte", "short", "char", "float"})
    void preservesExactParameterAndReturnTypesAcrossAnIdentityHelper(String type) throws Exception {
        var output = BytecodeFixtures.fixture("""
                public static int run(int value) { return inner(value); }
                private static int inner(int value) { return value; }
                """, numericRoot("run", "(I)I", type, type + " value")).transform();
        BytecodeFixtures.verify(output);
        Class<?> primitive = switch (type) {
            case "byte" -> byte.class;
            case "short" -> short.class;
            case "char" -> char.class;
            default -> float.class;
        };
        Object argument = switch (type) {
            case "byte" -> Byte.valueOf((byte) 7);
            case "short" -> Short.valueOf((short) 7);
            case "char" -> Character.valueOf((char) 7);
            default -> Float.valueOf(7f);
        };
        assertEquals(argument, invoke(output, "run", new Class<?>[]{primitive}, argument));
        var helper = Arrays.stream(BytecodeFixtures.loader(output).loadClass("sample.Subject").getDeclaredMethods())
                .filter(method -> method.getName().equals("inner")).findFirst().orElseThrow();
        assertEquals(primitive, helper.getParameterTypes()[0]);
        assertEquals(primitive, helper.getReturnType());
    }

    @Test
    void infersANarrowerReturnAndKeepsExplicitNumericConversions() throws Exception {
        var output = BytecodeFixtures.fixture("""
                public static long run(long value) { return inner(value); }
                private static long inner(long value) { return value / 2; }
                """, numericRoot("run", "(J)J", "int", "int value")).transform();
        BytecodeFixtures.verify(output);
        assertEquals(3, invoke(output, "run", new Class<?>[]{int.class}, 7));
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")), "inner", "(I)J"));

        var converted = BytecodeFixtures.fixture("""
                public static long run(int value) { return inner(value); }
                private static long inner(int value) { return (long) value / 2; }
                """, numericRoot("run", "(I)J", "long", "double value")).transform();
        BytecodeFixtures.verify(converted);
        assertEquals(3L, invoke(converted, "run", new Class<?>[]{double.class}, 7.75d));
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(converted.get("sample/Subject")), "inner", "(D)J"));
    }

    @Test
    void keepsUnrelatedParametersAndCallsAtTheirOriginalTypes() throws Exception {
        var output = BytecodeFixtures.fixture("""
                public static Object display(int value, int count) { return Integer.valueOf(inner(value, count)); }
                private static int inner(int value, int count) { return value / 2 + other(count); }
                private static int other(int count) { return count / 2; }
                """, ROOT).transform();
        BytecodeFixtures.verify(output);
        assertEquals(2.5d, invoke(output, "display", new Class<?>[]{double.class, int.class}, 3d, 3));
        var node = ClassFiles.read(output.get("sample/Subject"));
        assertNotNull(ClassFiles.findMethod(node, "inner", "(DI)D"));
        assertNotNull(ClassFiles.findMethod(node, "other", "(I)I"));
    }

    @Test
    void supportsSelfRecursiveAndMutuallyRecursiveHelpers() throws Exception {
        for (boolean mutual : new boolean[]{false, true}) {
            String body = """
                    public static Object display(int value, int count) { return Integer.valueOf(first(value, count)); }
                    private static int first(int value, int count) {
                        if (count == 0) return value / 2;
                        return %s(value, count - 1) + 1;
                    }
                    """.formatted(mutual ? "second" : "first");
            if (mutual) body += """
                    private static int second(int value, int count) { return first(value, count); }
                    """;
            var output = BytecodeFixtures.fixture(body, ROOT).transform();
            BytecodeFixtures.verify(output);
            assertEquals(4.5d, invoke(output, "display", new Class<?>[]{double.class, int.class}, 3d, 3));
            assertNotNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")), "first", "(DI)D"));
        }
    }

    @Test
    void supportsAnExplicitSelfRecursiveRoot() throws Exception {
        var output = BytecodeFixtures.fixture("""
                public static int run(int value, int count) {
                    if (count == 0) return value / 2;
                    return run(value, count - 1) + 1;
                }
                """, numericRoot("run", "(II)I", "double", "double value, int count")).transform();
        BytecodeFixtures.verify(output);
        assertEquals(4.5d, invoke(output, "run", new Class<?>[]{double.class, int.class}, 3d, 3));
    }

    @Test
    void infersANarrowedRecursiveReturnFromItsBaseCase() throws Exception {
        var output = BytecodeFixtures.fixture("""
                public static long run(long value, int count) { return inner(value, count); }
                private static long inner(long value, int count) {
                    if (count == 0) return value;
                    return inner(value, count - 1);
                }
                """, numericRoot("run", "(JI)J", "int", "int value, int count")).transform();
        BytecodeFixtures.verify(output);
        assertEquals(7, invoke(output, "run", new Class<?>[]{int.class, int.class}, 7, 3));
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")), "inner", "(II)I"));
    }

    @Test
    void reportsARecursiveReturnWithNoResolvedSource() {
        var fixture = BytecodeFixtures.fixture("""
                public static long run(long value) { return inner(value); }
                private static long inner(long value) { return inner(value); }
                """, numericRoot("run", "(J)J", "int", "int value"));
        var failure = assertThrows(TypedOverwriteException.class, fixture::transform);
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("RECURSIVE_RETURN_UNRESOLVED")));
    }

    @Test
    void propagatesAnIncrementedParameterAndEveryReturnBranch() throws Exception {
        var output = BytecodeFixtures.fixture("""
                public static Object display(int value, int count) { return Integer.valueOf(inner(value, count)); }
                private static int inner(int value, int count) {
                    if (count == 0) return 7;
                    for (int index = 0; index < count; index++) value++;
                    return value;
                }
                """, ROOT).transform();
        BytecodeFixtures.verify(output);
        assertEquals(6.5d, invoke(output, "display", new Class<?>[]{double.class, int.class}, 3.5d, 3));
        assertEquals(7d, invoke(output, "display", new Class<?>[]{double.class, int.class}, 3.5d, 0));

        var linear = BytecodeFixtures.fixture("""
                public static int run(int value) { return inner(value); }
                private static int inner(int value) { value++; return value; }
                """, numericRoot("run", "(I)I", "double", "double value")).transform();
        BytecodeFixtures.verify(linear);
        assertEquals(4.5d, invoke(linear, "run", new Class<?>[]{double.class}, 3.5d));
    }

    @Test
    void rewritesTwoInputsAndPreservesTheInstanceReceiver() throws Exception {
        var output = BytecodeFixtures.fixture("""
                private final int extra = 1;
                public int run(int first, int second) { return inner(first, second); }
                private int inner(int first, int second) { return first / second + extra; }
                """, """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(II)I", remap=false, recursion=true)
                public double run(double first, double second) { return 0d; }
                """).transform();
        BytecodeFixtures.verify(output);
        var subject = BytecodeFixtures.loader(output).loadClass("sample.Subject");
        assertEquals(4.5d, subject.getMethod("run", double.class, double.class)
                .invoke(subject.getConstructor().newInstance(), 7d, 2d));
    }

    @Test
    void preservesUnchangedGenericParametersWhileUpdatingNumericPositions() throws Exception {
        var output = BytecodeFixtures.fixture("""
                public static int run(int value) { return inner(value, java.util.List.of("name")); }
                private static <T> int inner(int value, java.util.List<T> names) { return value / 2; }
                """, numericRoot("run", "(I)I", "double", "double value")).transform();
        BytecodeFixtures.verify(output);
        assertEquals(1.75d, invoke(output, "run", new Class<?>[]{double.class}, 3.5d));
        var inner = ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")), "inner", "(DLjava/util/List;)D");
        assertEquals("<T:Ljava/lang/Object;>(DLjava/util/List<TT;>;)D", inner.signature);
    }

    @Test
    void rejectsHandlesToTheSyntheticRetiredMethod() {
        var fixture = BytecodeFixtures.fixture("""
                public static int run(int value) { return inner(value); }
                public static java.util.function.IntUnaryOperator reference() { return Subject::inner; }
                private static int inner(int value) { return value / 2; }
                """, numericRoot("run", "(I)I", "double", "double value"));
        var failure = assertThrows(TypedOverwriteException.class, fixture::transform);
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("METHOD_HANDLE_NOT_IMPLEMENTED")));
    }

    @Test
    void supportsAReferenceRecursiveRoot() {
        var fixture = BytecodeFixtures.fixture("""
                private static long run(long value) { return value; }
                """, """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(J)J", remap=false, recursion=true)
                private static Pos run(Pos value) { return null; }
                """, Map.of("sample.Pos", "package sample; public record Pos(long value) {}"));
        var output = fixture.transform();
        BytecodeFixtures.verify(output);
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")), "run", "(Lsample/Pos;)Lsample/Pos;"));
    }

    @Test
    void usesAnExplicitChildContractAndItsExpansionFlag() throws Exception {
        String body = """
                public static int run(int value) { return inner(value); }
                private static int inner(int value) { return leaf(value); }
                private static int leaf(int value) { return value / 2; }
                """;
        String root = numericRoot("run", "(I)I", "double", "double value");
        String child = """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="inner(I)I", remap=false)
                private static double inner(double value) { return 0d; }
                """;
        var stopped = BytecodeFixtures.fixture(body, root + child).transform();
        BytecodeFixtures.verify(stopped);
        assertEquals(1d, invoke(stopped, "run", new Class<?>[]{double.class}, 3d));
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(stopped.get("sample/Subject")), "leaf", "(I)I"));

        var expanded = BytecodeFixtures.fixture(body, root + child.replace("remap=false)", "remap=false, recursion=true)")).transform();
        BytecodeFixtures.verify(expanded);
        assertEquals(1.5d, invoke(expanded, "run", new Class<?>[]{double.class}, 3d));
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(expanded.get("sample/Subject")), "leaf", "(D)D"));
    }

    @Test
    void sharesOneSyntheticTargetAcrossTwoRoots() throws Exception {
        var output = BytecodeFixtures.fixture("""
                public static int run(int value) { return inner(value); }
                public static int other(int value) { return inner(value); }
                private static int inner(int value) { return value / 2; }
                """, numericRoot("run", "(I)I", "double", "double value")
                + numericRoot("other", "(I)I", "double", "double value")).transform();
        BytecodeFixtures.verify(output);
        assertEquals(1.5d, invoke(output, "run", new Class<?>[]{double.class}, 3d));
        assertEquals(2.5d, invoke(output, "other", new Class<?>[]{double.class}, 5d));
        assertEquals(1, ClassFiles.read(output.get("sample/Subject")).methods.stream()
                .filter(method -> method.name.equals("inner")).count());
    }

    @Test
    void reportsConflictingRootsWithoutMutatingTheInput() {
        var fixture = BytecodeFixtures.fixture("""
                public static int run(int value) { return inner(value); }
                public static int other(int value) { return inner(value); }
                private static int inner(int value) { return value / 2; }
                """, numericRoot("run", "(I)I", "double", "double value")
                + numericRoot("other", "(I)I", "float", "float value"));
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        byte[] unchanged = input.get("sample/Subject").clone();
        var failure = assertThrows(TypedOverwriteException.class, () -> prepared.analyze(input));
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("RECURSIVE_SIGNATURE_CONFLICT")));
        assertTrue(failure.toString().contains("run"));
        assertTrue(failure.toString().contains("other"));
        assertArrayEquals(unchanged, input.get("sample/Subject"));
    }

    @Test
    void reportsASyntheticSignatureCollision() {
        var fixture = BytecodeFixtures.fixture("""
                public static int run(int value) { return inner(value); }
                private static int inner(int value) { return value / 2; }
                private static double inner(double value) { return 99; }
                """, numericRoot("run", "(I)I", "double", "double value"));
        var failure = assertThrows(TypedOverwriteException.class, fixture::transform);
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("RECURSIVE_SIGNATURE_COLLISION")));
    }

    @Test
    void usesTheBodyAfterMixinInsteadOfTheOriginalBody() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                public static int run(int value) { return inner(value); }
                private static int inner(int value) { return value / 2; }
                """, numericRoot("run", "(I)I", "double", "double value"));
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var node = ClassFiles.read(input.get("sample/Subject"));
        var inner = ClassFiles.findMethod(node, "inner", "(I)I");
        for (var instruction : inner.instructions.toArray()) {
            if (instruction.getOpcode() == Opcodes.IDIV) inner.instructions.set(instruction, new org.objectweb.asm.tree.InsnNode(Opcodes.IMUL));
        }
        input.put(node.name, ClassFiles.write(node));
        var output = prepared.analyze(input).apply();
        BytecodeFixtures.verify(output);
        assertEquals(7d, invoke(output, "run", new Class<?>[]{double.class}, 3.5d));
    }

    @Test
    void keepsThirdPartyAndJdkCallsAtTheirDeclaredBoundaries() throws Exception {
        var output = BytecodeFixtures.fixture("""
                public static int run(int value) { return inner(value); }
                private static int inner(int value) { return Math.abs(value) + value / 2; }
                """, numericRoot("run", "(I)I", "double", "double value")).transform();
        BytecodeFixtures.verify(output);
        assertEquals(4.75d, invoke(output, "run", new Class<?>[]{double.class}, 3.5d));
        var inner = ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")), "inner", "(D)D");
        assertTrue(Arrays.stream(inner.instructions.toArray()).anyMatch(instruction -> instruction instanceof MethodInsnNode call
                && call.owner.equals("java/lang/Math") && call.desc.equals("(I)I")));
    }

    @Test
    void rejectsAnUnfixedDispatchAndAnUnavailableNativeBody() {
        for (String helper : new String[]{"public int inner(int value) { return value / 2; }", "private native int inner(int value);"}) {
            var classes = BytecodeFixtures.compile(Map.of(
                    "sample.Subject", "package sample; public class Subject { public int run(int value) { return inner(value); } " + helper + " }",
                    "sample.SubjectMixin", """
                            package sample;
                            @org.spongepowered.asm.mixin.Mixin(value=Subject.class, remap=false)
                            public class SubjectMixin {
                                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(I)I", remap=false, recursion=true)
                                public final double run(double value) { return 0d; }
                            }
                            """));
            // 根方法本身也必须满足现有派发前提。
            var fixture = BytecodeFixtures.split(classes);
            var original = ClassFiles.read(fixture.originals().get("sample/Subject"));
            ClassFiles.findMethod(original, "run", "(I)I").access |= Opcodes.ACC_FINAL;
            fixture.originals().put(original.name, ClassFiles.write(original));
            var failure = assertThrows(TypedOverwriteException.class, fixture::transform);
            assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("RECURSIVE_DISPATCH_UNRESOLVED")));
        }
    }

    @Test
    void rejectsConflictingExplicitChildContracts() {
        var fixture = BytecodeFixtures.fixture("""
                public static int run(int value) { return inner(value); }
                private static int inner(int value) { return value / 2; }
                """, numericRoot("run", "(I)I", "double", "double value") + """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="inner(I)I", remap=false)
                private static float inner(float value) { return 0f; }
                """);
        var failure = assertThrows(TypedOverwriteException.class, fixture::transform);
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic -> diagnostic.code().equals("RECURSIVE_SIGNATURE_CONFLICT")));
    }

    @Test
    void preservesAnExplicitTypedOverwriteAtTheRecursiveBoundary() throws Exception {
        var output = BytecodeFixtures.fixture("""
                public static int run(int value) { return inner(value); }
                private static int inner(int value) { return 99; }
                """, numericRoot("run", "(I)I", "double", "double value") + """
                @TypedOverwrite(method="inner(I)I")
                private static double inner(double value) { return value / 2; }
                """).transform();
        BytecodeFixtures.verify(output);
        assertEquals(1.75d, invoke(output, "run", new Class<?>[]{double.class}, 3.5d));
    }

    @Test
    void preservesAnEqualDescriptorTypedOverwriteAtTheRecursiveBoundary() throws Exception {
        var output = BytecodeFixtures.fixture("""
                public static int run(int value) { return inner(value); }
                private static int inner(int value) { return value / 2; }
                """, numericRoot("run", "(I)I", "double", "double value") + """
                @TypedOverwrite(method="inner(I)I")
                private static int inner(int value) { return value * 3; }
                """).transform();
        BytecodeFixtures.verify(output);
        assertEquals(9d, invoke(output, "run", new Class<?>[]{double.class}, 3.5d));
        assertNotNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")), "inner", "(I)I"));
        assertNull(ClassFiles.findMethod(ClassFiles.read(output.get("sample/Subject")), "inner", "(D)D"));
    }

    private static String numericRoot(String name, String descriptor, String result, String parameters) {
        return """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="%s%s", remap=false, recursion=true)
                public static %s %s(%s) { return 0; }
                """.formatted(name, descriptor, result, name, parameters);
    }

    private static Object invoke(Map<String, byte[]> output, String name, Class<?>[] types, Object... arguments) throws Exception {
        return BytecodeFixtures.loader(output).loadClass("sample.Subject").getMethod(name, types).invoke(null, arguments);
    }
}
