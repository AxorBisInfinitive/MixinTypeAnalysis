package love.crysh.exp;

public final class Main {
    private Main() {
    }

    public static void main(String[] args) {
        Helper.method1();
        method2();
    }

    private static void method2() {
        BlockPos blockPos = new BlockPos(16L);
        long packed = blockPos.asLong();
        System.out.println(Util.lookup(packed));
    }

    public record BlockPos(long packed) {
        public long asLong() {
            return packed;
        }
    }
}
