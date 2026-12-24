const test = require('node:test');
const assert = require('node:assert/strict');
const { availableQuantity, canReserve, reserve } = require('../src/inventory');

test('availableQuantity subtracts reserved from onHand', () => {
  assert.equal(availableQuantity({ onHand: 10, reserved: 4 }), 6);
});

test('canReserve allows reserving exactly the available quantity', () => {
  const item = { onHand: 10, reserved: 4 };
  assert.equal(canReserve(item, 6), true);
  assert.equal(reserve(item, 6).reserved, 10);
});

test('canReserve rejects more than available', () => {
  const item = { onHand: 10, reserved: 4 };
  assert.equal(canReserve(item, 7), false);
  assert.throws(() => reserve(item, 7), /available 6/);
});

test('canReserve rejects non-positive requests', () => {
  const item = { onHand: 10, reserved: 4 };
  assert.equal(canReserve(item, 0), false);
  assert.equal(canReserve(item, -2), false);
});
