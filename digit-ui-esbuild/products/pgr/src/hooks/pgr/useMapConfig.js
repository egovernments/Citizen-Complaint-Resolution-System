import { useMemo } from "react";
import { resolveBaseTiles } from "../../utils/mapView";

// Default = the legacy hardcoded ward-highlight orange. Anything without
// an MDMS MapConfig record keeps the exact original behaviour.
export const DEFAULT_WARD_HIGHLIGHT_COLOR = "#FFA74F";

// Base-map presets and the tile resolution rules live in utils/mapView so they
// can be tested without React. Re-exported for existing importers.
export { BASE_MAP_THEMES, DEFAULT_BASE_MAP_THEME } from "../../utils/mapView";

// Zero Mile Stone, Nagpur — the geographical centre of India, and the legacy
// last-resort centre from when this was an India-only product. Kept only so a
// tenant that configures nothing behaves exactly as it did before.
export const DEFAULT_CENTER = { lat: 21.1498, lng: 79.0806 };
export const DEFAULT_ZOOM = 13;
export const DEFAULT_MIN_ZOOM = 0;
export const DEFAULT_MAX_ZOOM = 19;

const HEX = /^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6})$/;

const getGlobalConfig = (key) => window?.globalConfigs?.getConfig?.(key);

const inRange = (n, min, max) => Number.isFinite(n) && n >= min && n <= max;

// Both halves must be usable: a half-filled record (lat set, lng missing) would
// otherwise drop the map at the equator instead of falling through to the next
// config tier.
const asLatLng = (v) => {
  const lat = Number(v?.lat);
  const lng = Number(v?.lng);
  return inRange(lat, -90, 90) && inRange(lng, -180, 180) ? { lat, lng } : undefined;
};

const asZoom = (v) => {
  const z = Number(v);
  return inRange(z, 0, 22) ? Math.round(z) : undefined;
};

// The hook runs in several components at once (GeoLocations, its boundaries
// hook, ComplaintLocationMap), so the keyless-CARTO warning is logged once per
// page load, not once per caller and render.
let warnedKeylessCarto = false;
const warnKeylessCartoOnce = () => {
  if (warnedKeylessCarto) return;
  warnedKeylessCarto = true;
  console.warn(
    "MapConfig asks for CARTO tiles without an API key, and CARTO only serves \"API KEY REQUIRED\" tiles " +
      "without one, so the map uses OpenStreetMap. To use CARTO, put a keyed URL in RAINMAKER-PGR.MapConfig tileUrl."
  );
};

const asNonEmptyString = (v) => (typeof v === "string" && v.trim() ? v.trim() : undefined);

// Nominatim only honours `viewbox` alongside `bounded=1`, which DISCARDS every
// result outside the box. A partial or inverted box is therefore worse than no
// box at all — it silently hides every valid address — so require all four
// edges and a non-degenerate extent.
const asViewbox = (v) => {
  const minLon = Number(v?.minLon);
  const minLat = Number(v?.minLat);
  const maxLon = Number(v?.maxLon);
  const maxLat = Number(v?.maxLat);
  const usable =
    inRange(minLon, -180, 180) &&
    inRange(maxLon, -180, 180) &&
    inRange(minLat, -90, 90) &&
    inRange(maxLat, -90, 90) &&
    minLon < maxLon &&
    minLat < maxLat;
  return usable ? { minLon, minLat, maxLon, maxLat } : undefined;
};

// Resolves the complaint-location maps' theming, starting position, boundary
// source and geocoding scope from MDMS so they can be set per tenant without a
// code change. Reads `RAINMAKER-PGR.MapConfig[0]`.
//
// The config is per tenant, and the tenant is always the CITY the user is acting
// in — never the state root. mdms-v2 itself resolves up the tenant tree, so a
// city that has its own record overrides, and one that doesn't inherits whatever
// the parent holds. That inheritance is the platform's, not ours: nothing here
// may substitute a root tenant of its own accord.
//
// Every field resolves MDMS -> globalConfigs -> built-in default. A tenant with
// no MapConfig record (or a partial one) keeps exactly the behaviour it had
// before this master existed: the globalConfigs tier is the deploy-time Ansible
// layer (MAP_CENTER / MAP_TENANT) and stays in place, so existing installations
// need no migration.
//
// Supported MapConfig fields (all optional):
//   baseMapTheme        one of BASE_MAP_THEMES keys. Defaults to "osm". The
//                       CARTO presets (voyager, light, dark) carry no API key,
//                       so they fall back to "osm" (see utils/mapView).
//   tileUrl             raw Leaflet tile-URL template. Overrides baseMapTheme.
//                       A CARTO URL without a key falls back to "osm" too.
//   tileAttribution     credit line paired with a raw tileUrl: text, entities
//                       and http(s) links; other markup shows as text.
//   wardHighlightColor  hex colour for the ward overlay.
//   center              { lat, lng } the map opens at.
//   defaultZoom         zoom the map opens at (with center) and once a
//                       location is known.
//   minZoom / maxZoom   zoom bounds.
//   boundaryTenantId    tenant whose boundary tree supplies the ward polygons.
//   geocodeCountryCodes ISO codes the address search is restricted to.
//   searchViewbox       bounding box the address search is confined to.
//
// The boundary HIERARCHY is deliberately not here — it is a boundary construct,
// not a map one, and belongs to a default-boundary-hierarchy master rather than
// to map presentation. Until that master exists, consumers keep reading the
// globalConfigs HIERARCHY_TYPE key.
//
// MDMS errors (master not registered for this tenant) must not break the map —
// they are swallowed and every field falls through to its next tier.
const useMapConfig = () => {
  const tenantId =
    Digit?.SessionStorage?.get?.("CITIZEN.COMMON.HOME.CITY")?.code ||
    Digit?.ULBService?.getCurrentTenantId?.();

  const { data, isLoading } = Digit.Hooks.useCustomMDMS(
    tenantId,
    "RAINMAKER-PGR",
    [{ name: "MapConfig" }],
    {
      cacheTime: Infinity,
      retry: false,
      enabled: !!tenantId,
      select: (d) => d?.["RAINMAKER-PGR"]?.MapConfig,
    },
    { schemaCode: "RAINMAKER-PGR.MapConfig" }
  );

  // The MDMS read is async, so on the first render every field still holds its
  // fallback. Callers that latch a value once (seeding map state, firing a
  // one-shot effect) must wait for this before reading `center` etc., or they
  // would pin themselves to the fallback and silently ignore the tenant's
  // configured position. With no tenant there is nothing to wait for.
  const isReady = !tenantId || !isLoading;

  return useMemo(() => {
    const cfg = Array.isArray(data) ? data[0] : undefined;

    // Ward highlight colour (back-compat with useWardHighlightColor).
    const rawWard = cfg?.wardHighlightColor;
    const wardHighlightColor =
      typeof rawWard === "string" && HEX.test(rawWard.trim())
        ? rawWard.trim()
        : DEFAULT_WARD_HIGHLIGHT_COLOR;

    // Base tiles: a raw tileUrl wins, then the named theme, defaulting to
    // OpenStreetMap. CARTO without a key only serves watermarks, so it falls
    // back to OpenStreetMap; say so in the console for whoever debugs the map.
    const { tileUrl, tileAttribution, keylessCartoFallback } = resolveBaseTiles(cfg);
    if (keylessCartoFallback) warnKeylessCartoOnce();

    // The tenant's own centre and zoom, kept apart from the fallbacks so the
    // map can prefer the tenant's boundary outline over a deployment-wide
    // MAP_CENTER (#2804).
    const configuredCenter = asLatLng(cfg?.center);
    const configuredZoom = asZoom(cfg?.defaultZoom);
    const fallbackCenter = asLatLng(getGlobalConfig("MAP_CENTER")) || DEFAULT_CENTER;
    const center = configuredCenter || fallbackCenter;
    const defaultZoom = configuredZoom ?? DEFAULT_ZOOM;
    const minZoom = asZoom(cfg?.minZoom) ?? DEFAULT_MIN_ZOOM;
    const maxZoom = asZoom(cfg?.maxZoom) ?? DEFAULT_MAX_ZOOM;

    const boundaryTenantId =
      asNonEmptyString(cfg?.boundaryTenantId) ||
      asNonEmptyString(getGlobalConfig("MAP_TENANT")) ||
      asNonEmptyString(process.env.REACT_APP_MAP_TENANT);
    // Deliberately no default country or viewbox. An unset geocoding scope means
    // a worldwide search, which is merely broad; a wrong one hides every valid
    // address (see asViewbox).
    const geocodeCountryCodes = asNonEmptyString(cfg?.geocodeCountryCodes);
    const searchViewbox = asViewbox(cfg?.searchViewbox);

    return {
      isReady,
      tileUrl,
      tileAttribution,
      wardHighlightColor,
      center,
      configuredCenter,
      configuredZoom,
      fallbackCenter,
      defaultZoom,
      minZoom,
      maxZoom,
      boundaryTenantId,
      geocodeCountryCodes,
      searchViewbox,
    };
  }, [data, isReady]);
};

export default useMapConfig;
