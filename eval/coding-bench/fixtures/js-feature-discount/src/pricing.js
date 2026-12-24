function lineTotal(item) {
  return item.price * item.quantity;
}

function orderTotal(items) {
  return items.reduce((sum, item) => sum + lineTotal(item), 0);
}

function formatAmount(amount) {
  return `$${amount.toFixed(2)}`;
}

module.exports = { lineTotal, orderTotal, formatAmount };
