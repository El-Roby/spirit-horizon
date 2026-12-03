// Illustrative path through the Chamonix valley, independent of any routing service.
export const waypoints = [
  [6.7982, 45.8905], [6.8090, 45.8924], [6.8205, 45.8984],
  [6.8337, 45.9060], [6.8480, 45.9140], [6.8614, 45.9211],
  [6.8755, 45.9261], [6.8852, 45.9320], [6.9008, 45.9437],
  [6.9130, 45.9549], [6.9237, 45.9616], [6.9289, 45.9804]
];

export const simulation = {
  durationMs: 24000,
  startPercent: 87,
  usableKwh: 88,
  kwhPer100Km: 17.4,
  chargeAtMs: 12000,
  chargeKwh: 8,
  reservePercent: 10
};

const radians = degrees => degrees * Math.PI / 180;

function distanceKm([lng1, lat1], [lng2, lat2]) {
  const a = Math.sin(radians(lat2 - lat1) / 2) ** 2 +
    Math.cos(radians(lat1)) * Math.cos(radians(lat2)) *
    Math.sin(radians(lng2 - lng1) / 2) ** 2;
  return 12742 * Math.asin(Math.sqrt(a));
}

const legLengths = waypoints.slice(1).map((end, index) => distanceKm(waypoints[index], end));
export const totalKm = legLengths.reduce((sum, length) => sum + length, 0);

export function tripAt(elapsedMs, charged = false, startPercent = simulation.startPercent) {
  const progress = Math.min(1, Math.max(0, elapsedMs / simulation.durationMs));
  const traveledKm = totalKm * progress;
  let legKm = traveledKm;
  let index = 0;
  while (index < legLengths.length - 1 && legKm > legLengths[index]) {
    legKm -= legLengths[index];
    index += 1;
  }

  const start = waypoints[index];
  const end = waypoints[index + 1];
  const fraction = legKm / legLengths[index];
  const point = progress === 1 ? waypoints.at(-1) :
    start.map((coordinate, axis) => coordinate + (end[axis] - coordinate) * fraction);
  const consumedPercent = km => km * simulation.kwhPer100Km / simulation.usableKwh;
  const chargePercent = charged ? simulation.chargeKwh / simulation.usableKwh * 100 : 0;
  return {
    point,
    progress,
    remainingKm: totalKm - traveledKm,
    batteryPercent: startPercent + chargePercent - consumedPercent(traveledKm),
    arrivalPercent: startPercent + chargePercent - consumedPercent(totalKm)
  };
}

export const chargePoint = tripAt(simulation.chargeAtMs).point;
