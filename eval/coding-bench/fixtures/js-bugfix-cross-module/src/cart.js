const { percentOf, addAmounts, roundCents } = require('./money');

function cartTotal(items, discountRate = 0) {
  const subtotal = addAmounts(...items.map((item) => item.price * item.quantity));
  const discount = percentOf(subtotal, discountRate);
  return roundCents(subtotal - discount);
}

module.exports = { cartTotal };
