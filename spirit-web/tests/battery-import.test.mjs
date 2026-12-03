import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readBatteryImport } from '../public/battery-import.mjs';

const now = 1795089000000;
const link = (soc, at = now) => '#spirit=vgate&soc=' + soc + '&at=' + at;

test('accepts a recent Vgate snapshot with half-percent resolution', () => {
  assert.deepEqual(readBatteryImport(link('60.5'), now), { battery: 60.5, measuredAt: now });
  assert.equal(readBatteryImport(link('0.0'), now).battery, 0);
  assert.equal(readBatteryImport(link('100'), now).battery, 100);
});

test('rejects invalid, expired and future snapshots', () => {
  for (const hash of [link('101'), link('60.1'), link(''),
    link('60', now - 120001), link('60', now + 5001), '#soc=60']) {
    assert.equal(readBatteryImport(hash, now), null);
  }
});
