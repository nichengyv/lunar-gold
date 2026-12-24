function lineTotal(item) {
  return item.price * item.quantity;
}

function orderTotal(items) {
  return items.reduce((sum, item) => sum + lineTotal(item), 0);
}

function formatAmount(amount) {
  return `$${amount.toFixed(2)}`;
}

function calculateTotal(items, options = {}) {
  const { memberRate = 0, coupon = 0 } = options || {};
  if (
    typeof memberRate !== 'number' ||
    Number.isNaN(memberRate) ||
    memberRate < 0 ||
    memberRate > 1
  ) {
    throw new RangeError('memberRate must be between 0 and 1');
  }
  if (typeof coupon !== 'number' || Number.isNaN(coupon) || coupon < 0) {
    throw new RangeError('coupon must be a non-negative number');
  }
  const discounted = orderTotal(items) * (1 - memberRate);
  const total = Math.max(0, discounted - coupon);
  return Math.round(total * 100) / 100;
}

module.exports = { lineTotal, orderTotal, formatAmount, calculateTotal };
