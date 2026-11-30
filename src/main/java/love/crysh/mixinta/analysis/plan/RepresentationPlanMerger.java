package love.crysh.mixinta.analysis.plan;

import love.crysh.mixinta.analysis.declaration.GenericContainerSignatures;
import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.model.InstructionLocation;
import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.model.MigrationEvidence;
import love.crysh.mixinta.model.PlanChange;
import love.crysh.mixinta.model.PropagationEdge;
import love.crysh.mixinta.model.SignaturePosition;
import love.crysh.mixinta.model.SignatureRewrite;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static love.crysh.mixinta.analysis.plan.RepresentationPlan.*;

/** 收齐每个位置的要求后再验证，冲突保留完整候选集合的证据。 */
public final class RepresentationPlanMerger {
    private static final Comparator<InstructionLocation> LOCATIONS = Comparator
            .comparing((InstructionLocation location) -> location.method().toString())
            .thenComparingInt(InstructionLocation::instruction);
    private static final Comparator<LocalVariableKey> LOCALS = Comparator
            .comparing((LocalVariableKey key) -> key.method().toString()).thenComparingInt(LocalVariableKey::entryIndex);

    private RepresentationPlanMerger() { }

    private record LocalVariableKey(MethodKey method, int entryIndex) { }

    public static PlanMergeResult merge(List<RepresentationPlan> plans, Map<String, ClassNode> classes) {
        List<PlanConflict> conflicts = new ArrayList<>(plans.stream().flatMap(plan -> plan.planningConflicts().stream()).toList());
        Map<InstructionLocation, List<Edit>> editGroups = plans.stream().flatMap(plan -> plan.edits().stream())
                .collect(Collectors.groupingBy(Edit::location, () -> new TreeMap<>(LOCATIONS), Collectors.toList()));
        Map<InstructionLocation, List<Argument>> argumentGroups = plans.stream().flatMap(plan -> plan.arguments().stream())
                .collect(Collectors.groupingBy(Argument::location, () -> new TreeMap<>(LOCATIONS), Collectors.toList()));
        Map<LocalVariableKey, List<Local>> localGroups = plans.stream().flatMap(plan -> plan.locals().stream())
                .collect(Collectors.groupingBy(local -> new LocalVariableKey(local.method(), local.entryIndex()),
                        () -> new TreeMap<>(LOCALS), Collectors.toList()));
        Map<MethodKey, List<Bridge>> bridgeGroups = plans.stream().flatMap(plan -> plan.bridges().stream())
                .collect(Collectors.groupingBy(Bridge::method, () -> new TreeMap<>(Comparator.comparing(MethodKey::toString)), Collectors.toList()));
        Map<MethodKey, List<MethodSignature>> signatureGroups = plans.stream().flatMap(plan -> plan.methodSignatures().stream())
                .collect(Collectors.groupingBy(MethodSignature::method,
                        () -> new TreeMap<>(Comparator.comparing(MethodKey::toString)), Collectors.toList()));
        Comparator<SignaturePosition> signaturePositions = Comparator
                .comparing((SignaturePosition position) -> position.method().toString())
                .thenComparing(position -> position.kind().name())
                .thenComparingInt(SignaturePosition::index)
                .thenComparing(position -> position.typePath().toString())
                .thenComparing(SignaturePosition::containerOwner)
                .thenComparingInt(SignaturePosition::argument);
        Map<SignaturePosition, List<SignatureRewrite>> rewriteGroups = plans.stream()
                .flatMap(plan -> plan.signatureRewrites().stream())
                .collect(Collectors.groupingBy(SignatureRewrite::position, () -> new TreeMap<>(signaturePositions), Collectors.toList()));
        List<SignatureRewrite> signatureRewrites = new ArrayList<>();
        for (var entry : rewriteGroups.entrySet()) {
            List<SignatureRewrite> candidates = entry.getValue();
            var evidence = MigrationEvidence.merge(candidates.stream().map(SignatureRewrite::contributors).toList());
            List<String> originals = candidates.stream().map(value -> value.originalType().getDescriptor()).distinct().sorted().toList();
            List<String> targets = candidates.stream().map(value -> value.targetType().getDescriptor()).distinct().sorted().toList();
            if (originals.size() != 1 || targets.size() != 1) {
                String code = entry.getKey().kind() == SignaturePosition.Kind.METHOD_RETURN
                        ? "RETURN_SIGNATURE_CONFLICT" : "CONTAINER_SIGNATURE_CONFLICT";
                List<String> types = java.util.stream.Stream.concat(originals.stream(), targets.stream()).distinct().sorted().toList();
                conflicts.add(new PlanConflict(new InstructionLocation(entry.getKey().method(), -1), code,
                        "Incompatible signature element requirements at " + entry.getKey(), evidence,
                        entry.getKey(), types, candidates.stream().flatMap(value -> value.implementationMethods().stream()).distinct().toList(),
                        candidates));
            } else {
                SignatureRewrite first = candidates.getFirst().withContributors(evidence);
                signatureRewrites.add(new SignatureRewrite(first.position(), first.originalType(), first.targetType(), evidence,
                        candidates.stream().flatMap(value -> value.implementationMethods().stream()).distinct().toList()));
            }
        }
        Map<InstructionLocation, Edit> edits = new TreeMap<>(LOCATIONS);
        for (var entry : editGroups.entrySet()) {
            var candidates = entry.getValue();
            Edit first = candidates.getFirst();
            var evidence = MigrationEvidence.merge(candidates.stream().map(Edit::contributors).toList());
            if (candidates.stream().allMatch(candidate -> sameEdit(first, candidate))) {
                edits.put(entry.getKey(), first.withContributors(evidence));
            } else conflicts.add(new PlanConflict(entry.getKey(), "Instruction requires different edits", evidence));
        }
        List<Argument> arguments = new ArrayList<>();
        for (var entry : argumentGroups.entrySet()) {
            var candidates = entry.getValue();
            var parameters = candidates.stream().collect(Collectors.groupingBy(Argument::parameter, TreeMap::new, Collectors.toList()));
            List<Argument> normalized = new ArrayList<>();
            for (var parameter : parameters.entrySet()) {
                var group = parameter.getValue();
                Argument first = group.stream().min(Comparator.comparing(Argument::migration)).orElseThrow();
                var evidence = MigrationEvidence.merge(group.stream().map(Argument::contributors).toList());
                if (group.stream().allMatch(candidate -> sameArgument(first, candidate))) {
                    normalized.add(first.withContributors(evidence));
                } else conflicts.add(new PlanConflict(entry.getKey(),
                        "Argument requires incompatible conversions parameter=" + parameter.getKey(), evidence));
            }
            boolean descriptorsAgree = candidates.stream().map(Argument::original).distinct().count() == 1
                    && candidates.stream().map(Argument::implementation).distinct().count() == 1;
            if (parameters.size() > 1 && !descriptorsAgree) {
                conflicts.add(new PlanConflict(entry.getKey(), "Invocation requires incompatible final descriptors",
                        MigrationEvidence.merge(candidates.stream().map(Argument::contributors).toList())));
            }
            List<Edit> replacements = editGroups.get(entry.getKey());
            if (replacements == null) {
                arguments.addAll(normalized);
                continue;
            }
            var evidence = MigrationEvidence.merge(java.util.stream.Stream.concat(replacements.stream().map(Edit::contributors),
                    candidates.stream().map(Argument::contributors)).toList());
            Edit edit = edits.get(entry.getKey());
            if (edit != null && edit.action() == Action.MIGRATE_INVOCATION
                    && normalized.stream().allMatch(argument -> argument.implementation().equals(edit.helper()))) {
                edits.remove(entry.getKey());
                arguments.addAll(normalized);
            } else if (parameters.size() == 1 && normalized.size() == 1 && canFuse(edit, normalized.getFirst())) {
                Argument query = normalized.getFirst();
                edits.put(entry.getKey(), new Edit(edit.location(), edit.action(), edit.helper(), edit.representation(), edit.binding(),
                        edit.parameter(), new Encoding(query.representation(), query.encoder()), evidence));
            } else conflicts.add(new PlanConflict(entry.getKey(), "Invocation replacement overlaps argument conversion", evidence));
        }
        List<Local> locals = new ArrayList<>();
        for (var entry : localGroups.entrySet()) {
            var candidates = entry.getValue();
            Local first = candidates.getFirst();
            var evidence = MigrationEvidence.merge(candidates.stream().map(Local::contributors).toList());
            try {
                if (candidates.stream().map(Local::descriptor).distinct().count() > 1) {
                    throw new IllegalArgumentException("Local variable requires incompatible descriptors");
                }
                List<String> signatures = candidates.stream().map(Local::signature).distinct()
                        .sorted(Comparator.nullsFirst(Comparator.naturalOrder())).toList();
                String signature = signatures.getFirst();
                var method = ClassFiles.findMethod(classes.get(first.method().owner()), first.method().name(),
                        first.method().descriptor());
                String inputSignature = method == null || method.localVariables == null
                        || first.entryIndex() >= method.localVariables.size() ? null
                                : method.localVariables.get(first.entryIndex()).signature;
                List<SignatureRewrite> requirements = plans.stream().flatMap(plan -> plan.signatureRewrites().stream())
                        .filter(rewrite -> rewrite.position().method().equals(first.method())
                                && rewrite.position().kind() == SignaturePosition.Kind.LOCAL_VARIABLE
                                && rewrite.position().index() == first.entryIndex()).toList();
                if (requirements.isEmpty()) {
                    if (signatures.stream().anyMatch(candidate -> !Objects.equals(inputSignature, candidate))) {
                        throw new IllegalArgumentException("Local signature candidate has no structured rewrite requirements");
                    }
                    signature = inputSignature;
                } else {
                    String baseSignature = inputSignature;
                    if (baseSignature == null) {
                        List<String> bases = candidates.stream().map(Local::baseSignature).filter(Objects::nonNull).distinct().toList();
                        if (bases.size() != 1) throw new IllegalArgumentException("Local generic signature base is ambiguous");
                        baseSignature = bases.getFirst();
                    }
                    signature = GenericContainerSignatures.applyTypeRewrites(baseSignature, first.method(),
                            first.entryIndex(), requirements);
                    verifyLocalCandidates(baseSignature, signatures, first.method(), first.entryIndex(), requirements);
                }
                locals.add(new Local(first.method(), first.entryIndex(), first.descriptor(), signature,
                        first.baseSignature(), evidence));
            } catch (IllegalArgumentException failure) {
                List<SignatureRewrite> requirements = plans.stream().flatMap(plan -> plan.signatureRewrites().stream())
                        .filter(rewrite -> rewrite.position().method().equals(first.method())
                                && rewrite.position().kind() == SignaturePosition.Kind.LOCAL_VARIABLE
                                && rewrite.position().index() == first.entryIndex()).toList();
                if (requirements.isEmpty()) {
                    conflicts.add(new PlanConflict(new InstructionLocation(first.method(), -1), "CONTAINER_SIGNATURE_CONFLICT",
                            failure.getMessage() + " local=" + first.entryIndex(), evidence));
                } else {
                    requirements.stream().collect(Collectors.groupingBy(SignatureRewrite::position,
                            () -> new TreeMap<>(signaturePositions), Collectors.toList())).forEach((position, positionRequirements) -> {
                        List<String> types = signatureTypes(positionRequirements);
                        List<MethodKey> implementations = positionRequirements.stream()
                                .flatMap(rewrite -> rewrite.implementationMethods().stream()).distinct().toList();
                        conflicts.add(new PlanConflict(new InstructionLocation(first.method(), -1), "CONTAINER_SIGNATURE_CONFLICT",
                                failure.getMessage() + " local=" + first.entryIndex(), evidence, position, types,
                                implementations, positionRequirements));
                    });
                }
            }
        }
        List<Bridge> bridges = new ArrayList<>();
        for (var entry : bridgeGroups.entrySet()) {
            var candidates = entry.getValue();
            Bridge first = candidates.getFirst();
            var evidence = MigrationEvidence.merge(candidates.stream().map(Bridge::contributors).toList());
            if (candidates.stream().allMatch(candidate -> first.helper().equals(candidate.helper()))) {
                bridges.add(first.withContributors(evidence));
            } else conflicts.add(new PlanConflict(new InstructionLocation(entry.getKey(), -1), "Rule bridge requires different helpers", evidence));
        }
        List<MethodSignature> methodSignatures = new ArrayList<>();
        for (var entry : signatureGroups.entrySet()) {
            List<MethodSignature> candidates = entry.getValue();
            MethodSignature first = candidates.getFirst();
            var evidence = MigrationEvidence.merge(candidates.stream().map(MethodSignature::contributors).toList());
            try {
                MethodNode original = ClassFiles.findMethod(classes.get(entry.getKey().owner()), entry.getKey().name(), entry.getKey().descriptor());
                String base = original == null ? null : original.signature;
                List<SignatureRewrite> requirements = signatureRewrites.stream()
                        .filter(rewrite -> rewrite.position().method().equals(entry.getKey())
                                && rewrite.position().kind() != SignaturePosition.Kind.LOCAL_VARIABLE).toList();
                if (base == null) {
                    List<String> bases = candidates.stream().map(MethodSignature::baseSignature)
                            .filter(Objects::nonNull).distinct().toList();
                    if (bases.size() == 1) base = bases.getFirst();
                    else if (bases.size() > 1) throw new IllegalArgumentException("Method generic signature base is ambiguous");
                }
                List<String> candidateSignatures = candidates.stream().map(MethodSignature::signature).toList();
                String baseSignature = base;
                String signature;
                if (requirements.isEmpty()) {
                    if (baseSignature == null || candidateSignatures.stream()
                            .anyMatch(candidate -> !Objects.equals(baseSignature, candidate))) {
                        throw new IllegalArgumentException("Method signature candidate has no structured rewrite requirements");
                    }
                    signature = baseSignature;
                } else {
                    signature = GenericContainerSignatures.applyMethodRewrites(baseSignature, entry.getKey(), requirements);
                    verifyMethodCandidates(baseSignature, candidateSignatures, entry.getKey(), requirements);
                }
                methodSignatures.add(new MethodSignature(first.method(), signature, evidence));
            } catch (IllegalArgumentException failure) {
                List<SignatureRewrite> requirements = signatureRewrites.stream()
                        .filter(rewrite -> rewrite.position().method().equals(entry.getKey())
                                && rewrite.position().kind() != SignaturePosition.Kind.LOCAL_VARIABLE).toList();
                Map<SignaturePosition, List<SignatureRewrite>> byPosition = requirements.stream()
                        .collect(Collectors.groupingBy(SignatureRewrite::position, () -> new TreeMap<>(signaturePositions), Collectors.toList()));
                if (byPosition.isEmpty()) {
                    conflicts.add(new PlanConflict(new InstructionLocation(entry.getKey(), -1), "CONTAINER_SIGNATURE_CONFLICT",
                            failure.getMessage(), evidence));
                    continue;
                }
                for (var positionEntry : byPosition.entrySet()) {
                    SignaturePosition position = positionEntry.getKey();
                    if (conflicts.stream().anyMatch(conflict -> position.equals(conflict.signaturePosition()))) continue;
                    List<SignatureRewrite> positionRequirements = positionEntry.getValue();
                    String code = position.kind() == SignaturePosition.Kind.METHOD_RETURN
                            ? "RETURN_SIGNATURE_CONFLICT" : "CONTAINER_SIGNATURE_CONFLICT";
                    List<String> types = signatureTypes(positionRequirements);
                    List<MethodKey> implementations = positionRequirements.stream()
                            .flatMap(rewrite -> rewrite.implementationMethods().stream()).distinct().toList();
                    conflicts.add(new PlanConflict(new InstructionLocation(entry.getKey(), -1), code,
                            failure.getMessage(), evidence, position, types, implementations, positionRequirements));
                }
            }
        }
        List<StackEdit> stackEdits = mergeStacks(plans, conflicts);
        for (StackEdit edit : stackEdits) {
            if (edits.containsKey(edit.location()) || argumentGroups.containsKey(edit.location())) {
                conflicts.add(new PlanConflict(edit.location(), "Stack adaptation overlaps instruction replacement", edit.contributors()));
            }
        }
        validateLocalCapacity(stackEdits, arguments, edits.values(), classes, conflicts);
        if (!conflicts.isEmpty()) return PlanMergeResult.failure(conflicts.stream()
                .sorted(Comparator.comparing(PlanConflict::location, LOCATIONS).thenComparing(PlanConflict::message)).toList());
        return PlanMergeResult.success(new RepresentationPlan(List.copyOf(edits.values()), arguments, locals, bridges,
                plans.stream().flatMap(plan -> plan.changes().stream()).distinct()
                        .sorted(Comparator.comparing((PlanChange change) -> change.method().toString()).thenComparingInt(PlanChange::instruction)
                                .thenComparing(PlanChange::action).thenComparing(PlanChange::migration).thenComparing(PlanChange::rule)).toList(),
                plans.stream().flatMap(plan -> plan.dependencies().stream()).distinct()
                        .sorted(Comparator.comparing((PropagationEdge edge) -> edge.fromPoint().key())
                                .thenComparing(edge -> edge.toPoint().key()).thenComparing(edge -> edge.kind().name())).toList(),
                methodSignatures, List.of(), signatureRewrites, stackEdits));
    }

    private static void validateLocalCapacity(List<StackEdit> stackEdits, List<Argument> arguments,
            java.util.Collection<Edit> edits, Map<String, ClassNode> classes, List<PlanConflict> conflicts) {
        temporaryLocals(stackEdits, arguments, edits, classes).forEach((key, count) -> {
            if (!classes.containsKey(key.owner())) return;
            var method = ClassFiles.findMethod(classes.get(key.owner()), key.name(), key.descriptor());
            if (method != null && (long) method.maxLocals + count > 65535) {
                conflicts.add(new PlanConflict(new InstructionLocation(key, -1), "LOCAL_VARIABLE_LIMIT",
                        "Representation adaptation exceeds max_locals", List.of()));
            }
        });
    }

    /** 与执行器按相同分配方式计算新增槽位，供完整计划核对所有转换的容量。 */
    public static Map<MethodKey, Integer> temporaryLocals(RepresentationPlan plan, Map<String, ClassNode> classes) {
        return Map.copyOf(temporaryLocals(plan.stackEdits(), plan.arguments(), plan.edits(), classes));
    }

    private static Map<MethodKey, Integer> temporaryLocals(List<StackEdit> stackEdits, List<Argument> arguments,
            java.util.Collection<Edit> edits, Map<String, ClassNode> classes) {
        Map<MethodKey, Integer> required = new LinkedHashMap<>();
        for (StackEdit edit : stackEdits) {
            if (!edit.outputOrder().isEmpty()) required.merge(edit.location().method(),
                    edit.inputTypes().stream().mapToInt(Type::getSize).sum(), Integer::sum);
        }
        Map<InstructionLocation, List<Argument>> grouped = arguments.stream().collect(Collectors.groupingBy(Argument::location));
        for (var group : grouped.entrySet()) {
            var types = Type.getArgumentTypes(group.getValue().getFirst().original().descriptor());
            for (Argument argument : group.getValue()) types[argument.parameter()] = argument.representation();
            required.merge(group.getKey().method(), java.util.Arrays.stream(types).mapToInt(Type::getSize).sum(), Integer::sum);
        }
        for (Edit edit : edits) {
            if (edit.action() != Action.REPLACE_PRODUCER) continue;
            MethodKey key = edit.location().method();
            if (!classes.containsKey(key.owner())) continue;
            var method = ClassFiles.findMethod(classes.get(key.owner()), key.name(), key.descriptor());
            if (method == null) continue;
            var call = (MethodInsnNode) method.instructions.get(edit.location().instruction());
            int slots = java.util.Arrays.stream(Type.getArgumentTypes(call.desc))
                    .mapToInt(Type::getSize).sum() + (call.getOpcode() == Opcodes.INVOKESTATIC ? 0 : 1);
            required.merge(key, slots, Integer::sum);
        }
        return required;
    }

    private static List<StackEdit> mergeStacks(List<RepresentationPlan> plans, List<PlanConflict> conflicts) {
        Map<InstructionLocation, List<StackEdit>> groups = plans.stream().flatMap(plan -> plan.stackEdits().stream())
                .collect(Collectors.groupingBy(StackEdit::location, () -> new TreeMap<>(LOCATIONS), Collectors.toList()));
        List<StackEdit> result = new ArrayList<>();
        for (var entry : groups.entrySet()) {
            StackEdit first = entry.getValue().getFirst();
            var evidence = MigrationEvidence.merge(entry.getValue().stream().map(StackEdit::contributors).toList());
            if (entry.getValue().stream().anyMatch(edit -> !edit.inputTypes().equals(first.inputTypes())
                    || !edit.outputOrder().equals(first.outputOrder()) || edit.replaceInstruction() != first.replaceInstruction())) {
                conflicts.add(new PlanConflict(entry.getKey(), "STACK_PLAN_CONFLICT", "Incompatible logical stack shapes", evidence));
                continue;
            }
            Map<Integer, List<OperandEncoding>> operands = entry.getValue().stream().flatMap(edit -> edit.encodings().stream())
                    .collect(Collectors.groupingBy(OperandEncoding::index, TreeMap::new, Collectors.toList()));
            List<OperandEncoding> encodings = new ArrayList<>();
            for (var operand : operands.entrySet()) {
                OperandEncoding encoding = operand.getValue().getFirst();
                var sources = MigrationEvidence.merge(operand.getValue().stream().map(OperandEncoding::contributors).toList());
                if (operand.getValue().stream().anyMatch(other -> !other.encoding().equals(encoding.encoding()))) {
                    conflicts.add(new PlanConflict(entry.getKey(), "REPRESENTATION_RULE_CONFLICT",
                            "Incompatible encoders for operand=" + operand.getKey(), sources));
                } else {
                    encodings.add(new OperandEncoding(operand.getKey(), encoding.encoding(), sources));
                }
            }
            result.add(new StackEdit(entry.getKey(), first.inputTypes(), first.outputOrder(), first.replaceInstruction(), encodings, evidence));
        }
        return List.copyOf(result);
    }

    private static void verifyMethodCandidates(String base, List<String> candidates, MethodKey method,
            List<SignatureRewrite> requirements) {
        for (String candidate : candidates) {
            List<GenericContainerSignatures.ElementChange> changes = GenericContainerSignatures.methodChanges(base, candidate);
            List<SignatureRewrite> expected = changes.stream().map(change -> {
                SignaturePosition position = change.parameter() < 0
                        ? SignaturePosition.methodReturn(method, change.owner(), change.argument(), change.typePath())
                        : SignaturePosition.methodParameter(method, change.parameter(), change.owner(), change.argument(), change.typePath());
                return new SignatureRewrite(position, change.original(), change.replacement(), List.of());
            }).toList();
            verifyRewriteSubset(expected, requirements);
        }
    }

    private static void verifyLocalCandidates(String base, List<String> candidates, MethodKey method, int entryIndex,
            List<SignatureRewrite> requirements) {
        for (String candidate : candidates) {
            List<GenericContainerSignatures.ElementChange> changes = GenericContainerSignatures.typeChanges(base, candidate);
            List<SignatureRewrite> expected = changes.stream().map(change -> new SignatureRewrite(
                    SignaturePosition.localVariable(method, entryIndex, change.owner(), change.argument(), change.typePath()),
                    change.original(), change.replacement(), List.of())).toList();
            verifyRewriteSubset(expected, requirements);
        }
    }

    private static void verifyRewriteSubset(List<SignatureRewrite> expected, List<SignatureRewrite> requirements) {
        for (SignatureRewrite rewrite : expected) {
            boolean found = requirements.stream().anyMatch(candidate -> candidate.position().equals(rewrite.position())
                    && candidate.originalType().equals(rewrite.originalType())
                    && candidate.targetType().equals(rewrite.targetType()));
            if (!found) throw new IllegalArgumentException("Signature candidate has no matching structured rewrite at "
                    + rewrite.position());
        }
    }

    private static List<String> signatureTypes(List<SignatureRewrite> requirements) {
        return requirements.stream().flatMap(rewrite -> java.util.stream.Stream.of(
                rewrite.originalType().getDescriptor(), rewrite.targetType().getDescriptor()))
                .distinct().sorted().toList();
    }

    private static boolean sameEdit(Edit first, Edit second) {
        return first.location().equals(second.location()) && first.action().equals(second.action())
                && Objects.equals(first.helper(), second.helper()) && first.representation().equals(second.representation())
                && first.binding() == second.binding() && first.parameter() == second.parameter()
                && Objects.equals(first.query(), second.query());
    }

    private static boolean sameArgument(Argument first, Argument second) {
        return first.original().equals(second.original()) && first.implementation().equals(second.implementation())
                && first.representation().equals(second.representation()) && Objects.equals(first.encoder(), second.encoder());
    }

    private static boolean canFuse(Edit edit, Argument query) {
        if (edit == null || !edit.observation() || query.parameter() != 0 || query.encoder() == null
                || !query.original().equals(query.implementation())) return false;
        return edit.query() == null || edit.query().equals(new Encoding(query.representation(), query.encoder()));
    }

}
