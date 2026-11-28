package love.crysh.exp;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;

import love.crysh.exp.Main.BlockPos;

/**
 * One deliberately dense long -> BlockPos propagation scenario.
 * All migrated producers originate from BlockPos.asLong().
 */
public final class Scenario {
    private static final long UNRELATED = 0x0FED_CBA9_8765_4321L;
    private static final long OBSERVATION_SALT = 0x5A5A_5A5A_5A5A_5A5AL;

    private Scenario() {
    }

    public static long run(boolean routePrimary, int rounds) {
        if (rounds < 2) {
            throw new IllegalArgumentException("rounds must be >= 2");
        }

        long seed = routePrimary ? 0x1234_5678_9ABC_DEF0L : 0x0FED_CBA9_8765_4321L;

        // A branch-merged alias over two independent allocation sites.
        Queue<Long> primary = new ArrayDeque<>();
        Queue<Long> secondary = new ArrayDeque<>();
        Queue<Long> queue = routePrimary ? primary : secondary;

        // Three independent storage shapes, all carrying the same migrated value type.
        List<Long> values = new ArrayList<>();
        Map<Integer, Long> map = new LinkedHashMap<>();

        // A completely unrelated Long queue must remain Long-backed.
        Queue<Long> unrelatedQueue = new ArrayDeque<>();
        unrelatedQueue.add(UNRELATED);
        long untouched = unrelatedQueue.remove();

        // A loop-carried long local whose initial value and every back-edge value
        // have explicit SOURCE origins. The loop body also joins two producers.
        long rolling = new BlockPos(seed ^ 0x3141_5926_5358_9793L).asLong();
        for (int i = 0; i < rounds; i++) {
            BlockPos queued = (i & 1) == 0
                    ? new BlockPos(seed + 0x101L * i)
                    : new BlockPos(Long.rotateLeft(seed ^ (0x55AA_0000L + 0x31L * i), i + 5));
            queue.add(queued.asLong());

            BlockPos listed = new BlockPos(
                    Long.rotateRight(seed + 0x9E37L * (i + 1), (i * 7 + 3) & 63));
            values.add(listed.asLong());

            rolling = (i & 1) == 0
                    ? new BlockPos(seed + 0x2718_2818L * (i + 1)).asLong()
                    : new BlockPos(Long.rotateLeft(seed ^ (0xDEAD_BEEF_0000_0000L + i), 23)).asLong();

            if (i == 1) {
                BlockPos mapped = new BlockPos(
                        Long.rotateRight(seed ^ 0xCAFEBABE_12345678L, 11));
                map.put(7, mapped.asLong());
            }
        }

        // Queue: READ_REMOVE, READ, and scalar OBSERVE.
        long queueFirst = queue.remove();
        long queueSecond = queue.peek();
        int remaining = queue.size();

        // List: READ_WRITE, READ, iterator VIEW + READ, and generic local metadata.
        long replacedList = values.set(0, new BlockPos(seed ^ 0x1122_3344_5566_7788L).asLong());
        long listFirst = values.get(0);
        Iterator<Long> listIterator = values.iterator();
        long listIterated = listIterator.next();

        // Map values view, entry view, Entry READ_WRITE, and direct map READ.
        Iterator<Long> mapValues = map.values().iterator();
        long mapViaValues = mapValues.next();

        Iterator<Map.Entry<Integer, Long>> entries = map.entrySet().iterator();
        Map.Entry<Integer, Long> entry = entries.next();
        int mapKey = entry.getKey(); // The Integer key channel must not migrate.
        long entryBefore = entry.getValue();
        long oldEntry = entry.setValue(new BlockPos(seed ^ 0x0A0B_0C0D_0E0F_1011L).asLong());
        long mapValue = map.get(7);

        // Map observation exercises ENCODE of the query and observation of migrated values.
        boolean containsMigratedValue = map.containsValue(mapValue);

        // Two independently migrated target methods; combine has two migrated parameters.
        long pair = Util.combine(queueFirst, mapValue);
        int folded = Util.lookup(listIterated);
        int rollingHash = Util.lookup(rolling);

        // Only arguments 0 and 2 cross into the old long API; argument 1 stays primitive-long.
        long legacy = Helper.legacyBlend(queueSecond, untouched, oldEntry);

        return pair
                ^ legacy
                ^ ((long) folded << 32)
                ^ rollingHash
                ^ remaining
                ^ listFirst
                ^ replacedList
                ^ mapViaValues
                ^ entryBefore
                ^ mapKey
                ^ (containsMigratedValue ? OBSERVATION_SALT : 0L);
    }

    public static long runAll() {
        return run(true, 4) + run(false, 5);
    }
}
