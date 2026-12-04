package love.crysh.mixinta.analysis.representation;

import love.crysh.mixinta.analysis.container.ContainerCallGraph;
import love.crysh.mixinta.analysis.container.ContainerFlow;
import love.crysh.mixinta.analysis.container.ContainerReference;
import love.crysh.mixinta.analysis.container.ContainerSummary;
import love.crysh.mixinta.analysis.container.JdkContainerSummaries;
import love.crysh.mixinta.analysis.container.MethodContainerSummary;
import love.crysh.mixinta.analysis.container.StorageId;
import love.crysh.mixinta.analysis.container.StorageReferences;
import love.crysh.mixinta.analysis.container.StorageSlot;
import love.crysh.mixinta.analysis.declaration.Migration;
import love.crysh.mixinta.analysis.declaration.RepresentationMigration;
import love.crysh.mixinta.analysis.declaration.RepresentationRule;
import love.crysh.mixinta.analysis.flow.OriginValue;
import love.crysh.mixinta.anno.TypeRule;
import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.model.DependencyKind;
import love.crysh.mixinta.model.InstructionLocation;
import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.model.ProgramPoint;
import love.crysh.mixinta.model.PropagationEdge;
import love.crysh.mixinta.model.UsePosition;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static love.crysh.mixinta.analysis.representation.RepresentationProblems.formalParameter;
import static love.crysh.mixinta.analysis.representation.RepresentationQueries.*;

/** 从固定 Mixin 后快照求解值与存储传播，SOURCE 规则参与来源选择。 */
final class RepresentationSolver {
    private final List<RepresentationMigration> migrations;
    private final RepresentationMigration migration;
    private final Map<MethodKey, Migration> targets;
    private final ClassHierarchy hierarchy;
    private final List<ContainerFlow> flows = new ArrayList<>();
    private final Map<AbstractInsnNode, AnalysisSite> sites = new IdentityHashMap<>();
    private final Set<AbstractInsnNode> migrated = new LinkedHashSet<>();
    private final Set<StorageSlot> storages = new LinkedHashSet<>();
    private final List<ContainerUse> containerUses = new ArrayList<>();
    private final Map<MethodKey, MethodContainerSummary> methodSummaries = new LinkedHashMap<>();
    private ContainerCallGraph callGraph;
    private RepresentationInput input;
    private final ArrayDeque<AbstractInsnNode> pending = new ArrayDeque<>();
    private final Set<AbstractInsnNode> requested = new HashSet<>();
    private final Set<AbstractInsnNode> visitedConsumers = new HashSet<>();
    private final ConstraintGraph graph = new ConstraintGraph();
    private final Set<PropagationEdge> dependencies = new LinkedHashSet<>();
    private final Map<RuleUse, RepresentationRule> rules = new LinkedHashMap<>();
    private final RepresentationProblems problems = new RepresentationProblems(sites, migrated, graph, List.of());
    private Map<InstructionLocation, Type> bodyTypes = Map.of();

    RepresentationSolver(List<RepresentationMigration> migrations, Map<MethodKey, Migration> targets, ClassHierarchy hierarchy) {
        this.migrations = List.copyOf(migrations);
        migration = migrations.getFirst();
        this.targets = targets;
        this.hierarchy = hierarchy;
    }

    PropagationResult solve(RepresentationInput input) {
        return solve(input, Map.of());
    }

    PropagationResult solve(RepresentationInput input, Map<InstructionLocation, Type> bodyTypes) {
        return solve(input, bodyTypes, Map.of());
    }

    PropagationResult solve(RepresentationInput input, Map<InstructionLocation, Type> bodyTypes,
            Map<InstructionLocation, Type> demands) {
        this.bodyTypes = Map.copyOf(bodyTypes);
        this.input = input;
        flows.addAll(input.flows());
        methodSummaries.putAll(input.containers().summaries());
        callGraph = input.containers().callGraph();
        sites.putAll(input.sites());
        containerUses.addAll(input.containerUses());
        input.containers().failures().forEach(failure -> problems.problem("INVALID_PROPAGATION_INPUT", new AnalysisSite(failure.flow(), -1), failure.message()));
        if (callGraph == null) return result();
        dependencies.addAll(callGraph.dependencies());
        for (var entry : sites.entrySet()) {
            if (migration.representation().equals(bodyTypes.get(location(entry.getValue())))
                    || migration.representation().equals(demands.get(location(entry.getValue())))) {
                request(OriginValue.of(1, entry.getKey()), entry.getValue().point(), DependencyKind.SOURCE_RESULT);
            }
        }
        seedReturnContainers();
        seedBodyParameters();
        seedTargets();
        seedReturnValues();
        int previous;
        do {
            previous = requested.size() + storages.size();
            solveDemands();
            propagateValues();
            propagateStorage();
            unifyLocalMerges();
        } while (!pending.isEmpty() || previous != requested.size() + storages.size());
        if (migration.returnValue() && bodyTypes.isEmpty() && demands.isEmpty()) {
            validateNonPrivateContainerParameters();
            for (MethodContainerSummary summary : methodSummaries.values()) {
                if ((summary.access() & Opcodes.ACC_PRIVATE) != 0) continue;
                for (MethodContainerSummary.Returned returned : summary.returns()) {
                    if (touchesSelectedStorage(callGraph.resolve(summary.method(), returned.value()))) {
                        problems.problem("UNSUPPORTED_RETURN_CONTAINER_USE", site(returned.point()),
                                "Selected storage reaches a non-private return boundary " + summary.method());
                    }
                }
            }
        }
        return result();
    }

    private PropagationResult result() {
        return new PropagationResult(RepresentationFacts.capture(input, requested, migrated, storages,
                dependencies, graph, problems.issues()), rules, problems.issues());
    }

    private List<String> summaryCandidates(AnalysisSite site) {
        if (site.index() < 0 || !(site.flow().source().instruction(site.index()) instanceof MethodInsnNode call)) {
            return List.of();
        }
        MethodContainerSummary summary = methodSummaries.get(symbol(call));
        if (summary == null) {
            return List.of();
        }
        long operations = summary.calls().stream().filter(value -> value.intrinsic() != null).count();
        return List.of("Callee summary " + summary.method() + " body=" + summary.hasBody()
                + " allocations=" + summary.allocations().size() + " returns=" + summary.returns().size()
                + " operations=" + operations + " calls=" + summary.calls().size() + " effects=" + summary.effects().size()
                + " composition=" + (callGraph.covered(site.point()) ? "resolved" : "unresolved")
                + " coverage=" + callGraph.coverage(site.point()));
    }

    private void seedTargets() {
        for (var candidate : input.targetCalls()) {
            AnalysisSite site = candidate.site();
            MethodInsnNode call = candidate.call();
            Migration target = target(site.method(), call, targets, input.inputSymbols, hierarchy);
            if (target == null) continue;
            for (RepresentationMigration declaration : migrations) {
                if (declaration.parameterMigration() && target.original().equals(declaration.target())) {
                    request(site.flow().source().argument(site.index(), call, declaration.parameter()),
                            site.point("parameter=" + declaration.parameter()), DependencyKind.TARGET_ARGUMENT);
                }
            }
        }
    }

    private void seedBodyParameters() {
        for (RepresentationMigration declaration : migrations) {
            if (!declaration.parameterMigration()) continue;
            Migration target = targets.get(declaration.target());
            if (target == null) continue;
            for (ContainerFlow flow : flows) {
                if (!flow.source().key().equals(target.implementation())) continue;
                Type[] arguments = Type.getArgumentTypes(flow.source().method().desc);
                int slot = (flow.source().method().access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
                for (int parameter = 0; parameter < declaration.parameter(); parameter++) slot += arguments[parameter].getSize();
                AbstractInsnNode origin = flow.source().parameter(slot);
                if (origin == null) continue;
                boolean written = containerUses.stream().anyMatch(use -> use.site().flow() == flow && use.summary() != null
                        && use.summary().writesElement() && use.site().flow().source()
                        .argument(use.site().index(), use.call(), use.summary().elementParameter()).origins().contains(origin));
                if (written) request(OriginValue.of(1, origin), new AnalysisSite(flow, -1 - slot)
                        .point("parameter=" + declaration.parameter()), DependencyKind.TARGET_ARGUMENT);
            }
        }
    }

    private void seedReturnValues() {
        if (!migration.returnValue()) return;
        for (var candidate : input.targetCalls()) {
            Migration target = target(candidate.site().method(), candidate.call(), targets, input.inputSymbols, hierarchy);
            if (target != null && target.original().equals(migration.target())) {
                request(OriginValue.of(Type.getReturnType(candidate.call().desc).getSize(), candidate.call()),
                        candidate.site().point("return value"), DependencyKind.TARGET_RETURN);
            }
        }
    }

    private void propagateValues() {
        for (AbstractInsnNode origin : List.copyOf(migrated)) {
            if (origin.getOpcode() == Opcodes.ACONST_NULL) continue;
            if (!visitedConsumers.add(origin)) continue;
            for (var use : input.consumers(origin)) {
                AnalysisSite site = use.site();
                if (use.value().origins().size() > 1) {
                    request(use.value(), ConstraintGraph.use(site.point(), use.position()), DependencyKind.STACK_MERGE);
                }
                if (!(site.flow().source().instruction(site.index()) instanceof MethodInsnNode call)) continue;
                if (isBox(call) && use.position().kind() == UsePosition.Kind.ARGUMENT) {
                    request(OriginValue.of(1, call), site.point(), DependencyKind.BOXING);
                }
                ContainerSummary summary = input.summary(site, call);
                if (summary != null && summary.writesElement()
                        && use.position().kind() == UsePosition.Kind.ARGUMENT
                        && use.position().index() == summary.elementParameter()) {
                    requireStorage(site.flow().receiverReferences(site.index(), call), site.point(), summary.channel());
                }
            }
        }
    }

    private void seedReturnContainers() {
        for (RepresentationMigration declaration : migrations) {
            if (!declaration.returnContainer()) continue;
            var target = targets.get(declaration.target());
            var implementation = target == null ? declaration.target() : target.implementation();
            ContainerFlow flow = flows.stream().filter(candidate -> candidate.source().key().equals(implementation))
                    .findFirst().orElse(null);
            if (flow == null) continue;
            for (int index = 0; index < flow.source().instructionCount(); index++) {
                if (!flow.source().reachable(index) || flow.source().instruction(index).getOpcode() != Opcodes.ARETURN) continue;
                int top = flow.source().stackSize(index) - 1;
                StorageReferences returned = flow.aliases().stack(index, top);
                AnalysisSite site = new AnalysisSite(flow, index);
                if (returned == null) {
                    problems.problem("UNRESOLVED_RETURN_CONTAINER", site, "Return value has no container reference facts");
                    continue;
                }
                if (!returned.unknownOrigins().isEmpty()) {
                    problems.problem("UNRESOLVED_RETURN_CONTAINER", site,
                            "Return value includes unresolved container sources " + returned.unknownOrigins());
                }
                if (returned.references().stream().anyMatch(reference -> reference.kind() != ContainerReference.Kind.ROOT)) {
                    problems.problem("UNSUPPORTED_RETURN_CONTAINER_USE", site,
                            "Returning a derived container view is not supported");
                }
                for (ContainerReference reference : returned.references()) {
                    String owner = Type.getType(reference.storage().descriptor()).getInternalName();
                    if (!JdkContainerSummaries.supportsAllocation(owner) || JdkContainerSummaries.mapOwner(owner)) {
                        problems.problem("UNSUPPORTED_RETURN_CONTAINER_USE", site,
                                "Return storage is outside the supported sequential container set " + owner);
                    }
                }
                requireStorage(returned, site.point("return"), 0);
            }
            for (MethodContainerSummary summary : methodSummaries.values()) {
                if ((summary.access() & Opcodes.ACC_PRIVATE) != 0 || summary.method().equals(implementation)) continue;
                for (MethodContainerSummary.Returned returned : summary.returns()) {
                    StorageReferences references = callGraph.resolve(summary.method(), returned.value());
                    if (!touchesSelectedStorage(references)) continue;
                    problems.problem("UNSUPPORTED_RETURN_CONTAINER_USE", site(returned.point()),
                            "Selected container reaches a non-private method return boundary " + summary.method());
                }
            }
            validateNonPrivateContainerParameters();
        }
    }

    private void validateNonPrivateContainerParameters() {
        for (MethodContainerSummary caller : methodSummaries.values()) {
            for (MethodContainerSummary.Call call : caller.calls()) {
                if (call.intrinsic() != null) continue;
                MethodContainerSummary callee = methodSummaries.get(call.target());
                StorageReferences receiver = call.receiver() == null ? null : callGraph.resolve(caller.method(), call.receiver());
                if (touchesSelectedStorage(receiver) && hasOpenBoundary(callee)) {
                    problems.problem("UNSUPPORTED_RETURN_CONTAINER_USE", site(call.point()),
                            "Selected container reaches an unresolved or non-private receiver boundary " + call.target());
                }
                for (int parameter = 0; parameter < call.arguments().size(); parameter++) {
                    StorageReferences argument = callGraph.resolve(caller.method(), call.arguments().get(parameter));
                    if (touchesSelectedStorage(argument) && hasOpenBoundary(callee)) {
                        problems.problem("UNSUPPORTED_RETURN_CONTAINER_USE", site(call.point()),
                                "Selected container reaches an unresolved or non-private parameter boundary " + call.target()
                                        + " parameter=" + parameter);
                    }
                }
            }
        }
    }

    private static boolean hasOpenBoundary(MethodContainerSummary callee) {
        return callee == null || (callee.access() & Opcodes.ACC_PRIVATE) == 0;
    }

    private boolean touchesSelectedStorage(StorageReferences references) {
        return references != null && references.references().stream().anyMatch(reference ->
                storages.stream().anyMatch(slot -> slot.storage().equals(reference.storage())
                        && (reference.channel() < 0 || reference.channel() == slot.channel())));
    }

    private void request(OriginValue value, ProgramPoint parent, DependencyKind kind) {
        ConstraintGraph.Subject subject = kind == DependencyKind.TARGET_ARGUMENT
                ? ConstraintGraph.use(parent, Integer.parseInt(parent.detail().substring("parameter=".length()))) : ConstraintGraph.value(parent);
        request(value, subject, kind);
    }

    private void request(OriginValue value, ConstraintGraph.Subject parent, DependencyKind kind) {
        for (AbstractInsnNode origin : ordered(value.origins())) {
            ProgramPoint point = sites.get(origin).point();
            dependencies.add(new PropagationEdge(parent.point(), point, kind));
            graph.link(parent, ConstraintGraph.value(point), kind);
            if (requested.add(origin)) pending.add(origin);
        }
    }

    private void solveDemands() {
        while (!pending.isEmpty()) {
            AbstractInsnNode origin = pending.removeFirst();
            AnalysisSite site = sites.get(origin);
            if (migration.representation().equals(bodyTypes.get(location(site)))) {
                migrated.add(origin);
                continue;
            }
            if (origin instanceof MethodInsnNode call) {
                List<RepresentationRule> candidates = migration.rules().stream()
                        .filter(rule -> rule.kind() == TypeRule.Kind.SOURCE && is(call, rule.source())).toList();
                Migration target = target(site.method(), call, targets, input.inputSymbols, hierarchy);
                RepresentationMigration returned = target == null ? null : target.representations().stream()
                        .filter(RepresentationMigration::returnValue).findFirst().orElse(null);
                if (returned != null) {
                    if (!returned.representation().equals(migration.representation())) {
                        problems.problem("RETURN_REPRESENTATION_CONFLICT", site,
                                "Declared return " + returned.representation() + " cannot provide " + migration.representation());
                    } else if (!candidates.isEmpty()) {
                        problems.problem("RETURN_SOURCE_RULE_CONFLICT", site, "SOURCE overlaps a declared return producer " + target.original());
                    } else {
                        migrated.add(origin);
                    }
                } else if (!candidates.isEmpty() && target != null) {
                    String code = Type.getReturnType(target.original().descriptor())
                            .equals(Type.getReturnType(target.implementation().descriptor()))
                            ? "SOURCE_TARGET_RULE_CONFLICT" : "RETURN_SOURCE_RULE_CONFLICT";
                    problems.problem(code, site, "SOURCE replacement overlaps a migrating target " + target.original()
                            + " -> " + target.implementation());
                } else if (!candidates.isEmpty()) {
                    migrated.add(origin);
                    if (candidates.size() == 1) {
                        rules.put(new RuleUse(location(site), TypeRule.Kind.SOURCE, -1), candidates.getFirst());
                    } else {
                        problems.candidateProblem("AMBIGUOUS_SOURCE_RULE", site, "Multiple applicable source rules " + symbol(call),
                                candidates.stream().map(rule -> rule.id() + " applicable").toList());
                    }
                } else if (isBox(call)) {
                    migrated.add(origin);
                    request(site.flow().source().argument(site.index(), call, 0), site.point(), DependencyKind.BOXING);
                } else if (isUnbox(call)) {
                    migrated.add(origin);
                    request(site.flow().source().receiver(site.index(), call), site.point(), DependencyKind.UNBOXING);
                } else if (input.summary(site, call) != null && input.summary(site, call).readsElement()) {
                    ContainerSummary summary = input.summary(site, call);
                    migrated.add(origin);
                    requireStorage(site.flow().receiverReferences(site.index(), call), site.point(), summary.channel());
                } else if (alreadyRepresentation(origin)) {
                    migrated.add(origin);
                } else {
                    problems.candidateProblem("MISSING_PRODUCER_RULE", site, "Missing source relation " + symbol(call),
                            migration.rules().stream().filter(rule -> rule.kind() == TypeRule.Kind.SOURCE)
                                    .map(rule -> rule.id() + " symbol does not match " + symbol(call)).toList());
                }
            } else if (origin.getOpcode() == Opcodes.ACONST_NULL) {
                migrated.add(origin);
            } else if (alreadyRepresentation(origin)) {
                migrated.add(origin);
            } else {
                problems.problem("MISSING_PRODUCER_RULE", site, "Missing source relation at " + site.describe());
            }
        }
    }

    private boolean alreadyRepresentation(AbstractInsnNode producer) {
        Type produced;
        if (producer instanceof MethodInsnNode call) {
            produced = Type.getReturnType(call.desc);
        } else if (producer instanceof TypeInsnNode allocation && allocation.getOpcode() == Opcodes.NEW) {
            produced = Type.getObjectType(allocation.desc);
        } else if (sites.get(producer).index() < 0) {
            AnalysisSite site = sites.get(producer);
            int parameter = formalParameter(site);
            if (parameter < 0) return false;
            produced = Type.getArgumentTypes(site.method().descriptor())[parameter];
        } else {
            return false;
        }
        if (produced.getSort() != Type.OBJECT) return false;
        try {
            return hierarchy.isAssignable(migration.representation().getInternalName(), produced.getInternalName());
        } catch (IllegalArgumentException missing) {
            return false;
        }
    }

    private void requireStorage(StorageReferences references, ProgramPoint path, int channel) {
        for (StorageSlot slot : references.slots(channel)) {
            storages.add(slot);
            graph.link(ConstraintGraph.value(path), ConstraintGraph.storage(slot), DependencyKind.CONTAINER_ALLOCATION);
            dependencies.add(new PropagationEdge(path, storagePoint(slot.storage()), DependencyKind.CONTAINER_ALLOCATION));
            if (slot.channel() == 0 && JdkContainerSummaries.mapOwner(Type.getType(slot.storage().descriptor()).getInternalName())) {
                problems.candidateProblem("MAP_KEY_MIGRATION_NOT_IMPLEMENTED", site(path), -1,
                        "Map key representation requires equality and hash rules", List.of(), Set.of(slot),
                        Set.of(ConstraintGraph.value(path)), "channel=0");
            }
        }
        for (ProgramPoint origin : references.unknownOrigins()) {
            AnalysisSite site = site(origin);
            dependencies.add(new PropagationEdge(path, origin, DependencyKind.CONTAINER_ALLOCATION));
            graph.link(ConstraintGraph.value(path), ConstraintGraph.unknown(origin), DependencyKind.CONTAINER_ALLOCATION);
            problems.candidateProblem("UNRESOLVED_CONTAINER", site, formalParameter(site),
                    path.key() + " <- unknown storage at " + origin.symbol(), summaryCandidates(site),
                    references.slots(channel), Set.of(ConstraintGraph.unknown(origin)),
                    origin.method() + "#" + origin.instruction() + "#" + origin.symbol());
        }
    }

    private void propagateStorage() {
        for (ContainerUse use : containerUses) {
            ContainerSummary summary = use.summary();
            if (summary == null || !(summary.view() != null ? touchesStorage(use.receivers())
                    : touchesChannel(use.receivers(), summary.channel()))) {
                continue;
            }
            AnalysisSite site = use.site();
            StorageReferences receiver = use.receivers();
            if (summary.readsElement() || summary.writesElement() || summary.observedParameter() >= 0) {
                requireStorage(receiver, site.point(), summary.channel());
            }
            for (StorageId storage : receiver.storages()) {
                if (isSelectedStorage(storage)) {
                    dependencies.add(new PropagationEdge(storagePoint(storage), site.point(),
                            dependencyKind(summary.operation())));
                }
            }
            if (summary.writesElement()) {
                var write = ConstraintGraph.use(site.point(), summary.elementParameter());
                for (StorageSlot slot : receiver.slots(summary.channel())) {
                    if (storages.contains(slot)) graph.link(ConstraintGraph.storage(slot), write, DependencyKind.CONTAINER_WRITE);
                }
                request(site.flow().source().argument(site.index(), use.call(), summary.elementParameter()), write, DependencyKind.CONTAINER_WRITE);
            }
            if (summary.readsElement()) {
                for (StorageSlot slot : receiver.slots(summary.channel())) {
                    if (storages.contains(slot)) graph.link(ConstraintGraph.storage(slot), ConstraintGraph.value(site.point()), DependencyKind.CONTAINER_READ);
                }
                request(OriginValue.of(1, use.call()), site.point(), DependencyKind.CONTAINER_READ);
            }
            if (summary.observedParameter() >= 0) {
                for (StorageSlot slot : receiver.slots(summary.channel())) {
                    if (storages.contains(slot)) {
                        var observation = ConstraintGraph.use(site.point(), -1);
                        graph.link(ConstraintGraph.storage(slot), observation, DependencyKind.CONTAINER_OBSERVE);
                        graph.link(observation, ConstraintGraph.storage(slot), DependencyKind.CONTAINER_OBSERVE);
                    }
                }
            }
        }
        // 所有读取方都要跟随共享元素迁移，包含最终传入旧消费者的读取。
        for (var candidate : input.unboxes()) {
            AnalysisSite site = candidate.site();
            OriginValue receiver = site.flow().source().receiver(site.index(), candidate.call());
            if (input.work.touches(receiver, migrated)) {
                request(OriginValue.of(2, candidate.call()), firstMigratedPoint(receiver), DependencyKind.UNBOXING);
            }
        }
    }

    private void unifyLocalMerges() {
        for (var candidate : input.locals()) {
            input.work.localCandidates++;
            if (input.work.touches(candidate.value(), migrated)) {
                input.work.localRequests++;
                request(candidate.value(), candidate.site().point(), DependencyKind.LOCAL_MERGE);
            }
        }
    }

    private boolean touchesStorage(StorageReferences references) {
        return references != null && references.references().stream().anyMatch(reference -> {
            if (reference.kind() == ContainerReference.Kind.ROOT) return isSelectedStorage(reference.storage());
            int channel = JdkContainerSummaries.mapOwner(Type.getType(reference.storage().descriptor()).getInternalName()) ? 1 : 0;
            return storages.contains(reference.slot(channel));
        });
    }

    private boolean touchesChannel(StorageReferences references, int channel) {
        return references.slots(channel).stream().anyMatch(storages::contains);
    }

    private boolean isSelectedStorage(StorageId storage) {
        return storages.stream().anyMatch(slot -> slot.storage().equals(storage));
    }

    private List<AbstractInsnNode> ordered(Set<AbstractInsnNode> origins) {
        return origins.stream().sorted((left, right) -> {
            AnalysisSite first = sites.get(left);
            AnalysisSite second = sites.get(right);
            int method = first.flow().source().defaultSymbol().compareTo(second.flow().source().defaultSymbol());
            return method == 0 ? Integer.compare(first.index(), second.index()) : method;
        }).toList();
    }

    private ProgramPoint firstMigratedPoint(OriginValue value) {
        return ordered(value.origins()).stream().filter(migrated::contains).map(origin -> sites.get(origin).point())
                .findFirst().orElse(new ProgramPoint(null, -1, "value migration " + migration.id()));
    }
    private AnalysisSite site(ProgramPoint point) {
        ContainerFlow flow = flows.stream().filter(candidate -> candidate.source().key().equals(point.method())).findFirst().orElseThrow();
        return new AnalysisSite(flow, point.instruction());
    }
}
