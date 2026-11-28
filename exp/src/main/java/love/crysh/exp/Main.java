package love.crysh.exp;

public final class Main {
    private Main() {
    }

    public static void main(String[] args) {
        long primary = Scenario.run(true, 4);
        long secondary = Scenario.run(false, 5);
        long combined = Scenario.runAll();

        System.out.println("PRIMARY=" + primary);
        System.out.println("SECONDARY=" + secondary);
        System.out.println("COMBINED=" + combined);
    }

    public record BlockPos(long packed) {
        public long asLong() {
            return packed;
        }
    }
}
