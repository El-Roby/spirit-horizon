import { chargePoint, simulation, tripAt, waypoints } from './trip.mjs';

const ids = { route: 'demo-route', position: 'demo-position' };
const point = coordinates => ({ type: 'Point', coordinates });
const feature = (geometry, properties = {}) => ({ type: 'Feature', properties, geometry });
const collection = features => ({ type: 'FeatureCollection', features });
const empty = collection([]);

export function journey(map, display) {
  let state = 'idle';
  let elapsed = 0;
  let started = 0;
  let interval;
  let stopResolved = false;
  let charged = false;
  let startPercent = simulation.startPercent;

  function addLayers() {
    map.addSource(ids.route, { type: 'geojson', data: empty });
    map.addSource(ids.position, { type: 'geojson', data: empty });
    const geometry = type => ['==', ['geometry-type'], type];
    for (const [id, color, width] of [
      ['demo-route-edge', '#132e45', 8],
      ['demo-route-line', '#69eeff', 4.5]
    ]) {
      map.addLayer({
        id, type: 'line', source: ids.route, filter: geometry('LineString'),
        layout: { 'line-cap': 'round', 'line-join': 'round' },
        paint: { 'line-color': color, 'line-width': width }
      });
    }
    map.addLayer({
      id: 'demo-route-ends', type: 'circle', source: ids.route, filter: geometry('Point'),
      paint: {
        'circle-radius': ['case', ['has', 'charge'], 7, 5],
        'circle-color': ['case', ['has', 'charge'], '#a8fa77', '#14354a'],
        'circle-stroke-color': '#14354a',
        'circle-stroke-width': 2
      }
    });
    map.addLayer({
      id: 'demo-vehicle', type: 'circle', source: ids.position,
      paint: { 'circle-radius': 7, 'circle-color': '#92f8ff', 'circle-stroke-color': '#14354a', 'circle-stroke-width': 3 }
    });
  }

  function draw() {
    const current = tripAt(elapsed, charged, startPercent);
    map.getSource(ids.position).setData(feature(point(current.point)));
    display(state, current);
  }

  function tick() {
    elapsed = Math.min(simulation.durationMs, performance.now() - started);
    if (!stopResolved && elapsed >= simulation.chargeAtMs) {
      elapsed = simulation.chargeAtMs;
      clearInterval(interval);
      state = 'charging';
    } else if (elapsed === simulation.durationMs) {
      clearInterval(interval);
      state = 'finished';
    }
    draw();
  }

  function play() {
    started = performance.now() - elapsed;
    state = 'playing';
    draw();
    interval = setInterval(tick, 250);
  }

  function pause() {
    if (state !== 'playing') return;
    tick();
    clearInterval(interval);
    if (state !== 'playing') return;
    state = 'paused';
    draw();
  }

  function toggle({ portrait, reduced, departure }) {
    if (state === 'playing') return pause();
    if (state === 'paused') return play();
    if (state === 'charging') return finishStop(true);

    elapsed = 0;
    stopResolved = charged = false;
    startPercent = departure;
    map.getSource(ids.route).setData(collection([
      feature({ type: 'LineString', coordinates: waypoints }),
      feature(point(waypoints[0])),
      feature(point(waypoints.at(-1))),
      feature(point(chargePoint), { charge: true })
    ]));
    const bounds = new maplibregl.LngLatBounds();
    for (const coordinate of waypoints) bounds.extend(coordinate);
    map.fitBounds(bounds, {
      padding: portrait ? { top: 85, bottom: 120, left: 32, right: 55 } :
        { top: 45, bottom: 48, left: 70, right: 75 },
      bearing: -24,
      pitch: 48,
      maxZoom: 12.8,
      duration: reduced ? 0 : 1100
    });
    play();
  }

  function finishStop(acceptCharge) {
    if (state !== 'charging') return;
    stopResolved = true;
    charged = acceptCharge;
    play();
  }

  function reset() {
    if (state === 'idle') return;
    clearInterval(interval);
    state = 'idle';
    map.getSource(ids.route).setData(empty);
    map.getSource(ids.position).setData(empty);
    display(state, tripAt(0, false, startPercent));
  }

  return { addLayers, toggle, pause, reset, finishStop };
}
