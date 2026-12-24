const test = require('node:test');
const assert = require('node:assert/strict');
const { calculateTotal } = require('../src/pricing');

function sampleItems() {
  return [
    { price: 100, quantity: 2 },
    { price: 50, quantity: 1 },
  ];
}

test('returns the plain order total without options', () => {
  assert.equal(calculateTotal(sampleItems()), 250);
});

test('applies memberRate as a percentage discount', () => {
  assert.equal(calculateTotal(sampleItems(), { memberRate: 0.1 }), 225);
});

test('applies coupon after memberRate', () => {
  assert.equal(calculateTotal(sampleItems(), { memberRate: 0.1, coupon: 20 }), 205);
});

test('rounds the final total to two decimals', () => {
  assert.equal(calculateTotal([{ price: 19.99, quantity: 1 }], { memberRate: 0.1 }), 17.99);
});

test('clamps the total at zero', () => {
  assert.equal(calculateTotal([{ price: 5, quantity: 1 }], { coupon: 20 }), 0);
});

test('rejects invalid options with RangeError', () => {
  assert.throws(() => calculateTotal(sampleItems(), { memberRate: -0.1 }), RangeError);
  assert.throws(() => calculateTotal(sampleItems(), { memberRate: 1.1 }), RangeError);
  assert.throws(() => calculateTotal(sampleItems(), { coupon: -5 }), RangeError);
});
