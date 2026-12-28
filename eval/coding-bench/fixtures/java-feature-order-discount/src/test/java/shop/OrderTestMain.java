package shop;

public class OrderTestMain {
    private static int passed = 0;

    private static void check(String name, int actual, int expected) {
        if (actual != expected) {
            throw new AssertionError(name + ": expected " + expected + " but was " + actual);
        }
        passed++;
    }

    private static void expectIllegal(String name, Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException e) {
            passed++;
            return;
        }
        throw new AssertionError(name + ": expected IllegalArgumentException");
    }

    public static void main(String[] args) {
        check("no promo", OrderCalculator.calculateTotal(new int[]{1000, 500}, null), 2000);
        check("10 percent promo",
                OrderCalculator.calculateTotal(new int[]{1000, 500}, new PromoRule("SAVE10", 10, 0)),
                1850);
        check("promo plus free shipping threshold",
                OrderCalculator.calculateTotal(new int[]{2000, 1000}, new PromoRule("VIP20", 20, 3000)),
                2400);
        check("threshold not reached",
                OrderCalculator.calculateTotal(new int[]{1500}, new PromoRule("SAVE10", 10, 2000)),
                1850);
        check("zero discount with free shipping",
                OrderCalculator.calculateTotal(new int[]{3000}, new PromoRule("FREESHIP", 0, 2500)),
                3000);
        check("rounds discount to nearest cent",
                OrderCalculator.calculateTotal(new int[]{1999}, new PromoRule("SAVE15", 15, 0)),
                2199);
        expectIllegal("blank code", () -> new PromoRule("  ", 10, 0));
        expectIllegal("discount too high", () -> new PromoRule("BAD", 101, 0));
        expectIllegal("negative threshold", () -> new PromoRule("BAD", 10, -1));
        expectIllegal("negative line total", () -> OrderCalculator.calculateTotal(new int[]{-10}, null));
        System.out.println("OrderTestMain OK: " + passed + " checks passed");
    }
}
