import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readLiveSample, locateNextStop } from '../public/live-route.mjs';

const now = 1700000000000;
const sample = {battery:20, latitude:46, longitude:6, batteryAt:now, positionAt:now, accuracy:9};
const leg = (from, to) => ({km:100, geometry:{type:'LineString',coordinates:[from,to]}});

test('recognizes a recent and precise telemetry pair', () => {
  assert.deepEqual(readLiveSample(sample, now), {battery:20, point:[6,46]});
  assert.equal(readLiveSample({...sample, batteryAt:now - 19000}, now), null);
  assert.equal(readLiveSample({...sample, positionAt:now - 26000}, now), null);
  assert.equal(readLiveSample({...sample, accuracy:200}, now), null);
});

test('finds the next stop and converts projection to routed distance', () => {
  const legs = [leg([6,46],[7,46]), leg([7,46],[8,46]), leg([8,46],[9,46])];
  const atFirst = locateNextStop(legs, 2, [6.5,46]);
  assert.equal(atFirst.next, 0);
  assert.equal(atFirst.remainingKm, 50);
  assert.equal(locateNextStop(legs, 2, [7.5,46]).next, 1);
  assert.equal(locateNextStop(legs, 2, [8.5,46]).next, null);
  assert.equal(locateNextStop(legs, 2, [8.5,46.5]), null);
});

test('estime la consommation sur une progression GPS continue et repart après une recharge', async () => {
  const { observeConsumption } = await import('../public/live-route.mjs');
  const at = 1_000_000;
  const anchor = observeConsumption(undefined, { battery: 70, point: [6, 46], at },
    { index: 0, remainingKm: 50 }, 70).anchor;
  const short = observeConsumption(anchor, { battery: 68, point: [6.04, 46], at: at + 60_000 },
    { index: 0, remainingKm: 45 }, 70);
  assert.equal(short.anchor, anchor);
  assert.equal(short.observed, undefined);
  const long = observeConsumption(anchor, { battery: 64, point: [6.2, 46], at: at + 600_000 },
    { index: 0, remainingKm: 30 }, 70);
  assert.equal(long.observed, 21);
  const charged = observeConsumption(long.anchor, { battery: 82, point: [6.2, 46], at: at + 660_000 },
    { index: 0, remainingKm: 30 }, 70);
  assert.equal(charged.anchor.battery, 82);
  assert.equal(charged.observed, undefined);
});
