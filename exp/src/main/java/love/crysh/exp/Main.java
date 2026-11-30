package love.crysh.exp;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Main {
    private static final Logger LOGGER = LoggerFactory.getLogger("Exp");

    private Main() {
    }

    public static void main(String[] args) {
        Map<String, Integer> inputs = Map.of(
                "a", 2147483647,
                "b", 2147483647,
                "c", -99954545,
                "d", -2048748487);
        List<Integer> results = new ArrayList<>();
        int v1 = method1(inputs.get("a"), inputs.get("b"));
        int v2 = method1(inputs.get("c"), inputs.get("d"));
        results.add(v1);
        results.add(v2);
        LOGGER.info("Results: {}, {}", results.get(0), results.get(1));
    }

    private static int method1(int a, int b) {
        return a + b;
    }
}
