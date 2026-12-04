package love.crysh.mixinta.analysis.representation;

import love.crysh.mixinta.analysis.AnalysisMetrics;
import love.crysh.mixinta.analysis.container.ContainerAccess;
import love.crysh.mixinta.analysis.container.ContainerAnalysis;
import love.crysh.mixinta.analysis.container.ContainerFlow;
import love.crysh.mixinta.analysis.container.MethodContainerSummary;
import love.crysh.mixinta.analysis.container.StorageSlot;
import love.crysh.mixinta.analysis.declaration.Migration;
import love.crysh.mixinta.analysis.declaration.GenericContainerSignatures;
import love.crysh.mixinta.analysis.declaration.RepresentationMigration;
import love.crysh.mixinta.analysis.plan.ReferenceContainerPlan;
import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.bytecode.InputSymbols;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.model.InstructionLocation;
import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.model.SignaturePosition;
import love.crysh.mixinta.model.SignatureRewrite;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.signature.SignatureReader;
import org.objectweb.asm.signature.SignatureVisitor;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 将候选投影后的容器写入类型与所有读回位置联合验证。 */
public final class ReferenceContainerPlanner {
    private record TypePair(Type original, Type replacement) { }
    private record Read(ContainerAccess access, TypeInsnNode cast, int castIndex, TypePair pair, Set<StorageSlot> slots) { }

    private ReferenceContainerPlanner() { }

    public static ReferenceContainerPlan plan(Map<String, ClassNode> classes, List<Migration> migrations,
            InputSymbols symbols, ClassHierarchy hierarchy, AnalysisMetrics metrics, List<Diagnostic> diagnostics) {
        Map<Type, Type> replacements = replacements(migrations, diagnostics);
        if (!diagnostics.isEmpty()) return ReferenceContainerPlan.empty();
        if (replacements.isEmpty()) return ReferenceContainerPlan.empty();
        var grouped = ContainerAnalysis.analyzeAll(classes, Set.of(), symbols, hierarchy, List.of(Set.of()), metrics);
        ContainerAnalysis analysis = grouped.get(Set.of());
        if (analysis == null || !analysis.failures().isEmpty()) {
            diagnostics.add(new Diagnostic("REFERENCE_CONTAINER_ANALYSIS_FAILED", null, -1, -1,
                    analysis == null ? "Container analysis did not produce its empty-contract group"
                            : analysis.failures().stream().map(ContainerAnalysis.Failure::message).toList().toString()));
            return ReferenceContainerPlan.empty();
        }
        List<Read> reads = new ArrayList<>();
        Set<MethodKey> affectedMethods = new HashSet<>();
        for (ContainerAccess access : analysis.accesses()) {
            if (access.summary() == null || !access.summary().readsElement()
                    || !listElementRead(access.call())) continue;
            MethodNode method = access.flow().source().method();
            AbstractInsnNode[] instructions = method.instructions.toArray();
            int castIndex = nextReal(instructions, access.instruction() + 1);
            if (castIndex < 0 || !(instructions[castIndex] instanceof TypeInsnNode cast)
                    || cast.getOpcode() != Opcodes.CHECKCAST) continue;
            TypePair pair = readPair(cast, replacements);
            if (pair == null) continue;
            if (!access.receivers().unknownOrigins().isEmpty() || access.receivers().nullable()
                    || access.receivers().storages().isEmpty()) {
                diagnostics.add(problem(access, "UNRESOLVED_REFERENCE_CONTAINER_ALIAS",
                        "Read receiver has unknown, nullable, or missing storage origins"));
                continue;
            }
            Set<StorageSlot> slots = access.receivers().slots(access.summary().channel());
            if (slots.isEmpty()) {
                diagnostics.add(problem(access, "UNRESOLVED_REFERENCE_CONTAINER_ALIAS",
                        "Read receiver did not resolve to a storage slot"));
                continue;
            }
            reads.add(new Read(access, cast, castIndex, pair, slots));
            affectedMethods.add(access.flow().source().key());
        }
        if (reads.isEmpty()) return ReferenceContainerPlan.empty();
        List<ReferenceContainerPlan.Cast> casts = new ArrayList<>();
        Set<StorageSlot> migratedSlots = new HashSet<>();
        for (Read read : reads) {
            migratedSlots.addAll(read.slots());
            Set<StorageSlot> unwritten = new HashSet<>();
            for (StorageSlot slot : read.slots()) {
                boolean foundWrite = false;
                for (ContainerAccess access : analysis.accesses()) {
                    int channel = access.summary() == null ? read.access().summary().channel() : access.summary().channel();
                    if (!access.receivers().slots(channel).contains(slot)) continue;
                    if (!access.receivers().unknownOrigins().isEmpty()) {
                        diagnostics.add(problem(access, "UNRESOLVED_REFERENCE_CONTAINER_ALIAS",
                                "A potentially aliased receiver also has unknown origins"));
                        continue;
                    }
                    if (access.summary() == null) {
                        diagnostics.add(problem(access, "UNKNOWN_REFERENCE_CONTAINER_USE",
                                "A potentially aliased container use has no element-effect summary"));
                        continue;
                    }
                    affectedMethods.add(access.flow().source().key());
                    if (!access.summary().writesElement()) continue;
                    foundWrite = true;
                    Type actual = argumentType(access, access.summary().elementParameter(), access.call());
                    if (actual == null || !actual.equals(read.pair().replacement())) {
                        diagnostics.add(problem(access, "UNRESOLVED_REFERENCE_CONTAINER_WRITE",
                                "Migrated storage requires " + read.pair().replacement() + " but this write supplies " + actual));
                    }
                }
                if (!foundWrite) unwritten.add(slot);
            }
            if (!unwritten.isEmpty()) {
                diagnostics.add(problem(read.access(), "UNRESOLVED_REFERENCE_CONTAINER_WRITE",
                        "No compatible producer was proven for storage slots " + unwritten));
            }
            casts.add(new ReferenceContainerPlan.Cast(read.access().flow().source().key(), read.castIndex(),
                    read.pair().original().getInternalName(), read.pair().replacement().getInternalName()));
        }
        affectedMethods.addAll(signatureCarriers(classes, analysis, migratedSlots, replacements, diagnostics));
        List<SignatureRewrite> signatures = signatures(classes, affectedMethods, replacements, diagnostics);
        return new ReferenceContainerPlan(casts, signatures);
    }

    private static Set<MethodKey> signatureCarriers(Map<String, ClassNode> classes, ContainerAnalysis analysis,
            Set<StorageSlot> migratedSlots,
            Map<Type, Type> replacements, List<Diagnostic> diagnostics) {
        Set<MethodKey> result = new HashSet<>();
        Map<MethodKey, ContainerFlow> flows = analysis.flows().stream()
                .collect(java.util.stream.Collectors.toMap(flow -> flow.source().key(), flow -> flow));
        for (MethodContainerSummary summary : analysis.summaries().values()) {
            ClassNode owner = classes.get(summary.method().owner());
            MethodNode method = owner == null ? null
                    : ClassFiles.findMethod(owner, summary.method().name(), summary.method().descriptor());
            if (method == null) continue;
            for (MethodContainerSummary.Parameter parameter : summary.parameters()) {
                var value = new MethodContainerSummary.Value(Set.of(parameter), false);
                var references = analysis.callGraph().resolve(summary.method(), value);
                boolean carriesMigratedStorage = references.unknownOrigins().isEmpty()
                        && references.slots(0).stream().anyMatch(migratedSlots::contains);
                if (!carriesMigratedStorage) continue;
                if (method.signature != null && method.signature.contains("Ljava/util/List")
                        && !validMethodSignature(method.signature)) {
                    diagnostics.add(new Diagnostic("REFERENCE_CONTAINER_SIGNATURE_CONFLICT", summary.method(), -1,
                            parameter.index(), "Malformed method generic signature for a migrated container parameter"));
                    continue;
                }
                if (hasMigratedListElement(method.signature, parameter.index(), replacements)) result.add(summary.method());
            }
            if (method.localVariables == null) continue;
            ContainerFlow flow = flows.get(summary.method());
            if (flow == null) continue;
            for (int entry = 0; entry < method.localVariables.size(); entry++) {
                var local = method.localVariables.get(entry);
                int start = flow.source().indexOf(local.start);
                int end = flow.source().indexOf(local.end);
                boolean carriesMigratedStorage = false;
                for (int index = Math.max(0, start); index < end && index < flow.source().instructionCount(); index++) {
                    var references = flow.aliases().local(index, local.index);
                    if (references != null && references.unknownOrigins().isEmpty()
                            && references.slots(0).stream().anyMatch(migratedSlots::contains)) {
                        carriesMigratedStorage = true;
                        break;
                    }
                }
                if (!carriesMigratedStorage) continue;
                if (local.signature != null && local.signature.contains("Ljava/util/List")
                        && !validTypeSignature(local.signature)) {
                    diagnostics.add(new Diagnostic("REFERENCE_CONTAINER_SIGNATURE_CONFLICT", summary.method(), -1,
                            entry, "Malformed local generic signature for a migrated container"));
                    continue;
                }
                if (hasMigratedListElement(local.signature, replacements)) result.add(summary.method());
            }
        }
        return Set.copyOf(result);
    }

    private static boolean hasMigratedListElement(String methodSignature, int parameter,
            Map<Type, Type> replacements) {
        if (methodSignature == null) return false;
        if (!validMethodSignature(methodSignature)) return false;
        return hasMigratedListElement(GenericContainerSignatures.methodTypeSignature(methodSignature, parameter), replacements);
    }

    private static boolean hasMigratedListElement(String typeSignature, Map<Type, Type> replacements) {
        if (typeSignature == null || !validTypeSignature(typeSignature)) return false;
        for (Type original : replacements.keySet()) {
            try {
                if (GenericContainerSignatures.exactTypeArgument(typeSignature, "java/util/List", 0, List.of())
                        .equals(original)) return true;
            } catch (RuntimeException ignored) {
                // This signature position is not an exact List element of the migrated type.
            }
        }
        return false;
    }

    private static boolean validMethodSignature(String signature) {
        try {
            new SignatureReader(signature).accept(new SignatureVisitor(Opcodes.ASM9) { });
            return true;
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static boolean validTypeSignature(String signature) {
        try {
            new SignatureReader(signature).acceptType(new SignatureVisitor(Opcodes.ASM9) { });
            return true;
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static Map<Type, Type> replacements(List<Migration> migrations, List<Diagnostic> diagnostics) {
        Map<Type, Set<Type>> candidates = new java.util.TreeMap<>(java.util.Comparator.comparing(Type::getDescriptor));
        for (Migration migration : migrations.stream().sorted(java.util.Comparator.comparing(value ->
                value.original().toString() + "->" + value.implementation())).toList()) {
            Type[] before = Type.getArgumentTypes(migration.original().descriptor());
            Type[] after = Type.getArgumentTypes(migration.implementation().descriptor());
            for (int index = 0; index < before.length; index++) addPair(candidates, before[index], after[index]);
            addPair(candidates, Type.getReturnType(migration.original().descriptor()),
                    Type.getReturnType(migration.implementation().descriptor()));
        }
        Map<Type, Type> result = new java.util.LinkedHashMap<>();
        candidates.forEach((original, targets) -> {
            if (targets.size() != 1) {
                diagnostics.add(new Diagnostic("CONFLICTING_REFERENCE_CONTAINER_MIGRATION", null, -1, -1,
                        original + " maps to " + targets));
            } else result.put(original, targets.iterator().next());
        });
        return java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(result));
    }

    private static void addPair(Map<Type, Set<Type>> result, Type before, Type after) {
        if (RepresentationMigration.objectChange(before, after)) {
            result.computeIfAbsent(before, unused -> new java.util.TreeSet<>(java.util.Comparator.comparing(Type::getDescriptor)))
                    .add(after);
        }
    }

    private static TypePair readPair(TypeInsnNode cast, Map<Type, Type> replacements) {
        Type old = Type.getObjectType(cast.desc);
        Type replacement = replacements.get(old);
        return replacement == null ? null : new TypePair(old, replacement);
    }

    private static boolean listElementRead(MethodInsnNode call) {
        return call.name.equals("get") && call.desc.equals("(I)Ljava/lang/Object;")
                && Set.of("java/util/List", "java/util/ArrayList", "java/util/LinkedList").contains(call.owner);
    }

    private static int nextReal(AbstractInsnNode[] instructions, int from) {
        for (int index = from; index < instructions.length; index++) {
            if (instructions[index].getOpcode() >= 0) return index;
        }
        return -1;
    }

    private static Type argumentType(ContainerAccess access, int parameter, MethodInsnNode call) {
        if (parameter < 0 || parameter >= Type.getArgumentTypes(call.desc).length) return null;
        var flow = access.flow().source();
        var value = flow.argument(access.instruction(), call, parameter);
        Set<Type> types = new HashSet<>();
        for (AbstractInsnNode origin : value.origins()) {
            Type type = switch (origin) {
                case LabelNode label -> parameterType(flow.method(), -1 - flow.indexOf(label));
                case MethodInsnNode method -> Type.getReturnType(method.desc);
                case InvokeDynamicInsnNode dynamic -> Type.getReturnType(dynamic.desc);
                case FieldInsnNode field -> Type.getType(field.desc);
                case TypeInsnNode allocation when allocation.getOpcode() == Opcodes.NEW ->
                        Type.getObjectType(allocation.desc);
                case LdcInsnNode ldc when ldc.cst instanceof String -> Type.getObjectType("java/lang/String");
                case LdcInsnNode ldc when ldc.cst instanceof Type -> Type.getObjectType("java/lang/Class");
                default -> null;
            };
            if (type != null && type.getSort() == Type.OBJECT) types.add(type);
        }
        return types.size() == 1 ? types.iterator().next() : null;
    }

    private static Type parameterType(MethodNode method, int local) {
        int slot = (method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
        if (local == 0 && slot == 1) return Type.getObjectType("java/lang/Object");
        for (Type argument : Type.getArgumentTypes(method.desc)) {
            if (slot == local) return argument;
            slot += argument.getSize();
        }
        return null;
    }

    private static List<SignatureRewrite> signatures(Map<String, ClassNode> classes, Set<MethodKey> methods,
            Map<Type, Type> replacements, List<Diagnostic> diagnostics) {
        List<SignatureRewrite> result = new ArrayList<>();
        for (MethodKey key : methods) {
            MethodNode method = ClassFiles.findMethod(classes.get(key.owner()), key.name(), key.descriptor());
            if (method.signature != null) {
                if (!validMethodSignature(method.signature)) {
                    if (method.signature.contains("Ljava/util/List")) {
                        diagnostics.add(new Diagnostic("REFERENCE_CONTAINER_SIGNATURE_CONFLICT", key, -1, -1,
                                "Malformed method generic signature"));
                    }
                    continue;
                }
                Type[] arguments = Type.getArgumentTypes(method.desc);
                int parameter = 0;
                for (Type argument : arguments) {
                    if (argument.getSort() != Type.OBJECT) {
                        parameter++;
                        continue;
                    }
                    for (var entry : replacements.entrySet()) {
                        String oldType = GenericContainerSignatures.methodTypeSignature(method.signature, parameter);
                        if (!hasExactElement(oldType, entry.getKey())) continue;
                        var position = SignaturePosition.methodParameter(key, parameter, "java/util/List", 0);
                        result.add(new SignatureRewrite(position, entry.getKey(), entry.getValue(), List.of()));
                        break;
                    }
                    parameter++;
                }
            }
            if (method.localVariables == null) continue;
            for (int index = 0; index < method.localVariables.size(); index++) {
                var local = method.localVariables.get(index);
                if (local.signature == null) continue;
                if (!validTypeSignature(local.signature)) {
                    if (local.signature.contains("Ljava/util/List")) {
                        diagnostics.add(new Diagnostic("REFERENCE_CONTAINER_SIGNATURE_CONFLICT", key, -1,
                                index, "Malformed local generic signature"));
                    }
                    continue;
                }
                for (var entry : replacements.entrySet()) {
                    if (!hasExactElement(local.signature, entry.getKey())) continue;
                    result.add(new SignatureRewrite(SignaturePosition.localVariable(key, index, "java/util/List", 0),
                            entry.getKey(), entry.getValue(), List.of()));
                    break;
                }
            }
        }
        return List.copyOf(result);
    }

    private static boolean hasExactElement(String signature, Type expected) {
        if (signature == null || !validTypeSignature(signature)) return false;
        try {
            return GenericContainerSignatures.exactTypeArgument(signature, "java/util/List", 0, List.of()).equals(expected);
        } catch (RuntimeException notMatching) {
            return false;
        }
    }

    private static Diagnostic problem(ContainerAccess access, String code, String message) {
        return new Diagnostic(code, access.flow().source().key(), access.instruction(),
                access.summary() == null ? -1 : access.summary().elementParameter(), message);
    }
}
