import assert from 'node:assert/strict';
import { test } from 'node:test';
import { chargeOption, chargeTime, compareStop, estimate, isFastStation, parseNetworks, spiritProfile } from '../public/planner-api.mjs';

function leg(km, minutes) {
  return { km, minutes, geometry: { type: 'LineString', coordinates: [[6.8, 45.9], [6.9, 45.95]] } };
}

test('energy follows the road distance and preserves a shortfall', () => {
  assert.equal(estimate(12, 0, 17.6), 12);
  assert.equal(estimate(12, 20, 17.6), 8);
  assert.equal(estimate(2, 20, 17.6), -2);
});

test('compares the routed legs and the post-charge arrival', () => {
  const result = compareStop({ battery: 12, consumption: 17.6, direct: leg(20, 40),
    first: leg(10, 21), second: leg(11, 22) });
  assert.equal(result.atStation, 10);
  assert.equal(result.extraKm, 1);
  assert.equal(result.extraMinutes, 3);
  assert(result.arrival >= 10 && result.arrival < 10.12);
  assert.equal(result.chargeKwh, 2);
  assert.equal(result.geometry.coordinates.length, 2);
});

test('rejects a station beyond the estimated range', () => {
  assert.equal(compareStop({ battery: 1, consumption: 17.6, direct: leg(20, 40),
    first: leg(10, 21), second: leg(11, 22) }), null);
});

test('proposes no recharge when the reserve is already sufficient', () => {
  const result = compareStop({ battery: 99, consumption: 17.6, direct: leg(20, 40),
    first: leg(1, 2), second: leg(10, 21) });
  assert.equal(result.chargeKwh, 0);
  assert.equal(result.arrival, 96.8);
});


test('Annemasse example: plans about 20.5 kWh to reach 10 percent', () => {
  const result = compareStop({ battery: 12, consumption: 17.4, direct: leg(126.8, 97),
    first: leg(4.8, 8), second: leg(122.7, 91) });
  assert.equal(result.chargeKwh, 20.5);
  assert(result.arrival >= 10);
  assert(result.meetsReserve);
});

test('reports when a single full charge cannot preserve the reserve', () => {
  const result = compareStop({ battery: 12, consumption: 17.4, direct: leg(540, 400),
    first: leg(10, 21), second: leg(530, 379) });
  assert(!result.meetsReserve);
  assert(result.arrival < 10);
});

test('estimates a range for the Montpellier stop and slows after 80 percent', () => {
  const station = { plug: 'CCS', power: 300 };
  const timing = chargeTime({ atStation: 44, chargeKwh: 35.4, station });
  assert.deepEqual(timing, { fast: 20, slow: 32 });
  assert(chargeTime({ atStation: 80, chargeKwh: 15, station }).slow >
    chargeTime({ atStation: 20, chargeKwh: 15, station }).slow);
});

test('handles missing station power and slower Type 2 charging', () => {
  assert.equal(chargeTime({ atStation: 40, chargeKwh: 10, station: { plug: 'CCS' } }), null);
  assert.deepEqual(chargeTime({ atStation: 40, chargeKwh: 11, station: { plug: 'Type 2', power: 22 } }),
    { fast: 60, slow: 83 });
});

test('chains reachable stations and respects a custom arrival reserve', async () => {
  const direct = leg(810, 480);
  const plan = { direct, start: {coordinates:[6.8,45.9]}, end: {coordinates:[6.9,45.95]},
    battery: 40, consumption: 22, reserve: 15 };
  const legs = [[130,680], [305,375], [280,95]];
  let step = 0;
  const lookup = ({ direct, battery, consumption, reserve, seen }) => {
    assert.equal(seen.size, step);
    const [firstKm, secondKm] = legs[step];
    const first = leg(firstKm, firstKm);
    const second = leg(secondKm, secondKm);
    const station = { point:[6.8 + step * 0.01, 45.91], plug:'CCS', power:150 };
    step += 1;
    return [{ ...compareStop({battery, consumption, reserve, direct, first, second}),
      first, second, station }];
  };
  const stop = await chargeOption(plan, lookup);
  assert.equal(stop.stops.length, 3);
  assert.equal(stop.geometry.coordinates.length, 4);
  assert.equal(stop.km, 810);
  assert(stop.arrival >= 15);
  assert(stop.stops.every(item => item.atStation > 0 && item.atDeparture <= 100));
});

test('withholds an incomplete option when no reachable onward station is found', async () => {
  const plan = { direct:leg(800,450), start:{coordinates:[6.8,45.9]}, end:{coordinates:[6.9,45.95]},
    battery:40, consumption:22, reserve:15 };
  const first = leg(130,80);
  const second = leg(670,370);
  const result = await chargeOption(plan, ({seen, direct, battery, consumption, reserve}) => seen.size ? [] :
    [{ ...compareStop({direct,battery,consumption,reserve,first,second}), first, second,
      station:{point:[6.85,45.91],plug:'CCS',power:150} }]);
  assert.equal(result, null);
});

test('excludes Type 2, slow CCS and stations with unknown power', () => {
  assert(isFastStation({plug:'CCS', power:50}));
  assert(!isFastStation({plug:'CCS', power:49}));
  assert(!isFastStation({plug:'Type 2', power:22}));
  assert(!isFastStation({plug:'CCS'}));
  assert.deepEqual(parseNetworks('IONITY, Tesla; Shell, ionity, Réseau Exemple'),
    ['ionity','tesla','shell','reseau exemple']);
});

test('keeps the chosen first station and rebuilds the rest of the route', async () => {
  const direct = leg(600, 420);
  const plan = { direct, start: {coordinates:[6.8,45.9]}, end: {coordinates:[6.9,45.95]},
    battery: 40, consumption: 22, reserve: 15 };
  const first = leg(95, 60);
  const second = leg(508, 365);
  const selected = { ...compareStop({ ...plan, first, second }), first, second,
    station:{point:[6.82,45.91], name:'Arrêt choisi', plug:'CCS', power:150} };
  const result = await chargeOption(plan, ({ start, direct, battery, consumption, reserve, seen }) => {
    assert.deepEqual(start, selected.station.point);
    assert(seen.has(start.join(',')));
    const first = leg(260, 180);
    const second = leg(250, 186);
    return [{ ...compareStop({ direct, battery, consumption, reserve, first, second }), first, second,
      station:{point:[6.87,45.93], name:'Deuxième borne', plug:'CCS', power:180} }];
  }, selected);
  assert.equal(result.stops[0].station.name, 'Arrêt choisi');
  assert.equal(result.stops[1].station.name, 'Deuxième borne');
  assert(result.arrival >= 15);
});

test('the Standard Range profile models the travel rhythm reported for Spirit', () => {
  assert.equal(spiritProfile.capacity, 70);
  assert(Math.abs(estimate(100, 300, 20, spiritProfile.capacity) - 14.3) < 0.1);
  assert.equal(estimate(80, 227.5, 20, spiritProfile.capacity), 15);
  assert.deepEqual(chargeTime({atStation:15, chargeKwh:45.5,
    station:{plug:'CCS',power:150}, usableKwh:spiritProfile.capacity}), {fast:35, slow:48});
});
