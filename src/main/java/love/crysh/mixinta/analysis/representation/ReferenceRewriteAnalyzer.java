package love.crysh.mixinta.analysis.representation;

import love.crysh.mixinta.analysis.declaration.Migration;
import love.crysh.mixinta.analysis.declaration.ParameterRewriteBinding;
import love.crysh.mixinta.analysis.declaration.ReferenceRuleReader.Rule;
import love.crysh.mixinta.analysis.declaration.RepresentationMigration;
import love.crysh.mixinta.analysis.container.ContainerAccess;
import love.crysh.mixinta.analysis.container.ContainerAnalysis;
import love.crysh.mixinta.analysis.container.StorageSlot;
import love.crysh.mixinta.analysis.AnalysisMetrics;
import love.crysh.mixinta.analysis.declaration.RepresentationRuleReader;
import love.crysh.mixinta.analysis.flow.MethodFlow;
import love.crysh.mixinta.analysis.flow.OriginValue;
import love.crysh.mixinta.analysis.plan.ReferenceRewritePlan;
import love.crysh.mixinta.analysis.plan.RepresentationPlan;
import love.crysh.mixinta.anno.TypeRule;
import love.crysh.mixinta.bytecode.ClassFiles;
import love.crysh.mixinta.bytecode.ClassHierarchy;
import love.crysh.mixinta.bytecode.InputSymbols;
import love.crysh.mixinta.bytecode.MethodLinkage;
import love.crysh.mixinta.bytecode.MethodReferences;
import love.crysh.mixinta.bytecode.PrimitiveConversions;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.diagnostic.TypedOverwriteException;
import love.crysh.mixinta.model.InstructionLocation;
import love.crysh.mixinta.model.MethodKey;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.analysis.BasicInterpreter;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/** 在投影前对原调用、生产者和所有消费位置共同求解。 */
public final class ReferenceRewriteAnalyzer {
    private static final Type OBJECT = Type.getObjectType("java/lang/Object");
    private static final Type NULL = BasicInterpreter.NULL_TYPE;

    private ReferenceRewriteAnalyzer() { }

    public record Result(ReferenceRewritePlan plan, List<ParameterRewriteBinding> bodies, List<Migration> migrations) { }

    private record Synthesis(Migration contract, Set<MethodKey> roots, InstructionLocation trigger) { }
    private record ContainerDemand(int instruction, int parameter, Type expected, Set<MethodKey> roots) {
        private ContainerDemand { roots = Set.copyOf(roots); }
    }
    private record Alternatives(MethodSolver solver, List<State> states) { }
    private record Selection(MethodSolver solver, State state) { }
    private record Complete<T>(Result result, Map<MethodKey, Selection> choices, Map<MethodKey, Synthesis> synthesis, T output) { }
    private record Actions(ReferenceRewritePlan plan, List<Migration> migrations) { }

    public static <T> T solve(Map<String, ClassNode> classes, List<Migration> migrations, List<ParameterRewriteBinding> bodies,
            Set<MethodKey> overwritten, InputSymbols symbols, ClassHierarchy hierarchy, AnalysisMetrics metrics,
            List<Diagnostic> diagnostics, Function<Result, T> validate) {
        Map<MethodKey, Migration> targets = new LinkedHashMap<>();
        Map<MethodKey, List<Rule>> rules = new LinkedHashMap<>();
        Map<MethodKey, ParameterRewriteBinding> legacy = new LinkedHashMap<>();
        bodies.stream().filter(ParameterRewriteBinding::synthetic).forEach(binding -> legacy.put(binding.original(), binding));
        Map<MethodKey, Migration> prior = new LinkedHashMap<>();
        var declared = new LinkedHashSet<>(overwritten);
        for (Migration migration : migrations) {
            if (legacy.containsKey(migration.original())) prior.put(migration.original(), migration);
            else declared.add(migration.original());
            if (!RepresentationMigration.objectChange(migration.original().descriptor(), migration.implementation().descriptor())) continue;
            targets.put(migration.original(), migration);
            List<Rule> bound = new ArrayList<>();
            for (Rule rule : migration.referenceRules()) {
                Rule resolved = rule.resolve(classes);
                if (resolved == null) diagnostics.add(new Diagnostic("RULE_HELPER_UNAVAILABLE", migration.original(), -1, -1, rule.id()));
                else bound.add(resolved);
            }
            rules.put(migration.original(), List.copyOf(bound));
        }
        TypedOverwriteException.throwIfErrors(diagnostics);
        if (targets.isEmpty()) return validate.apply(new Result(ReferenceRewritePlan.empty(), List.of(), List.of()));
        Map<MethodKey, List<ContainerDemand>> containerDemands = containerDemands(classes, targets, symbols,
                hierarchy, metrics, diagnostics);
        TypedOverwriteException.throwIfErrors(diagnostics);
        Set<MethodKey> placeholders = bodies.stream().filter(binding -> !binding.synthetic()).map(ParameterRewriteBinding::implementation)
                .collect(java.util.stream.Collectors.toSet());
        Set<MethodKey> retained = bodies.stream().map(ParameterRewriteBinding::original).collect(java.util.stream.Collectors.toSet());
        Map<MethodKey, ParameterRewriteBinding> expandable = new LinkedHashMap<>();
        bodies.stream().filter(ParameterRewriteBinding::recursion).filter(binding -> targets.containsKey(binding.original()))
                .forEach(binding -> expandable.put(binding.original(), binding));
        var pending = new ArrayDeque<Map<MethodKey, Synthesis>>();
        var seen = new HashSet<Map<MethodKey, Synthesis>>();
        pending.add(Map.of());
        var complete = new ArrayList<Complete<T>>();
        Map<Actions, T> validated = new HashMap<>();
        var failures = new LinkedHashSet<Diagnostic>();
        while (!pending.isEmpty()) {
            var synthesis = pending.removeFirst();
            if (!seen.add(synthesis)) continue;
            var contracts = new LinkedHashMap<>(targets);
            synthesis.forEach((method, inferred) -> contracts.put(method, inferred.contract()));
            var problems = new ArrayList<Diagnostic>();
            var proposals = new LinkedHashSet<Synthesis>();
            var alternatives = discover(classes, contracts, synthesis, retained, placeholders, expandable.keySet(),
                    symbols, hierarchy, rules, prior, declared, containerDemands, proposals, problems);
            for (Synthesis proposal : proposals) {
                var next = new LinkedHashMap<>(synthesis);
                var previous = next.put(proposal.contract().original(), proposal);
                if (!proposal.equals(previous)) pending.add(Map.copyOf(next));
            }
            if (!problems.isEmpty()) {
                failures.addAll(problems);
                continue;
            }
            int[] selections = new int[alternatives.size()];
            do {
                Map<MethodKey, Selection> choices = new LinkedHashMap<>();
                for (int i = 0; i < selections.length; i++) {
                    var entry = alternatives.get(i);
                    choices.put(entry.solver().key, new Selection(entry.solver(), entry.states().get(selections[i])));
                }
                try {
                    var result = materialize(choices, synthesis, expandable, legacy, classes);
                    T output = validated.computeIfAbsent(actions(result), unused -> validate.apply(result));
                    complete.add(new Complete<>(result, choices, synthesis, output));
                } catch (TypedOverwriteException invalid) {
                    failures.addAll(invalid.diagnostics());
                }
            } while (advance(selections, alternatives));
        }
        if (complete.isEmpty()) diagnostics.addAll(failures);
        else {
            var surviving = new LinkedHashMap<Actions, Complete<T>>();
            for (var candidate : complete) {
                var action = actions(candidate.result());
                if (surviving.containsKey(action)) continue;
                if (complete.stream().noneMatch(other -> !actions(other.result()).equals(action) && dominates(other, candidate))) {
                    surviving.put(action, candidate);
                }
            }
            if (surviving.size() == 1) return surviving.firstEntry().getValue().output();
            var distinct = new ArrayList<>(surviving.values());
            diagnostics.add(distinct.size() >= 2 ? ambiguity(distinct.get(0), distinct.get(1))
                    : new Diagnostic("AMBIGUOUS_REFERENCE_MIGRATION", null, -1, -1, "No consistently preferred action combination"));
        }
        TypedOverwriteException.throwIfErrors(diagnostics);
        throw new IllegalStateException("Reference search produced no result or diagnostic");
    }

    private static List<Alternatives> discover(Map<String, ClassNode> classes, Map<MethodKey, Migration> targets,
            Map<MethodKey, Synthesis> synthesis, Set<MethodKey> retained, Set<MethodKey> placeholders,
            Set<MethodKey> expandable, InputSymbols symbols, ClassHierarchy hierarchy, Map<MethodKey, List<Rule>> rules,
            Map<MethodKey, Migration> prior, Set<MethodKey> declared,
            Map<MethodKey, List<ContainerDemand>> containerDemands, Set<Synthesis> proposals, List<Diagnostic> diagnostics) {
        var alternatives = new ArrayList<Alternatives>();
        Set<String> signatures = targets.keySet().stream().map(ReferenceRewriteAnalyzer::signature).collect(java.util.stream.Collectors.toSet());
        for (var node : classes.values().stream().sorted(Comparator.comparing(value -> value.name)).toList()) {
            for (var method : node.methods) {
                var key = new MethodKey(node.name, method.name, method.desc);
                if (placeholders.contains(key) || method.instructions.size() == 0) continue;
                Migration body = retained.contains(key) || synthesis.containsKey(key) ? targets.get(key) : null;
                Map<Integer, Migration> fixed = new LinkedHashMap<>();
                var instructions = method.instructions.toArray();
                try {
                    for (int index = 0; index < instructions.length; index++) {
                        if (!(instructions[index] instanceof MethodInsnNode call) || !signatures.contains(call.name + call.desc)) continue;
                        MethodKey selected = select(symbols, hierarchy, key, call);
                        if (selected != null && targets.containsKey(selected)) fixed.put(index, targets.get(selected));
                    }
                    if (fixed.isEmpty() && body == null && !containerDemands.containsKey(key)) continue;
                    var solver = new MethodSolver(key, method, body, fixed, symbols, hierarchy, rules, synthesis, expandable,
                            classes, targets, prior, declared, containerDemands.getOrDefault(key, List.of()));
                    var states = solver.solve(diagnostics);
                    proposals.addAll(solver.proposals);
                    if (!states.isEmpty()) alternatives.add(new Alternatives(solver, states));
                } catch (IllegalArgumentException invalid) {
                    diagnostics.add(new Diagnostic("REFERENCE_ANALYSIS_FAILED", key, -1, -1, invalid.getMessage()));
                }
            }
        }
        return alternatives;
    }

    private static Map<MethodKey, List<ContainerDemand>> containerDemands(Map<String, ClassNode> classes,
            Map<MethodKey, Migration> migrations, InputSymbols symbols, ClassHierarchy hierarchy,
            AnalysisMetrics metrics, List<Diagnostic> diagnostics) {
        Map<Type, Set<Type>> replacements = new java.util.TreeMap<>(Comparator.comparing(Type::getDescriptor));
        Map<Type, Set<MethodKey>> roots = new java.util.TreeMap<>(Comparator.comparing(Type::getDescriptor));
        for (Migration migration : migrations.values().stream().sorted(Comparator.comparing(value ->
                value.original().toString())).toList()) {
            Type[] before = Type.getArgumentTypes(migration.original().descriptor());
            Type[] after = Type.getArgumentTypes(migration.implementation().descriptor());
            for (int index = 0; index < before.length; index++) addContainerMapping(before[index], after[index],
                    migration.original(), replacements, roots);
            addContainerMapping(Type.getReturnType(migration.original().descriptor()),
                    Type.getReturnType(migration.implementation().descriptor()), migration.original(), replacements, roots);
        }
        replacements.entrySet().removeIf(entry -> entry.getValue().isEmpty());
        if (replacements.isEmpty()) return Map.of();
        replacements.forEach((original, targets) -> {
            if (targets.size() != 1) diagnostics.add(new Diagnostic("CONFLICTING_REFERENCE_CONTAINER_MIGRATION",
                    null, -1, -1, original + " maps to " + targets));
        });
        if (!diagnostics.isEmpty()) return Map.of();

        Map<Set<love.crysh.mixinta.analysis.container.ContainerContract>, ContainerAnalysis> groups =
                ContainerAnalysis.analyzeAll(classes, Set.of(), symbols, hierarchy, List.of(Set.of()), metrics);
        ContainerAnalysis analysis = groups.get(Set.of());
        if (analysis == null || !analysis.failures().isEmpty()) {
            diagnostics.add(new Diagnostic("REFERENCE_CONTAINER_ANALYSIS_FAILED", null, -1, -1,
                    analysis == null ? "Container analysis did not produce its empty-contract group"
                            : analysis.failures().stream().map(ContainerAnalysis.Failure::message).toList().toString()));
            return Map.of();
        }
        Map<MethodKey, Set<ContainerDemand>> demands = new LinkedHashMap<>();
        for (ContainerAccess read : analysis.accesses()) {
            if (read.summary() == null || !read.summary().readsElement() || !listElementRead(read.call())) continue;
            AbstractInsnNode[] instructions = read.flow().source().method().instructions.toArray();
            int castIndex = nextReal(instructions, read.instruction() + 1);
            if (castIndex < 0 || !(instructions[castIndex] instanceof TypeInsnNode cast)
                    || cast.getOpcode() != Opcodes.CHECKCAST) continue;
            Type old = Type.getObjectType(cast.desc);
            Set<Type> possibleReplacements = replacements.get(old);
            Type replacement = possibleReplacements == null ? null : possibleReplacements.iterator().next();
            if (replacement == null) continue;
            Set<MethodKey> migrationRoots = roots.getOrDefault(old, Set.of());
            if (migrationRoots.isEmpty()) continue;
            if (!read.receivers().unknownOrigins().isEmpty() || read.receivers().nullable()
                    || read.receivers().storages().isEmpty()) {
                diagnostics.add(containerProblem(read, "UNRESOLVED_REFERENCE_CONTAINER_ALIAS",
                        "Read receiver has unknown, nullable, or missing storage origins"));
                continue;
            }
            Set<StorageSlot> slots = read.receivers().slots(read.summary().channel());
            for (StorageSlot slot : slots) {
                for (ContainerAccess access : analysis.accesses()) {
                    int channel = access.summary() == null ? read.summary().channel() : access.summary().channel();
                    if (!access.receivers().slots(channel).contains(slot)) continue;
                    if (!access.receivers().unknownOrigins().isEmpty()) {
                        diagnostics.add(containerProblem(access, "UNRESOLVED_REFERENCE_CONTAINER_ALIAS",
                                "A potentially aliased receiver also has unknown origins"));
                        continue;
                    }
                    if (access.summary() == null) {
                        diagnostics.add(containerProblem(access, "UNKNOWN_REFERENCE_CONTAINER_USE",
                                "A potentially aliased container use has no element-effect summary"));
                        continue;
                    }
                    if (!access.summary().writesElement()) continue;
                    int parameter = access.summary().elementParameter();
                    if (parameter < 0 || parameter >= Type.getArgumentTypes(access.call().desc).length) {
                        diagnostics.add(containerProblem(access, "UNRESOLVED_REFERENCE_CONTAINER_WRITE",
                                "Container write has no element argument"));
                        continue;
                    }
                    demands.computeIfAbsent(access.flow().source().key(), unused -> new LinkedHashSet<>())
                            .add(new ContainerDemand(access.instruction(), parameter, replacement, migrationRoots));
                }
            }
        }
        Map<MethodKey, List<ContainerDemand>> result = new LinkedHashMap<>();
        demands.forEach((method, values) -> result.put(method, values.stream()
                .sorted(Comparator.comparingInt(ContainerDemand::instruction)
                        .thenComparingInt(ContainerDemand::parameter)
                        .thenComparing(value -> value.expected().getDescriptor())).toList()));
        return Map.copyOf(result);
    }

    private static void addContainerMapping(Type before, Type after, MethodKey root,
            Map<Type, Set<Type>> replacements, Map<Type, Set<MethodKey>> roots) {
        if (!RepresentationMigration.objectChange(before, after)) return;
        replacements.computeIfAbsent(before, unused -> new java.util.TreeSet<>(Comparator.comparing(Type::getDescriptor))).add(after);
        roots.computeIfAbsent(before, unused -> new java.util.TreeSet<>(Comparator.comparing(MethodKey::toString))).add(root);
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

    private static Diagnostic containerProblem(ContainerAccess access, String code, String message) {
        return new Diagnostic(code, access.flow().source().key(), access.instruction(),
                access.summary() == null ? -1 : access.summary().elementParameter(), message);
    }

    private static boolean advance(int[] selections, List<Alternatives> alternatives) {
        for (int i = selections.length - 1; i >= 0; i--) {
            if (++selections[i] < alternatives.get(i).states().size()) return true;
            selections[i] = 0;
        }
        return false;
    }

    private static Result materialize(Map<MethodKey, Selection> choices, Map<MethodKey, Synthesis> synthesis,
            Map<MethodKey, ParameterRewriteBinding> expandable, Map<MethodKey, ParameterRewriteBinding> legacy, Map<String, ClassNode> classes) {
        List<Diagnostic> diagnostics = new ArrayList<>();
        List<ReferenceRewritePlan.Call> calls = new ArrayList<>();
        List<ReferenceRewritePlan.Return> returns = new ArrayList<>();
        List<ReferenceRewritePlan.Local> locals = new ArrayList<>();
        Set<RepresentationPlan.Bridge> bridges = new LinkedHashSet<>();
        Set<MethodKey> grounded = new LinkedHashSet<>();
        Map<MethodKey, Set<MethodKey>> returnDependencies = new LinkedHashMap<>();
        var ordered = synthesis.values().stream().sorted(Comparator.comparing(value -> value.contract().original().toString())).toList();
        for (var inferred : ordered) {
            var trigger = choices.get(inferred.trigger().method());
            if (trigger == null || !trigger.solver().supports(trigger.state(), inferred)) {
                diagnostics.add(new Diagnostic("INACTIVE_RECURSIVE_REFERENCE_MIGRATION", inferred.trigger().method(),
                        inferred.trigger().instruction(), -1, inferred.contract().implementation().toString()));
            }
        }
        for (var choice : choices.values()) {
            var solver = choice.solver();
            try {
                var access = new RuleAccess(solver.key, classes, diagnostics);
                solver.plan(choice.state(), access, calls, returns);
                solver.locals(choice.state(), locals);
                bridges.addAll(access.bridges());
                if (synthesis.containsKey(solver.key) && !solver.returnRoots.isEmpty()) {
                    Set<MethodKey> dependencies = new LinkedHashSet<>();
                    if (solver.returnEvidence(choice.state(), dependencies)) grounded.add(solver.key);
                    returnDependencies.put(solver.key, dependencies);
                }
            } catch (IllegalArgumentException invalid) {
                diagnostics.add(new Diagnostic("REFERENCE_ANALYSIS_FAILED", solver.key, -1, -1, invalid.getMessage()));
            }
        }
        int groundedCount;
        do {
            groundedCount = grounded.size();
            returnDependencies.forEach((method, dependencies) -> {
                if (dependencies.stream().anyMatch(grounded::contains)) grounded.add(method);
            });
        } while (groundedCount != grounded.size());
        for (var method : returnDependencies.keySet()) if (!grounded.contains(method)) {
            diagnostics.add(new Diagnostic("UNPROVEN_RECURSIVE_REFERENCE_RETURN", method, -1, -1, "No independent normal return"));
        }
        TypedOverwriteException.throwIfErrors(diagnostics);
        var added = new ArrayList<ParameterRewriteBinding>();
        var migrations = new ArrayList<Migration>();
        for (var inferred : ordered) {
            var contract = inferred.contract();
            var origins = inferred.roots().stream().sorted(Comparator.comparing(MethodKey::toString))
                    .map(root -> new ParameterRewriteBinding.RecursiveOrigin(expandable.get(root).declaration(), List.of(inferred.trigger())))
                    .toList();
            var previous = legacy.get(contract.original());
            var binding = previous == null
                    ? new ParameterRewriteBinding(origins.getFirst().root(), contract.original(), contract.implementation(),
                            contract.access(), false, List.of(), List.of(), true, origins)
                    : new ParameterRewriteBinding(previous.declaration(), contract.original(), contract.implementation(),
                            contract.access(), false, previous.rules(), previous.representationRules(), true,
                            Stream.concat(previous.recursiveOrigins().stream(), origins.stream()).distinct().toList(), previous.containers(),
                            previous.recursiveEvidence());
            added.add(binding);
            var original = ClassFiles.findMethod(classes.get(contract.original().owner()), contract.original().name(), contract.original().descriptor());
            migrations.add(previous == null ? contract : RepresentationRuleReader.synthetic(binding, original));
        }
        return new Result(new ReferenceRewritePlan(calls, returns, locals, List.copyOf(bridges)), List.copyOf(added), List.copyOf(migrations));
    }

    private static Actions actions(Result result) {
        return new Actions(result.plan(), result.migrations());
    }

    private static boolean dominates(Complete<?> first, Complete<?> second) {
        var methods = union(first.choices().keySet(), second.choices().keySet());
        var changedContracts = union(first.synthesis().keySet(), second.synthesis().keySet());
        changedContracts.removeIf(method -> Objects.equals(contract(first.synthesis().get(method)), contract(second.synthesis().get(method))));
        var derivedSites = new HashSet<InstructionLocation>();
        var differences = new LinkedHashSet<InstructionLocation>();
        var adaptedMethods = new HashSet<MethodKey>();
        for (var method : methods) {
            var a = first.choices().get(method);
            var b = second.choices().get(method);
            if (!adaptations(a).equals(adaptations(b))) adaptedMethods.add(method);
            for (int site : union(calls(a).keySet(), calls(b).keySet())) {
                Choice left = calls(a).get(site);
                Choice right = calls(b).get(site);
                if (action(left).equals(action(right))) continue;
                var location = new InstructionLocation(method, site);
                if (left != null && right != null && left.rank() >= 0 && right.rank() >= 0) {
                    if (left.rank() > right.rank()) return false;
                    if (left.rank() < right.rank()) {
                        derivedSites.add(location);
                        continue;
                    }
                }
                differences.add(location);
            }
        }
        if (derivedSites.isEmpty()) return false;
        // 只有随公共调用位置变化的要求可以参与偏好比较，独立调用者的要求不能被抵消。
        var derivedContracts = new HashSet<MethodKey>();
        int previous;
        do {
            previous = derivedSites.size() + derivedContracts.size();
            for (var method : changedContracts) {
                var supports = union(contractSupports(first, method, changedContracts), contractSupports(second, method, changedContracts));
                if (!supports.isEmpty() && derivedSites.containsAll(supports)) derivedContracts.add(method);
            }
            for (var site : differences) {
                if (derivedSites.contains(site)) continue;
                if (derivedContracts.contains(site.method())
                        || derived(first, site, derivedSites, derivedContracts) && derived(second, site, derivedSites, derivedContracts)) {
                    derivedSites.add(site);
                }
            }
        } while (previous != derivedSites.size() + derivedContracts.size());
        return derivedSites.containsAll(differences) && derivedContracts.containsAll(changedContracts)
                && derivedContracts.containsAll(adaptedMethods);
    }

    private static Migration contract(Synthesis synthesis) { return synthesis == null ? null : synthesis.contract(); }

    private static Map<Integer, Choice> calls(Selection selection) {
        return selection == null ? Map.of() : selection.state().calls();
    }

    private static Map<Use, MethodKey> adaptations(Selection selection) {
        var result = new HashMap<Use, MethodKey>();
        if (selection != null) selection.state().adaptations().forEach((use, adapter) -> result.put(use, adapter.helper()));
        return result;
    }

    private static Set<InstructionLocation> contractSupports(Complete<?> candidate, MethodKey target, Set<MethodKey> changedContracts) {
        Synthesis inferred = candidate.synthesis().get(target);
        if (inferred == null) return Set.of();
        var supports = new LinkedHashSet<InstructionLocation>();
        candidate.choices().forEach((method, selection) -> {
            if (changedContracts.contains(method)) return;
            calls(selection).forEach((site, call) -> {
                if (selection.solver().supportsAt(selection.state(), inferred, site)) supports.add(new InstructionLocation(method, site));
            });
        });
        if (supports.isEmpty()) supports.add(inferred.trigger());
        return supports;
    }

    private static boolean derived(Complete<?> candidate, InstructionLocation site, Set<InstructionLocation> sites,
            Set<MethodKey> contracts) {
        var selection = candidate.choices().get(site.method());
        var choice = calls(selection).get(site.instruction());
        if (choice == null || choice.kind() == Kind.ORIGINAL) return true;
        var solver = selection.solver();
        var state = selection.state();
        var inputs = solver.inputSupport(state, site.instruction());
        var consumers = solver.producerSupport.get(state).getOrDefault(site.instruction(), Set.of());
        boolean derivedInputs = !inputs.isEmpty() && inputs.stream().allMatch(index -> index >= 0
                && sites.contains(new InstructionLocation(site.method(), index)));
        boolean derivedConsumers = !consumers.isEmpty() && consumers.stream()
                .allMatch(index -> sites.contains(new InstructionLocation(site.method(), index)));
        return switch (choice.kind()) {
            case DECLARED -> candidate.synthesis().entrySet().stream()
                    .anyMatch(entry -> entry.getValue().contract().implementation().equals(choice.target())
                            && contracts.contains(entry.getKey()))
                    || derivedConsumers || derivedInputs;
            case MEMBER -> derivedInputs;
            case SOURCE -> derivedConsumers;
            case ALGORITHM -> choice.rank() == -2 ? derivedConsumers : derivedInputs;
            case ORIGINAL -> true;
        };
    }

    private static Diagnostic ambiguity(Complete<?> first, Complete<?> second) {
        if (!first.result().migrations().equals(second.result().migrations())) {
            return new Diagnostic("AMBIGUOUS_RECURSIVE_REFERENCE_MIGRATION", null, -1, -1,
                    first.result().migrations() + " versus " + second.result().migrations());
        }
        for (var entry : first.choices().entrySet()) {
            var other = second.choices().get(entry.getKey());
            if (other == null) continue;
            var a = operations(entry.getValue().state());
            var b = operations(other.state());
            int index = Stream.concat(a.keySet().stream(), b.keySet().stream()).distinct()
                    .filter(use -> !Objects.equals(a.get(use), b.get(use))).mapToInt(Use::site).min().orElse(-1);
            if (index >= 0) return new Diagnostic("AMBIGUOUS_REFERENCE_MIGRATION", entry.getKey(), index, -1,
                    "Compatible actions differ: " + a + " versus " + b);
        }
        return new Diagnostic("AMBIGUOUS_REFERENCE_MIGRATION", null, -1, -1, "Compatible bytecode actions differ");
    }

    private static String signature(MethodKey method) { return method.name() + method.descriptor(); }

    private static MethodKey symbol(MethodInsnNode call) { return new MethodKey(call.owner, call.name, call.desc); }

    private static MethodKey select(InputSymbols symbols, ClassHierarchy hierarchy, MethodKey caller, MethodInsnNode call) {
        return symbols.select(caller, symbol(call), call.getOpcode(), call.itf, hierarchy);
    }

    private enum Kind { DECLARED, ORIGINAL, MEMBER, SOURCE, ALGORITHM }

    private record Choice(Kind kind, MethodKey target, int opcode, boolean itf, List<Integer> operands, Set<MethodKey> roots, int rank) {
        Choice {
            operands = List.copyOf(operands);
            roots = Set.copyOf(roots);
        }
    }

    private record Fact(Type type, Set<MethodKey> roots) { }
    private record Use(int site, int input) { }
    private record Adaptation(MethodKey helper, Set<MethodKey> roots) { }

    private record State(Map<Integer, Choice> calls, Map<Use, Adaptation> adaptations) {
        State with(int site, Choice choice) {
            var updated = new LinkedHashMap<>(calls);
            updated.put(site, choice);
            return new State(Map.copyOf(updated), adaptations);
        }

        State with(Use use, Adaptation adaptation) {
            var updated = new LinkedHashMap<>(adaptations);
            updated.put(use, adaptation);
            return new State(calls, Map.copyOf(updated));
        }
    }

    private record Demand(Use use, MethodKey operation, Type original, Type expected, OriginValue value, Set<MethodKey> roots,
            TypeRule.Binding role, int parameter, boolean opaque, boolean requiresNewArgument) { }

    private record Pass(List<State> alternatives, List<Diagnostic> failures) { }

    private static final class MethodSolver {
        private final MethodKey key;
        private final MethodFlow flow;
        private final ClassHierarchy hierarchy;
        private final InputSymbols symbols;
        private final Map<MethodKey, List<Rule>> rules;
        private final Map<Integer, Migration> fixed;
        private final Map<AbstractInsnNode, Fact> entry = new HashMap<>();
        private final Map<AbstractInsnNode, Integer> parameters = new HashMap<>();
        private final Map<Integer, MethodKey> selected = new HashMap<>();
        private final Map<MethodKey, Synthesis> synthesis;
        private final Set<MethodKey> expandable;
        private final Map<String, ClassNode> classes;
        private final Map<MethodKey, Migration> targets;
        private final Map<MethodKey, Migration> prior;
        private final Set<MethodKey> declared;
        private final List<ContainerDemand> containerDemands;
        private final Set<MethodKey> bodyRoots;
        private final List<Synthesis> proposals = new ArrayList<>();
        private final Map<State, Map<Integer, Set<Integer>>> producerSupport = new HashMap<>();
        private final Type returned;
        private final Type originalReturn;
        private final Set<MethodKey> returnRoots;

        MethodSolver(MethodKey key, MethodNode method, Migration body, Map<Integer, Migration> fixed,
                InputSymbols symbols, ClassHierarchy hierarchy, Map<MethodKey, List<Rule>> rules,
                Map<MethodKey, Synthesis> synthesis, Set<MethodKey> expandable, Map<String, ClassNode> classes,
                Map<MethodKey, Migration> targets, Map<MethodKey, Migration> prior, Set<MethodKey> declared,
                List<ContainerDemand> containerDemands) {
            this.key = key;
            this.flow = new MethodFlow(key.owner(), method);
            this.hierarchy = hierarchy;
            this.symbols = symbols;
            this.rules = rules;
            this.fixed = fixed;
            this.synthesis = synthesis;
            this.expandable = expandable;
            this.classes = classes;
            this.targets = targets;
            this.prior = prior;
            this.declared = declared;
            this.containerDemands = List.copyOf(containerDemands);
            this.bodyRoots = body == null ? Set.of() : contractRoots(body.original());
            this.originalReturn = Type.getReturnType(method.desc);
            this.returned = body == null ? originalReturn : Type.getReturnType(body.implementation().descriptor());
            this.returnRoots = body != null && RepresentationMigration.objectChange(originalReturn, returned)
                    ? bodyRoots : Set.of();
            Type[] original = Type.getArgumentTypes(method.desc);
            Type[] effective = body == null ? original : Type.getArgumentTypes(body.implementation().descriptor());
            int slot = (method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
            if (slot == 1) entry.put(flow.parameter(0), new Fact(Type.getObjectType(key.owner()), Set.of()));
            for (int i = 0; i < original.length; i++) {
                boolean change = RepresentationMigration.objectChange(original[i], effective[i]);
                entry.put(flow.parameter(slot), new Fact(change ? effective[i] : original[i], change ? bodyRoots : Set.of()));
                parameters.put(flow.parameter(slot), i);
                slot += original[i].getSize();
            }
        }

        List<State> solve(List<Diagnostic> diagnostics) {
            if (flow.failure() != null) {
                diagnostics.add(problem("INVALID_REFERENCE_FLOW", -1, -1, flow.failure().getMessage()));
                return List.of();
            }
            var initial = new LinkedHashMap<Integer, Choice>();
            fixed.forEach((site, migration) -> {
                var call = (MethodInsnNode) flow.instruction(site);
                var replacement = migration.implementation();
                boolean itf = (hierarchy.get(replacement.owner()).access & Opcodes.ACC_INTERFACE) != 0;
                initial.put(site, new Choice(Kind.DECLARED, replacement, call.getOpcode(), itf,
                        order(inputTypes(call).size()), contractRoots(migration.original()), -1));
            });
            var queue = new ArrayDeque<State>();
            var seen = new HashSet<State>();
            var solutions = new ArrayList<State>();
            var failures = new LinkedHashSet<Diagnostic>();
            queue.push(new State(Map.copyOf(initial), Map.of()));
            while (!queue.isEmpty()) {
                var state = queue.pop();
                if (!seen.add(state)) continue;
                Pass pass = check(state);
                if (!pass.alternatives().isEmpty()) {
                    pass.alternatives().reversed().forEach(queue::push);
                } else if (pass.failures().isEmpty()) {
                    solutions.add(state);
                } else {
                    failures.addAll(pass.failures());
                }
            }
            if (solutions.isEmpty()) diagnostics.addAll(failures);
            return solutions;
        }

        private Pass check(State state) {
            List<Demand> demands = new ArrayList<>();
            List<Diagnostic> failures = new ArrayList<>();
            for (int i = 0; i < flow.instructionCount(); i++) {
                AbstractInsnNode instruction = flow.instruction(i);
                if (!flow.reachable(i)) continue;
                if (instruction instanceof MethodInsnNode call) {
                    Pass branch = inspectCall(state, i, call, demands, failures);
                    if (branch != null) return branch;
                    for (ContainerDemand container : containerDemands) {
                        if (container.instruction() != i) continue;
                        int parameter = container.parameter();
                        demands.add(new Demand(new Use(i, parameter + (instance(call) ? 1 : 0)),
                                selected(i, call), OBJECT, container.expected(),
                                flow.argument(i, call, parameter), container.roots(),
                                TypeRule.Binding.ARGUMENT, parameter, false, true));
                    }
                } else if (instruction.getOpcode() == Opcodes.ARETURN) {
                    var value = flow.top(i);
                    Set<MethodKey> roots = union(returnRoots, roots(state, value));
                    if (!roots.isEmpty()) demands.add(new Demand(new Use(i, 0), key, originalReturn, returned, value, roots,
                            TypeRule.Binding.RETURN, -1, returnRoots.isEmpty() && returned.equals(OBJECT), false));
                } else if (instruction instanceof InvokeDynamicInsnNode dynamic) {
                    int count = Type.getArgumentTypes(dynamic.desc).length;
                    for (int n = flow.stackSize(i) - count; n < flow.stackSize(i); n++) {
                        if (!roots(state, flow.stack(i, n)).isEmpty()) {
                            failures.add(problem("UNSUPPORTED_REFERENCE_CONSUMER", i, -1, "invokedynamic captures a migrated reference"));
                            break;
                        }
                    }
                } else if (instruction instanceof TypeInsnNode cast && cast.getOpcode() == Opcodes.CHECKCAST) {
                    var value = flow.top(i);
                    if (!roots(state, value).isEmpty() && !accepts(state, value, Type.getObjectType(cast.desc), false)) {
                        failures.add(problem("UNSUPPORTED_REFERENCE_CONSUMER", i, -1, "Cannot preserve CHECKCAST " + cast.desc));
                    }
                } else if (pinning(instruction.getOpcode())) {
                    if (flow.inputs(instruction).stream().anyMatch(input -> !roots(state, new OriginValue(1, input.origins())).isEmpty())) {
                        failures.add(problem("UNSUPPORTED_REFERENCE_CONSUMER", i, -1,
                                "Operation observes the original reference, opcode=" + instruction.getOpcode()));
                    }
                }
            }
            Set<Use> used = new HashSet<>();
            Map<Integer, Set<Integer>> usedProducers = new HashMap<>();
            int failedStart = failures.size();
            var unmet = new ArrayList<Demand>();
            for (Demand demand : demands) {
                Adaptation adaptation = state.adaptations().get(demand.use());
                if (adaptation != null) {
                    MethodKey helper = adaptation.helper();
                    boolean matches = applicable(demand.roots(), demand.operation(), TypeRule.Kind.ADAPT).stream()
                            .anyMatch(rule -> Objects.equals(rule.helper(), helper) && matchAdaptation(rule, demand));
                    if (matches && accepts(state, demand.value(), Type.getArgumentTypes(helper.descriptor())[0], false)
                            && assignable(demand.expected(), Type.getReturnType(helper.descriptor())) && !demand.opaque()) {
                        used.add(demand.use());
                        continue;
                    }
                    failures.add(demandFailure(demand, state, "ADAPT is not valid for this input or consumer"));
                    continue;
                }
                if (accepts(state, demand.value(), demand.expected(), demand.opaque())
                        && (!demand.requiresNewArgument() || !roots(state, demand.value()).isEmpty())) {
                    if (RepresentationMigration.objectChange(demand.original(), demand.expected())) {
                        for (var origin : demand.value().origins()) {
                            var choice = state.calls().get(flow.indexOf(origin));
                            if (choice != null && (choice.kind() == Kind.SOURCE || choice.kind() == Kind.DECLARED
                                    || choice.kind() == Kind.ALGORITHM && choice.rank() == -2)) {
                                usedProducers.computeIfAbsent(flow.indexOf(origin), unused -> new LinkedHashSet<>()).add(demand.use().site());
                            }
                        }
                    }
                    continue;
                }
                List<State> alternatives = alternatives(state, demand);
                if (!alternatives.isEmpty()) return new Pass(alternatives, List.of());
                unmet.add(demand);
                failures.add(demandFailure(demand, state, "No compatible producer or use conversion"));
            }
            if (failedStart == 0 && !unmet.isEmpty()) propose(state, unmet);
            state.calls().forEach((site, choice) -> {
                if ((choice.kind() == Kind.SOURCE || choice.kind() == Kind.ALGORITHM && choice.rank() == -2)
                        && !usedProducers.containsKey(site)) {
                    failures.add(problem("INACTIVE_REFERENCE_PRODUCER", site, -1, "No active consumer requires " + choice.target()));
                }
            });
            state.adaptations().forEach((use, adaptation) -> {
                if (!used.contains(use)) failures.add(problem("INACTIVE_REFERENCE_ADAPTATION", use.site(), use.input(), adaptation.helper().toString()));
            });
            if (failures.isEmpty()) producerSupport.put(state, usedProducers);
            return new Pass(List.of(), failures);
        }

        private Set<MethodKey> contractRoots(MethodKey method) {
            var inferred = synthesis.get(method);
            return inferred == null ? Set.of(method) : inferred.roots();
        }

        private boolean supports(State state, Synthesis inferred) {
            return supportsAt(state, inferred, inferred.trigger().instruction());
        }

        private boolean supportsAt(State state, Synthesis inferred, int site) {
            Choice choice = state.calls().get(site);
            if (choice == null || choice.kind() != Kind.DECLARED || !choice.target().equals(inferred.contract().implementation())
                    || !flow.reachable(site) || bodyRoots.stream().noneMatch(inferred.roots()::contains)) return false;
            if (producerSupport.get(state).containsKey(site)) return true;
            var call = (MethodInsnNode) flow.instruction(site);
            Type[] before = Type.getArgumentTypes(call.desc);
            Type[] after = Type.getArgumentTypes(choice.target().descriptor());
            for (int i = 0; i < before.length; i++) {
                if (RepresentationMigration.objectChange(before[i], after[i])
                        && roots(state, flow.argument(site, call, i)).stream().anyMatch(inferred.roots()::contains)) return true;
            }
            return false;
        }

        private Set<Integer> inputSupport(State state, int index) {
            var call = (MethodInsnNode) flow.instruction(index);
            if (!flow.reachable(index)) return Set.of();
            var origins = new LinkedHashSet<AbstractInsnNode>();
            if (instance(call)) origins.addAll(flow.receiver(index, call).origins());
            for (int i = 0; i < Type.getArgumentTypes(call.desc).length; i++) {
                origins.addAll(flow.argument(index, call, i).origins());
            }
            return origins.stream().filter(origin -> !fact(state, origin).roots().isEmpty()).map(flow::indexOf)
                    .collect(java.util.stream.Collectors.toSet());
        }

        private void propose(State state, List<Demand> unmet) {
            var allowed = bodyRoots.stream().filter(expandable::contains).collect(java.util.stream.Collectors.toSet());
            if (allowed.isEmpty()) return;
            Map<Integer, Set<Type>> requiredReturns = new LinkedHashMap<>();
            for (Demand demand : unmet) {
                if (demand.opaque()) continue;
                var actualTypes = types(state, demand.value()).stream().filter(type -> type != null && !NULL.equals(type))
                        .distinct().toList();
                var parent = synthesis.get(key);
                if (parent != null && demand.role() == TypeRule.Binding.RETURN && actualTypes.size() == 1
                        && RepresentationMigration.objectChange(demand.expected(), actualTypes.getFirst())) {
                    Type[] args = Type.getArgumentTypes(parent.contract().implementation().descriptor());
                    offer(parent.contract().original(), args, actualTypes.getFirst(), parent.roots(), parent.trigger());
                }
                if (!RepresentationMigration.objectChange(demand.original(), demand.expected())) {
                    if (demand.role() != TypeRule.Binding.ARGUMENT
                            || actualTypes.size() != 1
                            || !RepresentationMigration.objectChange(demand.expected(), actualTypes.getFirst())) continue;
                }
                for (AbstractInsnNode origin : demand.value().origins()) {
                    if (origin instanceof MethodInsnNode call) {
                        int site = flow.indexOf(origin);
                        var choice = state.calls().get(site);
                        if (choice == null || choice.kind() == Kind.DECLARED && synthesis.containsKey(selected(site, call))) {
                            requiredReturns.computeIfAbsent(site, unused -> new LinkedHashSet<>()).add(demand.expected());
                        }
                    }
                    var parameter = parameters.get(origin);
                    if (parameter != null && parent != null) {
                        var args = Type.getArgumentTypes(parent.contract().implementation().descriptor());
                        args[parameter] = demand.expected();
                        offer(parent.contract().original(), args, returned, parent.roots(), parent.trigger());
                    }
                }
            }
            var calls = new LinkedHashSet<>(requiredReturns.keySet());
            for (Demand demand : unmet) {
                if (demand.role() == TypeRule.Binding.ARGUMENT
                        && flow.instruction(demand.use().site()) instanceof MethodInsnNode) calls.add(demand.use().site());
            }
            for (int site : calls) {
                var call = (MethodInsnNode) flow.instruction(site);
                var target = selected(site, call);
                var chosen = state.calls().get(site);
                var previous = synthesis.get(target);
                if (chosen != null && (chosen.kind() != Kind.DECLARED || previous == null)) continue;
                if (targets.containsKey(target) && previous == null) continue;
                var baseline = prior.get(target);
                String descriptor = previous != null ? previous.contract().implementation().descriptor()
                        : baseline != null ? baseline.implementation().descriptor() : target.descriptor();
                Type[] args = Type.getArgumentTypes(descriptor);
                for (int index = 0; index < args.length; index++) {
                    var value = flow.argument(site, call, index);
                    if (roots(state, value).isEmpty()) continue;
                    var actual = types(state, value).stream().filter(type -> !NULL.equals(type)).toList();
                    if (actual.size() == 1 && actual.getFirst() != null
                            && RepresentationMigration.objectChange(args[index], actual.getFirst())) args[index] = actual.getFirst();
                }
                for (Type result : requiredReturns.getOrDefault(site, Set.of(Type.getReturnType(descriptor)))) {
                    offer(target, args, result, previous == null ? allowed : union(allowed, previous.roots()),
                            previous == null ? new InstructionLocation(key, site) : previous.trigger());
                }
            }
        }

        private void offer(MethodKey method, Type[] args, Type result, Set<MethodKey> roots, InstructionLocation trigger) {
            if (method.name().startsWith("<") || !classes.containsKey(method.owner())) return;
            if (declared.contains(method) && !synthesis.containsKey(method)) return;
            var owner = classes.get(method.owner());
            var original = ClassFiles.findMethod(owner, method.name(), method.descriptor());
            if (original == null || (owner.access & Opcodes.ACC_INTERFACE) != 0
                    || (original.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                    || (original.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL)) == 0
                    && (owner.access & Opcodes.ACC_FINAL) == 0
                    || (original.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0
                    && hierarchy.hasInheritedMethod(owner, method.name(), method.descriptor())) return;
            String descriptor = Type.getMethodDescriptor(result, args);
            var baseline = prior.get(method);
            String baseDescriptor = baseline == null ? method.descriptor() : baseline.implementation().descriptor();
            if (!RepresentationMigration.objectChange(method.descriptor(), descriptor) || !compatibleDescriptor(baseDescriptor, descriptor)
                    || ClassFiles.findMethod(owner, method.name(), descriptor) != null
                    || targets.values().stream().anyMatch(value -> !value.original().equals(method)
                            && value.implementation().equals(new MethodKey(method.owner(), method.name(), descriptor)))) return;
            var replacement = new MethodKey(method.owner(), method.name(), descriptor);
            proposals.add(new Synthesis(new Migration(method, replacement, original.access, baseline == null ? List.of() : baseline.representations()),
                    Set.copyOf(roots), trigger));
        }

        private boolean returnEvidence(State state, Set<MethodKey> dependencies) {
            boolean grounded = false;
            for (int index = 0; index < flow.instructionCount(); index++) {
                if (!flow.reachable(index) || flow.instruction(index).getOpcode() != Opcodes.ARETURN) continue;
                for (var origin : flow.top(index).origins()) {
                    if (origin instanceof MethodInsnNode call) {
                        int site = flow.indexOf(origin);
                        var chosen = state.calls().get(site);
                        MethodKey selected = chosen != null && chosen.kind() == Kind.DECLARED ? selected(site, call) : null;
                        if (selected != null && synthesis.containsKey(selected)) {
                            dependencies.add(selected);
                            continue;
                        }
                    }
                    grounded = true;
                }
            }
            return grounded;
        }

        private Pass inspectCall(State state, int index, MethodInsnNode call, List<Demand> demands, List<Diagnostic> failures) {
            List<Type> original = inputTypes(call);
            List<OriginValue> inputs = new ArrayList<>();
            boolean instance = instance(call);
            if (instance) inputs.add(flow.receiver(index, call));
            for (int i = 0; i < Type.getArgumentTypes(call.desc).length; i++) inputs.add(flow.argument(index, call, i));
            Set<MethodKey> inputRoots = inputs.stream().flatMap(value -> roots(state, value).stream())
                    .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
            Set<MethodKey> receiverRoots = instance ? roots(state, inputs.getFirst()) : Set.of();
            Choice current = state.calls().get(index);
            if (current == null && inputRoots.isEmpty()) return null;
            MethodKey originalTarget = selected(index, call);
            Set<MethodKey> active = current == null ? inputRoots : union(inputRoots, current.roots());
            if (algorithmInvocation(call) && current != null && current.kind() == Kind.SOURCE) {
                if (!applicable(inputRoots, originalTarget, TypeRule.Kind.ALGORITHM).isEmpty()) {
                    failures.add(problem("REFERENCE_RULE_CONFLICT", index, -1, "SOURCE and ALGORITHM both replace " + originalTarget));
                }
            } else if (algorithmInvocation(call) && current != null && current.kind() == Kind.DECLARED) {
                if (!applicable(active, originalTarget, TypeRule.Kind.ALGORITHM).isEmpty()) {
                    failures.add(problem("REFERENCE_RULE_CONFLICT", index, -1, "ALGORITHM overlaps migrated definition " + originalTarget));
                }
            } else if (algorithmInvocation(call) && current == null) {
                List<Choice> algorithms = algorithmChoices(inputRoots, originalTarget, original.size(), -1);
                if (!algorithms.isEmpty()) return new Pass(algorithms.stream().map(choice -> state.with(index, choice)).toList(), List.of());
                if (!receiverRoots.isEmpty()) {
                    var candidates = memberChoices(state, call, inputs.getFirst(), receiverRoots);
                    if (!candidates.isEmpty()) return new Pass(candidates.stream().map(choice -> state.with(index, choice)).toList(), List.of());
                    if (applicable(receiverRoots, originalTarget, TypeRule.Kind.ADAPT).stream()
                            .noneMatch(rule -> rule.binding() == TypeRule.Binding.RECEIVER)) {
                        failures.add(problem("NO_REFERENCE_MEMBER", index, -1,
                                symbol(call) + " has no accessible member on " + types(state, inputs.getFirst()) + "; roots=" + receiverRoots));
                    }
                }
            }
            if (current != null && (current.kind() == Kind.MEMBER || current.kind() == Kind.ORIGINAL)) {
                var algorithms = algorithmChoices(inputRoots, originalTarget, original.size(), -1);
                if (!algorithms.isEmpty()) return new Pass(algorithms.stream().map(choice -> state.with(index, choice)).toList(), List.of());
            }
            var target = current == null ? symbol(call) : current.target();
            if (instance && !receiverRoots.isEmpty() && (current == null || current.kind() == Kind.ORIGINAL || current.kind() == Kind.MEMBER)
                    && (!ordinary(call) || identityMethod(call))) {
                failures.add(problem("UNSUPPORTED_REFERENCE_CONSUMER", index, -1, "Receiver identity or invocation form must be preserved: " + symbol(call)));
            }
            List<Type> expected = current == null ? original : inputTypes(target, current.opcode());
            List<Integer> operands = current == null ? order(original.size()) : current.operands();
            if (expected.size() != operands.size()) {
                failures.add(problem("INVALID_REFERENCE_INVOCATION", index, -1, target.toString()));
                return null;
            }
            for (int i = 0; i < operands.size(); i++) {
                int input = operands.get(i);
                boolean receiver = instance && input == 0;
                Type before = original.get(input);
                Type after = expected.get(i);
                if (fixed.containsKey(index) && encoded(before, after)) continue;
                if (!before.equals(after) && !reference(before, after) && !numeric(before, after)) {
                    failures.add(problem("MIXED_REFERENCE_INVOCATION_UNSUPPORTED", index, input, before + " -> " + after));
                    continue;
                }
                if (after.getSort() != Type.OBJECT && after.getSort() != Type.ARRAY) continue;
                Set<MethodKey> valueRoots = roots(state, inputs.get(input));
                if (valueRoots.isEmpty() && before.equals(after)) continue;
                Set<MethodKey> wanted = before.equals(after) ? valueRoots : union(active, valueRoots);
                boolean opaque = !receiver && before.equals(OBJECT) && after.equals(OBJECT)
                        && (current == null || current.kind() == Kind.ORIGINAL || current.kind() == Kind.MEMBER)
                        && !containerWrite(call);
                boolean needsEvidence = !receiver && current != null && current.kind() == Kind.MEMBER
                        && RepresentationMigration.objectChange(before, after) && assignable(after, before);
                demands.add(new Demand(new Use(index, input), originalTarget, before, after, inputs.get(input), wanted,
                        receiver ? TypeRule.Binding.RECEIVER : TypeRule.Binding.ARGUMENT, input - (instance ? 1 : 0), opaque, needsEvidence));
            }
            return null;
        }

        private static boolean containerWrite(MethodInsnNode call) {
            var summary = love.crysh.mixinta.analysis.container.JdkContainerSummaries.resolve(call);
            return summary != null && summary.writesElement();
        }

        private List<State> alternatives(State state, Demand demand) {
            if (demand.opaque() || demand.roots().isEmpty()) return List.of();
            List<State> choices = new ArrayList<>();
            for (Rule rule : applicable(demand.roots(), demand.operation(), TypeRule.Kind.ADAPT)) {
                if (matchAdaptation(rule, demand)
                        && accepts(state, demand.value(), Type.getArgumentTypes(rule.helper().descriptor())[0], false)
                        && assignable(demand.expected(), Type.getReturnType(rule.helper().descriptor()))) {
                    choices.add(state.with(demand.use(), new Adaptation(rule.helper(), demand.roots())));
                }
            }
            if (!RepresentationMigration.objectChange(demand.original(), demand.expected())) return choices;
            for (AbstractInsnNode origin : demand.value().origins().stream().sorted(Comparator.comparingInt(flow::indexOf)).toList()) {
                if (!(origin instanceof MethodInsnNode producer) || producer.name.startsWith("<")) continue;
                int site = flow.indexOf(producer);
                Choice existing = state.calls().get(site);
                if (existing != null && existing.kind() == Kind.DECLARED) continue;
                MethodKey operation = selected(site, producer);
                if (declared.contains(operation) || prior.containsKey(operation)) continue;
                if (algorithmInvocation(producer)) {
                    var algorithms = algorithmChoices(demand.roots(), operation, inputTypes(producer).size(), -2);
                    if (!algorithms.isEmpty()) {
                        for (Choice option : algorithms) {
                            if (assignable(demand.expected(), Type.getReturnType(option.target().descriptor())) && !option.equals(existing)) {
                                choices.add(state.with(site, option));
                            }
                        }
                        continue;
                    }
                }
                for (Rule rule : applicable(demand.roots(), operation, TypeRule.Kind.SOURCE)) {
                    if (!assignable(demand.expected(), Type.getReturnType(rule.helper().descriptor()))) continue;
                    int operand = rule.binding() == TypeRule.Binding.RECEIVER ? 0 : rule.parameter() + (instance(producer) ? 1 : 0);
                    if (rule.binding() == TypeRule.Binding.RECEIVER && !instance(producer)) continue;
                    var option = new Choice(Kind.SOURCE, rule.helper(), Opcodes.INVOKESTATIC, interfaceOwner(rule.helper().owner()),
                            List.of(operand), demand.roots(), -1);
                    if (!option.equals(existing)) choices.add(state.with(site, option));
                }
            }
            return choices.stream().distinct().toList();
        }

        private List<Choice> algorithmChoices(Set<MethodKey> roots, MethodKey operation, int size, int rank) {
            return applicable(roots, operation, TypeRule.Kind.ALGORITHM).stream().map(rule ->
                    new Choice(Kind.ALGORITHM, rule.helper(), Opcodes.INVOKESTATIC, interfaceOwner(rule.helper().owner()),
                            order(size), roots, rank)).distinct().toList();
        }

        private List<Choice> memberChoices(State state, MethodInsnNode call, OriginValue receiver, Set<MethodKey> roots) {
            List<Type> types = types(state, receiver);
            var owners = new LinkedHashSet<String>();
            List<Type> actual = types.stream().filter(type -> type != null && !type.equals(NULL)).toList();
            if (actual.isEmpty() || actual.stream().anyMatch(type -> type.getSort() != Type.OBJECT)) return List.of();
            collectOwners(actual.getFirst().getInternalName(), owners);
            var candidates = new ArrayList<Choice>();
            List<Integer> operands = order(inputTypes(call).size());
            MethodKey original = symbol(call);
            if (actual.stream().allMatch(type -> assignable(Type.getObjectType(call.owner), type))
                    && links(original, call.getOpcode(), call.itf, actual, false)) {
                candidates.add(new Choice(Kind.ORIGINAL, original, call.getOpcode(), call.itf, operands, roots, 0));
            }
            var visited = new HashSet<MethodKey>();
            for (String owner : owners) {
                if (!actual.stream().allMatch(type -> assignable(Type.getObjectType(owner), type))) continue;
                var descriptors = new LinkedHashSet<String>();
                var visible = new LinkedHashSet<String>();
                collectOwners(owner, visible);
                for (String parent : visible) for (var method : hierarchy.get(parent).methods) {
                    if (method.name.equals(call.name) && (method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0
                            && compatibleDescriptor(call.desc, method.desc)) descriptors.add(method.desc);
                }
                for (String descriptor : descriptors) {
                    var target = new MethodKey(owner, call.name, descriptor);
                    boolean itf = interfaceOwner(owner);
                    int opcode = itf ? Opcodes.INVOKEINTERFACE : Opcodes.INVOKEVIRTUAL;
                    if (!links(target, opcode, itf, actual, true)) continue;
                    MethodKey selectedTarget = hierarchy.selectInvocation(key, target, opcode);
                    if (!visited.add(selectedTarget) || target.equals(original)) continue;
                    if (!candidates.isEmpty() && candidates.getFirst().kind() == Kind.ORIGINAL
                            && selectedTarget.equals(hierarchy.selectInvocation(key, original, call.getOpcode()))) continue;
                    candidates.add(new Choice(Kind.MEMBER, target, opcode, itf, operands, roots, descriptor.equals(call.desc) ? 1 : 2));
                }
            }
            return candidates;
        }

        private boolean links(MethodKey symbol, int opcode, boolean itf, List<Type> receiver, boolean ordinary) {
            var declaration = hierarchy.selectInvocation(key, symbol, opcode);
            if (declaration == null) return false;
            var access = ClassFiles.findMethod(hierarchy.get(declaration.owner()), declaration.name(), declaration.descriptor()).access;
            if (ordinary && (access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC)) != 0) return false;
            if ((access & Opcodes.ACC_PROTECTED) != 0 && !samePackage(key.owner(), declaration.owner())
                    && receiver.stream().anyMatch(type -> !assignable(Type.getObjectType(key.owner()), type))) return false;
            return MethodLinkage.invocationError(key, new MethodReferences.Reference(-1, "call", symbol, opcode, itf),
                    declaration, hierarchy) == null;
        }

        private void collectOwners(String name, Set<String> owners) {
            if (!owners.add(name)) return;
            var node = hierarchy.get(name);
            if (node.superName != null) collectOwners(node.superName, owners);
            for (String itf : node.interfaces) collectOwners(itf, owners);
        }

        private static boolean compatibleDescriptor(String before, String after) {
            Type[] a = Type.getArgumentTypes(before);
            Type[] b = Type.getArgumentTypes(after);
            if (a.length != b.length || !compatible(Type.getReturnType(before), Type.getReturnType(after))) return false;
            for (int i = 0; i < a.length; i++) if (!compatible(a[i], b[i])) return false;
            return true;
        }

        private List<Rule> applicable(Set<MethodKey> roots, MethodKey operation, TypeRule.Kind kind) {
            return roots.stream().sorted(Comparator.comparing(MethodKey::toString)).flatMap(root -> rules.getOrDefault(root, List.of()).stream())
                    .filter(rule -> kind == rule.kind() && rule.operation().equals(operation)
                            && (rule.caller() == null || rule.caller().equals(key))).toList();
        }

        private static boolean matchAdaptation(Rule rule, Demand demand) {
            return rule.binding() == demand.role() && (rule.binding() != TypeRule.Binding.ARGUMENT || rule.parameter() == demand.parameter());
        }

        private MethodKey selected(int site, MethodInsnNode call) {
            return selected.computeIfAbsent(site, location -> {
                MethodKey result = select(symbols, hierarchy, key, call);
                return result == null ? symbol(call) : result;
            });
        }

        private boolean interfaceOwner(String owner) { return (hierarchy.get(owner).access & Opcodes.ACC_INTERFACE) != 0; }

        private Fact fact(State state, AbstractInsnNode origin) {
            Fact parameter = entry.get(origin);
            if (parameter != null) return parameter;
            if (origin instanceof MethodInsnNode call) {
                Type before = Type.getReturnType(call.desc);
                Choice choice = state.calls().get(flow.indexOf(origin));
                Type after = choice == null ? before : Type.getReturnType(choice.target().descriptor());
                return new Fact(after, RepresentationMigration.objectChange(before, after) ? choice.roots() : Set.of());
            }
            Type type = switch (origin) {
                case FieldInsnNode field -> Type.getType(field.desc);
                case InvokeDynamicInsnNode dynamic -> Type.getReturnType(dynamic.desc);
                case TypeInsnNode node when node.getOpcode() == Opcodes.NEW -> Type.getObjectType(node.desc);
                case LdcInsnNode ldc when ldc.cst instanceof String -> Type.getObjectType("java/lang/String");
                case LdcInsnNode ldc when ldc.cst instanceof Type -> Type.getObjectType("java/lang/Class");
                default -> origin.getOpcode() == Opcodes.ACONST_NULL ? NULL : null;
            };
            return new Fact(type, Set.of());
        }

        private List<Type> types(State state, OriginValue value) {
            return value.origins().stream().map(origin -> fact(state, origin).type()).distinct()
                    .sorted(Comparator.nullsLast(Comparator.comparing(Type::getDescriptor))).toList();
        }

        private Set<MethodKey> roots(State state, OriginValue value) {
            return value.origins().stream().flatMap(origin -> fact(state, origin).roots().stream())
                    .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        }

        private boolean accepts(State state, OriginValue value, Type expected, boolean opaque) {
            if (opaque && !roots(state, value).isEmpty()) return false;
            var types = types(state, value);
            return !types.isEmpty() && types.stream().allMatch(type -> assignable(expected, type));
        }

        private boolean assignable(Type expected, Type actual) {
            return actual != null && (expected.equals(actual) || actual.equals(NULL) && referenceType(expected)
                    || referenceType(expected) && referenceType(actual)
                    && hierarchy.isAssignable(expected.getInternalName(), actual.getInternalName()));
        }

        private Type neededCast(State state, OriginValue value, Type expected) {
            if (!referenceType(expected) || expected.equals(OBJECT)) return null;
            var types = types(state, value).stream().filter(type -> type != null && !type.equals(NULL)).toList();
            if (types.size() < 2) return null;
            String common = types.getFirst().getInternalName();
            for (int i = 1; i < types.size(); i++) common = hierarchy.commonSuperType(common, types.get(i).getInternalName());
            return hierarchy.isAssignable(expected.getInternalName(), common) ? null : expected;
        }

        void plan(State state, RuleAccess access, List<ReferenceRewritePlan.Call> calls, List<ReferenceRewritePlan.Return> returns) {
            for (int index = 0; index < flow.instructionCount(); index++) {
                var instruction = flow.instruction(index);
                var location = new InstructionLocation(key, index);
                boolean deferred = fixed.containsKey(index) && fixed.get(index).representations().stream()
                        .anyMatch(position -> !position.objectReference() && !position.returnContainer());
                if (!flow.reachable(index)) {
                    if (fixed.containsKey(index) && instruction instanceof MethodInsnNode call) {
                        var choice = state.calls().get(index);
                        calls.add(new ReferenceRewritePlan.Call(location, symbol(call), choice.target(), choice.target(),
                                choice.opcode(), choice.itf(), inputTypes(call), choice.operands(), Map.of(), Map.of(), Map.of(), List.of(),
                                false, false));
                    }
                    continue;
                }
                if (instruction instanceof MethodInsnNode call) {
                    Choice choice = state.calls().get(index);
                    List<Integer> operands = choice == null ? order(inputTypes(call).size()) : choice.operands();
                    var target = choice == null ? symbol(call) : choice.target();
                    int opcode = choice == null ? call.getOpcode() : choice.opcode();
                    List<Type> expected = inputTypes(target, opcode);
                    var adapters = new LinkedHashMap<Integer, MethodKey>();
                    var casts = new LinkedHashMap<Integer, Type>();
                    var conversions = new LinkedHashMap<Integer, List<Integer>>();
                    List<Type> original = inputTypes(call);
                    for (int i = 0; i < operands.size(); i++) {
                        int input = operands.get(i);
                        if (!deferred && !original.get(input).equals(expected.get(i)) && numeric(original.get(input), expected.get(i))) {
                            var conversion = PrimitiveConversions.opcodes(original.get(input), expected.get(i));
                            if (!conversion.isEmpty()) conversions.put(input, conversion);
                        }
                        Adaptation adapter = state.adaptations().get(new Use(index, input));
                        var value = instance(call) && input == 0 ? flow.receiver(index, call)
                                : flow.argument(index, call, input - (instance(call) ? 1 : 0));
                        if (adapter != null) {
                            adapters.put(input, access.callable(adapter.helper()));
                        } else if (!encoded(original.get(input), expected.get(i)) && (choice != null || !roots(state, value).isEmpty())) {
                            Type cast = neededCast(state, value, expected.get(i));
                            if (cast != null && accepts(state, value, cast, false)) casts.put(input, cast);
                        }
                    }
                    if ((choice == null || choice.kind() == Kind.ORIGINAL) && adapters.isEmpty() && casts.isEmpty()) continue;
                    boolean helper = choice != null && (choice.kind() == Kind.SOURCE || choice.kind() == Kind.ALGORITHM);
                    if (helper) target = access.callable(target);
                    MethodKey declaration = helper || choice != null && choice.kind() == Kind.DECLARED ? target
                            : hierarchy.selectInvocation(key, target, opcode);
                    if (declaration == null) throw new IllegalArgumentException("Missing output invocation " + target);
                    Type oldResult = Type.getReturnType(call.desc);
                    Type newResult = Type.getReturnType(target.descriptor());
                    var returnConversion = !deferred && numeric(oldResult, newResult)
                            ? PrimitiveConversions.opcodes(newResult, oldResult) : List.<Integer>of();
                    calls.add(new ReferenceRewritePlan.Call(location, symbol(call), target, declaration, opcode, interfaceOwner(target.owner()),
                            original, operands, adapters, casts, conversions, returnConversion, instance(call)
                            && (opcode == Opcodes.INVOKESTATIC || !adapters.isEmpty()), deferred));
                } else if (instruction.getOpcode() == Opcodes.ARETURN) {
                    var adapter = state.adaptations().get(new Use(index, 0));
                    var value = flow.top(index);
                    Type cast = adapter == null && !union(returnRoots, roots(state, value)).isEmpty() ? neededCast(state, value, returned) : null;
                    if (adapter != null || cast != null) returns.add(new ReferenceRewritePlan.Return(location,
                            adapter == null ? null : access.callable(adapter.helper()), cast));
                }
            }
        }

        void locals(State state, List<ReferenceRewritePlan.Local> edits) {
            if (flow.method().localVariables == null) return;
            for (int entryIndex = 0; entryIndex < flow.method().localVariables.size(); entryIndex++) {
                var variable = flow.method().localVariables.get(entryIndex);
                if (Type.getType(variable.desc).getSort() != Type.OBJECT) continue;
                int start = flow.indexOf(variable.start);
                int end = flow.indexOf(variable.end);
                if (start < 0 || end <= start) continue;
                var types = new LinkedHashSet<Type>();
                boolean changed = false;
                for (int i = start; i < end && types.size() <= 1; i++) {
                    if (!flow.reachable(i)) continue;
                    var value = flow.local(i, variable.index);
                    if (value == null) continue;
                    changed |= !roots(state, value).isEmpty();
                    types(state, value).stream().filter(type -> !NULL.equals(type)).forEach(types::add);
                }
                if (changed && types.size() == 1) {
                    Type type = types.getFirst();
                    if (type != null && RepresentationMigration.objectChange(Type.getType(variable.desc), type)) {
                        edits.add(new ReferenceRewritePlan.Local(key, entryIndex, type));
                    }
                }
            }
        }

        private Diagnostic demandFailure(Demand demand, State state, String reason) {
            return problem("UNRESOLVED_REFERENCE_USE", demand.use().site(), demand.parameter(), reason + ": "
                    + demand.role() + " of " + demand.operation() + " requires " + demand.expected() + ", found "
                    + types(state, demand.value()) + " from " + demand.value().origins().stream().map(flow::indexOf).sorted().toList()
                    + "; roots=" + demand.roots());
        }

        private Diagnostic problem(String code, int site, int parameter, String detail) {
            return new Diagnostic(code, key, site, parameter, detail);
        }

    }

    private static Map<Use, String> operations(State state) {
        var result = new LinkedHashMap<Use, String>();
        state.calls().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            if (entry.getValue().kind() != Kind.ORIGINAL) result.put(new Use(entry.getKey(), -1), operation(entry.getValue()));
        });
        state.adaptations().forEach((use, adapter) -> result.put(use, adapter.helper().toString()));
        return result;
    }

    private static String operation(Choice choice) {
        return choice == null ? "" : choice.target() + " opcode=" + choice.opcode() + " operands=" + choice.operands();
    }

    private static String action(Choice choice) {
        return choice == null || choice.kind() == Kind.ORIGINAL ? "" : operation(choice);
    }

    private static <T> Set<T> union(Set<T> a, Set<T> b) {
        var result = new LinkedHashSet<T>(a);
        result.addAll(b);
        return result;
    }

    private static boolean identityMethod(MethodInsnNode call) {
        return switch (call.name + call.desc) {
            case "getClass()Ljava/lang/Class;", "equals(Ljava/lang/Object;)Z", "hashCode()I", "wait()V", "wait(J)V",
                    "wait(JI)V", "notify()V", "notifyAll()V" -> true;
            default -> false;
        };
    }

    private static boolean pinning(int opcode) {
        return switch (opcode) {
            case Opcodes.IFNULL, Opcodes.IFNONNULL, Opcodes.IF_ACMPEQ, Opcodes.IF_ACMPNE, Opcodes.MONITORENTER, Opcodes.MONITOREXIT,
                    Opcodes.INSTANCEOF, Opcodes.GETFIELD, Opcodes.PUTFIELD, Opcodes.PUTSTATIC, Opcodes.AASTORE, Opcodes.ATHROW -> true;
            default -> false;
        };
    }

    private static List<Type> inputTypes(MethodInsnNode call) { return inputTypes(symbol(call), call.getOpcode()); }

    private static List<Type> inputTypes(MethodKey key, int opcode) {
        var result = new ArrayList<Type>();
        if (opcode != Opcodes.INVOKESTATIC) result.add(Type.getObjectType(key.owner()));
        result.addAll(Arrays.asList(Type.getArgumentTypes(key.descriptor())));
        return result;
    }

    private static boolean ordinary(MethodInsnNode call) {
        return call.getOpcode() == Opcodes.INVOKEVIRTUAL || call.getOpcode() == Opcodes.INVOKEINTERFACE;
    }

    private static boolean algorithmInvocation(MethodInsnNode call) {
        return ordinary(call) || call.getOpcode() == Opcodes.INVOKESTATIC;
    }

    private static boolean instance(MethodInsnNode call) { return call.getOpcode() != Opcodes.INVOKESTATIC; }

    private static boolean encoded(Type before, Type after) {
        return before.equals(Type.LONG_TYPE) && after.getSort() == Type.OBJECT;
    }

    private static List<Integer> order(int count) { return IntStream.range(0, count).boxed().toList(); }

    private static boolean reference(Type a, Type b) { return referenceType(a) && referenceType(b); }

    private static boolean compatible(Type a, Type b) { return a.equals(b) || RepresentationMigration.objectChange(a, b) || numeric(a, b); }

    private static boolean numeric(Type a, Type b) { return PrimitiveConversions.isNumeric(a) && PrimitiveConversions.isNumeric(b); }

    private static boolean referenceType(Type type) { return type.getSort() == Type.OBJECT || type.getSort() == Type.ARRAY; }

    private static boolean samePackage(String a, String b) {
        return a.lastIndexOf('/') == b.lastIndexOf('/') && a.regionMatches(0, b, 0, a.lastIndexOf('/') + 1);
    }
}
