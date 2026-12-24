function normalizeAmount(value) {
  return Math.round(value * 100) / 100;
}

module.exports = { normalizeAmount };
