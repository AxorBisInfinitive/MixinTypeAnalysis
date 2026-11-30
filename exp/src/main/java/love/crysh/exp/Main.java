package love.crysh.exp;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Main {
    private static final Logger LOGGER = LoggerFactory.getLogger("Exp");

    private Main() {
    }

    public static void main(String[] args) {
        Map<String, Long> inputs = new HashMap<>();
        inputs.put("a", new BlockPos(33554431, 2047, -33554432).asLong());
        inputs.put("b", new BlockPos(1, 1, -1).asLong());
        inputs.put("c", new BlockPos(-10, 20, 30).asLong());
        inputs.put("d", new BlockPos(3, -5, -7).asLong());
        inputs.put("e", new BlockPos(553434453, 12550821, 25101648).asLong());
        inputs.put("f", new BlockPos(114514, -5201314, 1119).asLong());

        List<Long> results = new ArrayList<>();
        long first = add(inputs.get("a"), inputs.get("b"));
        long second = add(inputs.get("c"), inputs.get("d"));
        long third = add(inputs.get("e"), inputs.get("f"));
        results.add(first);
        results.add(second);
        results.add(third);
        LOGGER.info("Results: {}, {}, {}", format(results.get(0)), format(results.get(1)), format(results.get(2)));
    }

    private static long add(long a, long b) {
        BlockPos left = BlockPos.of(a);
        BlockPos right = BlockPos.of(b);
        return new BlockPos(
                left.x() + right.x(),
                left.y() + right.y(),
                left.z() + right.z()).asLong();
    }

    private static String format(long packed) {
        return BlockPos.of(packed).toString();
    }

    public record BlockPos(int x, int y, int z) {
        /** X、Z 各保存 26 位，Y 保存 12 位，超出部分在编码时截断。 */
        public long asLong() {
            long packed = 0L;
            packed |= ((long) x & 0x3FFFFFFL) << 38;
            packed |= ((long) z & 0x3FFFFFFL) << 12;
            packed |= (long) y & 0xFFFL;
            return packed;
        }

        /** 按各坐标的编码宽度进行符号扩展。 */
        public static BlockPos of(long packed) {
            int x = (int) (packed >> 38);
            int y = (int) (packed << 52 >> 52);
            int z = (int) (packed << 26 >> 38);
            return new BlockPos(x, y, z);
        }
    }
}
