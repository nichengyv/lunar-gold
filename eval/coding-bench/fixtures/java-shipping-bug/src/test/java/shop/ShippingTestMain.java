package shop;

public class ShippingTestMain {
    private static int passed = 0;

    private static void check(String name, int actual, int expected) {
        if (actual != expected) {
            throw new AssertionError(name + ": expected " + expected + " but was " + actual);
        }
        passed++;
    }

    private static void expectIllegal(String name, int weightGrams) {
        try {
            ShippingCalculator.shippingFee(weightGrams);
        } catch (IllegalArgumentException e) {
            passed++;
            return;
        }
        throw new AssertionError(name + ": expected IllegalArgumentException");
    }

    public static void main(String[] args) {
        check("500g", ShippingCalculator.shippingFee(500), 500);
        check("1000g", ShippingCalculator.shippingFee(1000), 500);
        check("1001g", ShippingCalculator.shippingFee(1001), 600);
        check("1500g", ShippingCalculator.shippingFee(1500), 600);
        check("1501g", ShippingCalculator.shippingFee(1501), 700);
        check("2500g", ShippingCalculator.shippingFee(2500), 800);
        expectIllegal("0g", 0);
        expectIllegal("negative", -100);
        System.out.println("ShippingTestMain OK: " + passed + " checks passed");
    }
}
