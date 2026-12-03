package love.crysh.mixinta.analysis.representation;

import love.crysh.mixinta.analysis.AnalysisMetrics;
import love.crysh.mixinta.analysis.container.ContainerAnalysis;
import love.crysh.mixinta.analysis.container.ContainerContract;
import love.crysh.mixinta.analysis.declaration.ParameterRewriteBinding;
import love.crysh.mixinta.analysis.declaration.Migration;
import love.crysh.mixinta.analysis.declaration.GenericContainerSignatures;
import love.crysh.mixinta.analysis.declaration.RepresentationMigration;
import love.crysh.mixinta.analysis.flow.MethodFlow;
import love.crysh.mixinta.analysis.flow.OriginValue;
import love.crysh.mixinta.analysis.plan.RepresentationPlan;
import love.crysh.mixinta.analysis.plan.RepresentationPlanMerger;
import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.bytecode.InputSymbols;
import love.crysh.mixinta.bytecode.PrimitiveConversions;
import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.model.MigrationEvidence;
import love.crysh.mixinta.model.InstructionLocation;
import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.model.PropagationEdge;
import org.objectweb.asm.Type;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.function.Function;

/** 在冻结来源和容器摘要上求解入口参数引起的元素传播。 */
public final class MethodBodyContainerAnalysis {
    private final Map<Set<ContainerContract>, RepresentationInput> inputs = new LinkedHashMap<>();
    private final Map<String, ClassNode> classes;
    private final Set<MethodKey> excluded;
    private final ClassHierarchy hierarchy;
    private final AnalysisMetrics metrics;
    private final Map<MethodKey, Map<InstructionLocation, Type>> entries = new LinkedHashMap<>();
    private final Map<MethodKey, Map<InstructionLocation, Type>> observed = new LinkedHashMap<>();
    private final Map<MethodKey, Map<InstructionLocation, Type>> demands = new LinkedHashMap<>();
    private final Map<MethodKey, Map<InstructionLocation, Type>> producers = new LinkedHashMap<>();
    private final Map<MethodKey, List<Diagnostic>> reports = new LinkedHashMap<>();
    private record Propagation(RepresentationMigration declaration, RepresentationInput input, PropagationResult result) { }
    private final Map<MethodKey, List<Propagation>> propagations = new LinkedHashMap<>();
    private final Map<MethodKey, List<PrimitiveReturnContainerPlanner.ValueSeed>> numbers = new LinkedHashMap<>();
    private final Map<MethodKey, Set<PropagationEdge>> evidence = new LinkedHashMap<>();
    private final Map<MethodKey, MethodFlow> sources = new LinkedHashMap<>();
    private final Map<MethodKey, List<ParameterRewriteBinding>> contexts = new LinkedHashMap<>();
    private Set<MethodKey> rewrittenBodies = Set.of();

    public MethodBodyContainerAnalysis(Map<String, ClassNode> classes, Set<MethodKey> excluded,
            ClassHierarchy hierarchy, AnalysisMetrics metrics) {
        this.classes = classes;
        this.excluded = Set.copyOf(excluded);
        this.hierarchy = hierarchy;
        this.metrics = metrics;
    }

    public void begin(List<ParameterRewriteBinding> bindings) {
        rewrittenBodies = bindings.stream().map(ParameterRewriteBinding::original).collect(java.util.stream.Collectors.toUnmodifiableSet());
        Map<MethodKey, List<ParameterRewriteBinding>> grouped = bindings.stream().collect(java.util.stream.Collectors.groupingBy(
                ParameterRewriteBinding::declaration, LinkedHashMap::new, java.util.stream.Collectors.toList()));
        Set<MethodKey> changed = new LinkedHashSet<>(contexts.keySet());
        changed.addAll(grouped.keySet());
        changed.removeIf(root -> java.util.Objects.equals(contexts.get(root), grouped.get(root)));
        changed.forEach(root -> {
            entries.remove(root);
            observed.remove(root);
            demands.remove(root);
            producers.remove(root);
            reports.remove(root);
            propagations.remove(root);
            numbers.remove(root);
            evidence.remove(root);
        });
        contexts.clear();
        contexts.putAll(grouped);
        for (ParameterRewriteBinding binding : bindings) {
            if (!changed.contains(binding.declaration())) continue;
            Map<InstructionLocation, Type> values = entries.computeIfAbsent(binding.declaration(), key -> new LinkedHashMap<>());
            Type[] before = Type.getArgumentTypes(binding.original().descriptor());
            Type[] after = Type.getArgumentTypes(binding.implementation().descriptor());
            int slot = (binding.access() & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
            for (int parameter = 0; parameter < before.length; parameter++) {
                if (!before[parameter].equals(after[parameter])) values.put(new InstructionLocation(binding.original(), -1 - slot), after[parameter]);
                slot += before[parameter].getSize();
            }
        }
    }

    /** 在稳定签名下完成所有保留方法体的容器反馈，最终一轮的问题交给正式规划。 */
    public Map<MethodKey, PrimitiveMethodBodyAnalyzer.SignatureFacts> solve(List<ParameterRewriteBinding> bindings,
            Map<MethodKey, Migration> migrations, List<Diagnostic> diagnostics) {
        begin(bindings);
        Set<List<State>> visited = new LinkedHashSet<>();
        List<MethodKey> roots = contexts.keySet().stream().sorted(java.util.Comparator.comparing(MethodKey::toString)).toList();
        List<State> before = roots.stream().map(this::state).toList();
        while (visited.add(before)) {
            Map<MethodKey, PrimitiveMethodBodyAnalyzer.SignatureFacts> facts = new LinkedHashMap<>();
            List<Diagnostic> issues = new ArrayList<>();
            for (ParameterRewriteBinding binding : bindings) {
                var method = ClassFiles.findMethod(classes.get(binding.original().owner()), binding.original().name(), binding.original().descriptor());
                facts.put(binding.original(), PrimitiveMethodBodyAnalyzer.inferSignature(binding, method, migrations,
                        Set.of(), hierarchy, issues, classes, this));
            }
            List<State> after = roots.stream().map(this::state).toList();
            if (before.equals(after)) {
                diagnostics.addAll(issues);
                reports.values().forEach(diagnostics::addAll);
                completeMetadata(bindings, facts, diagnostics);
                return Map.copyOf(facts);
            }
            before = after;
        }
        diagnostics.add(new Diagnostic("RECURSIVE_ANALYSIS_DID_NOT_CONVERGE", null, -1, -1,
                "Method-body container states repeated"));
        return Map.of();
    }

    private void completeMetadata(List<ParameterRewriteBinding> bindings,
            Map<MethodKey, PrimitiveMethodBodyAnalyzer.SignatureFacts> facts, List<Diagnostic> diagnostics) {
        Map<MethodKey, List<RepresentationPlan>> metadata = new LinkedHashMap<>();
        propagations.forEach((root, results) -> {
            ElementFacts elements = new ElementFacts();
            results.forEach(result -> elements.add(List.of(result.declaration()), result.result().facts()));
            metadata.put(root, results.stream().map(result -> new RepresentationPlanner(List.of(result.declaration()),
                    result.input(), result.result(), Map.of(), classes, hierarchy, elements).metadata()).toList());
        });
        for (ParameterRewriteBinding binding : bindings) {
            var current = facts.get(binding.original());
            List<RepresentationPlan> plans = new ArrayList<>();
            plans.add(current.containerPlan());
            for (RepresentationPlan plan : metadata.getOrDefault(binding.declaration(), List.of())) {
                plans.add(new RepresentationPlan(List.of(), List.of(), plan.locals().stream()
                        .filter(local -> local.method().equals(binding.original()) && local.signature() != null).toList(), List.of(), List.of(), plan.dependencies(),
                        plan.methodSignatures().stream().filter(signature -> signature.method().equals(binding.original())).toList(),
                        plan.planningConflicts().stream().filter(conflict -> conflict.location().method().equals(binding.original())).toList(),
                        plan.signatureRewrites().stream().filter(rewrite -> rewrite.position().method().equals(binding.original())).toList()));
            }
            var merged = RepresentationPlanMerger.merge(plans, classes);
            diagnostics.addAll(RepresentationDiagnostics.planConflicts(merged.conflicts()));
            if (merged.plan().isEmpty()) continue;
            facts.put(binding.original(), new PrimitiveMethodBodyAnalyzer.SignatureFacts(current.flow(), current.arguments(),
                    current.returned(), current.returnDemands(), current.calls(), current.sources(), current.parameters(),
                    current.types(), current.migrated(), merged.plan().orElseThrow(), current.containerDiagnostics()));
        }
    }

    MethodFlow source(ParameterRewriteBinding binding, org.objectweb.asm.tree.MethodNode method) {
        MethodFlow existing = sources.get(binding.original());
        if (existing != null) {
            metrics.count(AnalysisMetrics.Count.FLOW_CACHE_HITS, 1);
            return existing;
        }
        long started = System.nanoTime();
        MethodFlow created = new MethodFlow(binding.original().owner(), method);
        sources.put(binding.original(), created);
        metrics.add(AnalysisMetrics.Stage.DATAFLOW, System.nanoTime() - started);
        metrics.count(AnalysisMetrics.Count.ANALYZED_METHODS, 1);
        return created;
    }

    record State(Map<InstructionLocation, Type> values, Map<InstructionLocation, Type> demands,
            Map<InstructionLocation, Type> producers, List<PrimitiveReturnContainerPlanner.ValueSeed> numeric,
            Set<MethodKey> bodies) { }

    State state(MethodKey root) {
        return new State(Map.copyOf(observed.getOrDefault(root, Map.of())),
                Map.copyOf(demands.getOrDefault(root, Map.of())),
                Map.copyOf(producers.getOrDefault(root, Map.of())),
                List.copyOf(numbers.getOrDefault(root, List.of())), rewrittenBodies);
    }

    Map<MethodKey, Map<InstructionLocation, Type>> affected() {
        Map<MethodKey, Map<InstructionLocation, Type>> result = new LinkedHashMap<>();
        observed.forEach((root, values) -> result.put(root, Map.copyOf(values)));
        return Map.copyOf(result);
    }

    List<PropagationEdge> evidence(MethodKey root) {
        return evidence.getOrDefault(root, Set.of()).stream().sorted(java.util.Comparator
                .comparing((PropagationEdge edge) -> edge.fromPoint().key()).thenComparing(edge -> edge.toPoint().key())
                .thenComparing(edge -> edge.kind().name())).toList();
    }

    void propagate(ParameterRewriteBinding binding, MethodFlow flow, Map<AbstractInsnNode, Type> types,
            Set<AbstractInsnNode> migrated, Function<OriginValue, Type> valueType, Map<Integer, Type> returnDemands,
            Set<AbstractInsnNode> proven) {
        Map<InstructionLocation, Type> required = demands.computeIfAbsent(binding.declaration(), key -> new LinkedHashMap<>());
        required.keySet().removeIf(location -> location.method().equals(binding.original()));
        returnDemands.forEach((index, type) -> {
            if (type.getSort() == Type.OBJECT && flow.instruction(index) instanceof MethodInsnNode call && RepresentationQueries.isUnbox(call)) {
                required.put(new InstructionLocation(binding.original(), index), type);
            }
        });
        Map<InstructionLocation, Type> known = observed.computeIfAbsent(binding.declaration(), key -> new LinkedHashMap<>());
        known.forEach((location, type) -> {
            if (location.method().equals(binding.original()) && location.instruction() >= 0) {
                types.put(flow.instruction(location.instruction()), type);
                migrated.add(flow.instruction(location.instruction()));
            }
        });
        List<PrimitiveReturnContainerPlanner.ValueSeed> numeric = numbers.computeIfAbsent(binding.declaration(), key -> new ArrayList<>());
        numeric.removeIf(seed -> seed.caller().equals(binding.original()));
        numeric.addAll(numericSeeds(binding, flow, migrated, valueType));
        numeric.sort(java.util.Comparator.comparing((PrimitiveReturnContainerPlanner.ValueSeed seed) -> seed.caller().toString())
                .thenComparingInt(PrimitiveReturnContainerPlanner.ValueSeed::boxingInstruction));
        if (!numeric.isEmpty()) {
            for (var seed : numeric) {
                if (!seed.caller().equals(binding.original())) continue;
                AbstractInsnNode boxing = flow.instruction(seed.boxingInstruction());
                types.put(boxing, Type.getObjectType(PrimitiveReturnContainerPlanner.wrapper(seed.replacement())));
                migrated.add(boxing);
            }
            PrimitiveReturnContainerPlanner.inferValues(input(binding).containers(), numeric).forEach((location, type) -> {
                known.put(location, type);
                if (location.method().equals(binding.original())) {
                    types.put(flow.instruction(location.instruction()), type);
                    migrated.add(flow.instruction(location.instruction()));
                }
            });
        }
        Map<InstructionLocation, Type> references = producers.computeIfAbsent(binding.declaration(), key -> new LinkedHashMap<>());
        references.keySet().removeIf(location -> location.method().equals(binding.original()));
        for (AbstractInsnNode origin : proven) {
            Type type = types.get(origin);
            if (type != null && type.getSort() == Type.OBJECT && (!isNumericWrapper(type)
                    || flow.indexOf(origin) < 0 || origin instanceof MethodInsnNode call && Type.getReturnType(call.desc).equals(Type.LONG_TYPE))) {
                references.put(new InstructionLocation(binding.original(), flow.indexOf(origin)), type);
            }
        }
        Map<InstructionLocation, Type> seeds = new LinkedHashMap<>(references);
        entries.getOrDefault(binding.declaration(), Map.of()).forEach((location, type) -> {
            if (type.getSort() == Type.OBJECT) seeds.put(location, type);
        });
        if (seeds.isEmpty() && required.isEmpty()) {
            reports.remove(binding.declaration());
            propagations.remove(binding.declaration());
            return;
        }
        RepresentationInput input = input(binding);
        List<RepresentationDiagnostics> diagnostics = new ArrayList<>();
        List<Propagation> results = new ArrayList<>();
        ElementFacts facts = new ElementFacts();
        for (Type representation : java.util.stream.Stream.concat(seeds.values().stream(), required.values().stream()).distinct().toList()) {
            RepresentationMigration declaration = declaration(binding, representation);
            PropagationResult result = new RepresentationSolver(List.of(declaration), Map.of(), hierarchy).solve(input, seeds, required);
            results.add(new Propagation(declaration, input, result));
            facts.add(List.of(declaration), result.facts());
            List<RepresentationIssue> containerIssues = result.issues().stream().filter(issue ->
                    !issue.storages().isEmpty() || !result.facts().graph().storages(issue.anchors()).isEmpty()
                            || issue.code().equals("INVALID_PROPAGATION_INPUT") || issue.code().contains("CONTAINER")
                            || issue.code().contains("STORAGE")).toList();
            diagnostics.add(new RepresentationDiagnostics(declaration, input,
                    new PropagationResult(result.facts(), result.rules(), containerIssues), facts));
            evidence.computeIfAbsent(binding.declaration(), key -> new LinkedHashSet<>()).addAll(result.facts().graph().evidence(
                    result.facts().requested().stream().map(result.facts().points()::get).filter(java.util.Objects::nonNull)
                            .map(ConstraintGraph::value).toList()));
            for (InstructionLocation location : result.facts().migrated()) {
                known.put(location, representation);
                if (!location.method().equals(binding.original()) || location.instruction() < 0) continue;
                AbstractInsnNode origin = flow.instruction(location.instruction());
                types.put(origin, representation);
                migrated.add(origin);
            }
        }
        reports.put(binding.declaration(), RepresentationDiagnostics.collect(diagnostics, List.of(), facts));
        propagations.put(binding.declaration(), List.copyOf(results));
    }

    private RepresentationMigration declaration(ParameterRewriteBinding binding, Type representation) {
        ParameterRewriteBinding root = contexts.getOrDefault(binding.declaration(), List.of()).stream()
                .filter(context -> !context.synthetic()).findFirst().orElse(binding);
        Type[] before = Type.getArgumentTypes(root.original().descriptor());
        Type[] after = Type.getArgumentTypes(root.implementation().descriptor());
        int position = -1;
        for (int parameter = 0; parameter < before.length; parameter++) {
            if (before[parameter].equals(Type.LONG_TYPE) && after[parameter].equals(representation)) {
                position = parameter;
                break;
            }
        }
        var method = ClassFiles.findMethod(classes.get(root.original().owner()), root.original().name(), root.original().descriptor());
        String implementationSignature = GenericContainerSignatures.remapPrimitiveDescriptor(method.signature,
                root.original().descriptor(), root.implementation().descriptor());
        return new RepresentationMigration(root.declaration() + " body " + representation, root.original(), position,
                representation, root.declaration().owner(), binding.representationRules(), binding.containers(),
                method.signature, implementationSignature, root.implementation(), position < 0 ? love.crysh.mixinta.model.MigrationKind.RETURN_VALUE
                        : love.crysh.mixinta.model.MigrationKind.PARAMETER, Type.LONG_TYPE);
    }

    PrimitiveReturnContainerPlanner.Result numericPlan(ParameterRewriteBinding binding) {
        List<PrimitiveReturnContainerPlanner.ValueSeed> seeds = numbers.getOrDefault(binding.declaration(), List.of());
        if (seeds.isEmpty()) return new PrimitiveReturnContainerPlanner.Result(
                new RepresentationPlan(List.of(), List.of(), List.of(), List.of(), List.of(), List.of()), List.of());
        var result = PrimitiveReturnContainerPlanner.planValues(input(binding).containers(), seeds, hierarchy,
                rewrittenBodies.isEmpty() ? Set.of(binding.original()) : rewrittenBodies);
        RepresentationPlan plan = result.plan();
        return new PrimitiveReturnContainerPlanner.Result(new RepresentationPlan(
                plan.edits().stream().filter(edit -> edit.location().method().equals(binding.original())).toList(),
                List.of(), plan.locals().stream().filter(local -> local.method().equals(binding.original())).toList(),
                List.of(), List.of(), plan.dependencies(),
                plan.methodSignatures().stream().filter(signature -> signature.method().equals(binding.original())).toList(),
                plan.planningConflicts(), plan.signatureRewrites().stream().filter(rewrite -> rewrite.position().method().equals(binding.original())).toList()),
                result.diagnostics());
    }

    private static List<PrimitiveReturnContainerPlanner.ValueSeed> numericSeeds(ParameterRewriteBinding binding,
            MethodFlow flow, Set<AbstractInsnNode> migrated, Function<OriginValue, Type> valueType) {
        List<PrimitiveReturnContainerPlanner.ValueSeed> seeds = new ArrayList<>();
        for (int index = 0; index < flow.instructionCount(); index++) {
            if (!(flow.instruction(index) instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKESTATIC
                    || !call.name.equals("valueOf") || Type.getArgumentTypes(call.desc).length != 1) continue;
            Type original = Type.getArgumentTypes(call.desc)[0];
            if (!PrimitiveConversions.isNumeric(original) || !call.owner.equals(PrimitiveReturnContainerPlanner.wrapper(original))) continue;
            OriginValue value = flow.argument(index, call, 0);
            Type actual = valueType.apply(value);
            if (actual == null || !PrimitiveConversions.isNumeric(actual) || actual.equals(original)
                    || value.origins().stream().noneMatch(migrated::contains)) continue;
            seeds.add(new PrimitiveReturnContainerPlanner.ValueSeed(binding.original(), index, original, actual,
                    new MigrationEvidence(binding.declaration().toString(), binding.original(), -1, actual.getDescriptor(),
                            List.of(), List.of(flow.point(index)))));
        }
        return seeds;
    }

    static boolean isNumericWrapper(Type type) {
        return type.getSort() == Type.OBJECT && Set.of("java/lang/Byte", "java/lang/Short", "java/lang/Character",
                "java/lang/Integer", "java/lang/Long", "java/lang/Float", "java/lang/Double").contains(type.getInternalName());
    }

    private RepresentationInput input(ParameterRewriteBinding binding) {
        Set<ContainerContract> contracts = Set.copyOf(binding.containers());
        return inputs.computeIfAbsent(contracts, group -> {
            var analyses = ContainerAnalysis.analyzeAll(classes, excluded, InputSymbols.empty(), hierarchy, List.of(group), metrics);
            return new RepresentationInput(analyses.get(group), Set.of());
        });
    }
}
