const test = require('node:test');
const assert = require('node:assert/strict');
const { cartTotal } = require('../src/cart');

test('returns subtotal without discount', () => {
  assert.equal(cartTotal([{ price: 50, quantity: 2 }, { price: 20, quantity: 1 }]), 120);
});

test('applies a 10 percent discount', () => {
  assert.equal(cartTotal([{ price: 50, quantity: 2 }, { price: 20, quantity: 1 }], 0.1), 108);
});

test('rounds discounted cents to two decimals', () => {
  assert.equal(cartTotal([{ price: 19.99, quantity: 3 }], 0.15), 50.97);
});
