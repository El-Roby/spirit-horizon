/* global map, maplibregl, guidanceRoute, guidanceActive, vehicle, station, placeOverlays, metersBetween */
/* Spirit Horizon — infos route (V0.37)
 *  - Panneau de limitation de vitesse (OSM maxspeed), orange au-delà de +5 km/h, rouge au-delà de +10.
 *  - « Halo Spirit » : zones de 4 km le long du tracé autour des contrôles fixes connus d'OSM,
 *    en France, Espagne et Italie seulement. La position exacte n'est JAMAIS affichée ni déductible :
 *    la zone est décalée d'une valeur propre à chaque point, et aucun point n'est dessiné.
 *  - Suisse : aucune donnée de contrôle n'est demandée (requête limitée aux zones FR/ES/IT)
 *    et l'affichage est coupé dès que Spirit est en Suisse (LCR art. 98a).
 * Les données viennent d'Overpass (OpenStreetMap), par tranches de 40 km devant Spirit.
 * Thor Limites : panneau aussi hors guidage (voies autour de la voiture, sans aucun contrôle),
 *  et état lu par le natif pour l'alerte vocale de dépassement (window.spiritSpeedState). */
(() => {
  const OVERPASS = 'https://overpass-api.de/api/interpreter';
  const LOOKAHEAD_M = 40000;    // tranche chargée devant Spirit
  const REFRESH_M = 25000;      // nouvelle tranche après 25 km parcourus
  const HALO_M = 4000;          // longueur d'une zone hors agglomération
  const HALO_URBAN_M = 2000;    // en agglomération (limite ≤ 50 km/h)
  const IMPLICIT = {
    'FR:urban': 50, 'FR:rural': 80, 'FR:motorway': 130, 'FR:zone30': 30,
    'CH:urban': 50, 'CH:rural': 80, 'CH:trunk': 100, 'CH:motorway': 120,
    'ES:urban': 50, 'ES:rural': 90, 'ES:trunk': 100, 'ES:motorway': 120,
    'IT:urban': 50, 'IT:rural': 90, 'IT:trunk': 110, 'IT:motorway': 130
  };

  let ways = [];            // [{limit, coords:[[lon,lat]…]}]
  let zones = [];           // [{from, to}] en mètres le long de guidanceRoute
  let cumulative = null;    // distances cumulées de guidanceRoute
  let routeKey = null;
  let loadedUntil = -1;     // distance (m) jusqu'où les données sont chargées
  let loading = false;
  let country = null;       // 'CH', 'FR'… pour la position courante
  let countryAt = null;
  let lastFix = null;       // {point, time} pour la vitesse GPS
  let speedKmh = null;
  let currentHalo = null;   // {id, km} lu par le natif pour l'annonce vocale
  // Thor Limites : conduite libre (sans guidage).
  const FREE_RADIUS_M = 2000;   // voies chargées autour de la voiture
  const FREE_REFRESH_M = 1200;  // nouvelle requête après 1,2 km parcourus
  const FREE_MIN_GAP_MS = 20000; // au plus une requête toutes les 20 s (Overpass)
  let freeAt = 0;           // dernière position reçue hors guidage
  let freeCenter = null;    // centre de la dernière requête hors guidage
  let freeAsked = 0;
  let freeLoading = false;
  let speedState = null;    // {limit, speed, over} lu par le natif

  /* ---------- Géométrie le long du tracé ---------- */
  function buildCumulative(line) {
    const out = [0];
    for (let i = 1; i < line.length; i++) out.push(out[i - 1] + metersBetween(line[i - 1], line[i]));
    return out;
  }
  function nearestIndex(line, point) {
    let best = 0;
    let bestDistance = Infinity;
    for (let i = 0; i < line.length; i++) {
      const d = metersBetween(point, line[i]);
      if (d < bestDistance) { bestDistance = d; best = i; }
    }
    return {index: best, distance: bestDistance};
  }
  // V0.50 : distance le long du tracé via la recherche locale de car-map.js (matchRoute).
  function alongOf(point) {
    const m = typeof matchRoute === 'function' ? matchRoute(point) : null;
    return m ? m.along : cumulative[nearestIndex(guidanceRoute, point).index];
  }
  function sliceByDistance(line, from, to) {
    return line.filter((_, i) => cumulative[i] >= from && cumulative[i] <= to);
  }
  // Point de la polyligne tous les ~300 m (requête Overpass compacte).
  function thin(points, step = 300) {
    const out = [];
    let last = null;
    for (const p of points) if (!last || metersBetween(last, p) >= step) { out.push(p); last = p; }
    if (points.length && out[out.length - 1] !== points[points.length - 1]) out.push(points[points.length - 1]);
    return out;
  }
  // Décalage stable propre à chaque contrôle, entre 15 % et 85 % de la zone.
  function hashShare(lon, lat) {
    let h = 2166136261;
    for (const c of `${lon.toFixed(5)},${lat.toFixed(5)}`) h = Math.imul(h ^ c.charCodeAt(0), 16777619);
    return 0.15 + ((h >>> 0) % 7000) / 10000;
  }

  /* ---------- Limites de vitesse ---------- */
  function parseLimit(raw) {
    if (!raw) return null;
    const value = String(raw).split(';')[0].trim();
    if (IMPLICIT[value]) return IMPLICIT[value];
    if (/mph/i.test(value)) return null;
    const n = parseInt(value, 10);
    return Number.isFinite(n) && n >= 5 && n <= 150 ? n : null;
  }
  function limitAt(point) {
    let best = null;
    let bestDistance = 25; // au-delà de 25 m d'une voie connue : pas d'affichage
    const margin = 0.0004; // ≈ 30 m : les voies dont le cadre est loin sont ignorées sans calcul
    for (const way of ways) {
      const b = way.box;
      if (point[0] < b[0] - margin || point[0] > b[2] + margin || point[1] < b[1] - margin || point[1] > b[3] + margin) continue;
      for (let i = 1; i < way.coords.length; i++) {
        const d = segmentDistance(point, way.coords[i - 1], way.coords[i]);
        if (d < bestDistance) { bestDistance = d; best = way.limit; }
      }
    }
    return best;
  }
  function segmentDistance(p, a, b) {
    const k = Math.cos(p[1] * Math.PI / 180);
    const ax = (a[0] - p[0]) * k, ay = a[1] - p[1];
    const bx = (b[0] - p[0]) * k, by = b[1] - p[1];
    const dx = bx - ax, dy = by - ay;
    const t = Math.max(0, Math.min(1, -(ax * dx + ay * dy) / ((dx * dx + dy * dy) || 1e-12)));
    return Math.hypot(ax + t * dx, ay + t * dy) * 111320;
  }

  /* ---------- Données reçues (Overpass ou pont natif) ---------- */
  // data = {ways:[{maxspeed, geometry:[[lon,lat]…]}], controls:[[lon,lat]…]}
  // V0.50 : voies dédoublonnées (les tranches se chevauchent de 15 km) et oubliées une fois dépassées.
  const wayIds = new Set();
  function boxOf(coords) {
    const box = [Infinity, Infinity, -Infinity, -Infinity];
    for (const [lon, lat] of coords) {
      if (lon < box[0]) box[0] = lon; if (lat < box[1]) box[1] = lat;
      if (lon > box[2]) box[2] = lon; if (lat > box[3]) box[3] = lat;
    }
    return box;
  }
  function pruneWays(at) {
    if (!ways.some(w => w.until < at - 1500)) return;
    ways = ways.filter(w => {
      const keep = !(w.until < at - 1500);
      if (!keep && w.id != null) wayIds.delete(w.id);
      return keep;
    });
  }
  window.spiritRoadData = (data, until = Infinity) => {
    const line = guidanceRoute;
    if (!Array.isArray(line) || line.length < 2) return;
    if (!cumulative) cumulative = buildCumulative(line);
    for (const way of data.ways ?? []) {
      const limit = parseLimit(way.maxspeed);
      if (!limit || !Array.isArray(way.geometry) || way.geometry.length < 2) continue;
      if (way.id != null) {
        if (wayIds.has(way.id)) {
          const known = ways.find(w => w.id === way.id);
          if (known) known.until = Math.max(known.until, until);
          continue;
        }
        wayIds.add(way.id);
      }
      ways.push({id: way.id ?? null, limit, coords: way.geometry, box: boxOf(way.geometry), until});
    }
    for (const control of data.controls ?? []) {
      const {index, distance} = nearestIndex(line, control);
      if (distance > 60) continue; // pas sur notre route
      const at = cumulative[index];
      const urban = (limitAt(control) ?? 90) <= 50;
      const length = urban ? HALO_URBAN_M : HALO_M;
      const before = length * hashShare(control[0], control[1]);
      zones.push({from: Math.max(0, at - before), to: at + (length - before)});
    }
    zones = mergeZones(zones);
    drawHalos();
    update();
  };
  function mergeZones(list) {
    const sorted = [...list].sort((a, b) => a.from - b.from);
    const out = [];
    for (const z of sorted) {
      const last = out[out.length - 1];
      if (last && z.from <= last.to + 300) last.to = Math.max(last.to, z.to);
      else out.push({...z});
    }
    return out;
  }

  async function fetchAhead(fromM) {
    const line = guidanceRoute;
    if (loading || !navigator.onLine || !Array.isArray(line) || line.length < 2) return;
    loading = true;
    const toM = fromM + LOOKAHEAD_M;
    const poly = thin(sliceByDistance(line, fromM, toM));
    loadedUntil = toM;
    if (poly.length < 2) { loading = false; return; }
    const around = poly.map(([lon, lat]) => `${lat.toFixed(5)},${lon.toFixed(5)}`).join(',');
    // Contrôles : uniquement dans les zones France, Espagne, Italie (jamais la Suisse).
    const query = `[out:json][timeout:25];
      way(around:20,${around})["highway"]["maxspeed"];out tags geom;
      (area["ISO3166-1"="FR"][admin_level=2];area["ISO3166-1"="ES"][admin_level=2];area["ISO3166-1"="IT"][admin_level=2];)->.ok;
      node(area.ok)(around:60,${around})["highway"="speed_camera"];out skel;`;
    try {
      const response = await fetch(OVERPASS, {method: 'POST', body: 'data=' + encodeURIComponent(query),
        headers: {'Content-Type': 'application/x-www-form-urlencoded'}});
      if (!response.ok) throw new Error('Overpass ' + response.status);
      const json = await response.json();
      const data = {ways: [], controls: []};
      for (const e of json.elements ?? []) {
        if (e.type === 'way' && e.geometry) data.ways.push({id: e.id, maxspeed: e.tags?.maxspeed,
          geometry: e.geometry.map(g => [g.lon, g.lat])});
        else if (e.type === 'node') data.controls.push([e.lon, e.lat]);
      }
      window.spiritRoadData(data, toM);
    } catch (e) {
      loadedUntil = fromM; // on réessaiera à la prochaine position
    } finally {
      loading = false;
    }
  }

  async function refreshCountry(point) {
    if (countryAt && metersBetween(countryAt, point) < 3000) return;
    countryAt = point;
    try {
      const query = `[out:json][timeout:10];is_in(${point[1]},${point[0]})->.a;area.a["ISO3166-1"][admin_level=2];out tags;`;
      const response = await fetch(OVERPASS, {method: 'POST', body: 'data=' + encodeURIComponent(query),
        headers: {'Content-Type': 'application/x-www-form-urlencoded'}});
      const json = await response.json();
      country = json.elements?.[0]?.tags?.['ISO3166-1'] ?? country;
    } catch (e) { /* hors ligne : on garde le dernier pays connu */ }
    update();
  }
  // Thor Limites : voies avec limite autour de la voiture, hors guidage. Jamais de contrôle demandé.
  async function fetchAround(point) {
    const now = Date.now();
    if (freeLoading || !navigator.onLine || now - freeAsked < FREE_MIN_GAP_MS) return;
    if (freeCenter && metersBetween(freeCenter, point) < FREE_REFRESH_M) return;
    freeLoading = true;
    freeAsked = now;
    const query = `[out:json][timeout:20];
      way(around:${FREE_RADIUS_M},${point[1].toFixed(5)},${point[0].toFixed(5)})["highway"]["maxspeed"];out tags geom;`;
    try {
      const response = await fetch(OVERPASS, {method: 'POST', body: 'data=' + encodeURIComponent(query),
        headers: {'Content-Type': 'application/x-www-form-urlencoded'}});
      if (!response.ok) throw new Error('Overpass ' + response.status);
      const json = await response.json();
      if (guidanceActive) return; // le guidage a repris la main entre-temps
      const fresh = [];
      for (const e of json.elements ?? []) {
        const limit = e.type === 'way' && e.geometry ? parseLimit(e.tags?.maxspeed) : null;
        if (!limit || e.geometry.length < 2) continue;
        const coords = e.geometry.map(g => [g.lon, g.lat]);
        fresh.push({id: e.id, limit, coords, box: boxOf(coords), until: Infinity});
      }
      ways = fresh;
      wayIds.clear();
      freeCenter = point;
      console.log(`[SpiritLimite] ${fresh.length} voies avec limite autour de la voiture`);
    } catch (e) {
      /* hors ligne ou Overpass saturé : nouvel essai après le délai */
    } finally {
      freeLoading = false;
    }
    update();
  }
  function onFreePosition(point, nativeSpeed) {
    if (!point) { freeAt = 0; update(); return; }
    if (!freeAt) freeCenter = null; // retour en conduite libre : on recharge autour de la voiture
    freeAt = Date.now();
    measureSpeed(point, nativeSpeed);
    refreshCountry(point);
    fetchAround(point);
    update();
  }
  window.spiritSpeedState = () => speedState;

  // Lu par CarMapSurface.haloState() après chaque position (annonce « Halo Spirit »).
  window.spiritHaloState = () => currentHalo;
  // Pour les tests et pour le natif s'il connaît déjà le pays.
  window.spiritCountry = code => { country = code; update(); };

  /* ---------- Affichage ---------- */
  let drawnHalo;
  function drawHalos() {
    const source = map.getSource('spirit-halo');
    if (!source) return;
    const hidden = country === 'CH' || !cumulative;
    if (drawnHalo?.source === source && drawnHalo.route === cumulative &&
        drawnHalo.zones === zones && drawnHalo.hidden === hidden) return;
    drawnHalo = {source, route: cumulative, zones, hidden};
    const features = hidden ? [] : zones.map(z => ({type: 'Feature', properties: {},
      geometry: {type: 'LineString', coordinates: sliceByDistance(guidanceRoute, z.from, z.to)}}))
      .filter(f => f.geometry.coordinates.length > 1);
    source.setData({type: 'FeatureCollection', features});
  }

  function update() {
    const box = document.querySelector('#speed-box');
    const sign = document.querySelector('#speed-sign');
    const badge = document.querySelector('#halo-badge');
    if (!box || !sign || !badge) return;
    const point = vehicle;
    const driving = guidanceActive || (freeAt && Date.now() - freeAt < 15000);
    const limit = driving && point ? limitAt(point) : null;
    const hasSpeed = driving && Number.isFinite(speedKmh);
    box.hidden = !limit && !hasSpeed;
    sign.hidden = !limit;
    document.querySelector('#speed-now').textContent = hasSpeed ? Math.round(speedKmh) : '—';
    if (limit) document.querySelector('#speed-limit').textContent = limit;
    const over = limit && hasSpeed ? speedKmh - limit : -1;
    box.dataset.state = over > 10 ? 'danger' : over > 5 ? 'warn' : 'ok';
    speedState = limit && hasSpeed ? {limit, speed: Math.round(speedKmh), over: Math.round(over)} : null;
    let inside = null;
    if (guidanceActive && point && cumulative && country !== 'CH') {
      const at = alongOf(point);
      inside = zones.find(z => at >= z.from && at <= z.to);
      if (inside) {
        const left = (inside.to - at) / 1000;
        document.querySelector('#halo-left').textContent =
          left.toLocaleString('fr-FR', {maximumFractionDigits: 1}) + ' km';
      }
    }
    const wasHidden = badge.hidden;
    badge.hidden = !inside;
    if (wasHidden !== badge.hidden) placeOverlays();
    currentHalo = inside ? {id: Math.round(inside.from),
      km: Math.round((inside.to - alongOf(point)) / 100) / 10} : null;
    drawHalos();
  }

  function measureSpeed(point, nativeSpeed) {
    const now = Date.now();
    if (Number.isFinite(nativeSpeed)) speedKmh = nativeSpeed;
    else if (lastFix && now - lastFix.time > 500) {
      const kmh = metersBetween(lastFix.point, point) / ((now - lastFix.time) / 1000) * 3.6;
      if (kmh < 250) speedKmh = speedKmh == null ? kmh : speedKmh * 0.6 + kmh * 0.4;
    }
    lastFix = {point, time: now};
  }
  function onPosition(point, nativeSpeed) {
    if (!point) return;
    freeAt = 0;
    measureSpeed(point, nativeSpeed);
    refreshCountry(point);
    if (cumulative) {
      const at = alongOf(point);
      pruneWays(at);
      if (at > loadedUntil - (LOOKAHEAD_M - REFRESH_M)) fetchAhead(at);
    }
    update();
  }

  /* ---------- Branchement sur les ponts existants ---------- */
  const baseRoute = window.spiritGuidanceRoute;
  window.spiritGuidanceRoute = coordinates => {
    baseRoute(coordinates);
    const key = Array.isArray(coordinates) ? coordinates.length + ':' + JSON.stringify(coordinates[0]) +
      JSON.stringify(coordinates[coordinates.length - 1]) : null;
    if (key === routeKey) return;
    routeKey = key;
    ways = [];
    wayIds.clear();
    zones = [];
    loadedUntil = -1;
    cumulative = Array.isArray(coordinates) && coordinates.length > 1 ? buildCumulative(coordinates) : null;
    drawHalos();
    if (cumulative) fetchAhead(vehicle ? cumulative[nearestIndex(coordinates, vehicle).index] : 0);
  };
  // 6e paramètre facultatif : vitesse du véhicule en km/h (SYNC ou GPS natif).
  const baseGuidance = window.spiritGuidance;
  window.spiritGuidance = (message, target, point, meters, soc, speed) => {
    baseGuidance(message, target, point, meters, soc, speed); // V0.56 : vitesse pour le mouvement de Spirit
    if (message) onPosition(point, speed);
    else update();
  };
  // Thor Limites : position hors guidage (3e paramètre facultatif : vitesse en km/h).
  const basePosition = window.spiritPosition;
  window.spiritPosition = (point, bearing = null, speed = null) => {
    basePosition(point, bearing);
    if (!guidanceActive) onFreePosition(point, speed);
  };
  map.on('load', () => {
    map.addSource('spirit-halo', {type: 'geojson', data: {type: 'FeatureCollection', features: []}});
    map.addLayer({id: 'spirit-halo-glow', type: 'line', source: 'spirit-halo',
      layout: {'line-cap': 'round', 'line-join': 'round'},
      paint: {'line-color': '#ffb547', 'line-width': 26, 'line-blur': 12, 'line-opacity': 0.55}}, 'spirit-route');
    map.addLayer({id: 'spirit-halo', type: 'line', source: 'spirit-halo',
      layout: {'line-cap': 'round', 'line-join': 'round'},
      paint: {'line-color': '#ffc46b', 'line-width': 9}}, 'spirit-station');
    drawHalos();
  });
})();
