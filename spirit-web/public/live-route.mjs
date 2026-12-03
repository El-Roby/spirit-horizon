const longitudeScale = latitude => 111.32 * Math.cos(latitude * Math.PI / 180);
export const distanceBetween = (a, b) =>
  Math.hypot((a[0] - b[0]) * longitudeScale((a[1] + b[1]) / 2), (a[1] - b[1]) * 111.32);

export function readLiveSample(sample, now = Date.now()) {
  if (!sample || ![sample.battery, sample.batteryAt, sample.latitude, sample.longitude,
    sample.positionAt, sample.accuracy].every(Number.isFinite)) return null;
  const { battery, batteryAt, latitude, longitude, positionAt, accuracy } = sample;
  if (battery < 0 || battery > 100 || Math.abs(latitude) > 90 || Math.abs(longitude) > 180 ||
      accuracy <= 0 || accuracy > 100 || now - batteryAt > 18000 || now - positionAt > 25000 ||
      batteryAt > now + 5000 || positionAt > now + 5000) return null;
  return { battery, ...(sample.batterySource === 'sync' ? { batterySource: 'sync' } : {}), point: [longitude, latitude] };
}

export function locateNextStop(legs, numberOfStops, point, maxOffset = 1) {
  let best;
  const scaleX = longitudeScale(point[1]);
  for (const [index, leg] of legs.entries()) {
    const coordinates = leg.geometry.coordinates;
    let covered = 0;
    let closest;
    for (let i = 1; i < coordinates.length; i++) {
      const [a, b] = [coordinates[i - 1], coordinates[i]];
      const x = (a[0] - point[0]) * scaleX;
      const y = (a[1] - point[1]) * 111.32;
      const dx = (b[0] - a[0]) * scaleX;
      const dy = (b[1] - a[1]) * 111.32;
      const length = Math.hypot(dx, dy);
      if (!length) continue;
      const t = Math.max(0, Math.min(1, -(x * dx + y * dy) / (length * length)));
      const offset = Math.hypot(x + dx * t, y + dy * t);
      if (!closest || offset < closest.offset) closest = { offset, distance: covered + length * t };
      covered += length;
    }
    if (covered && closest && (!best || closest.offset + 0.015 < best.offset)) {
      best = { index, offset: closest.offset, remainingKm: leg.km * (1 - closest.distance / covered) };
    }
  }
  if (!best || best.offset > maxOffset) return null;
  return { ...best, next: best.index < numberOfStops ? best.index : null };
}

// Learn only from a continuous, forward-moving stretch of the same route leg.
export function observeConsumption(anchor, sample, progress, capacity) {
  const next = { battery: sample.battery, point: sample.point, at: sample.at,
    remaining: progress.remainingKm, leg: progress.index };
  if (!anchor || next.leg !== anchor.leg || next.battery > anchor.battery + 0.5 ||
      next.remaining > anchor.remaining + 0.5 || next.at - anchor.at > 45 * 60_000) {
    return { anchor: next };
  }
  const km = anchor.remaining - next.remaining;
  const drop = anchor.battery - next.battery;
  if (km < 15) return { anchor };
  if (drop < 3 || distanceBetween(next.point, anchor.point) < 3) return { anchor: next };
  const observed = drop * capacity / km;
  return { anchor: next, observed: observed >= 10 && observed <= 50 ? observed : undefined };
}
