package love.crysh.mixinta.analysis;

import love.crysh.mixinta.diagnostic.TypedOverwriteException;
import love.crysh.mixinta.testsupport.BytecodeFixtures;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MethodIdentityReuseTest {
    @ParameterizedTest
    @ValueSource(strings = {"swap", "chain", "cycle", "surviving-method", "duplicate-final"})
    void classifiesFinalCollisionsAndUnsupportedIdentityReuseIndependentlyOfDeclarationOrder(String scenario) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("sample.Subject", "package sample;public class Subject {public static int value(int x){return 1;}"
                + "public static int value(long x){return 2;}" + (scenario.equals("cycle") ? "public static int value(double x){return 3;}" : "") + "}");
        List<String> methods = new ArrayList<>();
        methods.add("@love.crysh.mixinta.anno.TypedOverwrite(method=\"value(I)I\")public static int value("
                + (scenario.equals("duplicate-final") ? "double" : "long") + " x){return 10;}");
        if (!scenario.equals("surviving-method")) methods.add(
                "@love.crysh.mixinta.anno.TypedOverwrite(method=\"value(J)I\")public static int value("
                        + (scenario.equals("swap") ? "int" : "double") + " x){return 20;}");
        if (scenario.equals("cycle")) methods.add("@love.crysh.mixinta.anno.TypedOverwrite(method=\"value(D)I\")public static int value(int x){return 30;}");
        List<String> previous = null;
        for (int order = 0; order < 2; order++) {
            if (scenario.equals("duplicate-final")) {
                sources.put("sample.FirstMixin", "package sample;@org.spongepowered.asm.mixin.Mixin(Subject.class)public class FirstMixin{" + methods.getFirst() + "}");
                sources.put("sample.SecondMixin", "package sample;@org.spongepowered.asm.mixin.Mixin(Subject.class)public class SecondMixin{" + methods.get(1) + "}");
            } else {
                sources.put("sample.SubjectMixin", "package sample;@org.spongepowered.asm.mixin.Mixin(Subject.class)public class SubjectMixin{" + String.join("", methods) + "}");
            }
            var fixture = BytecodeFixtures.split(BytecodeFixtures.compile(sources));
            var failure = assertThrows(TypedOverwriteException.class, fixture::prepare);
            String expected = scenario.equals("surviving-method") || scenario.equals("duplicate-final")
                    ? "SIGNATURE_COLLISION" : "METHOD_IDENTITY_REUSE_NOT_IMPLEMENTED";
            assertTrue(failure.diagnostics().stream().allMatch(problem -> problem.code().equals(expected)), failure.getMessage());
            assertEquals(scenario.equals("cycle") ? 3 : scenario.equals("swap") ? 2 : 1, failure.diagnostics().size());
            var current = failure.diagnostics().stream().map(Object::toString).toList();
            if (previous != null) assertEquals(previous, current);
            previous = current;
            if (!scenario.equals("duplicate-final")) Collections.reverse(methods);
        }
    }
}
