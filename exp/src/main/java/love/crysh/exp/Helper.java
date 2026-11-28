package love.crysh.exp;

public final class Helper {
    private Helper() {
    }

    /** A deliberately unchanged legacy API: migrated arguments must be ENCODEd at this boundary. */
    public static long legacyBlend(long left, long untouched, long right) {
        return Long.rotateLeft(left, 7) ^ (untouched + Long.rotateRight(right, 13));
    }
}
