const { roundCents } = require('./currency');

function formatAmount(amount) {
  return `$${roundCents(amount).toFixed(2)}`;
}

function applyTax(amount, rate) {
  return roundCents(amount * (1 + rate));
}

module.exports = { formatAmount, applyTax };
