package love.crysh.exp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Main {
    private static final Logger LOGGER = LoggerFactory.getLogger("Exp");
    private static boolean reverseOperands;
    private static boolean verifyAlternatePath;

    private Main() {
    }

    public static void main(String[] args) {
        BlockPos a = new BlockPos(33554431, 2047, -33554432);
        BlockPos b = new BlockPos(1, 1, -1);
        BlockPos c = new BlockPos(-10, 20, 30);
        BlockPos d = new BlockPos(3, -5, -7);
        BlockPos e = new BlockPos(553434453, 12550821, 25101648);
        BlockPos f = new BlockPos(114514, -5201314, 1119);

        reverseOperands = false;
        verifyAlternatePath = false;
        long first = add(a.asLong(), b.asLong());
        reverseOperands = true;
        verifyAlternatePath = false;
        long second = add(c.asLong(), d.asLong());
        reverseOperands = true;
        verifyAlternatePath = true;
        long third = add(e.asLong(), f.asLong());
        LOGGER.info("Results: {}, {}, {}", format(first), format(second), format(third));
    }

    private static long add(long a, long b) {
        long left = a;
        long right = b;
        if (reverseOperands) {
            long temporary = left;
            left = right;
            right = temporary;
        }

        long result;
        if (verifyAlternatePath) {
            result = legacyAdd(left, right);
            if (reverseOperands) {
                result = legacyAdd(right, left);
            }
        } else if (reverseOperands) {
            result = legacyAdd(right, left);
        } else {
            result = legacyAdd(left, right);
        }
        return result;
    }

    private static long legacyAdd(long a, long b) {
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
