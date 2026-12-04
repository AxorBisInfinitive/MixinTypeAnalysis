package love.crysh.exp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

public final class Main {
    private static final Logger LOGGER = LoggerFactory.getLogger("Exp");

    private Main() {
    }

    public static void main(String[] args) {
        Inputs inputs = new Inputs();
        display("weighted route", inputs.start(), inputs.step(), 50_000.5, 3);
    }

    private static void display(String label, BlockPos start, BlockPos step, double weight, int count) {
        List<BlockPos> history = new ArrayList<>();
        history.add(start);
        walk(start, step, weight, count, history);
        LOGGER.info("Route: {}", label);
        printHistory(history);
    }

    private static void printHistory(List<BlockPos> history) {
        for (int index = 0; index < history.size(); index++) {
            BlockPos position = history.get(index);
            LOGGER.info("  [{}] {}", index, position);
        }
    }

    public static final class Inputs {
        public final int startX = 553_434_453;
        public final int startY = 12_550_821;
        public final int startZ = 25_101_648;
        public final int stepX = 114_514;
        public final int stepY = -5_201_314;
        public final int stepZ = 1_119;

        public BlockPos start() {
            return new BlockPos(startX, startY, startZ);
        }

        public BlockPos step() {
            return new BlockPos(stepX, stepY, stepZ);
        }
    }

    private static void walk(BlockPos start, BlockPos step, double weight, int count, List<BlockPos> history) {
        repeat(start, step, weight, count, history);
    }

    private static BlockPos repeat(BlockPos position, BlockPos step, double weight, int remaining,
            List<BlockPos> history) {
        if (remaining == 0) {
            return position;
        }
        BlockPos next = add(position, scale(step, weight));
        history.add(next);
        return repeat(next, step, weight, remaining - 1, history);
    }

    private static BlockPos add(BlockPos left, BlockPos right) {
        return new BlockPos(left.x() + right.x(), left.y() + right.y(), left.z() + right.z());
    }

    private static BlockPos scale(BlockPos position, double weight) {
        return new BlockPos((int) Math.round(position.x() * weight),
                (int) Math.round(position.y() * weight), (int) Math.round(position.z() * weight));
    }

    public record BlockPos(int x, int y, int z) {
    }
}
