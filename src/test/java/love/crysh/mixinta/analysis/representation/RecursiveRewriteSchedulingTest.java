package love.crysh.mixinta.analysis.representation;

import love.crysh.mixinta.analysis.AnalysisMetrics;
import love.crysh.mixinta.analysis.declaration.ParameterRewriteBinding;
import love.crysh.mixinta.analysis.declaration.Migration;
import love.crysh.mixinta.analysis.plan.ParameterRewritePlan;
import love.crysh.mixinta.analysis.plan.ParameterRewritePlanner;
import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.bytecode.InputSymbols;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.testsupport.BytecodeFixtures;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class RecursiveRewriteSchedulingTest {
    private static final String ROOT = """
            @love.crysh.mixinta.anno.TypedRewriteParameter(method="run(I)I",recursion=true,remap=false)
            public static double run(double value) { return 0; }
            """;

    private record Result(List<ParameterRewriteBinding> bindings, List<Diagnostic> diagnostics,
            List<ParameterRewritePlan> plans, Map<String, byte[]> output, AnalysisMetrics metrics) { }

    @Test
    void matchesFullRecomputationForMutuallyRecursiveMethods() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                public static int run(int value) { return first(value,2); }
                private static int first(int value,int depth) {
                    return depth == 0 ? value / 2 : second(value,depth-1);
                }
                private static int second(int value,int depth) {
                    return depth == 0 ? value / 2 : first(value,depth-1);
                }
                """, ROOT);
        var incremental = solve(fixture, true);
        var complete = solve(fixture, false);
        assertEquivalent(incremental, complete);
        assertTrue(incremental.metrics().count(AnalysisMetrics.Count.RECURSIVE_CACHE_HITS) > 0);
        assertTrue(incremental.metrics().count(AnalysisMetrics.Count.RECURSIVE_ANALYSES)
                < complete.metrics().count(AnalysisMetrics.Count.RECURSIVE_ANALYSES));
        assertEquals(1.75d, BytecodeFixtures.loader(incremental.output()).loadClass("sample.Subject")
                .getMethod("run", double.class).invoke(null, 3.5d));
    }

    @Test
    void matchesFullRecomputationAcrossStorageFeedback() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                public static int run(int value) { return consume(produce(value)); }
                private static int consume(java.util.List<Integer> values) { return values.get(0) / 2; }
                private static java.util.List<Integer> produce(int value) {
                    java.util.List<Integer> values = new java.util.ArrayList<>();
                    values.add(value);
                    return values;
                }
                """, ROOT);
        var incremental = solve(fixture, true);
        var complete = solve(fixture, false);
        assertEquivalent(incremental, complete);
        assertTrue(incremental.metrics().count(AnalysisMetrics.Count.RECURSIVE_FEEDBACKS) > 0);
        assertEquals(1.75d, BytecodeFixtures.loader(incremental.output()).loadClass("sample.Subject")
                .getMethod("run", double.class).invoke(null, 3.5d));
    }

    @Test
    void preservesTheSameFailureWithoutARecursiveReturnSource() {
        var fixture = BytecodeFixtures.fixture("""
                public static long run() { return first(); }
                private static long first() { return second(); }
                private static long second() { return first(); }
                """, """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run()J",recursion=true,remap=false)
                public static Pos run() { return null; }
                """, Map.of("sample.Pos", "package sample; public record Pos(long value) {}"));
        var incremental = solve(fixture, true);
        var complete = solve(fixture, false);
        assertEquals(complete.bindings(), incremental.bindings());
        assertEquals(complete.diagnostics(), incremental.diagnostics());
        assertTrue(incremental.diagnostics().stream().anyMatch(issue -> issue.code().equals("RECURSIVE_RETURN_UNRESOLVED")), incremental.diagnostics().toString());
        assertTrue(incremental.output().isEmpty());
    }

    @Test
    void matchesFullRecomputationForAReferenceReturnDemandThroughStorage() throws Exception {
        var fixture = BytecodeFixtures.fixture("""
                public static long run() {
                    java.util.List<Long> values = new java.util.ArrayList<>();
                    values.add(new Pos(17).packed());
                    return consume(values);
                }
                private static long consume(java.util.List<Long> values) { return values.get(0); }
                """, """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="run()J",recursion=true,remap=false)
                public static Pos run() { return null; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,method="sample.Pos.packed()J")
                private static Pos keep(Pos value) { return value; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.READ)
                private static Pos read(Pos value) { return java.util.Objects.requireNonNull(value); }
                """, Map.of("sample.Pos", "package sample; public record Pos(long value) { public long packed() { return value; } }"));
        var incremental = solve(fixture,true);
        var complete = solve(fixture,false);
        assertEquivalent(incremental,complete);
        Object value = BytecodeFixtures.loader(incremental.output()).loadClass("sample.Subject").getMethod("run").invoke(null);
        assertEquals(17L,value.getClass().getMethod("value").invoke(value));
    }

    private static Result solve(BytecodeFixtures.Fixture fixture, boolean incremental) {
        var prepared = fixture.prepare();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, prepared);
        var original = ClassFiles.snapshot(input);
        Map<String, ClassNode> nodes = new LinkedHashMap<>();
        input.forEach((name, bytes) -> nodes.put(name, ClassFiles.read(bytes)));
        var hierarchy = new ClassHierarchy(nodes, RecursiveRewriteSchedulingTest.class.getClassLoader());
        var metrics = new AnalysisMetrics();
        var diagnostics = new ArrayList<Diagnostic>();
        var bindings = RecursiveRewriteAnalyzer.expand(prepared.parameterRewrites(), List.of(), Set.of(), nodes,
                hierarchy, diagnostics, metrics, incremental);
        original.forEach((name, bytes) -> assertArrayEquals(bytes, input.get(name)));
        nodes.forEach((name, node) -> assertArrayEquals(ClassFiles.write(ClassFiles.read(original.get(name))), ClassFiles.write(node)));
        if (!diagnostics.isEmpty()) return new Result(bindings, List.copyOf(diagnostics), List.of(), Map.of(), metrics);
        Map<MethodKey, Migration> targets = new LinkedHashMap<>();
        bindings.forEach(binding -> targets.put(binding.original(), new Migration(binding.original(), binding.implementation(), binding.access(), List.of())));
        var facts = new MethodBodyContainerAnalysis(nodes, Set.of(), hierarchy, metrics).solve(bindings, targets, diagnostics);
        List<ParameterRewritePlan> plans = new ArrayList<>();
        for (var binding : bindings) {
            var plan = ParameterRewritePlanner.plan(binding, nodes, targets, InputSymbols.empty(), hierarchy, diagnostics, facts.get(binding.original()));
            if (plan != null) plans.add(plan);
        }
        assertEquals(List.of(), diagnostics);
        plans.forEach(plan -> plan.apply(nodes, diagnostics));
        assertEquals(List.of(), diagnostics);
        Map<String, byte[]> output = new LinkedHashMap<>();
        nodes.forEach((name, node) -> {
            ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
                @Override
                protected String getCommonSuperClass(String first, String second) {
                    return hierarchy.commonSuperType(first, second);
                }
            };
            node.accept(writer);
            output.put(name, writer.toByteArray());
        });
        BytecodeFixtures.verify(output);
        return new Result(bindings, List.copyOf(diagnostics), List.copyOf(plans), output, metrics);
    }

    private static void assertEquivalent(Result incremental, Result complete) {
        assertEquals(complete.bindings(), incremental.bindings());
        assertEquals(complete.diagnostics(), incremental.diagnostics());
        assertEquals(complete.plans(), incremental.plans());
        assertEquals(complete.output().keySet(), incremental.output().keySet());
        complete.output().forEach((name, bytes) -> assertArrayEquals(bytes, incremental.output().get(name), name));
    }
}
