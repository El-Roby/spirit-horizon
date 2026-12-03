export function readBatteryImport(hash, now = Date.now()) {
  const params = new URLSearchParams(hash.slice(1));
  if (params.get('spirit') !== 'vgate') return null;
  const raw = params.get('soc');
  const stamp = params.get('at');
  if (!/^\d{1,3}(?:\.0|\.5)?$/.test(raw ?? '') || !/^\d{13}$/.test(stamp ?? '')) return null;
  const battery = Number(raw);
  const measuredAt = Number(stamp);
  const age = now - measuredAt;
  return battery >= 0 && battery <= 100 && age >= -5000 && age <= 120000 ?
    { battery, measuredAt } : null;
}
