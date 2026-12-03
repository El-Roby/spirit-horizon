/* global map, guidanceRoute, guidanceActive, metersBetween, placeOverlays */
/* Spirit Horizon — carte de virage (V0.39)
 *  - spiritManeuver(json) : prochaine manœuvre envoyée par CarGuidance
 *    {meters, at, type, modifier, text, exit, ref, destinations, lanes:[{indications, valid}], expand, eta}
 *  - Carte compacte (flèche, distance, consigne) ; agrandie à l'approche (panneau bleu, numéro de sortie, voies).
 *  - Pendant une manœuvre agrandie, la tuile Spirit se masque ; elle revient 5 s après.
 *  - Voies sur la route : bande d'autoroute, et à l'approche d'une manœuvre avec voies connues,
 *    séparations des voies et voie(s) à prendre éclairées. C'est une approximation : OSM donne le
 *    nombre et la direction des voies, pas leur tracé exact (largeur supposée 3,5 m). */
(() => {
  const LANE_M = 3.5;
  const APPROACH_M = 700;
  let tuckTimer = null;
  let cumulative = null;
  let cumulativeKey = null;

  /* ---------- Flèches ---------- */
  function angleOf(modifier) {
    switch (modifier) {
      case 'slight right': return 40;
      case 'right': return 90;
      case 'sharp right': return 135;
      case 'slight left': return -40;
      case 'left': return -90;
      case 'sharp left': return -135;
      default: return 0;
    }
  }
  function arrowPath(angle) {
    // Tige depuis le bas, puis branche orientée selon l'angle ; pointe de flèche au bout.
    const rad = angle * Math.PI / 180;
    const len = 24;
    const bx = 32, by = 30;
    const ex = bx + Math.sin(rad) * len, ey = by - Math.cos(rad) * len;
    const head = 9;
    const l = rad - 2.5, r = rad + 2.5;
    return `M32 60V${by}L${ex.toFixed(1)} ${ey.toFixed(1)}` +
      `M${(ex + Math.sin(l) * head).toFixed(1)} ${(ey - Math.cos(l) * head).toFixed(1)}L${ex.toFixed(1)} ${ey.toFixed(1)}` +
      `L${(ex + Math.sin(r) * head).toFixed(1)} ${(ey - Math.cos(r) * head).toFixed(1)}`;
  }
  function iconFor(m) {
    if (m.modifier === 'uturn') return '<path d="M42 60V26a12 12 0 0 0-24 0v8M10 28l8 8 8-8" stroke="#fff" stroke-width="7" fill="none" stroke-linecap="round" stroke-linejoin="round"/>';
    if (/roundabout|rotary/.test(m.type)) {
      return '<circle cx="32" cy="30" r="11" stroke="#fff" stroke-width="6" fill="none"/>' +
        `<path d="${arrowPath(angleOf(m.modifier) || 0)}" stroke="#fff" stroke-width="6" fill="none" stroke-linecap="round" stroke-linejoin="round" transform="translate(0 -4)"/>`;
    }
    if (m.type === 'arrive') return '<path d="M20 60V8l26 10-26 10" stroke="#fff" stroke-width="6" fill="none" stroke-linecap="round" stroke-linejoin="round"/>';
    const main = /ramp|fork/.test(m.type) ?
      `<path d="M${angleOf(m.modifier) > 0 ? 18 : 46} 60V8" stroke="#7d97a8" stroke-width="5" stroke-linecap="round"/>` : '';
    return main + `<path d="${arrowPath(angleOf(m.modifier))}" stroke="#fff" stroke-width="7" fill="none" stroke-linecap="round" stroke-linejoin="round"/>`;
  }
  function laneSvg(lane) {
    const indication = (lane.indications ?? ['straight']).find(i => i !== 'none') ?? 'straight';
    const angle = indication === 'straight' ? 0 : angleOf(indication);
    const color = lane.valid ? '#ffffff' : '#5f7686';
    const body = indication === 'uturn' ?
      '<path d="M40 60V30a10 10 0 0 0-20 0v6M12 30l8 8 8-8" stroke-width="6"/>' :
      `<path d="${arrowPath(angle)}" stroke-width="6"/>`;
    return `<svg viewBox="0 0 64 64" fill="none" stroke="${color}" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${body}</svg>`;
  }

  /* ---------- Textes ---------- */
  function distanceText(meters) {
    if (!Number.isFinite(meters)) return '';
    if (meters >= 1000) return (meters / 1000).toLocaleString('fr-FR', {maximumFractionDigits: 1}) + ' km';
    return (meters < 100 ? Math.round(meters / 10) * 10 : Math.round(meters / 50) * 50) + ' m';
  }
  function destinationsOf(text) {
    if (!text) return [];
    const list = text.includes(':') ? text.slice(text.indexOf(':') + 1) : text;
    return list.split(',').map(s => s.trim()).filter(Boolean);
  }
  const escape = value => String(value).replace(/[&<>"']/g, c => ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'})[c]);

  /* ---------- Voies sur la route ---------- */
  function px(meters, lat) {
    // largeur en pixels à chaque zoom (tuiles de 512 px)
    const k = meters / (78271.517 * Math.cos(lat * Math.PI / 180));
    return ['interpolate', ['exponential', 2], ['zoom'], 12, k * 4096, 22, k * 4194304];
  }
  function routeCumulative() {
    const line = guidanceRoute;
    if (!Array.isArray(line) || line.length < 2) return null;
    const key = line.length + ':' + line[0] + ':' + line[line.length - 1];
    if (key !== cumulativeKey) {
      cumulative = [0];
      for (let i = 1; i < line.length; i++) cumulative.push(cumulative[i - 1] + metersBetween(line[i - 1], line[i]));
      cumulativeKey = key;
    }
    return cumulative;
  }
  function sliceBefore(at, length) {
    const cum = routeCumulative();
    if (!cum) return null;
    const out = guidanceRoute.filter((_, i) => cum[i] >= at - length && cum[i] <= at + 20);
    return out.length > 1 ? out : null;
  }
  // V0.50 : voies redessinées seulement quand la manœuvre change (plus à chaque position).
  let lanesKey = null;
  function clearLanes() {
    if (lanesKey === '') return;
    const src = map.getSource('spirit-lanes');
    if (src) { src.setData({type: 'FeatureCollection', features: []}); lanesKey = ''; }
  }
  function drawLanes(m) {
    const key = m.at + '|' + JSON.stringify(m.lanes) + '|' + (guidanceRoute?.length ?? 0);
    if (key === lanesKey) return;
    const src = map.getSource('spirit-lanes');
    const lanes = m.lanes;
    if (!src || !Array.isArray(lanes) || lanes.length < 2 || !Number.isFinite(m.at)) return clearLanes();
    const line = sliceBefore(m.at, APPROACH_M);
    if (!line) return clearLanes();
    const n = lanes.length;
    const lat = line[0][1];
    const valid = lanes.map((l, i) => l.valid ? i : -1).filter(i => i >= 0);
    if (!valid.length) return clearLanes();
    const center = (valid[0] + valid[valid.length - 1]) / 2 - (n - 1) / 2;
    src.setData({type: 'Feature', properties: {}, geometry: {type: 'LineString', coordinates: line}});
    lanesKey = key;
    for (let d = 1; d <= 5; d++) {
      const id = 'spirit-lane-div-' + d;
      const show = d < n;
      map.setLayoutProperty(id, 'visibility', show ? 'visible' : 'none');
      if (show) map.setPaintProperty(id, 'line-offset', px((d - n / 2) * LANE_M, lat));
    }
    map.setPaintProperty('spirit-lane-road', 'line-width', px(n * LANE_M + 1.5, lat));
    map.setPaintProperty('spirit-lane-pick', 'line-width', px(valid.length * LANE_M - 0.8, lat));
    map.setPaintProperty('spirit-lane-pick', 'line-offset', px(center * LANE_M, lat));
  }

  /* ---------- Carte de virage ---------- */
  // Le SVG n'est réécrit que s'il change (la carte est mise à jour à chaque position).
  function setHtml(selector, html) {
    const el = document.querySelector(selector);
    if (el.dataset.html !== html) { el.innerHTML = html; el.dataset.html = html; }
  }
  window.spiritManeuver = m => {
    const card = document.querySelector('#guidance');
    const tile = document.querySelector('#vehicle');
    if (!m || typeof m !== 'object') {
      delete card.dataset.maneuver;
      window.spiritCloseUp = false;
      card.classList.remove('expanded');
      tile.classList.remove('tucked');
      if (map.getSource('spirit-lanes')) clearLanes();
      document.querySelector('#st-eta-box').hidden = true;
      placeOverlays();
      return;
    }
    card.dataset.maneuver = '1';
    setHtml('#turn-icon', iconFor(m));
    document.querySelector('#turn-dist').textContent = distanceText(m.meters);
    document.querySelector('#turn-text').textContent = m.text ?? '';
    const dests = destinationsOf(m.destinations);
    document.querySelector('#turn-dest').textContent = dests[dests.length - 1] ?? m.text ?? '';
    document.querySelector('#turn-dest-more').textContent = dests.slice(0, -1).slice(0, 3).join(' · ');
    const exit = document.querySelector('#turn-exit');
    exit.hidden = !(m.exit && m.type === 'off ramp');
    exit.textContent = 'Sortie ' + (m.exit ?? '');
    const lanesBox = document.querySelector('#turn-lanes');
    const lanes = Array.isArray(m.lanes) && m.lanes.length > 1 ? m.lanes : null;
    lanesBox.hidden = !lanes || !m.expand;
    setHtml('#turn-lanes', lanes ? lanes.map(laneSvg).join('') : '');
    const expanded = Boolean(m.expand) && (dests.length > 0 || lanes);
    card.classList.toggle('expanded', expanded && dests.length > 0);

    // Spirit se masque pendant la manœuvre, revient 5 s après.
    if (expanded) {
      clearTimeout(tuckTimer);
      tuckTimer = null;
      tile.classList.add('tucked');
    } else if (tile.classList.contains('tucked') && !tuckTimer) {
      tuckTimer = setTimeout(() => { tile.classList.remove('tucked'); tuckTimer = null; }, 5000);
    }

    const eta = document.querySelector('#st-eta-box');
    eta.hidden = !m.eta;
    if (m.eta) document.querySelector('#st-eta').textContent = m.eta;

    window.spiritCloseUp = Boolean(expanded && lanes && guidanceActive);
    if (map.getSource('spirit-lanes')) {
      if (expanded && lanes && guidanceActive) drawLanes(m); else clearLanes();
    }
    placeOverlays();
  };

  map.on('load', () => {
    // Bande d'autoroute lisible en vue rapprochée (toujours), sous le tracé.
    const source = map.getStyle().layers.find(l => l['source-layer'] === 'transportation')?.source;
    if (source) {
      map.addLayer({id: 'spirit-motorway-band', type: 'line', source, 'source-layer': 'transportation', minzoom: 14,
        filter: ['all', ['==', ['get', 'class'], 'motorway'], ['!=', ['get', 'ramp'], 1]],
        layout: {'line-join': 'round'},
        paint: {'line-color': '#33475c', 'line-width': px(9, 46), 'line-opacity': 0.95}}, 'spirit-route-glow');
      map.addLayer({id: 'spirit-motorway-edge', type: 'line', source, 'source-layer': 'transportation', minzoom: 14,
        filter: ['all', ['==', ['get', 'class'], 'motorway'], ['!=', ['get', 'ramp'], 1]],
        paint: {'line-color': '#e9f2fb', 'line-opacity': 0.5, 'line-width': 1.2, 'line-gap-width': px(8.6, 46)}},
        'spirit-route-glow');
    }
    // Voies à l'approche d'une manœuvre.
    map.addSource('spirit-lanes', {type: 'geojson', data: {type: 'FeatureCollection', features: []}});
    map.addLayer({id: 'spirit-lane-road', type: 'line', source: 'spirit-lanes',
      layout: {'line-join': 'round'}, paint: {'line-color': '#33475c', 'line-width': 20}}, 'spirit-car');
    map.addLayer({id: 'spirit-lane-pick', type: 'line', source: 'spirit-lanes',
      layout: {'line-join': 'round', 'line-cap': 'round'},
      paint: {'line-color': '#75e9ff', 'line-opacity': 0.85, 'line-width': 8}}, 'spirit-car');
    for (let d = 1; d <= 5; d++) {
      map.addLayer({id: 'spirit-lane-div-' + d, type: 'line', source: 'spirit-lanes',
        layout: {'line-join': 'round', visibility: 'none'},
        paint: {'line-color': '#e3eef8', 'line-opacity': 0.8, 'line-width': 1.6, 'line-dasharray': [3, 4]}}, 'spirit-car');
    }
  });
})();
