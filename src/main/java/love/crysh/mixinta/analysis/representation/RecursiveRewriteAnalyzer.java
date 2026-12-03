package love.crysh.mixinta.analysis.representation;

import love.crysh.mixinta.analysis.declaration.Migration;
import love.crysh.mixinta.analysis.declaration.AlgorithmRule;
import love.crysh.mixinta.analysis.declaration.RepresentationRule;
import love.crysh.mixinta.analysis.declaration.ParameterRewriteBinding;
import love.crysh.mixinta.analysis.declaration.ParameterRewriteBinding.RecursiveOrigin;
import love.crysh.mixinta.analysis.AnalysisMetrics;
import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.bytecode.PrimitiveConversions;
import love.crysh.mixinta.bytecode.InputSymbols;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.model.InstructionLocation;
import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.model.ProgramPoint;
import love.crysh.mixinta.model.PropagationEdge;
import love.crysh.mixinta.model.DependencyKind;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 在冻结方法体上联合推导参数、返回和根规则，收敛后才交给正式方法体规划。 */
public final class RecursiveRewriteAnalyzer {
    private RecursiveRewriteAnalyzer() { }

    private static final class Node {
        final MethodKey original;
        final MethodNode method;
        final ParameterRewriteBinding explicit;
        final Map<MethodKey, RecursiveOrigin> origins = new LinkedHashMap<>();
        final Map<MethodKey, CachedAnalysis> analyses = new LinkedHashMap<>();
        Map<MethodKey, List<PropagationEdge>> evidence = Map.of();
        String descriptor;
        boolean returnResolved;
        final Map<MethodKey, ParameterRewriteBinding> roots;

        Node(MethodKey original, MethodNode method, ParameterRewriteBinding explicit, Map<MethodKey, ParameterRewriteBinding> roots) {
            this.original = original;
            this.method = method;
            this.explicit = explicit;
            this.roots = roots;
            descriptor = explicit == null ? original.descriptor() : explicit.implementation().descriptor();
            returnResolved = explicit != null || !PrimitiveConversions.isNumeric(Type.getReturnType(original.descriptor()));
            if (explicit != null) origins.put(explicit.declaration(), new RecursiveOrigin(explicit.declaration(), List.of()));
        }

        ParameterRewriteBinding binding() {
            if (explicit != null) return explicit;
            var sources = List.copyOf(origins.values());
            List<AlgorithmRule> algorithms = sources.stream().flatMap(source -> roots.get(source.root()).rules().stream()).distinct().toList();
            List<RepresentationRule> representations = sources.stream().flatMap(source -> roots.get(source.root()).representationRules().stream()).distinct().toList();
            return new ParameterRewriteBinding(sources.getFirst().root(), original,
                    new MethodKey(original.owner(), original.name(), descriptor), method.access,
                    false, algorithms, representations, true, sources,
                    sources.stream().flatMap(source -> roots.get(source.root()).containers().stream()).distinct().toList());
        }

        ParameterRewriteBinding binding(MethodKey root) {
            if (explicit != null) return explicit;
            ParameterRewriteBinding source = roots.get(root);
            return new ParameterRewriteBinding(root, original, new MethodKey(original.owner(), original.name(), descriptor),
                    method.access, false, source.rules(), source.representationRules(), true, List.of(origins.get(root)), source.containers());
        }

        boolean expands() { return explicit == null || explicit.recursion(); }
    }

    private record Requirement(Type type, InstructionLocation location, List<RecursiveOrigin> origins) { }
    private record ContextEdge(MethodKey caller, MethodKey target, MethodKey root, InstructionLocation location) { }
    private record AnalysisKey(ParameterRewriteBinding binding, Map<MethodKey, Migration> calls,
            Set<MethodKey> unresolved, MethodBodyContainerAnalysis.State containers) { }
    private record CachedAnalysis(AnalysisKey key, PrimitiveMethodBodyAnalyzer.SignatureFacts facts, List<Diagnostic> diagnostics) { }

    public static List<ParameterRewriteBinding> expand(List<ParameterRewriteBinding> bindings,
            List<Migration> migrations, Set<MethodKey> overwriteTargets, Map<String, ClassNode> classes, ClassHierarchy hierarchy,
            List<Diagnostic> diagnostics) {
        return expand(bindings, migrations, overwriteTargets, classes, hierarchy, diagnostics, new AnalysisMetrics());
    }

    public static List<ParameterRewriteBinding> expand(List<ParameterRewriteBinding> bindings,
            List<Migration> migrations, Set<MethodKey> overwriteTargets, Map<String, ClassNode> classes, ClassHierarchy hierarchy,
            List<Diagnostic> diagnostics, AnalysisMetrics metrics) {
        return expand(bindings, migrations, overwriteTargets, classes, hierarchy, diagnostics, metrics, true);
    }

    static List<ParameterRewriteBinding> expand(List<ParameterRewriteBinding> bindings,
            List<Migration> migrations, Set<MethodKey> overwriteTargets, Map<String, ClassNode> classes, ClassHierarchy hierarchy,
            List<Diagnostic> diagnostics, AnalysisMetrics metrics, boolean incremental) {
        if (bindings.stream().noneMatch(ParameterRewriteBinding::recursion)) return bindings;
        Map<MethodKey, ParameterRewriteBinding> explicit = new LinkedHashMap<>();
        bindings.forEach(binding -> explicit.put(binding.original(), binding));
        Map<MethodKey, Migration> declared = new LinkedHashMap<>();
        migrations.forEach(migration -> declared.put(migration.original(), migration));
        Map<MethodKey, Node> nodes = new LinkedHashMap<>();
        Map<MethodKey, ParameterRewriteBinding> roots = new LinkedHashMap<>();
        bindings.forEach(binding -> roots.put(binding.declaration(), binding));
        for (ParameterRewriteBinding binding : bindings.stream()
                .filter(ParameterRewriteBinding::recursion)
                .sorted(Comparator.comparing(value -> value.original().toString())).toList()) {
            MethodNode method = ClassFiles.findMethod(classes.get(binding.original().owner()),
                    binding.original().name(), binding.original().descriptor());
            if (method == null) {
                diagnostics.add(new Diagnostic("PARAMETER_REWRITE_TARGET_NOT_FOUND", binding.original(), -1, -1,
                        "Recursive root body is absent: " + binding.declaration()));
                continue;
            }
            nodes.put(binding.original(), new Node(binding.original(), method, binding, roots));
        }
        if (!diagnostics.isEmpty()) return bindings;
        Set<List<String>> visited = new LinkedHashSet<>();
        Set<MethodKey> scheduledMethods = Set.of();
        List<List<MethodKey>> components = List.of();
        MethodBodyContainerAnalysis containers = new MethodBodyContainerAnalysis(classes, overwriteTargets, hierarchy, metrics);
        while (visited.add(state(nodes))) {
            List<String> before = state(nodes);
            if (!scheduledMethods.equals(nodes.keySet())) {
                Map<MethodKey, MethodNode> methods = new LinkedHashMap<>();
                nodes.forEach((key, node) -> methods.put(key, node.method));
                components = RecursiveCallGraph.components(methods, hierarchy);
                metrics.set(AnalysisMetrics.Count.RECURSIVE_COMPONENTS, components.size());
                scheduledMethods = Set.copyOf(nodes.keySet());
            }
            Map<MethodKey, Migration> current = new LinkedHashMap<>(declared);
            for (Node node : nodes.values()) {
                if (node.explicit == null && node.origins.isEmpty()) continue;
                current.put(node.original, new Migration(node.original,
                        new MethodKey(node.original.owner(), node.original.name(), node.descriptor),
                        node.method.access, List.of()));
            }
            Map<MethodKey, Map<Integer, List<Requirement>>> requirements = new LinkedHashMap<>();
            Map<MethodKey, Type> returns = new LinkedHashMap<>();
            Map<MethodKey, List<Requirement>> returnRequirements = new LinkedHashMap<>();
            List<ContextEdge> edges = new ArrayList<>();
            Set<MethodKey> unresolvedReturns = nodes.values().stream().filter(node -> !node.returnResolved && !node.origins.isEmpty())
                    .map(node -> node.original).collect(java.util.stream.Collectors.toSet());
            List<Diagnostic> passDiagnostics = new ArrayList<>();
            // 一轮只读现有签名，所有调用边汇总后统一更新，递归环与遍历顺序使用相同契约。
            Map<MethodKey, List<MethodKey>> activeRoots = new LinkedHashMap<>();
            nodes.forEach((key, node) -> activeRoots.put(key, node.origins.keySet().stream().sorted(Comparator.comparing(MethodKey::toString)).toList()));
            List<ParameterRewriteBinding> bodyContexts = new ArrayList<>();
            nodes.values().forEach(node -> node.origins.keySet().forEach(root -> bodyContexts.add(node.binding(root))));
            containers.begin(bodyContexts);
            solveComponents(components, nodes, activeRoots, current, unresolvedReturns, classes, hierarchy, containers, metrics, incremental);
            for (MethodKey methodKey : components.stream().flatMap(List::stream).toList()) {
                Node node = nodes.get(methodKey);
                if (!node.expands()) continue;
                Map<Integer, MethodKey> selectedRules = null;
                for (MethodKey root : activeRoots.get(methodKey)) {
                    CachedAnalysis analysis = node.analyses.get(root);
                    var facts = analysis.facts();
                    passDiagnostics.addAll(analysis.diagnostics());
                    for (var parameter : facts.parameters().entrySet()) {
                        requirements.computeIfAbsent(node.original, key -> new LinkedHashMap<>())
                                .computeIfAbsent(parameter.getKey(), key -> new ArrayList<>()).add(new Requirement(parameter.getValue(),
                                        new InstructionLocation(node.original, -1), List.of(node.origins.get(root))));
                    }
                    if (facts.returned() != null) {
                        Type previous = returns.putIfAbsent(node.original, facts.returned());
                        if (previous != null && !previous.equals(facts.returned())) passDiagnostics.add(new Diagnostic(
                                "RECURSIVE_RETURN_CONFLICT", node.original, -1, -1, previous + " and " + facts.returned() + "; roots=" + node.origins.keySet()));
                    }
                    Map<Integer, MethodKey> chosen = new java.util.TreeMap<>(facts.calls());
                    chosen.putAll(facts.sources());
                    if (selectedRules != null && !selectedRules.equals(chosen)) passDiagnostics.add(new Diagnostic(
                            "RECURSIVE_RULE_CONFLICT", node.original, -1, -1, "Rules disagree across roots " + node.origins.keySet()
                            + ": " + selectedRules + " and " + chosen));
                    selectedRules = chosen;
                    Set<Integer> callSites = new java.util.TreeSet<>(facts.arguments().keySet());
                    callSites.addAll(facts.returnDemands().keySet());
                    for (int index : callSites) {
                        if (chosen.containsKey(index)) continue;
                        MethodInsnNode call = (MethodInsnNode) node.method.instructions.get(index);
                        MethodKey target;
                        try {
                            target = hierarchy.selectInvocation(node.original,
                                    new MethodKey(call.owner, call.name, call.desc), call.getOpcode());
                        } catch (IllegalArgumentException failure) {
                            passDiagnostics.add(new Diagnostic("MISSING_HIERARCHY", node.original, index, -1, failure.getMessage()));
                            continue;
                        }
                        if (target == null || !classes.containsKey(target.owner()) || target.name().startsWith("<")) continue;
                        if (overwriteTargets.contains(target)) continue;
                        edges.add(new ContextEdge(node.original, target, root, new InstructionLocation(node.original, index)));
                        Node child = nodes.get(target);
                        if (child == null) {
                            MethodNode method = ClassFiles.findMethod(classes.get(target.owner()), target.name(), target.descriptor());
                            if (!eligible(classes.get(target.owner()), method)) {
                                passDiagnostics.add(new Diagnostic("RECURSIVE_DISPATCH_UNRESOLVED", node.original, index, -1,
                                        "Cannot migrate " + target + "; roots=" + node.origins.keySet()));
                                continue;
                            }
                            child = new Node(target, method, explicit.get(target), roots);
                            nodes.put(target, child);
                        }
                        InstructionLocation location = new InstructionLocation(node.original, index);
                        List<RecursiveOrigin> sources = extend(node, location).stream().filter(sourceOrigin -> sourceOrigin.root().equals(root)).toList();
                        if (child.explicit == null) {
                            for (RecursiveOrigin source : sources) child.origins.putIfAbsent(source.root(), source);
                        }
                        Map<Integer, List<Requirement>> positions = requirements.computeIfAbsent(target, key -> new LinkedHashMap<>());
                        for (var argument : facts.arguments().getOrDefault(index, Map.of()).entrySet()) {
                            positions.computeIfAbsent(argument.getKey(), key -> new ArrayList<>())
                                    .add(new Requirement(argument.getValue(), location, sources));
                        }
                        if (facts.returnDemands().containsKey(index)) returnRequirements.computeIfAbsent(target, key -> new ArrayList<>())
                                .add(new Requirement(facts.returnDemands().get(index), location, sources));
                    }
                }
            }
            for (var context : containers.affected().entrySet()) {
                ParameterRewriteBinding root = roots.get(context.getKey());
                if (root == null) continue;
                for (MethodKey affected : context.getValue().keySet().stream().filter(location -> location.instruction() >= 0)
                        .map(InstructionLocation::method).distinct().sorted(Comparator.comparing(MethodKey::toString)).toList()) {
                    if (overwriteTargets.contains(affected) || explicit.containsKey(affected) || !classes.containsKey(affected.owner())) continue;
                    MethodNode body = ClassFiles.findMethod(classes.get(affected.owner()), affected.name(), affected.descriptor());
                    if (!eligible(classes.get(affected.owner()), body) || affected.name().startsWith("<")) continue;
                    Node child = nodes.computeIfAbsent(affected, key -> new Node(key, body, null, roots));
                    child.origins.putIfAbsent(context.getKey(), new RecursiveOrigin(context.getKey(),
                            List.of(context.getValue().keySet().stream().filter(location -> location.method().equals(affected)
                                    && location.instruction() >= 0).min(Comparator.comparingInt(InstructionLocation::instruction)).orElseThrow())));
                    edges.add(new ContextEdge(root.original(), affected, context.getKey(), null));
                    metrics.count(AnalysisMetrics.Count.RECURSIVE_FEEDBACKS, 1);
                }
            }
            pruneContexts(nodes, edges);
            captureEvidence(nodes, edges, containers);
            for (Node node : nodes.values()) {
                if (node.explicit == null && node.origins.isEmpty()) {
                    node.descriptor = node.original.descriptor();
                    node.returnResolved = true;
                    continue;
                }
                Type[] parameters = Type.getArgumentTypes(node.original.descriptor());
                Map<Integer, List<Requirement>> positions = requirements.getOrDefault(node.original, Map.of());
                for (var position : positions.entrySet()) {
                    Set<Type> types = new LinkedHashSet<>();
                    position.getValue().forEach(requirement -> types.add(requirement.type()));
                    Type expected = node.explicit == null ? null
                            : Type.getArgumentTypes(node.descriptor)[position.getKey()];
                    if (types.size() != 1 || expected != null && !types.contains(expected)) {
                        passDiagnostics.add(new Diagnostic("RECURSIVE_SIGNATURE_CONFLICT", node.original, -1,
                                position.getKey(), "Required=" + types + ", explicit=" + expected
                                        + ", calls=" + position.getValue()));
                    } else {
                        parameters[position.getKey()] = types.iterator().next();
                    }
                }
                if (node.explicit == null) {
                    Set<Type> demanded = new LinkedHashSet<>();
                    returnRequirements.getOrDefault(node.original, List.of()).forEach(requirement -> demanded.add(requirement.type()));
                    if (demanded.size() > 1) passDiagnostics.add(new Diagnostic("RECURSIVE_RETURN_CONFLICT", node.original, -1, -1,
                            "Return requirements=" + returnRequirements.get(node.original)));
                    Type inferred = returns.getOrDefault(node.original, Type.getReturnType(node.original.descriptor()));
                    if (demanded.size() == 1) inferred = demanded.iterator().next();
                    node.descriptor = Type.getMethodDescriptor(inferred, parameters);
                }
            }
            resolveReturnSources(nodes, hierarchy);
            if (before.equals(state(nodes))) {
                diagnostics.addAll(passDiagnostics);
                validateRootPlans(nodes, current, classes, hierarchy, diagnostics);
                return finish(bindings, nodes, classes, declared, diagnostics);
            }
        }
        diagnostics.add(new Diagnostic("RECURSIVE_ANALYSIS_DID_NOT_CONVERGE", null, -1, -1,
                "Recursive signature states repeated: " + state(nodes)));
        return bindings;
    }

    private static void resolveReturnSources(Map<MethodKey, Node> nodes, ClassHierarchy hierarchy) {
        Set<MethodKey> resolved = nodes.values().stream().filter(node -> node.explicit != null)
                .map(node -> node.original).collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        boolean changed;
        do {
            changed = false;
            for (Node node : nodes.values()) {
                if (resolved.contains(node.original) || node.origins.isEmpty()) continue;
                if (Type.getReturnType(node.original.descriptor()).equals(Type.VOID_TYPE)) {
                    changed |= resolved.add(node.original);
                    continue;
                }
                for (MethodKey root : node.origins.keySet()) {
                    CachedAnalysis analysis = node.analyses.get(root);
                    if (analysis == null) continue;
                    var flow = analysis.facts().flow();
                    for (int index = 0; index < flow.instructionCount(); index++) {
                        int opcode = flow.instruction(index).getOpcode();
                        if (!flow.reachable(index) || opcode < Opcodes.IRETURN || opcode > Opcodes.ARETURN) continue;
                        if (flow.top(index).origins().stream().anyMatch(origin -> hasReturnSource(node, analysis.facts(), origin,
                                nodes, resolved, hierarchy, new LinkedHashSet<>()))) changed |= resolved.add(node.original);
                    }
                }
            }
        } while (changed);
        nodes.values().forEach(node -> node.returnResolved = node.explicit != null || resolved.contains(node.original));
    }

    private static boolean hasReturnSource(Node node, PrimitiveMethodBodyAnalyzer.SignatureFacts facts,
            org.objectweb.asm.tree.AbstractInsnNode origin, Map<MethodKey, Node> nodes, Set<MethodKey> resolved,
            ClassHierarchy hierarchy, Set<org.objectweb.asm.tree.AbstractInsnNode> visiting) {
        if (!visiting.add(origin)) return false;
        int index = facts.flow().indexOf(origin);
        if (index < 0 || facts.sources().containsKey(index) || facts.calls().containsKey(index)) return true;
        if (origin instanceof MethodInsnNode call) {
            try {
                MethodKey target = hierarchy.selectInvocation(node.original, new MethodKey(call.owner, call.name, call.desc), call.getOpcode());
                return !nodes.containsKey(target) || resolved.contains(target);
            } catch (IllegalArgumentException unresolved) {
                return false;
            }
        }
        var inputs = facts.flow().inputs(origin);
        return inputs.stream().allMatch(input -> input.origins().stream().anyMatch(source ->
                hasReturnSource(node, facts, source, nodes, resolved, hierarchy, new LinkedHashSet<>(visiting))));
    }

    private static void solveComponents(List<List<MethodKey>> components, Map<MethodKey, Node> nodes,
            Map<MethodKey, List<MethodKey>> activeRoots, Map<MethodKey, Migration> contracts, Set<MethodKey> unresolved,
            Map<String, ClassNode> classes, ClassHierarchy hierarchy, MethodBodyContainerAnalysis containers,
            AnalysisMetrics metrics, boolean incremental) {
        Map<MethodKey, Set<Integer>> subscribers = new LinkedHashMap<>();
        java.util.ArrayDeque<Integer> pendingComponents = new java.util.ArrayDeque<>();
        Set<Integer> queuedComponents = new LinkedHashSet<>();
        for (int index = 0; index < components.size(); index++) {
            pendingComponents.add(index);
            queuedComponents.add(index);
            for (MethodKey method : components.get(index)) for (MethodKey root : activeRoots.get(method)) {
                subscribers.computeIfAbsent(root, key -> new LinkedHashSet<>()).add(index);
            }
        }
        Set<List<Object>> componentStates = new LinkedHashSet<>();
        while (!pendingComponents.isEmpty()) {
            if (!componentStates.add(List.of(List.copyOf(pendingComponents), subscribers.keySet().stream().map(containers::state).toList()))) {
                throw new love.crysh.mixinta.diagnostic.TypedOverwriteException(List.of(new Diagnostic(
                        "RECURSIVE_ANALYSIS_DID_NOT_CONVERGE", null, -1, -1, "Container feedback states repeated")));
            }
            int componentIndex = pendingComponents.removeFirst();
            queuedComponents.remove(componentIndex);
            List<MethodKey> component = components.get(componentIndex);
            java.util.ArrayDeque<MethodKey> pending = new java.util.ArrayDeque<>(component);
            Set<MethodKey> queued = new LinkedHashSet<>(component);
            Set<List<Object>> states = new LinkedHashSet<>();
            while (!pending.isEmpty()) {
                List<MethodKey> componentRoots = component.stream().flatMap(method -> activeRoots.get(method).stream()).distinct()
                        .sorted(Comparator.comparing(MethodKey::toString)).toList();
                if (!states.add(List.of(List.copyOf(pending), componentRoots.stream().map(containers::state).toList()))) {
                    throw new love.crysh.mixinta.diagnostic.TypedOverwriteException(List.of(new Diagnostic(
                            "RECURSIVE_ANALYSIS_DID_NOT_CONVERGE", pending.getFirst(), -1, -1,
                            "Recursive component states repeated: " + component)));
                }
                MethodKey method = pending.removeFirst();
                queued.remove(method);
                Node node = nodes.get(method);
                if (!node.expands()) continue;
                for (MethodKey root : activeRoots.get(method)) {
                    ParameterRewriteBinding binding = node.binding(root);
                    Map<MethodKey, Migration> dependencies = new LinkedHashMap<>();
                    for (var instruction : node.method.instructions) {
                        if (!(instruction instanceof MethodInsnNode call) || contracts.keySet().stream().noneMatch(key ->
                                key.name().equals(call.name) && key.descriptor().equals(call.desc))) continue;
                        try {
                            MethodKey selected = hierarchy.selectInvocation(method, new MethodKey(call.owner, call.name, call.desc), call.getOpcode());
                            if (contracts.containsKey(selected)) dependencies.put(selected, contracts.get(selected));
                        } catch (IllegalArgumentException ignored) {
                            // 原调用的解析问题由方法约束分析保存。
                        }
                    }
                    Set<MethodKey> unknown = unresolved.stream().filter(dependencies::containsKey).collect(java.util.stream.Collectors.toSet());
                    MethodBodyContainerAnalysis.State before = containers.state(root);
                    AnalysisKey key = new AnalysisKey(binding, Map.copyOf(dependencies), unknown, before);
                    CachedAnalysis previous = node.analyses.get(root);
                    if (incremental && previous != null && previous.key().equals(key)) {
                        metrics.count(AnalysisMetrics.Count.RECURSIVE_CACHE_HITS, 1);
                        continue;
                    }
                    List<Diagnostic> issues = new ArrayList<>();
                    var facts = PrimitiveMethodBodyAnalyzer.inferSignature(binding, node.method, contracts,
                            unresolved, hierarchy, issues, classes, containers);
                    metrics.count(AnalysisMetrics.Count.RECURSIVE_ANALYSES, 1);
                    var after = containers.state(root);
                    node.analyses.put(root, new CachedAnalysis(new AnalysisKey(binding, Map.copyOf(dependencies), unknown, after), facts, List.copyOf(issues)));
                    if (!before.equals(after)) {
                        for (MethodKey affected : component) if (queued.add(affected)) pending.addLast(affected);
                        for (int affected : subscribers.get(root)) {
                            if (affected != componentIndex && queuedComponents.add(affected)) pendingComponents.addLast(affected);
                        }
                    }
                }
            }
        }
    }

    private static void pruneContexts(Map<MethodKey, Node> nodes, List<ContextEdge> edges) {
        Map<MethodKey, Map<MethodKey, RecursiveOrigin>> reachable = new LinkedHashMap<>();
        Map<MethodKey, Map<MethodKey, List<ContextEdge>>> calls = new LinkedHashMap<>();
        edges.forEach(edge -> calls.computeIfAbsent(edge.root(), key -> new LinkedHashMap<>())
                .computeIfAbsent(edge.caller(), key -> new ArrayList<>()).add(edge));
        calls.values().forEach(callers -> callers.values().forEach(outgoing -> outgoing.sort(
                Comparator.comparing((ContextEdge edge) -> edge.location() == null ? -1 : edge.location().instruction())
                        .thenComparing(edge -> edge.target().toString()))));
        for (Node root : nodes.values()) {
            if (root.explicit == null || !root.explicit.recursion()) continue;
            Map<MethodKey, RecursiveOrigin> reached = new LinkedHashMap<>();
            java.util.ArrayDeque<MethodKey> pending = new java.util.ArrayDeque<>();
            pending.add(root.original);
            reached.put(root.original, new RecursiveOrigin(root.explicit.declaration(), List.of()));
            while (!pending.isEmpty()) {
                MethodKey caller = pending.removeFirst();
                for (ContextEdge edge : calls.getOrDefault(root.explicit.declaration(), Map.of()).getOrDefault(caller, List.of())) {
                    if (reached.containsKey(edge.target()) || !nodes.containsKey(edge.target())) continue;
                    List<InstructionLocation> path = new ArrayList<>(reached.get(caller).path());
                    if (edge.location() != null) path.add(edge.location());
                    else path.addAll(nodes.get(edge.target()).origins.get(edge.root()).path());
                    reached.put(edge.target(), new RecursiveOrigin(root.explicit.declaration(), path));
                    pending.addLast(edge.target());
                }
            }
            reachable.put(root.explicit.declaration(), reached);
        }
        for (Node node : nodes.values()) {
            if (node.explicit != null) continue;
            node.origins.keySet().removeIf(root -> !reachable.getOrDefault(root, Map.of()).containsKey(node.original));
            node.origins.replaceAll((root, origin) -> reachable.get(root).get(node.original));
        }
    }

    private static void validateRootPlans(Map<MethodKey, Node> nodes, Map<MethodKey, Migration> migrations,
            Map<String, ClassNode> classes, ClassHierarchy hierarchy, List<Diagnostic> diagnostics) {
        if (!diagnostics.isEmpty()) return;
        for (Node node : nodes.values()) {
            if (node.explicit != null || node.origins.size() < 2) continue;
            List<Object> previous = null;
            for (MethodKey root : node.origins.keySet().stream().sorted(Comparator.comparing(MethodKey::toString)).toList()) {
                ParameterRewriteBinding binding = node.binding(root);
                var facts = node.analyses.get(root).facts();
                boolean reference = facts.types().entrySet().stream().anyMatch(entry -> entry.getValue().getSort() == Type.OBJECT
                        && facts.migrated().contains(entry.getKey()));
                if (!reference) continue;
                List<Diagnostic> scoped = new ArrayList<>();
                var plan = MethodBodyRewriteAnalyzer.analyze(binding, classes, migrations, InputSymbols.empty(), hierarchy, scoped, facts);
                for (Diagnostic issue : scoped) diagnostics.add(issue.withFailureDetail(
                        issue.failureDetail() + " root=" + root + "; path=" + node.origins.get(root).path()));
                if (plan == null) continue;
                List<Object> actions = new ArrayList<>(plan.invocations());
                actions.add(plan.returnEncoders());
                plan.operations().edits().forEach(edit -> actions.add(java.util.Arrays.asList(edit.location(), edit.action(), edit.helper())));
                plan.operations().arguments().forEach(argument -> actions.add(java.util.Arrays.asList(argument.location(),
                        argument.parameter(), argument.implementation(), argument.representation(), argument.encoder())));
                if (previous != null && !previous.equals(actions)) diagnostics.add(new Diagnostic("RECURSIVE_RULE_CONFLICT",
                        node.original, -1, -1, "Boundary rules disagree across roots " + node.origins.keySet()));
                previous = actions;
            }
        }
    }

    private static List<ParameterRewriteBinding> finish(List<ParameterRewriteBinding> bindings,
            Map<MethodKey, Node> nodes, Map<String, ClassNode> classes, Map<MethodKey, Migration> declared,
            List<Diagnostic> diagnostics) {
        List<ParameterRewriteBinding> result = new ArrayList<>(bindings);
        Set<MethodKey> implementations = new LinkedHashSet<>();
        declared.values().forEach(migration -> implementations.add(migration.implementation()));
        for (Node node : nodes.values()) {
            if (node.explicit == null && node.origins.isEmpty()) continue;
            if (!node.returnResolved) {
                diagnostics.add(new Diagnostic("RECURSIVE_RETURN_UNRESOLVED", node.original, -1, -1,
                        "Return inference has no resolved source; origins=" + node.origins.values()));
            }
            if (node.explicit != null) continue;
            ParameterRewriteBinding binding = node.binding();
            if (!implementations.add(binding.implementation())
                    || !node.original.descriptor().equals(node.descriptor)
                    && ClassFiles.findMethod(classes.get(node.original.owner()), node.original.name(), node.descriptor) != null) {
                diagnostics.add(new Diagnostic("RECURSIVE_SIGNATURE_COLLISION", node.original, -1, -1,
                        binding.implementation() + "; origins=" + binding.recursiveOrigins()));
            }
            if (Arrays.stream(Type.getArgumentTypes(node.descriptor)).mapToInt(Type::getSize).sum()
                    + ((node.method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0) > 255) {
                diagnostics.add(new Diagnostic("PARAMETER_LIMIT", node.original, -1, -1, node.descriptor));
            }
            result.add(binding);
        }
        return result.stream().map(binding -> {
            Node node = nodes.get(binding.original());
            return node == null ? binding : binding.withRecursiveEvidence(node.evidence);
        }).toList();
    }

    private static void captureEvidence(Map<MethodKey, Node> nodes, List<ContextEdge> calls, MethodBodyContainerAnalysis containers) {
        Map<MethodKey, Set<PropagationEdge>> graphs = new LinkedHashMap<>();
        for (Node node : nodes.values()) {
            for (MethodKey root : node.origins.keySet()) {
                Set<PropagationEdge> graph = graphs.computeIfAbsent(root, key -> new LinkedHashSet<>(containers.evidence(key)));
                CachedAnalysis analysis = node.analyses.get(root);
                if (analysis == null) continue;
                var facts = analysis.facts();
                for (int index = 0; index < facts.flow().instructionCount(); index++) {
                    if (!facts.flow().reachable(index)) continue;
                    for (var input : facts.flow().inputs(facts.flow().instruction(index))) {
                        for (var origin : input.origins()) {
                            if (facts.migrated().contains(origin)) graph.add(new PropagationEdge(
                                    point(node.original, facts.flow(), index), point(node.original, facts.flow(), facts.flow().indexOf(origin)), DependencyKind.SOURCE_RESULT));
                        }
                    }
                    int opcode = facts.flow().instruction(index).getOpcode();
                    if (opcode >= Opcodes.IRETURN && opcode <= Opcodes.ARETURN) graph.add(new PropagationEdge(
                            new ProgramPoint(node.original, -1, node.original.toString(), "return"), point(node.original, facts.flow(), index), DependencyKind.TARGET_RETURN));
                }
            }
        }
        for (ContextEdge call : calls) {
            if (call.location() == null || !graphs.containsKey(call.root()) || !nodes.containsKey(call.target())) continue;
            Node caller = nodes.get(call.caller());
            var analysis = caller.analyses.get(call.root());
            if (analysis == null) continue;
            ProgramPoint invocation = point(call.caller(), analysis.facts().flow(), call.location().instruction());
            Set<PropagationEdge> graph = graphs.get(call.root());
            if (!Type.getReturnType(call.target().descriptor()).equals(Type.VOID_TYPE)) graph.add(new PropagationEdge(invocation,
                    new ProgramPoint(call.target(), -1, call.target().toString(), "return"), DependencyKind.TARGET_RETURN));
            int slot = (nodes.get(call.target()).method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
            int parameterIndex = 0;
            for (Type parameter : Type.getArgumentTypes(call.target().descriptor())) {
                ProgramPoint argument = new ProgramPoint(call.caller(), call.location().instruction(), invocation.symbol(), "argument=" + parameterIndex);
                graph.add(new PropagationEdge(new ProgramPoint(call.target(), -1 - slot, call.target().toString(), "local=" + slot),
                        argument, DependencyKind.TARGET_ARGUMENT));
                MethodInsnNode instruction = (MethodInsnNode) analysis.facts().flow().instruction(call.location().instruction());
                for (var origin : analysis.facts().flow().argument(call.location().instruction(), instruction, parameterIndex).origins()) {
                    graph.add(new PropagationEdge(argument, point(call.caller(), analysis.facts().flow(), analysis.facts().flow().indexOf(origin)), DependencyKind.SOURCE_RESULT));
                }
                slot += parameter.getSize();
                parameterIndex++;
            }
        }
        for (Node node : nodes.values()) {
            Map<MethodKey, List<PropagationEdge>> selected = new LinkedHashMap<>();
            node.origins.keySet().stream().sorted(Comparator.comparing(MethodKey::toString)).forEach(root -> selected.put(root,
                    graphs.getOrDefault(root, Set.of()).stream().sorted(Comparator.comparing((PropagationEdge edge) -> edge.fromPoint().key())
                            .thenComparing(edge -> edge.toPoint().key()).thenComparing(edge -> edge.kind().name())).toList()));
            node.evidence = Map.copyOf(selected);
        }
    }

    private static ProgramPoint point(MethodKey method, love.crysh.mixinta.analysis.flow.MethodFlow flow, int index) {
        if (index < 0) return new ProgramPoint(method, index, method.toString(), "local=" + (-1 - index));
        var instruction = flow.instruction(index);
        return new ProgramPoint(method, index, instruction instanceof MethodInsnNode call
                ? new MethodKey(call.owner, call.name, call.desc).toString() : "opcode=" + instruction.getOpcode());
    }

    private static boolean eligible(ClassNode owner, MethodNode method) {
        return method != null && method.instructions.size() != 0
                && (method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) == 0
                && (owner.access & Opcodes.ACC_INTERFACE) == 0
                && ((method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL)) != 0
                    || (owner.access & Opcodes.ACC_FINAL) != 0);
    }

    private static List<RecursiveOrigin> extend(Node node, InstructionLocation location) {
        List<RecursiveOrigin> result = new ArrayList<>();
        for (RecursiveOrigin origin : node.origins.values()) {
            List<InstructionLocation> path = new ArrayList<>(origin.path());
            path.add(location);
            result.add(new RecursiveOrigin(origin.root(), path));
        }
        return result;
    }

    private static List<String> state(Map<MethodKey, Node> nodes) {
        return nodes.values().stream().map(node -> node.original + " -> " + node.descriptor
                + " resolved=" + node.returnResolved + " " + node.origins + " facts=" + node.analyses.entrySet().stream()
                .filter(entry -> node.origins.containsKey(entry.getKey())).sorted(Map.Entry.comparingByKey(Comparator.comparing(MethodKey::toString)))
                .map(entry -> {
                    var facts = entry.getValue().facts();
                    return entry.getKey() + " " + facts.arguments() + " " + facts.returned() + " " + facts.parameters()
                            + " " + facts.returnDemands() + " " + facts.calls() + " " + facts.sources()
                            + " " + facts.types().entrySet().stream().sorted(Comparator.comparingInt(value -> facts.flow().indexOf(value.getKey())))
                            .map(value -> facts.flow().indexOf(value.getKey()) + "=" + value.getValue()
                                    + ":" + facts.migrated().contains(value.getKey())).toList();
                }).toList()).toList();
    }
}
