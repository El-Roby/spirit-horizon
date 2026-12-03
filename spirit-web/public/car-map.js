/* global maplibregl */
/* Spirit Horizon — carte de la surface voiture (V0.36)
 * Nouveautés : style nuit, Spirit (Mach-E vue de dessus) à la place du point,
 * caméra de guidage rapprochée et orientée, POI masqués en guidage,
 * prise en compte de la zone visible (vue partagée AARE) pendant le guidage. */
const state = document.querySelector('#state');
const station = document.querySelector('#station');
const map = new maplibregl.Map({
  container: 'map',
  style: 'https://tiles.openfreemap.org/styles/liberty',
  center: [6.86, 45.91], zoom: 10, pitch: 46, bearing: 0, interactive: false, maxPitch: 70,
  attributionControl: false // crédits affichés en petit dans #credits (obligatoires : ODbL, OpenFreeMap, Terrain Tiles)
});
let plan;
let showEstimate = true;
let previousRoute;
let area;
let guidanceRoute;
let vehicle;
let drawnRoute;
let drawnStop;
let manualPanUntil = 0;
let freeCameraStarted = false;
let heading = null;
let guidanceActive = false;
let styleReady = false;
let overviewInGuidance = false; // bouton « Vue trajet » pendant le guidage

/* ---------- Zone visible (plein écran ou vue partagée) ---------- */
function areaPadding() {
  const {clientWidth: w, clientHeight: h} = map.getContainer();
  return area ? {left: area[0], top: area[1],
    right: Math.max(0, w - area[2]), bottom: Math.max(0, h - area[3])} :
    {left: 0, top: 0, right: 0, bottom: 0};
}
// En guidage, Spirit est placée dans le tiers bas de la zone visible.
function guidancePadding() {
  const p = areaPadding();
  const {clientHeight: h} = map.getContainer();
  const visible = h - p.top - p.bottom;
  return {...p, top: p.top + Math.round(visible * 0.42)};
}
function placeOverlays() {
  const p = areaPadding();
  const left = p.left + 12;
  const right = p.right + 12;
  const card = document.querySelector('#guidance');
  card.style.left = left + 'px';
  card.style.top = (p.top + 12) + 'px';
  const tile = document.querySelector('#vehicle');
  tile.style.left = left + 'px';
  const compactBanner = document.body.classList.contains('compact') &&
    !card.classList.contains('expanded') && document.querySelector('#turn-lanes').hidden;
  card.style.bottom = compactBanner ? (p.bottom + 12) + 'px' : '';
  if (compactBanner) card.style.top = 'auto';
  tile.style.top = (p.top + (guidanceActive && !card.hidden && !compactBanner ? 12 + card.offsetHeight + 10 : 12)) + 'px';
  const speed = document.querySelector('#speed-box');
  speed.style.right = right + 'px';
  speed.style.top = (p.top + 12) + 'px';
  station.style.left = left + 'px';
  station.style.right = right + 'px';
  station.style.bottom = (p.bottom + 22) + 'px';
  const halo = document.querySelector('#halo-badge');
  halo.style.left = left + 'px';
  halo.style.bottom = (p.bottom + 22 + (station.hidden ? 0 : station.offsetHeight + 10)) + 'px';
  const credits = document.querySelector('#credits');
  credits.style.right = (p.right + 6) + 'px';
  credits.style.bottom = (p.bottom + 4) + 'px';
}

// Chiffres du bas : km, % à l'arrivée, heure (heure fournie par le natif via spiritManeuver).
function setStationFigures(km, soc) {
  document.querySelector('#st-km').textContent = Number.isFinite(km) ?
    km.toLocaleString('fr-FR', {maximumFractionDigits: km < 10 ? 1 : 0}) : '—';
  document.querySelector('#st-soc').textContent = Number.isFinite(soc) ?
    (soc < 0 ? 'hors autonomie' : Math.round(soc) + ' %') : '—';
}

/* ---------- Cap de Spirit ---------- */
function bearingBetween(a, b) {
  const rad = Math.PI / 180;
  const y = Math.sin((b[0] - a[0]) * rad) * Math.cos(b[1] * rad);
  const x = Math.cos(a[1] * rad) * Math.sin(b[1] * rad) -
    Math.sin(a[1] * rad) * Math.cos(b[1] * rad) * Math.cos((b[0] - a[0]) * rad);
  return (Math.atan2(y, x) / rad + 360) % 360;
}
function metersBetween(a, b) {
  const rad = Math.PI / 180;
  const dx = (b[0] - a[0]) * rad * Math.cos((a[1] + b[1]) / 2 * rad);
  const dy = (b[1] - a[1]) * rad;
  return Math.hypot(dx, dy) * 6371000;
}
/* ---------- Position sur le tracé (V0.50) ----------
 * Recherche limitée autour de la dernière position connue (au lieu de tout le tracé à chaque
 * position GPS). Partagée avec road-info.js et maneuver.js. */
let routeCum = null;      // distances cumulées (m) du tracé de guidage
let routeCumOf = null;
let routeCursor = null;   // index du dernier segment trouvé
let lastMatch = null;     // {point, result} : évite de refaire la même recherche
function routeCumulative() {
  const line = guidanceRoute;
  if (!Array.isArray(line) || line.length < 2) return null;
  if (routeCumOf !== line) {
    routeCum = [0];
    for (let i = 1; i < line.length; i++) routeCum.push(routeCum[i - 1] + metersBetween(line[i - 1], line[i]));
    routeCumOf = line;
    routeCursor = null;
    lastMatch = null;
  }
  return routeCum;
}
function matchRoute(point) {
  const cum = routeCumulative();
  if (!cum || !point) return null;
  if (lastMatch && lastMatch.line === guidanceRoute && lastMatch.point === point) return lastMatch.result;
  const line = guidanceRoute;
  const k = Math.cos(point[1] * Math.PI / 180);
  const search = (from, to) => {
    let best = null;
    for (let i = from; i < to; i++) {
      const a = line[i], b = line[i + 1];
      const ax = (a[0] - point[0]) * k, ay = a[1] - point[1];
      const dx = (b[0] - a[0]) * k, dy = b[1] - a[1];
      const t = Math.max(0, Math.min(1, -(ax * dx + ay * dy) / ((dx * dx + dy * dy) || 1e-12)));
      const gap = Math.hypot(ax + t * dx, ay + t * dy) * 111320;
      if (!best || gap < best.gap) best = {index: i, t, gap};
    }
    return best;
  };
  const last = line.length - 1;
  let found = routeCursor === null ? null :
    search(Math.max(0, routeCursor - 30), Math.min(last, routeCursor + 600));
  if (!found || found.gap > 60) {
    const full = search(0, last);
    if (!found || (full && full.gap < found.gap)) found = full;
  }
  if (!found) return null;
  routeCursor = found.index;
  const a = line[found.index], b = line[found.index + 1];
  const result = {index: found.index, gap: found.gap,
    along: cum[found.index] + found.t * (cum[found.index + 1] - cum[found.index]),
    point: [a[0] + (b[0] - a[0]) * found.t, a[1] + (b[1] - a[1]) * found.t]};
  lastMatch = {line, point, result};
  return result;
}
function pointAtAlong(d) {
  const cum = routeCumulative();
  const line = guidanceRoute;
  if (!cum) return null;
  if (d <= 0) return line[0];
  if (d >= cum[cum.length - 1]) return line[line.length - 1];
  let lo = 0, hi = cum.length - 1;
  while (hi - lo > 1) { const mid = (lo + hi) >> 1; if (cum[mid] <= d) lo = mid; else hi = mid; }
  const span = cum[hi] - cum[lo] || 1;
  const f = (d - cum[lo]) / span;
  return [line[lo][0] + (line[hi][0] - line[lo][0]) * f, line[lo][1] + (line[hi][1] - line[lo][1]) * f];
}
// Cap du tracé un peu devant Spirit (lisse les sommets de la polyligne).
function bearingAtAlong(d) {
  const a = pointAtAlong(d - 5), b = pointAtAlong(d + 25);
  return a && b && metersBetween(a, b) > 1 ? bearingBetween(a, b) : null;
}

// Cap pris sur le tracé (stable à l'arrêt), sinon sur le déplacement.
function headingFor(point, previous) {
  const m = guidanceActive ? matchRoute(point) : null;
  if (m && m.gap < 80) {
    const along = bearingAtAlong(m.along);
    if (along !== null) return along;
  }
  if (previous && metersBetween(previous, point) > 5) return bearingBetween(previous, point);
  return heading;
}

/* ---------- Données affichées ---------- */
function updateStationVisual(name, charging) {
  const ionity = charging && /\bionity\b/i.test(name ?? '');
  document.querySelector('#station-ionity').hidden = !ionity;
  document.querySelector('#station-ccs').hidden = !charging || ionity;
}

function renderPlan() {
  updateRange();
  station.hidden = !plan && !guidanceActive;
  const toll = document.querySelector('#station-tolls');
  toll.hidden = !plan || guidanceActive || !toll.textContent;
  if (plan && !guidanceActive) {
    document.querySelector('#station-label').textContent = plan.direct ? 'Destination' : 'Prochaine recharge';
    updateStationVisual(plan.name, plan.direct === false);
    document.querySelector('#station-name').textContent = plan.name;
    setStationFigures(showEstimate && plan.km >= 0 ? plan.km : NaN,
      showEstimate && plan.km >= 0 ? (plan.arrival >= 0 ? plan.arrival : -1) : NaN);
    document.querySelector('#st-eta-box').hidden = true;
  }
  const source = map.getSource('spirit-plan');
  if (!source) return;
  const route = guidanceRoute ?? plan?.route;
  const point = plan && [plan.longitude, plan.latitude];
  const stopKey = plan ? JSON.stringify([point, plan.direct, plan.power, (plan.remaining ?? []).filter(stage => stage.recharge).map(stage => [stage.longitude, stage.latitude, stage.power])]) : '';
  const routeChanged = route !== drawnRoute;
  const stopChanged = stopKey !== drawnStop;
  if (routeChanged || stopChanged) {
    const features = [];
    if (Array.isArray(route) && route.length > 1) {
      features.push({type: 'Feature', properties: {}, geometry: {type: 'LineString', coordinates: route}});
    }
    if (point) {
      const stops = [{...plan, recharge: plan.direct === false}, ...(plan.remaining ?? []).filter(stage => stage.recharge)];
      for (const stop of stops) {
        features.push({type: 'Feature', properties: {powerLabel: stop.recharge && stop.power > 0 ? `${Math.round(stop.power)} kW` : ''},
          geometry: {type: 'Point', coordinates: [stop.longitude, stop.latitude]}});
      }
    }
    source.setData({type: 'FeatureCollection', features});
    drawnRoute = route;
    drawnStop = stopKey;
  }
  drawCar(true);
  if (guidanceActive || (!routeChanged && !stopChanged && previousRoute) || !point) return;
  previousRoute = true;
  const p = areaPadding();
  const {clientWidth: width, clientHeight: height} = map.getContainer();
  const padding = {
    left: Math.min(p.left + 18, width * .38),
    top: Math.min(p.top + 18, height * .38),
    right: Math.min(p.right + 18, width * .38),
    bottom: Math.min(p.bottom + 18 + station.offsetHeight, height * .5)
  };
  showRoute(route, point, padding);
}

// Vue trajet : tout le parcours en relief, orienté du départ vers la recharge.
function showRoute(route, point, padding) {
  const line = Array.isArray(route) && route.length > 1 ? route : null;
  const bounds = new maplibregl.LngLatBounds(point, point);
  for (const coordinate of line ?? []) bounds.extend(coordinate);
  const bearing = 0; // vue plan et vue trajet : nord en haut
  map.fitBounds(bounds, {padding, pitch: 62, bearing, maxZoom: 14, duration: 0});
  syncElevation();
}

// Cartouches de routes : seulement autoroutes et nationales en guidage
// (les départementales saturaient l'écran), + primaires hors guidage.
let baseShieldFilter;
function tuneShields(guiding) {
  const id = 'highway-shield-non-us';
  if (!map.getLayer(id)) return;
  if (baseShieldFilter === undefined) baseShieldFilter = map.getFilter(id) ?? true;
  const classes = guiding ? ['motorway', 'trunk'] : ['motorway', 'trunk', 'primary'];
  map.setFilter(id, ['all', baseShieldFilter, ['match', ['get', 'class'], classes, true, false]]);
  map.setLayoutProperty(id, 'symbol-spacing', guiding ? 700 : 450);
}

function setPoiVisible(visible) {
  tuneShields(!visible);
  for (const layer of map.getStyle()?.layers ?? []) {
    if (layer.type === 'symbol' && /^poi/.test(layer.id)) {
      map.setLayoutProperty(layer.id, 'visibility', visible ? 'visible' : 'none');
    }
  }
}

/* MapLibre 4.7 garde parfois l'altitude du centre précédent (relief) après un
 * saut de caméra : Spirit sortait alors de l'écran. On recale l'altitude du
 * centre sur le relief réel après chaque mouvement. */
function syncElevation(dt) {
  try {
    const terrain = map.terrain;
    if (!terrain) return;
    const current = map.transform.elevation;
    const elevation = terrain.getElevationForLngLatZoom(map.getCenter(), map.transform.tileZoom);
    if (!Number.isFinite(elevation)) return;
    // V0.56 : une tuile de relief pas encore chargée renvoie 0 m. On l'ignore (la carte sautait
    // vers l'avant puis revenait sur l'autoroute, où les tuiles se chargent sans arrêt).
    if (elevation === 0 && Math.abs(current) > 30) return;
    if (Math.abs(elevation - current) <= 1) return;
    // Pendant le suivi image par image : altitude lissée (pas de saut de la route à l'écran).
    map.transform.elevation = Number.isFinite(dt) && dt > 0 && Number.isFinite(current) ?
      current + (elevation - current) * Math.min(1, dt / 300) : elevation;
    map.triggerRepaint();
  } catch (e) { /* API interne absente : on laisse MapLibre faire */ }
}
let cameraByLoop = false; // jumpTo du suivi : l'altitude y est lissée, pas recalée d'un coup
map.on('moveend', () => { if (!cameraByLoop) syncElevation(); });

// Portion du tracé entre Spirit et la prochaine étape.
function routeBetween(from, to) {
  const line = guidanceRoute ?? plan?.route;
  if (!Array.isArray(line) || line.length < 2) return [from, to];
  const nearest = target => {
    let best = 0;
    let bestDistance = Infinity;
    line.forEach((c, i) => { const d = metersBetween(target, c); if (d < bestDistance) { bestDistance = d; best = i; } });
    return best;
  };
  const a = nearest(from);
  const b = nearest(to);
  return [from, ...line.slice(Math.min(a, b), Math.max(a, b) + 1)];
}

/* ---------- Mouvement de Spirit (V0.56) ----------
 * V0.50 faisait glisser Spirit d'une position GPS à la suivante : avec des positions irrégulières
 * (SYNC), Spirit accélérait puis s'arrêtait, et l'altitude du relief était parfois lue à 0 m pendant
 * le chargement d'une tuile : la carte faisait des va-et-vient au-delà de 50 km/h.
 * V0.56 : Spirit avance à la vitesse de la voiture et chaque position corrige l'écart en douceur,
 * sans jamais reculer. En guidage il reste sur le tracé ; hors guidage il est recalé sur la route
 * dessinée sous lui. Le chevron est un repère HTML, dessiné dans la même image que la carte. */
const FRAME_MS = 15;
let shownPos = null;       // position affichée
let shownAlong = null;     // distance le long du tracé (guidage)
let shownHeading = null;   // cap affiché (lissé)
let goalHeading = null;
let track = null;          // dernière position : {pos, along, time, speed, heading}
let speedMs = 0;           // vitesse retenue (m/s)
let nativeSpeedKmh = null; // vitesse transmise par le natif (guidage)
let frameRequested = false;
let lastFrame = 0;
let camZoom = null;
let camPitch = null;
let guidanceZoom = 16;     // zoom choisi par + / − pendant le guidage
let freeZoomGoal = null;   // zoom demandé par + / − hors guidage
let lastOverviewFit = 0;
let pannedRecently = false;
let easingUntil = 0;
let carMarker = null;
let roadLayers = null;
let moveLogAt = 0;

const CHEVRON = 'data:image/svg+xml,%3Csvg%20xmlns%3D%22http%3A%2F%2Fwww.w3.org%2F2000%2Fsvg%22%20viewBox%3D%220%200%2064%2064%22%20width%3D%2264%22%20height%3D%2264%22%3E%3Cpath%20d%3D%22M32%208%2055%2055%2032%2044%209%2055Z%22%20fill%3D%22%2367eafa%22%20stroke%3D%22%23091a29%22%20stroke-width%3D%226%22%20stroke-linejoin%3D%22round%22%2F%3E%3Cpath%20d%3D%22M32%2010%2050%2049%2032%2040%2014%2049Z%22%20fill%3D%22none%22%20stroke%3D%22%23e9feff%22%20stroke-width%3D%222%22%20stroke-linejoin%3D%22round%22%2F%3E%3C%2Fsvg%3E';

function drawCar() {
  if (!styleReady) return;
  if (!carMarker) {
    const el = document.createElement('img');
    el.src = CHEVRON;
    el.alt = '';
    el.style.cssText = 'width:36px;height:36px;pointer-events:none;filter:drop-shadow(0 2px 3px #000a)';
    carMarker = new maplibregl.Marker({element: el, rotationAlignment: 'viewport', pitchAlignment: 'viewport'});
    try { carMarker.setOpacity('1', '1'); } catch (e) { /* option absente : visibilité par défaut */ }
  }
  if (!shownPos) { carMarker.remove(); carMarker._onMap = false; return; }
  carMarker.setLngLat(shownPos);
  orientChevron();

  if (!carMarker._onMap) { carMarker.addTo(map); carMarker._onMap = true; }
}

function orientChevron() {
  const cap = shownHeading ?? heading;
  if (!carMarker || !shownPos || cap === null) return;
  const here = map.project(shownPos);
  const ahead = map.project(offset(shownPos, cap, 15));
  carMarker.setRotation(Math.atan2(ahead.x - here.x, here.y - ahead.y) * 180 / Math.PI);
}
map.on('move', orientChevron);

function startLoop() {
  if (frameRequested) return;
  frameRequested = true;
  requestAnimationFrame(tick);
}

function offset(point, bearingDeg, meters) {
  const rad = bearingDeg * Math.PI / 180;
  const k = Math.cos(point[1] * Math.PI / 180);
  return [point[0] + Math.sin(rad) * meters / (111320 * k), point[1] + Math.cos(rad) * meters / 111320];
}

// Hors guidage : recale la position sur la route dessinée la plus proche, dans le sens de la marche.
function snapToRoad(point, motionHeading) {
  if (!styleReady || motionHeading === null || speedMs < 3) return null;
  if (!roadLayers) {
    roadLayers = (map.getStyle()?.layers ?? []).filter(l => l.type === 'line' && l['source-layer'] === 'transportation' &&
      !/path|rail|ferry|aeroway|pier|cable/.test(l.id)).map(l => l.id);
  }
  if (!roadLayers.length) return null;
  const p = map.project(point);
  let features;
  try { features = map.queryRenderedFeatures([[p.x - 40, p.y - 40], [p.x + 40, p.y + 40]], {layers: roadLayers}); }
  catch (e) { return null; }
  const k = Math.cos(point[1] * Math.PI / 180);
  let best = null;
  for (const f of features) {
    const g = f.geometry;
    const lines = g.type === 'LineString' ? [g.coordinates] : g.type === 'MultiLineString' ? g.coordinates : [];
    for (const line of lines) for (let i = 1; i < line.length; i++) {
      const a = line[i - 1], b = line[i];
      const ax = (a[0] - point[0]) * k, ay = a[1] - point[1];
      const dx = (b[0] - a[0]) * k, dy = b[1] - a[1];
      const t = Math.max(0, Math.min(1, -(ax * dx + ay * dy) / ((dx * dx + dy * dy) || 1e-12)));
      const gap = Math.hypot(ax + t * dx, ay + t * dy) * 111320;
      if (gap > 20 || (best && gap >= best.gap)) continue;
      let dir = bearingBetween(a, b);
      let diff = Math.abs(((dir - motionHeading + 540) % 360) - 180);
      if (diff > 90) { dir = (dir + 180) % 360; diff = 180 - diff; }
      if (diff > 35) continue; // route dans un autre sens (pont, bretelle croisée)
      best = {gap, heading: dir, pos: [a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t]};
    }
  }
  return best;
}

// Nouvelle position GPS : on corrige la trajectoire, sans relancer un mouvement.
function moveCar(point, jump) {
  if (!point) {
    shownPos = null; shownAlong = null; track = null; speedMs = 0;
    drawCar();
    return;
  }
  const now = performance.now();
  const m = guidanceActive ? matchRoute(point) : null;
  const onRoute = Boolean(m && m.gap < 35);
  // Vitesse : celle de la voiture si connue, sinon déduite des deux dernières positions.
  let measured = null;
  if (track && now - track.time > 300) {
    const dist = onRoute && track.along !== null ? m.along - track.along : metersBetween(track.raw, point);
    measured = Math.max(0, dist) / ((now - track.time) / 1000);
  }
  if (Number.isFinite(nativeSpeedKmh) && guidanceActive) speedMs = Math.max(0, nativeSpeedKmh / 3.6);
  else if (measured !== null && measured < 70) speedMs = speedMs * 0.5 + measured * 0.5;
  let pos = point;
  let along = null;
  if (onRoute) {
    pos = m.point;
    along = m.along;
    goalHeading = bearingAtAlong(m.along) ?? heading;
  } else {
    const snap = guidanceActive ? null : snapToRoad(point, heading);
    if (snap) { pos = snap.pos; goalHeading = snap.heading; }
    else goalHeading = heading;
  }
  track = {raw: point, pos, along, time: now, heading: goalHeading};
  if (!shownPos || jump || metersBetween(shownPos, pos) > 150) {
    shownPos = pos; shownAlong = along;
    shownHeading = goalHeading ?? shownHeading;
    camZoom = null; camPitch = null;
    lastFrame = 0;
    drawCar();
    updateCamera(0, true);
  }
  if (now - moveLogAt > 5000) {
    moveLogAt = now;
    console.log('[SpiritMove] ' + (onRoute ? 'tracé' : 'libre') + ' écart=' + (m ? Math.round(m.gap) : '-') +
      'm vitesse=' + Math.round(speedMs * 3.6) + 'km/h cap=' + Math.round(goalHeading ?? -1) +
      ' alt=' + Math.round(map.transform?.elevation ?? 0));
  }
  startLoop();
}

function tick(now) {
  frameRequested = false;
  if (lastFrame && now - lastFrame < FRAME_MS) { startLoop(); return; }
  const dt = lastFrame ? Math.min(200, now - lastFrame) : FRAME_MS;
  lastFrame = now;
  let moving = false;
  if (track && shownPos) {
    // Position prévue maintenant : dernière position + vitesse × temps écoulé (2 s au plus).
    const elapsed = Math.min(2, (now - track.time) / 1000);
    const advance = speedMs * dt / 1000;
    const blend = Math.min(1, dt / 600);
    if (track.along !== null && shownAlong !== null) {
      const predicted = track.along + speedMs * elapsed;
      const next = shownAlong + advance;
      let along = next + (predicted - next) * blend;
      if (predicted < shownAlong - 40) along = predicted;        // grand écart : on se recale
      else if (along < shownAlong) along = shownAlong;           // jamais en arrière
      shownAlong = along;
      shownPos = pointAtAlong(shownAlong) ?? track.pos;
      goalHeading = bearingAtAlong(shownAlong) ?? goalHeading;
    } else {
      const dir = track.heading ?? shownHeading;
      const predicted = dir === null ? track.pos : offset(track.pos, dir, speedMs * elapsed);
      const next = dir === null ? shownPos : offset(shownPos, dir, advance);
      let lon = next[0] + (predicted[0] - next[0]) * blend;
      let lat = next[1] + (predicted[1] - next[1]) * blend;
      if (dir !== null) {
        // Pas de recul : on garde la part latérale de la correction, pas la part vers l'arrière.
        const back = bearingBetween(shownPos, [lon, lat]);
        const d = metersBetween(shownPos, [lon, lat]);
        const along = d * Math.cos((back - dir) * Math.PI / 180);
        if (along < 0 && metersBetween(shownPos, predicted) < 40) {
          const lateral = d * Math.sin((back - dir) * Math.PI / 180);
          [lon, lat] = offset(shownPos, (dir + 90) % 360, lateral);
        }
      }
      if (metersBetween(shownPos, predicted) > 60) [lon, lat] = predicted;
      shownAlong = track.along !== null ? track.along : null;
      shownPos = [lon, lat];
    }
    moving = speedMs > 0.3 || metersBetween(shownPos, track.pos) > 0.5;
  }
  if (goalHeading !== null) {
    if (shownHeading === null) shownHeading = goalHeading;
    const diff = ((goalHeading - shownHeading + 540) % 360) - 180;
    if (Math.abs(diff) > 0.2) {
      shownHeading = (shownHeading + diff * Math.min(1, dt / 350) + 360) % 360;
      moving = true;
    } else shownHeading = goalHeading;
  }
  drawCar();
  if (updateCamera(dt, false)) moving = true;
  if (moving) startLoop();
}

function approach(value, goal, dt, ms) {
  if (value === null || !Number.isFinite(value)) return goal;
  const next = value + (goal - value) * Math.min(1, dt / ms);
  return Math.abs(goal - next) < 0.005 ? goal : next;
}

// Renvoie true tant que la caméra converge (zoom, inclinaison).
function updateCamera(dt, instant) {
  if (!shownPos || !styleReady) return false;
  if (guidanceActive) {
    if (overviewInGuidance) { fitOverview(false); return false; }
    // Vue plus rapprochée et plus inclinée pendant une manœuvre avec voies (maneuver.js : spiritCloseUp).
    const closeUp = Boolean(window.spiritCloseUp);
    const zoomGoal = closeUp ? 17.2 : guidanceZoom;
    const pitchGoal = closeUp ? 66 : 60;
    if (camZoom === null) camZoom = instant ? zoomGoal : map.getZoom();
    if (camPitch === null) camPitch = instant ? pitchGoal : map.getPitch();
    camZoom = instant ? zoomGoal : approach(camZoom, zoomGoal, dt, 450);
    camPitch = instant ? pitchGoal : approach(camPitch, pitchGoal, dt, 450);
    cameraByLoop = true;
    map.jumpTo({center: shownPos, bearing: shownHeading ?? map.getBearing(), pitch: camPitch,
      zoom: camZoom, padding: guidancePadding()});
    cameraByLoop = false;
    syncElevation(instant ? undefined : dt);
    return camZoom !== zoomGoal || camPitch !== pitchGoal;
  }
  // Hors guidage : la carte suit le cap de Spirit, sauf pendant un déplacement manuel (12 s).
  if (Date.now() < manualPanUntil) { pannedRecently = true; return false; }
  const now = performance.now();
  if (pannedRecently) {
    pannedRecently = false;
    map.easeTo({center: shownPos, bearing: shownHeading ?? map.getBearing(), padding: areaPadding(), duration: 700});
    easingUntil = now + 700;
    return true;
  }
  if (now < easingUntil) return true;
  const camera = {center: shownPos, bearing: shownHeading ?? map.getBearing(), padding: areaPadding()};
  if (!freeCameraStarted) {
    camera.zoom = 14.5;
    camera.pitch = 43;
    freeCameraStarted = true;
  } else if (freeZoomGoal !== null) {
    camera.zoom = approach(map.getZoom(), freeZoomGoal, dt, 250);
    if (camera.zoom === freeZoomGoal) freeZoomGoal = null;
  }
  cameraByLoop = true;
  map.jumpTo(camera);
  cameraByLoop = false;
  syncElevation(instant ? undefined : dt);
  return freeZoomGoal !== null;
}

// Vue trajet pendant le guidage : recadrage à l'entrée puis toutes les 30 s (plus de saut à chaque position).
function fitOverview(force) {
  if (!vehicle) return;
  const now = Date.now();
  if (!force && now - lastOverviewFit < 30000) return;
  lastOverviewFit = now;
  const target = plan ? [plan.longitude, plan.latitude] : vehicle;
  const p = areaPadding();
  showRoute(routeBetween(vehicle, target), target,
    {left: p.left + 30, top: p.top + 120, right: p.right + 30, bottom: p.bottom + 120});
}

function followVehicle() {
  if (!vehicle) return;
  if (overviewInGuidance) { fitOverview(true); return; }
  camZoom = null; camPitch = null; // repart du zoom actuel, en douceur
  startLoop();
}

window.spiritPosition = (point, bearing = null) => {
  if (guidanceActive) return;
  const previous = vehicle;
  vehicle = point;
  if (point && Number.isFinite(bearing)) heading = bearing;
  else if (point && previous && metersBetween(previous, point) > 15) heading = headingFor(point, previous);
  moveCar(point, false);
  renderPlan();
};

window.spiritGuidanceRoute = coordinates => {
  guidanceRoute = coordinates;
  renderPlan();
};
window.spiritGuidance = (message, target, point, meters, soc, speed) => {
  nativeSpeedKmh = Number.isFinite(speed) ? speed : null;
  guidanceSoc = message && Number.isFinite(soc) ? soc : null;
  const banner = document.querySelector('#guidance');
  const wasActive = guidanceActive;
  guidanceActive = Boolean(message);
  banner.hidden = !guidanceActive;
  const previous = vehicle;
  vehicle = point ?? (guidanceActive ? vehicle : null);
  if (vehicle) heading = headingFor(vehicle, previous);
  if (message) {
    // Texte de secours quand aucune manœuvre détaillée n'est connue (maneuver.js le remplace sinon).
    if (!banner.dataset.maneuver) {
      document.querySelector('#turn-dist').textContent = '';
      document.querySelector('#turn-text').textContent = message;
    }
    document.querySelector('#station-label').textContent = 'Prochaine étape';
    document.querySelector('#station-name').textContent = target ?? '';
    const charging = plan?.direct === false && (target === plan.name ||
      plan.remaining?.slice(0, -1).some(stage => stage.name === target));
    updateStationVisual(target, charging);
    setStationFigures(Number.isFinite(meters) ? meters / 1000 : NaN, soc);
  } else if (wasActive) {
    previousRoute = undefined;
  }
  // V0.50 : POI et cartouches seulement quand le guidage commence ou s'arrête (plus à chaque position).
  if (styleReady && wasActive !== guidanceActive) setPoiVisible(!guidanceActive);
  placeOverlays();
  // Thor Voix : au démarrage du guidage, vue rapprochée derrière le chevron tout de suite (zoom de
  // guidage, inclinaison 60°), même si le premier point GPS n'est pas encore arrivé. On quitte aussi
  // une « Vue trajet » restée active d'un guidage précédent.
  if (guidanceActive && !wasActive) {
    overviewInGuidance = false;
    camZoom = null; camPitch = null;
    const start = point ?? vehicle;
    if (start) { moveCar(start, false); startLoop(); } // zoom en douceur (≈ 1 s) depuis la vue actuelle
  } else if (guidanceActive && point) moveCar(point, false);
  else if (!vehicle) moveCar(null);
  else if (wasActive !== guidanceActive) { shownAlong = null; if (track) track.along = null; }
  renderPlan();
};

/* ---------- Barre d'autonomie (Spirit sur la barre, repères 15 % et arrivée) ---------- */
let batteryShown = null;
let guidanceSoc = null;
function updateRange() {
  const pct = Number.isFinite(batteryShown) ? Math.max(0, Math.min(100, batteryShown)) : 0;
  document.querySelector('#battery-bar').style.width = pct + '%';
  document.querySelector('#range-car').style.left = Math.max(6, Math.min(94, pct)) + '%';
  const arrival = guidanceActive ? guidanceSoc : (plan && showEstimate && plan.km >= 0 ? plan.arrival : null);
  const tick = document.querySelector('#tick-arrival');
  const known = Number.isFinite(arrival) && arrival >= 0 && arrival <= 100;
  tick.hidden = !known;
  if (known) tick.style.left = arrival + '%';
  document.querySelector('#range').classList.toggle('short', Number.isFinite(arrival) && arrival < 15);
}
// Vignette de l'accueil AARE : surface étroite → barre seule.
function updateLayout() {
  document.body.classList.toggle('compact', window.innerWidth < 560);
}
window.addEventListener('resize', () => { updateLayout(); placeOverlays(); });
updateLayout();

window.spiritMapPlan = (value, hasEstimate = true, battery = null, vehicleBattery = null) => {
  const fromVehicle = Number.isFinite(vehicleBattery) && vehicleBattery >= 0 && vehicleBattery <= 100;
  const hasVgate = Number.isFinite(battery) && battery >= 0 && battery <= 100;
  const shown = fromVehicle ? vehicleBattery : hasVgate ? battery : null;
  document.querySelector('#battery-value').textContent = shown !== null ? Math.round(shown) + ' %' : '— %';
  batteryShown = shown;
  updateRange();
  document.querySelector('#battery-source').textContent = fromVehicle ? 'Batterie via SYNC' :
    hasVgate ? 'Vgate (secours)' : 'Batterie en attente';
  plan = value;
  showEstimate = hasEstimate;
  renderPlan();
};
window.spiritTrafficAlert = label => {
  const alert = document.querySelector('#traffic-alert');
  alert.textContent = label;
  alert.hidden = !label;
  placeOverlays();
};
window.spiritTolls = label => {
  const toll = document.querySelector('#station-tolls');
  toll.textContent = label;
  toll.hidden = !plan || guidanceActive || !label;
  placeOverlays();
};
window.spiritMapArea = (left, top, right, bottom) => {
  const ratio = window.devicePixelRatio || 1;
  area = right > left && bottom > top ? [left, top, right, bottom].map(value => value / ratio) : null;
  previousRoute = undefined;
  placeOverlays();
  if (guidanceActive) followVehicle();
  else startLoop();
  renderPlan();
};
// Appelé par le bouton du template : 'trajet' (vue large) ou 'proche' (suivi).
window.spiritView = mode => {
  overviewInGuidance = mode === 'trajet';
  if (guidanceActive) followVehicle();
  return overviewInGuidance ? 'trajet' : 'proche';
};
window.spiritPan = (dx, dy) => {
  manualPanUntil = Date.now() + 12000;
  map.panBy([dx, dy], {duration: 0});
};
// + / − : la boucle de suivi applique le zoom (un easeTo serait interrompu par le suivi image par image).
window.spiritZoom = factor => {
  const dz = Math.log2(factor);
  if (guidanceActive && !overviewInGuidance && shownPos) {
    guidanceZoom = Math.max(12, Math.min(18.5, guidanceZoom + dz));
    startLoop();
  } else if (!guidanceActive && shownPos && Date.now() >= manualPanUntil) {
    freeZoomGoal = Math.max(4, Math.min(18.5, (freeZoomGoal ?? map.getZoom()) + dz));
    startLoop();
  } else map.easeTo({zoom: map.getZoom() + dz, duration: 250});
};

/* ---------- Style nuit Horizon (recolore Liberty) ---------- */
function applyNightStyle() {
  const paint = (id, key, value) => { try { map.setPaintProperty(id, key, value); } catch (e) { /* propriété absente */ } };
  for (const layer of map.getStyle().layers) {
    const id = layer.id;
    if (layer.type === 'background') paint(id, 'background-color', '#0f2233');
    else if (layer.type === 'fill') {
      if (/water/.test(id)) paint(id, 'fill-color', '#16365a');
      else if (/wood|forest|grass|park|landcover|scrub|wetland/.test(id)) paint(id, 'fill-color', '#173a33');
      else paint(id, 'fill-color', '#132a3a');
    } else if (layer.type === 'line') {
      if (/water|river|stream|canal/.test(id)) paint(id, 'line-color', '#1f4d78');
      else if (/motorway|trunk/.test(id)) paint(id, 'line-color', '#c98a4a');
      else if (/boundary/.test(id)) paint(id, 'line-color', '#4a5f80');
      else if (/road|street|primary|secondary|tertiary|minor|bridge|tunnel|path|rail|service/.test(id)) paint(id, 'line-color', '#3b5568');
    } else if (layer.type === 'symbol' && !/shield/.test(id)) {
      paint(id, 'text-color', '#e4f2ff');
      paint(id, 'text-halo-color', '#0a1729');
      paint(id, 'text-halo-width', 1.4);
    } else if (layer.type === 'fill-extrusion') {
      paint(id, 'fill-extrusion-color', '#2b4660');
      paint(id, 'fill-extrusion-opacity', 0.9);
    }
  }
  try {
    map.setSky({'sky-color': '#2a2f63', 'horizon-color': '#e0906a', 'fog-color': '#3a3560',
      'sky-horizon-blend': 0.6, 'horizon-fog-blend': 0.5, 'fog-ground-blend': 0.4});
  } catch (e) { /* ciel non pris en charge */ }
}

function loadCarIcon() {
  const image = new Image();
  image.onload = () => {
    if (!map.hasImage('spirit-mache')) map.addImage('spirit-mache', image, {pixelRatio: 2});
  };
  // A data URL keeps MapLibre’s image canvas readable on the local WebView surface.
  image.src = 'data:image/svg+xml,%3Csvg%20xmlns%3D%22http%3A%2F%2Fwww.w3.org%2F2000%2Fsvg%22%20viewBox%3D%220%200%2064%2064%22%20width%3D%2264%22%20height%3D%2264%22%3E%3Cpath%20d%3D%22M32%208%2055%2055%2032%2044%209%2055Z%22%20fill%3D%22%2367eafa%22%20stroke%3D%22%23091a29%22%20stroke-width%3D%226%22%20stroke-linejoin%3D%22round%22%2F%3E%3Cpath%20d%3D%22M32%2010%2050%2049%2032%2040%2014%2049Z%22%20fill%3D%22none%22%20stroke%3D%22%23e9feff%22%20stroke-width%3D%222%22%20stroke-linejoin%3D%22round%22%2F%3E%3C%2Fsvg%3E';
}

map.on('error', () => { if (!map.isStyleLoaded()) state.textContent = 'Carte indisponible'; });
map.on('load', () => {
  state.hidden = true;
  styleReady = true;
  applyNightStyle();
  map.addSource('spirit-terrain', {type: 'raster-dem', tileSize: 256, maxzoom: 12,
    tiles: ['https://s3.amazonaws.com/elevation-tiles-prod/terrarium/{z}/{x}/{y}.png'],
    encoding: 'terrarium', attribution: 'Relief © Terrain Tiles'});
  map.setTerrain({source: 'spirit-terrain', exaggeration: 1.3});
  map.addLayer({id: 'spirit-hillshade', type: 'hillshade', source: 'spirit-terrain',
    paint: {'hillshade-exaggeration': 0.6, 'hillshade-shadow-color': '#0a1729',
      'hillshade-highlight-color': '#6fa3b5', 'hillshade-accent-color': '#0a1729'}});
  map.addSource('spirit-plan', {type: 'geojson', data: {type: 'FeatureCollection', features: []}});
  map.addLayer({id: 'spirit-route-glow', type: 'line', source: 'spirit-plan',
    filter: ['==', ['geometry-type'], 'LineString'],
    layout: {'line-cap': 'round', 'line-join': 'round'},
    paint: {'line-width': 22, 'line-color': '#75e9ff', 'line-blur': 10, 'line-opacity': 0.55}});
  map.addLayer({id: 'spirit-route', type: 'line', source: 'spirit-plan',
    filter: ['==', ['geometry-type'], 'LineString'],
    layout: {'line-cap': 'round', 'line-join': 'round'},
    paint: {'line-width': 9, 'line-color': '#75e9ff'}});
  map.addLayer({id: 'spirit-station', type: 'circle', source: 'spirit-plan',
    filter: ['==', ['geometry-type'], 'Point'],
    paint: {'circle-radius': 11, 'circle-stroke-width': 3,
      'circle-stroke-color': '#0a1729', 'circle-color': '#c3f9ad'}});
  map.addLayer({id: 'spirit-charge-power', type: 'symbol', source: 'spirit-plan',
    filter: ['all', ['==', ['geometry-type'], 'Point'], ['!=', ['get', 'powerLabel'], '']],
    layout: {'text-field': ['get', 'powerLabel'], 'text-font': ['Noto Sans Regular'], 'text-size': 13, 'text-anchor': 'bottom', 'text-offset': [0, -1.1]},
    paint: {'text-color': '#e0ffcb', 'text-halo-color': '#081326', 'text-halo-width': 2}});
  map.addSource('spirit-car', {type: 'geojson', data: {type: 'FeatureCollection', features: []}});
  map.addLayer({id: 'spirit-car', type: 'symbol', source: 'spirit-car',
    layout: {'icon-image': 'spirit-mache', 'icon-size': ['interpolate', ['linear'], ['zoom'], 9, 0.70, 13, 0.90, 16, 1.12], 'icon-rotate': ['get', 'heading'],
      'icon-rotation-alignment': 'map', 'icon-pitch-alignment': 'viewport',
      'icon-allow-overlap': true, 'icon-ignore-placement': true}});
  loadCarIcon();
  setPoiVisible(!guidanceActive);
  if (shownPos) { drawCar(true); updateCamera(0, true); }
  placeOverlays();
  renderPlan();
});

/* ---------- Thor Trafic : trafic et incidents TomTom sur notre carte (vue 2 validée par Roby) ---------- */
// Seulement les vrais ralentissements (moins de 50 % de la vitesse normale) et les routes fermées, sur les
// axes utiles (pas les petites rues). Incidents : accidents, bouchons, travaux, fermetures, avec un libellé court.
// La clé vient de l'APK (BuildConfig.TOMTOM_KEY) ; sans clé, rien n'est ajouté. Rafraîchi toutes les 2 min.
let trafficKey = '';
let trafficTimer = null;
const TRAFFIC_MINOR = ['Local road', 'Minor local road'];
const INCIDENT_LABEL = ['match', ['get', 'icon_category_0'],
  'accident', 'Accident', 'jam', 'Bouchon', 'roadWorks', 'Travaux', 'roadClosed', 'Fermé', 'laneClosed', 'Voie fermée',
  'brokenDownVehicle', 'Véhicule en panne', 'dangerousConditions', 'Danger', 'flooding', 'Inondation', 'ice', 'Verglas',
  'fog', 'Brouillard', 'wind', 'Vent fort', 'rain', 'Pluie', ''];
const INCIDENT_COLOR = ['match', ['get', 'icon_category_0'],
  'accident', '#e0402e', 'jam', '#E07A2E', 'roadWorks', '#f2c14e', 'roadClosed', '#b3261e', 'laneClosed', '#f2c14e', '#E07A2E'];

function trafficUrls() {
  const stamp = Math.floor(Date.now() / 120000); // nouvelle URL toutes les 2 min : tuiles à jour
  return {
    flow: 'https://api.tomtom.com/traffic/map/4/tile/flow/relative/{z}/{x}/{y}.pbf?key=' + trafficKey + '&t=' + stamp,
    incidents: 'https://api.tomtom.com/maps/orbis/traffic/incidents/vector/tile/{z}/{x}/{y}?apiVersion=2&key=' + trafficKey + '&t=' + stamp
  };
}

function addTrafficLayers() {
  if (!trafficKey || !styleReady || map.getSource('tt-flow')) return;
  const urls = trafficUrls();
  // Sous notre tracé de guidage : le trajet Spirit reste au-dessus du trafic.
  const below = map.getLayer('spirit-route-glow') ? 'spirit-route-glow' : undefined;
  map.addSource('tt-flow', {type: 'vector', tiles: [urls.flow], minzoom: 6, maxzoom: 22});
  map.addLayer({id: 'tt-flow', type: 'line', source: 'tt-flow', 'source-layer': 'Traffic flow', minzoom: 9,
    filter: ['all', ['!', ['in', ['coalesce', ['get', 'road_type'], ''], ['literal', TRAFFIC_MINOR]]],
      ['any', ['==', ['get', 'road_closure'], true], ['<', ['coalesce', ['get', 'traffic_level'], 1], 0.5]]],
    layout: {'line-cap': 'round', 'line-join': 'round'},
    paint: {
      'line-color': ['case', ['==', ['get', 'road_closure'], true], '#b3261e',
        ['<', ['coalesce', ['get', 'traffic_level'], 1], 0.25], '#e0402e', '#E07A2E'],
      'line-width': ['interpolate', ['linear'], ['zoom'], 9, 1.5, 13, 3, 17, 7],
      'line-offset': ['interpolate', ['linear'], ['zoom'], 12, 1, 17, 4],
      'line-opacity': 0.85
    }}, below);
  map.addSource('tt-incidents', {type: 'vector', tiles: [urls.incidents], minzoom: 6, maxzoom: 22});
  map.addLayer({id: 'tt-incident-line', type: 'line', source: 'tt-incidents', 'source-layer': 'Traffic incident flow', minzoom: 11,
    paint: {'line-color': INCIDENT_COLOR, 'line-width': ['interpolate', ['linear'], ['zoom'], 11, 2, 17, 6],
      'line-dasharray': [1.2, 1], 'line-opacity': 0.9}}, below);
  map.addLayer({id: 'tt-incident-dot', type: 'circle', source: 'tt-incidents', 'source-layer': 'Traffic incident points', minzoom: 11,
    filter: ['!=', ['get', 'point_type'], 'end_point'],
    paint: {'circle-radius': ['interpolate', ['linear'], ['zoom'], 11, 4, 16, 8], 'circle-color': INCIDENT_COLOR,
      'circle-stroke-color': '#081326', 'circle-stroke-width': 2}});
  map.addLayer({id: 'tt-incident-label', type: 'symbol', source: 'tt-incidents', 'source-layer': 'Traffic incident points', minzoom: 13,
    filter: ['all', ['!=', ['get', 'point_type'], 'end_point'], ['!=', INCIDENT_LABEL, '']],
    layout: {'text-field': INCIDENT_LABEL, 'text-font': ['Noto Sans Regular'], 'text-size': 13,
      'text-anchor': 'left', 'text-offset': [0.9, 0], 'text-optional': true},
    paint: {'text-color': '#ffffff', 'text-halo-color': '#081326', 'text-halo-width': 1.6}});
  console.log('[SpiritTrafic] couches trafic et incidents TomTom ajoutées');
}

function refreshTraffic() {
  if (!map.getSource('tt-flow')) return;
  const urls = trafficUrls();
  map.getSource('tt-flow').setTiles([urls.flow]);
  map.getSource('tt-incidents').setTiles([urls.incidents]);
}

// Appelé par CarMapSurface au chargement de la page (clé vide = pas de trafic).
window.spiritTraffic = (key, enabled = true) => {
  trafficKey = enabled && key ? String(key) : '';
  clearInterval(trafficTimer);
  if (!trafficKey) {
    for (const id of ['tt-incident-label', 'tt-incident-dot', 'tt-incident-line', 'tt-flow']) if (map.getLayer(id)) map.removeLayer(id);
    for (const id of ['tt-incidents', 'tt-flow']) if (map.getSource(id)) map.removeSource(id);
    return false;
  }
  if (styleReady) addTrafficLayers(); else map.once('load', addTrafficLayers);
  trafficTimer = setInterval(refreshTraffic, 120000);
  return true;
};
