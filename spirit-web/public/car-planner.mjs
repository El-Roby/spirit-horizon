import { rechargeAvailability } from './recharge-status.mjs';
import { chargeOption, directPlan, geocode, geocodeWorldwide, nearbyOptions, planWithStop, routeLegs } from './planner-api.mjs';
import { tomtomPlan } from './tomtom-ev.mjs';

let plan;
let recommended;
let alternatives = [];
const result = (name, point, km, arrival, route, direct = false) => ({
  name, longitude: point[0], latitude: point[1], km, arrival, route, direct
});

function itinerary(option) {
  const stop = option.stops[0];
  const stages = option.stops.slice(1).map(({station}, index) => ({
    name: station.name, longitude: station.point[0], latitude: station.point[1],
    power: station.power, recharge: true, guidanceSteps: option.legs[index + 1].steps
  }));
  stages.push({name: plan.end.label, longitude: plan.end.coordinates[0],
    latitude: plan.end.coordinates[1], guidanceSteps: option.legs.at(-1).steps});
  return {...result(stop.station.name, stop.station.point, option.legs[0].km, stop.atStation,
    option.legs.flatMap(leg => leg.geometry.coordinates)), power: stop.station.power, remaining: stages, guidanceSteps: option.legs[0].steps};
}

const sameStop = (a, b) => Array.isArray(b) && Math.abs(a[0] - b[0]) < .0001 &&
  Math.abs(a[1] - b[1]) < .0001;

let lastPlanned = null;
let recommendedReady = true;

/** La ligne « arrêt recommandé » (plan TomTom ou calcul Spirit). */
function recommendedRow(planned) {
  if (recommended.tomtom) {
    const stop = recommended.stops[0];
    return { id: 'recommended', label: stop.station.name, km: recommended.tomtom.firstKm, arrival: stop.atStation,
      power: stop.station.power, network: stop.station.network, stops: recommended.stops.length,
      minutes: recommended.tomtom.minutes, planned: sameStop(stop.station.point, planned) };
  }
  const first = itinerary(recommended);
  return { id: 'recommended', label: first.name, km: first.km, arrival: first.arrival,
    power: recommended.stops[0].station.power, network: recommended.stops[0].station.network,
    planned: sameStop(recommended.stops[0].station.point, planned) };
}

/**
 * Thor TomTom : un seul appel TomTom (environ 1 s) donne les arrêts de recharge. Sans clé, sans réseau ou
 * en cas d'erreur : null, et Spirit reprend son propre calcul (chargeOption).
 */
async function tomtomRecommendation(pending = null) {
  const t0 = Date.now();
  try {
    const tt = await (pending ?? tomtomPlan({ start: plan.start.coordinates, end: plan.end.coordinates, battery: plan.battery,
      key: window.SPIRIT_TOMTOM_KEY, reserve: plan.reserve }));
    console.log('[SpiritPlan] TomTom ' + (pending ? 'parallèle' : (Date.now() - t0) + ' ms') + ', ' + (tt ? tt.stops.length + ' arrêt(s)' : 'indisponible'));
    if (!tt || !tt.stops.length) return null;
    return { tomtom: tt, legs: null, stops: tt.stops.map(stop => ({
      station: { name: stop.name, point: stop.point, power: stop.power, network: stop.operator, plug: 'CCS' },
      atStation: stop.atStation, atDeparture: stop.atDeparture, chargeMinutes: stop.chargeMinutes })) };
  } catch (error) {
    console.warn('[SpiritPlan] TomTom en échec, calcul Spirit', error?.message);
    return null;
  }
}

/** L'arrêt recommandé (s'il faut recharger) puis les autres bornes, l'arrêt prévu en tête. */
async function laterChoices() {
  const planned = lastPlanned;
  const rows = [];
  try {
    if (!recommendedReady) {
      recommended = await tomtomRecommendation() ?? await chargeOption(plan);
      recommendedReady = true;
    }
    if (recommended) rows.push(recommendedRow(planned));
    rows.push(...await alternativeChoices());
  } catch (error) {
    if (!rows.length) throw error;
  }
  return rows.sort((a, b) => Number(Boolean(b.planned)) - Number(Boolean(a.planned)));
}

async function alternativeChoices() {
  const planned = lastPlanned;
  alternatives = (await nearbyOptions(plan)).filter(option => !recommended ||
    option.station.point.join(',') !== recommended.stops[0].station.point.join(','))
    .filter(option => option.atStation >= 0)
    .sort((a, b) => Number(sameStop(b.station.point, planned)) - Number(sameStop(a.station.point, planned)) ||
      a.first.km - b.first.km).slice(0, 4);
  return alternatives.map((option, index) => ({
    id: String(index), label: option.station.name, km: option.first.km, arrival: option.atStation,
    power: option.station.power, network: option.station.network, planned: sameStop(option.station.point, planned)
  }));
}

const commands = {
  search: ({ query, country, near }) => country ? geocode(query, 'Destination', country) : geocodeWorldwide(query, near),
  // Thor Planif A : le trajet direct (et l'arrêt recommandé s'il faut recharger) d'abord ; les autres
  // bornes arrivent ensuite par « alternatives », sans faire attendre l'écran.
  async plan({ start, end, battery, planned }) {
    const t0 = Date.now();
    lastPlanned = planned;
    // Thor TomTom : lancé en même temps que le trajet direct (une seule requête, gratuite jusqu'à 2 500 par jour).
    const endPoint = end?.coordinates ?? end;
    const tomtomPending = window.SPIRIT_TOMTOM_KEY && Array.isArray(endPoint) ?
      tomtomPlan({ start, end: endPoint, battery, key: window.SPIRIT_TOMTOM_KEY, reserve: 30 }).catch(error => {
        console.warn('[SpiritPlan] TomTom en échec', error?.message);
        return null;
      }) : null;
    plan = await directPlan({ start: { coordinates: start, live: true }, end, battery,
      consumption: 20, reserve: 30, guidance: true });
    console.log('[SpiritPlan] direct ' + (Date.now() - t0) + ' ms');
    const choices = [];
    const belowReserve = plan.directArrival < plan.reserve;
    if (plan.directArrival > 0) {
      choices.push({ id: 'direct', label: 'Trajet direct', km: plan.direct.km,
        arrival: plan.directArrival, belowReserve });
    }
    recommended = null;
    recommendedReady = !belowReserve;
    alternatives = [];
    // Thor TomTom : s'il faut recharger, l'arrêt recommandé TomTom arrive avec le trajet direct.
    if (belowReserve) {
      recommended = tomtomPending ? await tomtomRecommendation(tomtomPending) : null;
      if (recommended) {
        recommendedReady = true;
        choices.push(recommendedRow(planned));
      }
    }
    // Thor Planif A2 : le trajet direct s'affiche tout de suite, même sous la réserve ; l'arrêt
    // recommandé (le calcul long) arrive ensuite avec les autres bornes, par « alternatives ».
    if (choices.length) {
      console.log('[SpiritPlan] premiers choix ' + (Date.now() - t0) + ' ms');
      return choices;
    }
    // Pas de trajet direct possible : rien à montrer sans les bornes, on les attend ici.
    return laterChoices();
  },
  async alternatives() {
    const t0 = Date.now();
    const rows = await laterChoices();
    console.log('[SpiritPlan] arrêt recommandé et autres bornes ' + (Date.now() - t0) + ' ms (' + rows.length + ')');
    return rows;
  },
  async availability() {
    const stations = alternatives.map((option, index) => [String(index), option.station]);
    if (recommended) stations.push(['recommended', recommended.stops[0].station]);
    return rechargeAvailability(stations);
  },
  async select({ id }) {
    if (id === 'direct') return {
      ...result(plan.end.label, plan.end.coordinates, plan.direct.km,
        plan.directArrival, plan.direct.geometry.coordinates, true),
      guidanceSteps: plan.direct.steps
    };
    if (id === 'recommended' && recommended?.tomtom && !recommended.legs) {
      // Thor TomTom : consignes et tracé par OSRM sur le parcours TomTom (départ → arrêts → arrivée).
      recommended.legs = await routeLegs([plan.start.coordinates, ...recommended.stops.map(stop => stop.station.point),
        plan.end.coordinates]);
    }
    const option = id === 'recommended' ? recommended : await planWithStop(plan, alternatives[Number(id)]);
    if (!option) throw new Error('Aucun trajet complet avec cette borne. Choisis un autre arrêt.');
    return itinerary(option);
  }
};

let activeRequest;
window.runCarPlanner = async (id, command, args) => {
  activeRequest = id;
  window.carPlannerResult = null;
  try {
    const data = await commands[command](args);
    if (activeRequest === id) window.carPlannerResult = { id, data };
  } catch (error) {
    if (activeRequest === id) window.carPlannerResult = { id, error: error.message || 'Calcul indisponible.' };
  }
};
