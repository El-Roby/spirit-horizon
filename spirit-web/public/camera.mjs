export const initial = { center: [6.87, 45.92], zoom: 10.4, pitch: 70, bearing: -24 };

export function shots(compact) {
  return [
    { center: [6.86, 45.84], zoom: compact ? 11.65 : 12, pitch: 77, bearing: 32, duration: 5000 },
    { center: [6.88, 45.835], zoom: compact ? 11.8 : 12.2, pitch: 78, bearing: 73, duration: 6500 }
  ];
}

export function director(map, update) {
  let next = null;
  let active = false;

  function stop() {
    if (next) map.off('moveend', next);
    next = null;
    active = false;
    map.stop();
    update(false);
  }

  function start(compact, reduced) {
    stop();
    const [approach, traverse] = shots(compact);
    if (reduced) {
      map.jumpTo(approach);
      return;
    }
    active = true;
    update(true);

    function finish() {
      next = null;
      active = false;
      update(false);
    }

    function reveal() {
      next = finish;
      map.once('moveend', next);
      map.easeTo({ ...traverse, easing: t => t * t * (3 - 2 * t) });
    }

    next = reveal;
    map.once('moveend', next);
    map.flyTo({ ...approach, curve: 1.16 });
  }

  function reset(reduced) {
    stop();
    if (reduced) map.jumpTo(initial);
    else map.flyTo({ ...initial, duration: 2400 });
  }

  return { start, stop, reset, get active() { return active; } };
}
