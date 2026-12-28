package shop;

public class OrderCalculator {
    public static final int SHIPPING_FEE_CENTS = 500;

    public static int calculateTotal(int[] lineTotalsCents, PromoRule rule) {
        int subtotal = 0;
        if (lineTotalsCents != null) {
            for (int lineTotal : lineTotalsCents) {
                subtotal += lineTotal;
            }
        }
        return subtotal + SHIPPING_FEE_CENTS;
    }
}
