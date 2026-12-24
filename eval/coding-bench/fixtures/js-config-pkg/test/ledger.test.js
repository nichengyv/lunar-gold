const test = require('node:test');
const assert = require('node:assert/strict');
const { normalizeAmount } = require('../src/ledger');

test('rounds to two decimals', () => {
  assert.equal(normalizeAmount(12.3456), 12.35);
  assert.equal(normalizeAmount(0.1 + 0.2), 0.3);
});

test('handles negative values', () => {
  assert.equal(normalizeAmount(-1.005), -1);
});
