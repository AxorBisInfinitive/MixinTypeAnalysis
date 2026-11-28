package love.crysh.exp;

public final class Util {
    private Util() {
    }

    public static int lookup(long packed) {
        return (int) (packed ^ (packed >>> 32));
    }

    public static long combine(long first, long second) {
        return Long.rotateLeft(first, 17) ^ Long.rotateRight(second, 9);
    }
}
