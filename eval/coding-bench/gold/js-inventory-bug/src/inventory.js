function availableQuantity(item) {
  return item.onHand - item.reserved;
}

function canReserve(item, requested) {
  if (requested <= 0) {
    return false;
  }
  return availableQuantity(item) >= requested;
}

function reserve(item, requested) {
  if (!canReserve(item, requested)) {
    throw new Error(
      `cannot reserve ${requested}, available ${availableQuantity(item)}`
    );
  }
  return { ...item, reserved: item.reserved + requested };
}

module.exports = { availableQuantity, canReserve, reserve };
