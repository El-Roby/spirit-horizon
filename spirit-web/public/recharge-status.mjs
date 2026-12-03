// Source: Office fédéral de l’énergie, DIEMO / ich-tanke-strom.ch.
const statusUrl = 'https://data.geo.admin.ch/ch.bfe.ladestellen-elektromobilitaet/status/ch.bfe.ladestellen-elektromobilitaet.json';
const known = new Set(['Available', 'Occupied', 'Reserved', 'OutOfService', 'Inoperative']);
let cached;
let updatedAt = 0;

export function countAvailable(ids, statuses) {
  const values = [...new Set(ids)].map(id => statuses.get(id));
  if (!values.length || values.some(status => !known.has(status))) return null;
  return { free: values.filter(status => status === 'Available').length, total: values.length };
}

export async function swissAvailability(choices) {
  const swiss = choices.filter(([, station]) => station.country === 'CH' && station.chargePointIds?.length);
  if (!swiss.length) return {};
  if (!cached || Date.now() - updatedAt > 30000) {
    const response = await fetch(statusUrl, {cache: 'no-store', signal: AbortSignal.timeout(6500)});
    if (!response.ok) return {};
    const age = Date.now() - Date.parse(response.headers.get('last-modified'));
    if (!Number.isFinite(age) || age > 180000 || age < -60000) return {};
    const body = await response.json();
    cached = new Map(body.EVSEStatuses.flatMap(group =>
      group.EVSEStatusRecord.map(record => [record.EvseID, record.EVSEStatus])));
    updatedAt = Date.now();
  }
  return Object.fromEntries(swiss.map(([id, station]) => [id, countAvailable(station.chargePointIds, cached)])
    .filter(([, count]) => count));
}

const frenchCatalogue = 'https://odre.opendatasoft.com/api/explore/v2.1/catalog/datasets/bornes-irve/records';
const frenchStatus = 'https://tabular-api.data.gouv.fr/api/resources/89185b1f-f958-4c5b-9282-399a66ecee97/data/';

async function getJson(endpoint, params) {
  const url = new URL(endpoint);
  url.search = new URLSearchParams(params);
  const response = await fetch(url, {signal: AbortSignal.timeout(6500), cache: 'no-store'});
  if (!response.ok) throw new Error('Disponibilité inaccessible');
  return response.json();
}

async function frenchAvailability(choices) {
  const french = choices.filter(([, station]) => station.country === 'FR' &&
    /^[a-z0-9*_-]{3,80}$/i.test(station.stationId ?? ''));
  const ids = [...new Set(french.map(([, station]) => station.stationId))];
  if (!ids.length) return {};
  const {results, total_count} = await getJson(frenchCatalogue, {
    select: 'id_station_itinerance,id_pdc_itinerance',
    where: `id_station_itinerance IN (${ids.map(id => `'${id}'`).join(',')}) AND ` +
      "(prise_type_combo_ccs = 'true' OR prise_type_combo_ccs = 'TRUE' OR prise_type_combo_ccs = 'True')",
    limit: 100
  });
  if (!results?.length || results.length < total_count) return {};
  const byStation = new Map();
  for (const row of results) {
    if (!byStation.has(row.id_station_itinerance)) byStation.set(row.id_station_itinerance, []);
    byStation.get(row.id_station_itinerance).push(row.id_pdc_itinerance);
  }
  const pointIds = [...new Set(results.map(row => row.id_pdc_itinerance).filter(Boolean))];
  if (!pointIds.length) return {};
  const {data, links} = await getJson(frenchStatus, {
    id_pdc_itinerance__in: pointIds.join(','), page_size: 100
  });
  if (links?.next) return {};
  const statuses = new Map();
  const timestamps = new Map();
  for (const row of data ?? []) {
    const timestamp = Date.parse(row.horodatage);
    const age = Date.now() - timestamp;
    if (!Number.isFinite(age) || age > 300000 || age < -60000) continue;
    const id = row.id_pdc_itinerance;
    if ((timestamps.get(id) ?? 0) >= timestamp) continue;
    timestamps.set(id, timestamp);
    let value = 'Unknown';
    if (row.etat_pdc === 'hors_service' || row.etat_prise_type_combo_ccs === 'hors_service') {
      value = 'OutOfService';
    } else if (row.etat_pdc === 'en_service' && row.etat_prise_type_combo_ccs === 'fonctionnel') {
      value = {libre: 'Available', occupe: 'Occupied', reserve: 'Reserved'}[row.occupation_pdc] ?? 'Unknown';
    }
    statuses.set(id, value);
  }
  return Object.fromEntries(french.map(([id, station]) => {
    const count = countAvailable(byStation.get(station.stationId) ?? [], statuses);
    return [id, count && {...count, source: 'IRVE'}];
  }).filter(([, count]) => count));
}

export async function rechargeAvailability(choices) {
  const results = await Promise.allSettled([swissAvailability(choices), frenchAvailability(choices)]);
  return Object.assign({}, ...results.filter(result => result.status === 'fulfilled').map(result => result.value));
}
