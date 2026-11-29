package love.crysh.exp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Main {
    private static final Logger LOGGER = LoggerFactory.getLogger("Exp");

    private Main() {
    }

    public static void main(String[] args) {
        int result = method1(2147483647, 2147483647);
        LOGGER.info("Result: {}", result);
    }

    private static int method1(int a, int b) {
        return a + b;
    }
}
