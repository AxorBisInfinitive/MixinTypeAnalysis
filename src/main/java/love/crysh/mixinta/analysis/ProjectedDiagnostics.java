package love.crysh.mixinta.analysis;

import love.crysh.mixinta.analysis.plan.MethodBodyProjection;
import love.crysh.mixinta.diagnostic.ContainerContext;
import love.crysh.mixinta.diagnostic.DependencyStep;
import love.crysh.mixinta.diagnostic.Diagnostic;
import love.crysh.mixinta.diagnostic.MigrationRequirement;
import love.crysh.mixinta.diagnostic.SignatureDiagnosticContext;
import love.crysh.mixinta.diagnostic.TypedOverwriteException;
import love.crysh.mixinta.model.MethodKey;
import love.crysh.mixinta.model.MigrationEvidence;
import love.crysh.mixinta.model.ProgramPoint;
import love.crysh.mixinta.model.PropagationEdge;
import love.crysh.mixinta.model.SignaturePosition;
import love.crysh.mixinta.model.SignatureRewrite;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** 批次分析保留投影编号，抛出诊断时统一恢复冻结方法体的位置和依赖证据。 */
final class ProjectedDiagnostics {
    private final Map<MethodKey, MethodBodyProjection> projections;

    ProjectedDiagnostics(Map<MethodKey, MethodBodyProjection> projections) {
        this.projections = Map.copyOf(projections);
    }

    void throwIfErrors(List<Diagnostic> diagnostics) {
        if (!diagnostics.isEmpty()) throw new TypedOverwriteException(diagnostics.stream().map(this::original).toList());
    }

    Diagnostic original(Diagnostic diagnostic) {
        if (projections.isEmpty()) return diagnostic;
        MethodBodyProjection projection = diagnostic.method() == null ? null : projections.get(diagnostic.method());
        ProgramPoint location = projection != null && diagnostic.instruction() >= 0
                ? projection.originalPoint(diagnostic.instruction()) : null;
        List<ProgramPoint> points = Stream.concat(diagnostic.propagation().stream(),
                diagnostic.migrations().stream().flatMap(migration -> migration.dependencies().stream()))
                .flatMap(edge -> Stream.of(edge.fromPoint(), edge.toPoint())).distinct().toList();
        return new Diagnostic(diagnostic.code(), projection == null ? diagnostic.method() : projection.original(),
                location == null ? diagnostic.instruction() : location.instruction(), diagnostic.parameter(),
                diagnostic.message(), diagnostic.migration(), diagnostic.propagation().stream().map(this::original).toList(),
                diagnostic.candidates(), diagnostic.target(), diagnostic.targetParameter(), diagnostic.sourceType(),
                diagnostic.targetType(), diagnostic.requirement(), diagnostic.dependencyPath().stream()
                        .map(step -> original(step, points)).toList(),
                location == null ? diagnostic.failureSymbol() : location.symbol(),
                diagnostic.containers().stream().map(context -> new ContainerContext(original(context.storage()),
                        context.descriptor(), context.channel(), original(context.access()), context.operation(), context.state())).toList(),
                diagnostic.migrations().stream().map(migration -> new MigrationRequirement(migration.id(), migration.target(),
                        migration.parameter(), migration.representation(), migration.dependencies().stream().map(this::original).toList(),
                        migration.anchors().stream().map(this::original).toList(), migration.kind())).toList(),
                diagnostic.failureDetail(), original(diagnostic.signatureContext()));
    }

    private SignatureDiagnosticContext original(SignatureDiagnosticContext context) {
        if (context == null) return null;
        return new SignatureDiagnosticContext(context.targetMethods(), context.implementationMethods(),
                context.requirements().stream().map(requirement -> new SignatureRewrite(original(requirement.position()),
                        requirement.originalType(), requirement.targetType(), requirement.contributors().stream().map(evidence ->
                                new MigrationEvidence(evidence.demand(), evidence.dependencies().stream().map(this::original).toList(),
                                        evidence.anchors().stream().map(this::original).toList())).toList(),
                        requirement.implementationMethods())).toList(), original(context.unresolvedPosition()),
                context.originalType(), context.targetType(), context.candidateTypes(), context.signatureSource(), context.storageChannel());
    }

    private SignaturePosition original(SignaturePosition position) {
        if (position == null) return null;
        MethodBodyProjection projection = projections.get(position.method());
        if (projection == null) return position;
        int index = position.kind() == SignaturePosition.Kind.LOCAL_VARIABLE
                ? projection.localEntries().get(position.index()) : position.index();
        return new SignaturePosition(projection.original(), position.kind(), index,
                position.containerOwner(), position.argument(), position.typePath());
    }

    private ProgramPoint original(ProgramPoint point) {
        if (point == null) return null;
        MethodBodyProjection projection = point.method() == null ? null : projections.get(point.method());
        if (projection == null) return point;
        if (point.instruction() < 0 && !point.symbol().equals(projection.implementation().toString())
                && !point.detail().startsWith("local=")) {
            return new ProgramPoint(projection.original(), point.instruction(), point.symbol(), point.detail());
        }
        ProgramPoint mapped = projection.originalPoint(point.instruction());
        return new ProgramPoint(mapped.method(), mapped.instruction(), mapped.symbol(),
                point.detail().isEmpty() ? mapped.detail() : point.detail());
    }

    private PropagationEdge original(PropagationEdge edge) {
        return new PropagationEdge(original(edge.fromPoint()), original(edge.toPoint()), edge.kind());
    }

    private DependencyStep original(DependencyStep step, List<ProgramPoint> points) {
        List<ProgramPoint> matches = points.stream().filter(point -> point.instruction() == step.instruction()
                        && point.symbol().equals(step.symbol()) && point.detail().equals(step.detail()))
                .map(this::original).distinct().toList();
        if (matches.size() != 1) return step;
        ProgramPoint mapped = matches.getFirst();
        int descriptor = mapped.symbol().indexOf('(');
        return new DependencyStep(mapped.symbol(), mapped.instruction(),
                descriptor < 0 ? step.descriptor() : mapped.symbol().substring(descriptor), mapped.detail());
    }
}
