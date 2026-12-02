package love.crysh.exp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Main {
    private static final Logger LOGGER = LoggerFactory.getLogger("Exp");

    private Main() {
    }

    public static void main(String[] args) {
        display(1, 3);
    }

    private static void display(int value, int count) {
        int result = accumulate(value, count);
        LOGGER.info("Accumulated result: {}", result);
    }

    private static int accumulate(int value, int count) {
        int result = value / 2;
        for (int index = 0; index < count; index++) {
            if ((index & 1) == 0) {
                result = result + 1;
            } else {
                result = result + 2;
            }
        }
        return result;
    }
}
