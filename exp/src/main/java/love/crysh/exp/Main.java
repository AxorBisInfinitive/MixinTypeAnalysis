package love.crysh.exp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;

public final class Main {
    private static final Logger LOGGER = LoggerFactory.getLogger("Exp");

    private Main() {
    }

    public static void main(String[] args) {
        display("fractional weight", new BlockPos(1, 2, 3).asLong(),
                new BlockPos(2, 4, 6).asLong(), 3, 3);
        display("negative coordinates", new BlockPos(-7, 15, 23).asLong(),
                new BlockPos(-2, 4, 6).asLong(), 5, 2);
        display("packed boundary", new BlockPos(33_554_431, 2_047, -33_554_432).asLong(),
                new BlockPos(1, 1, -1).asLong(), 2, 1);
        display("large coordinates", new BlockPos(553_434_453, 12_550_821, 25_101_648).asLong(),
                new BlockPos(114_514, -5_201_314, 1_119).asLong(), 3, 3);
        display("empty traversal", new BlockPos(9, 8, 7).asLong(),
                new BlockPos(2, 4, 6).asLong(), 3, 0);
    }

    private static void display(String label, long start, long step, int weight, int count) {
        LOGGER.info("Case: {}", label);
        int halfWeight = halve(weight);
        long result = Pipeline.walk(start, step, halfWeight, count);
        List<Long> history = new ArrayList<>();
        history.add(start);
        history.add(result);

        printHistory(history);
    }

    private static int halve(int weight) {
        List<Integer> weights = new ArrayList<>();
        weights.add(weight);
        int result = weights.get(0) / 2;
        LOGGER.info("  weight={}", result);
        return result;
    }

    // 擦除后的 List 参数保持原描述符，元素读回与消费逻辑参与迁移。
    private static void printHistory(List<Long> history) {
        for (int index = 0; index < history.size(); index++) {
            long position = history.get(index);
            printPacked(index, position);
        }
    }

    private static void printPacked(int index, long packed) {
        LOGGER.info("  [{}] packed=0x{}", index, Long.toHexString(packed));
    }

    public static final class Pipeline {
        private Pipeline() {
        }

        public static long walk(long start, long step, int weight, int count) {
            Queue<Long> pending = new ArrayDeque<>();
            pending.add(start);

            long result = repeat(pending.remove(), step, weight, count);
            Map<String, Long> results = new HashMap<>();
            results.put("result", result);
            return results.get("result");
        }

        private static long repeat(long position, long step, int weight, int remaining) {
            if (remaining <= 0) {
                return position;
            }
            long next = PackedMath.add(position, PackedMath.scale(step, weight));
            if (remaining == 1) {
                return next;
            }
            return repeat(next, step, weight, remaining - 1);
        }
    }

    public static final class PackedMath {
        private PackedMath() {
        }

        public static long add(long left, long right) {
            BlockPos a = BlockPos.of(left);
            BlockPos b = BlockPos.of(right);
            return new BlockPos(a.x() + b.x(), a.y() + b.y(), a.z() + b.z()).asLong();
        }

        public static long scale(long packed, int weight) {
            BlockPos position = BlockPos.of(packed);
            return new BlockPos(position.x() * weight, position.y() * weight, position.z() * weight).asLong();
        }
    }

    public record BlockPos(int x, int y, int z) {
        // packed long 为 X、Z 各保留 26 bit，为 Y 保留 12 bit。
        public long asLong() {
            long packed = 0L;
            packed |= ((long) x & 0x3FFFFFFL) << 38;
            packed |= ((long) z & 0x3FFFFFFL) << 12;
            packed |= (long) y & 0xFFFL;
            return packed;
        }

        public static BlockPos of(long packed) {
            return new BlockPos((int) (packed >> 38), (int) (packed << 52 >> 52), (int) (packed << 26 >> 38));
        }
    }
}
