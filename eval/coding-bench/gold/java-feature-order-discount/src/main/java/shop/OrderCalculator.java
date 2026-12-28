package shop;

public class OrderCalculator {
    public static final int SHIPPING_FEE_CENTS = 500;

    public static int calculateTotal(int[] lineTotalsCents, PromoRule rule) {
        if (lineTotalsCents == null) {
            throw new IllegalArgumentException("lineTotalsCents must not be null");
        }
        int subtotal = 0;
        for (int lineTotal : lineTotalsCents) {
            if (lineTotal < 0) {
                throw new IllegalArgumentException("line total must be non-negative");
            }
            subtotal += lineTotal;
        }
        if (rule == null) {
            return subtotal + SHIPPING_FEE_CENTS;
        }
        int afterDiscount = rule.applyDiscount(subtotal);
        int shipping = rule.grantsFreeShipping(subtotal) ? 0 : SHIPPING_FEE_CENTS;
        return afterDiscount + shipping;
    }
}
