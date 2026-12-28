function roundCents(amount) {
  return Math.round(amount * 100) / 100;
}

function percentOf(amount, rate) {
  return roundCents(amount * rate);
}

function addAmounts(...amounts) {
  return roundCents(amounts.reduce((sum, value) => sum + value, 0));
}

module.exports = { roundCents, percentOf, addAmounts };
