package shop;

public class PromoRule {
    private final String code;
    private final int discountPercent;
    private final int freeShippingThresholdCents;

    public PromoRule(String code, int discountPercent, int freeShippingThresholdCents) {
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("code must not be blank");
        }
        if (discountPercent < 0 || discountPercent > 100) {
            throw new IllegalArgumentException("discountPercent must be between 0 and 100");
        }
        if (freeShippingThresholdCents < 0) {
            throw new IllegalArgumentException("freeShippingThresholdCents must be non-negative");
        }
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
        if (subtotalCents < 0) {
            throw new IllegalArgumentException("subtotalCents must be non-negative");
        }
        long discount = Math.round(subtotalCents * (discountPercent / 100.0));
        return (int) Math.max(0, subtotalCents - discount);
    }

    public boolean grantsFreeShipping(int subtotalCents) {
        if (subtotalCents < 0) {
            throw new IllegalArgumentException("subtotalCents must be non-negative");
        }
        return freeShippingThresholdCents > 0 && subtotalCents >= freeShippingThresholdCents;
    }
}
