package love.crysh.exp.fabric.testmod;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.stream.Collectors;
import javax.tools.ToolProvider;

import static org.junit.jupiter.api.Assertions.*;

/** 每个样本通过实际打包的 JiJ 模组在独立 JVM 中运行。 */
class TypedOverwriteIT {
    private static final Path PROJECT = Path.of(System.getProperty("project.directory")).toAbsolutePath();
    private static final String SUBJECT = "love.crysh.exp.Subject";
    private static final String MIXIN_PACKAGE = "fixture.mixin";
    private static final String TYPED = "@love.crysh.mixinta.anno.TypedOverwrite(method=\"div(II)I\")";
    private static final String REFERENCE_MIXIN = """
            @love.crysh.mixinta.anno.TypedOverwrite(method="lookup(J)I")
            public static int lookup(love.crysh.exp.BlockPos value){return (int)value.value();}
            @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE, method="love.crysh.exp.BlockPos.asLong()J")
            private static love.crysh.exp.BlockPos keep(love.crysh.exp.BlockPos value){return value;}
            @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ENCODE)
            private static long encode(love.crysh.exp.BlockPos value){return value.value();}
            @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.READ)
            private static love.crysh.exp.BlockPos read(love.crysh.exp.BlockPos value){return java.util.Objects.requireNonNull(value);}
            """;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void migratesUnrelatedReferencesAndChecksLateOldCalls(boolean late) throws Exception {
        String subject = """
                package love.crysh.exp;
                public final class Subject {
                    public static String run() {
                        Inputs in = new Inputs();
                        return move(in.start(), in).x() + "/" + in.starts + "/" + in.deltas;
                    }
                    public static Block move(Block pos, Inputs in) { return pos.shift(in.delta()); }
                    public record Block(int x) { Block shift(BlockDelta d) { return new Block(x + d.blocks()); } }
                    public record BlockDelta(int blocks) {}
                    public record Section(int x) { Section shift(SectionDelta d) { return new Section(x + d.sections()); } }
                    public record SectionDelta(int sections) {}
                    public static final class Inputs {
                        int starts, deltas;
                        public Block start() { starts++; return new Block(32); }
                        public BlockDelta delta() { deltas++; return new BlockDelta(16); }
                        public Section startSection() { starts++; return new Section(2); }
                        public SectionDelta sectionDelta() { deltas++; return new SectionDelta(1); }
                    }
                }
                """;
        Map<String, byte[]> resources = Map.of();
        if (late) {
            Path output = compile("late-object-reference", Map.of(SUBJECT, subject, "love.crysh.exp.LateObjectCaller", """
                    package love.crysh.exp;
                    public class LateObjectCaller {
                        public static int run() {
                            Subject.Inputs in = new Subject.Inputs();
                            return Subject.move(in.start(), in).x();
                        }
                    }
                    """), List.of());
            resources = Map.of("late-object-reference.bin", Files.readAllBytes(output.resolve("love/crysh/exp/LateObjectCaller.class")));
        }
        String lateBusiness = !late ? "" : """
                byte[] bytes;
                try (var input = Main.class.getResourceAsStream("/late-object-reference.bin")) { bytes = input.readAllBytes(); }
                var lookup = java.lang.invoke.MethodHandles.lookup();
                ClassFormatError first;
                try { lookup.defineClass(bytes); throw new AssertionError("Late definition succeeded"); }
                catch (ClassFormatError failure) { first = failure; }
                var runtime = Class.forName("love.crysh.mixinta.runtime.TypedOverwriteRuntime");
                var field = runtime.getDeclaredField("failure");
                field.setAccessible(true);
                Object retained = field.get(null);
                try { lookup.defineClass(bytes); throw new AssertionError("Second late definition succeeded"); }
                catch (ClassFormatError failure) {
                    if (retained == null || retained != field.get(null)) throw new AssertionError("Failure was not retained", failure);
                }
                System.out.println("OBJECT_REFERENCE_FAILURE_RETAINED");
                throw first;
                """;
        Result result = launch(Map.of(SUBJECT, subject, "love.crysh.exp.Main", """
                package love.crysh.exp;
                public final class Main {
                    public static void main(String[] args) throws Exception {
                        System.out.println("BUSINESS_EXECUTED");
                        System.out.println("RESULT=" + Subject.run());
                        %s
                    }
                }
                """.formatted(lateBusiness)), Map.of("SubjectMixin", mixin("SubjectMixin", 1000, """
                @love.crysh.mixinta.anno.TypedRewriteParameter(
                        method="move(Llove/crysh/exp/Subject$Block;Llove/crysh/exp/Subject$Inputs;)Llove/crysh/exp/Subject$Block;",remap=false)
                public static love.crysh.exp.Subject.Section move(love.crysh.exp.Subject.Section pos, love.crysh.exp.Subject.Inputs in) { return null; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                        method="love.crysh.exp.Subject$Inputs.start()Llove/crysh/exp/Subject$Block;")
                private static love.crysh.exp.Subject.Section start(love.crysh.exp.Subject.Inputs in) { return in.startSection(); }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                        method="love.crysh.exp.Subject$Inputs.delta()Llove/crysh/exp/Subject$BlockDelta;")
                private static love.crysh.exp.Subject.SectionDelta delta(love.crysh.exp.Subject.Inputs in) { return in.sectionDelta(); }
                """)), List.of(), Map.of(), resources);
        result.contains("RESULT=3/1/1");
        if (late) {
            assertNotEquals(0, result.exitCode(), result.log());
            result.contains("LATE_OLD_DESCRIPTOR", "OBJECT_REFERENCE_FAILURE_RETAINED");
            assertFalse(result.log().contains("NoSuchMethodError"), result.log());
        } else result.success();
    }

    @Test
    void combinesReferenceAndEncodedContractsOnARetainedHelper() throws Exception {
        Result result = launch(Map.of(SUBJECT, """
                package love.crysh.exp;
                public final class Subject {
                    public record Block(int x) {}
                    public record Section(int x) {}
                    public record Delta(int sections) {}
                    public static final class Inputs {
                        public Block block() { return new Block(32); }
                        public Section section() { return new Section(2); }
                        public long packed() { return 16L; }
                        public Delta delta() { return new Delta(1); }
                    }
                    public static int run() {
                        Inputs inputs = new Inputs();
                        return move(inputs.block(), inputs.packed());
                    }
                    public static int move(Block pos, long delta) { return step(pos, delta); }
                    private static int step(Block pos, long delta) { return pos.x() + legacy(delta); }
                    private static int legacy(long delta) { return (int) delta; }
                }
                """, "love.crysh.exp.Main", """
                package love.crysh.exp;
                public final class Main {
                    public static void main(String[] args) throws Exception {
                        System.out.println("BUSINESS_EXECUTED");
                        System.out.println("RESULT=" + Subject.run());
                        var helper = Subject.class.getDeclaredMethod("step", Subject.Section.class, Subject.Delta.class);
                        try {
                            Subject.class.getDeclaredMethod("step", Subject.Block.class, long.class);
                            throw new AssertionError("Old helper survived");
                        } catch (NoSuchMethodException expected) {
                            System.out.println("JOINT_HELPER=" + helper.getParameterCount());
                        }
                    }
                }
                """), Map.of("SubjectMixin", mixin("SubjectMixin", 1000, """
                @love.crysh.mixinta.anno.TypedRewriteParameter(
                        method="move(Llove/crysh/exp/Subject$Block;J)I",remap=false,recursion=true)
                public static int move(love.crysh.exp.Subject.Section pos, love.crysh.exp.Subject.Delta delta) { return -1; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                        method="love.crysh.exp.Subject$Inputs.block()Llove/crysh/exp/Subject$Block;")
                private static love.crysh.exp.Subject.Section section(love.crysh.exp.Subject.Inputs in) { return in.section(); }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                        method="love.crysh.exp.Subject$Inputs.packed()J")
                private static love.crysh.exp.Subject.Delta delta(love.crysh.exp.Subject.Inputs in) { return in.delta(); }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ALGORITHM,
                        method="love.crysh.exp.Subject.legacy(J)I")
                private static int legacy(love.crysh.exp.Subject.Delta delta) { return delta.sections(); }
                """)), List.of());
        result.success();
        result.contains("RESULT=3", "JOINT_HELPER=2");
    }

    @Test
    void rewritesReferenceParametersAndReturnToGeneratedMixinType() throws Exception {
        Result result = launch(Map.of(SUBJECT, """
                package love.crysh.exp;
                public final class Subject {
                    public record Block(long x) {
                        public Block fit() { return new Block((int) x); }
                        public Block advance(int delta) { return new Block(x + delta).fit(); }
                    }
                    public static long run() {
                        return move(new Block(4_000_000_000L).fit()).x();
                    }
                    private static Block move(Block position) { return position.advance(2); }
                }
                """, "love.crysh.exp.Main", """
                package love.crysh.exp;
                public final class Main {
                    public static void main(String[] args) throws Exception {
                        System.out.println("BUSINESS_EXECUTED");
                        System.out.println("RESULT=" + Subject.run());
                        var move = java.util.Arrays.stream(Subject.class.getDeclaredMethods())
                                .filter(method -> method.getName().equals("move")).findFirst().orElseThrow();
                        Class<?> type = move.getReturnType();
                        if (!type.getName().startsWith("love.crysh.exp.Subject$Wide$")
                                || move.getParameterTypes()[0] != type || type.getSuperclass() != Object.class) {
                            throw new AssertionError(move);
                        }
                        System.out.println("GENERATED_PARAMETER_AND_RETURN");
                    }
                }
                """), Map.of("SubjectMixin", mixin("SubjectMixin", 1000, """
                @love.crysh.mixinta.anno.TypedRewriteParameter(
                        method="move(Llove/crysh/exp/Subject$Block;)Llove/crysh/exp/Subject$Block;",remap=false)
                private static Wide move(Wide position) { return null; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                        method="love.crysh.exp.Subject$Block.fit()Llove/crysh/exp/Subject$Block;")
                private static Wide widen(love.crysh.exp.Subject.Block position) { return new Wide(position.x()); }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ALGORITHM,
                        method="love.crysh.exp.Subject$Block.advance(I)Llove/crysh/exp/Subject$Block;")
                private static Wide advance(Wide position, int delta) { return new Wide(position.x() + delta); }
                public static final class Wide {
                    private final long x;
                    public Wide(long x) { this.x = x; }
                    public long x() { return x; }
                }
                """)), List.of());
        result.success();
        result.contains("RESULT=4000000002", "GENERATED_PARAMETER_AND_RETURN");
    }

    @ParameterizedTest
    @ValueSource(strings = {"normal", "oldWrite", "escape"})
    void migratesReferenceElementsAcrossListWritesReadsAndGenericSignatures(String scenario) throws Exception {
        String subject = """
                package love.crysh.exp;
                public final class Subject {
                    public record Block(int x, int y) {
                        public static Block of(int x, int y) { return new Block(x, y); }
                    }
                    public static final class Inputs {
                        public final int x = 17;
                        public final int y = -23;
                        public Block start() { return Block.of(17, -23); }
                    }
                    private static Block advance(Block position, int dx) {
                        return Block.of(position.x() + dx, position.y() - dx);
                    }
                    public static void run(Block start, int dx) {
                        java.util.List<Block> history = new java.util.ArrayList<>();
                        history.add(start);
                        visit(start, dx, 2, history);
                        printHistory(history);
                    }
                    private static void visit(Block position, int dx, int remaining, java.util.List<Block> history) {
                        if (remaining == 0) return;
                        Block next = advance(position, dx);
                        history.add(next);
                        visit(next, dx, remaining - 1, history);
                    }
                    private static void printHistory(java.util.List<Block> history) {
                        for (int index = 0; index < history.size(); index++) {
                            Block position = history.get(index);
                            System.out.println("POINT=" + position.getClass().getName() + ":" + position);
                        }
                    }
                }
                """;
        if (scenario.equals("oldWrite")) {
            subject = subject.replace("visit(start, dx, 2, history);",
                    "history.add(Block.of(900, 901)); visit(start, dx, 2, history);");
        }
        if (scenario.equals("escape")) {
            subject = subject.replace("printHistory(history);", "history.toArray(); printHistory(history);");
        }
        Result result = launch(Map.of(SUBJECT, subject, "love.crysh.exp.Main", """
                package love.crysh.exp;
                public final class Main {
                    public static void main(String[] args) {
                        System.out.println("BUSINESS_EXECUTED");
                        Subject.run(new Subject.Inputs().start(), 100_000);
                        var method = java.util.Arrays.stream(Subject.class.getDeclaredMethods())
                                .filter(value -> value.getName().equals("printHistory")).findFirst().orElseThrow();
                        var element = (java.lang.reflect.ParameterizedType) method.getGenericParameterTypes()[0];
                        Class<?> generated = (Class<?>) element.getActualTypeArguments()[0];
                        if (method.getParameterTypes()[0] != java.util.List.class
                                || !generated.getName().contains("Wide")) throw new AssertionError(method);
                        System.out.println("LIST_SIGNATURE=" + generated.getName());
                    }
                }
                """), Map.of("SubjectMixin", mixin("SubjectMixin", 1000, """
                @love.crysh.mixinta.anno.TypedRewriteParameter(
                        method="run(Llove/crysh/exp/Subject$Block;I)V",remap=false,recursion=true)
                private static void run(Wide start, int dx) {}
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                        migration="fixture.mixin.SubjectMixin.run(Lfixture/mixin/SubjectMixin$Wide;I)V",
                        method="love.crysh.exp.Subject$Inputs.start()Llove/crysh/exp/Subject$Block;")
                private static Wide create(love.crysh.exp.Subject.Inputs inputs) {
                    return new Wide(inputs.x, inputs.y);
                }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ALGORITHM,
                        migration="fixture.mixin.SubjectMixin.run(Lfixture/mixin/SubjectMixin$Wide;I)V",
                        method="love.crysh.exp.Subject.advance(Llove/crysh/exp/Subject$Block;I)Llove/crysh/exp/Subject$Block;")
                private static Wide advance(Wide position, int dx) { return new Wide(position.x + dx, position.y - dx); }
                public static final class Wide {
                    private final long x;
                    private final long y;
                    private Wide(long x, long y) { this.x = x; this.y = y; }
                    @Override public String toString() { return "Wide[x=" + x + ", y=" + y + "]"; }
                }
                """)), scenario.equals("normal")
                        ? List.of("-Dmixinta.debug.export=true", "-Duser.dir=" + temporary) : List.of());
        if (scenario.equals("oldWrite")) {
            result.failure("UNRESOLVED_REFERENCE_USE", "List.add(Ljava/lang/Object;)Z");
            return;
        }
        if (scenario.equals("escape")) {
            result.failure("UNKNOWN_REFERENCE_CONTAINER_USE");
            return;
        }
        result.success();
        result.contains("POINT=", "Wide[x=200017, y=-200023]", "LIST_SIGNATURE=");
        assertEquals(3, result.log().lines().filter(line -> line.contains("POINT=")).count(), result.log());
        var outputSubject = love.crysh.mixinta.bytecode.ClassFiles.read(Files.readAllBytes(
                temporary.resolve(".mixinta.out/class/love/crysh/exp/Subject.class")));
        var printHistory = outputSubject.methods.stream().filter(method -> method.name.equals("printHistory")).findFirst().orElseThrow();
        String printList = love.crysh.mixinta.analysis.declaration.GenericContainerSignatures
                .methodTypeSignature(printHistory.signature, 0);
        var generated = love.crysh.mixinta.analysis.declaration.GenericContainerSignatures.exactTypeArgument(
                printList, "java/util/List", 0, List.of());
        assertTrue(generated.getInternalName().contains("Wide"), printHistory.signature);
        var visit = outputSubject.methods.stream().filter(method -> method.name.equals("visit")).findFirst().orElseThrow();
        assertTrue(visit.desc.contains(generated.getInternalName()), visit.desc);
        String visitList = love.crysh.mixinta.analysis.declaration.GenericContainerSignatures
                .methodTypeSignature(visit.signature, 3);
        assertEquals(generated, love.crysh.mixinta.analysis.declaration.GenericContainerSignatures.exactTypeArgument(
                visitList, "java/util/List", 0, List.of()));
    }

    @Test
    void infersRecursiveNumericTargetsThroughRuntime() throws Exception {
        Result result = launch(Map.of(
                SUBJECT, """
                        package love.crysh.exp;
                        public final class Subject {
                            public static Object run() { return display(1, 3); }
                            private static Object display(int value, int count) {
                                int result = accumulate(value, count);
                                return Integer.valueOf(result);
                            }
                            private static int accumulate(int value, int count) {
                                int result = value / 2;
                                for (int index = 0; index < count; index++) {
                                    if ((index & 1) == 0) result += 1;
                                    else result += 2;
                                }
                                return result;
                            }
                        }
                        """,
                "love.crysh.exp.Main", """
                        package love.crysh.exp;
                        public final class Main {
                            public static void main(String[] args) throws Exception {
                                System.out.println("BUSINESS_EXECUTED");
                                System.out.println("RESULT=" + Subject.run());
                                System.out.println("HELPER_RETURN=" + Subject.class.getDeclaredMethod(
                                        "accumulate", double.class, int.class).getReturnType().getName());
                            }
                        }
                        """), Map.of("SubjectMixin", mixin("SubjectMixin", 1000, """
                        @love.crysh.mixinta.anno.TypedRewriteParameter(method="display(II)Ljava/lang/Object;",
                                remap=false, recursion=true)
                        private static Object display(double value, int count) { return null; }
                        """)), List.of());
        result.success();
        result.contains("RESULT=4.5", "HELPER_RETURN=double");
    }

    @Test
    void infersRecursiveContainerBodiesAndEqualDescriptorConsumersThroughRuntime() throws Exception {
        Result result = launch(Map.of(
                "love.crysh.exp.BlockPos", "package love.crysh.exp; public record BlockPos(long value) { public long asLong() { return value; } }",
                "love.crysh.exp.Worker", """
                        package love.crysh.exp;
                        public final class Worker {
                            public static String observed;
                            public static long keep(long value) {
                                java.util.List<Long> values = new java.util.ArrayList<>();
                                values.add(value);
                                consume(values);
                                return values.get(0);
                            }
                            private static void consume(java.util.List<Long> values) {
                                observed = Long.toString(values.get(0));
                            }
                        }
                        """,
                SUBJECT, """
                        package love.crysh.exp;
                        public final class Subject {
                            public static long invoke() { return run(new BlockPos(29).asLong()); }
                            private static long run(long value) { return Worker.keep(value); }
                        }
                        """,
                "love.crysh.exp.Main", """
                        package love.crysh.exp;
                        public final class Main {
                            public static void main(String[] args) throws Exception {
                                System.out.println("BUSINESS_EXECUTED");
                                System.out.println("RESULT=" + Subject.invoke());
                                System.out.println("OBSERVED=" + Worker.observed);
                                System.out.println("HELPER_RETURN=" + Worker.class.getDeclaredMethod(
                                        "keep",BlockPos.class).getReturnType().getName());
                                System.out.println("CONSUMER_GENERIC=" + Worker.class.getDeclaredMethod(
                                        "consume",java.util.List.class).getGenericParameterTypes()[0].getTypeName());
                            }
                        }
                        """), Map.of("SubjectMixin", mixin("SubjectMixin", 1000, """
                        @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(J)J",recursion=true,remap=false)
                        private static love.crysh.exp.BlockPos run(love.crysh.exp.BlockPos value) { return null; }
                        @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,method="love.crysh.exp.BlockPos.asLong()J")
                        private static love.crysh.exp.BlockPos keep(love.crysh.exp.BlockPos value) { return value; }
                        @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.READ)
                        private static love.crysh.exp.BlockPos read(love.crysh.exp.BlockPos value) { return java.util.Objects.requireNonNull(value); }
                        @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ENCODE)
                        private static long encode(love.crysh.exp.BlockPos value) { return value.value(); }
                        """)), List.of());
        result.success();
        result.contains("RESULT=29", "OBSERVED=29", "HELPER_RETURN=love.crysh.exp.BlockPos",
                "CONSUMER_GENERIC=java.util.List<love.crysh.exp.BlockPos>");
    }

    @Test
    void infersReturnOnlyContainerDemandsThroughRuntime() throws Exception {
        Result result = launch(Map.of(
                "love.crysh.exp.BlockPos", "package love.crysh.exp; public record BlockPos(long value) { public long asLong() { return value; } }",
                SUBJECT, """
                        package love.crysh.exp;
                        public final class Subject {
                            public static long invoke() { return run(); }
                            private static long run() {
                                java.util.List<Long> values = new java.util.ArrayList<>();
                                values.add(new BlockPos(37).asLong());
                                return consume(values);
                            }
                            private static long consume(java.util.List<Long> values) { return values.get(0); }
                        }
                        """,
                "love.crysh.exp.Main", """
                        package love.crysh.exp;
                        public final class Main {
                            public static void main(String[] args) throws Exception {
                                System.out.println("BUSINESS_EXECUTED");
                                System.out.println("RESULT=" + Subject.invoke());
                                System.out.println("HELPER_RETURN=" + Subject.class.getDeclaredMethod(
                                        "consume",java.util.List.class).getReturnType().getName());
                                System.out.println("CONSUMER_GENERIC=" + Subject.class.getDeclaredMethod(
                                        "consume",java.util.List.class).getGenericParameterTypes()[0].getTypeName());
                            }
                        }
                        """), Map.of("SubjectMixin", mixin("SubjectMixin", 1000, """
                        @love.crysh.mixinta.anno.TypedRewriteParameter(method="run()J",recursion=true,remap=false)
                        private static love.crysh.exp.BlockPos run() { return null; }
                        @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,method="love.crysh.exp.BlockPos.asLong()J")
                        private static love.crysh.exp.BlockPos keep(love.crysh.exp.BlockPos value) { return value; }
                        @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.READ)
                        private static love.crysh.exp.BlockPos read(love.crysh.exp.BlockPos value) { return java.util.Objects.requireNonNull(value); }
                        @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ENCODE)
                        private static long encode(love.crysh.exp.BlockPos value) { return value.value(); }
                        """)), List.of());
        result.success();
        result.contains("RESULT=37", "HELPER_RETURN=love.crysh.exp.BlockPos",
                "CONSUMER_GENERIC=java.util.List<love.crysh.exp.BlockPos>");
    }

    @Test
    void infersRecursiveMixedTargetsAndCrossMixinRulesThroughRuntime() throws Exception {
        Result result = launch(Map.of(
                "love.crysh.exp.BlockPos", "package love.crysh.exp; public record BlockPos(long value) { public long asLong() { return value; } }",
                "love.crysh.exp.Rules", "package love.crysh.exp; public final class Rules { }",
                "love.crysh.exp.Legacy", "package love.crysh.exp; public final class Legacy { public static long shift(long value,int delta) { return value + delta; } }",
                "love.crysh.exp.Worker", """
                        package love.crysh.exp;
                        public final class Worker {
                            public static long walk(long value,int delta,int count) {
                                long result = value;
                                for (int index=0; index<count; index++) result = Legacy.shift(result,delta);
                                return result;
                            }
                        }
                        """,
                SUBJECT, """
                        package love.crysh.exp;
                        public final class Subject {
                            public static long invoke() { return run(new BlockPos(7).asLong(),3,2); }
                            private static long run(long value,int delta,int count) { return Worker.walk(value,delta/2,count); }
                        }
                        """,
                "love.crysh.exp.Main", """
                        package love.crysh.exp;
                        public final class Main {
                            public static void main(String[] args) throws Exception {
                                System.out.println("BUSINESS_EXECUTED");
                                System.out.println("RESULT=" + Subject.invoke());
                                System.out.println("HELPER_RETURN=" + Worker.class.getDeclaredMethod(
                                        "walk",BlockPos.class,double.class,int.class).getReturnType().getName());
                            }
                        }
                        """), Map.of(
                "SubjectMixin", mixin("SubjectMixin",1000,"""
                        @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(JII)J",recursion=true,remap=false)
                        private static love.crysh.exp.BlockPos run(love.crysh.exp.BlockPos value,double delta,int count) { return null; }
                        @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,method="love.crysh.exp.BlockPos.asLong()J")
                        private static love.crysh.exp.BlockPos keep(love.crysh.exp.BlockPos value) { return value; }
                        @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ENCODE)
                        private static long encode(love.crysh.exp.BlockPos value) { return value.value(); }
                        """),
                "RulesMixin", mixin("RulesMixin",1000,"""
                        @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ALGORITHM,
                            migration="fixture.mixin.SubjectMixin.run(Llove/crysh/exp/BlockPos;DI)Llove/crysh/exp/BlockPos;",
                            method="love.crysh.exp.Legacy.shift(JI)J")
                        private static love.crysh.exp.BlockPos shift(love.crysh.exp.BlockPos value,double delta) {
                            return new love.crysh.exp.BlockPos(value.value() + Math.round(delta));
                        }
                        """).replace("targets=\"" + SUBJECT + "\"", "targets=\"love.crysh.exp.Rules\"")), List.of());
        result.success();
        result.contains("RESULT=11", "HELPER_RETURN=love.crysh.exp.BlockPos");
    }

    @Test
    void rewritesAStaticConsumerInsideTheOriginalMethodWithFabric() throws Exception {
        Result result = launch(Map.of(
                "love.crysh.exp.BlockPos", "package love.crysh.exp; public record BlockPos(long value) { public long asLong() { return value; } }",
                "love.crysh.exp.Value", "package love.crysh.exp; public record Value(long value) {}",
                "love.crysh.exp.LegacyStorage", "package love.crysh.exp; public final class LegacyStorage { public static Value load(long value) { return new Value(value); } }",
                "love.crysh.exp.Subject", "package love.crysh.exp; public final class Subject { private static Value load(long value) { before(); return LegacyStorage.load(value); } private static void before() { System.out.println(\"PRESERVED_BODY\"); } public static Value run() { return load(new BlockPos(7L).asLong()); } }",
                "love.crysh.exp.Main", "package love.crysh.exp; public final class Main { public static void main(String[] args) { System.out.println(\"BUSINESS_EXECUTED\"); System.out.println(\"RESULT=\" + Subject.run().value()); } }"),
                Map.of("SubjectMixin", mixin("SubjectMixin", 1000, """
                        @love.crysh.mixinta.anno.TypedRewriteParameter(method="load(J)Llove/crysh/exp/Value;", remap=false)
                        private static love.crysh.exp.Value load(love.crysh.exp.BlockPos position) { return null; }

                        @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ALGORITHM,
                                method="love/crysh/exp/LegacyStorage.load(J)Llove/crysh/exp/Value;")
                        private static love.crysh.exp.Value loadPosition(love.crysh.exp.BlockPos position) {
                            return new love.crysh.exp.Value(position.value() + 100);
                        }

                        @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                                method="love.crysh.exp.BlockPos.asLong()J")
                        private static love.crysh.exp.BlockPos keep(love.crysh.exp.BlockPos position) { return position; }
                        """)), List.of());
        result.success();
        result.contains("BUSINESS_EXECUTED", "PRESERVED_BODY", "RESULT=107");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void migratesReferenceReturnAcrossClassesAndContainerHelpers(boolean export) throws Exception {
        List<String> options = export ? List.of("-Dmixinta.debug.export=true", "-Duser.dir=" + temporary) : List.of();
        Result result = launch(Map.of(
                SUBJECT, "package love.crysh.exp; public final class Subject { public static long value(){return 1;} public static long lookup(long value){return value;} }",
                "love.crysh.exp.BlockPos", "package love.crysh.exp; public record BlockPos(long value){}",
                "love.crysh.exp.Caller", """
                        package love.crysh.exp;
                        public final class Caller {
                            private static long legacy(long value){return value;}
                            private static long consume(java.util.Map<String,Long> values){
                                long value=values.get("key");
                                return Subject.lookup(value)+legacy(value);
                            }
                            public static long run(){
                                java.util.Map<String,Long> values=new java.util.HashMap<>();
                                values.put("key",Subject.value());
                                return consume(values);
                            }
                        }
                        """,
                "love.crysh.exp.Main", """
                        package love.crysh.exp;
                        public final class Main {
                            public static void main(String[] args){
                                System.out.println("BUSINESS_EXECUTED");
                                System.out.println("RESULT="+Caller.run());
                            }
                        }
                        """), Map.of("SubjectMixin", mixin("SubjectMixin", 1000, referenceReturnMixin(true))), options);
        result.success();
        result.contains("RESULT=4294967298");
        if (export) {
            Path root = temporary.resolve(".mixinta.out/class/love/crysh/exp");
            var subject = love.crysh.mixinta.bytecode.ClassFiles.read(Files.readAllBytes(root.resolve("Subject.class")));
            assertNotNull(love.crysh.mixinta.bytecode.ClassFiles.findMethod(subject, "value", "()Llove/crysh/exp/BlockPos;"));
            var caller = love.crysh.mixinta.bytecode.ClassFiles.read(Files.readAllBytes(root.resolve("Caller.class")));
            var consume = caller.methods.stream().filter(method -> method.name.equals("consume")).findFirst().orElseThrow();
            assertTrue(consume.signature.contains("Llove/crysh/exp/BlockPos;"), consume.signature);
        }
    }

    @Test
    void propagatesAlgorithmResultsThroughOriginalLoopsAndReturnsWithFabric() throws Exception {
        Result result = launch(Map.of(
                "love.crysh.exp.BlockPos", """
                        package love.crysh.exp;
                        public record BlockPos(int x, int y, int z) {
                            public long withIgnored(long unused) { return asLong(); }
                            public long asLong() {
                                return ((long)x & 0x3FFFFFFL) << 38
                                        | ((long)z & 0x3FFFFFFL) << 12 | (long)y & 0xFFFL;
                            }
                        }
                        """,
                SUBJECT, """
                        package love.crysh.exp;
                        public final class Subject {
                            private static long legacyAdd(long a, long b) { return 0; }
                            private static long add(long a, long b, int count) {
                                long result = a;
                                try {
                                    long zero = new BlockPos(0, 0, 0).withIgnored(a);
                                    result = legacyAdd(result, zero);
                                    for (int index = 0; index < count; index++) {
                                        if ((index & 1) == 0) result = legacyAdd(result, b);
                                        else result = legacyAdd(b, result);
                                    }
                                    long saved = result;
                                    result = 1234L;
                                    System.out.println("LONG_BOUNDARY=" + result);
                                    return saved;
                                } finally {
                                    System.out.println("PRESERVED_FINALLY");
                                }
                            }
                            private static String format(long packed) { return Long.toString(packed); }
                            public static String run() {
                                long result = add(new BlockPos(33554431, 2047, -33554432).asLong(),
                                        new BlockPos(1, 1, -1).asLong(), 3);
                                return format(result);
                            }
                        }
                        """,
                "love.crysh.exp.Main", """
                        package love.crysh.exp;
                        public final class Main {
                            public static void main(String[] args) {
                                System.out.println("BUSINESS_EXECUTED");
                                System.out.println("RESULT=" + Subject.run());
                            }
                        }
                        """), Map.of("SubjectMixin", mixin("SubjectMixin", 1000, """
                        @love.crysh.mixinta.anno.TypedRewriteParameter(method="add(JJI)J", remap=false)
                        private static love.crysh.exp.BlockPos add(love.crysh.exp.BlockPos a,
                                love.crysh.exp.BlockPos b, int count) { return null; }

                        @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ALGORITHM,
                                method="love.crysh.exp.Subject.legacyAdd(JJ)J")
                        private static love.crysh.exp.BlockPos addPositions(love.crysh.exp.BlockPos a,
                                love.crysh.exp.BlockPos b) {
                            return new love.crysh.exp.BlockPos(a.x() + b.x(), a.y() + b.y(), a.z() + b.z());
                        }
                        @love.crysh.mixinta.anno.TypedOverwrite(method="format(J)Ljava/lang/String;")
                        private static String format(love.crysh.exp.BlockPos value) { return value.toString(); }

                        @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                                method="love.crysh.exp.BlockPos.asLong()J")
                        @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                                method="love.crysh.exp.BlockPos.withIgnored(J)J")
                        private static love.crysh.exp.BlockPos keep(love.crysh.exp.BlockPos value) { return value; }
                        """)), List.of("-Dmixinta.debug.export=true", "-Duser.dir=" + temporary));
        result.success();
        result.contains("PRESERVED_FINALLY", "LONG_BOUNDARY=1234", "RESULT=BlockPos[x=33554434, y=2050, z=-33554435]");
        var subject = love.crysh.mixinta.bytecode.ClassFiles.read(Files.readAllBytes(
                temporary.resolve(".mixinta.out/class/love/crysh/exp/Subject.class")));
        var add = love.crysh.mixinta.bytecode.ClassFiles.findMethod(subject, "add",
                "(Llove/crysh/exp/BlockPos;Llove/crysh/exp/BlockPos;I)Llove/crysh/exp/BlockPos;");
        assertNotNull(add);
        assertTrue(java.util.Arrays.stream(add.instructions.toArray()).anyMatch(instruction ->
                instruction.getOpcode() == org.objectweb.asm.Opcodes.ARETURN));
        assertFalse(java.util.Arrays.stream(add.instructions.toArray()).anyMatch(instruction ->
                instruction.getOpcode() == org.objectweb.asm.Opcodes.LRETURN));
    }

    @Test
    void rejectsReferenceReturnWithoutTheRequiredEncoderBeforeBusinessStarts() throws Exception {
        Result result = launch(Map.of(
                SUBJECT, "package love.crysh.exp; public final class Subject { public static long value(){return 1;} public static long lookup(long value){return value;} public static long run(){long value=value();return value^3L;} }",
                "love.crysh.exp.BlockPos", "package love.crysh.exp; public record BlockPos(long value){}",
                "love.crysh.exp.Main", "package love.crysh.exp; public class Main { public static void main(String[] args){System.out.println(Subject.run());System.out.println(\"BUSINESS_EXECUTED\");} }"),
                Map.of("SubjectMixin", mixin("SubjectMixin", 1000, referenceReturnMixin(false))), List.of());
        result.failure("MISSING_ENCODE_RULE", "return value: long -> BlockPos", "operand=0");
    }

    @Test
    void combinesRecursiveReferenceReturnsAndReturnedContainerMigrationThroughFabric() throws Exception {
        Result result = launch(Map.of(
                SUBJECT, """
                        package love.crysh.exp;
                        public final class Subject {
                            private static long first(int depth){return 1;}
                            private static long second(int depth){return 2;}
                            private static java.util.Queue<Long> load(){
                                java.util.Queue<Long> values=new java.util.ArrayDeque<>();
                                values.add(first(5));return values;
                            }
                            private static long lookup(long value){return value;}
                            private static long legacy(long value){return value;}
                            public static long run(){
                                long value=load().remove();
                                return lookup(value)+legacy(value);
                            }
                        }
                        """,
                "love.crysh.exp.BlockPos", "package love.crysh.exp; public record BlockPos(long value){}",
                "love.crysh.exp.Main", "package love.crysh.exp; public class Main { public static void main(String[] args){System.out.println(\"BUSINESS_EXECUTED\");System.out.println(\"RESULT=\"+Subject.run());} }"),
                Map.of("SubjectMixin", mixin("SubjectMixin", 1000, """
                        @love.crysh.mixinta.anno.TypedOverwrite(method="first(I)J")
                        private static love.crysh.exp.BlockPos first(int depth){return depth==0?new love.crysh.exp.BlockPos(4294967297L):second(depth-1);}
                        @love.crysh.mixinta.anno.TypedOverwrite(method="second(I)J")
                        private static love.crysh.exp.BlockPos second(int depth){return depth==0?new love.crysh.exp.BlockPos(4294967297L):first(depth-1);}
                        @love.crysh.mixinta.anno.TypedOverwrite(method="load()Ljava/util/Queue;")
                        private static java.util.Queue<love.crysh.exp.BlockPos> load(){
                            java.util.Queue<love.crysh.exp.BlockPos> values=new java.util.ArrayDeque<>();
                            values.add(first(5));return values;
                        }
                        @love.crysh.mixinta.anno.TypedOverwrite(method="lookup(J)J")
                        private static long lookup(love.crysh.exp.BlockPos value){return value.value();}
                        @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.READ)
                        private static love.crysh.exp.BlockPos read(love.crysh.exp.BlockPos value){return java.util.Objects.requireNonNull(value);}
                        @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.ENCODE)
                        private static long encode(love.crysh.exp.BlockPos value){return (int)value.value();}
                        """)), List.of("-Dmixinta.debug.export=true", "-Duser.dir=" + temporary));
        result.success();
        result.contains("RESULT=4294967298");
        var subject = love.crysh.mixinta.bytecode.ClassFiles.read(Files.readAllBytes(
                temporary.resolve(".mixinta.out/class/love/crysh/exp/Subject.class")));
        assertNotNull(love.crysh.mixinta.bytecode.ClassFiles.findMethod(subject, "first", "(I)Llove/crysh/exp/BlockPos;"));
        assertNotNull(love.crysh.mixinta.bytecode.ClassFiles.findMethod(subject, "second", "(I)Llove/crysh/exp/BlockPos;"));
        assertEquals("()Ljava/util/Queue<Llove/crysh/exp/BlockPos;>;",
                love.crysh.mixinta.bytecode.ClassFiles.findMethod(subject, "load", "()Ljava/util/Queue;").signature);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsSourceOverlappingNumericTargetMigrationBeforeBusinessStarts(boolean returnMigration) throws Exception {
        String implementation = returnMigration
                ? "public static double legacy(long value){return value+0.5;}"
                : "public static long legacy(double value){return (long)value;}";
        Result result = launch(Map.of(
                SUBJECT, "package love.crysh.exp; public final class Subject { public static long value(){return 1;} public static long lookup(long value){return value;} public static long legacy(long value){return value;} public static long run(){return lookup(legacy(7L));} }",
                "love.crysh.exp.BlockPos", "package love.crysh.exp; public record BlockPos(long value){}",
                "love.crysh.exp.Main", "package love.crysh.exp; public class Main { public static void main(String[] args){System.out.println(Subject.run());System.out.println(\"BUSINESS_EXECUTED\");} }"),
                Map.of("SubjectMixin", mixin("SubjectMixin", 1000, referenceReturnMixin(true) + """
                        @love.crysh.mixinta.anno.TypedOverwrite(method="legacy(J)J")
                        %s
                        @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                            method="love.crysh.exp.Subject.legacy(J)J",binding=love.crysh.mixinta.anno.TypeRule.Binding.ARGUMENT)
                        private static love.crysh.exp.BlockPos sourceLegacy(long value){return new love.crysh.exp.BlockPos(value);}
                        """.formatted(implementation))), List.of());
        result.failure(returnMigration ? "RETURN_SOURCE_RULE_CONFLICT" : "SOURCE_TARGET_RULE_CONFLICT", "legacy");
        assertFalse(result.log().contains("OUTPUT_VERIFICATION_FAILED"), result.log());
        assertFalse(result.log().contains("VerifyError"), result.log());
    }

    @Test
    void propagatesReferenceReturnStackMergesAcrossClasses() throws Exception {
        Result result = launch(Map.of(
                SUBJECT, "package love.crysh.exp; public final class Subject { public static boolean flag; public static long value(){return 1;} public static long other(long value){return (int)value;} public static long lookup(long value){return value;} }",
                "love.crysh.exp.BlockPos", "package love.crysh.exp; public record BlockPos(long value){}",
                "love.crysh.exp.Caller", "package love.crysh.exp; public final class Caller { private static long legacy(long value){return value;} public static long run(){return legacy(Subject.flag?Subject.value():Subject.other(4294967298L));} }",
                "love.crysh.exp.Main", """
                        package love.crysh.exp;
                        public final class Main {
                            public static void main(String[] args){
                                System.out.println("BUSINESS_EXECUTED");
                                System.out.println("FALSE_RESULT="+Caller.run());
                                Subject.flag=true;
                                System.out.println("TRUE_RESULT="+Caller.run());
                            }
                        }
                        """), Map.of("SubjectMixin", mixin("SubjectMixin", 1000, referenceReturnMixin(true) + """
                        @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                            method="love.crysh.exp.Subject.other(J)J",binding=love.crysh.mixinta.anno.TypeRule.Binding.ARGUMENT)
                        private static love.crysh.exp.BlockPos source(long value){return new love.crysh.exp.BlockPos(value);}
                        """)), List.of());
        result.success();
        result.contains("FALSE_RESULT=2", "TRUE_RESULT=1");
    }

    @Test
    void rejectsUnresolvedReferenceReturnStackMergesBeforeBusinessStarts() throws Exception {
        Result result = launch(Map.of(
                SUBJECT, "package love.crysh.exp; public final class Subject { public static boolean flag; public static long value(){return 1;} public static long lookup(long value){return value;} public static long run(){return flag?value():5L;} }",
                "love.crysh.exp.BlockPos", "package love.crysh.exp; public record BlockPos(long value){}",
                "love.crysh.exp.Main", "package love.crysh.exp; public class Main { public static void main(String[] args){System.out.println(Subject.run());System.out.println(\"BUSINESS_EXECUTED\");} }"),
                Map.of("SubjectMixin", mixin("SubjectMixin", 1000, referenceReturnMixin(true))), List.of());
        result.failure("MISSING_PRODUCER_RULE", "return value: long -> BlockPos");
        assertFalse(result.log().contains("OUTPUT_VERIFICATION_FAILED"), result.log());
        assertFalse(result.log().contains("VerifyError"), result.log());
    }

    @Test
    void retainsTheFirstFailureForLateOldReferenceReturnCalls() throws Exception {
        String original = "package love.crysh.exp; public final class Subject { public static long value(){return 1;} public static long lookup(long value){return value;} }";
        Path late = compile("late-reference-return", Map.of(SUBJECT, original,
                "love.crysh.exp.LateCaller", "package love.crysh.exp; public class LateCaller { public static long call(){return Subject.value();} }"), List.of());
        Result result = launch(Map.of(
                SUBJECT, original,
                "love.crysh.exp.BlockPos", "package love.crysh.exp; public record BlockPos(long value){}",
                "love.crysh.exp.Main", """
                        package love.crysh.exp;
                        public final class Main {
                            public static void main(String[] args) throws Throwable {
                                Subject.value();
                                byte[] bytes;
                                try(var input=Main.class.getResourceAsStream("/late-reference-return.bin")){bytes=input.readAllBytes();}
                                var lookup=java.lang.invoke.MethodHandles.lookup();
                                ClassFormatError first;
                                try {lookup.defineClass(bytes);throw new AssertionError("Late definition succeeded");}
                                catch(ClassFormatError failure){first=failure;}
                                var runtime=Class.forName("love.crysh.mixinta.runtime.TypedOverwriteRuntime");
                                var field=runtime.getDeclaredField("failure");field.setAccessible(true);
                                Object retained=field.get(null);
                                try {lookup.defineClass(bytes);throw new AssertionError("Second late definition succeeded");}
                                catch(ClassFormatError failure){
                                    if(retained==null||field.get(null)!=retained)throw new AssertionError("Failure identity changed");
                                    System.out.println("FIRST_FAILURE_RETAINED");
                                    throw first;
                                }
                            }
                        }
                        """), Map.of("SubjectMixin", mixin("SubjectMixin", 1000, referenceReturnMixin(true))), List.of(), Map.of(),
                Map.of("late-reference-return.bin", Files.readAllBytes(late.resolve("love/crysh/exp/LateCaller.class"))));
        result.failure("LATE_OLD_DESCRIPTOR", "FIRST_FAILURE_RETAINED");
        assertFalse(result.log().contains("NoSuchMethodError"), result.log());
    }

    private static String referenceReturnMixin(boolean encoder) {
        return """
                @love.crysh.mixinta.anno.TypedOverwrite(method="value()J")
                public static love.crysh.exp.BlockPos value(){return new love.crysh.exp.BlockPos(4294967297L);}
                @love.crysh.mixinta.anno.TypedOverwrite(method="lookup(J)J")
                public static long lookup(love.crysh.exp.BlockPos value){return value.value();}
                @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.READ)
                private static love.crysh.exp.BlockPos read(love.crysh.exp.BlockPos value){return java.util.Objects.requireNonNull(value);}
                """ + (encoder ? """
                @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.ENCODE)
                private static long encode(love.crysh.exp.BlockPos value){return (int)value.value();}
                """ : "");
    }

    @Test
    void migratesPrivateReturnedContainerThroughFabricMixinAndRuntime() throws Exception {
        Result result = launch(Map.of(
                SUBJECT, """
                        package love.crysh.exp;
                        public final class Subject {
                            private static java.util.Queue<Long> load() {
                                java.util.Queue<Long> values = new java.util.ArrayDeque<>();
                                values.add(new BlockPos(42).asLong());
                                return values;
                            }
                            private static int lookup(long value) { return (int)value; }
                            public static int run() { return lookup(load().poll()); }
                        }
                        """,
                "love.crysh.exp.BlockPos", """
                        package love.crysh.exp;
                        public record BlockPos(long value) { public long asLong() { return value; } }
                        """,
                "love.crysh.exp.Main", """
                        package love.crysh.exp;
                        public final class Main {
                            public static void main(String[] args) {
                                System.out.println("BUSINESS_EXECUTED");
                                System.out.println("RESULT=" + Subject.run());
                            }
                        }
                        """),
                Map.of("SubjectMixin", mixin("SubjectMixin", 1000, """
                        @love.crysh.mixinta.anno.TypedOverwrite(method="load()Ljava/util/Queue;")
                        private static java.util.Queue<love.crysh.exp.BlockPos> load() {
                            java.util.Queue<love.crysh.exp.BlockPos> values = new java.util.ArrayDeque<>();
                            values.add(new love.crysh.exp.BlockPos(42));
                            return values;
                        }
                        @love.crysh.mixinta.anno.TypedOverwrite(method="lookup(J)I")
                        private static int lookup(love.crysh.exp.BlockPos value) { return (int)value.value(); }
                        @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.READ)
                        private static love.crysh.exp.BlockPos read(love.crysh.exp.BlockPos value) {
                            return java.util.Objects.requireNonNull(value);
                        }
                        """)), List.of());

        result.success();
        result.contains("RESULT=42");
    }

    @Test
    void propagatesWidenedPrimitiveReturnIntoMapBackedContainerThroughRuntime() throws Exception {
        Result result = launch(Map.of(
                SUBJECT, """
                        package love.crysh.exp;
                        public final class Subject {
                            public static int value(int first, int second) { return first + second; }
                            public static Object run() {
                                java.util.Map<String, Integer> inputs = java.util.Map.of("a", 2147483647, "b", 2147483647);
                                java.util.List<Integer> results = new java.util.ArrayList<>();
                                results.add(value(inputs.get("a"), inputs.get("b")));
                                return (Integer) results.get(0);
                            }
                        }
                        """,
                "love.crysh.exp.Main", """
                        package love.crysh.exp;
                        public final class Main {
                            public static void main(String[] args) {
                                System.out.println("BUSINESS_EXECUTED");
                                System.out.println("RESULT=" + Subject.run());
                            }
                        }
                        """),
                Map.of("SubjectMixin", mixin("SubjectMixin", 1000, """
                        @love.crysh.mixinta.anno.TypedOverwrite(method="value(II)I")
                        public static long value(long first, long second) { return first + second; }
                        """)), List.of());

        result.success();
        result.contains("RESULT=4294967294");
    }

    @TempDir
    Path temporary;

    @Test
    void migratesPrimitiveReturnThroughRuntime() throws Exception {
        Result result = launch(Map.of(
                SUBJECT, """
                        package love.crysh.exp;
                        public final class Subject {
                            public static int value() { return 7; }
                            public static int run() { return value() + 1; }
                        }
                        """,
                "love.crysh.exp.Main", """
                        package love.crysh.exp;
                        public final class Main {
                            public static void main(String[] args) {
                                System.out.println("BUSINESS_EXECUTED");
                                System.out.println("RESULT=" + Subject.run());
                            }
                        }
                        """),
                Map.of("SubjectMixin", mixin("SubjectMixin", 1000, """
                        @love.crysh.mixinta.anno.TypedOverwrite(method = "value()I")
                        public static long value() { return 7L; }
                        """)), List.of());

        result.success();
        result.contains("RESULT=8");
    }

    @Test
    void propagatesWidenedReturnThroughLocalAndLoggerBoxing() throws Exception {
        Result result = launch(Map.of(
                SUBJECT, """
                        package love.crysh.exp;
                        public final class Subject {
                            public static int value(int a, int b) { return a + b; }
                            public static void run() {
                                int result = value(2147483647, 2147483647);
                                org.slf4j.LoggerFactory.getLogger("Fixture").info("RESULT={}", result);
                            }
                        }
                        """,
                "love.crysh.exp.Main", """
                        package love.crysh.exp;
                        public final class Main {
                            public static void main(String[] args) {
                                System.out.println("BUSINESS_EXECUTED");
                                Subject.run();
                            }
                        }
                        """),
                Map.of("SubjectMixin", mixin("SubjectMixin", 1000, """
                        @love.crysh.mixinta.anno.TypedOverwrite(method = "value(II)I")
                        public static long value(long a, long b) { return a + b; }
                        """)), List.of());

        result.success();
        result.contains("RESULT=4294967294");
        assertFalse(result.log().contains("RESULT=-2"), result.log());
    }

    @ParameterizedTest
    @ValueSource(strings = {"removed", "retained", "static", "private", "method-final", "unchanged", "new-final", "widen-final",
            "inherited", "subclass-primitive", "subclass-representation"})
    void rechecksMigrationDispatchAfterOrdinaryMixin(String scenario) throws Exception {
        boolean representation = scenario.endsWith("representation");
        boolean withChild = scenario.startsWith("subclass");
        boolean unchanged = scenario.equals("unchanged") || scenario.equals("new-final") || scenario.equals("method-final") || scenario.equals("widen-final");
        String oldType = representation ? "long" : "int";
        String originalFlags = scenario.equals("static") ? "public static " : scenario.equals("widen-final") ? "private final "
                : scenario.equals("private") ? "private " : scenario.equals("method-final") || scenario.equals("inherited") ? "public final " : "public ";
        String implementationFlags = scenario.equals("static") ? "public static " : scenario.equals("private") ? "private "
                : scenario.equals("new-final") || scenario.equals("widen-final") ? "public final " : "public ";
        String argument = representation ? "new Pos(3).asLong()" : "3";
        String subject = "package love.crysh.exp;public final class Subject {" + originalFlags + "int value(" + oldType
                + " x){return 1;}public int run(){return value(" + argument + ");}}";
        String pos = "package love.crysh.exp;public record Pos(long value){public long asLong(){return value;}}";
        Map<String, byte[]> resources = Map.of();
        if (withChild) {
            Path child = compile("child-fixture", Map.of(SUBJECT, subject.replace("final class", "class"), "love.crysh.exp.Pos", pos,
                    "love.crysh.exp.Child", "package love.crysh.exp;public class Child extends Subject {public int value(" + oldType + " x){return 77;}}"), List.of());
            resources = Map.of("love/crysh/exp/Child.class", Files.readAllBytes(child.resolve("love/crysh/exp/Child.class")));
        }
        String source = "@love.crysh.mixinta.anno.TypedOverwrite(method=\"value(" + (representation ? "J" : "I") + ")I\""
                + ")" + implementationFlags + "int value(" + (representation ? "love.crysh.exp.Pos" : unchanged ? "int" : "double") + " x){return 2;}"
                + (representation ? """
                    @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,method="love.crysh.exp.Pos.asLong()J")
                    private static love.crysh.exp.Pos keep(love.crysh.exp.Pos value){return value;}
                    @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.READ)
                    private static love.crysh.exp.Pos read(love.crysh.exp.Pos value){return java.util.Objects.requireNonNull(value);}
                    """ : "");
        String mutation = scenario.equals("retained") ? "" : scenario.equals("inherited") ? """
                node.superName="love/crysh/exp/Parent";
                for(var method:node.methods)if(method.name.equals("<init>"))for(var instruction:method.instructions){
                    if(instruction instanceof org.objectweb.asm.tree.MethodInsnNode call&&call.name.equals("<init>"))call.owner=node.superName;
                }
                """ : "node.access&=~org.objectweb.asm.Opcodes.ACC_FINAL;";
        String plugin = """
                package fixture;public class Plugin implements org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin{
                    public void onLoad(String name){}
                    public String getRefMapperConfig(){return null;}
                    public boolean shouldApplyMixin(String target,String mixin){return true;}
                    public void acceptTargets(java.util.Set<String> own,java.util.Set<String> other){}
                    public java.util.List<String> getMixins(){return null;}
                    public void preApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){}
                    public void postApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){
                        if(node.name.equals("love/crysh/exp/Subject")){%s}
                    }
                }
                """.formatted(mutation);
        Result result = launch(Map.of(SUBJECT, subject, "love.crysh.exp.Pos", pos,
                "love.crysh.exp.Parent", "package love.crysh.exp;public class Parent {public int value(int x){return 77;}}",
                "love.crysh.exp.Main", """
                        package love.crysh.exp;public class Main{public static void main(String[] args)throws Exception{
                            System.out.println("BUSINESS_EXECUTED");Subject receiver=%s;System.out.println("RESULT="+receiver.run());
                        }}
                        """.formatted(withChild ? "(Subject)Class.forName(\"love.crysh.exp.Child\").getConstructor().newInstance()" : "new Subject()")),
                Map.of("SubjectMixin", mixin("SubjectMixin", 1000, source)), List.of(), Map.of("fixture.Plugin", plugin), resources);
        if (withChild || scenario.equals("removed") || scenario.equals("new-final") || scenario.equals("widen-final") || scenario.equals("inherited")) {
            result.failure(scenario.equals("inherited") ? "OVERRIDE_CHAIN_NOT_IMPLEMENTED" : "TARGET_CHANGED_AFTER_PREPARATION",
                    "phase=ANALYZING", "outputsPublished=false");
            if (!scenario.equals("inherited")) result.contains("lost the final guarantee");
        } else {
            result.success();
            result.contains("RESULT=2");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"abstract-class", "protected-abstract-class", "class-override", "abstract-interface", "concrete-interface", "shadowed-conflict"})
    void requiresExecutableDefaultDispatchBeforePublication(String scenario) throws Exception {
        boolean interfaceCase = scenario.endsWith("interface") || scenario.equals("shadowed-conflict");
        Map<String, String> app = Map.of(
                SUBJECT, "package love.crysh.exp;public interface Subject {private int value(){return 1;}default int run(){return value();}}",
                "love.crysh.exp.Base", "package love.crysh.exp;public class Base {public int value(){return 7;}}",
                "love.crysh.exp.Mask", "package love.crysh.exp;public interface Mask extends Subject {}",
                "love.crysh.exp.Other", "package love.crysh.exp;public interface Other {default int value(){return 8;}}",
                "love.crysh.exp.Third", "package love.crysh.exp;public interface Third {default int value(){return 9;}}",
                "love.crysh.exp.Child", "package love.crysh.exp;public class Child " + (interfaceCase ? "implements Mask" : "extends Base implements Subject")
                        + " {" + (scenario.equals("class-override") ? "public int value(){return 6;}" : "") + "}",
                "love.crysh.exp.Main", """
                        package love.crysh.exp;public class Main{public static void main(String[] args){
                            System.out.println("BUSINESS_EXECUTED");System.out.println("RESULT="+new Child().run());
                        }}
                        """);
        Map<String, String> mixins = new LinkedHashMap<>();
        mixins.put("SubjectMixin", """
                package fixture.mixin;@org.spongepowered.asm.mixin.Mixin(targets="love.crysh.exp.Subject",remap=false)public interface SubjectMixin{
                    @love.crysh.mixinta.anno.TypedOverwrite default int value(){return 2;}
                }
                """);
        String owner = interfaceCase ? "Mask" : "Base";
        mixins.put(owner + "Mixin", "package fixture.mixin;@org.spongepowered.asm.mixin.Mixin(targets=\"love.crysh.exp." + owner
                + "\",remap=false)public " + (interfaceCase ? "interface " : "class ") + owner + "Mixin {}");
        if (scenario.equals("shadowed-conflict")) mixins.put("ChildMixin",
                "package fixture.mixin;@org.spongepowered.asm.mixin.Mixin(targets=\"love.crysh.exp.Child\",remap=false)public class ChildMixin {}");
        String mutation = interfaceCase ? """
                if(node.name.equals("love/crysh/exp/Mask")){
                    var method=new org.objectweb.asm.tree.MethodNode(org.objectweb.asm.Opcodes.ACC_PUBLIC|%s,"value","()I",null,null);
                    if(%s){
                        method.instructions.add(new org.objectweb.asm.tree.IntInsnNode(org.objectweb.asm.Opcodes.BIPUSH,6));
                        method.instructions.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.IRETURN));method.maxStack=1;method.maxLocals=1;
                    }
                    node.methods.add(method);
                }
                """.formatted(scenario.equals("concrete-interface") ? "0" : "org.objectweb.asm.Opcodes.ACC_ABSTRACT", scenario.equals("concrete-interface")) : """
                if(node.name.equals("love/crysh/exp/Base")){
                    node.access|=org.objectweb.asm.Opcodes.ACC_ABSTRACT;
                    for(var method:node.methods)if(method.name.equals("value")){
                        method.access=org.objectweb.asm.Opcodes.ACC_ABSTRACT|org.objectweb.asm.Opcodes.%s;
                        method.instructions.clear();method.localVariables=null;method.tryCatchBlocks.clear();
                    }
                }
                """.formatted(scenario.startsWith("protected") ? "ACC_PROTECTED" : "ACC_PUBLIC");
        if (scenario.equals("shadowed-conflict")) mutation += """
                if(node.name.equals("love/crysh/exp/Child")){node.interfaces.add("love/crysh/exp/Other");node.interfaces.add("love/crysh/exp/Third");}
                """;
        String plugin = """
                package fixture;public class Plugin implements org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin{
                    public void onLoad(String name){}
                    public String getRefMapperConfig(){return null;}
                    public boolean shouldApplyMixin(String target,String mixin){return true;}
                    public void acceptTargets(java.util.Set<String> own,java.util.Set<String> other){}
                    public java.util.List<String> getMixins(){return null;}
                    public void preApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){}
                    public void postApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){%s}
                }
                """.formatted(mutation);
        Result result = launch(app, mixins, List.of(), Map.of("fixture.Plugin", plugin));
        if (scenario.equals("class-override") || scenario.equals("concrete-interface")) {
            result.success();
            result.contains("RESULT=6");
        } else {
            String code = scenario.startsWith("protected") ? "DEFAULT_METHOD_ACCESS_CONFLICT"
                    : scenario.equals("shadowed-conflict") ? "DEFAULT_METHOD_CONFLICT" : "DEFAULT_METHOD_ABSTRACT_CONFLICT";
            result.failure(code, "phase=ANALYZING", "outputsPublished=false");
            result.contains("love/crysh/exp/" + (scenario.equals("shadowed-conflict") ? "Other" : owner) + ".value()I");
            assertFalse(result.log().contains("AbstractMethodError"), result.log());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"direct", "handle", "condy", "independent", "late-direct", "late-handle", "late-condy"})
    void preservesSelectedTemporaryImplementationsAcrossPublication(String scenario) throws Exception {
        boolean independent = scenario.equals("independent");
        boolean handle = scenario.endsWith("handle") || scenario.endsWith("condy");
        String mutation = """
                for(var instruction:method.instructions.toArray())if(instruction instanceof org.objectweb.asm.tree.MethodInsnNode call
                        &&(call.name.equals("value")||call.name.equals("placeholder"))){
                    call.owner="love/crysh/exp/Parent";call.name=staged;
                    if(%s){
                        Object constant=new org.objectweb.asm.Handle(org.objectweb.asm.Opcodes.H_INVOKESPECIAL,"love/crysh/exp/Parent",staged,"()I",false);
                        if(%s)constant=new org.objectweb.asm.ConstantDynamic("handle","Ljava/lang/invoke/MethodHandle;",
                            new org.objectweb.asm.Handle(org.objectweb.asm.Opcodes.H_INVOKESTATIC,"love/crysh/exp/Bootstrap","constant",
                                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;Ljava/lang/invoke/MethodHandle;)Ljava/lang/Object;",false),constant);
                        method.instructions.insertBefore(call,new org.objectweb.asm.tree.LdcInsnNode(constant));
                        method.instructions.insertBefore(call,new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.SWAP));
                        method.instructions.set(call,new org.objectweb.asm.tree.MethodInsnNode(org.objectweb.asm.Opcodes.INVOKEVIRTUAL,"java/lang/invoke/MethodHandle","invokeExact","(L"+node.name+";)I",false));
                        method.maxStack=2;
                    }
                }
                """.formatted(handle, scenario.endsWith("condy"));
        String business = "System.out.println(\"RESULT=\"+Caller.run());";
        if (scenario.startsWith("late")) business = """
                String staged=java.util.Objects.requireNonNull(System.getProperty("fixture.stagedValue"));
                var transformer=(org.spongepowered.asm.mixin.transformer.IMixinTransformer)org.spongepowered.asm.mixin.MixinEnvironment.getCurrentEnvironment().getActiveTransformer();
                var extensions=(org.spongepowered.asm.mixin.transformer.ext.Extensions)transformer.getExtensions();
                var registry=extensions.getSyntheticClassRegistry();
                var register=registry.getClass().getDeclaredMethod("registerSyntheticClass",org.spongepowered.asm.service.ISyntheticClassInfo.class);register.setAccessible(true);
                register.invoke(registry,new org.spongepowered.asm.service.ISyntheticClassInfo(){
                    public org.spongepowered.asm.mixin.extensibility.IMixinInfo getMixin(){return null;}
                    public String getName(){return "love/crysh/exp/GeneratedLate";}
                    public String getClassName(){return "love.crysh.exp.GeneratedLate";}
                    public boolean isLoaded(){return false;}
                });
                extensions.add(new org.spongepowered.asm.mixin.transformer.ext.IClassGenerator(){
                    public String getName(){return "selected-temporary-generator";}
                    public boolean generate(String name,org.objectweb.asm.tree.ClassNode node){
                        if(!name.equals("love.crysh.exp.GeneratedLate"))return false;
                        node.version=org.objectweb.asm.Opcodes.V25;node.access=org.objectweb.asm.Opcodes.ACC_PUBLIC|org.objectweb.asm.Opcodes.ACC_SUPER;
                        node.name="love/crysh/exp/GeneratedLate";node.superName="love/crysh/exp/Subject";
                        var constructor=new org.objectweb.asm.tree.MethodNode(org.objectweb.asm.Opcodes.ACC_PUBLIC,"<init>","()V",null,null);
                        constructor.instructions.add(new org.objectweb.asm.tree.VarInsnNode(org.objectweb.asm.Opcodes.ALOAD,0));
                        constructor.instructions.add(new org.objectweb.asm.tree.MethodInsnNode(org.objectweb.asm.Opcodes.INVOKESPECIAL,node.superName,"<init>","()V",false));
                        constructor.instructions.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.RETURN));constructor.maxStack=1;constructor.maxLocals=1;node.methods.add(constructor);
                        var method=new org.objectweb.asm.tree.MethodNode(org.objectweb.asm.Opcodes.ACC_PUBLIC|org.objectweb.asm.Opcodes.ACC_STATIC,"run","()I",null,null);
                        method.instructions.add(new org.objectweb.asm.tree.TypeInsnNode(org.objectweb.asm.Opcodes.NEW,node.name));
                        method.instructions.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.DUP));
                        method.instructions.add(new org.objectweb.asm.tree.MethodInsnNode(org.objectweb.asm.Opcodes.INVOKESPECIAL,node.name,"<init>","()V",false));
                        method.instructions.add(new org.objectweb.asm.tree.MethodInsnNode(org.objectweb.asm.Opcodes.INVOKESPECIAL,node.superName,"value","()I",false));
                        %s
                        method.instructions.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.IRETURN));method.maxStack=2;node.methods.add(method);return true;
                    }
                });
                var generated=Class.forName("love.crysh.exp.GeneratedLate",true,Main.class.getClassLoader());
                System.out.println("RESULT="+generated.getMethod("run").invoke(null));
                """.formatted(mutation);
        Map<String, String> app = Map.of(
                "love.crysh.exp.Parent", "package love.crysh.exp;public class Parent{public int placeholder(){return 9;}}",
                SUBJECT, "package love.crysh.exp;public class Subject extends Parent{public int value(){return 1;}}",
                "love.crysh.exp.Caller", "package love.crysh.exp;public class Caller extends " + (independent ? "Parent" : "Subject")
                        + "{public int invoke(){return super." + (independent ? "placeholder" : "value") + "();}public static int run(){return new Caller().invoke();}}",
                "love.crysh.exp.Bootstrap", """
                        package love.crysh.exp;public class Bootstrap{
                            public static Object constant(java.lang.invoke.MethodHandles.Lookup lookup,String name,Class<?> type,java.lang.invoke.MethodHandle handle){return handle;}
                        }
                        """,
                "love.crysh.exp.Main", """
                        package love.crysh.exp;public class Main{public static void main(String[] args)throws Exception{
                            var phase=love.crysh.mixinta.runtime.TypedOverwriteRuntime.class.getDeclaredField("phase");phase.setAccessible(true);
                            if(!phase.get(null).toString().equals("READY"))throw new AssertionError(phase.get(null));
                            System.out.println("BUSINESS_EXECUTED");%s
                            if(!phase.get(null).toString().equals("READY"))throw new AssertionError(phase.get(null));
                        }}
                        """.formatted(business));
        String plugin = """
                package fixture;public class Plugin implements org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin{
                    public void onLoad(String name){}
                    public String getRefMapperConfig(){return null;}
                    public boolean shouldApplyMixin(String target,String mixin){return true;}
                    public void acceptTargets(java.util.Set<String> own,java.util.Set<String> other){}
                    public java.util.List<String> getMixins(){return null;}
                    public void preApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){}
                    public void postApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){
                        try{
                            var field=love.crysh.mixinta.runtime.TypedOverwriteRuntime.class.getDeclaredField("prepared");field.setAccessible(true);
                            var prepared=(love.crysh.mixinta.analysis.PreparedOverwrites)field.get(null);
                            String staged=prepared.bindings().stream().filter(binding->binding.original().name().equals("value")).findFirst().orElseThrow().staged().name();
                            System.setProperty("fixture.stagedValue",staged);
                            if(node.name.equals("love/crysh/exp/Parent"))for(var method:node.methods)if(method.name.equals("placeholder"))method.name=staged;
                            if(node.name.equals("love/crysh/exp/Caller"))for(var method:node.methods)if(method.name.equals("invoke")){%s}
                        }catch(ReflectiveOperationException failure){throw new RuntimeException(failure);}
                    }
                }
                """.formatted(mutation);
        Result result = launch(app, Map.of(
                "SubjectMixin", mixin("SubjectMixin", 1000, "@love.crysh.mixinta.anno.TypedOverwrite public final int value(){return 2;}"),
                "ParentMixin", "package fixture.mixin;@org.spongepowered.asm.mixin.Mixin(targets=\"love.crysh.exp.Parent\",remap=false)public class ParentMixin{}",
                "CallerMixin", "package fixture.mixin;@org.spongepowered.asm.mixin.Mixin(targets=\"love.crysh.exp.Caller\",remap=false)public class CallerMixin{}"),
                List.of(), Map.of("fixture.Plugin", plugin));
        result.success();
        result.contains("RESULT=" + (independent ? 9 : 2));
    }

    @ParameterizedTest
    @ValueSource(strings = {"protected-direct", "package-direct", "protected-inherited", "package-inherited",
            "protected-cross-package", "package-cross-package", "private-inherited", "public-inherited", "public-override", "nonpublic-owner"})
    void verifiesClassMethodAccessForNewDefaultsBeforePublication(String scenario) throws Exception {
        boolean direct = scenario.endsWith("direct");
        boolean nonpublicOwner = scenario.equals("nonpublic-owner");
        String basePackage = scenario.endsWith("cross-package") ? "other" : "love.crysh.exp";
        String visibility = scenario.startsWith("protected") || scenario.equals("public-override") ? "protected "
                : scenario.startsWith("package") ? "" : scenario.startsWith("private") ? "private " : "public ";
        String receiver = nonpublicOwner ? "love.crysh.exp.child.Child" : "love.crysh.exp.Child";
        String selectedOwner = direct ? "love/crysh/exp/Child" : basePackage.replace('.', '/') + "/Base";
        Map<String, String> app = new LinkedHashMap<>();
        app.put(SUBJECT, "package love.crysh.exp;public interface Subject {private int value(){return 1;}default int run(){return value();}}");
        app.put(basePackage + ".Base", "package " + basePackage + ";" + (nonpublicOwner ? "" : "public ")
                + "class Base {" + visibility + "int value(){return 7;}}");
        app.put("love.crysh.exp.Bridge", "package love.crysh.exp;public class Bridge extends " + basePackage + ".Base {}");
        app.put(receiver, "package " + (nonpublicOwner ? "love.crysh.exp.child" : "love.crysh.exp") + ";public class Child "
                + (direct ? "" : "extends " + (nonpublicOwner ? "love.crysh.exp.Bridge" : basePackage + ".Base") + " ")
                + "implements love.crysh.exp.Subject {" + (direct ? visibility + "int value(){return 7;}"
                    : scenario.equals("public-override") ? "public int value(){return 7;}" : "") + "}");
        app.put("love.crysh.exp.Main", """
                package love.crysh.exp;public class Main{public static void main(String[] args)throws Exception{
                    var phase=love.crysh.mixinta.runtime.TypedOverwriteRuntime.class.getDeclaredField("phase");phase.setAccessible(true);
                    if(!phase.get(null).toString().equals("READY"))throw new AssertionError(phase.get(null));
                    System.out.println("BUSINESS_EXECUTED");System.out.println("RESULT="+new %s().run());
                }}
                """.formatted(receiver));
        Result result = launch(app, Map.of("SubjectMixin", """
                package fixture.mixin;@org.spongepowered.asm.mixin.Mixin(targets="love.crysh.exp.Subject",remap=false)public interface SubjectMixin{
                    @love.crysh.mixinta.anno.TypedOverwrite default int value(){return 2;}
                }
                """), List.of());
        if (scenario.startsWith("protected") || scenario.startsWith("package")) {
            result.failure("DEFAULT_METHOD_ACCESS_CONFLICT", "Child.value()", "Selected class method " + selectedOwner + ".value()I",
                    "must be public", "phase=ANALYZING", "outputsPublished=false");
            assertFalse(result.log().contains("IllegalAccessError"), result.log());
        } else {
            result.success();
            result.contains("RESULT=" + (scenario.startsWith("private") ? 2 : 7));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"protected", "package", "public", "private", "abstract"})
    void checksLateDefinedClassMethodAccessForNewDefaults(String visibility) throws Exception {
        boolean abstractMethod = visibility.equals("abstract");
        boolean rejected = visibility.equals("protected") || visibility.equals("package") || abstractMethod;
        String failureCode = abstractMethod ? "DEFAULT_METHOD_ABSTRACT_CONFLICT" : "DEFAULT_METHOD_ACCESS_CONFLICT";
        String subject = "package love.crysh.exp;public interface Subject {private int value(){return 1;}default int run(){return value();}}";
        String base = "package love.crysh.exp;public class Base {" + (visibility.equals("package") ? "" : abstractMethod ? "public " : visibility + " ") + "int value(){return 7;}}";
        Path late = compile("late", Map.of(SUBJECT, subject, "love.crysh.exp.Base", base,
                "love.crysh.exp.LateChild", "package love.crysh.exp;public class LateChild extends Base implements Subject {}"), List.of());
        byte[] child = Files.readAllBytes(late.resolve("love/crysh/exp/LateChild.class"));
        String verification = rejected ? """
                try{
                    java.lang.invoke.MethodHandles.lookup().defineClass(bytes);
                    throw new AssertionError("Late non-public implementation was accepted");
                }catch(LinkageError expected){}
                var runtime=love.crysh.mixinta.runtime.TypedOverwriteRuntime.class;
                var phase=runtime.getDeclaredField("phase");phase.setAccessible(true);
                if(!phase.get(null).toString().equals("FAILED"))throw new AssertionError(phase.get(null));
                var field=runtime.getDeclaredField("failure");field.setAccessible(true);
                Object retained=field.get(null);
                var getCause=retained.getClass().getDeclaredMethod("cause");getCause.setAccessible(true);
                Throwable original=(Throwable)getCause.invoke(retained);
                if(!original.getMessage().contains("%s"))throw new AssertionError(original);
                if(!original.getMessage().contains("love/crysh/exp/Base.value()I"))throw new AssertionError(original);
                for(int attempt=0;attempt<2;attempt++){
                    try{
                        love.crysh.mixinta.runtime.TypedOverwriteRuntime.initialize();
                        throw new AssertionError("Retained failure was ignored");
                    }catch(IllegalStateException repeated){
                        if(repeated.getCause()!=original)throw new AssertionError("Cause identity changed",repeated);
                        if(!repeated.getMessage().contains("phase=READY outputsPublished=true"))throw new AssertionError(repeated);
                    }
                }
                try{
                    Class.forName("love.crysh.exp.Subject",true,Main.class.getClassLoader());
                    throw new AssertionError("Participant definition succeeded after failure");
                }catch(RuntimeException failure){
                    Throwable actual=failure;
                    while(actual!=original&&actual.getCause()!=null)actual=actual.getCause();
                    if(actual!=original)throw new AssertionError("Participant lost retained cause",failure);
                }
                if(field.get(null)!=retained)throw new AssertionError("First failure was replaced");
                System.out.println("LATE_DEFAULT_ACCESS_FAILURE_RETAINED");
                """.formatted(failureCode) : """
                var lateClass=java.lang.invoke.MethodHandles.lookup().defineClass(bytes);
                Subject receiver=(Subject)lateClass.getConstructor().newInstance();
                if(receiver.run()!=%d)throw new AssertionError(receiver.run());
                System.out.println("LATE_DEFAULT_ACCESS_SUCCEEDED");
                """.formatted(visibility.equals("private") ? 2 : 7);
        Result result = launch(Map.of(SUBJECT, subject, "love.crysh.exp.Base", abstractMethod
                ? "package love.crysh.exp;public abstract class Base {public abstract int value();}" : base, "love.crysh.exp.Main", """
                package love.crysh.exp;public class Main{public static void main(String[] args)throws Exception{
                    var initialPhase=love.crysh.mixinta.runtime.TypedOverwriteRuntime.class.getDeclaredField("phase");initialPhase.setAccessible(true);
                    if(!initialPhase.get(null).toString().equals("READY"))throw new AssertionError(initialPhase.get(null));
                    System.out.println("BUSINESS_EXECUTED");
                    try(var stream=Main.class.getClassLoader().getResourceAsStream("fixture/late.bin")){
                        byte[] bytes=stream.readAllBytes();%s
                    }
                }}
                """.formatted(verification)), Map.of("SubjectMixin", """
                package fixture.mixin;@org.spongepowered.asm.mixin.Mixin(targets="love.crysh.exp.Subject",remap=false)public interface SubjectMixin{
                    @love.crysh.mixinta.anno.TypedOverwrite default int value(){return 2;}
                }
                """), List.of(), Map.of(), Map.of("fixture/late.bin", child));
        result.success();
        result.contains(rejected ? "LATE_DEFAULT_ACCESS_FAILURE_RETAINED" : "LATE_DEFAULT_ACCESS_SUCCEEDED");
        if (rejected) result.contains(failureCode);
        assertFalse(result.log().contains("IllegalAccessError"), result.log());
    }

    @ParameterizedTest
    @ValueSource(strings = {"conflict", "class-override", "subinterface", "single-default", "abstract-source"})
    void verifiesNewInterfaceDefaultsBeforePublication(String scenario) throws Exception {
        String original = scenario.equals("abstract-source") ? "int value();" : "private int value(){return 1;}";
        String child = switch (scenario) {
            case "class-override", "abstract-source" -> "implements Subject,Other {public int value(){return 7;}}";
            case "subinterface" -> "implements Better {}";
            case "single-default" -> "implements Subject {}";
            default -> "implements Subject,Other {}";
        };
        Map<String, String> app = Map.of(
                SUBJECT, "package love.crysh.exp;public interface Subject{" + original + "}",
                "love.crysh.exp.Other", "package love.crysh.exp;public interface Other{default int value(){return 77;}}",
                "love.crysh.exp.Better", "package love.crysh.exp;public interface Better extends Subject,Other{default int value(){return 6;}}",
                "love.crysh.exp.Child", "package love.crysh.exp;public class Child " + child,
                "love.crysh.exp.Main", """
                        package love.crysh.exp;public class Main{public static void main(String[] args)throws Exception{
                            System.out.println("BUSINESS_EXECUTED");System.out.println("RESULT="+Child.class.getMethod("value").invoke(new Child()));
                        }}
                        """);
        Result result = launch(app, Map.of("SubjectMixin", """
                package fixture.mixin;@org.spongepowered.asm.mixin.Mixin(targets="love.crysh.exp.Subject",remap=false)public interface SubjectMixin{
                    @love.crysh.mixinta.anno.TypedOverwrite default int value(){return 2;}
                }
                """), List.of());
        if (scenario.equals("conflict")) result.failure("DEFAULT_METHOD_CONFLICT", "Child.value()", "outputsPublished=false");
        else {
            result.success();
            result.contains("RESULT=" + (scenario.equals("subinterface") ? 6 : scenario.equals("single-default") ? 2 : 7));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"swap", "chain", "collision"})
    void distinguishesUnsupportedIdentityReuseFromFinalCollisions(String scenario) throws Exception {
        String first = "@love.crysh.mixinta.anno.TypedOverwrite(method=\"value(I)I\")public static int value(long x){return 10;}";
        String second = scenario.equals("collision") ? "" : "@love.crysh.mixinta.anno.TypedOverwrite(method=\"value(J)I\")public static int value("
                + (scenario.equals("swap") ? "int" : "double") + " x){return 20;}";
        Result result = launch(Map.of(
                SUBJECT, "package love.crysh.exp;public class Subject{public static int value(int x){return 1;}public static int value(long x){return 2;}}",
                "love.crysh.exp.Main", "package love.crysh.exp;public class Main{public static void main(String[] args){System.out.println(\"BUSINESS_EXECUTED\");}}"),
                Map.of("SubjectMixin", mixin("SubjectMixin", 1000, first + second)), List.of());
        result.failure(scenario.equals("collision") ? "SIGNATURE_COLLISION" : "METHOD_IDENTITY_REUSE_NOT_IMPLEMENTED", "outputsPublished=false");
    }

    @ParameterizedTest
    @ValueSource(strings = {"static-argument", "uninitialized-receiver", "inherited-temporary", "inherited-handle", "inherited-condy", "initialized-alias", "null-argument"})
    void validatesReferenceVerificationAndTemporaryAliases(String scenario) throws Exception {
        boolean referenceArgument = scenario.equals("static-argument") || scenario.equals("null-argument");
        boolean instance = scenario.equals("uninitialized-receiver") || scenario.equals("initialized-alias");
        String parameters = referenceArgument ? "String value" : "";
        String body = referenceArgument ? "return Subject.value(" + (scenario.equals("null-argument") ? "null" : "\"x\"") + ");"
                : instance ? "Subject value=new Subject();Subject alias=value;return alias.value();" : "return Middle.value();";
        Map<String, String> app = new LinkedHashMap<>();
        app.put(SUBJECT, "package love.crysh.exp; public class Subject {public " + (instance ? "" : "static ") + "int value(" + parameters + "){return 1;}}");
        app.put("love.crysh.exp.Middle", "package love.crysh.exp; public class Middle extends Subject {}");
        app.put("love.crysh.exp.Caller", "package love.crysh.exp; public class Caller {public int anchor(){return 1;}public static int run(){" + body + "}}");
        app.put("love.crysh.exp.Bootstrap", """
                package love.crysh.exp; public class Bootstrap {
                    public static Object constant(java.lang.invoke.MethodHandles.Lookup lookup,String name,Class<?> type,java.lang.invoke.MethodHandle handle){return handle;}
                }
                """);
        app.put("love.crysh.exp.Main", """
                package love.crysh.exp; public class Main {public static void main(String[] args){
                    System.out.println("BUSINESS_EXECUTED");System.out.println("RESULT="+Caller.run());
                }}
                """);
        String mutation;
        if (scenario.equals("static-argument")) mutation = """
                for(var instruction:method.instructions.toArray())if(instruction instanceof org.objectweb.asm.tree.LdcInsnNode){
                    var extra=new org.objectweb.asm.tree.InsnList();
                    extra.add(new org.objectweb.asm.tree.TypeInsnNode(org.objectweb.asm.Opcodes.NEW,"java/lang/Object"));
                    extra.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.DUP));
                    extra.add(new org.objectweb.asm.tree.MethodInsnNode(org.objectweb.asm.Opcodes.INVOKESPECIAL,"java/lang/Object","<init>","()V",false));
                    method.instructions.insertBefore(instruction,extra);method.instructions.remove(instruction);
                }
                method.maxStack=2;
                """;
        else if (scenario.equals("uninitialized-receiver")) mutation = """
                for(var instruction:method.instructions.toArray())if(instruction.getOpcode()==org.objectweb.asm.Opcodes.DUP
                    ||instruction instanceof org.objectweb.asm.tree.MethodInsnNode call&&call.name.equals("<init>"))method.instructions.remove(instruction);
                """;
        else if (scenario.startsWith("inherited")) mutation = """
                try{
                    var field=love.crysh.mixinta.runtime.TypedOverwriteRuntime.class.getDeclaredField("prepared");field.setAccessible(true);
                    var prepared=(love.crysh.mixinta.analysis.PreparedOverwrites)field.get(null);
                    String staged=prepared.bindings().stream().filter(binding->binding.original().name().equals("value")).findFirst().orElseThrow().staged().name();
                    for(var instruction:method.instructions.toArray())if(instruction instanceof org.objectweb.asm.tree.MethodInsnNode call&&call.name.equals("value")){
                        if(%s){call.name=staged;continue;}
                        Object constant=new org.objectweb.asm.Handle(org.objectweb.asm.Opcodes.H_INVOKESTATIC,"love/crysh/exp/Middle",staged,"()I",false);
                        if(%s)constant=new org.objectweb.asm.ConstantDynamic("handle","Ljava/lang/invoke/MethodHandle;",
                            new org.objectweb.asm.Handle(org.objectweb.asm.Opcodes.H_INVOKESTATIC,"love/crysh/exp/Bootstrap","constant",
                                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;Ljava/lang/invoke/MethodHandle;)Ljava/lang/Object;",false),constant);
                        method.instructions.insertBefore(call,new org.objectweb.asm.tree.LdcInsnNode(constant));
                        method.instructions.set(call,new org.objectweb.asm.tree.MethodInsnNode(org.objectweb.asm.Opcodes.INVOKEVIRTUAL,"java/lang/invoke/MethodHandle","invokeExact","()I",false));
                    }
                }catch(ReflectiveOperationException failure){throw new RuntimeException(failure);}
                """.formatted(scenario.equals("inherited-temporary"), scenario.equals("inherited-condy"));
        else mutation = "";
        String plugin = """
                package fixture; public class Plugin implements org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin {
                    public void onLoad(String name){}
                    public String getRefMapperConfig(){return null;}
                    public boolean shouldApplyMixin(String target,String mixin){return true;}
                    public void acceptTargets(java.util.Set<String> own,java.util.Set<String> other){}
                    public java.util.List<String> getMixins(){return null;}
                    public void preApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){}
                    public void postApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){
                        if(!node.name.equals("love/crysh/exp/Caller"))return;
                        for(var method:node.methods)if(method.name.equals("run")){%s}
                    }
                }
                """.formatted(mutation);
        Result result = launch(app, Map.of("SubjectMixin", mixin("SubjectMixin", 1000,
                "@love.crysh.mixinta.anno.TypedOverwrite public " + (instance ? "final " : "static ") + "int value(" + parameters + "){return 2;}"),
                "CallerMixin", "package fixture.mixin;@org.spongepowered.asm.mixin.Mixin(targets=\"love.crysh.exp.Caller\",remap=false)public class CallerMixin{@love.crysh.mixinta.anno.TypedOverwrite public final int anchor(){return 2;}}"),
                List.of(), Map.of("fixture.Plugin", plugin));
        if (scenario.equals("static-argument") || scenario.equals("uninitialized-receiver")) result.failure("INVALID_CALLER_BYTECODE", "Caller.run()", "outputsPublished=false");
        else {
            result.success();
            result.contains("RESULT=2");
        }
        assertFalse(result.log().contains("NoSuchMethodError"), result.log());
        assertFalse(result.log().contains("Caused by: java.lang.VerifyError"), result.log());
    }

    @ParameterizedTest
    @ValueSource(strings = {"special-invalid", "special-valid", "special-inherited", "interface-static", "interface-handle", "interface-condy", "interface-valid", "virtual-object", "virtual-valid"})
    void validatesInvocationSemanticsBeforePublication(String scenario) throws Exception {
        Map<String, String> app = new LinkedHashMap<>();
        Map<String, String> mixins = new LinkedHashMap<>();
        Map<String, String> helpers = new LinkedHashMap<>();
        String mutation;
        String entry;
        if (scenario.startsWith("special")) {
            app.put("love.crysh.exp.Pos", "package love.crysh.exp;public record Pos(long value){public long asLong(){return value;}}");
            app.put("love.crysh.exp.A", "package love.crysh.exp;public class A{public java.util.Queue<Long> make(){var q=new java.util.ArrayDeque<Long>();q.add(new Pos(12).asLong());return q;}}");
            app.put("love.crysh.exp.B", "package love.crysh.exp;public class B extends A{" + (scenario.equals("special-inherited") ? "" : """
                    public java.util.Queue<Long> make(){var q=new java.util.ArrayDeque<Long>();q.add(%s);return q;}
                    """.formatted(scenario.equals("special-valid") ? "new Pos(42).asLong()" : "42L")) + "}");
            app.put("love.crysh.exp.Caller", "package love.crysh.exp;public class Caller extends B{public int run(){return Subject.lookup(super.make().poll());}}");
            app.put(SUBJECT, "package love.crysh.exp;public class Subject{public static int lookup(long value){return (int)value;}}");
            mixins.put("SubjectMixin", mixin("SubjectMixin", 1000, """
                    @love.crysh.mixinta.anno.TypedOverwrite(method="lookup(J)I")
                    public static int lookup(love.crysh.exp.Pos value){return (int)value.value();}
                    @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,method="love.crysh.exp.Pos.asLong()J")
                    private static love.crysh.exp.Pos keep(love.crysh.exp.Pos value){return value;}
                    @love.crysh.mixinta.anno.TypeRule(love.crysh.mixinta.anno.TypeRule.Kind.READ)
                    private static love.crysh.exp.Pos read(love.crysh.exp.Pos value){return java.util.Objects.requireNonNull(value);}
                    """));
            mixins.put("AMixin", """
                    package fixture.mixin;@org.spongepowered.asm.mixin.Mixin(targets="love.crysh.exp.A",remap=false)public class AMixin{
                        @love.crysh.mixinta.anno.TypedOverwrite public java.util.Queue<Long> make(){
                            var q=new java.util.ArrayDeque<Long>();q.add(new love.crysh.exp.Pos(12).asLong());return q;
                        }
                    }
                    """);
            mixins.put("CallerMixin", "package fixture.mixin;@org.spongepowered.asm.mixin.Mixin(targets=\"love.crysh.exp.Caller\",remap=false)public class CallerMixin{}");
            mutation = "for(var instruction:method.instructions)if(instruction instanceof org.objectweb.asm.tree.MethodInsnNode call&&call.name.equals(\"make\"))call.owner=\"love/crysh/exp/A\";";
            entry = "new Caller().run()";
        } else if (scenario.startsWith("interface")) {
            app.put(SUBJECT, "package love.crysh.exp;public interface Subject{static int value(){return 1;}}");
            app.put("love.crysh.exp.Middle", "package love.crysh.exp;public interface Middle extends Subject{}");
            app.put("love.crysh.exp.Caller", "package love.crysh.exp;public class Caller{public int anchor(){return 1;}public static int run(){return Subject.value();}}");
            mixins.put("SubjectMixin", "package fixture.mixin;@org.spongepowered.asm.mixin.Mixin(targets=\"love.crysh.exp.Subject\",remap=false)public interface SubjectMixin{@love.crysh.mixinta.anno.TypedOverwrite static int value(){return 2;}}");
            mixins.put("CallerMixin", "package fixture.mixin;@org.spongepowered.asm.mixin.Mixin(targets=\"love.crysh.exp.Caller\",remap=false)public class CallerMixin{@love.crysh.mixinta.anno.TypedOverwrite public final int anchor(){return 2;}}");
            if (scenario.equals("interface-handle") || scenario.equals("interface-condy")) {
                mutation = """
                        Object constant=new org.objectweb.asm.Handle(org.objectweb.asm.Opcodes.H_INVOKESTATIC,"love/crysh/exp/Middle","value","()I",true);
                        if(%s)constant=new org.objectweb.asm.ConstantDynamic("nested","Ljava/lang/Object;",
                            new org.objectweb.asm.Handle(org.objectweb.asm.Opcodes.H_INVOKESTATIC,"java/lang/invoke/ConstantBootstraps","nullConstant",
                                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;",false),constant);
                        var extra=new org.objectweb.asm.tree.InsnList();extra.add(new org.objectweb.asm.tree.LdcInsnNode(constant));
                        extra.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.POP));method.instructions.insert(extra);
                        """.formatted(scenario.equals("interface-condy"));
            } else mutation = scenario.equals("interface-valid") ? "" : "for(var instruction:method.instructions)if(instruction instanceof org.objectweb.asm.tree.MethodInsnNode call&&call.name.equals(\"value\"))call.owner=\"love/crysh/exp/Middle\";";
            entry = "Caller.run()";
        } else {
            app.put(SUBJECT, "package love.crysh.exp;public class Subject{public int value(){return 1;}}");
            app.put("love.crysh.exp.Caller", "package love.crysh.exp;public class Caller{public static int run(){return new Subject().value();}}");
            mixins.put("SubjectMixin", mixin("SubjectMixin", 1000, "@love.crysh.mixinta.anno.TypedOverwrite public final int value(){return 2;}"));
            mixins.put("CallerMixin", "package fixture.mixin;@org.spongepowered.asm.mixin.Mixin(targets=\"love.crysh.exp.Caller\",remap=false)public class CallerMixin{}");
            mutation = scenario.equals("virtual-valid") ? "" : "for(var instruction:method.instructions){if(instruction instanceof org.objectweb.asm.tree.TypeInsnNode type&&type.getOpcode()==org.objectweb.asm.Opcodes.NEW)type.desc=\"java/lang/Object\";if(instruction instanceof org.objectweb.asm.tree.MethodInsnNode call&&call.name.equals(\"<init>\"))call.owner=\"java/lang/Object\";}";
            entry = "Caller.run()";
        }
        app.put("love.crysh.exp.Main", """
                package love.crysh.exp;public class Main{public static void main(String[] args){
                    System.out.println("BUSINESS_EXECUTED");System.out.println("RESULT="+%s);
                }}
                """.formatted(entry));
        helpers.put("fixture.Plugin", """
                package fixture;public class Plugin implements org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin{
                    public void onLoad(String name){}
                    public String getRefMapperConfig(){return null;}
                    public boolean shouldApplyMixin(String target,String mixin){return true;}
                    public void acceptTargets(java.util.Set<String> own,java.util.Set<String> other){}
                    public java.util.List<String> getMixins(){return null;}
                    public void preApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){}
                    public void postApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){
                        if(!node.name.equals("love/crysh/exp/Caller"))return;
                        for(var method:node.methods)if(method.name.equals("run")){%s}
                    }
                }
                """.formatted(mutation));
        Result result = launch(app, mixins, List.of(), helpers);
        if (scenario.equals("special-invalid")) {
            result.failure("MISSING_PRODUCER_RULE", "B.make()", "outputsPublished=false");
        } else if (scenario.equals("virtual-object")) {
            result.failure("INVALID_CALLER_BYTECODE", "Caller.run()", "outputsPublished=false");
        } else if (scenario.startsWith("interface") && !scenario.equals("interface-valid")) {
            result.failure("INVALID_INVOCATION_FORM", "Middle.value()I", "outputsPublished=false");
        } else {
            result.success();
            result.contains("RESULT=" + (scenario.equals("special-valid") ? 42 : scenario.equals("special-inherited") ? 12 : 2));
        }
        assertFalse(result.log().contains("ClassCastException"), result.log());
        assertFalse(result.log().contains("NoSuchMethodError"), result.log());
        assertFalse(result.log().contains("VerifyError"), result.log());
    }

    @ParameterizedTest
    @ValueSource(strings = {"primitive", "reference", "hidden-overload"})
    void usesAccessibleInheritedOwnersForMigratedMethods(String scenario) throws Exception {
        boolean reference = scenario.equals("reference");
        Map<String, String> app = Map.of(
                "love.crysh.exp.Parent", "package love.crysh.exp; class Parent {public static int value("
                        + (reference ? "long" : "int") + " x){return (int)x;}}",
                SUBJECT, "package love.crysh.exp; public class Subject extends Parent {"
                        + (scenario.equals("hidden-overload") ? "public static int value(double x){return 99;}" : "") + "}",
                "love.crysh.exp.Pos", "package love.crysh.exp; public record Pos(long value){public long asLong(){return value;}}",
                "caller.Caller", "package caller; public class Caller {public static int run(){return love.crysh.exp.Subject.value("
                        + (reference ? "new love.crysh.exp.Pos(3).asLong()" : "3") + ");}}",
                "love.crysh.exp.Main", """
                        package love.crysh.exp; public class Main {public static void main(String[] args){
                            System.out.println("BUSINESS_EXECUTED");
                            System.out.println("RESULT="+caller.Caller.run());
                        }}
                        """);
        String mixin = """
                package fixture.mixin;
                @org.spongepowered.asm.mixin.Mixin(targets="love.crysh.exp.Parent", remap=false)
                public class ParentMixin {
                    @love.crysh.mixinta.anno.TypedOverwrite(method="value(%s)I")
                    public static int value(%s x){return %s+1;}
                }
                """.formatted(reference ? "J" : "I",
                        reference ? "love.crysh.exp.Pos" : "double", reference ? "(int)x.value()" : "(int)x");
        Map<String, String> mixins = new LinkedHashMap<>();
        mixins.put("ParentMixin", mixin);
        if (reference) mixins.put("PosMixin", """
                package fixture.mixin;
                @org.spongepowered.asm.mixin.Mixin(targets="love.crysh.exp.Pos",remap=false)
                public class PosMixin {
                    @love.crysh.mixinta.anno.TypedOverwrite(method="asLong()J")
                    public love.crysh.exp.Pos asLong(){return (love.crysh.exp.Pos)(Object)this;}
                }
                """);
        Result result = launch(app, mixins, List.of());
        if (scenario.equals("hidden-overload")) {
            result.failure("INVALID_INVOCATION_FORM", "inaccessible owner love/crysh/exp/Parent", "Caller.run()", "outputsPublished=false");
        } else {
            result.success();
            result.contains("RESULT=4");
        }
        assertFalse(result.log().contains("IllegalAccessError"), result.log());
    }

    @ParameterizedTest
    @ValueSource(strings = {"unrelated", "receiver", "handle", "condy", "indirect-interface", "super", "direct-interface"})
    void validatesSpecialInvocationContextsBeforePublication(String scenario) throws Exception {
        boolean isInterface = scenario.endsWith("interface");
        boolean legal = scenario.equals("super") || scenario.equals("direct-interface");
        Map<String, String> app = new LinkedHashMap<>();
        app.put(SUBJECT, "package love.crysh.exp; public " + (isInterface ? "interface" : "class") + " Subject {"
                + (isInterface ? "default" : "public") + " int value(){return 1;}}");
        app.put("love.crysh.exp.Middle", "package love.crysh.exp; public interface Middle extends "
                + (isInterface ? "Subject" : "java.io.Serializable") + " {}");
        String inheritance = isInterface ? "implements " + (legal ? "Subject" : "Middle")
                : scenario.equals("receiver") || legal ? "extends Subject" : "";
        String body = legal ? (isInterface ? "Subject.super" : "super") + ".value()"
                : "new " + (isInterface ? "Caller" : "Subject") + "().value()";
        app.put("love.crysh.exp.Caller", "package love.crysh.exp; public class Caller " + inheritance + " {"
                + "public int anchor(){return 1;} public int invoke(){return " + body + ";}"
                + "public static int run(){return new Caller().invoke();}}");
        app.put("love.crysh.exp.Main", """
                package love.crysh.exp; public class Main {public static void main(String[] args){
                    System.out.println("BUSINESS_EXECUTED");
                    System.out.println("RESULT="+Caller.run());
                }}
                """);
        String callerMixin = """
                package fixture.mixin; @org.spongepowered.asm.mixin.Mixin(targets="love.crysh.exp.Caller", remap=false)
                public class CallerMixin {
                    @love.crysh.mixinta.anno.TypedOverwrite public final int anchor(){return 2;}
                }
                """;
        String plugin = """
                package fixture; public class Plugin implements org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin {
                    public void onLoad(String name){}
                    public String getRefMapperConfig(){return null;}
                    public boolean shouldApplyMixin(String target,String mixin){return true;}
                    public void acceptTargets(java.util.Set<String> own,java.util.Set<String> other){}
                    public java.util.List<String> getMixins(){return null;}
                    public void preApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){}
                    public void postApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){
                        if(!node.name.equals("love/crysh/exp/Caller") || %s)return;
                        for(var method:node.methods)if(method.name.equals("invoke")){
                            if(%s){
                                Object constant=new org.objectweb.asm.Handle(org.objectweb.asm.Opcodes.H_INVOKESPECIAL,
                                        "love/crysh/exp/Subject","value","()I",false);
                                if(%s)constant=new org.objectweb.asm.ConstantDynamic("nested","Ljava/lang/Object;",
                                        new org.objectweb.asm.Handle(org.objectweb.asm.Opcodes.H_INVOKESTATIC,
                                                "java/lang/invoke/ConstantBootstraps","nullConstant",
                                                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;",false),constant);
                                var extra=new org.objectweb.asm.tree.InsnList();
                                extra.add(new org.objectweb.asm.tree.LdcInsnNode(constant));
                                extra.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.POP));
                                method.instructions.insert(extra);
                            }else{
                                for(var instruction:method.instructions)if(instruction instanceof org.objectweb.asm.tree.MethodInsnNode call && call.name.equals("value")){
                                    call.owner="love/crysh/exp/Subject";
                                    call.setOpcode(org.objectweb.asm.Opcodes.INVOKESPECIAL);
                                    call.itf=%s;
                                }
                            }
                        }
                    }
                }
                """.formatted(legal, scenario.equals("handle") || scenario.equals("condy"), scenario.equals("condy"), isInterface);
        String subjectMixin = mixin("SubjectMixin", 1000,
                "@love.crysh.mixinta.anno.TypedOverwrite public " + (isInterface ? "default " : "") + "int value(){return 2;}");
        if (isInterface) subjectMixin = subjectMixin.replace("public class SubjectMixin", "public interface SubjectMixin");
        Result result = launch(app, Map.of("SubjectMixin", subjectMixin, "CallerMixin", callerMixin),
                List.of(), Map.of("fixture.Plugin", plugin));
        if (legal) {
            result.success();
            result.contains("RESULT=2");
        } else {
            result.failure("INVALID_INVOCATION_FORM", "invokespecial", "Caller.invoke()", "outputsPublished=false");
        }
        assertFalse(result.log().contains("VerifyError"), result.log());
    }

    @Test
    void rejectsNewFinalWithAnExistingSubclassOverrideBeforePublication() throws Exception {
        Result result = launch(Map.of(
                SUBJECT, "package love.crysh.exp; public class Subject {public int value(){return 1;}}",
                "love.crysh.exp.Child", "package love.crysh.exp; public class Child extends Subject {public int value(){return 3;}}",
                "love.crysh.exp.Main", """
                        package love.crysh.exp; public class Main {public static void main(String[] args){
                            System.out.println("BUSINESS_EXECUTED");
                            System.out.println("RESULT="+new Child().value());
                        }}
                        """), Map.of("SubjectMixin", mixin("SubjectMixin", 1000,
                "@love.crysh.mixinta.anno.TypedOverwrite public final int value(){return 2;}")), List.of());
        result.failure("FINAL_OVERRIDE_CONFLICT", "Child.value()", "love/crysh/exp/Subject.value()I");
        assertFalse(result.log().contains("IncompatibleClassChangeError"), result.log());
    }

    @Test
    void protectsNewFinalFromLateDefinedSubclassOverrides() throws Exception {
        Path late = compile("late", Map.of(SUBJECT,
                "package love.crysh.exp; public class Subject {public int value(){return 1;}}",
                "love.crysh.exp.LateChild", "package love.crysh.exp; public class LateChild extends Subject {public int value(){return 3;}}"), List.of());
        byte[] child = Files.readAllBytes(late.resolve("love/crysh/exp/LateChild.class"));
        Result result = launch(Map.of(SUBJECT, "package love.crysh.exp; public class Subject {public int value(){return 1;}}",
                "love.crysh.exp.Main", """
                        package love.crysh.exp; public class Main {public static void main(String[] args)throws Exception{
                            System.out.println("BUSINESS_EXECUTED");
                            if(new Subject().value()!=2)throw new AssertionError("Wrong overwritten result");
                            if(!java.lang.reflect.Modifier.isFinal(Subject.class.getMethod("value").getModifiers()))throw new AssertionError("Lost final");
                            try(var stream=Main.class.getClassLoader().getResourceAsStream("fixture/late.bin")){
                                try{
                                    java.lang.invoke.MethodHandles.lookup().defineClass(stream.readAllBytes());
                                    throw new AssertionError("Late override was accepted");
                                }catch(LinkageError expected){}
                            }
                            var runtime=love.crysh.mixinta.runtime.TypedOverwriteRuntime.class;
                            var field=runtime.getDeclaredField("failure");field.setAccessible(true);
                            Object failure=field.get(null);
                            var getCause=failure.getClass().getDeclaredMethod("cause");getCause.setAccessible(true);
                            Throwable original=(Throwable)getCause.invoke(failure);
                            if(!original.getMessage().contains("FINAL_OVERRIDE_CONFLICT"))throw new AssertionError(original);
                            try{
                                love.crysh.mixinta.runtime.TypedOverwriteRuntime.initialize();
                                throw new AssertionError("Retained failure was ignored");
                            }catch(IllegalStateException expected){
                                if(expected.getCause()!=original)throw new AssertionError("Cause identity changed",expected);
                            }
                            System.out.println("LATE_FINAL_OVERRIDE_REJECTED_AND_RETAINED");
                        }}
                        """), Map.of("SubjectMixin", mixin("SubjectMixin", 1000,
                "@love.crysh.mixinta.anno.TypedOverwrite public final int value(){return 2;}")),
                List.of(), Map.of(), Map.of("fixture/late.bin", child));
        result.success();
        result.contains("LATE_FINAL_OVERRIDE_REJECTED_AND_RETAINED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"unchanged", "primitive", "handle"})
    void rejectsWrongInvocationFormsAfterOrdinaryMixin(String scenario) throws Exception {
        String plugin = """
                package fixture; public class Plugin implements org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin {
                    public void onLoad(String name){}
                    public String getRefMapperConfig(){return null;}
                    public boolean shouldApplyMixin(String target,String mixin){return true;}
                    public void acceptTargets(java.util.Set<String> own,java.util.Set<String> other){}
                    public java.util.List<String> getMixins(){return null;}
                    public void preApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){}
                    public void postApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){
                        for(var method:node.methods)if(method.name.equals("run")){
                            if(%s){
                                var extra=new org.objectweb.asm.tree.InsnList();
                                extra.add(new org.objectweb.asm.tree.LdcInsnNode(new org.objectweb.asm.Handle(
                                        org.objectweb.asm.Opcodes.H_INVOKEVIRTUAL,node.name,"value","(I)I",false)));
                                extra.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.POP));
                                method.instructions.insert(extra);
                            }else{
                                for(var instruction:method.instructions.toArray()){
                                    if(instruction.getOpcode()==org.objectweb.asm.Opcodes.POP)method.instructions.remove(instruction);
                                    if(instruction instanceof org.objectweb.asm.tree.MethodInsnNode call&&call.name.equals("value")){
                                        call.setOpcode(org.objectweb.asm.Opcodes.INVOKEVIRTUAL);
                                    }
                                }
                            }
                            System.out.println("PLUGIN_CHANGED_INVOCATION_FORM");
                        }
                    }
                }
                """.formatted(scenario.equals("handle"));
        Result result = launch(Map.of(SUBJECT, """
                package love.crysh.exp; public class Subject {
                    public static int value(int x){return x;}
                    public static int run(){return new Subject().value(3);}
                }
                """, "love.crysh.exp.Main", """
                package love.crysh.exp; public class Main {public static void main(String[] args){
                    System.out.println("BUSINESS_EXECUTED"); System.out.println(Subject.run());
                }}
                """), Map.of("SubjectMixin", mixin("SubjectMixin", 1000,
                "@love.crysh.mixinta.anno.TypedOverwrite public static int value("
                        + (scenario.equals("unchanged") ? "int" : "double") + " x){return (int)x+1;}")),
                List.of(), Map.of("fixture.Plugin", plugin));
        result.failure("PLUGIN_CHANGED_INVOCATION_FORM", "INVALID_INVOCATION_FORM", "static/instance mismatch");
    }

    @ParameterizedTest
    @ValueSource(strings = {"transform", "bytes", "node"})
    void reusesClassesGeneratedBeforeBatchCaptureAcrossNormalApis(String scenario) throws Exception {
        String plugin = """
                package fixture; public class Plugin implements org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin {
                    public void onLoad(String name){}
                    public String getRefMapperConfig(){return null;}
                    public boolean shouldApplyMixin(String target,String mixin){return true;}
                    public void acceptTargets(java.util.Set<String> own,java.util.Set<String> other){}
                    public java.util.List<String> getMixins(){return null;}
                    public void preApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){}
                    public void postApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo owner){
                        try{
                            var environment=org.spongepowered.asm.mixin.MixinEnvironment.getCurrentEnvironment();
                            var transformer=(org.spongepowered.asm.mixin.transformer.IMixinTransformer)environment.getActiveTransformer();
                            var registry=transformer.getExtensions().getSyntheticClassRegistry();
                            var classes=registry.getClass().getDeclaredField("classes");classes.setAccessible(true);
                            for(Object value:java.util.List.copyOf(((java.util.Map<?,?>)classes.get(registry)).values())){
                                var info=(org.spongepowered.asm.service.ISyntheticClassInfo)value;
                                if(info.getMixin()==null||!info.getMixin().getClassName().equals(owner.getClassName()))continue;
                                String api="%s";
                                if(api.equals("node")){
                                    var generated=new org.objectweb.asm.tree.ClassNode();
                                    if(!transformer.generateClass(environment,info.getClassName(),generated))throw new AssertionError("Missing node");
                                    generated.methods.clear();
                                    generated=new org.objectweb.asm.tree.ClassNode();
                                    if(!transformer.generateClass(environment,info.getClassName(),generated)||generated.methods.isEmpty())throw new AssertionError("Mutated cache");
                                }else{
                                    byte[] first=api.equals("transform")?transformer.transformClassBytes(info.getClassName(),info.getClassName(),null)
                                            :transformer.generateClass(environment,info.getClassName());
                                    if(first==null)throw new AssertionError("Missing bytes");
                                    byte[] expected=first.clone();first[0]=0;
                                    byte[] repeated=transformer.generateClass(environment,info.getClassName());
                                    if(!java.util.Arrays.equals(expected,repeated))throw new AssertionError("Mutated byte cache");
                                }
                                var count=value.getClass().getDeclaredField("loadCounter");count.setAccessible(true);
                                if(count.getInt(value)!=1)throw new AssertionError("Repeated plugin generation "+count.getInt(value));
                                System.out.println("PLUGIN_GENERATION_COUNT="+count.getInt(value));
                            }
                        }catch(ReflectiveOperationException failure){throw new RuntimeException(failure);}
                    }
                }
                """.formatted(scenario);
        Result result = launch(Map.of(SUBJECT, "package love.crysh.exp; public class Subject {public static int value(){return 1;}}",
                "love.crysh.exp.Main", """
                        package love.crysh.exp; public class Main {public static void main(String[] args)throws Exception{
                            System.out.println("BUSINESS_EXECUTED");
                            System.out.println("RESULT="+Subject.class.getMethod("generated").invoke(new Subject()));
                            var transformer=(org.spongepowered.asm.mixin.transformer.IMixinTransformer)
                                    org.spongepowered.asm.mixin.MixinEnvironment.getCurrentEnvironment().getActiveTransformer();
                            var registry=transformer.getExtensions().getSyntheticClassRegistry();
                            var classes=registry.getClass().getDeclaredField("classes");classes.setAccessible(true);
                            for(Object value:((java.util.Map<?,?>)classes.get(registry)).values()){
                                var info=(org.spongepowered.asm.service.ISyntheticClassInfo)value;
                                if(info.getMixin()==null||!info.getMixin().getClassName().equals("fixture.mixin.SubjectMixin"))continue;
                                var generated=new org.objectweb.asm.tree.ClassNode();
                                if(!transformer.generateClass(org.spongepowered.asm.mixin.MixinEnvironment.getCurrentEnvironment(),info.getClassName(),generated))throw new AssertionError("Missing published node");
                                var count=value.getClass().getDeclaredField("loadCounter");count.setAccessible(true);
                                if(count.getInt(value)!=1)throw new AssertionError("Repeated final generation "+count.getInt(value));
                                System.out.println("FINAL_GENERATION_COUNT="+count.getInt(value));
                            }
                        }}
                        """), Map.of("SubjectMixin", mixin("SubjectMixin", 1000, """
                @love.crysh.mixinta.anno.TypedOverwrite public static int value(){return 2;}
                public int generated(){return new java.util.function.IntSupplier(){public int getAsInt(){return 7;}}.getAsInt();}
                """)), List.of(), Map.of("fixture.Plugin", plugin));
        result.success();
        result.contains("PLUGIN_GENERATION_COUNT=1", "RESULT=7", "FINAL_GENERATION_COUNT=1");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesMergedImplementationBehaviorFlags(boolean initiallySynchronized) throws Exception {
        Map<String, String> app = Map.of(SUBJECT,
                "package love.crysh.exp; public class Subject{public static final int value(){return 1;}}",
                "love.crysh.exp.Main", """
                        package love.crysh.exp; public class Main {
                            public static void main(String[] args)throws Exception {
                                System.out.println("BUSINESS_EXECUTED");
                                System.out.println("RESULT="+Subject.value());
                                var method=Subject.class.getDeclaredMethod("value");
                                System.out.println("SYNCHRONIZED="+java.lang.reflect.Modifier.isSynchronized(method.getModifiers()));
                                if(!java.lang.reflect.Modifier.isFinal(method.getModifiers()))throw new AssertionError("Lost target final");
                                if(method.isSynthetic())throw new AssertionError("Temporary synthetic remains");
                            }
                        }
                        """);
        String plugin = """
                package fixture;
                public class Plugin implements org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin {
                    public void onLoad(String name){}
                    public String getRefMapperConfig(){return null;}
                    public boolean shouldApplyMixin(String target,String mixin){return true;}
                    public void acceptTargets(java.util.Set<String> own,java.util.Set<String> other){}
                    public java.util.List<String> getMixins(){return null;}
                    public void preApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){}
                    public void postApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){
                        for(var method:node.methods)if(method.name.startsWith("mixinta$overwrite$")){
                            method.access^=org.objectweb.asm.Opcodes.ACC_SYNCHRONIZED;
                            System.out.println("PLUGIN_SYNCHRONIZED="+((method.access&org.objectweb.asm.Opcodes.ACC_SYNCHRONIZED)!=0));
                        }
                    }
                }
                """;
        Result result = launch(app, Map.of("SubjectMixin", mixin("SubjectMixin", 1000,
                "@love.crysh.mixinta.anno.TypedOverwrite public static " + (initiallySynchronized ? "synchronized " : "")
                        + "int value(){return 2;}")), List.of(), Map.of("fixture.Plugin", plugin));
        result.success();
        result.contains("RESULT=2", "PLUGIN_SYNCHRONIZED=" + !initiallySynchronized, "\nSYNCHRONIZED=" + !initiallySynchronized);
    }

    @Test
    void rejectsMetadataRenameBetweenValidationAndApplication() throws Exception {
        String plugin = """
                package fixture;
                public class Plugin implements org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin {
                    public void onLoad(String name){
                        var environment=org.spongepowered.asm.mixin.MixinEnvironment.getCurrentEnvironment();
                        var transformer=(org.spongepowered.asm.mixin.transformer.IMixinTransformer)environment.getActiveTransformer();
                        var extensions=(org.spongepowered.asm.mixin.transformer.ext.Extensions)transformer.getExtensions();
                        extensions.add(new org.spongepowered.asm.mixin.transformer.ext.IExtension(){
                            public boolean checkActive(org.spongepowered.asm.mixin.MixinEnvironment env){return true;}
                            public void preApply(org.spongepowered.asm.mixin.transformer.ext.ITargetClassContext context){
                                if(!context.getClassNode().name.equals("love/crysh/exp/Subject"))return;
                                var metadata=org.spongepowered.asm.mixin.transformer.ClassInfo.forName("fixture/mixin/SubjectMixin");
                                var member=metadata.findMethod("div","(II)I",15);
                                if(!member.getName().startsWith("mixinta$overwrite$"))throw new AssertionError("Missing validation projection");
                                member.renameTo("external$name");
                                System.out.println("METADATA_RENAMED_BEFORE_APPLICATION");
                            }
                            public void postApply(org.spongepowered.asm.mixin.transformer.ext.ITargetClassContext context){}
                            public void export(org.spongepowered.asm.mixin.MixinEnvironment env,String name,boolean force,org.objectweb.asm.tree.ClassNode node){}
                        });
                    }
                    public String getRefMapperConfig(){return null;}
                    public boolean shouldApplyMixin(String target,String mixin){return true;}
                    public void acceptTargets(java.util.Set<String> own,java.util.Set<String> other){}
                    public java.util.List<String> getMixins(){return null;}
                    public void preApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){}
                    public void postApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){}
                }
                """;
        Result result = launch(application("public static int div(int a,int b){return a/b;}",
                "System.out.println(Caller.run());"), Map.of("SubjectMixin", mixin("SubjectMixin", 1000,
                TYPED + " public static int div(int a,int b){return a-b;}")), List.of(), Map.of("fixture.Plugin", plugin));
        result.failure("METADATA_RENAMED_BEFORE_APPLICATION", "DECLARATION_CURRENT_IDENTITY_CHANGED", "actual=external$name");
    }

    @ParameterizedTest
    @ValueSource(strings = {"nest", "invocation", "virtual-receiver", "static-argument", "uninitialized-receiver", "default-conflict",
            "default-access-protected", "default-access-package", "default-abstract"})
    void retainsLateGeneratedDefinitionFailuresAndRejectsFurtherParticipants(String scenario) throws Exception {
        boolean defaultConflict = scenario.equals("default-conflict");
        boolean defaultAccess = scenario.startsWith("default-access");
        boolean defaultAbstract = scenario.equals("default-abstract");
        boolean interfaceTarget = defaultConflict || defaultAccess || defaultAbstract;
        String failureCode = defaultAbstract ? "DEFAULT_METHOD_ABSTRACT_CONFLICT" : defaultAccess ? "DEFAULT_METHOD_ACCESS_CONFLICT"
                : defaultConflict ? "DEFAULT_METHOD_CONFLICT" : "GENERATED_NORMALIZATION_FAILED";
        boolean instance = scenario.equals("virtual-receiver") || scenario.equals("uninitialized-receiver");
        boolean argument = scenario.equals("static-argument");
        String parameter = argument ? "String value" : "";
        Map<String, String> app = Map.of(SUBJECT,
                interfaceTarget ? "package love.crysh.exp;public interface Subject{private int value(){return 1;}}"
                        : "package love.crysh.exp; public class Subject{public " + (instance ? "" : "static ") + "int value(" + parameter + "){return 1;}}",
                "love.crysh.exp.Other", "package love.crysh.exp;public interface Other{default int value(){return 77;}}",
                "love.crysh.exp.Base", defaultAbstract ? "package love.crysh.exp;public abstract class Base {public abstract int value();}"
                        : "package love.crysh.exp;public class Base {"
                        + (scenario.equals("default-access-package") ? "" : "protected ") + "int value(){return 7;}}",
                "love.crysh.exp.Main", """
                        package love.crysh.exp;
                        public class Main {
                            public static void main(String[] args)throws Exception {
                                System.out.println("BUSINESS_EXECUTED");
                                var transformer=(org.spongepowered.asm.mixin.transformer.IMixinTransformer)
                                        org.spongepowered.asm.mixin.MixinEnvironment.getCurrentEnvironment().getActiveTransformer();
                                var extensions=(org.spongepowered.asm.mixin.transformer.ext.Extensions)transformer.getExtensions();
                                var registry=extensions.getSyntheticClassRegistry();
                                var register=registry.getClass().getDeclaredMethod("registerSyntheticClass",org.spongepowered.asm.service.ISyntheticClassInfo.class);
                                register.setAccessible(true);
                                register.invoke(registry,new org.spongepowered.asm.service.ISyntheticClassInfo(){
                                    public org.spongepowered.asm.mixin.extensibility.IMixinInfo getMixin(){return null;}
                                    public String getName(){return "love/crysh/exp/GeneratedLate";}
                                    public String getClassName(){return "love.crysh.exp.GeneratedLate";}
                                    public boolean isLoaded(){return false;}
                                });
                                extensions.add(new org.spongepowered.asm.mixin.transformer.ext.IClassGenerator(){
                                    public String getName(){return "late-test-generator";}
                                    public boolean generate(String name,org.objectweb.asm.tree.ClassNode node){
                                        if(!name.equals("love.crysh.exp.GeneratedLate"))return false;
                                        node.version=org.objectweb.asm.Opcodes.V25;
                                        node.access=org.objectweb.asm.Opcodes.ACC_PUBLIC|org.objectweb.asm.Opcodes.ACC_SUPER;
                                        node.name="love/crysh/exp/GeneratedLate";
                                        node.superName="%s";
                                        if(%s){
                                            node.interfaces.add("love/crysh/exp/Subject");
                                            if(%s)node.interfaces.add("love/crysh/exp/Other");
                                        }else if(%s){
                                            node.nestHostClass="love/crysh/exp/Subject";
                                        }else{
                                            var method=new org.objectweb.asm.tree.MethodNode(org.objectweb.asm.Opcodes.ACC_PUBLIC|org.objectweb.asm.Opcodes.ACC_STATIC,
                                                    "run","()I",null,null);
                                            if(%s){
                                                method.instructions.add(new org.objectweb.asm.tree.TypeInsnNode(org.objectweb.asm.Opcodes.NEW,"%s"));
                                                if(%s){
                                                    method.instructions.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.DUP));
                                                    method.instructions.add(new org.objectweb.asm.tree.MethodInsnNode(org.objectweb.asm.Opcodes.INVOKESPECIAL,"java/lang/Object","<init>","()V",false));
                                                }
                                            }else method.instructions.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.ACONST_NULL));
                                            method.instructions.add(new org.objectweb.asm.tree.MethodInsnNode(org.objectweb.asm.Opcodes.%s,
                                                    "love/crysh/exp/Subject","value","%s",false));
                                            method.instructions.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.IRETURN));
                                            method.maxStack=2;
                                            node.methods.add(method);
                                        }
                                        return true;
                                    }
                                });
                                try {
                                    Class.forName("love.crysh.exp.GeneratedLate",true,Main.class.getClassLoader());
                                    throw new AssertionError("Generated definition succeeded");
                                } catch(LinkageError expected){}
                                var runtime=love.crysh.mixinta.runtime.TypedOverwriteRuntime.class;
                                var phase=runtime.getDeclaredField("phase");phase.setAccessible(true);
                                if(!phase.get(null).toString().equals("FAILED"))throw new AssertionError(phase.get(null));
                                var failure=runtime.getDeclaredField("failure");failure.setAccessible(true);
                                Object retained=failure.get(null);
                                var cause=retained.getClass().getDeclaredMethod("cause");cause.setAccessible(true);
                                Throwable original=(Throwable)cause.invoke(retained);
                                if(!original.getMessage().contains("%s"))throw new AssertionError(original);
                                for(int attempt=0;attempt<2;attempt++){
                                    try {
                                        love.crysh.mixinta.runtime.TypedOverwriteRuntime.initialize();
                                        throw new AssertionError("Initialization ignored retained failure");
                                    } catch(IllegalStateException repeated){
                                        if(repeated.getCause()!=original)throw new AssertionError("Failure cause changed",repeated);
                                        if(!repeated.getMessage().contains("phase=READY outputsPublished=true"))throw new AssertionError(repeated);
                                    }
                                }
                                try {
                                    Class.forName("love.crysh.exp.Subject",true,Main.class.getClassLoader());
                                    throw new AssertionError("Participant definition succeeded after failure");
                                } catch(RuntimeException rejected){
                                    Throwable actual=rejected;
                                    while(actual!=original&&actual.getCause()!=null)actual=actual.getCause();
                                    if(actual!=original)throw new AssertionError("Participant rejection lost retained cause",rejected);
                                }
                                if(failure.get(null)!=retained)throw new AssertionError("First failure was replaced");
                                System.out.println("RETAINED_GENERATION_FAILURE_VERIFIED");
                            }
                        }
                        """.formatted(defaultAccess || defaultAbstract ? "love/crysh/exp/Base" : "java/lang/Object", interfaceTarget, defaultConflict,
                                scenario.equals("nest"), instance || argument,
                                scenario.equals("uninitialized-receiver") ? "love/crysh/exp/Subject" : "java/lang/Object",
                                !scenario.equals("uninitialized-receiver"), argument ? "INVOKESTATIC" : "INVOKEVIRTUAL",
                                argument ? "(Ljava/lang/String;)I" : "()I", failureCode));
        String source = mixin("SubjectMixin", 1000,
                "@love.crysh.mixinta.anno.TypedOverwrite public " + (interfaceTarget ? "default " : instance ? "" : "static ")
                        + "int value(" + parameter + "){return 2;}");
        if (interfaceTarget) source = source.replace("public class SubjectMixin", "public interface SubjectMixin");
        Result result = launch(app, Map.of("SubjectMixin", source), List.of());
        result.success();
        result.contains(interfaceTarget ? failureCode : scenario.equals("nest") ? "GENERATED_NEST_HOST_NOT_PREPARED"
                        : instance || argument ? "INVALID_CALLER_BYTECODE" : "INVALID_INVOCATION_FORM",
                "RETAINED_GENERATION_FAILURE_VERIFIED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"direct", "handle", "condy"})
    void normalizesLateGeneratedInheritedTemporaryReferences(String scenario) throws Exception {
        String instructions = scenario.equals("direct") ? """
                method.instructions.add(new org.objectweb.asm.tree.MethodInsnNode(org.objectweb.asm.Opcodes.INVOKESTATIC,"love/crysh/exp/Middle",staged,"()I",false));
                """ : """
                Object constant=new org.objectweb.asm.Handle(org.objectweb.asm.Opcodes.H_INVOKESTATIC,"love/crysh/exp/Middle",staged,"()I",false);
                if(%s)constant=new org.objectweb.asm.ConstantDynamic("handle","Ljava/lang/invoke/MethodHandle;",
                    new org.objectweb.asm.Handle(org.objectweb.asm.Opcodes.H_INVOKESTATIC,"love/crysh/exp/Bootstrap","constant",
                        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;Ljava/lang/invoke/MethodHandle;)Ljava/lang/Object;",false),constant);
                method.instructions.add(new org.objectweb.asm.tree.LdcInsnNode(constant));
                method.instructions.add(new org.objectweb.asm.tree.MethodInsnNode(org.objectweb.asm.Opcodes.INVOKEVIRTUAL,"java/lang/invoke/MethodHandle","invokeExact","()I",false));
                """.formatted(scenario.equals("condy"));
        Map<String, String> app = Map.of(SUBJECT, "package love.crysh.exp;public class Subject{public static int value(){return 1;}}",
                "love.crysh.exp.Middle", "package love.crysh.exp;public class Middle extends Subject{}",
                "love.crysh.exp.Bootstrap", """
                        package love.crysh.exp;public class Bootstrap{
                            public static Object constant(java.lang.invoke.MethodHandles.Lookup lookup,String name,Class<?> type,java.lang.invoke.MethodHandle handle){return handle;}
                        }
                        """,
                "love.crysh.exp.Main", """
                        package love.crysh.exp;public class Main{
                            public static void main(String[] args)throws Exception{
                                var runtime=love.crysh.mixinta.runtime.TypedOverwriteRuntime.class;
                                var phase=runtime.getDeclaredField("phase");phase.setAccessible(true);
                                if(!phase.get(null).toString().equals("READY"))throw new AssertionError(phase.get(null));
                                System.out.println("BUSINESS_EXECUTED");
                                String staged=java.util.Objects.requireNonNull(System.getProperty("fixture.stagedValue"));
                                var transformer=(org.spongepowered.asm.mixin.transformer.IMixinTransformer)org.spongepowered.asm.mixin.MixinEnvironment.getCurrentEnvironment().getActiveTransformer();
                                var extensions=(org.spongepowered.asm.mixin.transformer.ext.Extensions)transformer.getExtensions();
                                var registry=extensions.getSyntheticClassRegistry();
                                var register=registry.getClass().getDeclaredMethod("registerSyntheticClass",org.spongepowered.asm.service.ISyntheticClassInfo.class);register.setAccessible(true);
                                register.invoke(registry,new org.spongepowered.asm.service.ISyntheticClassInfo(){
                                    public org.spongepowered.asm.mixin.extensibility.IMixinInfo getMixin(){return null;}
                                    public String getName(){return "love/crysh/exp/GeneratedLate";}
                                    public String getClassName(){return "love.crysh.exp.GeneratedLate";}
                                    public boolean isLoaded(){return false;}
                                });
                                extensions.add(new org.spongepowered.asm.mixin.transformer.ext.IClassGenerator(){
                                    public String getName(){return "temporary-reference-generator";}
                                    public boolean generate(String name,org.objectweb.asm.tree.ClassNode node){
                                        if(!name.equals("love.crysh.exp.GeneratedLate"))return false;
                                        node.version=org.objectweb.asm.Opcodes.V25;node.access=org.objectweb.asm.Opcodes.ACC_PUBLIC|org.objectweb.asm.Opcodes.ACC_SUPER;
                                        node.name="love/crysh/exp/GeneratedLate";node.superName="java/lang/Object";
                                        var method=new org.objectweb.asm.tree.MethodNode(org.objectweb.asm.Opcodes.ACC_PUBLIC|org.objectweb.asm.Opcodes.ACC_STATIC,"run","()I",null,null);
                                        %s
                                        method.instructions.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.IRETURN));method.maxStack=1;node.methods.add(method);return true;
                                    }
                                });
                                var generated=Class.forName("love.crysh.exp.GeneratedLate",true,Main.class.getClassLoader());
                                System.out.println("RESULT="+generated.getMethod("run").invoke(null));
                                if(!phase.get(null).toString().equals("READY"))throw new AssertionError(phase.get(null));
                                System.out.println("LATE_TEMPORARY_REFERENCE_NORMALIZED");
                            }
                        }
                        """.formatted(instructions));
        String plugin = """
                package fixture;public class Plugin implements org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin{
                    public void onLoad(String name){}
                    public String getRefMapperConfig(){return null;}
                    public boolean shouldApplyMixin(String target,String mixin){return true;}
                    public void acceptTargets(java.util.Set<String> own,java.util.Set<String> other){}
                    public java.util.List<String> getMixins(){return null;}
                    public void preApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){}
                    public void postApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){
                        if(!node.name.equals("love/crysh/exp/Subject"))return;
                        for(var method:node.methods)if(method.name.startsWith("mixinta$overwrite$"))System.setProperty("fixture.stagedValue",method.name);
                    }
                }
                """;
        Result result = launch(app, Map.of("SubjectMixin", mixin("SubjectMixin", 1000,
                "@love.crysh.mixinta.anno.TypedOverwrite public static int value(){return 2;}")), List.of(), Map.of("fixture.Plugin", plugin));
        result.success();
        result.contains("RESULT=2", "LATE_TEMPORARY_REFERENCE_NORMALIZED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"multi-target", "instance", "interface"})
    void preservesUnchangedDescriptorDispatchShapes(String scenario) throws Exception {
        Map<String, String> app = new LinkedHashMap<>();
        String source;
        String call;
        int expected;
        if (scenario.equals("multi-target")) {
            app.put(SUBJECT, "package love.crysh.exp; public class Subject{public static int div(int a,int b){return a/b;}}");
            app.put("love.crysh.exp.Other", "package love.crysh.exp; public class Other{public static int div(int a,int b){return a/b;}}");
            source = mixin("SubjectMixin", 1000, TYPED + " public static int div(int a,int b){return a-b;}")
                    .replace("targets=\"" + SUBJECT + "\"", "targets={\"" + SUBJECT + "\",\"love.crysh.exp.Other\"}");
            call = "Subject.div(10,4)+Other.div(10,4)";
            expected = 12;
        } else if (scenario.equals("interface")) {
            app.put(SUBJECT, "package love.crysh.exp; public interface Subject{default int div(int a,int b){return a/b;}}");
            source = mixin("SubjectMixin", 1000, TYPED + " public default int div(int a,int b){return a-b;}")
                    .replace("public class SubjectMixin", "public interface SubjectMixin");
            call = "new Subject(){}.div(10,4)";
            expected = 6;
        } else {
            app.put("love.crysh.exp.Parent", "package love.crysh.exp; public class Parent{public int div(int a,int b){return 100;}}");
            app.put(SUBJECT, "package love.crysh.exp; public class Subject extends Parent{public int div(int a,int b){return a/b;}}");
            app.put("love.crysh.exp.Child", "package love.crysh.exp; public class Child extends Subject{public int div(int a,int b){return 44;}}");
            source = mixin("SubjectMixin", 1000, TYPED + " public int div(int a,int b){return a-b;}");
            call = "new Subject().div(10,4)+((Subject)new Child()).div(10,4)";
            expected = 50;
        }
        app.put("love.crysh.exp.Main", "package love.crysh.exp; public class Main{public static void main(String[] args){"
                + "System.out.println(\"BUSINESS_EXECUTED\");System.out.println(\"RESULT=\"+(" + call + "));}}");
        Result result = launch(app, Map.of("SubjectMixin", source), List.of());
        result.success();
        result.contains("RESULT=" + expected);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void validatesUnchangedDescriptorConstraints(boolean ignore) throws Exception {
        Result result = launch(application("public static int div(int a,int b){return a/b;}",
                "System.out.println(\"RESULT=\"+Caller.run());"), Map.of("SubjectMixin", mixin("SubjectMixin", 1000,
                "@love.crysh.mixinta.anno.TypedOverwrite(constraints=\"MISSING_TOKEN(1)\") public static int div(int a,int b){return a-b;}")),
                ignore ? List.of("-Dmixin.ignoreConstraints=true") : List.of());
        if (ignore) {
            result.success();
            result.contains("RESULT=6");
        } else result.failure("CONSTRAINT_VIOLATION");
    }

    @Test
    void resolvesUnchangedDescriptorsThroughTheEnvironmentRemapper() throws Exception {
        String plugin = """
                package fixture;
                public class Plugin implements org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin {
                    public void onLoad(String name){
                        org.spongepowered.asm.mixin.MixinEnvironment.getCurrentEnvironment().getRemappers().add(new org.spongepowered.asm.mixin.extensibility.IRemapper(){
                            public String mapMethodName(String owner,String name,String desc){return name.equals("sourceDiv") ? "div" : name;}
                            public String mapFieldName(String owner,String name,String desc){return name;}
                            public String map(String name){return name;}
                            public String unmap(String name){return name;}
                            public String mapDesc(String desc){return desc;}
                            public String unmapDesc(String desc){return desc;}
                        });
                    }
                    public String getRefMapperConfig(){return null;}
                    public boolean shouldApplyMixin(String target,String mixin){return true;}
                    public void acceptTargets(java.util.Set<String> own,java.util.Set<String> other){}
                    public java.util.List<String> getMixins(){return null;}
                    public void preApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){}
                    public void postApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){}
                }
                """;
        Result result = launch(application("public static int div(int a,int b){return a/b;}",
                "System.out.println(\"RESULT=\"+Caller.run());"), Map.of("SubjectMixin", mixin("SubjectMixin", 1000,
                "@love.crysh.mixinta.anno.TypedOverwrite(method=\"sourceDiv(II)I\") public static int sourceDiv(int a,int b){return a-b;}")),
                List.of(), Map.of("fixture.Plugin", plugin));
        result.success();
        result.contains("RESULT=6");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resolvesConfiguredRefmapAndHonorsRemapFalse(boolean remap) throws Exception {
        String plugin = """
                package fixture;
                public class Plugin implements org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin {
                    public void onLoad(String name){}
                    public String getRefMapperConfig(){return "fixture.refmap.json";}
                    public boolean shouldApplyMixin(String target,String mixin){return true;}
                    public void acceptTargets(java.util.Set<String> own,java.util.Set<String> other){}
                    public java.util.List<String> getMixins(){return null;}
                    public void preApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){}
                    public void postApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){}
                }
                """;
        byte[] refmap = """
                {"mappings":{"fixture/mixin/SubjectMixin":{"sourceDiv(II)I":"div(II)I"}},"data":{}}
                """.getBytes(StandardCharsets.UTF_8);
        Result result = launch(application("public static int div(int a,int b){return a/b;}",
                "System.out.println(\"RESULT=\"+Caller.run());"), Map.of("SubjectMixin", mixin("SubjectMixin", 1000,
                "@love.crysh.mixinta.anno.TypedOverwrite(method=\"sourceDiv(II)I\",remap=" + remap + ") public static int sourceDiv(int a,int b){return a-b;}")),
                List.of(), Map.of("fixture.Plugin", plugin), Map.of("fixture.refmap.json", refmap));
        if (remap) {
            result.success();
            result.contains("RESULT=6");
        } else result.failure("TARGET_NOT_FOUND");
    }

    @Test
    void usesDefinedHierarchyShapesForLocalOverwriteFrames() throws Exception {
        Map<String, String> app = Map.of(SUBJECT,
                "package love.crysh.exp; public class Subject{public static Object choose(boolean flag){return null;}}",
                "love.crysh.exp.Main", """
                        package love.crysh.exp; public class Main{public static void main(String[] args){
                            System.out.println("BUSINESS_EXECUTED");
                            System.out.println("RESULT="+Subject.choose(true).getClass().getSimpleName());
                        }}
                        """);
        Map<String, String> helpers = Map.of(
                "fixture.Base", "package fixture; public class Base{}",
                "fixture.First", "package fixture; public class First extends Base{}",
                "fixture.Second", "package fixture; public class Second extends Base{}",
                "fixture.Plugin", """
                        package fixture;
                        public class Plugin implements org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin {
                            public void onLoad(String name){try {
                                Class.forName("fixture.First", false, getClass().getClassLoader());
                                Class.forName("fixture.Second", false, getClass().getClassLoader());
                            } catch(Exception failure){throw new AssertionError(failure);}}
                            public String getRefMapperConfig(){return null;}
                            public boolean shouldApplyMixin(String target,String mixin){return true;}
                            public void acceptTargets(java.util.Set<String> own,java.util.Set<String> other){}
                            public java.util.List<String> getMixins(){return null;}
                            public void preApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){}
                            public void postApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){}
                        }
                        """);
        Result result = launch(app, Map.of("SubjectMixin", mixin("SubjectMixin", 1000,
                "@love.crysh.mixinta.anno.TypedOverwrite public static Object choose(boolean flag){return flag ? new fixture.First() : new fixture.Second();}")),
                List.of(), helpers);
        result.success();
        result.contains("RESULT=First");
    }

    @ParameterizedTest
    @ValueSource(strings = {"local-host", "overwritten-host", "defined-host"})
    void closesGeneratedNestHostsAndRejectsAlreadyDefinedStructuralChanges(String scenario) throws Exception {
        Map<String, String> app = Map.of(SUBJECT, """
                package love.crysh.exp;
                public class Subject {
                    public static int marker(){return 1;}
                    public static class Inner {private static int helper(int value){return value;}}
                }
                """, "love.crysh.exp.Main", """
                package love.crysh.exp; public class Main{public static void main(String[] args) throws Exception {
                    System.out.println("BUSINESS_EXECUTED");
                    System.out.println("RESULT="+Subject.Inner.class.getMethod("generated").invoke(new Subject.Inner()));
                    System.out.println("MARKER="+Subject.marker());
                    if(Subject.class.getNestMembers().length < 3)throw new AssertionError("Missing generated nest member");
                }}
                """);
        Map<String, String> declarations = new LinkedHashMap<>();
        if (scenario.equals("overwritten-host")) declarations.put("SubjectMixin", mixin("SubjectMixin", 1000,
                "@love.crysh.mixinta.anno.TypedOverwrite public static int marker(){return 9;}"));
        declarations.put("InnerMixin", mixin("InnerMixin", 1000, """
                @love.crysh.mixinta.anno.TypedOverwrite(method="helper(I)I")
                private static int replacement(int value){return value+10;}
                public int generated(){return new java.util.function.IntSupplier(){public int getAsInt(){return replacement(8);}}.getAsInt();}
                """).replace("targets=\"" + SUBJECT + "\"", "targets=\"" + SUBJECT + "$Inner\""));
        Map<String, String> helpers = scenario.equals("defined-host") ? Map.of("fixture.Plugin", """
                package fixture;
                public class Plugin implements org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin {
                    public void onLoad(String name){try {Class.forName("love.crysh.exp.Subject",false,getClass().getClassLoader());}
                        catch(Exception failure){throw new AssertionError(failure);}}
                    public String getRefMapperConfig(){return null;}
                    public boolean shouldApplyMixin(String target,String mixin){return true;}
                    public void acceptTargets(java.util.Set<String> own,java.util.Set<String> other){}
                    public java.util.List<String> getMixins(){return null;}
                    public void preApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){}
                    public void postApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,org.spongepowered.asm.mixin.extensibility.IMixinInfo info){}
                }
                """) : Map.of();
        Result result = launch(app, declarations, List.of(), helpers);
        if (scenario.equals("defined-host")) result.failure("EARLY_GENERATED_NEST_HOST");
        else {
            result.success();
            result.contains("RESULT=18", "MARKER=" + (scenario.equals("overwritten-host") ? 9 : 1));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"alias", "primitive", "representation", "mixed"})
    void unifiesOverwritesAndAnalyzesRegisteredGeneratedClasses(String scenario) throws Exception {
        boolean representation = scenario.equals("representation") || scenario.equals("mixed");
        String target = scenario.equals("alias")
                ? "private static int helper(int value){return value;}"
                : representation ? "public static int lookup(long value){return 77;}"
                : "public static int div(int a,int b){return a/b;}";
        if (scenario.equals("mixed")) target += " public int entry(){return 77;}";
        Map<String, String> app = new LinkedHashMap<>();
        app.put(SUBJECT, "package love.crysh.exp; public final class Subject {" + target + "}");
        if (representation) app.put("love.crysh.exp.BlockPos",
                "package love.crysh.exp; public record BlockPos(long value){public long asLong(){return value;}}");
        app.put("love.crysh.exp.Main", """
                package love.crysh.exp;
                public class Main { public static void main(String[] args) throws Exception {
                    System.out.println("BUSINESS_EXECUTED");
                    System.out.println("RESULT=" + Subject.class.getMethod("%s").invoke(new Subject()));
                    for (var method : Subject.class.getDeclaredMethods()) {
                        if (method.getName().startsWith("mixinta$overwrite$")) throw new AssertionError(method);
                    }
                    var result = love.crysh.mixinta.runtime.TypedOverwriteRuntime.class.getDeclaredField("result");
                    result.setAccessible(true);
                    Object snapshot = result.get(null);
                    var sources = snapshot.getClass().getDeclaredField("generatedSources");
                    sources.setAccessible(true);
                    var entries = (java.util.Map<?, ?>)sources.get(snapshot);
                    if (entries.isEmpty()) throw new AssertionError("Missing generated inputs");
                    for (Object source : entries.values()) {
                        var identity = source.getClass().getDeclaredMethod("identity");
                        identity.setAccessible(true);
                        Object info = identity.invoke(source);
                        if (info.getClass().getName().endsWith("InnerClassGenerator$InnerClassInfo")) {
                            var count = info.getClass().getDeclaredField("loadCounter");
                            count.setAccessible(true);
                            if (count.getInt(info) != 1) throw new AssertionError("Repeated generation " + count.getInt(info));
                        }
                    }
                    System.out.println("GENERATED_INPUT_AND_SINGLE_GENERATION_VERIFIED");
                } }
                """.formatted(scenario.equals("mixed") ? "entry" : "generated"));
        String declaration = scenario.equals("alias") ? """
                @love.crysh.mixinta.anno.TypedOverwrite(method="helper(I)I")
                private static int replacement(int value){return value+10;}
                """ : representation ? REFERENCE_MIXIN : TYPED + " public static int div(double a,double b){return (int)((a-b)*10);}";
        String body = scenario.equals("alias") ? "return replacement(8);" : representation
                ? "java.util.Queue<Long> values=new java.util.ArrayDeque<>(); values.add(new love.crysh.exp.BlockPos(12).asLong()); return love.crysh.exp.Subject.lookup(values.poll());"
                : "return love.crysh.exp.Subject.div(10,4);";
        String generated = (scenario.equals("mixed") ? "@love.crysh.mixinta.anno.TypedOverwrite public int entry()"
                : "public int generated()")
                + "{return new java.util.function.IntSupplier(){public int getAsInt(){" + body + "}}.getAsInt();}";
        Result result = launch(app, Map.of("SubjectMixin", mixin("SubjectMixin", 1000, declaration + generated)), List.of());
        result.success();
        result.contains("RESULT=" + (scenario.equals("alias") ? 18 : representation ? 12 : 60),
                "GENERATED_INPUT_AND_SINGLE_GENERATION_VERIFIED");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void discoversRuleMethodsFromASeparateOrdinaryMixin(boolean partialTargets) throws Exception {
        Map<String, String> app = new LinkedHashMap<>();
        app.put("love.crysh.exp.BlockPos", "package love.crysh.exp; public record BlockPos(long value){public long asLong(){return value;}}");
        app.put(SUBJECT, "package love.crysh.exp; public class Subject { public static int lookup(long value){return (int)value;} }");
        app.put("love.crysh.exp.Main", """
                package love.crysh.exp;
                public class Main { public static void main(String[] args) throws Exception {
                    System.out.println("BUSINESS_EXECUTED");
                    System.out.println("RESULT=" + Subject.lookup(new BlockPos(12).asLong()));
                    Subject.class.getDeclaredMethod("lookup", BlockPos.class);
                } }
                """);
        int rules = REFERENCE_MIXIN.indexOf("@love.crysh.mixinta.anno.TypeRule");
        Map<String, String> declarations = new LinkedHashMap<>();
        declarations.put("SubjectMixin", mixin("SubjectMixin", 1000,
                REFERENCE_MIXIN.substring(0, rules)));
        String ruleBinding = MIXIN_PACKAGE + ".SubjectMixin.lookup(Llove/crysh/exp/BlockPos;)I";
        String ruleMethods = bindRulesToOverwrite(REFERENCE_MIXIN.substring(rules), ruleBinding);
        declarations.put("RulesMixin", mixin("RulesMixin", 1000, ruleMethods));
        Map<String, String> helpers = new LinkedHashMap<>();
        if (partialTargets) {
            app.put("love.crysh.exp.OtherSubject", "package love.crysh.exp; public class OtherSubject { }");
            declarations.computeIfPresent("RulesMixin", (name, source) -> source.replace(
                    "targets=\"" + SUBJECT + "\"", "targets={\"" + SUBJECT + "\",\"love.crysh.exp.OtherSubject\"}"));
            helpers.put("fixture.Plugin", """
                    package fixture;
                    public class Plugin implements org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin {
                        public void onLoad(String name) { }
                        public String getRefMapperConfig() { return null; }
                        public boolean shouldApplyMixin(String target, String mixin) { return !target.endsWith("OtherSubject"); }
                        public void acceptTargets(java.util.Set<String> targets, java.util.Set<String> others) { }
                        public java.util.List<String> getMixins() { return null; }
                        public void preApply(String name, org.objectweb.asm.tree.ClassNode node, String mixin,
                                org.spongepowered.asm.mixin.extensibility.IMixinInfo info) { }
                        public void postApply(String name, org.objectweb.asm.tree.ClassNode node, String mixin,
                                org.spongepowered.asm.mixin.extensibility.IMixinInfo info) { }
                    }
                    """);
        }
        Result result = launch(app, declarations, List.of(), helpers);
        result.success();
        result.contains("RESULT=12");
    }

    @ParameterizedTest
    @ValueSource(strings = {"caller", "target"})
    void migratesCrossClassCallsInEitherLoadOrderAndMixinIntroducedCalls(String order) throws Exception {
        Map<String, String> app = application("public static int div(int a,int b){return a/b;}", """
                Class.forName("%s", false, Main.class.getClassLoader());
                System.out.println("RESULT=" + Caller.run());
                Subject.class.getDeclaredMethod("div", double.class, double.class);
                var outputField = love.crysh.mixinta.runtime.TypedOverwriteRuntime.class.getDeclaredField("result");
                outputField.setAccessible(true);
                var snapshotHolder = outputField.get(null);
                outputField = snapshotHolder.getClass().getDeclaredField("outputs");
                outputField.setAccessible(true);
                var snapshots = (java.util.Map<String, byte[]>) outputField.get(snapshotHolder);
                var callerNode = new org.objectweb.asm.tree.ClassNode();
                new org.objectweb.asm.ClassReader(snapshots.get("love/crysh/exp/Caller")).accept(callerNode, 0);
                var run = callerNode.methods.stream().filter(method -> method.name.equals("run")).findFirst().orElseThrow();
                int casts = 0;
                boolean adapted = false;
                for (var instruction : run.instructions) {
                    if (instruction.getOpcode() == org.objectweb.asm.Opcodes.I2D) casts++;
                    if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call && call.name.equals("div")) {
                        if (!call.desc.equals("(DD)I")) throw new AssertionError(call.desc);
                        adapted = true;
                    }
                }
                if (casts != 2 || !adapted) throw new AssertionError("Missing call-site conversions");
                System.out.println("BYTECODE_VERIFIED");
                try {
                    Subject.class.getDeclaredMethod("div", int.class, int.class);
                    throw new AssertionError("Old descriptor survived");
                } catch (NoSuchMethodException expected) { }
                System.out.println("INTRODUCED=" + Subject.class.getMethod("introduced").invoke(new Subject()));
                System.out.println("ROOT_LOADER=" + love.crysh.mixinta.anno.TypedOverwrite.class.getClassLoader().getName());
                try (var isolated = new java.net.URLClassLoader(
                        new java.net.URL[]{Subject.class.getProtectionDomain().getCodeSource().getLocation()},
                        ClassLoader.getPlatformClassLoader())) {
                    Class<?> separate = isolated.loadClass("love.crysh.exp.Subject");
                    System.out.println("ISOLATED=" + separate.getMethod("div", int.class, int.class).invoke(null, 10, 4));
                }
                """.formatted(order.equals("caller") ? "love.crysh.exp.Caller" : SUBJECT));
        String mixin = mixin("SubjectMixin", 1000, TYPED + " public static int div(double a,double b){return (int)(a/b*10);}");
        String added = mixin("calls.SubjectMixin", 900, """
                @org.spongepowered.asm.mixin.Shadow
                public static int div(int a,int b){throw new AssertionError();}
                public int introduced(){return div(10,4);}
                """);
        if (order.equals("caller")) {
            String target = app.remove(SUBJECT);
            app.put(SUBJECT, target);
        }
        Result result = launch(app, Map.of("SubjectMixin", mixin, "calls.SubjectMixin", added), List.of());
        result.success();
        result.contains("RESULT=25", "INTRODUCED=25", "ROOT_LOADER=knot", "ISOLATED=2", "BYTECODE_VERIFIED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"private", "protected", ""})
    void preservesStaticVisibility(String visibility) throws Exception {
        Map<String, String> app = application(visibility + " static int div(int a,int b){return a/b;}", """
                var method = Subject.class.getDeclaredMethod("div", double.class, double.class);
                method.setAccessible(true);
                System.out.println("RESULT=" + method.invoke(null,10d,4d));
                System.out.println("ACCESS=" + java.lang.reflect.Modifier.toString(method.getModifiers()));
                """);
        app.remove("love.crysh.exp.Caller");
        Result result = launch(app, Map.of("SubjectMixin", mixin("SubjectMixin", 1000,
                TYPED + " " + visibility + " static int div(double a,double b){return (int)(a/b*10);}")), List.of());
        result.success();
        result.contains("RESULT=25", "ACCESS=" + (visibility.isEmpty() ? "" : visibility + " ") + "static");
    }

    @Test
    void migratesInstanceCallsAndPreservesReceiver() throws Exception {
        Map<String, String> app = application("public int div(int a,int b){return a/b;}",
                "System.out.println(\"RESULT=\" + Caller.run());");
        app.put("love.crysh.exp.Caller", """
                package love.crysh.exp;
                public class Caller {
                    private static int evaluations;
                    private static Subject receiver(){evaluations++;return new Subject();}
                    public static int run(){
                        int result=receiver().div(10,4);
                        if(evaluations!=1)throw new AssertionError("Receiver evaluated twice");
                        return result;
                    }
                }
                """);
        Result result = launch(app, Map.of("SubjectMixin", mixin("SubjectMixin", 1000,
                TYPED + " public int div(double a,double b){return (int)(a/b*10);}")), List.of());
        result.success();
        result.contains("RESULT=25");
    }

    @ParameterizedTest
    @ValueSource(strings = {"direct", "queue", "list", "map", "aliases"})
    void migratesReferenceRepresentationThroughRuntime(String scenario) throws Exception {
        String operation = switch (scenario) {
            case "queue" -> """
                    java.util.Deque<Long> queue = new java.util.ArrayDeque<>();
                    queue.offerFirst(new BlockPos(12).asLong());
                    if (queue.isEmpty() || queue.size() != 1) throw new AssertionError();
                    return lookup(queue.removeLast());
                    """;
            case "list" -> """
                    java.util.List<Long> list = new java.util.ArrayList<>();
                    list.add(new BlockPos(12).asLong());
                    long old = list.set(0, new BlockPos(3).asLong());
                    if (lookup(list.get(0)) != 3) throw new AssertionError();
                    list.clear();
                    if (!list.isEmpty()) throw new AssertionError();
                    return lookup(old);
                    """;
            case "map" -> """
                    java.util.Map<Long, Long> map = new java.util.HashMap<>();
                    Long value = new BlockPos(12).asLong();
                    map.put(value, value);
                    if (!map.containsKey(value) || !map.containsValue(value)) throw new AssertionError();
                    int result = lookup(map.get(value));
                    map.remove(value);
                    if (!map.isEmpty()) throw new AssertionError();
                    return result;
                    """;
            case "aliases" -> """
                    java.util.Queue<Long> first = new java.util.ArrayDeque<>();
                    java.util.Queue<Long> second = new java.util.LinkedList<>();
                    first.add(new BlockPos(12).asLong());
                    second.add(new BlockPos(12).asLong());
                    Object alias = first;
                    for (int index = 0; index < 3; index++) alias = alias == first ? second : first;
                    if (!(alias instanceof java.util.Queue)) throw new AssertionError();
                    synchronized (alias) {
                        return lookup(((java.util.Queue<Long>) alias).poll());
                    }
                    """;
            default -> "return lookup(new BlockPos(12).asLong());";
        };
        Map<String, String> app = new LinkedHashMap<>();
        app.put("love.crysh.exp.BlockPos", "package love.crysh.exp; public record BlockPos(long value) { public long asLong(){return value;} }");
        app.put("love.crysh.exp.Subject", "package love.crysh.exp; public final class Subject { public static int lookup(long value){return (int)value;} public static int run(){" + operation + "} }");
        app.put("love.crysh.exp.Caller", "package love.crysh.exp; public class Caller {public static int run(){return Subject.run();}}");
        app.put("love.crysh.exp.Main", """
                package love.crysh.exp;
                public final class Main {
                    public static void main(String[] args) throws Exception {
                        System.out.println("BUSINESS_EXECUTED");
                        System.out.println("RESULT=" + Caller.run());
                        Subject.class.getDeclaredMethod("lookup", BlockPos.class);
                        var field = love.crysh.mixinta.runtime.TypedOverwriteRuntime.class.getDeclaredField("result");
                        field.setAccessible(true);
                        var snapshotHolder = field.get(null);
                        field = snapshotHolder.getClass().getDeclaredField("outputs");
                        field.setAccessible(true);
                        var outputs = (java.util.Map<String, byte[]>) field.get(snapshotHolder);
                        var node = new org.objectweb.asm.tree.ClassNode();
                        new org.objectweb.asm.ClassReader(outputs.get("love/crysh/exp/Subject")).accept(node, 0);
                        var run = node.methods.stream().filter(method -> method.name.equals("run")).findFirst().orElseThrow();
                        boolean mapScenario = %s;
                        for (var instruction : run.instructions) {
                            if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call
                                    && call.owner.equals("java/lang/Long")
                                    && (call.name.equals("longValue") || !mapScenario)) {
                                throw new AssertionError(call.name);
                            }
                        }
                        if (mapScenario && node.methods.stream().noneMatch(method -> method.name.startsWith("mixinta$containsValue$"))) {
                            throw new AssertionError("Missing value comparison helper");
                        }
                        System.out.println("REPRESENTATION_BYTECODE_VERIFIED");
                    }
                }
                """.formatted(scenario.equals("map")));
        Result result = launch(app, Map.of("SubjectMixin", mixin("SubjectMixin", 1000, REFERENCE_MIXIN)), List.of());
        result.success();
        result.contains("RESULT=12", "REPRESENTATION_BYTECODE_VERIFIED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"factory", "dispatch"})
    void composesContainerSummariesAcrossClassesThroughRuntime(String scenario) throws Exception {
        Map<String, String> app = new LinkedHashMap<>();
        app.put("love.crysh.exp.BlockPos", "package love.crysh.exp; public record BlockPos(long value) { public long asLong(){return value;} }");
        app.put(SUBJECT, """
                package love.crysh.exp;
                public final class Subject {
                    public static int lookup(long value) { return (int)value; }
                    public static int run(boolean first) { return other.Worker.run(first); }
                }
                """);
        app.put("other.Worker", """
                package other;
                import java.util.Queue;
                import love.crysh.exp.BlockPos;
                import love.crysh.exp.Subject;
                public final class Worker {
                    public static Queue<Long> create(int depth) {
                        return depth == 0 ? new java.util.ArrayDeque<>() : create(depth - 1);
                    }
                    public static Queue<Long> identity(Queue<Long> queue, int depth) {
                        return depth == 0 ? queue : identity(queue, depth - 1);
                    }
                    public static void write(Queue<Long> queue, BlockPos value) { queue.add(value.asLong()); }
                    public static long legacy(Queue<Long> queue) { return queue.peek(); }
                    public static int read(Queue<Long> queue) { return Subject.lookup(queue.poll()); }
                    public static int run(boolean first) {
                        Queue<Long> queue = create(3);
                        write(queue, new BlockPos(12));
                        if (legacy(queue) != 12) throw new AssertionError("Legacy read changed");
                        %s
                    }
                }
                """.formatted(scenario.equals("factory")
                ? "return read(identity(queue, 4));"
                : "Reader reader = first ? new First() : new Second(); return reader.read(identity(queue, 4));"));
        if (scenario.equals("dispatch")) {
            app.put("other.Reader", "package other; public interface Reader { int read(java.util.Queue<Long> queue); }");
            app.put("other.First", "package other; public class First implements Reader { public int read(java.util.Queue<Long> queue) { return Worker.read(queue); } }");
            app.put("other.Second", "package other; public class Second implements Reader { public int read(java.util.Queue<Long> queue) { return Worker.read(queue); } }");
        }
        app.put("love.crysh.exp.Main", """
                package love.crysh.exp;
                public final class Main {
                    public static void main(String[] args) throws Exception {
                        System.out.println("BUSINESS_EXECUTED");
                        if (Subject.run(true) != 12 || Subject.run(false) != 12) throw new AssertionError();
                        Subject.class.getDeclaredMethod("lookup", BlockPos.class);
                        other.Worker.class.getDeclaredMethod("create", int.class);
                        if (other.Worker.class.getDeclaredMethod("legacy", java.util.Queue.class).getReturnType() != long.class) {
                            throw new AssertionError("Legacy descriptor changed");
                        }
                        var field = love.crysh.mixinta.runtime.TypedOverwriteRuntime.class.getDeclaredField("result");
                        field.setAccessible(true);
                        var snapshotHolder = field.get(null);
                        field = snapshotHolder.getClass().getDeclaredField("outputs");
                        field.setAccessible(true);
                        var outputs = (java.util.Map<String, byte[]>) field.get(snapshotHolder);
                        var worker = new org.objectweb.asm.tree.ClassNode();
                        new org.objectweb.asm.ClassReader(outputs.get("other/Worker")).accept(worker, 0);
                        var bridges = new java.util.HashSet<String>();
                        for (var method : worker.methods) {
                            for (var instruction : method.instructions) {
                                if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call
                                        && call.owner.equals("love/crysh/exp/Subject") && call.name.startsWith("mixinta$rule$")) {
                                    bridges.add(call.name);
                                }
                                if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call
                                        && call.owner.equals("java/lang/Long")) throw new AssertionError(call.name);
                            }
                        }
                        if (bridges.size() != 3) throw new AssertionError("Missing rule bridges " + bridges);
                        var subject = new org.objectweb.asm.tree.ClassNode();
                        new org.objectweb.asm.ClassReader(outputs.get("love/crysh/exp/Subject")).accept(subject, 0);
                        for (var method : subject.methods) {
                            if (bridges.contains(method.name) && (method.access & 0x1009) != 0x1009) {
                                throw new AssertionError("Inaccessible bridge " + method.name);
                            }
                        }
                        System.out.println("CALL_GRAPH_BYTECODE_VERIFIED");
                        System.out.println("RESULT=12");
                    }
                }
                """);
        Result result = launch(app, Map.of("SubjectMixin", mixin("SubjectMixin", 1000, REFERENCE_MIXIN)), List.of());
        result.success();
        result.contains("RESULT=12", "CALL_GRAPH_BYTECODE_VERIFIED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"list", "values", "entries"})
    void migratesContainerViewsThroughRuntime(String scenario) throws Exception {
        String operation = switch (scenario) {
            case "list" -> """
                    java.util.List<Long> list = new java.util.ArrayList<>();
                    list.add(new BlockPos(12).asLong()); list.add(new BlockPos(3).asLong());
                    java.util.List<Long> view = list.subList(0, 2).reversed();
                    java.util.ListIterator<Long> it = view.listIterator();
                    it.next(); it.set(new BlockPos(7).asLong());
                    if (!view.contains(7L) || !view.remove(7L)) throw new AssertionError();
                    return read(view.iterator(), 3);
                    """;
            case "values" -> """
                    java.util.Map<Long, Long> map = new java.util.LinkedHashMap<>();
                    map.put(1L, new BlockPos(12).asLong()); map.put(2L, new BlockPos(3).asLong());
                    java.util.Collection<Long> values = map.values();
                    if (!values.contains(3L) || !values.remove(3L)) throw new AssertionError();
                    return read(values.iterator(), 3);
                    """;
            default -> """
                    java.util.Map<Long, Long> map = new java.util.LinkedHashMap<>();
                    map.put(1L, new BlockPos(3).asLong());
                    java.util.Map.Entry<Long, Long> entry = first(map.entrySet().iterator());
                    entry.setValue(new BlockPos(12).asLong());
                    if (entry.getKey() != 1L) throw new AssertionError();
                    return Subject.lookup(entry.getValue());
                    """;
        };
        Map<String, String> app = new LinkedHashMap<>();
        app.put("love.crysh.exp.BlockPos", "package love.crysh.exp; public record BlockPos(long value) { public long asLong(){return value;} }");
        app.put(SUBJECT, "package love.crysh.exp; public final class Subject { public static int lookup(long value){return (int)value;} }");
        String helpers = scenario.equals("entries") ? """
                public static java.util.Map.Entry<Long, Long> first(java.util.Iterator<java.util.Map.Entry<Long, Long>> it) { return it.next(); }
                """ : """
                public static int read(java.util.Iterator<Long> it, int depth) {
                    return depth == 0 ? Subject.lookup(it.next()) : read(it, depth - 1);
                }
                """;
        app.put("other.Worker", "package other; import love.crysh.exp.BlockPos; import love.crysh.exp.Subject; public final class Worker { public static int run(){"
                + operation + "}" + helpers + "}");
        app.put("love.crysh.exp.Main", """
                package love.crysh.exp;
                public final class Main {
                    public static void main(String[] args) throws Exception {
                        System.out.println("BUSINESS_EXECUTED");
                        if (other.Worker.run() != 12) throw new AssertionError();
                        Subject.class.getDeclaredMethod("lookup", BlockPos.class);
                        var field = love.crysh.mixinta.runtime.TypedOverwriteRuntime.class.getDeclaredField("result");
                        field.setAccessible(true);
                        var snapshotHolder = field.get(null);
                        field = snapshotHolder.getClass().getDeclaredField("outputs");
                        field.setAccessible(true);
                        var outputs = (java.util.Map<String, byte[]>) field.get(snapshotHolder);
                        var worker = new org.objectweb.asm.tree.ClassNode();
                        new org.objectweb.asm.ClassReader(outputs.get("other/Worker")).accept(worker, 0);
                        int unboxing = 0;
                        int sourceCalls = 0;
                        boolean adapted = false;
                        for (var method : worker.methods) {
                            for (var instruction : method.instructions) {
                                if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call) {
                                    if (call.owner.equals("java/lang/Long") && call.name.equals("longValue")) unboxing++;
                                    if (call.owner.equals("love/crysh/exp/BlockPos") && call.name.equals("asLong")) sourceCalls++;
                                    if (call.name.equals("lookup") && call.desc.equals("(Llove/crysh/exp/BlockPos;)I")) adapted = true;
                                }
                            }
                        }
                        if (unboxing != %d || sourceCalls != 0 || !adapted) throw new AssertionError("Unadapted view operations");
                        System.out.println("VIEW_BYTECODE_VERIFIED");
                        System.out.println("RESULT=12");
                    }
                }
                """.formatted(scenario.equals("entries") ? 1 : 0));
        Result result = launch(app, Map.of("SubjectMixin", mixin("SubjectMixin", 1000, REFERENCE_MIXIN)), List.of());
        result.success();
        result.contains("RESULT=12", "VIEW_BYTECODE_VERIFIED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"values", "entry"})
    void rejectsEscapingContainerViewsBeforeBusinessStarts(String scenario) throws Exception {
        Map<String, String> app = new LinkedHashMap<>();
        app.put("love.crysh.exp.BlockPos", "package love.crysh.exp; public record BlockPos(long value) { public long asLong(){return value;} }");
        app.put(SUBJECT, """
                package love.crysh.exp;
                public final class Subject {
                    public static Object saved;
                    public static int lookup(long value){return (int)value;}
                    public static int run(){
                        java.util.Map<Long, Long> map = new java.util.HashMap<>();
                        map.put(1L, new BlockPos(12).asLong());
                        saved = %s;
                        return lookup(map.get(1L));
                    }
                }
                """.formatted(scenario.equals("values") ? "map.values().iterator()" : "map.entrySet().iterator().next()"));
        app.put("love.crysh.exp.Main", "package love.crysh.exp; public final class Main { public static void main(String[] args){System.out.println(\"BUSINESS_EXECUTED\");System.out.println(Subject.run());} }");
        Result result = launch(app, Map.of("SubjectMixin", mixin("SubjectMixin", 1000, REFERENCE_MIXIN)), List.of());
        result.failure("ESCAPED_CONTAINER", "channels=[1]", "lookup", "HashMap");
    }

    @ParameterizedTest
    @ValueSource(strings = {"mixin", "external", "invalid", "escape"})
    void usesCustomContainerContractsThroughRuntime(String scenario) throws Exception {
        String containerDeclarations = """
                @love.crysh.mixinta.anno.ContainerRule(method="love.crysh.exp.Box.<init>()V", operation=love.crysh.mixinta.anno.ContainerRule.Operation.ALLOCATE)
                @love.crysh.mixinta.anno.ContainerRule(method="love.crysh.exp.Box.put(Ljava/lang/Object;)V", operation=love.crysh.mixinta.anno.ContainerRule.Operation.WRITE, parameter=%d)
                @love.crysh.mixinta.anno.ContainerRule(method="love.crysh.exp.Box.get(I)Ljava/lang/Object;", operation=love.crysh.mixinta.anno.ContainerRule.Operation.READ)
                @love.crysh.mixinta.anno.ContainerRule(method="love.crysh.exp.Box.view()Ljava/util/List;", operation=love.crysh.mixinta.anno.ContainerRule.Operation.VIEW, view=love.crysh.mixinta.anno.ContainerRule.View.LIST)
                """.formatted(scenario.equals("invalid") ? 1 : 0);
        Map<String, String> app = new LinkedHashMap<>();
        app.put("love.crysh.exp.BlockPos", "package love.crysh.exp; public record BlockPos(long value) { public long asLong(){return value;} }");
        app.put("love.crysh.exp.Box", """
                package love.crysh.exp;
                public final class Box<T> {
                    private final java.util.List<T> items = new java.util.ArrayList<>();
                    public Box() {}
                    public void put(T value) { items.add(value); }
                    public T get(int index) { return items.get(index); }
                    public java.util.List<T> view() { return items.subList(0, items.size()); }
                }
                """);
        app.put(SUBJECT, "package love.crysh.exp; public final class Subject { public static Object saved; public static int lookup(long value){return (int)value;} }");
        app.put("other.Worker", """
                package other;
                import love.crysh.exp.BlockPos;
                import love.crysh.exp.Box;
                import love.crysh.exp.Subject;
                public final class Worker {
                    public static Box<Long> create(int count) { return count == 0 ? new Box<>() : create(count - 1); }
                    public static int run() {
                        Box<Long> box = create(3);
                        box.put(new BlockPos(12).asLong());
                        java.util.List<Long> view = box.view();
                        %s
                        return Subject.lookup(view.iterator().next());
                    }
                }
                """.formatted(scenario.equals("escape") ? "Subject.saved = view;" : ""));
        app.put("love.crysh.exp.Main", """
                package love.crysh.exp;
                public final class Main {
                    public static void main(String[] args) throws Exception {
                        System.out.println("BUSINESS_EXECUTED");
                        if (other.Worker.run() != 12) throw new AssertionError();
                        Subject.class.getDeclaredMethod("lookup", BlockPos.class);
                        var field = love.crysh.mixinta.runtime.TypedOverwriteRuntime.class.getDeclaredField("result");
                        field.setAccessible(true);
                        var snapshotHolder = field.get(null);
                        field = snapshotHolder.getClass().getDeclaredField("outputs");
                        field.setAccessible(true);
                        var outputs = (java.util.Map<String, byte[]>) field.get(snapshotHolder);
                        var worker = new org.objectweb.asm.tree.ClassNode();
                        new org.objectweb.asm.ClassReader(outputs.get("other/Worker")).accept(worker, 0);
                        for (var method : worker.methods) {
                            for (var instruction : method.instructions) {
                                if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call
                                        && (call.owner.equals("java/lang/Long") || call.name.equals("asLong"))) {
                                    throw new AssertionError("Original element representation " + call.name);
                                }
                            }
                        }
                        System.out.println("CUSTOM_CONTAINER_BYTECODE_VERIFIED");
                        System.out.println("RESULT=12");
                    }
                }
                """);
        int firstRule = REFERENCE_MIXIN.indexOf("@love.crysh.mixinta.anno.TypeRule");
        String overwrites = REFERENCE_MIXIN.substring(0, firstRule);
        String binding = MIXIN_PACKAGE + ".SubjectMixin.lookup(Llove/crysh/exp/BlockPos;)I";
        String ruleMethods = REFERENCE_MIXIN.substring(firstRule);
        Map<String, String> mixins;
        if (scenario.equals("mixin")) {
            String subjectMixin = mixin("SubjectMixin", 1000, overwrites + ruleMethods)
                    .replace("public class SubjectMixin", containerDeclarations + " public class SubjectMixin");
            mixins = Map.of("SubjectMixin", subjectMixin);
        } else {
            String boundRuleMethods = bindRulesToOverwrite(ruleMethods, binding);
            String ruleMixin = mixin("RulesMixin", 1000, boundRuleMethods)
                    .replace("public class RulesMixin", containerDeclarations + " public class RulesMixin");
            mixins = Map.of("SubjectMixin", mixin("SubjectMixin", 1000, overwrites), "RulesMixin", ruleMixin);
        }
        Result result = launch(app, mixins, List.of());
        if (scenario.equals("invalid")) {
            result.failure("INVALID_CONTAINER_RULE", "Invalid erased element parameter");
        } else if (scenario.equals("escape")) {
            result.failure("ESCAPED_CONTAINER", "Box", "channels=[0]");
        } else {
            result.success();
            result.contains("RESULT=12", "CUSTOM_CONTAINER_BYTECODE_VERIFIED");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"field", "array", "call", "capture"})
    void rejectsUncoveredContainerEffectsBeforeBusinessStarts(String scenario) throws Exception {
        String operation = switch (scenario) {
            case "field" -> "saved = queue;";
            case "array" -> "Object[] array = new Object[1]; array[0] = queue;";
            case "call" -> "expose(queue, queue);";
            default -> "Runnable task = () -> queue.clear();";
        };
        Map<String, String> app = new LinkedHashMap<>();
        app.put("love.crysh.exp.BlockPos", "package love.crysh.exp; public record BlockPos(long value) { public long asLong(){return value;} }");
        app.put("love.crysh.exp.Subject", """
                package love.crysh.exp;
                public final class Subject {
                    public static Object saved;
                    public static native void expose(Object first, Object second);
                    public static int lookup(long value) { return (int)value; }
                    public static int run() {
                        java.util.Queue<Long> queue = new java.util.ArrayDeque<>();
                        queue.add(new BlockPos(12).asLong());
                        %s
                        return lookup(queue.poll());
                    }
                }
                """.formatted(operation));
        app.put("love.crysh.exp.Main", """
                package love.crysh.exp;
                public final class Main {
                    public static void main(String[] args) {
                        System.out.println("BUSINESS_EXECUTED");
                        System.out.println(Subject.run());
                    }
                }
                """);
        List<String> options = scenario.equals("call") ? List.of("-Dmixinta.diagnostics=verbose") : List.of();
        Result result = launch(app, Map.of("SubjectMixin", mixin("SubjectMixin", 1000, REFERENCE_MIXIN)), options);
        result.failure(scenario.equals("call") ? "UNKNOWN_CONTAINER_USE" : "ESCAPED_CONTAINER",
                "channels=[0]", "allocation=java/util/ArrayDeque", "lookup", "poll");
        if (scenario.equals("call")) {
            result.contains("2 unresolved constraints", "argument=0", "argument=1", "escape=UNKNOWN");
            result.contains("Callee summary love/crysh/exp/Subject.expose", "body=false", "effects=0", "composition=unresolved");
        } else {
            result.contains("escape=ESCAPED");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"typed", "native"})
    void sameDescriptorUsesExplicitTaConflictOrNativePriority(String kind) throws Exception {
        String annotation = kind.equals("typed") ? TYPED : "@org.spongepowered.asm.mixin.Overwrite";
        Result result = launch(application("public static int div(int a,int b){return a/b;}",
                "System.out.println(\"RESULT=\" + Caller.run());"), Map.of(
                "high.SubjectMixin", mixin("high.SubjectMixin", 2000, annotation + " public static int div(int a,int b){return 77;}"),
                "low.SubjectMixin", mixin("low.SubjectMixin", 1000, annotation + " public static int div(int a,int b){return 88;}")), List.of());
        if (kind.equals("typed")) result.failure("DUPLICATE_TARGET");
        else {
            result.success();
            result.contains("RESULT=77");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"typed", "native"})
    void sameDescriptorUsesExplicitTaFinalFailureOrNativeProtection(String kind) throws Exception {
        String annotation = kind.equals("typed") ? TYPED : "@org.spongepowered.asm.mixin.Overwrite";
        Result result = launch(application("@org.spongepowered.asm.mixin.Final public static int div(int a,int b){return a/b;}",
                "System.out.println(\"RESULT=\" + Caller.run());"), Map.of("SubjectMixin", mixin("SubjectMixin", 1000,
                annotation + " public static int div(int a,int b){return 77;}")), List.of());
        if (kind.equals("typed")) result.failure("FINAL_TARGET");
        else {
            result.success();
            result.contains("RESULT=2", "Overwrite prohibited for @Final");
        }
    }

    @Test
    void aggregatesHandlesAcrossCallersBeforeBusinessStarts() throws Exception {
        Map<String, String> app = application("public static int div(int a,int b){return a/b;}", "");
        app.put("love.crysh.exp.Caller", "package love.crysh.exp; public class Caller {public static Object ref(){return (java.util.function.IntBinaryOperator)Subject::div;}}");
        app.put("love.crysh.exp.OtherCaller", "package love.crysh.exp; public class OtherCaller {public static Object ref(){return (java.util.function.IntBinaryOperator)Subject::div;}}");
        Result result = launch(app, Map.of("SubjectMixin", mixin("SubjectMixin", 1000,
                TYPED + " public static int div(double a,double b){return (int)(a/b);}")), List.of());
        result.failure("2 unresolved constraints", "METHOD_HANDLE_NOT_IMPLEMENTED",
                "Caller.ref", "OtherCaller.ref");
    }

    @Test
    void aggregatesPreparationErrorsAndPropagatesIgnoredPluginFailure() throws Exception {
        Result result = launch(application("public static int div(int a,int b){return a/b;}", ""),
                Map.of("SubjectMixin", mixin("SubjectMixin", 1000,
                        TYPED + " public static double div(boolean a,double b){return 1;}")), List.of());
        result.failure("RETURN_TYPE_NOT_IMPLEMENTED", "PARAMETER_CONVERSION_NOT_IMPLEMENTED");
    }

    @Test
    void rejectsDuplicateClaims() throws Exception {
        String body = TYPED + " public static int div(double a,double b){return 1;}";
        Result result = launch(application("public static int div(int a,int b){return a/b;}", ""),
                Map.of("SubjectMixin", mixin("SubjectMixin", 1000, body), "other.SubjectMixin", mixin("other.SubjectMixin", 900, body)), List.of());
        result.failure("DUPLICATE_TARGET", "SIGNATURE_COLLISION");
    }

    @Test
    void parameterMigrationRejectsFinal() throws Exception {
        Result result = launch(application("@org.spongepowered.asm.mixin.Final public static int div(int a,int b){return a/b;}", ""),
                Map.of("SubjectMixin", mixin("SubjectMixin", 1000,
                        TYPED + " public static int div(double a,double b){return 1;}")), List.of());
        result.failure("FINAL_TARGET");
    }

    @ParameterizedTest
    @ValueSource(strings = {"overwrite", "inject", "unchanged-overwrite", "unchanged-inject"})
    void detectsChangesToOriginalMethod(String operation) throws Exception {
        String conflict = operation.endsWith("overwrite")
                ? "@org.spongepowered.asm.mixin.Overwrite public static int div(int a,int b){return 9;}"
                : """
                    @org.spongepowered.asm.mixin.injection.Inject(method="div(II)I",at=@org.spongepowered.asm.mixin.injection.At("HEAD"))
                    private static void before(int a,int b,org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<Integer> callback){}
                    """;
        Result result = launch(application("public static int div(int a,int b){return a/b;}", ""), Map.of(
                "SubjectMixin", mixin("SubjectMixin", 1000, TYPED + " public static int div("
                        + (operation.startsWith("unchanged-") ? "int a,int b" : "double a,double b") + "){return 1;}"),
                "conflict.SubjectMixin", mixin("conflict.SubjectMixin", 900, conflict)), List.of());
        result.failure("TARGET_CHANGED_AFTER_PREPARATION");
    }

    @Test
    void agentAttachFailureStopsStartup() throws Exception {
        Result result = launch(application("public static int div(int a,int b){return a/b;}", ""),
                Map.of("SubjectMixin", mixin("SubjectMixin", 1000,
                        TYPED + " public static int div(double a,double b){return 1;}")), List.of("-XX:-EnableDynamicAgentLoading"));
        result.failure("MixinTA agent attachment failed");
    }

    @Test
    void ordinaryEntrypointsCanUseTargetsBeforeAnExplicitInitializeCall() throws Exception {
        String bootstrap = """
                package fixture;
                public class Bootstrap implements net.fabricmc.api.ModInitializer {
                    public void onInitialize() {
                        try {
                            Class.forName("love.crysh.exp.Subject", false, getClass().getClassLoader());
                            System.out.println("AUTOMATIC_INITIALIZATION_READY");
                        } catch (ClassFormatError expected) {
                            System.out.println("EARLY_DEFINITION_REJECTED");
                        } catch (ClassNotFoundException failure) {
                            throw new AssertionError(failure);
                        }
                        love.crysh.mixinta.runtime.TypedOverwriteRuntime.initialize();
                    }
                }
                """;
        Result result = launch(application("public static int div(int a,int b){return a/b;}", ""),
                Map.of("SubjectMixin", mixin("SubjectMixin", 1000,
                        TYPED + " public static int div(double a,double b){return 1;}")), List.of(),
                Map.of("fixture.Bootstrap", bootstrap));
        result.success();
        result.contains("AUTOMATIC_INITIALIZATION_READY");
        assertFalse(result.log().contains("EARLY_DEFINITION_REJECTED"), result.log());
    }

    @Test
    void cachesMixinResultsAndInvokesPluginsOnce() throws Exception {
        String plugin = """
                package fixture;
                public class Plugin implements org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin {
                    public static int applications;
                    public void onLoad(String name){love.crysh.mixinta.runtime.TypedOverwriteRuntime.prepare();}
                    public String getRefMapperConfig(){return null;}
                    public boolean shouldApplyMixin(String target,String mixin){return true;}
                    public void acceptTargets(java.util.Set<String> own,java.util.Set<String> other){}
                    public java.util.List<String> getMixins(){return null;}
                    public void preApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,
                            org.spongepowered.asm.mixin.extensibility.IMixinInfo info){}
                    public void postApply(String name,org.objectweb.asm.tree.ClassNode node,String mixin,
                            org.spongepowered.asm.mixin.extensibility.IMixinInfo info){
                        var method=node.methods.stream().filter(value->value.desc.equals("(DD)I") && value.visibleAnnotations != null
                            && value.visibleAnnotations.stream().anyMatch(annotation->annotation.desc.equals(
                                "Llove/crysh/mixinta/anno/TypedOverwrite;"))).findFirst().orElseThrow();
                        applications++;
                        for(int index=0;index<applications;index++) method.instructions.insert(new org.objectweb.asm.tree.InsnNode(0));
                    }
                }
                """;
        String bootstrap = """
                package fixture;
                public class Bootstrap implements net.fabricmc.api.ModInitializer {
                    public void onInitialize() {
                        love.crysh.mixinta.runtime.TypedOverwriteRuntime.initialize();
                        try {Class.forName("love.crysh.exp.Subject", false, getClass().getClassLoader());}
                        catch (ClassNotFoundException failure){throw new AssertionError(failure);}
                        System.out.println("APPLICATIONS=" + Plugin.applications);
                    }
                }
                """;
        Result result = launch(application("public static int div(int a,int b){return a/b;}",
                "System.out.println(\"RESULT=\" + Caller.run());"),
                Map.of("SubjectMixin", mixin("SubjectMixin", 1000,
                        TYPED + " public static int div(double a,double b){return 1;}")), List.of(),
                Map.of("fixture.Plugin", plugin, "fixture.Bootstrap", bootstrap));
        result.success();
        result.contains("APPLICATIONS=1", "RESULT=1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"compatible", "independent", "conflict", "rules", "boxed", "primitive", "transfer", "missing", "null", "external", "unknown-merge"})
    void coordinatesRepresentationRequirementsThroughRealMixin(String scenario) throws Exception {
        boolean independent = scenario.equals("independent");
        boolean cross = List.of("boxed", "primitive", "transfer").contains(scenario);
        boolean compatible = scenario.equals("compatible") || cross || scenario.equals("missing")
                || scenario.equals("external") || scenario.equals("unknown-merge");
        String type = compatible || scenario.equals("rules") ? "BlockPos" : "OtherPos";
        String rules = """
                package fixture;
                import love.crysh.exp.BlockPos;
                import love.crysh.exp.OtherPos;
                public class %s {
                    public static int sources;
                    public static %s keep(BlockPos value) { sources++; return %s; }
                    public static %s read(%s value) { return java.util.Objects.requireNonNull(value); }
                    public static long encode(%s value) { return value.value(); }
                }
                """;
        Map<String, String> helpers = Map.of(
                "fixture.RulesA", rules.formatted("RulesA", "BlockPos", "value", "BlockPos", "BlockPos", "BlockPos"),
                "fixture.RulesB", rules.formatted("RulesB", type, type.equals("BlockPos") ? "value" : "new OtherPos(value.value())",
                        type, type, type));
        String methods = """
                public static int first(long value) { return (int)value; }
                public static int second(long value) { return (int)value; }
                public static long legacy(long a, double b, long c) { return a + (long)b + c; }
                public static long run() {
                    java.util.Queue<Long> a = new java.util.ArrayDeque<>();
                    java.util.Queue<Long> b = %s;
                    a.add(new BlockPos(12).asLong());
                    %s
                    long av=a.peek(); long bv=b.peek();
                    return first(av) + second(bv) + legacy(av, 4.0, bv);
                }
                """.formatted(independent ? "new java.util.ArrayDeque<>()" : "a",
                        independent ? "b.add(new BlockPos(3).asLong());" : "");
        String body = switch (scenario) {
            case "boxed", "primitive" -> """
                    %s value = new BlockPos(12).asLong();
                    java.util.Queue<Long> a = new java.util.ArrayDeque<>();
                    java.util.Queue<Long> b = new java.util.ArrayDeque<>();
                    a.add(value); b.add(value);
                    return first(a.peek()) + second(b.peek());
                    """.formatted(scenario.equals("boxed") ? "Long" : "long");
            case "transfer" -> """
                    java.util.Queue<Long> a = new java.util.ArrayDeque<>();
                    java.util.Queue<Long> b = new java.util.ArrayDeque<>();
                    a.add(new BlockPos(12).asLong()); b.add(a.peek());
                    return first(a.peek()) + second(b.peek());
                    """;
            case "missing", "external" -> """
                    java.util.Queue<Long> a = new java.util.ArrayDeque<>();
                    a.add(%s); %s
                    return first(a.peek()) + second(a.peek());
                    """.formatted(scenario.equals("missing") ? "12L" : "new BlockPos(12).asLong()",
                            scenario.equals("external") ? "a.toArray();" : "");
            case "unknown-merge" -> """
                    java.util.Queue<Long> local = new java.util.ArrayDeque<>();
                    local.add(new BlockPos(12).asLong());
                    java.util.Queue<Long> merged = flag ? local : external;
                    return first(merged.peek()) + second(local.peek());
                    """;
            case "null" -> """
                    Long empty = null;
                    java.util.Queue<Long> a = new java.util.LinkedList<>();
                    java.util.Queue<Long> b = new java.util.LinkedList<>();
                    a.add(new BlockPos(12).asLong()); a.add(empty);
                    b.add(new BlockPos(3).asLong()); b.add(empty);
                    return first(a.peek()) + second(b.peek());
                    """;
            default -> null;
        };
        if (body != null) {
            String fields = scenario.equals("unknown-merge")
                    ? "public static boolean flag; public static java.util.Queue<Long> external;" : "";
            methods = methods.substring(0, methods.indexOf("public static long run()")) + fields
                    + "public static long run(){" + body + "}";
        }
        Map<String, String> app = new LinkedHashMap<>();
        app.put(SUBJECT, "package love.crysh.exp; public final class Subject {" + methods + "}");
        app.put("love.crysh.exp.BlockPos", "package love.crysh.exp; public record BlockPos(long value){public long asLong(){return value;}}");
        app.put("love.crysh.exp.OtherPos", "package love.crysh.exp; public record OtherPos(long value){}");
        app.put("love.crysh.exp.Main", """
                package love.crysh.exp;
                public class Main {
                    public static void main(String[] args) throws Exception {
                        System.out.println("BUSINESS_EXECUTED");
                        System.out.println("RESULT=" + Subject.run());
                        int sources = Class.forName("fixture.RulesA").getField("sources").getInt(null)
                                + Class.forName("fixture.RulesB").getField("sources").getInt(null);
                        System.out.println("SOURCES=" + sources);
                        Subject.class.getDeclaredMethod("first", BlockPos.class);
                        Subject.class.getDeclaredMethod("second", %s.class);
                        var field = love.crysh.mixinta.runtime.TypedOverwriteRuntime.class.getDeclaredField("result");
                        field.setAccessible(true);
                        var snapshotHolder = field.get(null);
                        field = snapshotHolder.getClass().getDeclaredField("outputs");
                        field.setAccessible(true);
                        var snapshots = (java.util.Map<String, byte[]>) field.get(snapshotHolder);
                        var node = new org.objectweb.asm.tree.ClassNode();
                        new org.objectweb.asm.ClassReader(snapshots.get("love/crysh/exp/Subject")).accept(node, 0);
                        var run = node.methods.stream().filter(method -> method.name.equals("run")).findFirst().orElseThrow();
                        for (var instruction : run.instructions) {
                            if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call
                                    && call.owner.equals("java/lang/Long")) throw new AssertionError("Boxing survived: " + call.name);
                        }
                        System.out.println("BATCH_BYTECODE_VERIFIED");
                    }
                }
                """.formatted(type));
        String declarations = """
                @love.crysh.mixinta.anno.TypedOverwrite(method="first(J)I")
                public static int first(love.crysh.exp.BlockPos value){return (int)value.value();}
                @love.crysh.mixinta.anno.TypedOverwrite(method="second(J)I")
                public static int second(love.crysh.exp.%s value){return (int)value.value();}
                """.formatted(type);
        String first = MIXIN_PACKAGE + ".SubjectMixin.first(Llove/crysh/exp/BlockPos;)I";
        String second = MIXIN_PACKAGE + ".SubjectMixin.second(Llove/crysh/exp/" + type + ";)I";
        String boundRules = ruleDelegates("RulesA", "BlockPos", compatible ? List.of(first, second) : List.of(first));
        if (!compatible) boundRules += ruleDelegates("RulesB", type, List.of(second));
        Result result = launch(app, Map.of(
                "SubjectMixin", mixin("SubjectMixin", 1000, declarations),
                "SubjectRulesMixin", mixin("SubjectRulesMixin", 1000, boundRules)), List.of(), helpers);
        if (cross || scenario.equals("compatible") || independent || scenario.equals("null")) {
            result.success();
            int expected = cross ? 24 : scenario.equals("null") ? 15 : compatible ? 52 : 34;
            result.contains("RESULT=" + expected, "SOURCES=" + (compatible ? 1 : 2), "BATCH_BYTECODE_VERIFIED");
        } else {
            String code = switch (scenario) {
                case "conflict" -> "CONTAINER_FACT_CONFLICT";
                case "missing" -> "MISSING_PRODUCER_RULE";
                case "external" -> "UNKNOWN_CONTAINER_USE";
                case "unknown-merge" -> "UNRESOLVED_CONTAINER";
                default -> "REPRESENTATION_RULE_CONFLICT";
            };
            result.failure(code,
                    "Storage:", "Channel:", "Operation:", "Analysis failed. No transformations published.");
            if (scenario.equals("external")) result.contains("Operation: UNKNOWN_OPERATION");
            if (scenario.equals("unknown-merge")) result.contains("State: UNKNOWN", "Operation: READ");
            assertFalse(result.log().contains("OUTPUT_VERIFICATION_FAILED"), result.log());
        }
    }

    private static Map<String, String> application(String method, String main) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("love.crysh.exp.Subject", "package love.crysh.exp; public final class Subject {" + method + "}");
        sources.put("love.crysh.exp.Caller", "package love.crysh.exp; public class Caller {public static int run(){return Subject.div(10,4);}}");
        sources.put("love.crysh.exp.Main", "package love.crysh.exp; public final class Main {public static void main(String[] args) throws Exception {"
                + "System.out.println(\"BUSINESS_EXECUTED\");" + main + "}}");
        return sources;
    }

    private static String ruleDelegates(String owner, String representation, List<String> bindings) {
        StringBuilder methods = new StringBuilder();
        for (String kind : List.of("SOURCE", "READ", "ENCODE")) {
            for (String binding : bindings) methods.append("@love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.")
                    .append(kind).append(",overwrite=\"").append(binding).append("\"")
                    .append(kind.equals("SOURCE") ? ",method=\"love.crysh.exp.BlockPos.asLong()J\"" : "").append(")");
            String name = kind.equals("SOURCE") ? "keep" : kind.equals("READ") ? "read" : "encode";
            methods.append("private static ").append(kind.equals("ENCODE") ? "long" : "love.crysh.exp." + representation)
                    .append(' ').append(owner).append('$').append(name).append('(')
                    .append("love.crysh.exp.").append(kind.equals("SOURCE") ? "BlockPos" : representation)
                    .append(" value){return fixture.").append(owner).append('.').append(name).append("(value);}");
        }
        return methods.toString();
    }

    private static String mixin(String name, int priority, String body) {
        String qualifiedName = MIXIN_PACKAGE + "." + name;
        int separator = qualifiedName.lastIndexOf('.');
        return "package " + qualifiedName.substring(0, separator) + "; @org.spongepowered.asm.mixin.Mixin(targets=\"" + SUBJECT
                + "\", remap=false, priority=" + priority + ") public class " + qualifiedName.substring(separator + 1) + " {" + body + "}";
    }

    private static String bindRulesToOverwrite(String rules, String overwrite) {
        return rules
                .replace("@love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE, method=\"love.crysh.exp.BlockPos.asLong()J\")",
                        "@love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE, method=\"love.crysh.exp.BlockPos.asLong()J\", overwrite=\"" + overwrite + "\")")
                .replace("@love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ENCODE)",
                        "@love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ENCODE, overwrite=\"" + overwrite + "\")")
                .replace("@love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.READ)",
                        "@love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.READ, overwrite=\"" + overwrite + "\")");
    }

    private Result launch(Map<String, String> app, Map<String, String> mixins, List<String> vmOptions) throws Exception {
        return launch(app, mixins, vmOptions, Map.of());
    }

    private Result launch(Map<String, String> app, Map<String, String> mixins, List<String> vmOptions,
            Map<String, String> helpers) throws Exception {
        return launch(app, mixins, vmOptions, helpers, Map.of());
    }

    private Result launch(Map<String, String> app, Map<String, String> mixins, List<String> vmOptions,
            Map<String, String> helpers, Map<String, byte[]> resources) throws Exception {
        Path appClasses = compile("app", app, List.of());
        Map<String, String> mixinSources = new LinkedHashMap<>();
        mixins.forEach((name, source) -> mixinSources.put(MIXIN_PACKAGE + "." + name, source));
        mixinSources.putAll(helpers);
        mixinSources.putIfAbsent("fixture.Bootstrap", """
                package fixture;
                public final class Bootstrap implements net.fabricmc.api.ModInitializer {
                    public void onInitialize() { }
                }
                """);
        Path modClasses = compile("mod", mixinSources, List.of(appClasses));
        Path appJar = temporary.resolve("app.jar");
        jar(appJar, classEntries(appClasses));
        Path run = Files.createDirectories(temporary.resolve("run"));
        Path mods = Files.createDirectories(run.resolve("mods"));
        Map<String, byte[]> modEntries = classEntries(modClasses);
        modEntries.putAll(resources);
        String nested = "META-INF/jars/mixin-type-analysis-0.1.0-Snapshot.jar";
        String entrypoint = "fixture.Bootstrap";
        try (JarFile packaged = new JarFile(PROJECT.resolve("target/exp-fabric-testmod-0.1.0-Snapshot.jar").toFile())) {
            for (String resource : List.of(nested)) {
                try (var input = packaged.getInputStream(packaged.getJarEntry(resource))) {
                    modEntries.put(resource, input.readAllBytes());
                }
            }
        }
        String metadata = """
                {"schemaVersion":1,"id":"integration_fixture","version":"1.0.0","environment":"*",
                 "entrypoints":{"main":["%s"]},"mixins":["fixture.mixins.json"],
                 "depends":{"mixinta":"*"},"jars":[{"file":"%s"}]}
                """.formatted(entrypoint, nested);
        modEntries.put("fabric.mod.json", metadata.getBytes(StandardCharsets.UTF_8));
        String plugin = helpers.containsKey("fixture.Plugin") ? "\"plugin\":\"fixture.Plugin\"," : "";
        modEntries.put("fixture.mixins.json", ("""
                {"required":true,"package":"fixture.mixin","compatibilityLevel":"JAVA_25",
                 %s"mixins":[%s],"injectors":{"defaultRequire":1}}
                """).formatted(plugin,
                strings(mixins.keySet().stream().toList())).getBytes(StandardCharsets.UTF_8));
        jar(mods.resolve("fixture.jar"), modEntries);
        Path bridge = PROJECT.getParent().resolve("exp-fabric/target");
        Path testRuntime = PROJECT.resolve("target/test-runtime");
        assertTrue(Files.isRegularFile(bridge.resolve("exp-fabric-0.1.0-Snapshot.jar")), "Build exp-fabric before verify");
        List<String> command = new ArrayList<>();
        String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        command.add(Path.of(System.getProperty("java.home"), "bin", executable).toString());
        command.add("-Djava.awt.headless=true");
        command.add("-Dstdout.encoding=UTF-8");
        command.add("-Dstderr.encoding=UTF-8");
        command.add("-Dexp.fabric.runtimeDir=" + testRuntime);
        command.add("-Dlog4j2.configurationFile=" + testRuntime.resolve("log4j2.xml").toUri());
        command.addAll(vmOptions);
        command.add("-Dexp.fabric.jar=" + appJar);
        command.add("-Dexp.fabric.runDir=" + run);
        command.add("-cp");
        String bridgeLibraries;
        try (var paths = Files.list(bridge.resolve("lib"))) {
            bridgeLibraries = paths.filter(path -> path.getFileName().toString().endsWith(".jar"))
                    .filter(path -> !path.getFileName().toString().matches("(slf4j-api|log4j-api|log4j-core|log4j-slf4j-impl)-.*"))
                    .map(Path::toString)
                    .collect(Collectors.joining(File.pathSeparator));
        }
        command.add(bridge.resolve("exp-fabric-0.1.0-Snapshot.jar") + File.pathSeparator + bridgeLibraries
                + File.pathSeparator + testRuntime.resolve("lib") + "/*");
        command.add("love.crysh.exp.fabric.Launcher");
        Path log = temporary.resolve("child.log");
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "Child JVM timeout, log at " + log);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(10, TimeUnit.SECONDS);
            }
        }
        return new Result(process.exitValue(), Files.readString(log));
    }

    private Path compile(String directory, Map<String, String> sources, List<Path> extraClasspath) throws IOException {
        Path root = Files.createDirectories(temporary.resolve(directory));
        Path classes = Files.createDirectories(root.resolve("classes"));
        List<String> arguments = new ArrayList<>(List.of("--release", "25", "-proc:none", "-encoding", "UTF-8", "-d", classes.toString(), "-classpath"));
        String extras = extraClasspath.stream().map(Path::toString).collect(Collectors.joining(File.pathSeparator));
        arguments.add(System.getProperty("java.class.path") + File.pathSeparator + extras);
        for (var entry : sources.entrySet()) {
            Path source = root.resolve(entry.getKey().replace('.', '/') + ".java");
            Files.createDirectories(source.getParent());
            Files.writeString(source, entry.getValue());
            arguments.add(source.toString());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, arguments.toArray(String[]::new)));
        return classes;
    }

    private static Map<String, byte[]> classEntries(Path directory) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.filter(Files::isRegularFile).sorted().toList()) {
                entries.put(directory.relativize(path).toString().replace('\\', '/'), Files.readAllBytes(path));
            }
        }
        return entries;
    }

    private static void jar(Path target, Map<String, byte[]> entries) throws IOException {
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(target))) {
            for (var entry : entries.entrySet()) {
                output.putNextEntry(new JarEntry(entry.getKey()));
                output.write(entry.getValue());
                output.closeEntry();
            }
        }
    }

    private static String strings(List<String> values) {
        return values.stream().map(value -> "\"" + value + "\"").collect(Collectors.joining(","));
    }

    private record Result(int exitCode, String log) {
        void success() {
            assertEquals(0, exitCode, log);
            contains("BUSINESS_EXECUTED");
        }

        void contains(String... messages) {
            for (String message : messages) {
                assertTrue(log.contains(message), "Missing " + message + "\n" + log);
            }
        }

        void failure(String... messages) {
            assertNotEquals(0, exitCode, log);
            assertFalse(log.contains("BUSINESS_EXECUTED"), log);
            contains(messages);
        }
    }
}
