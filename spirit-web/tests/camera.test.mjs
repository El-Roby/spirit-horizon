import { test } from 'node:test';
import assert from 'node:assert/strict';
import { director, initial, shots } from '../public/camera.mjs';

function setup() {
  const calls = [];
  const states = [];
  const listeners = new Set();
  function emitMoveEnd() {
    for (const callback of [...listeners]) {
      listeners.delete(callback);
      callback();
    }
  }
  const map = {
    once: (event, callback) => listeners.add(callback),
    off: (event, callback) => listeners.delete(callback),
    stop: emitMoveEnd,
    flyTo: view => calls.push(['fly', view]),
    easeTo: view => calls.push(['ease', view]),
    jumpTo: view => calls.push(['jump', view])
  };
  return { emitMoveEnd, calls, states, camera: director(map, state => states.push(state)) };
}

test('approche puis révélation et fin de la séquence', () => {
  const { camera, calls, emitMoveEnd, states } = setup();
  camera.start(false, false);
  assert.equal(camera.active, true);
  assert.deepEqual(calls[0][1].center, shots(false)[0].center);
  emitMoveEnd();
  assert.equal(calls[1][0], 'ease');
  assert.equal(calls[1][1].bearing, 73);
  emitMoveEnd();
  assert.equal(camera.active, false);
  assert.deepEqual(states, [false, true, false]);
});

test('arrêt ou retour initial pendant l’approche sans déclencher la révélation', () => {
  const { camera, calls, emitMoveEnd } = setup();
  camera.start(false, false);
  camera.stop();
  emitMoveEnd();
  assert.equal(calls.length, 1);
  camera.start(false, false);
  camera.reset(false);
  emitMoveEnd();
  assert.deepEqual(calls.map(([action]) => action), ['fly', 'fly', 'fly']);
  assert.deepEqual(calls.at(-1)[1].center, initial.center);
  assert.equal(camera.active, false);
});

test('mouvement réduit et cadrage portrait', () => {
  const { camera, calls } = setup();
  camera.start(true, true);
  assert.equal(camera.active, false);
  assert.equal(calls[0][0], 'jump');
  assert(shots(true)[0].zoom < shots(false)[0].zoom);
  camera.reset(true);
  assert.deepEqual(calls[1], ['jump', initial]);
});
