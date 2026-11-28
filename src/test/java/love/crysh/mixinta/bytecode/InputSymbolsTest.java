package love.crysh.mixinta.bytecode;

import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.testsupport.BytecodeFixtures;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.tree.ClassNode;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class InputSymbolsTest {
    @Test
    void rejectsASelectedTemporaryEvenWhenTheSymbolDeclaresAnIndependentAncestor() {
        var bytes = BytecodeFixtures.compile(Map.of(
                "sample.A", "package sample;public class A {public int value(){return 9;}}",
                "sample.B", "package sample;public class B extends A {public int value(){return 2;}}",
                "sample.C", "package sample;public class C extends B {public int run(){return super.value();}}"));
        Map<String, ClassNode> nodes = new LinkedHashMap<>();
        bytes.forEach((name, value) -> nodes.put(name, ClassFiles.read(value)));
        String name = "mixinta$overwrite$temporary";
        ClassFiles.findMethod(nodes.get("sample/A"), "value", "()I").name = name;
        ClassFiles.findMethod(nodes.get("sample/B"), "value", "()I").name = name;
        for (var instruction : ClassFiles.findMethod(nodes.get("sample/C"), "run", "()I").instructions) {
            if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call) { call.owner = "sample/A"; call.name = name; }
        }
        var diagnostics = new java.util.ArrayList<love.crysh.mixinta.diagnostic.Diagnostic>();
        InputSymbols.validateTemporaryReferences(nodes, Set.of(new MethodKey("sample/B", name, "()I")),
                new ClassHierarchy(nodes, getClass().getClassLoader()), diagnostics);
        assertEquals(1, diagnostics.size());
        assertEquals("TEMPORARY_REFERENCE_REMAINS", diagnostics.getFirst().code());
        assertEquals("sample/C", diagnostics.getFirst().method().owner());
    }

    @Test
    void rejectsInheritedTemporaryResiduesAfterTheDeclarationWasRemoved() {
        var bytes = BytecodeFixtures.compile(Map.of(
                "sample.Subject", "package sample; public class Subject {public static int value(){return 1;}}",
                "sample.Middle", "package sample; public class Middle extends Subject {}",
                "sample.Caller", "package sample; public class Caller {public static int run(){return Middle.value();}}"));
        Map<String, ClassNode> nodes = new LinkedHashMap<>();
        bytes.forEach((name, value) -> nodes.put(name, ClassFiles.read(value)));
        var temporary = new MethodKey("sample/Subject", "mixinta$overwrite$temporary", "()I");
        for (var instruction : ClassFiles.findMethod(nodes.get("sample/Caller"), "run", "()I").instructions) {
            if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call && call.name.equals("value")) call.name = temporary.name();
        }
        var diagnostics = new java.util.ArrayList<love.crysh.mixinta.diagnostic.Diagnostic>();
        InputSymbols.validateTemporaryReferences(nodes, Set.of(temporary), new ClassHierarchy(nodes, getClass().getClassLoader()), diagnostics);
        assertEquals(1, diagnostics.size());
        assertEquals("TEMPORARY_REFERENCE_REMAINS", diagnostics.getFirst().code());
        assertTrue(diagnostics.getFirst().message().contains("sample/Middle"));
    }

    @Test
    void freezesSpecialSelectionsByCallerAndInvocationForm() {
        var bytes = BytecodeFixtures.compile(Map.of(
                "sample.A", "package sample; public class A {public int value(){return 1;}}",
                "sample.B", "package sample; public class B extends A {public int value(){return 2;}}",
                "sample.C", "package sample; public class C extends B {public int run(){return super.value()+new A().value();}}",
                "sample.D", "package sample; public class D extends A {public int run(){return super.value();}}"));
        Map<String, ClassNode> nodes = new LinkedHashMap<>();
        bytes.forEach((name, value) -> nodes.put(name, ClassFiles.read(value)));
        var c = new MethodKey("sample/C", "run", "()I");
        var d = new MethodKey("sample/D", "run", "()I");
        var symbol = new MethodKey("sample/A", "value", "()I");
        var selected = new MethodKey("sample/B", "value", "()I");
        for (var instruction : ClassFiles.findMethod(nodes.get(c.owner()), c.name(), c.descriptor()).instructions) {
            if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call && call.name.equals("value")) call.owner = symbol.owner();
        }
        var symbols = InputSymbols.freeze(nodes, Set.of(), Map.of(selected, new MethodKey(selected.owner(), "value", "(D)I")),
                new ClassHierarchy(nodes, getClass().getClassLoader()).readOnlyQueries());
        nodes.get(selected.owner()).methods.removeIf(method -> method.name.equals("value"));
        var output = new ClassHierarchy(nodes, getClass().getClassLoader()).readOnlyQueries();
        assertEquals(symbol, symbols.resolve(symbol, output));
        assertEquals(selected, symbols.select(c, symbol, org.objectweb.asm.Opcodes.INVOKESPECIAL, false, output));
        assertEquals(symbol, symbols.select(d, symbol, org.objectweb.asm.Opcodes.INVOKESPECIAL, false, output));
        assertEquals(symbol, symbols.select(c, symbol, org.objectweb.asm.Opcodes.INVOKEVIRTUAL, false, output));
        assertEquals("(D)I", symbols.effective(symbols.select(c, symbol, org.objectweb.asm.Opcodes.INVOKESPECIAL, false, output)).descriptor());
    }

    @Test
    void preservesPostMixinSymbolsAcrossMethodRemoval() {
        var bytes = BytecodeFixtures.compile(Map.of(
                "sample.Parent", "package sample; public class Parent{public static int value(long x){return 100;}}",
                "sample.Subject", """
                        package sample; public class Subject extends Parent {
                            public static int value(long x){return 200;}
                            public static int addedByMixin(){return 12;}
                            public static int run(){return value(1L)+addedByMixin();}
                        }
                        """));
        Map<String, ClassNode> physical = new LinkedHashMap<>();
        bytes.forEach((name, value) -> physical.put(name, ClassFiles.read(value)));
        var original = new MethodKey("sample/Subject", "value", "(J)I");
        var replacement = new MethodKey("sample/Subject", "value", "(D)I");
        var symbols = InputSymbols.freeze(physical, Set.of(original), Map.of(original, replacement),
                new ClassHierarchy(physical, getClass().getClassLoader()));
        var effective = new LinkedHashMap<String, ClassNode>();
        bytes.forEach((name, value) -> effective.put(name, ClassFiles.read(value)));
        effective.get(original.owner()).methods.removeIf(method -> method.name.equals("value"));
        var hierarchy = new ClassHierarchy(effective, getClass().getClassLoader());
        assertEquals(new MethodKey("sample/Parent", "value", "(J)I"), hierarchy.resolve(original.owner(), original.name(), original.descriptor()));
        assertEquals(original, symbols.resolve(original, hierarchy));
        assertEquals(replacement, symbols.effective(symbols.resolve(original, hierarchy)));
        var introduced = new MethodKey("sample/Subject", "addedByMixin", "()I");
        assertEquals(introduced, symbols.resolve(introduced, hierarchy));
        assertTrue(symbols.references().stream().anyMatch(reference -> introduced.equals(reference.declaration())));
        assertThrows(UnsupportedOperationException.class, () -> symbols.references().clear());
    }
}
