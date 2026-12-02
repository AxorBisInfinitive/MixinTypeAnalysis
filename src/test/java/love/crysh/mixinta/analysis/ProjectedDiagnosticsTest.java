package love.crysh.mixinta.analysis;

import love.crysh.mixinta.analysis.plan.MethodBodyProjection;
import love.crysh.mixinta.analysis.representation.MethodBodyRewriteAnalyzer;
import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.bytecode.InputSymbols;
import love.crysh.mixinta.diagnostic.ContainerContext;
import love.crysh.mixinta.diagnostic.DependencyStep;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.diagnostic.MigrationRequirement;
import love.crysh.mixinta.diagnostic.SignatureDiagnosticContext;
import love.crysh.mixinta.model.DependencyKind;
import love.crysh.mixinta.model.ElementState;
import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.model.MigrationKind;
import love.crysh.mixinta.model.ProgramPoint;
import love.crysh.mixinta.model.PropagationEdge;
import love.crysh.mixinta.model.SignaturePosition;
import love.crysh.mixinta.testsupport.BytecodeFixtures;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.MethodInsnNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProjectedDiagnosticsTest {
    @Test
    void mapsSourceExpansionAndChangedParametersToTheFrozenBody() {
        var fixture = BytecodeFixtures.fixture("""
                private static long add(long a, long b) {
                    long extra = new Pos(13).packed();
                    return Legacy.add(a, extra);
                }
                """, """
                @love.crysh.mixinta.anno.TypedRewriteParameter(method="add(JJ)J", remap=false)
                private static Pos add(Pos a, Pos b) { return null; }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.ALGORITHM,
                        method="sample.Legacy.add(JJ)J")
                private static Pos combine(Pos a, Pos b) { return new Pos(a.value() + b.value()); }
                @love.crysh.mixinta.anno.TypeRule(value=love.crysh.mixinta.anno.TypeRule.Kind.SOURCE,
                        method="sample.Pos.packed()J")
                private static Pos keep(Pos value) { return value; }
                """, Map.of(
                "sample.Pos", "package sample; public record Pos(long value) { public long packed() { return value; } }",
                "sample.Legacy", "package sample; public final class Legacy { public static long add(long a, long b) { return a + b; } }"));
        var preparation = fixture.prepare();
        var binding = preparation.parameterRewrites().getFirst();
        var input = BytecodeFixtures.mergeForCoreTest(fixture, preparation);
        List<Diagnostic> diagnostics = new ArrayList<>();
        var nodes = AnalysisClassReader.readAll(input, diagnostics);
        var original = ClassFiles.findMethod(nodes.get("sample/Subject"), "add", "(JJ)J");
        int sourceIndex = -1;
        for (int index = 0; index < original.instructions.size(); index++) {
            if (original.instructions.get(index) instanceof MethodInsnNode call && call.name.equals("packed")) sourceIndex = index;
        }
        assertTrue(sourceIndex >= 0);
        var plan = MethodBodyRewriteAnalyzer.analyze(binding, nodes, Map.of(), InputSymbols.empty(),
                new ClassHierarchy(nodes, getClass().getClassLoader()), diagnostics);
        MethodBodyProjection projection = plan.apply(nodes, diagnostics);
        assertTrue(diagnostics.isEmpty(), diagnostics.toString());
        var projected = ClassFiles.findMethod(nodes.get("sample/Subject"), "add", binding.implementation().descriptor());
        assertEquals(projected.instructions.size(), projection.instructions().size());
        int helperIndex = -1;
        for (int index = 0; index < projected.instructions.size(); index++) {
            if (projected.instructions.get(index) instanceof MethodInsnNode call && call.name.equals("keep")) helperIndex = index;
        }
        assertTrue(helperIndex > sourceIndex);
        assertEquals(sourceIndex, projection.originalPoint(helperIndex).instruction());
        assertEquals(sourceIndex, projection.originalPoint(helperIndex - 1).instruction());
        assertEquals(Opcodes.ALOAD, projected.instructions.get(helperIndex - 1).getOpcode());
        assertEquals(-3, projection.originalPoint(-2).instruction());
        assertEquals("generated entry", projection.originalPoint(0).detail());

        var helper = new MethodKey("sample/Subject", "keep", "(Lsample/Pos;)Lsample/Pos;");
        var use = new ProgramPoint(binding.implementation(), helperIndex, helper.toString(), "operand=0");
        var root = new ProgramPoint(binding.implementation(), -2, binding.implementation().toString());
        var edge = new PropagationEdge(use, root, DependencyKind.SOURCE_RESULT);
        var diagnostic = new Diagnostic("TEST_CONSTRAINT", binding.implementation(), helperIndex, 0,
                "Required representation is unavailable", "test", List.of(edge), List.of())
                .withContext(binding.original(), 0, "J", "Lsample/Pos;", null,
                        List.of(new DependencyStep(use.symbol(), use.instruction(), helper.descriptor(), use.detail())), use.symbol())
                .withContainers(List.of(new ContainerContext(root, "Ljava/util/List;", 0, use,
                        "read", ElementState.UNKNOWN)))
                .withMigrations(List.of(new MigrationRequirement("test", binding.original(), -1, "Lsample/Pos;",
                        List.of(edge), List.of(use), MigrationKind.RETURN_VALUE)));
        var restored = new ProjectedDiagnostics(Map.of(binding.implementation(), projection)).original(diagnostic);
        assertEquals(binding.original(), restored.method());
        assertEquals(sourceIndex, restored.instruction());
        assertEquals(new MethodKey("sample/Pos", "packed", "()J").toString(), restored.failureSymbol());
        assertEquals(sourceIndex, restored.propagation().getFirst().fromPoint().instruction());
        assertEquals(-3, restored.propagation().getFirst().toPoint().instruction());
        assertEquals(sourceIndex, restored.dependencyPath().getFirst().instruction());
        assertEquals("()J", restored.dependencyPath().getFirst().descriptor());
        assertEquals(sourceIndex, restored.containers().getFirst().access().instruction());
        assertEquals(sourceIndex, restored.migrations().getFirst().anchors().getFirst().instruction());

        var replay = AnalysisClassReader.readAll(input, diagnostics);
        assertEquals(projection, plan.apply(replay, diagnostics));
    }

    @Test
    void preservesGlobalDiagnosticsWithoutAMethodLocation() {
        var original = new MethodKey("sample/Subject", "add", "(JJ)J");
        var implementation = new MethodKey("sample/Subject", "add", "(Lsample/Pos;Lsample/Pos;)Lsample/Pos;");
        var projection = new MethodBodyProjection(original, implementation,
                List.of(new ProgramPoint(original, 7, original.toString())), Map.of(0, 0, 1, 2), List.of());
        var diagnostic = new Diagnostic("GLOBAL_FAILURE", null, -1, -1, "Input is unavailable");
        assertEquals(diagnostic, new ProjectedDiagnostics(Map.of(implementation, projection)).original(diagnostic));
    }

    @Test
    void restoresSplitLocalTableEntryIndicesInSignatureDiagnostics() {
        var original = new MethodKey("sample/Subject", "add", "(JJ)J");
        var implementation = new MethodKey("sample/Subject", "add", "(Lsample/Pos;Lsample/Pos;)Lsample/Pos;");
        var projection = new MethodBodyProjection(original, implementation,
                List.of(new ProgramPoint(original, 7, original.toString())), Map.of(0, 0, 1, 2), List.of(0, 1, 1, 2));
        var position = SignaturePosition.localVariable(implementation, 3, "java/util/List", 0);
        var diagnostic = new Diagnostic("SIGNATURE_CONFLICT", implementation, 0, -1, "Incompatible signature")
                .withSignatureContext(new SignatureDiagnosticContext(implementation, position,
                        "J", "Lsample/Pos;", List.of(), "original target", 0));
        var restored = new ProjectedDiagnostics(Map.of(implementation, projection)).original(diagnostic);
        assertEquals(original, restored.signatureContext().position().method());
        assertEquals(2, restored.signatureContext().position().index());
    }

    @Test
    void keepsSymbolicReturnAndSignatureAnchorsDistinctFromParameterZero() {
        var original = new MethodKey("sample/Subject", "add", "(JJ)J");
        var implementation = new MethodKey("sample/Subject", "add", "(Lsample/Pos;Lsample/Pos;)Lsample/Pos;");
        var projection = new MethodBodyProjection(original, implementation,
                List.of(new ProgramPoint(original, 7, original.toString())), Map.of(0, 0, 1, 2), List.of());
        var returned = new ProgramPoint(implementation, -1, "return");
        var signature = new ProgramPoint(implementation, -1, "signature");
        var edge = new PropagationEdge(returned, signature, DependencyKind.TARGET_RETURN);
        var diagnostic = new Diagnostic("SIGNATURE_CONFLICT", implementation, -1, -1, "Incompatible signature",
                "test", List.of(edge), List.of());
        var restored = new ProjectedDiagnostics(Map.of(implementation, projection)).original(diagnostic);
        assertEquals(new ProgramPoint(original, -1, "return"), restored.propagation().getFirst().fromPoint());
        assertEquals(new ProgramPoint(original, -1, "signature"), restored.propagation().getFirst().toPoint());
    }
}
