package love.crysh.exp;

public final class Util {
    private Util() {
    }

    public static int lookup(long packed) {
        return (int) (packed ^ (packed >>> 32));
    }
}
