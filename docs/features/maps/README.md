# Map configuration (`RAINMAKER-PGR.MapConfig`)

The MDMS master that controls the citizen complaint maps — how they look, where
they open, which wards they draw, and how far the address search reaches. It is
the single source of truth for map configuration; the deploy-time `globalConfigs`
keys and the hardcoded defaults survive only as fallbacks.

- **Schema:** `utilities/default-data-handler/src/main/resources/schema/RAINMAKER-PGR.json`
  (`RAINMAKER-PGR.MapConfig`)
- **Runtime hook:** `digit-ui-esbuild/products/pgr/src/hooks/pgr/useMapConfig.js`
- **Editor:** configurator → **Map Configuration** (`/manage/map-config`)
- **Feature PR:** egovernments/CCRS#1162 · **design discussion:** #1163

## The record

One record per tenant, keyed on a stable `code` (use `"DEFAULT"`). Every other
field is optional — a partial record only overrides what it sets.

```jsonc
{
  "code": "DEFAULT",
  // Map provider
  "mapProvider": "leaflet",                  // leaflet (default) | google
  "googleMapsApiKey": "",                    // Maps JavaScript API key, used when mapProvider is google
  // Basemap
  "baseMapTheme": "osm",                     // osm (default) | voyager | light | dark
  "tileUrl": "",                             // raw Leaflet template; overrides baseMapTheme
  "tileAttribution": "",                     // paired with a raw tileUrl only
  "wardHighlightColor": "#FFA74F",           // hex; ward fill/outline
  // Starting position
  "center": { "lat": -0.78, "lng": 35.34 },
  "defaultZoom": 13,                         // 0..22
  "minZoom": 0,
  "maxZoom": 19,
  // Ward boundaries
  "boundaryTenantId": "ke.bomet",            // whose ward polygons to draw
  // Address search (Nominatim)
  "geocodeCountryCodes": "ke",               // comma-separated ISO codes; blank = worldwide
  "searchViewbox": { "minLon": 35.0, "minLat": -1.05, "maxLon": 35.6, "maxLat": -0.55 }
}
```

`baseMapTheme` presets (tile URLs live in `utils/mapView.js` `BASE_MAP_THEMES`):

| key | look |
|---|---|
| `osm` | OpenStreetMap (default) |
| `voyager` | CARTO, light, labelled |
| `light` | CARTO, light |
| `dark` | CARTO, dark |

CARTO needs an API key: without one every CARTO tile is an "API KEY REQUIRED"
watermark. The named CARTO presets carry no key, so the map shows
OpenStreetMap instead (and logs a console warning). To use CARTO, put the keyed
URL (`...{r}.png?key=<key>`) in `tileUrl`; a CARTO `tileUrl` without a key also
falls back to OpenStreetMap.

A `tileUrl` without a `tileAttribution` is credited to its own host
(`© tiles.example.org`), or to CARTO / OpenStreetMap for their tile servers; it
never borrows the `baseMapTheme` preset's credit. The Map Configuration preview
shows the same credit line as the citizen map.

A `tileAttribution` may hold text, entities such as `&copy;`, and links to an
http(s) address (`<a href="https://…">name</a>`). Any other markup, and a link
to anything else, is shown as text, because Leaflet writes the credit as HTML.

## Where the citizen map opens

Before a location is picked (and after Clear), the complaint map opens at:

1. `center` from MapConfig, at `defaultZoom` (or zoom 12 if unset);
2. else the outline of the tenant's ward boundaries (`boundaryTenantId`), fitted to the view;
3. else the deployment's `MAP_CENTER`, else the built-in default, at zoom 12.

Without a `center`, the map shows a loading state while the ward geometry
loads, for at most 3 seconds. Then it opens on the wards loaded so far, else on
(3). If more wards arrive later, the map moves to them, but only until the
citizen pans, zooms, searches, uses locate-me or drops a pin.

If tiles keep failing (3 failures within 10 seconds with no tile loading in
between), the map shows "Map couldn't load. You can still pick the location by
typing the address/area." (`CS_MAP_TILES_FAILED`). A tile that loads hides it
again, and it comes back if the connection drops later.

The boundary **hierarchy** is deliberately *not* here — it is a boundary
construct, not a map one, and stays on the `HIERARCHY_TYPE` globalConfigs key
until a dedicated default-boundary-hierarchy master exists.

## Resolution order

Each field resolves **MDMS → globalConfigs → built-in default**, so a deployment
with no record (or a partial one) behaves exactly as it did before this master
existed:

| Field | globalConfigs fallback | built-in default |
|---|---|---|
| `center` | ward outline, then `MAP_CENTER` | `{ 21.1498, 79.0806 }` (Nagpur) |
| `boundaryTenantId` | `MAP_TENANT` (else `REACT_APP_MAP_TENANT`) | — (no ward overlay) |
| `defaultZoom` / `minZoom` / `maxZoom` | — | `13` / `0` / `19` |
| `baseMapTheme` | — | `osm` |
| `wardHighlightColor` | — | `#FFA74F` |
| `geocodeCountryCodes` / `searchViewbox` | — | unset (worldwide, no box) |
| `mapProvider` / `googleMapsApiKey` | — | `leaflet`; `google` without a key also draws with leaflet |

MDMS read errors are swallowed — a missing schema or record never breaks the map.

## Consumers

- `useMapConfig.js` reads `RAINMAKER-PGR.MapConfig[0]` at the tenant resolved
  from `CITIZEN.COMMON.HOME.CITY` (else the current tenant). mdms-v2 resolves up
  the tenant tree, so a city inherits the parent's record unless it has its own.
  Cached `cacheTime: Infinity` → **hard-refresh after editing**.
- `ComplaintLocationMap.js` / `GeoLocations.js` — base tiles, ward colour, start
  centre/zoom, and the Nominatim country/viewbox scope.
- `useTenantBoundaries.js` — `boundaryTenantId` selects whose ward polygons the
  map draws and resolves pins against.
- Configurator — the Phase 2 boundary preview and the boundary pages (`BoundaryMap`)
  draw on Google Maps when `mapProvider` is `google` and a key is set
  (`useMapProviderConfig`). The citizen complaint maps (`useMapConfig.js`) don't read
  the provider fields yet: they keep the Basemap tiles.

> **Address search gotcha.** Nominatim honours `searchViewbox` only alongside
> `bounded=1`, which *discards* every result outside the box. A box that is too
> small silently hides valid addresses — so `useMapConfig` sends no viewbox
> unless all four edges are present and non-degenerate.

## How it gets set

**Automatically, at onboarding (preferred).** Configurator Phase 2 already
fetches the OSM boundary polygons, so the centroid/bounding-box of the onboarded
area *is* the correct centre, zoom and search extent. `deriveMapPosition`
(`configurator/src/utils/mapConfigFromBoundaries.ts`) computes them and
`mdmsService.upsertMapConfig` writes the record — the operator types nothing.
The upsert only updates a record the tenant *owns*, otherwise it shadow-creates,
so it never rewrites a parent record inherited down the tenant tree.

**Google Maps key, at onboarding.** Phase 2's fetch-boundaries step has an optional
*Map provider* panel. It checks the key with Google first (an invisible map pinned
inside the viewport — Google reports a bad key only for a map it actually renders, and
never for one offscreen), then upserts `mapProvider: "google"` and `googleMapsApiKey`.
A key Google rejects during the check is not saved; the operator can correct it, or fix
it in Google Cloud Console, and save again without reloading the page. Boundaries still
come from turbopass: Google's APIs don't expose administrative boundary polygons. The
key is sent to every browser that draws a map, so restrict it to the deployment's domain
(HTTP referrers) in Google Cloud Console.

**By hand, in management.** The **Map Configuration** editor exposes every field
as an override: a basemap dropdown, a colour picker, and a live map preview where
you set the start point and search area by **framing the map** rather than typing
coordinates. Save writes via a direct `mdmsUpdate` (with the same
own-vs-inherited guard).

## Schema registration & migration

On a **fresh** install the default-data-handler seeds the schema from
`schema/RAINMAKER-PGR.json` at startup.

On a box that carries the earlier hand-registered **colour-keyed** schema
(`x-unique: ["wardHighlightColor"]`), that schema squats the code — and mdms-v2
schema codes are immutable over the API (`DUPLICATE_SCHEMA_CODE`; `schema/v1/_update`
→ HTTP 501). The Flyway migration
`local-setup/docker/db-migrations/sql/egov-mdms/V20260715000000__mapconfig_recode_from_colour_key.sql`
fixes it at the DB level: it re-keys the legacy record to `DEFAULT` (preserving
the colour), rewrites the rogue schema in place to the correct code-keyed
definition, and registers the schema for any tenant that has data but no schema.
`V20260915000000__mapconfig_add_map_provider.sql` then adds `mapProvider` and
`googleMapsApiKey` to any MapConfig schema that lacks them — without it an existing box
rejects a record that sets them (the schema has `additionalProperties: false`).
Idempotent and guarded (no-op on a correct/fresh box). See that directory's
`README.md` for how to apply it, and keep its embedded definition in sync with
the JSON schema file.

## Background

This document covers the *configuration surface*. For the technology underneath it
— what OSM data is, where boundaries come from, the Overpass/Nominatim APIs and their
usage policies, raster vs vector tiles, and how to self-host any of it — see
[`docs/features/maps/openstreetmap/`](openstreetmap/README.md). The `tileUrl`/`tileAttribution` pairing
rule and the `bounded=1` geocoding trap are both explained there.

## Availability

The digit-ui FE only reads the position/boundary/geocoding fields where this
branch is deployed; until #1162 merges to `develop`, a box off `develop` reads
only the pre-existing `baseMapTheme` / `wardHighlightColor`.
