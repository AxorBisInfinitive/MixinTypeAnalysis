package love.crysh.mixinta.analysis.representation;

import love.crysh.mixinta.analysis.container.ContainerAccess;
import love.crysh.mixinta.analysis.container.ContainerAnalysis;
import love.crysh.mixinta.analysis.container.ContainerFlow;
import love.crysh.mixinta.analysis.container.MethodContainerSummary;
import love.crysh.mixinta.analysis.container.ContainerEffects;
import love.crysh.mixinta.analysis.container.ContainerReference;
import love.crysh.mixinta.analysis.container.ContainerSummary;
import love.crysh.mixinta.analysis.container.StorageReferences;
import love.crysh.mixinta.analysis.container.StorageSlot;
import love.crysh.mixinta.analysis.declaration.GenericContainerSignatures;
import love.crysh.mixinta.analysis.declaration.Migration;
import love.crysh.mixinta.analysis.plan.RepresentationPlan;
import love.crysh.mixinta.analysis.plan.ReturnSite;
import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.bytecode.PrimitiveConversions;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.model.InstructionLocation;
import love.crysh.mixinta.model.MigrationEvidence;
import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.model.ProgramPoint;
import love.crysh.mixinta.model.SignaturePosition;
import love.crysh.mixinta.model.SignatureRewrite;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.LocalVariableNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 将扩宽返回值的装箱位置关联到接收它们的容器通道。 */
public final class PrimitiveReturnContainerPlanner {
    private record ElementType(Type original, Type replacement) { }
    private record Seed(MethodKey caller, int boxingInstruction, ElementType elementType, MigrationEvidence evidence) { }
    public record ValueSeed(MethodKey caller, int boxingInstruction, Type original, Type replacement, MigrationEvidence evidence) { }
    private record GenericPosition(String owner, int argument, List<Integer> path) { }
    private record SignatureChange(String signature, List<SignatureRewrite> rewrites) { }

    public record Result(RepresentationPlan plan, List<Diagnostic> diagnostics) {
        public Result {
            diagnostics = List.copyOf(diagnostics);
        }
    }

    private PrimitiveReturnContainerPlanner() { }

    public static Result plan(ContainerAnalysis containers, List<ReturnSite> returns, ClassHierarchy hierarchy) {
        List<ValueSeed> values = new ArrayList<>();
        for (ReturnSite site : returns) {
            ElementType type = elementType(site.migration());
            if (type == null) continue;
            for (int boxing : site.boxingCalls()) {
                values.add(new ValueSeed(site.caller(), boxing, primitive(type.original()), primitive(type.replacement()),
                        new MigrationEvidence("primitive-return:" + site.migration().original(), site.migration().original(), -1,
                                type.replacement().getDescriptor(), List.of(), List.of(new ProgramPoint(site.caller(), boxing, "boxing")))));
            }
        }
        return planValues(containers, values, hierarchy, Set.of());
    }

    static Result planValues(ContainerAnalysis containers, List<ValueSeed> values, ClassHierarchy hierarchy, Set<MethodKey> rewrittenBodies) {
        List<Diagnostic> diagnostics = new ArrayList<>();
        if (containers.callGraph() == null && !containers.failures().isEmpty()) {
            ContainerAnalysis.Failure failure = containers.failures().getFirst();
            if (!values.isEmpty()) {
                diagnostics.add(new Diagnostic("UNRESOLVED_PRIMITIVE_RETURN_CONTAINER", failure.flow().source().key(),
                        -1, -1, "Container propagation could not be analyzed because method dataflow failed: "
                                + failure.message()));
            }
        }
        Map<StorageSlot, List<Seed>> selected = select(containers, values, diagnostics);
        if (selected.isEmpty()) return new Result(emptyPlan(), diagnostics);

        Map<StorageSlot, List<Seed>> compatible = new LinkedHashMap<>();
        for (var entry : selected.entrySet()) {
            List<Seed> seeds = entry.getValue().stream().distinct().toList();
            List<Type> replacements = seeds.stream().map(seed -> seed.elementType().replacement()).distinct().toList();
            if (replacements.size() != 1) {
                Seed seed = seeds.getFirst();
                diagnostics.add(new Diagnostic("PRIMITIVE_RETURN_CONTAINER_WRITE_CONFLICT", seed.caller(),
                        seed.boxingInstruction(), entry.getKey().channel(), "One container element channel has incompatible widened wrapper types " + replacements));
            } else {
                compatible.put(entry.getKey(), seeds);
            }
        }

        for (var entry : compatible.entrySet()) {
            if (containers.effects().state(entry.getKey().storage()) != ContainerEffects.EscapeState.LOCAL) {
                Seed seed = entry.getValue().getFirst();
                diagnostics.add(new Diagnostic("UNRESOLVED_PRIMITIVE_RETURN_CONTAINER", seed.caller(),
                        seed.boxingInstruction(), entry.getKey().channel(), "Selected container storage crosses an unresolved external access boundary"));
            }
        }
        Map<StorageSlot, List<Type>> declaredTypes = localElementTypes(containers, compatible, hierarchy, diagnostics);
        validateWrites(containers, compatible, declaredTypes, hierarchy, diagnostics);

        List<RepresentationPlan.Local> locals = new ArrayList<>();
        List<RepresentationPlan.MethodSignature> methodSignatures = new ArrayList<>();
        List<SignatureRewrite> rewrites = new ArrayList<>();
        for (ContainerFlow flow : containers.flows()) {
            for (int entryIndex = 0; entryIndex < localCount(flow.source().method()); entryIndex++) {
                LocalVariableNode variable = flow.source().method().localVariables.get(entryIndex);
                if (variable.signature == null) continue;
                int start = flow.source().indexOf(variable.start);
                int end = flow.source().indexOf(variable.end);
                String signature = variable.signature;
                List<SignatureRewrite> localRewrites = new ArrayList<>();
                Set<Seed> contributors = new LinkedHashSet<>();
                for (int instruction = Math.max(start, 0); instruction < end; instruction++) {
                    if (!flow.source().reachable(instruction) || variable.index >= flow.source().localCount(instruction)) continue;
                    StorageReferences references = flow.aliases().local(instruction, variable.index);
                    if (references == null) continue;
                    try {
                        SignatureChange change = rewrite(signature, references, compatible, flow.source().key(),
                                SignaturePosition.Kind.LOCAL_VARIABLE, entryIndex, hierarchy);
                        signature = change.signature();
                        localRewrites.addAll(change.rewrites());
                    } catch (SignatureFailure failure) {
                        diagnostics.add(new Diagnostic("PRIMITIVE_RETURN_CONTAINER_SIGNATURE_CONFLICT", failure.method,
                                instruction, failure.local, failure.getMessage()));
                        signature = variable.signature;
                        localRewrites.clear();
                        contributors.clear();
                        break;
                    }
                    for (ContainerReference reference : references.references()) {
                        compatible.entrySet().stream().filter(candidate -> candidate.getKey().equals(reference.slot(candidate.getKey().channel())))
                                .forEach(candidate -> contributors.addAll(candidate.getValue()));
                    }
                }
                if (!signature.equals(variable.signature)) {
                    List<MigrationEvidence> evidence = evidence(List.copyOf(contributors));
                    locals.add(new RepresentationPlan.Local(flow.source().key(), entryIndex, variable.desc, signature,
                            variable.signature, evidence));
                    rewrites.addAll(localRewrites);
                }
            }
            planMethodSignature(flow, containers, compatible, hierarchy, methodSignatures, rewrites, diagnostics);
        }

        List<RepresentationPlan.Edit> edits = readEdits(containers, compatible, diagnostics, rewrittenBodies);
        return new Result(new RepresentationPlan(edits, List.of(), locals, List.of(), List.of(), List.of(),
                methodSignatures, List.of(), rewrites), diagnostics);
    }

    static Map<InstructionLocation, Type> inferValues(ContainerAnalysis containers, List<ValueSeed> values) {
        Map<InstructionLocation, Type> result = new LinkedHashMap<>();
        Map<StorageSlot, List<Seed>> selected = select(containers, values, new ArrayList<>());
        for (ContainerAccess access : containers.accesses()) {
            if (access.summary() == null || !access.summary().readsElement()) continue;
            List<Type> types = access.receivers().slots(access.summary().channel()).stream()
                    .flatMap(slot -> selected.getOrDefault(slot, List.of()).stream())
                    .map(seed -> seed.elementType().replacement()).distinct().toList();
            if (types.size() != 1) continue;
            Type wrapper = types.getFirst();
            MethodKey method = access.flow().source().key();
            AbstractInsnNode read = access.flow().source().instruction(access.instruction());
            result.put(new InstructionLocation(method, access.instruction()), wrapper);
            for (int index = 0; index < access.flow().source().instructionCount(); index++) {
                if (access.flow().source().instruction(index) instanceof MethodInsnNode call && call.getOpcode() != Opcodes.INVOKESTATIC
                        && call.name.endsWith("Value") && Type.getArgumentTypes(call.desc).length == 0
                        && access.flow().source().receiver(index, call).origins().contains(read)
                        && call.owner.startsWith("java/lang/")) {
                    result.put(new InstructionLocation(method, index), primitive(wrapper));
                }
            }
        }
        return Map.copyOf(result);
    }

    private static Map<StorageSlot, List<Seed>> select(ContainerAnalysis containers, List<ValueSeed> values, List<Diagnostic> diagnostics) {
        Map<StorageSlot, List<Seed>> selected = new LinkedHashMap<>();
        for (ValueSeed value : values) {
            ElementType elementType = new ElementType(Type.getObjectType(wrapper(value.original())), Type.getObjectType(wrapper(value.replacement())));
            ContainerFlow flow = containers.flows().stream().filter(candidate -> candidate.source().key().equals(value.caller()))
                    .findFirst().orElse(null);
            if (flow == null) continue;
            int boxingIndex = value.boxingInstruction();
            AbstractInsnNode boxing = flow.source().instruction(boxingIndex);
            for (ContainerAccess access : containers.accesses()) {
                if (access.flow() != flow || access.summary() == null || !writes(access.summary())) continue;
                for (int channel : writtenChannels(access.summary(), flow, access.instruction(), boxing)) {
                    for (ContainerReference reference : access.receivers().references()) {
                        StorageSlot slot = reference.slot(channel);
                        MigrationEvidence evidence = value.evidence();
                        selected.computeIfAbsent(slot, ignored -> new ArrayList<>())
                                .add(new Seed(value.caller(), boxingIndex, elementType, evidence));
                    }
                }
                if ((!access.receivers().unknownOrigins().isEmpty() || access.receivers().references().isEmpty())
                        && hasWrittenValue(flow, access, boxing)) {
                    diagnostics.add(new Diagnostic("UNRESOLVED_PRIMITIVE_RETURN_CONTAINER", value.caller(),
                            access.instruction(), -1, "The migrated boxed value is written through a container reference "
                                    + "with unresolved possible origins"));
                }
            }
        }
        return selected;
    }

    private static void planMethodSignature(ContainerFlow flow, ContainerAnalysis containers,
            Map<StorageSlot, List<Seed>> selected, ClassHierarchy hierarchy,
            List<RepresentationPlan.MethodSignature> methodSignatures, List<SignatureRewrite> rewrites,
            List<Diagnostic> diagnostics) {
        MethodNode method = flow.source().method();
        if (method.signature == null) return;
        List<Integer> entries = java.util.stream.IntStream.range(0, flow.source().instructionCount())
                .filter(flow.source()::reachable).limit(1).boxed().toList();
        if (entries.isEmpty()) return;
        int entry = entries.getFirst();
        List<SignatureRewrite> methodRewrites = new ArrayList<>();
        Set<Seed> contributors = new LinkedHashSet<>();
        int local = (method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
        Type[] parameters = Type.getArgumentTypes(method.desc);
        for (int parameter = 0; parameter < parameters.length; parameter++) {
            StorageReferences references = flow.aliases().local(entry, local);
            if (references != null && selectedReferences(references, selected)) {
                String typeSignature = GenericContainerSignatures.methodTypeSignature(method.signature, parameter);
                if (typeSignature != null) {
                    try {
                        SignatureChange change = rewrite(typeSignature, references, selected, flow.source().key(),
                                SignaturePosition.Kind.METHOD_PARAMETER, parameter, hierarchy);
                        methodRewrites.addAll(change.rewrites());
                        addContributors(contributors, references, selected);
                    } catch (SignatureFailure failure) {
                        diagnostics.add(new Diagnostic("PRIMITIVE_RETURN_CONTAINER_SIGNATURE_CONFLICT", failure.method,
                                -1, failure.local, failure.getMessage()));
                    }
                }
            }
            local += parameters[parameter].getSize();
        }
        MethodContainerSummary summary = containers.summaries().get(flow.source().key());
        if (summary != null && containers.callGraph() != null) {
            for (MethodContainerSummary.Returned returned : summary.returns()) {
                StorageReferences references = containers.callGraph().resolve(flow.source().key(), returned.value());
                if (!selectedReferences(references, selected)) continue;
                String typeSignature = GenericContainerSignatures.methodTypeSignature(method.signature, -1);
                if (typeSignature == null) continue;
                try {
                    SignatureChange change = rewrite(typeSignature, references, selected, flow.source().key(),
                            SignaturePosition.Kind.METHOD_RETURN, -1, hierarchy);
                    methodRewrites.addAll(change.rewrites());
                    addContributors(contributors, references, selected);
                } catch (SignatureFailure failure) {
                    diagnostics.add(new Diagnostic("PRIMITIVE_RETURN_CONTAINER_SIGNATURE_CONFLICT", failure.method,
                            returned.point().instruction(), failure.local, failure.getMessage()));
                }
            }
        }
        if (!methodRewrites.isEmpty()) {
            String signature = GenericContainerSignatures.applyMethodRewrites(method.signature, flow.source().key(), methodRewrites);
            methodSignatures.add(new RepresentationPlan.MethodSignature(flow.source().key(), signature, method.signature,
                    evidence(List.copyOf(contributors))));
            rewrites.addAll(methodRewrites);
        }
    }

    private static boolean selectedReferences(StorageReferences references, Map<StorageSlot, List<Seed>> selected) {
        if (references == null || !references.unknownOrigins().isEmpty()) return false;
        return references.references().stream().anyMatch(reference -> selected.keySet().stream()
                .anyMatch(slot -> reference.slot(slot.channel()).equals(slot)));
    }

    private static void addContributors(Set<Seed> contributors, StorageReferences references,
            Map<StorageSlot, List<Seed>> selected) {
        for (ContainerReference reference : references.references()) {
            for (var entry : selected.entrySet()) {
                if (reference.slot(entry.getKey().channel()).equals(entry.getKey())) contributors.addAll(entry.getValue());
            }
        }
    }

    private static int localCount(MethodNode method) {
        return method.localVariables == null ? 0 : method.localVariables.size();
    }

    private static RepresentationPlan emptyPlan() {
        return new RepresentationPlan(List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of());
    }

    private static ElementType elementType(Migration migration) {
        Type original = Type.getReturnType(migration.original().descriptor());
        Type replacement = Type.getReturnType(migration.implementation().descriptor());
        if (!PrimitiveConversions.isNumeric(original) || !PrimitiveConversions.isNumeric(replacement)) return null;
        String originalWrapper = wrapper(original);
        String replacementWrapper = wrapper(replacement);
        if (originalWrapper == null || replacementWrapper == null) return null;
        return new ElementType(Type.getObjectType(originalWrapper), Type.getObjectType(replacementWrapper));
    }

    static String wrapper(Type primitive) {
        return switch (primitive.getSort()) {
            case Type.BYTE -> "java/lang/Byte";
            case Type.SHORT -> "java/lang/Short";
            case Type.CHAR -> "java/lang/Character";
            case Type.INT -> "java/lang/Integer";
            case Type.LONG -> "java/lang/Long";
            case Type.FLOAT -> "java/lang/Float";
            case Type.DOUBLE -> "java/lang/Double";
            default -> null;
        };
    }

    static Type primitive(Type wrapper) {
        return switch (wrapper.getInternalName()) {
            case "java/lang/Byte" -> Type.BYTE_TYPE;
            case "java/lang/Short" -> Type.SHORT_TYPE;
            case "java/lang/Character" -> Type.CHAR_TYPE;
            case "java/lang/Integer" -> Type.INT_TYPE;
            case "java/lang/Long" -> Type.LONG_TYPE;
            case "java/lang/Float" -> Type.FLOAT_TYPE;
            case "java/lang/Double" -> Type.DOUBLE_TYPE;
            default -> throw new IllegalArgumentException("Unsupported primitive wrapper " + wrapper);
        };
    }

    private static String unboxMethod(Type primitive) {
        return switch (primitive.getSort()) {
            case Type.BYTE -> "byteValue";
            case Type.SHORT -> "shortValue";
            case Type.CHAR -> "charValue";
            case Type.INT -> "intValue";
            case Type.LONG -> "longValue";
            case Type.FLOAT -> "floatValue";
            case Type.DOUBLE -> "doubleValue";
            default -> throw new IllegalArgumentException("Unsupported primitive " + primitive);
        };
    }

    private static boolean writes(ContainerSummary summary) {
        return summary.writesElement();
    }

    private static List<Integer> writtenChannels(ContainerSummary summary, ContainerFlow flow, int instruction,
            AbstractInsnNode source) {
        List<Integer> channels = new ArrayList<>();
        if (summary.elementParameter() >= 0 && argumentContains(flow, instruction, summary.elementParameter(), source)) {
            channels.add(summary.channel());
        }
        if (summary.keyParameter() >= 0 && argumentContains(flow, instruction, summary.keyParameter(), source)) {
            channels.add(0);
        }
        return channels.stream().distinct().toList();
    }

    private static boolean hasWrittenValue(ContainerFlow flow, ContainerAccess access, AbstractInsnNode source) {
        return writtenChannels(access.summary(), flow, access.instruction(), source).size() > 0;
    }

    private static boolean argumentContains(ContainerFlow flow, int instruction, int parameter, AbstractInsnNode source) {
        var call = (MethodInsnNode) flow.source().instruction(instruction);
        var value = flow.source().argument(instruction, call, parameter);
        return value != null && value.origins().contains(source);
    }

    private static Map<StorageSlot, List<Type>> localElementTypes(ContainerAnalysis containers,
            Map<StorageSlot, List<Seed>> selected, ClassHierarchy hierarchy, List<Diagnostic> diagnostics) {
        Map<StorageSlot, Set<Type>> collected = new LinkedHashMap<>();
        for (ContainerFlow flow : containers.flows()) {
            if (flow.source().method().localVariables == null) continue;
            for (int entryIndex = 0; entryIndex < flow.source().method().localVariables.size(); entryIndex++) {
                LocalVariableNode variable = flow.source().method().localVariables.get(entryIndex);
                if (variable.signature == null) continue;
                int start = flow.source().indexOf(variable.start);
                int end = flow.source().indexOf(variable.end);
                for (int index = Math.max(start, 0); index < end; index++) {
                    if (!flow.source().reachable(index) || variable.index >= flow.source().localCount(index)) continue;
                    StorageReferences references = flow.aliases().local(index, variable.index);
                    if (references == null) continue;
                    for (ContainerReference reference : references.references()) {
                        for (var entry : selected.entrySet()) {
                            if (!reference.storage().equals(entry.getKey().storage())
                                    || reference.channel() >= 0 && reference.channel() != entry.getKey().channel()) continue;
                            GenericPosition position = genericPosition(variable.signature, reference, entry.getKey());
                            Seed seed = entry.getValue().getFirst();
                            try {
                                Type current = GenericContainerSignatures.exactTypeArgument(variable.signature,
                                        position.owner(), position.argument(), position.path());
                                Type target = seed.elementType().replacement();
                                Type declared = current.equals(seed.elementType().original()) || current.equals(target)
                                        ? target : hierarchy.isAssignable(current.getInternalName(), target.getInternalName())
                                                ? current : null;
                                if (declared == null) {
                                    throw new IllegalArgumentException("Declared element type " + current
                                            + " cannot hold migrated values of type " + target);
                                }
                                if (!hierarchy.isAssignable(declared.getInternalName(), target.getInternalName())) {
                                    throw new IllegalArgumentException("Container signature position requires " + declared
                                            + " and rejects migrated values of type " + target);
                                }
                                collected.computeIfAbsent(entry.getKey(), ignored -> new LinkedHashSet<>()).add(declared);
                            } catch (IllegalArgumentException failure) {
                                diagnostics.add(new Diagnostic("PRIMITIVE_RETURN_CONTAINER_SIGNATURE_CONFLICT",
                                        flow.source().key(), index, entry.getKey().channel(), failure.getMessage()));
                            }
                        }
                    }
                }
            }
        }
        Map<StorageSlot, List<Type>> result = new LinkedHashMap<>();
        selected.forEach((slot, seeds) -> result.put(slot, collected.containsKey(slot)
                ? collected.get(slot).stream().sorted(Comparator.comparing(Type::getDescriptor)).toList()
                : List.of(seeds.getFirst().elementType().replacement())));
        return Map.copyOf(result);
    }

    private static void validateWrites(ContainerAnalysis containers, Map<StorageSlot, List<Seed>> selected,
            Map<StorageSlot, List<Type>> declaredTypes, ClassHierarchy hierarchy, List<Diagnostic> diagnostics) {
        for (ContainerAccess access : containers.accesses()) {
            ContainerSummary summary = access.summary();
            if (summary == null || !writes(summary)) continue;
            for (var entry : selected.entrySet()) {
                if (access.receivers().references().stream().noneMatch(reference -> reference.slot(entry.getKey().channel())
                        .equals(entry.getKey()))) continue;
                List<Integer> parameters = new ArrayList<>();
                if (summary.elementParameter() >= 0 && summary.channel() == entry.getKey().channel()) {
                    parameters.add(summary.elementParameter());
                }
                if (summary.keyParameter() >= 0 && entry.getKey().channel() == 0) parameters.add(summary.keyParameter());
                for (int parameter : parameters) {
                    MethodInsnNode call = access.call();
                    var value = access.flow().source().argument(access.instruction(), call, parameter);
                    if (value == null || selectedValue(access.flow(), value, entry.getValue())) continue;
                    if (nullOnly(value)) continue;
                    Type actual = knownReferenceType(access.flow(), value.origins());
                    List<Type> requirements = declaredTypes.get(entry.getKey());
                    if (actual != null && requirements != null && requirements.stream().allMatch(required ->
                            hierarchy.isAssignable(required.getInternalName(), actual.getInternalName()))) continue;
                    Seed seed = entry.getValue().getFirst();
                    String message = actual == null ? "A write to the selected element channel has an unresolved value type"
                            : "A write to the selected element channel has incompatible type " + actual;
                    diagnostics.add(new Diagnostic("PRIMITIVE_RETURN_CONTAINER_WRITE_CONFLICT", seed.caller(),
                            access.instruction(), entry.getKey().channel(), message + " at " + access.flow().source().key()));
                }
            }
        }
    }

    private static boolean nullOnly(love.crysh.mixinta.analysis.flow.OriginValue value) {
        return !value.origins().isEmpty() && value.origins().stream().allMatch(origin -> origin.getOpcode() == Opcodes.ACONST_NULL);
    }

    private static boolean selectedValue(ContainerFlow flow, love.crysh.mixinta.analysis.flow.OriginValue value, List<Seed> seeds) {
        if (value.origins().isEmpty()) return false;
        Set<AbstractInsnNode> producers = seeds.stream().filter(seed -> seed.caller().equals(flow.source().key()))
                .map(seed -> flow.source().instruction(seed.boxingInstruction()))
                .collect(java.util.stream.Collectors.toSet());
        return !producers.isEmpty() && value.origins().stream().allMatch(producers::contains);
    }

    private static Type knownReferenceType(ContainerFlow flow, Set<AbstractInsnNode> origins) {
        Set<Type> types = new LinkedHashSet<>();
        for (AbstractInsnNode origin : origins) {
            Type type = referenceType(flow, origin);
            if (type != null) types.add(type);
        }
        return types.size() == 1 ? types.iterator().next() : null;
    }

    private static Type referenceType(ContainerFlow flow, AbstractInsnNode origin) {
        if (origin instanceof MethodInsnNode call) {
            Type returned = Type.getReturnType(call.desc);
            if (returned.getSort() == Type.OBJECT || returned.getSort() == Type.ARRAY) return returned;
        }
        if (origin instanceof TypeInsnNode type && type.getOpcode() == Opcodes.NEW) return Type.getObjectType(type.desc);
        if (origin instanceof TypeInsnNode cast && cast.getOpcode() == Opcodes.CHECKCAST) return Type.getObjectType(cast.desc);
        if (origin instanceof FieldInsnNode field && (field.getOpcode() == Opcodes.GETFIELD || field.getOpcode() == Opcodes.GETSTATIC)) {
            return Type.getType(field.desc);
        }
        if (origin instanceof LdcInsnNode constant && constant.cst instanceof String) return Type.getType(String.class);
        return null;
    }

    private static SignatureChange rewrite(String signature, StorageReferences references,
            Map<StorageSlot, List<Seed>> selected, MethodKey method, SignaturePosition.Kind kind,
            int signatureIndex, ClassHierarchy hierarchy) {
        String result = signature;
        List<SignatureRewrite> rewrites = new ArrayList<>();
        for (ContainerReference reference : references.references()) {
            for (var entry : selected.entrySet()) {
                StorageSlot slot = entry.getKey();
                if (!reference.storage().equals(slot.storage())) continue;
                GenericPosition position = genericPosition(result, reference, slot);
                int argument = position.argument();
                String owner = position.owner();
                List<Integer> path = position.path();
                Seed seed = entry.getValue().getFirst();
                Type current;
                try {
                    current = GenericContainerSignatures.exactTypeArgument(result, owner, argument, path);
                } catch (IllegalArgumentException failure) {
                    throw new SignatureFailure(method, signatureIndex, failure.getMessage());
                }
                Type expected = seed.elementType().original();
                Type target = seed.elementType().replacement();
                if (current.equals(target)) continue;
                if (!current.equals(expected)) {
                    if (current.getSort() == Type.OBJECT
                            && hierarchy.isAssignable(current.getInternalName(), target.getInternalName())) continue;
                    throw new SignatureFailure(method, signatureIndex, "Container signature has incompatible element type " + current
                            + " where " + target + " is required");
                }
                result = GenericContainerSignatures.replaceTypeArgument(result, owner, argument, path, expected, target);
                SignaturePosition signaturePosition = switch (kind) {
                    case LOCAL_VARIABLE -> SignaturePosition.localVariable(method, signatureIndex, owner, argument, path);
                    case METHOD_PARAMETER -> SignaturePosition.methodParameter(method, signatureIndex, owner, argument, path);
                    case METHOD_RETURN -> SignaturePosition.methodReturn(method, owner, argument, path);
                };
                rewrites.add(new SignatureRewrite(signaturePosition, expected, target, evidence(entry.getValue())));
            }
        }
        return new SignatureChange(result, rewrites);
    }

    private static GenericPosition genericPosition(String signature, ContainerReference reference, StorageSlot slot) {
        String owner = rootOwner(signature);
        int argument = reference.channel() >= 0 ? 0 : slot.channel();
        List<Integer> path = List.of();
        if (reference.entries() && !owner.equals("java/util/Map$Entry")) {
            owner = "java/util/Map$Entry";
            argument = slot.channel();
            path = List.of(0);
        }
        return new GenericPosition(owner, argument, path);
    }

    private static String rootOwner(String signature) {
        int open = signature.indexOf('<');
        int end = open >= 0 ? open : signature.indexOf(';');
        if (!signature.startsWith("L") || end < 0) throw new IllegalArgumentException("Local signature is not a parameterized class type");
        return signature.substring(1, end);
    }

    private static List<MigrationEvidence> evidence(List<Seed> seeds) {
        return MigrationEvidence.merge(List.of(seeds.stream().map(Seed::evidence).toList()));
    }

    private static List<RepresentationPlan.Edit> readEdits(ContainerAnalysis containers,
            Map<StorageSlot, List<Seed>> selected, List<Diagnostic> diagnostics, Set<MethodKey> rewrittenBodies) {
        List<RepresentationPlan.Edit> edits = new ArrayList<>();
        for (ContainerAccess access : containers.accesses()) {
            ContainerSummary summary = access.summary();
            if (summary == null || !summary.readsElement()) continue;
            List<Seed> seeds = selected.entrySet().stream()
                    .filter(entry -> access.receivers().references().stream()
                            .anyMatch(reference -> reference.slot(summary.channel()).equals(entry.getKey())))
                    .flatMap(entry -> entry.getValue().stream()).distinct().toList();
            if (seeds.isEmpty()) continue;
            MethodKey method = access.flow().source().key();
            AbstractInsnNode read = access.flow().source().instruction(access.instruction());
            for (int index = 0; index < access.flow().source().instructionCount(); index++) {
                AbstractInsnNode instruction = access.flow().source().instruction(index);
                if (instruction instanceof TypeInsnNode candidate && candidate.getOpcode() == Opcodes.CHECKCAST
                        && access.flow().source().top(index).origins().contains(read)
                        && candidate.desc.equals(seeds.getFirst().elementType().original().getInternalName())) {
                    edits.add(new RepresentationPlan.Edit(new InstructionLocation(method, index),
                            RepresentationPlan.Action.CAST_REFERENCE, null,
                            seeds.getFirst().elementType().replacement(), null, -1, null, evidence(seeds)));
                }
                if (instruction instanceof MethodInsnNode call && call.getOpcode() != Opcodes.INVOKESTATIC
                        && access.flow().source().receiver(index, call).origins().contains(read)
                        && call.owner.equals(seeds.getFirst().elementType().original().getInternalName())) {
                    Seed seed = seeds.getFirst();
                    Type originalPrimitive = primitive(seed.elementType().original());
                    Type replacementPrimitive = primitive(seed.elementType().replacement());
                    String originalUnbox = unboxMethod(originalPrimitive);
                    String replacementUnbox = unboxMethod(replacementPrimitive);
                    if (!call.name.equals(originalUnbox) || !call.desc.equals("()" + originalPrimitive.getDescriptor())) {
                        diagnostics.add(new Diagnostic("PRIMITIVE_RETURN_CONTAINER_READ_UNSUPPORTED", seed.caller(), index,
                                summary.channel(), "Container read invokes old wrapper method " + call.name + call.desc
                                        + " at " + method));
                        continue;
                    }
                    List<Integer> conversions = PrimitiveConversions.opcodes(originalPrimitive, replacementPrimitive);
                    List<Integer> directConsumers = java.util.stream.IntStream.range(0, access.flow().source().instructionCount())
                            .filter(consumer -> access.flow().source().consumed(access.flow().source().instruction(consumer)).contains(call))
                            .filter(consumer -> access.flow().source().instruction(consumer).getOpcode() >= Opcodes.I2L
                                    && access.flow().source().instruction(consumer).getOpcode() <= Opcodes.DCMPG)
                            .map(consumer -> access.flow().source().instruction(consumer).getOpcode()).boxed().toList();
                    if (!rewrittenBodies.contains(method) && !conversions.equals(directConsumers)) {
                        diagnostics.add(new Diagnostic("PRIMITIVE_RETURN_CONTAINER_READ_UNSUPPORTED", seed.caller(), index,
                                summary.channel(), "Container unboxing result has consumers incompatible with " + replacementPrimitive
                                        + " at " + method));
                        continue;
                    }
                    edits.add(new RepresentationPlan.Edit(new InstructionLocation(method, index),
                            RepresentationPlan.Action.REPLACE_WRAPPER_UNBOXING,
                            new MethodKey(seed.elementType().replacement().getInternalName(), replacementUnbox,
                                    "()" + replacementPrimitive.getDescriptor()), replacementPrimitive, null, -1,
                            null, evidence(seeds)));
                    if (!rewrittenBodies.contains(method) && !conversions.isEmpty()) {
                        for (int consumer = 0; consumer < access.flow().source().instructionCount(); consumer++) {
                            AbstractInsnNode conversion = access.flow().source().instruction(consumer);
                            if (conversion.getOpcode() == conversions.getFirst()
                                    && access.flow().source().consumed(conversion).contains(call)) {
                                edits.add(new RepresentationPlan.Edit(new InstructionLocation(method, consumer),
                                        RepresentationPlan.Action.REMOVE_PRIMITIVE_CONVERSION, null, replacementPrimitive,
                                        null, -1, null, evidence(seeds)));
                            }
                        }
                    }
                }
            }
        }
        return edits;
    }

    private static final class SignatureFailure extends IllegalArgumentException {
        private final MethodKey method;
        private final int local;

        SignatureFailure(MethodKey method, int local, String message) {
            super(message);
            this.method = method;
            this.local = local;
        }
    }

}
