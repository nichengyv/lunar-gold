const { roundCents } = require('./money');

function formatMoney(amount) {
  return `$${roundCents(amount).toFixed(2)}`;
}

module.exports = { formatMoney };
