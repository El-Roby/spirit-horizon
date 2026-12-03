const IGN = 'https://data.geopf.fr';
const OSRM = 'https://routing.openstreetmap.de/routed-car/route/v1/driving/';
const PHOTON = 'https://photon.komoot.io/api/';
const IRVE = 'https://odre.opendatasoft.com/api/explore/v2.1/catalog/datasets/bornes-irve/records';
const defaultReserve = 10;
const baseCapacity = 88;
export const spiritProfile = Object.freeze({ capacity: 70, targetArrival: 15, targetDeparture: 80 });
const minimumFastPower = 50;
let nextRouteAt = 0;
let nextOsrmAt = 0;
export const countries = Object.freeze({ FR: 'France', ES: 'Espagne', CH: 'Suisse', IT: 'Italie' });
const catalogueFiles = { ES: 'dgt-ccs.json', CH: 'bfe-ccs.json', IT: 'pun-ccs.json' };
const catalogues = new Map();

async function request(endpoint, params, service) {
  const url = new URL(endpoint);
  url.search = new URLSearchParams(params);
  try {
    const response = await fetch(url, { signal: AbortSignal.timeout(12000) });
    if (!response.ok) throw new Error(String(response.status));
    return await response.json();
  } catch {
    throw new Error(service + ' indisponible. Réessaie dans un instant.');
  }
}

export async function geocode(query, label, country = 'FR') {
  if (Object.hasOwn(catalogueFiles, country)) {
    const data = await request(PHOTON, {q: query, limit: 5, countrycode: country}, 'Recherche Photon');
    const found = (data.features ?? []).filter(item => item.properties?.countrycode === country &&
      item.geometry?.type === 'Point' && validPoint(item.geometry.coordinates)).map(item => {
      const info = item.properties;
      const place = info.street && info.housenumber ? info.street + ' ' + info.housenumber : info.name;
      return {coordinates: item.geometry.coordinates,
        label: [...new Set([place, info.city, info.county, countries[country]].filter(Boolean))].join(', '), country};
    });
    const unique = [...new Map(found.map(place => [place.label, place])).values()];
    if (!unique.length) throw new Error(label + ' introuvable dans le pays sélectionné.');
    return unique;
  }
  const data = await request(IGN + '/geocodage/search', { q: query, limit: 5 }, 'Recherche IGN');
  const places = (data.features ?? []).filter(match =>
    match.geometry?.type === 'Point' && validPoint(match.geometry.coordinates) &&
    typeof match.properties?.label === 'string' && (match.properties.score ?? 0) >= 0.4
  ).map(match => ({ coordinates: match.geometry.coordinates, label: match.properties.label, country }));
  const unique = [...new Map(places.map(place => [place.label, place])).values()];
  if (!unique.length) throw new Error(label + ' introuvable. Essaie une commune avec son code postal.');
  return unique;
}

export async function geocodeWorldwide(query, near) {
  const bias = validPoint(near) ? {lon: near[0], lat: near[1], zoom: 9} : {};
  const data = await request(PHOTON, {q: query, limit: 6, lang: 'fr', ...bias}, 'Recherche d’adresses');
  const places = (data.features ?? []).flatMap(item => {
    if (item.geometry?.type !== 'Point' || !validPoint(item.geometry.coordinates)) return [];
    const info = item.properties ?? {};
    const street = [info.street, info.housenumber].filter(Boolean).join(' ');
    const place = info.name || street || info.city;
    if (!place) return [];
    return [{coordinates: item.geometry.coordinates, label: place,
      detail: [...new Set([street, info.postcode, info.city || info.county, info.country]
        .filter(part => part && part !== place))].join(' · '),
      country: info.countrycode}];
  });
  return [...new Map(places.map(place => [JSON.stringify([place.label, place.detail, place.coordinates]), place])).values()];
}

function validPoint(point) {
  return Array.isArray(point) && point.length >= 2 && point.slice(0, 2).every(Number.isFinite);
}

async function route(start, end) {
  const now = Date.now();
  const scheduled = Math.max(now, nextRouteAt);
  nextRouteAt = scheduled + 320;
  if (scheduled > now) await new Promise(resolve => setTimeout(resolve, scheduled - now));
  const data = await request(IGN + '/navigation/itineraire', {
    resource: 'bdtopo-osrm', start: start.join(','), end: end.join(','),
    profile: 'car', optimization: 'fastest', geometryFormat: 'geojson',
    distanceUnit: 'kilometer', timeUnit: 'minute', getSteps: 'false'
  }, 'Calcul routier IGN');
  if (data.geometry?.type !== 'LineString' || data.geometry.coordinates.length < 2 ||
      !data.geometry.coordinates.every(validPoint) || !Number.isFinite(data.distance) ||
      !Number.isFinite(data.duration) || data.distance <= 0) {
    throw new Error('Aucun trajet routier exploitable entre ces points.');
  }
  return { geometry: data.geometry, km: data.distance, minutes: data.duration };
}

async function routeInternational(points, guidance = false) {
  const now = Date.now();
  const scheduled = Math.max(now, nextOsrmAt);
  nextOsrmAt = scheduled + 1100;
  if (scheduled > now) await new Promise(resolve => setTimeout(resolve, scheduled - now));
  const via = points.length > 2;
  const response = await request(OSRM + points.map(point => point.join(',')).join(';'), {
    geometries: 'geojson', overview: via ? 'false' : 'full', steps: String(via || guidance), continue_straight: 'false'
  }, 'Calcul routier OSRM');
  const result = response.routes?.[0];
  if (response.code !== 'Ok' || !result || result.distance <= 0) {
    throw new Error('Aucun itinéraire transfrontalier trouvé.');
  }
  const convert = (raw, coordinates) => ({
    km: raw.distance / 1000, minutes: raw.duration / 60, geometry: {type:'LineString', coordinates}
  });
  const compact = steps => steps.map(({maneuver, name, ref, geometry, exits, destinations, duration, intersections}) => ({
    maneuver, name, ref, geometry, exits, destinations, duration,
    intersections: intersections?.slice(0, 1).map(({lanes}) => ({lanes}))
  }));
  if (!via) {
    const direct = convert(result, result.geometry.coordinates);
    if (guidance) direct.steps = compact(result.legs.flatMap(leg => leg.steps));
    return direct;
  }
  return result.legs.map(leg => ({
    ...convert(leg, leg.steps.flatMap(step => step.geometry.coordinates)),
    steps: compact(leg.steps)
  }));
}

async function localStations(country) {
  if (!catalogues.has(country)) {
    const promise = fetch(new URL(catalogueFiles[country], import.meta.url)).then(response => {
      if (!response.ok) throw new Error('Catalogue de bornes indisponible · ' + countries[country]);
      return response.json();
    }).catch(error => {
      catalogues.delete(country);
      throw error;
    });
    catalogues.set(country, promise);
  }
  return (await catalogues.get(country)).stations;
}

export function estimate(battery, km, consumption, usableKwh = baseCapacity) {
  return battery - km * consumption / usableKwh;
}

export function compareStop({ battery, consumption, direct, first, second, reserve = defaultReserve, usableKwh = baseCapacity }) {
  const atStation = estimate(battery, first.km, consumption, usableKwh);
  if (atStation <= 0) return null;
  const neededKwh = Math.max(0, reserve - estimate(atStation, second.km, consumption, usableKwh)) * usableKwh / 100;
  const targetKwh = Math.max(0, Math.ceil((neededKwh - 1e-9) * 10)) / 10;
  const maximumKwh = (100 - atStation) * usableKwh / 100;
  const chargeKwh = Math.min(targetKwh, maximumKwh);
  const atDeparture = Math.min(100, atStation + chargeKwh / usableKwh * 100);
  return {
    atStation,
    usableKwh,
    chargeKwh,
    neededKwh,
    meetsReserve: neededKwh <= maximumKwh + 1e-9,
    arrival: estimate(atDeparture, second.km, consumption, usableKwh),
    extraKm: first.km + second.km - direct.km,
    extraMinutes: first.minutes + second.minutes - direct.minutes,
    km: first.km + second.km,
    minutes: first.minutes + second.minutes,
    geometry: {
      type: 'MultiLineString',
      coordinates: [first.geometry.coordinates, second.geometry.coordinates]
    }
  };
}

export function chargeTime({ atStation, chargeKwh, station, usableKwh = baseCapacity }) {
  if (chargeKwh === 0) return { fast: 0, slow: 0 };
  const { power, plug } = station;
  if (!Number.isFinite(power) || power <= 0 || !['CCS', 'Type 2'].includes(plug)) return null;
  const dc = plug === 'CCS';
  const calibrated = usableKwh === spiritProfile.capacity;
  const fast = Math.min(power * 0.85, dc ? (calibrated ? 80 : 115) : 11);
  const slow = Math.min(power * 0.60, dc ? (calibrated ? 58 : 75) : 8);
  const below80 = dc ? Math.min(chargeKwh, Math.max(0, 80 - atStation) * usableKwh / 100) : chargeKwh;
  const above80 = chargeKwh - below80;
  return {
    fast: Math.ceil(60 * (below80 / fast + above80 / (fast * 0.60))),
    slow: Math.ceil(60 * (below80 / slow + above80 / (slow * 0.45)))
  };
}

function samples(coordinates, rangeKm, routeKm) {
  const cumulative = [0];
  for (let i = 1; i < coordinates.length; i += 1) {
    const [a, b] = coordinates[i - 1];
    const [c, d] = coordinates[i];
    const km = 111 * Math.hypot((c - a) * Math.cos((b + d) * Math.PI / 360), d - b);
    cumulative.push(cumulative.at(-1) + km);
  }
  const max = Math.min(1, rangeKm / routeKm) * cumulative.at(-1);
  return [0.12, 0.3, 0.48, 0.65, 0.8, 0.93].map(fraction => {
    const index = cumulative.findIndex(distance => distance >= max * fraction);
    return coordinates[index < 0 ? coordinates.length - 1 : index];
  });
}

export function isFastStation(station) {
  return station.plug === 'CCS' && Number.isFinite(station.power) && station.power >= minimumFastPower;
}

function motorwayHint({ name, address }) {
  return /\b(?:autoroute|aire de (?:service|repos)|a[ -]?\d{1,3})\b/i.test(name + ' ' + address);
}

function preferredNetwork(station, preferred) {
  const names = (station.network + ' ' + station.operator + ' ' + station.name).toLowerCase()
    .normalize('NFD').replace(/\p{Diacritic}/gu, '').split(/[^a-z0-9]+/).filter(Boolean).join(' ');
  return preferred.find(network => (' ' + names + ' ').includes(' ' + network + ' '));
}

export function parseNetworks(value) {
  return [...new Set(value.toLowerCase().normalize('NFD').replace(/\p{Diacritic}/gu, '')
    .split(/[,;]+/).map(name => name.replace(/[^a-z0-9]+/g, ' ').trim()).filter(Boolean))];
}

function stopCost(option, preferred, intermediateTarget) {
  const chargeKwh = intermediateTarget !== undefined ?
    Math.max(0, intermediateTarget - option.atStation) * (option.usableKwh ?? baseCapacity) / 100 : option.chargeKwh;
  const duration = chargeTime({ ...option, chargeKwh });
  const chargeMinutes = (duration.fast + duration.slow) / 2;
  const detour = Math.max(0, option.extraMinutes);
  const motorwayBonus = detour <= 8 && motorwayHint(option.station) ? 3 : 0;
  const networkBonus = preferredNetwork(option.station, preferred) ? 5 : 0;
  return option.minutes + chargeMinutes + detour * 0.35 - motorwayBonus - networkBonus;
}

async function stations(points, preferred, international) {
  // The consolidated latitude/longitude fields are populated even when geo_point_borne is null.
  const boxes = points.map(([lng, lat]) => {
    const lonSpan = 0.04 / Math.max(0.4, Math.cos(lat * Math.PI / 180));
    return '(consolidated_latitude >= ' + (lat - 0.04).toFixed(5) +
      ' AND consolidated_latitude <= ' + (lat + 0.04).toFixed(5) +
      ' AND consolidated_longitude >= ' + (lng - lonSpan).toFixed(5) +
      ' AND consolidated_longitude <= ' + (lng + lonSpan).toFixed(5) + ')';
  });
  const fields = 'nom_station,adresse_station,consolidated_longitude,consolidated_latitude,condition_acces,prise_type_combo_ccs,puissance_nominale,nom_enseigne,nom_operateur,id_station_itinerance';
  const { results } = await request(IRVE, {
    select: fields,
    where: "condition_acces = 'Accès libre' AND puissance_nominale >= 50 AND (prise_type_combo_ccs = 'true' OR prise_type_combo_ccs = 'TRUE' OR prise_type_combo_ccs = 'True') AND (" + boxes.join(' OR ') + ')',
    order_by: 'puissance_nominale DESC', limit: 100
  }, 'Recherche des bornes ODRÉ');
  const unique = new Map();
  for (const item of results ?? []) {
    const point = [item.consolidated_longitude, item.consolidated_latitude];
    const isCcs = String(item.prise_type_combo_ccs).toLowerCase() === 'true';
    const station = {
      point, name: item.nom_station, address: item.adresse_station,
      network: item.nom_enseigne ?? '', operator: item.nom_operateur ?? '',
      power: item.puissance_nominale, plug: isCcs ? 'CCS' : null, stationId: item.id_station_itinerance
    };
    if (!validPoint(point) || !station.name || !isFastStation(station)) continue;
    const key = point.map(n => n.toFixed(4)).join(',');
    if (!unique.has(key)) unique.set(key, { ...station, country: 'FR' });
  }
  const countriesNearRoute = [];
  if (international && points.some(([lng, lat]) => lng > 5.8 && lng < 10.6 && lat > 45.7 && lat < 47.9)) {
    countriesNearRoute.push('CH');
  }
  if (international && points.some(([lng, lat]) => lng > -19 && lng < 4.5 && lat > 27 && lat < 44)) {
    countriesNearRoute.push('ES');
  }
  if (international && points.some(([lng, lat]) => lng > 6 && lng < 19 && lat > 35 && lat < 48)) {
    countriesNearRoute.push('IT');
  }
  const internationalStations = await Promise.all(countriesNearRoute.map(localStations));
  const available = [...unique.values(), ...internationalStations.flat().filter(isFastStation)];
  const shortlist = new Set();
  for (const [lng, lat] of points) {
    const closest = available.filter(({ point }) =>
      Math.abs(point[1] - lat) < 0.04 &&
      Math.abs(point[0] - lng) < 0.04 / Math.max(0.4, Math.cos(lat * Math.PI / 180))
    );
    closest.sort((a, b) => b.power - a.power);
    if (closest.length) shortlist.add(closest[0]);
    const favored = closest.find(station => motorwayHint(station) && preferredNetwork(station, preferred)) ??
      closest.find(motorwayHint) ?? closest.find(station => preferredNetwork(station, preferred));
    if (favored) shortlist.add(favored);
  }
  return [...shortlist];
}

export async function directPlan({ start, end, battery, consumption, reserve = defaultReserve, preferred = [], guidance = false }) {
  if (start.coordinates.join(',') === end.coordinates.join(',')) {
    throw new Error('Choisis deux lieux différents.');
  }
  const international = [start, end].some(place => place.country && place.country !== 'FR') || start.live === true;
  const profile = spiritProfile;
  const direct = international ? await routeInternational([start.coordinates, end.coordinates], guidance) :
    await route(start.coordinates, end.coordinates);
  return {
    start, end, battery, consumption, direct,
    directArrival: estimate(battery, direct.km, consumption, profile.capacity),
    reserve, preferred, international, profile
  };
}

async function findOptions({ direct, start, end, battery, consumption, reserve, seen, preferred, international, profile }) {
  const usableKwh = profile?.capacity ?? baseCapacity;
  const rangeKm = battery * usableKwh / consumption;
  if (rangeKm <= 0) return [];
  const candidates = await stations(samples(direct.geometry.coordinates, rangeKm, direct.km), preferred, international);
  const routed = await Promise.allSettled(candidates.filter(station => !seen.has(station.point.join(',')))
    .map(async station => {
      const [first, second] = international ? await routeInternational([start, station.point, end]) :
        await Promise.all([route(start, station.point), route(station.point, end)]);
      if (first.geometry.coordinates.length < 2 || second.geometry.coordinates.length < 2) return null;
      const comparison = compareStop({ battery, consumption, direct, first, second, reserve, usableKwh });
      return comparison && { ...comparison, station, first, second };
    }));
  if (routed.length && routed.every(result => result.status === 'rejected')) {
    throw routed[0].reason;
  }
  return routed.filter(result => result.status === 'fulfilled' && result.value)
    .map(result => result.value);
}

const firstLookups = new WeakMap();

export function nearbyOptions(plan) {
  if (!firstLookups.has(plan)) {
    firstLookups.set(plan, findOptions({
      direct: plan.direct, start: plan.start.coordinates, end: plan.end.coordinates,
      battery: plan.battery, consumption: plan.consumption, reserve: plan.reserve,
      preferred: plan.preferred ?? [], seen: new Set(), international: plan.international, profile: plan.profile
    }).then(options => options.sort((a, b) => a.first.km - b.first.km))
      .catch(error => {
        firstLookups.delete(plan);
        throw error;
      }));
  }
  return firstLookups.get(plan);
}

export async function chargeOption(plan, lookup = findOptions, firstStop = null) {
  const { end, consumption, reserve, preferred = [], international, profile } = plan;
  const usableKwh = profile?.capacity ?? baseCapacity;
  const target = profile?.targetDeparture ?? 90;
  const arrivalAim = profile?.targetArrival ?? 0;
  const stops = [];
  const legs = [];
  const seen = new Set();
  let start = plan.start.coordinates;
  let battery = plan.battery;
  let direct = plan.direct;

  for (let index = 0; index < (international || profile ? 10 : 4); index += 1) {
    const initialOptions = index === 0 && lookup === findOptions;
    const candidates = index === 0 && firstStop ? [firstStop] : initialOptions ?
      await nearbyOptions(plan) : await lookup({ direct, start, end: end.coordinates, battery, consumption, reserve, seen, preferred, international, profile });
    const options = candidates.filter(option => isFastStation(option.station));
    const finalCost = (a, b) => stopCost(a, preferred) - stopCost(b, preferred) || a.extraKm - b.extraKm;
    const acceptable = options.filter(option => option.atStation >= (profile && battery >= 15 ? 8 : 0) ||
      (index === 0 && firstStop));
    const finishing = acceptable.filter(option => option.meetsReserve).sort(finalCost);
    const finishAt = option => option.atStation + option.chargeKwh / usableKwh * 100;
    let next = finishing.find(option => finishAt(option) <= target + 0.2);
    let complete = Boolean(next);
    if (!next) {
      next = acceptable.filter(option =>
        (index === 0 && firstStop || (option.atStation < target && option.second.km < direct.km - 5)) &&
        !seen.has(option.station.point.join(','))
      ).sort((a, b) => {
        const score = option => profile ?
          Math.abs(option.atStation - arrivalAim) * 1.5 + Math.max(0, arrivalAim - option.atStation) * 2 +
            (stopCost(option, preferred, target) - option.minutes) * 0.35 +
            Math.max(0, option.extraMinutes) * 1.2 + (option.station.power < 100 ? 12 : 0) :
          option.second.km * 0.67 + (option.atStation < 5 ? 45 : 0) +
            stopCost(option, preferred, target) - option.minutes + Math.max(0, option.extraMinutes);
        return score(a) - score(b);
      })[0];
      const finishAbove = finishing[0];
      if (finishAbove && (!next || index === 0 && firstStop || finishAt(finishAbove) <= target + 4)) {
        next = finishAbove;
        complete = true;
      }
    }
    if (!next) {
      const previous = stops.at(-1);
      if (!profile || !previous || previous.atDeparture >= 90) return null;
      previous.atDeparture = battery = 90;
      previous.chargeKwh = (90 - previous.atStation) * usableKwh / 100;
      previous.extended = true;
      index -= 1;
      continue;
    }
    const atDeparture = complete ? Math.min(100, finishAt(next)) : Math.max(target, next.atStation);
    const chargeKwh = complete ? next.chargeKwh : (atDeparture - next.atStation) * usableKwh / 100;
    stops.push({ station: next.station, atStation: next.atStation, atDeparture, chargeKwh, usableKwh,
      extended: atDeparture > target + 0.2 });
    legs.push(next.first);
    seen.add(next.station.point.join(','));
    if (complete) {
      legs.push(next.second);
      const km = legs.reduce((sum, leg) => sum + leg.km, 0);
      const minutes = legs.reduce((sum, leg) => sum + leg.minutes, 0);
      return {
        stops, legs, km, minutes, arrival: next.arrival, meetsReserve: true,
        extraKm: km - plan.direct.km, extraMinutes: minutes - plan.direct.minutes,
        geometry: { type: 'MultiLineString', coordinates: legs.map(leg => leg.geometry.coordinates) }
      };
    }
    start = next.station.point;
    battery = atDeparture;
    direct = next.second;
  }
  return null;
}

export const planWithStop = (plan, option) => chargeOption(plan, findOptions, option);

/** Thor TomTom : tronçons OSRM avec consignes (départ → arrêts → arrivée), pour guider un plan TomTom. */
export const routeLegs = points => routeInternational(points);

