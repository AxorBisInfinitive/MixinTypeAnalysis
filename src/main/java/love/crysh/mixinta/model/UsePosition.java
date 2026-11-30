package love.crysh.mixinta.model;

/** 指令使用逻辑值的位置，index 按值计数，不按 JVM 槽位计数。 */
public record UsePosition(Kind kind, int index) {
    public enum Kind { ARGUMENT, RECEIVER, OPERAND, RETURN, CAPTURE, OTHER }

    public String detail() {
        return switch (kind) {
            case ARGUMENT -> "parameter=" + index;
            case RECEIVER -> "receiver";
            case OPERAND -> "operand=" + index;
            case RETURN -> "return value";
            case CAPTURE -> "capture=" + index;
            case OTHER -> "use";
        };
    }
}
