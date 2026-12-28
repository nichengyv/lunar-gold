const test = require('node:test');
const assert = require('node:assert/strict');
const { formatAmount, applyTax } = require('../src/index');

test('formats amounts with two decimals', () => {
  assert.equal(formatAmount(12.5), '$12.50');
  assert.equal(formatAmount(12.345), '$12.35');
});

test('applies tax and rounds to cents', () => {
  assert.equal(applyTax(100, 0.075), 107.5);
  assert.equal(applyTax(19.99, 0.1), 21.99);
});
