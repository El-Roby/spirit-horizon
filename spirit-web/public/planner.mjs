import { distanceBetween, locateNextStop, observeConsumption, readLiveSample } from './live-route.mjs';
import { readBatteryImport } from './battery-import.mjs';
import { chargeOption, chargeTime, countries, directPlan, estimate, geocode, nearbyOptions, parseNetworks, planWithStop } from './planner-api.mjs';

const byId = id => document.getElementById(id);
const feature = (geometry, properties = {}) => ({ type: 'Feature', properties, geometry });
const collection = features => ({ type: 'FeatureCollection', features });
const decimal = new Intl.NumberFormat('fr-FR', { maximumFractionDigits: 1 });
const signed = new Intl.NumberFormat('fr-FR', { maximumFractionDigits: 1, signDisplay: 'exceptZero' });
const percent = value => value < 0 ? 'Hors autonomie' : Math.round(value) + ' % à l’arrivée';
const kilometers = value => decimal.format(value) + ' km';

const duration = minutes => {
  if (minutes < 60) return minutes + ' min';
  const hours = Math.floor(minutes / 60);
  const rest = minutes % 60;
  return hours + ' h' + (rest ? ' ' + String(rest).padStart(2, '0') : '');
};
const range = (fast, slow) => fast === slow ? duration(fast) : duration(fast) + ' à ' + duration(slow);

export function planner(map, { portrait, reduced, onStart, onExit }) {
  const open = byId('plan-open');
  const dash = byId('dash');
  const dashOpen = byId('dash-open');
  const main = dash.closest('main');
  let dashMode = false;
  let dashShown = false;

  function toggleDash(show) {
    dashShown = show;
    dash.hidden = !show;
    main.classList.toggle('dash-shown', show);
    dashOpen.setAttribute('aria-pressed', String(show));
    renderDash();
  }

  function renderDash() {
    if (!dashShown) return;
    const batteryFresh = Number.isFinite(liveSample?.battery) && liveSample.battery >= 0 &&
      liveSample.battery <= 100 && Date.now() - liveSample.batteryAt <= 18000 &&
      liveSample.batteryAt <= Date.now() + 5000;
    const battery = batteryFresh ? liveSample.battery : activePlan?.battery;
    byId('dash-soc').textContent = Number.isFinite(battery) ? decimal.format(battery) + ' %' : '— %';
    byId('dash-battery-source').textContent = batteryFresh ? 'Batterie · ' + (liveSample.batterySource === 'sync' ? 'via SYNC' : 'Vgate en direct') :
      Number.isFinite(battery) ? 'Batterie au départ' : 'En attente du Vgate';
    byId('dash-battery-level').style.width = (Number.isFinite(battery) ? battery : 0) + '%';
    const consumption = observedConsumption ?? activePlan?.consumption;
    const remainingRange = byId('dash-range');
    remainingRange.hidden = !Number.isFinite(battery) || !(consumption > 0);
    remainingRange.textContent = remainingRange.hidden ? '' :
      Math.round(battery * activePlan.profile.capacity / consumption) + ' km d’autonomie estimée';
    byId('dash-consumption').textContent = observedConsumption === undefined ?
      'Mustang Mach‑E RWD · 70 kWh' : decimal.format(observedConsumption) + ' kWh/100 km estimés';
    const station = carStation();
    const context = activePlan && liveContext;
    const km = station?.km ?? context?.progress.remainingKm ?? activePlan?.direct.km;
    const arrival = station?.arrival ?? (context ?
      estimate(context.sample.battery, km, context.consumption, activePlan.profile.capacity) : activePlan?.directArrival);
    byId('dash-label').textContent = station ? 'Prochaine recharge' : 'Destination';
    byId('dash-target').textContent = station ? station.name + ' · ' + stop.stops[carStopIndex].station.power + ' kW' :
      activePlan?.end.label ?? 'Choisis une destination';
    byId('dash-metrics').hidden = !activePlan;
    byId('dash-distance').textContent = Number.isFinite(km) ? kilometers(km) : '—';
    byId('dash-arrival').textContent = Number.isFinite(arrival) && arrival >= 0 ?
      decimal.format(arrival) + ' %' : '—';
    byId('dash-arrival-label').textContent = arrival < 0 ? 'Hors autonomie estimée' : 'À l’arrivée · estimé';
    const destination = byId('dash-destination');
    destination.hidden = !station;
    if (station) {
      byId('dash-destination-name').textContent = activePlan.end.label;
      byId('dash-destination-soc').textContent = stop.arrival >= 0 ? decimal.format(stop.arrival) + ' % au plan' : '—';
    }
    const alert = byId('dash-alert');
    const message = activePlan && context && (liveAlert.textContent || (arrival < 0 ? 'Arrêt de recharge nécessaire.' : ''));
    if (alert.textContent !== (message || '')) alert.textContent = message || '';
    alert.hidden = !message;
    byId('dash-details').hidden = !activePlan;
    byId('dash-ahead').hidden = !context || Boolean(lastCheck?.pending);
    const guide = byId('dash-guide');
    const target = station ? [station.longitude, station.latitude] : activePlan?.end.coordinates;
    guide.hidden = !nativeGps || !target || !(arrival >= 0);
    if (!guide.hidden) guide.href = '/navigate?lng=' + target[0] + '&lat=' + target[1];
  }
  const dialog = byId('plan-dialog');
  const form = byId('plan-form');
  const submit = byId('plan-submit');
  const confirm = byId('plan-confirm');
  const startChoice = byId('plan-start-choice');
  const endChoice = byId('plan-end-choice');
  const error = byId('plan-error');
  const result = byId('plan-result');
  const status = byId('plan-status');
  const directButton = byId('plan-direct');
  const chargeButton = byId('plan-charge');
  const alternativesButton = byId('plan-alternatives');
  const alternativesPanel = byId('plan-alt-panel');
  const alternativesStatus = byId('plan-alt-status');
  const alternativesList = byId('plan-alt-list');
  const alternativeDetail = byId('plan-alt-detail');
  const applyAlternative = byId('plan-alt-apply');
  let alternatives = [];
  let selectedAlternative = null;
  let replacing = false;
  let manualStop = false;
  const livePanel = byId('plan-live');
  const liveStatus = byId('plan-live-status');
  const liveNext = byId('plan-live-next');
  const liveAlert = byId('plan-live-alert');
  const liveButton = byId('plan-live-options');
  const liveAhead = byId('plan-live-ahead');
  const liveConsumption = byId('plan-live-consumption');
  const liveNavigation = byId('plan-live-navigation');
  let consumptionAnchor;
  let observedConsumption;
  let liveContext;
  let carRoute;
  let carStopIndex = 0;
  let liveSample;
  let nativeGps = false;
  let gpsOrigin;
  let gpsRequest = 0;
  let waitingForGps = false;
  let liveWarning;
  let lastCheck;
  let alternativePlan;
  let liveAlternative;
  let alternativeRevision = 0;
  let activePlan;
  let stop;
  let revision = 0;
  let lookupRevision = 0;
  let pending = false;
  let locations;
  let queryVersion = 0;
  const batteryInput = form.elements.namedItem('battery');
  const networks = form.elements.namedItem('networks');
  try {
    const previousNetworks = localStorage.getItem('spirit.fastNetworks');
    if (previousNetworks !== null) networks.value = previousNetworks;
  } catch {}
  const batterySource = byId('plan-battery-source');
  let imported;
  let openImported = false;
  let mapReady = false;

  function receiveBattery() {
    if (new URLSearchParams(location.hash.slice(1)).get('spirit') !== 'vgate') return;
    imported = readBatteryImport(location.hash);
    history.replaceState(null, '', location.pathname + location.search);
    if (imported) {
      batteryInput.value = imported.battery;
      batterySource.textContent = 'Lu via Vgate à ' + new Intl.DateTimeFormat('fr-FR', {
        hour: '2-digit', minute: '2-digit'
      }).format(imported.measuredAt) + ' · valeur modifiable';
    } else {
      batteryInput.value = '';
      batterySource.textContent = 'Lecture Vgate expirée ou invalide. Renvoie une mesure ou saisis la batterie.';
    }
    batterySource.hidden = false;
    openImported = true;
    if (mapReady) showImported();
  }

  function showImported() {
    mapReady = true;
    if (!openImported) return;
    openImported = false;
    if (!dialog.open) dialog.showModal();
  }

  receiveBattery();
  window.addEventListener('hashchange', receiveBattery);
  batteryInput.addEventListener('input', () => { batterySource.hidden = true; });

  function resetLocations() {
    locations = null;
    confirm.hidden = startChoice.disabled = endChoice.disabled = true;
    if (!pending) submit.textContent = 'Rechercher les lieux';
    error.textContent = '';
  }

  function fillPlaces(select, places) {
    select.replaceChildren(new Option('Choisir un lieu…', ''));
    for (const [index, place] of places.entries()) select.add(new Option(place.label, String(index)));
    select.disabled = false;
    if (places.length === 1) select.value = '0';
  }

  function addLayers() {
    map.addSource('alternative-stations', { type: 'geojson', data: collection([]) });
    map.addSource('planned-route', { type: 'geojson', data: collection([]) });
    const line = ['!=', ['geometry-type'], 'Point'];
    for (const [id, color, width] of [
      ['planned-outline', '#101c32', 8],
      ['planned-line', ['case', ['has', 'charge'], '#c9f9ab', '#75e9ff'], 4.5]
    ]) {
      map.addLayer({
        id, type: 'line', source: 'planned-route', filter: line,
        layout: { 'line-cap': 'round', 'line-join': 'round' },
        paint: { 'line-color': color, 'line-width': width }
      });
    }
    map.addLayer({
      id: 'planned-stops', type: 'circle', source: 'planned-route',
      filter: ['==', ['geometry-type'], 'Point'],
      paint: {
        'circle-radius': ['case', ['has', 'charge'], 8, 5],
        'circle-color': ['case', ['has', 'charge'], '#c9f9ab', '#75e9ff'],
        'circle-stroke-color': '#101c32', 'circle-stroke-width': 2
      }
    });
    map.addLayer({
      id: 'alternative-stations', type: 'circle', source: 'alternative-stations',
      paint: {
        'circle-radius': ['case', ['get', 'selected'], 10, 7],
        'circle-color': '#ffd38a', 'circle-stroke-color': '#101c32', 'circle-stroke-width': 2
      }
    });
    map.on('click', 'alternative-stations', event => showAlternative(alternatives[event.features[0].properties.index]));

  }

  function drawAlternatives() {
    map.getSource('alternative-stations').setData(collection(alternativesPanel.hidden ? [] :
      alternatives.map((option, index) => feature({ type: 'Point', coordinates: option.station.point }, {
        index, selected: option === selectedAlternative
      }))));
  }

  function showAlternative(option) {
    if (!option || replacing) return;
    selectedAlternative = option;
    const { station, first, atStation, extraKm, extraMinutes } = option;
    byId('plan-alt-name').textContent = station.name + (station.address ? ' · ' + station.address : '');
    byId('plan-alt-info').textContent = kilometers(first.km) + (liveAlternative ? ' depuis la position relevée' : ' depuis le départ') + ' · CCS ' +
      decimal.format(station.power) + ' kW · ' + decimal.format(atStation) +
      ' % estimés à la borne · Écart avec le direct ' + signed.format(extraKm) +
      ' km / ' + signed.format(Math.round(extraMinutes)) + ' min.';
    alternativeDetail.hidden = false;
    for (const [index, button] of [...alternativesList.children].entries()) {
      button.setAttribute('aria-pressed', String(alternatives[index] === option));
    }
    drawAlternatives();
    alternativeDetail.scrollIntoView({ block: 'nearest' });
  }

  function closeAlternatives() {
    alternativeRevision += 1;
    alternativePlan = liveAlternative = null;
    alternativesPanel.hidden = true;
    alternativesButton.setAttribute('aria-expanded', 'false');
    alternativeDetail.hidden = true;
    selectedAlternative = null;
    drawAlternatives();
  }

  function displayAlternatives(available, plan, live = null) {
    alternativePlan = plan;
    liveAlternative = live;
    alternatives = available;
    selectedAlternative = null;
    alternativeDetail.hidden = true;
    alternativesPanel.hidden = false;
    alternativesButton.setAttribute('aria-expanded', 'true');
    alternativesList.replaceChildren();
    byId('plan-alt-context').textContent = live ?
      'Distances depuis la dernière position GPS utilisée pour ce calcul.' :
      'Distances depuis le départ du plan. Actualise le départ et la batterie si tu es déjà en route.';
    for (const option of alternatives) {
      const button = document.createElement('button');
      button.type = 'button';
      button.setAttribute('aria-pressed', 'false');
      button.dataset.country = option.station.country ?? 'FR';
      button.textContent = kilometers(option.first.km) + ' · ' + option.station.name;
      button.addEventListener('click', () => showAlternative(option));
      alternativesList.append(button);
    }
    alternativesStatus.textContent = alternatives.length ?
      'Alternatives rapides repérées. Disponibilité et services à vérifier.' :
      'Aucune autre borne rapide atteignable trouvée.';
    drawAlternatives();
  }

  alternativesButton.addEventListener('click', async () => {
    if (!activePlan || replacing) return;
    if (!alternativesPanel.hidden) { closeAlternatives(); return; }
    const plan = activePlan;
    const id = ++alternativeRevision;
    displayAlternatives([], plan);
    alternativesStatus.textContent = 'Recherche des bornes rapides atteignables…';
    try {
      const available = await nearbyOptions(plan);
      if (id !== alternativeRevision) return;
      const firstStop = stop?.stops[0]?.station.point.join(',');
      displayAlternatives(available.filter(option => option.station.point.join(',') !== firstStop), plan);
    } catch (failure) {
      if (id === alternativeRevision) alternativesStatus.textContent = failure.message;
    }
  });

  function updateLive() {
    if (livePanel.hidden || !activePlan) return;
    const sample = readLiveSample(liveSample);
    liveWarning = liveContext = null;
    liveButton.hidden = liveAhead.hidden = liveNext.hidden = liveConsumption.hidden = liveNavigation.hidden = true;
    if (!sample) {
      consumptionAnchor = undefined;
      liveStatus.textContent = 'Suivi direct · En attente du GPS ou du Vgate';
      if (!lastCheck?.pending) liveAlert.textContent = '';
      return;
    }
    liveStatus.textContent = 'En direct · ' + decimal.format(sample.battery) + ' % via ' + (sample.batterySource === 'sync' ? 'SYNC' : 'Vgate');
    const chargedRoute = chargeButton.getAttribute('aria-pressed') === 'true' && stop;
    const legs = chargedRoute ? stop.legs : [activePlan.direct];
    const progress = locateNextStop(legs, chargedRoute ? stop.stops.length : 0, sample.point);
    if (!progress) {
      consumptionAnchor = undefined;
      if (!lastCheck?.pending) liveAlert.textContent = 'Position hors du trajet prévu.';
      return;
    }
    if (chargedRoute) carStopIndex = progress.next;
    const reading = observeConsumption(consumptionAnchor, { ...sample, at: liveSample.positionAt },
      progress, activePlan.profile.capacity);
    consumptionAnchor = reading.anchor;
    if (reading.observed !== undefined) {
      observedConsumption = observedConsumption === undefined ? reading.observed :
        0.65 * observedConsumption + 0.35 * reading.observed;
    }
    const consumption = observedConsumption ?? activePlan.consumption;
    liveConsumption.textContent = decimal.format(consumption) + ' kWh/100 km · ' +
      (observedConsumption === undefined ? 'hypothèse de départ' : 'estimés d’après ce trajet');
    liveConsumption.hidden = false;
    if (progress.remainingKm < 1) {
      if (!lastCheck?.pending) liveAlert.textContent = '';
      return;
    }
    const next = progress.next === null ? null : stop.stops[progress.next].station;
    const target = next?.point ?? activePlan.end.coordinates;
    const key = target.join(',');
    const projected = estimate(sample.battery, progress.remainingKm, consumption, activePlan.profile.capacity);
    const prediction = projected < 0 ? 'Hors autonomie estimée' : decimal.format(projected) +
      (next ? ' % estimés à la borne' : ' % estimés à destination');
    const nextText = (next?.name ?? activePlan.end.label) + ' · ' + kilometers(progress.remainingKm) + ' · ' + prediction;
    if (liveNext.textContent !== nextText) liveNext.textContent = nextText;
    liveNext.hidden = false;
    liveNavigation.href = '/navigate?lng=' + target[0] + '&lat=' + target[1];
    liveNavigation.textContent = next ? 'Guider vers la borne avec Maps' : 'Guider à destination avec Maps';
    liveNavigation.hidden = projected < 0;
    liveContext = { sample, progress, key, consumption };
    liveAhead.hidden = Boolean(lastCheck?.pending);
    if (sample.battery > 20 || projected >= 15) {
      if (!lastCheck?.pending) liveAlert.textContent = '';
      return;
    }
    const check = lastCheck?.key === key ? lastCheck : null;
    liveWarning = liveContext;
    const message = check?.message || 'Marge sous 15 %.';
    if (liveAlert.textContent !== message) liveAlert.textContent = message;
    liveButton.hidden = Boolean(check?.pending);
    liveButton.textContent = check?.alternatives?.length ? 'Voir les bornes plus tôt' : 'Chercher une borne plus tôt';
    if (!check || !check.pending && Date.now() - check.at > 180000) void searchLive(false);
  }

  async function searchLive(show) {
    const warning = show ? liveContext : liveWarning;
    if (!warning || !activePlan || lastCheck?.pending || replacing) return;
    if (show && lastCheck?.key === warning.key && lastCheck.alternatives?.length &&
        Date.now() - lastCheck.at < 120000 &&
        distanceBetween(warning.sample.point, lastCheck.origin) < 2 &&
        Math.abs(warning.sample.battery - lastCheck.battery) <= 1) {
      displayAlternatives(lastCheck.alternatives, lastCheck.plan, lastCheck);
      alternativesPanel.scrollIntoView({block:'nearest'});
      return;
    }
    const id = revision;
    const base = activePlan;
    const check = { key: warning.key, pending: true, at: Date.now(), origin: warning.sample.point,
      battery: warning.sample.battery, message: 'Recherche d’une borne plus tôt…' };
    lastCheck = check;
    const alternativesId = show ? ++alternativeRevision : null;
    if (show) {
      displayAlternatives([], base, check);
      alternativesStatus.textContent = check.message;
    }
    updateLive();
    liveAlert.textContent = check.message;
    try {
      check.plan = await directPlan({
        start: { coordinates: check.origin, label: 'Position GPS', live: true },
        end: base.end, battery: check.battery, consumption: warning.consumption,
        reserve: base.reserve, preferred: base.preferred
      });
      check.alternatives = (await nearbyOptions(check.plan)).filter(option => {
        const ahead = locateNextStop([check.plan.direct], 1, option.station.point, 6);
        return ahead && check.plan.direct.km - ahead.remainingKm > 1 &&
          option.first.km + 1 < warning.progress.remainingKm && option.atStation >= 5 &&
          option.station.point.join(',') !== warning.key;
      });
      check.message = check.alternatives.length ?
        'Une borne rapide plus tôt est disponible dans le planificateur.' :
        'Aucune CCS plus tôt trouvée avec au moins 5 % estimés. Vérifie les options de recharge à proximité.';
    } catch (failure) {
      check.message = failure.message;
    } finally {
      check.pending = false;
      if (id === revision) {
        updateLive();
        if (show && alternativesId === alternativeRevision && liveContext?.key === check.key) {
          displayAlternatives(check.alternatives ?? [], check.plan ?? base, check);
          if (!check.alternatives?.length) alternativesStatus.textContent = check.message;
          alternativesPanel.scrollIntoView({block:'nearest'});
        }
      }
    }
  }

  function carStation() {
    if (!activePlan || !stop || chargeButton.getAttribute('aria-pressed') !== 'true' ||
        carStopIndex === null) return null;
    const item = stop.stops[carStopIndex];
    if (!item) return null;
    const { station, atStation } = item;
    const live = liveContext?.progress.next === carStopIndex &&
      liveContext.key === station.point.join(',');
    const km = live ? liveContext.progress.remainingKm : stop.legs[carStopIndex].km;
    const arrival = live ? estimate(liveContext.sample.battery, km, liveContext.consumption,
      activePlan.profile.capacity) : atStation;
    return { name: station.name, longitude: station.point[0], latitude: station.point[1],
      km, arrival, live, route: stop.legs[carStopIndex].geometry.coordinates };
  }

  window.spiritReceiveLive = sample => {
    nativeGps = true;
    liveSample = sample;
    if (waitingForGps && dialog.open) acceptGps(sample);
    livePanel.hidden = false;
    updateLive();
    renderDash();
    return carStation();
  };
  window.setInterval(() => {
    updateLive();
    renderDash();
  }, 5000);
  liveButton.addEventListener('click', () => searchLive(true));
  liveAhead.addEventListener('click', () => searchLive(true));

  async function applySelectedAlternative() {
    if (!activePlan || !selectedAlternative || replacing) return;
    const id = revision;
    const base = alternativePlan;
    const fix = liveAlternative;
    const current = readLiveSample(liveSample);
    if (fix && (!current || Date.now() - fix.at >= 120000 ||
        distanceBetween(current.point, fix.origin) >= 2 || Math.abs(current.battery - fix.battery) > 1)) {
      alternativesStatus.textContent = 'La position ou la batterie a changé. Relance la recherche.';
      return;
    }
    replacing = applyAlternative.disabled = alternativesButton.disabled = true;
    alternativesStatus.textContent = 'Recalcul des étapes après cette borne…';
    try {
      const option = await planWithStop(base, selectedAlternative);
      if (id !== revision) return;
      if (!option) {
        alternativesStatus.textContent = 'Aucune suite trouvée avec cette borne et ta réserve. Le plan actuel est conservé.';
        return;
      }
      manualStop = true;
      if (fix) {
        activePlan = base;
        consumptionAnchor = undefined;
        lastCheck = null;
        byId('plan-places').textContent = 'Position GPS → ' + base.end.label;
        byId('plan-model').textContent = 'Batterie au recalcul : ' + decimal.format(base.battery) +
          ' % · ' + decimal.format(base.consumption) + ' kWh/100 km retenus · réserve de ' + base.reserve + ' %.';
        directButton.querySelector('span').textContent = percent(base.directArrival);
      }
      stop = option;
      chargeButton.querySelector('span').textContent = percent(stop.arrival);
      chargeButton.hidden = false;
      status.textContent = 'Premier arrêt choisi · ' + stop.stops.length + ' arrêt(s) au total. Disponibilité à vérifier.';
      closeAlternatives();
      select(true);
      if (dashMode) toggleDash(true);
      else chargeButton.focus();
      return true;
    } catch (failure) {
      if (id === revision) alternativesStatus.textContent = failure.message;
    } finally {
      if (id === revision) replacing = applyAlternative.disabled = alternativesButton.disabled = false;
    }
  }
  applyAlternative.addEventListener('click', applySelectedAlternative);

  let carChoices;
  window.spiritCarJob = null;
  window.spiritCarCommand = (job, index) => {
    const finish = value => { window.spiritCarJob = { job, ...value }; };
    void (async () => {
      if (index < 0) {
        carChoices = null;
        if (!readLiveSample(liveSample) || !liveContext || lastCheck?.pending || replacing) {
          return finish({ error: 'Suivi indisponible. Garde le trajet ouvert sur le téléphone et réessaie.' });
        }
        await searchLive(true);
        if (!liveAlternative || !alternatives.length) {
          return finish({ error: alternativesStatus.textContent || 'Aucune autre borne trouvée.' });
        }
        const choices = alternatives.slice(0, 3);
        carChoices = { revision, fix: liveAlternative, options: choices };
        return finish({ options: choices.map(({station, first, atStation}) =>
          ({ name: station.name, km: first.km, arrival: atStation, power: station.power })) });
      }
      if (carChoices?.revision !== revision || !carChoices.options[index] ||
          liveAlternative !== carChoices.fix || replacing) {
        return finish({ error: 'La liste a changé. Relance la recherche.' });
      }
      selectedAlternative = carChoices.options[index];
      carChoices = null;
      if (await applySelectedAlternative()) return finish({ station: carStation() });
      finish({ error: alternativesStatus.textContent || 'Cette borne ne peut pas être ajoutée.' });
    })().catch(() => finish({ error: 'Recherche ou recalcul indisponible.' }));
  };

  function setPending(value) {
    pending = value;
    submit.disabled = value;
    submit.textContent = value ?
      (locations ? 'Calcul en cours…' : 'Recherche des lieux…') :
      (locations ? 'Calculer le trajet' : 'Rechercher les lieux');
  }

  function select(withCharge) {
    if (!activePlan || (withCharge && !stop)) return;
    if (carRoute !== stop) {
      carRoute = stop;
      carStopIndex = 0;
      liveContext = null;
    }
    const { direct, directArrival, reserve, battery } = activePlan;
    const itinerary = withCharge ? stop : direct;
    const arrival = withCharge ? stop.arrival : directArrival;
    const point = coordinates => ({ type: 'Point', coordinates });
    const geometry = itinerary.geometry;
    const segments = geometry.type === 'LineString' ? [geometry.coordinates] : geometry.coordinates;
    const features = [
      feature(geometry, withCharge ? { charge: true } : {}),
      feature(point(segments[0][0])),
      feature(point(segments.at(-1).at(-1)))
    ];
    if (withCharge) {
      for (const { station } of stop.stops) features.push(feature(point(station.point), { charge: true }));
    }
    map.getSource('planned-route').setData(collection(features));

    if (chargeButton.getAttribute('aria-pressed') !== String(withCharge)) consumptionAnchor = undefined;
    directButton.setAttribute('aria-pressed', String(!withCharge));
    chargeButton.setAttribute('aria-pressed', String(withCharge));
    const belowReserve = withCharge ? !stop.meetsReserve : arrival < reserve;
    const summary = byId('plan-selected');
    const drive = Math.round(itinerary.minutes);
    byId('plan-departure').textContent = decimal.format(battery) + ' % au départ';
    summary.textContent = kilometers(itinerary.km) + ' · ' + duration(drive) + ' de roulage' +
      (belowReserve ? ' · Sous la réserve de ' + reserve + ' %' : '');
    summary.classList.toggle('below-reserve', belowReserve);
    const timing = byId('plan-timing');
    const detour = byId('plan-detour');
    const stops = byId('plan-stops');
    timing.hidden = detour.hidden = stops.hidden = !withCharge;
    stops.replaceChildren();
    if (withCharge) {
      let fast = 0;
      let slow = 0;
      let durationKnown = true;
      for (const [index, item] of stop.stops.entries()) {
        const { station, atStation, atDeparture, chargeKwh } = item;
        const recharge = chargeTime(item);
        if (recharge) {
          fast += recharge.fast;
          slow += recharge.slow;
        } else durationKnown = false;
        const li = document.createElement('li');
        li.dataset.country = station.country ?? 'FR';
        const name = document.createElement('strong');
        const info = document.createElement('span');
        const energy = document.createElement('span');
        const detail = document.createElement('span');
        name.textContent = station.name;
        info.textContent = kilometers(stop.legs[index].km) + ' depuis ' + (index === 0 ? 'le départ' : 'l’arrêt précédent') +
          ' · ' + (countries[station.country] ? countries[station.country] + ' · ' : '') + station.plug +
          (station.power > 0 ? ' ' + decimal.format(station.power) + ' kW' : '');
        energy.className = 'plan-stop-energy';
        energy.textContent = Math.round(atStation) + ' % → ' + Math.round(atDeparture) + ' %' +
          ' · +' + decimal.format(chargeKwh) + ' kWh' + (recharge ? ' · ' + range(recharge.fast, recharge.slow) : '');
        detail.textContent = station.address ?? '';
        li.append(name, info, energy, detail);
        if (item.extended) {
          const note = document.createElement('span');
          note.className = 'plan-stop-extension';
          note.textContent = 'Au-delà de 80 % pour atteindre ' +
            (index + 1 < stop.stops.length ? 'la prochaine borne.' : 'la réserve à destination.');
          li.append(note);
        }
        stops.append(li);
      }
      byId('plan-time-charge').textContent = durationKnown ? range(fast, slow) : 'Indisponible';
      byId('plan-time-total').textContent = durationKnown ? range(drive + fast, drive + slow) : 'Indisponible';
      detour.textContent = 'Écart avec le direct : ' + signed.format(stop.extraKm) + ' km / ' +
        signed.format(Math.round(stop.extraMinutes)) + ' min de roulage.';
    }
    const bounds = new maplibregl.LngLatBounds();
    for (const segment of segments) for (const coordinate of segment) bounds.extend(coordinate);
    const cardHeight = dashShown ? dash.querySelector('.dash-trip').offsetHeight : result.offsetHeight;
    const cardPadding = Math.min(cardHeight + (dashShown ? 44 : 18), Math.floor(map.getContainer().clientHeight * 0.55));
    if (dashShown) updateLive();
    renderDash();
    map.fitBounds(bounds, {
      padding: portrait.matches ? { top: 84, bottom: cardPadding, left: 24, right: 29 } :
        { top: 54, bottom: 42, left: 65, right: Math.min(result.offsetWidth + 22, 425) },
      maxZoom: 14, pitch: 42, bearing: -18, duration: reduced.matches ? 0 : 800
    });
  }

  dashOpen.disabled = false;
  dashOpen.addEventListener('click', () => {
    dashMode = !dashShown;
    toggleDash(dashMode);
  });
  byId('dash-details').addEventListener('click', () => toggleDash(false));
  byId('dash-ahead').addEventListener('click', async () => {
    toggleDash(false);
    await searchLive(true);
  });

  open.addEventListener('click', () => {
    error.textContent = '';
    dialog.showModal();
  });
  const usePosition = byId('plan-use-position');
  const positionStatus = byId('plan-position-status');
  const fromInput = form.elements.namedItem('from');

  function stopGpsRequest() {
    waitingForGps = false;
    gpsRequest += 1;
    usePosition.disabled = false;
  }

  function acceptGps(fix) {
    if (!fix || ![fix.longitude, fix.latitude, fix.positionAt, fix.accuracy].every(Number.isFinite) ||
        Math.abs(fix.longitude) > 180 || Math.abs(fix.latitude) > 90 ||
        Date.now() - fix.positionAt > 25_000 || fix.positionAt > Date.now() + 5_000 ||
        fix.accuracy <= 0 || fix.accuracy > 100) return false;
    stopGpsRequest();
    gpsOrigin = { coordinates: [fix.longitude, fix.latitude], label: 'Ma position GPS', live: true };
    fromInput.value = gpsOrigin.label;
    queryVersion += 1;
    resetLocations();
    positionStatus.textContent = 'Départ GPS sélectionné. Saisis une adresse pour le modifier.';
    return true;
  }

  usePosition.addEventListener('click', () => {
    positionStatus.hidden = false;
    if (acceptGps(liveSample)) return;
    const request = ++gpsRequest;
    waitingForGps = true;
    usePosition.disabled = true;
    positionStatus.textContent = 'Recherche de ta position…';
    function fail() {
      if (request !== gpsRequest) return;
      stopGpsRequest();
      positionStatus.textContent = 'Position précise indisponible. Vérifie la localisation ou saisis une adresse.';
    }
    if (nativeGps) {
      window.setTimeout(fail, 15000);
    } else if (navigator.geolocation) {
      navigator.geolocation.getCurrentPosition(({coords, timestamp}) => {
        if (request !== gpsRequest) return;
        if (!acceptGps({ longitude: coords.longitude, latitude: coords.latitude,
          accuracy: coords.accuracy, positionAt: timestamp })) fail();
      }, fail, { enableHighAccuracy: true, maximumAge: 10000, timeout: 15000 });
    } else fail();
  });

  for (const name of ['from', 'to', 'fromCountry', 'toCountry']) {
    form.elements.namedItem(name).addEventListener('input', () => {
      if (name === 'from' || name === 'fromCountry') {
        if (name === 'fromCountry' && gpsOrigin) fromInput.value = '';
        gpsOrigin = undefined;
        stopGpsRequest();
        positionStatus.hidden = true;
      }
      queryVersion += 1;
      resetLocations();
    });
  }
  byId('plan-cancel').addEventListener('click', () => dialog.close());
  dialog.addEventListener('close', () => {
    if (waitingForGps) positionStatus.hidden = true;
    stopGpsRequest();
    if (!pending) return;
    lookupRevision += 1;
    setPending(false);
  });
  directButton.addEventListener('click', () => select(false));
  chargeButton.addEventListener('click', () => select(true));
  byId('plan-exit').addEventListener('click', () => {
    revision += 1;
    activePlan = stop = null;
    consumptionAnchor = observedConsumption = undefined;
    lastCheck = null;
    replacing = applyAlternative.disabled = alternativesButton.disabled = false;
    closeAlternatives();
    map.getSource('planned-route').setData(collection([]));
    result.hidden = true;
    onExit();
    toggleDash(dashMode);
    open.focus();
  });

  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (pending) return;
    const fields = new FormData(form);
    const from = fields.get('from').trim();
    const to = fields.get('to').trim();
    if (from.length < 3 || to.length < 3) {
      error.textContent = 'Indique le départ et la destination.';
      return;
    }
    const lookup = ++lookupRevision;
    const inputVersion = queryVersion;
    const sync = liveSample?.batterySource === 'sync' && Number.isFinite(liveSample.battery) &&
      liveSample.battery >= 0 && liveSample.battery <= 100 &&
      Math.abs(Date.now() - liveSample.batteryAt) <= 18000 &&
      liveSample.batteryAt <= Date.now() + 5000;
    const battery = sync ? liveSample.battery : Number(fields.get('battery'));
    const sourceLabel = sync ? 'Batterie lue via SYNC ' : imported && !batterySource.hidden ? 'Batterie lue via Vgate ' : 'Batterie saisie ';
    const consumption = Number(fields.get('consumption'));
    const reserve = Number(fields.get('reserve'));
    const preferred = parseNetworks(fields.get('networks'));
    try { localStorage.setItem('spirit.fastNetworks', networks.value); } catch {}
    setPending(true);
    error.textContent = '';
    let plan;
    try {
      if (!locations) {
        const [starts, ends] = await Promise.all([gpsOrigin ? [gpsOrigin] : geocode(from, 'Départ', fields.get('fromCountry')),
          geocode(to, 'Destination', fields.get('toCountry'))]);
        if (lookup !== lookupRevision) return;
        if (inputVersion === queryVersion) {
          locations = { starts, ends };
          fillPlaces(startChoice, starts);
          fillPlaces(endChoice, ends);
          confirm.hidden = false;
          (starts.length > 1 ? startChoice : ends.length > 1 ? endChoice : submit).focus();
        }
        setPending(false);
        return;
      }
      plan = await directPlan({
        start: locations.starts[Number(startChoice.value)],
        end: locations.ends[Number(endChoice.value)],
        battery, consumption, reserve, preferred
      });
    } catch (failure) {
      if (lookup !== lookupRevision) return;
      setPending(false);
      if (inputVersion === queryVersion) error.textContent = failure.message;
      return;
    }
    if (lookup !== lookupRevision) return;
    setPending(false);
    if (inputVersion !== queryVersion) return;
    const id = ++revision;
    dialog.close();
    onStart();
    activePlan = plan;
    consumptionAnchor = observedConsumption = undefined;
    lastCheck = null;
    stop = null;
    manualStop = false;
    replacing = applyAlternative.disabled = alternativesButton.disabled = false;
    closeAlternatives();
    chargeButton.hidden = true;
    status.textContent = '';
    byId('plan-assumptions').open = false;
    byId('plan-places').textContent = plan.start.label + ' → ' + plan.end.label;
    byId('plan-model').textContent = sourceLabel + decimal.format(battery) + ' %, capacité utile nominale de la Mach‑E Standard Range 2022 : 70 kWh, ' +
      decimal.format(consumption) + ' kWh/100 km constants et réserve de ' + plan.reserve + ' %.';
    directButton.querySelector('span').textContent = percent(plan.directArrival);
    result.hidden = false;
    select(false);
    byId('plan-exit').focus();
    if (dashMode) toggleDash(true);
    if (plan.directArrival >= plan.reserve) return;

    status.textContent = 'Recherche des bornes rapides CCS (50 kW et plus)…';
    try {
      const option = await chargeOption(plan);
      if (id !== revision || manualStop) return;
      if (!option) {
        status.textContent = 'Aucun itinéraire complet avec bornes rapides CCS trouvé dans les zones explorées.';
        return;
      }
      stop = option;
      chargeButton.querySelector('span').textContent = percent(stop.arrival);
      chargeButton.hidden = false;
      if (dashShown && plan.directArrival < plan.reserve) select(true);
      status.textContent = stop.stops.length + (stop.stops.length === 1 ? ' arrêt' : ' arrêts') +
        ' · Sources des bornes : ' + [...new Set(stop.stops.map(({station}) =>
          ({FR: 'ODRÉ / IRVE', ES: 'DGT / MITERD', CH: 'OFEN Suisse', IT: 'PUN / onData (septembre 2024)'})[station.country] || 'ODRÉ / IRVE'))].join(', ') + '.' + ' Disponibilité à vérifier.';
    } catch (failure) {
      if (id === revision && !manualStop) status.textContent = failure.message;
    }
  });

  return { addLayers, showImported };
}
