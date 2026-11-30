package love.crysh.mixinta.model;

public record MigrationDemand(String id, MethodKey target, int parameter, String representation, MigrationKind kind) {
    public MigrationDemand(String id, MethodKey target, int parameter, String representation) {
        this(id, target, parameter, representation,
                parameter >= 0 ? MigrationKind.PARAMETER : MigrationKind.RETURN_CONTAINER_ELEMENT);
    }
}
