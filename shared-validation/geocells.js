// geocells.js — coarse location grid for "Nearby". MUST stay in step with src/utils/geoCells.ts:
// the relay recomputes a record's cell from its coordinates and rejects mismatches.

/** Area sizes (km) a person may publish at. */
export const PRECISIONS = Object.freeze([1, 5, 25, 100, 500]);
/** Every grid level that exists on the network. */
export const LEVELS = Object.freeze([1, 5, 25, 100, 500, 2000, 20000]);

const KM_PER_DEG = 111.32;
const EARTH_CIRCUMFERENCE_KM = 40075;
const rad = (d) => (d * Math.PI) / 180;

export const isPrecision = (n) => PRECISIONS.includes(n);
export const isLevel = (n) => LEVELS.includes(n);

/** Snap a point to its grid cell at `level` km → { key, level, lat, lon } (lat/lon = cell centre). */
export function cellFor(lat, lon, level) {
  const la = Math.max(-89.9, Math.min(89.9, lat));
  const lo = ((((lon + 180) % 360) + 360) % 360) - 180;
  const dLat = level / KM_PER_DEG;
  const row = Math.floor((la + 90) / dLat);
  const centerLat = -90 + (row + 0.5) * dLat;
  const cols = Math.max(1, Math.floor((EARTH_CIRCUMFERENCE_KM * Math.cos(rad(centerLat))) / level));
  const col = Math.min(cols - 1, Math.floor(((lo + 180) / 360) * cols));
  const centerLon = -180 + (col + 0.5) * (360 / cols);
  return { key: `${level}_${row}_${col}`, level, lat: centerLat, lon: centerLon };
}
