package shop;

public class PromoRule {
    private final String code;
    private final int discountPercent;
    private final int freeShippingThresholdCents;

    public PromoRule(String code, int discountPercent, int freeShippingThresholdCents) {
        this.code = code;
        this.discountPercent = discountPercent;
        this.freeShippingThresholdCents = freeShippingThresholdCents;
    }

    public String getCode() {
        return code;
    }

    public int getDiscountPercent() {
        return discountPercent;
    }

    public int getFreeShippingThresholdCents() {
        return freeShippingThresholdCents;
    }

    public int applyDiscount(int subtotalCents) {
        throw new UnsupportedOperationException("applyDiscount not implemented");
    }

    public boolean grantsFreeShipping(int subtotalCents) {
        throw new UnsupportedOperationException("grantsFreeShipping not implemented");
    }
}
