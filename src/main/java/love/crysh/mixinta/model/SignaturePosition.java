package love.crysh.mixinta.model;

import java.util.Objects;
import java.util.List;

/** 泛型签名中与容器元素迁移对应的位置。 */
public record SignaturePosition(MethodKey method, Kind kind, int index, String containerOwner, int argument,
        List<Integer> typePath) {
    public SignaturePosition {
        Objects.requireNonNull(method);
        Objects.requireNonNull(kind);
        Objects.requireNonNull(containerOwner);
        typePath = List.copyOf(typePath);
        if (index < -1 || argument < 0 || containerOwner.isBlank()) {
            throw new IllegalArgumentException("Invalid signature position");
        }
        if (kind == Kind.METHOD_RETURN && index != -1) {
            throw new IllegalArgumentException("Method return position must use index -1");
        }
        if (kind != Kind.METHOD_RETURN && index < 0) {
            throw new IllegalArgumentException("Signature position requires an index");
        }
    }

    public SignaturePosition(MethodKey method, Kind kind, int index, String containerOwner, int argument) {
        this(method, kind, index, containerOwner, argument, List.of());
    }

    public static SignaturePosition methodParameter(MethodKey method, int parameter, String owner, int argument) {
        return methodParameter(method, parameter, owner, argument, List.of());
    }

    public static SignaturePosition methodParameter(MethodKey method, int parameter, String owner, int argument,
            List<Integer> path) {
        return new SignaturePosition(method, Kind.METHOD_PARAMETER, parameter, owner, argument, path);
    }

    public static SignaturePosition methodReturn(MethodKey method, String owner, int argument) {
        return methodReturn(method, owner, argument, List.of());
    }

    public static SignaturePosition methodReturn(MethodKey method, String owner, int argument, List<Integer> path) {
        return new SignaturePosition(method, Kind.METHOD_RETURN, -1, owner, argument, path);
    }

    public static SignaturePosition localVariable(MethodKey method, int entryIndex, String owner, int argument) {
        return localVariable(method, entryIndex, owner, argument, List.of());
    }

    public static SignaturePosition localVariable(MethodKey method, int entryIndex, String owner, int argument,
            List<Integer> path) {
        return new SignaturePosition(method, Kind.LOCAL_VARIABLE, entryIndex, owner, argument, path);
    }

    public enum Kind {
        METHOD_PARAMETER,
        METHOD_RETURN,
        LOCAL_VARIABLE
    }
}
