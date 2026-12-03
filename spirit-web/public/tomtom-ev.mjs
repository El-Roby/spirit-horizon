/**
 * Thor TomTom : plan de recharge « comme Google Maps » en une requête (TomTom Long Distance EV Routing).
 * Profil Mustang Mach-E RWD Standard Range 2022 : environ 70 kWh utiles, recharge rapide CCS jusqu'à 115 kW.
 * La clé vient de la construction de l'APK (BuildConfig.TOMTOM_KEY) : jamais dans les sources.
 */
const CAPACITY_KWH = 70;
const ENDPOINT = 'https://api.tomtom.com/routing/1/calculateLongDistanceEVRoute/';
// Consommation selon la vitesse (km/h → kWh/100 km), calée sur nos 20 kWh/100 km de moyenne.
const CONSUMPTION = '30,13:50,14:80,17:100,20:120,24:130,27';
const CHARGING = { chargingParameters: {
  batteryCurveInterpolation: 'piecewiseLinear',
  batteryCurve: [
    { stateOfChargeInkWh: 0, maxPowerInkW: 110 }, { stateOfChargeInkWh: 35, maxPowerInkW: 105 },
    { stateOfChargeInkWh: 49, maxPowerInkW: 80 }, { stateOfChargeInkWh: 56, maxPowerInkW: 55 },
    { stateOfChargeInkWh: 63, maxPowerInkW: 30 }, { stateOfChargeInkWh: 70, maxPowerInkW: 12 }],
  chargingConnectors: [{ currentType: 'DC', plugTypes: ['IEC_62196_Type_2_Connector_Cable_Attached', 'Combo_to_IEC_62196_Type_2_Base'],
    efficiency: 0.92, baseLoadInkW: 0.3, maxPowerInkW: 115 }],
  chargingTimeOffsetInSec: 300 } };

const percent = kwh => kwh / CAPACITY_KWH * 100;

/**
 * start, end : [lon, lat] ; battery : % ; reserve : % voulu à l'arrivée (30 dans Spirit).
 * Renvoie { km, minutes, arrival, firstKm, stops: [{ name, operator, point, power, atStation, atDeparture, chargeMinutes }] }
 * ou null sans clé.
 */
export async function tomtomPlan({ start, end, battery, key, reserve = 30, minAtStops = 10, timeoutMs = 9000 }) {
  if (!key || !Number.isFinite(battery)) return null;
  const query = new URLSearchParams({
    key, vehicleEngineType: 'electric', constantSpeedConsumptionInkWhPerHundredkm: CONSUMPTION,
    currentChargeInkWh: (CAPACITY_KWH * Math.max(1, Math.min(100, battery)) / 100).toFixed(1),
    maxChargeInkWh: String(CAPACITY_KWH),
    minChargeAtDestinationInkWh: (CAPACITY_KWH * reserve / 100).toFixed(1),
    minChargeAtChargingStopsInkWh: (CAPACITY_KWH * minAtStops / 100).toFixed(1),
    traffic: 'true', language: 'fr-FR'
  });
  const where = start[1] + ',' + start[0] + ':' + end[1] + ',' + end[0];
  const response = await fetch(ENDPOINT + where + '/json?' + query, {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(CHARGING),
    signal: AbortSignal.timeout(timeoutMs)
  });
  if (!response.ok) throw new Error('TomTom ' + response.status);
  const data = await response.json();
  const route = data.routes?.[0];
  if (!route) throw new Error('TomTom : aucun itinéraire');
  const stops = [];
  for (const leg of route.legs) {
    const info = leg.summary.chargingInformationAtEndOfLeg;
    if (!info) continue;
    const place = info.chargingParkLocation ?? {};
    const point = [place.coordinate?.longitude, place.coordinate?.latitude];
    if (!point.every(Number.isFinite)) continue;
    const operator = info.chargingParkOperatorName ?? info.chargingParkName ?? '';
    const town = place.city ? ' · ' + place.city : '';
    stops.push({
      name: (info.chargingParkName || operator || 'Borne rapide') + town,
      operator, point,
      power: Math.round(info.chargingParkPowerInkW ?? info.chargingConnectionInfo?.chargingPowerInkW ?? 0),
      atStation: percent(leg.summary.remainingChargeAtArrivalInkWh),
      atDeparture: percent(info.targetChargeInkWh),
      chargeMinutes: Math.round((info.chargingTimeInSeconds ?? 0) / 60)
    });
  }
  const s = route.summary;
  return {
    km: s.lengthInMeters / 1000, minutes: Math.round(s.travelTimeInSeconds / 60),
    chargeMinutes: Math.round((s.totalChargingTimeInSeconds ?? 0) / 60),
    arrival: percent(s.remainingChargeAtArrivalInkWh),
    firstKm: route.legs[0].summary.lengthInMeters / 1000,
    stops
  };
}
