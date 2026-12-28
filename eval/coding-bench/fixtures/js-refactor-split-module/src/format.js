function roundCents(amount) {
  return Math.round(amount * 100) / 100;
}

function formatAmount(amount) {
  return `$${roundCents(amount).toFixed(2)}`;
}

function applyTax(amount, rate) {
  return roundCents(amount * (1 + rate));
}

module.exports = { roundCents, formatAmount, applyTax };
