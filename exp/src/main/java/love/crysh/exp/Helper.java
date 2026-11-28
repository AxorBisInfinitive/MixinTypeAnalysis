package love.crysh.exp;

import java.util.ArrayDeque;
import java.util.Queue;

import love.crysh.exp.Main.BlockPos;

public final class Helper {
    public static void method1() {
        BlockPos blockPos = new BlockPos(12L);
        long packed = blockPos.asLong();
        Queue<Long> queue = new ArrayDeque<>();
        queue.add(packed);
        long next = queue.poll();
        System.out.println(Util.lookup(next));
    }
}
