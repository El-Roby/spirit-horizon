import { director, initial } from './camera.mjs';
import { journey } from './journey.mjs';
import { planner } from './planner.mjs';
import { simulation, tripAt } from './trip.mjs';

const byId = id => document.getElementById(id);
const spirit = byId('spirit');
const details = byId('vehicle-details');
const explore = byId('explore');
const reset = byId('reset');
const tripButton = byId('trip');
const scenarioButtons = byId('scenario-row').querySelectorAll('button');
let departure = simulation.startPercent;
const retry = byId('retry');
const reduced = matchMedia('(prefers-reduced-motion: reduce)');
const mobile = matchMedia('(pointer: coarse), (max-width: 760px)').matches;
const compact = matchMedia('(max-width: 760px) and (orientation: portrait)');
let map;
let camera;
let trip;
let planning;
let timer;
const dem = {
  type: 'raster-dem',
  tiles: ['https://s3.amazonaws.com/elevation-tiles-prod/terrarium/{z}/{x}/{y}.png'],
  tileSize: 256,
  maxzoom: 15,
  encoding: 'terrarium',
  attribution: 'Relief © <a href="https://registry.opendata.aws/terrain-tiles/">Terrain Tiles</a>'
};

function cinematicPalette() {
  const colors = {
    background: ['background-color', '#ada89a'],
    landcover_wood: ['fill-color', '#516c59'],
    landcover_grass: ['fill-color', '#899477'],
    landcover_ice: ['fill-color', '#e3e9f0'],
    water: ['fill-color', '#618ba5'],
    park: ['fill-color', '#9aab8b']
  };
  for (const [id, [property, color]] of Object.entries(colors)) {
    if (map.getLayer(id)) map.setPaintProperty(id, property, color);
  }
  for (const layer of map.getStyle().layers) {
    if (layer['source-layer'] === 'poi' || layer.type === 'fill-extrusion') {
      map.setLayoutProperty(layer.id, 'visibility', 'none');
    } else if (layer.id.startsWith('highway-shield') || layer.id === 'label_village') {
      map.setLayerZoomRange(layer.id, Math.max(layer.minzoom ?? 0, 12.3), layer.maxzoom ?? 24);
    }
  }

  map.addSource('terrain-shade', { ...dem, maxzoom: mobile ? 11 : 13, attribution: undefined });
  map.addLayer({
    id: 'alpine-light',
    type: 'hillshade',
    source: 'terrain-shade',
    paint: {
      'hillshade-exaggeration': 0.49,
      'hillshade-illumination-direction': 290,
      'hillshade-illumination-anchor': 'map',
      'hillshade-shadow-color': '#182438',
      'hillshade-highlight-color': '#ffe8c8'
    }
  }, map.getLayer('water') ? 'water' : undefined);
}
let ready = false;
let gotTerrain = false;
let contextLost = false;

function notice(message, canRetry = false) {
  byId('status').textContent = message;
  byId('notice').hidden = !message;
  retry.hidden = !canRetry;
}

function setExpanded(expanded) {
  spirit.setAttribute('aria-expanded', String(expanded));
  details.hidden = !expanded;
}

function setPlayback(active) {
  byId('play-icon').textContent = active ? '■' : '▶';
  byId('play-label').textContent = active ? 'Arrêter' : 'Explorer le relief';
}

function stopPlayback() {
  if (camera?.active) camera.stop();
}

function enable(enabled) {
  explore.disabled = reset.disabled = tripButton.disabled = byId('plan-open').disabled = !enabled;
}

const distanceFormat = new Intl.NumberFormat('fr-FR', { minimumFractionDigits: 1, maximumFractionDigits: 1 });
const tripLabels = {
  idle: ['Trajet démo', ''],
  playing: ['Pause trajet', 'Trajet simulé en cours'],
  paused: ['Reprendre', 'Simulation en pause'],
  charging: ['Recharger', 'Arrêt à la borne fictive. Recharge simulée disponible.'],
  finished: ['Rejouer', 'Arrivée simulée à Argentière']
};

function showTrip(state, current) {
  const active = state !== 'idle';
  const [label, announcement] = tripLabels[state];
  if (tripButton.textContent !== label) {
    tripButton.textContent = label;
    byId('trip-state').textContent = announcement;
  }
  byId('scenario-row').hidden = active;
  byId('reserve-warning').hidden = !active || current.arrivalPercent >= simulation.reservePercent;
  byId('charging-stop').hidden = state !== 'charging';
  byId('trip-route').hidden = byId('trip-battery-row').hidden = !active;
  byId('trip-route').textContent = state === 'finished' ? 'Arrivée simulée · Argentière' : 'Les Houches → Argentière';
  byId('stat-primary').textContent = active ? distanceFormat.format(current.remainingKm) + ' km' : departure + ' %';
  byId('label-primary').textContent = active ? 'Restants' : 'Batterie';
  byId('stat-secondary').textContent = active ? Math.round(current.arrivalPercent) + ' %' : (departure === 12 ? '43 km' : '315 km');
  byId('label-secondary').textContent = active ? 'À l’arrivée' : 'Autonomie';
  document.querySelector('.battery div').style.width = (active ? current.batteryPercent : departure) + '%';
  byId('trip-battery').textContent = Math.round(current.batteryPercent) + ' %';
}

function init() {
  try {
    map = new globalThis.maplibregl.Map({
      container: 'map',
      style: 'https://tiles.openfreemap.org/styles/liberty',
      ...initial,
      antialias: !mobile,
      attributionControl: false,
      pixelRatio: Math.min(devicePixelRatio || 1, mobile ? 1.4 : 2),
      maxPitch: 85,
      locale: {
        'NavigationControl.ZoomIn': 'Zoom avant',
        'NavigationControl.ZoomOut': 'Zoom arrière',
        'NavigationControl.ResetBearing': 'Réorienter au nord',
        'AttributionControl.ToggleAttribution': 'Afficher les crédits cartographiques'
      }
    });
    map.addControl(new maplibregl.AttributionControl({ compact: mobile }), 'bottom-left');
    map.addControl(new maplibregl.NavigationControl({ visualizePitch: true }), 'top-right');
    camera = director(map, setPlayback);
    trip = journey(map, showTrip);
    planning = planner(map, {
      portrait: compact, reduced,
      onStart: () => {
        camera.stop();
        trip.reset();
        setExpanded(false);
      },
      onExit: () => camera.reset(reduced.matches)
    });
    for (const event of ['pointerdown', 'touchstart', 'wheel', 'keydown']) {
      map.getContainer().addEventListener(event, stopPlayback, { capture: true, passive: true });
    }
    map.getCanvas().addEventListener('webglcontextlost', () => {
      contextLost = true;
      enable(false);
      stopPlayback();
      trip.pause();
      notice('Affichage 3D interrompu.', true);
    });
    map.getCanvas().addEventListener('webglcontextrestored', () => {
      contextLost = false;
      if (ready) {
        enable(true);
        notice('');
      }
    });
    map.on('load', () => {
      map.addSource('terrain-dem', dem);
      cinematicPalette();
      map.setTerrain({ source: 'terrain-dem', exaggeration: 1.35 });
      trip.addLayers();
      planning.addLayers();
      map.setSky?.({
        'sky-color': '#455578',
        'sky-horizon-blend': 0.55,
        'horizon-color': '#f7b99d',
        'horizon-fog-blend': 0.48,
        'fog-color': '#aea9be',
        'fog-ground-blend': 0.17
      });
    });
    map.on('sourcedata', event => {
      if (event.sourceId === 'terrain-dem' && event.tile?.state === 'loaded') gotTerrain = true;
    });
    map.on('idle', () => {
      if (!gotTerrain || ready || contextLost) return;
      clearTimeout(timer);
      ready = true;
      enable(true);
      notice('');
      planning.showImported();
    });
    map.on('error', event => {
      console.warn('Carte Spirit Horizon', event.error);
    });
    timer = setTimeout(() => {
      if (!ready) notice('Le relief 3D ne se charge pas. Vérifiez la connexion.', true);
    }, 18000);
  } catch {
    notice('Carte 3D indisponible. Vérifiez la connexion et la prise en charge de WebGL.', true);
  }
}

spirit.addEventListener('click', () => setExpanded(details.hidden));
document.addEventListener('keydown', event => {
  if (event.key !== 'Escape') return;
  stopPlayback();
  trip?.pause();
  if (!details.hidden) {
    setExpanded(false);
    spirit.focus();
  }
});
document.addEventListener('visibilitychange', () => {
  if (document.hidden) {
    stopPlayback();
    trip?.pause();
  }
});
reduced.addEventListener('change', stopPlayback);
explore.addEventListener('click', () => {
  if (camera.active) camera.stop();
  else {
    trip.reset();
    setExpanded(false);
    camera.start(compact.matches, reduced.matches);
  }
});
reset.addEventListener('click', () => {
  trip.reset();
  camera.reset(reduced.matches);
});
tripButton.addEventListener('click', () => {
  stopPlayback();
  trip.toggle({ portrait: compact.matches, reduced: reduced.matches, departure });
});
byId('skip-charge').addEventListener('click', () => {
  trip.finishStop(false);
  tripButton.focus();
});
for (const button of scenarioButtons) {
  button.addEventListener('click', () => {
    departure = Number(button.dataset.departure);
    for (const option of scenarioButtons) {
      option.setAttribute('aria-pressed', String(option === button));
    }
    showTrip('idle', tripAt(0, false, departure));
  });
}
retry.addEventListener('click', () => location.reload());
init();
