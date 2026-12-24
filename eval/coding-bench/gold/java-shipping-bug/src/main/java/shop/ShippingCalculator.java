package shop;

public class ShippingCalculator {
    private static final int BASE_FEE_CENTS = 500;
    private static final int BASE_WEIGHT_GRAMS = 1000;
    private static final int STEP_GRAMS = 500;
    private static final int STEP_FEE_CENTS = 100;

    public static int shippingFee(int weightGrams) {
        if (weightGrams <= 0) {
            throw new IllegalArgumentException("weight must be positive");
        }
        if (weightGrams <= BASE_WEIGHT_GRAMS) {
            return BASE_FEE_CENTS;
        }
        int extraGrams = weightGrams - BASE_WEIGHT_GRAMS;
        int steps = (extraGrams + STEP_GRAMS - 1) / STEP_GRAMS;
        return BASE_FEE_CENTS + steps * STEP_FEE_CENTS;
    }
}
