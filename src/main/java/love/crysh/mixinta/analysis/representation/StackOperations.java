package love.crysh.mixinta.analysis.representation;

import love.crysh.mixinta.analysis.flow.MethodFlow;

import org.objectweb.asm.Opcodes;

import java.util.List;

/** 根据输入逻辑值的宽度解释 JVM 栈重排，排列索引从所选栈片段底部起算。 */
final class StackOperations {
    record Shuffle(int inputs, List<Integer> order) { }

    private StackOperations() { }

    static Shuffle shuffle(MethodFlow flow, int index) {
        int opcode = flow.instruction(index).getOpcode();
        if (opcode != Opcodes.POP && opcode != Opcodes.POP2 && (opcode < Opcodes.DUP || opcode > Opcodes.SWAP)) return null;
        int top = flow.stackSize(index) - 1;
        int width = flow.stack(index, top).width();
        return switch (opcode) {
            case Opcodes.POP -> new Shuffle(1, List.of());
            case Opcodes.POP2 -> new Shuffle(width == 2 ? 1 : 2, List.of());
            case Opcodes.DUP -> new Shuffle(1, List.of(0, 0));
            case Opcodes.DUP_X1 -> new Shuffle(2, List.of(1, 0, 1));
            case Opcodes.DUP_X2 -> flow.stack(index, top - 1).width() == 2
                    ? new Shuffle(2, List.of(1, 0, 1)) : new Shuffle(3, List.of(2, 0, 1, 2));
            case Opcodes.DUP2 -> width == 2 ? new Shuffle(1, List.of(0, 0)) : new Shuffle(2, List.of(0, 1, 0, 1));
            case Opcodes.DUP2_X1 -> width == 2 ? new Shuffle(2, List.of(1, 0, 1)) : new Shuffle(3, List.of(1, 2, 0, 1, 2));
            case Opcodes.DUP2_X2 -> {
                if (width == 2) yield flow.stack(index, top - 1).width() == 2
                        ? new Shuffle(2, List.of(1, 0, 1)) : new Shuffle(3, List.of(2, 0, 1, 2));
                yield flow.stack(index, top - 2).width() == 2
                        ? new Shuffle(3, List.of(1, 2, 0, 1, 2)) : new Shuffle(4, List.of(2, 3, 0, 1, 2, 3));
            }
            case Opcodes.SWAP -> new Shuffle(2, List.of(1, 0));
            default -> throw new IllegalArgumentException("Unsupported stack opcode " + opcode);
        };
    }
}
