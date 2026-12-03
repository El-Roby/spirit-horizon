import { test } from 'node:test';
import assert from 'node:assert/strict';
import { simulation, totalKm, tripAt, waypoints } from '../public/trip.mjs';

test('démarre aux Houches avec la distance entière et 87 %', () => {
  const start = tripAt(0);
  assert.deepEqual(start.point, waypoints[0]);
  assert.equal(start.batteryPercent, 87);
  assert(totalKm > 14 && totalKm < 15);
  assert.equal(start.remainingKm, totalKm);
});

test('à mi-parcours, la distance et la batterie diminuent et la prévision reste stable', () => {
  const start = tripAt(0);
  const mid = tripAt(simulation.durationMs / 2);
  assert.equal(mid.remainingKm, totalKm / 2);
  assert.equal(mid.arrivalPercent, start.arrivalPercent);
  assert(mid.batteryPercent < start.batteryPercent);
  assert(mid.batteryPercent > mid.arrivalPercent);
  assert(mid.point[1] > waypoints[0][1] && mid.point[1] < waypoints.at(-1)[1]);
});

test('arrivée à Argentière et bornes temporelles', () => {
  const end = tripAt(simulation.durationMs);
  assert.deepEqual(end.point, waypoints.at(-1));
  assert.equal(end.remainingKm, 0);
  assert.equal(end.batteryPercent, end.arrivalPercent);
  assert.equal(Math.round(end.arrivalPercent), 84);
  assert.deepEqual(tripAt(1e6), end);
  assert.deepEqual(tripAt(-1), tripAt(0));
});

test('l’arrêt facultatif ajoute 8 kWh et estime une arrivée à 93 %', () => {
  const before = tripAt(simulation.chargeAtMs);
  const after = tripAt(simulation.chargeAtMs, true);
  assert.equal(after.remainingKm, before.remainingKm);
  assert.equal(Math.round(after.arrivalPercent), 93);
  assert.equal(Math.round(before.arrivalPercent), 84);
  assert.equal(Math.round((after.batteryPercent - before.batteryPercent) * 88 / 100), 8);
});

test('un départ à 12 % passe sous la réserve sans recharge et la dépasse avec recharge', () => {
  const low = tripAt(simulation.durationMs, false, 12);
  const charged = tripAt(simulation.durationMs, true, 12);
  assert.equal(Math.round(low.arrivalPercent), 9);
  assert.equal(Math.round(charged.arrivalPercent), 18);
  assert(low.arrivalPercent < simulation.reservePercent);
  assert(charged.arrivalPercent >= simulation.reservePercent);
});
