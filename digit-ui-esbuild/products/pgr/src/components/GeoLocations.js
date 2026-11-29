import React, { useState, useRef, useEffect, useCallback, useMemo } from "react";
import { MapContainer, TileLayer, Marker, Tooltip, Polygon, GeoJSON, useMapEvents, useMap } from "react-leaflet";
import "leaflet/dist/leaflet.css";
import L from "leaflet";
import { CardLabel, Loader, Toast } from "@egovernments/digit-ui-react-components";
import { useTranslation } from "react-i18next";
import _ from "lodash";
import booleanPointInPolygon from "@turf/boolean-point-in-polygon";
import { point as turfPoint } from "@turf/helpers";
import useMapConfig from "../hooks/pgr/useMapConfig";
import useTenantBoundaries from "../hooks/pgr/useTenantBoundaries";
import { hasUsableGeoLocation } from "../utils/geoLocation";
import { translateOr } from "../utils/selectPlaceholder";
import {
  boundsOfFeatures,
  createTileFailureTracker,
  nextOpeningView,
  openingViewKey,
  OPENING_VIEW_WAIT_MS,
  resolveOpeningView,
} from "../utils/mapView";

// Fix default icon issue in React builds
delete L.Icon.Default.prototype._getIconUrl;
L.Icon.Default.mergeOptions({
  iconRetinaUrl: "https://unpkg.com/leaflet@1.6.0/dist/images/marker-icon-2x.png",
  iconUrl: "https://unpkg.com/leaflet@1.6.0/dist/images/marker-icon.png",
  shadowUrl: "https://unpkg.com/leaflet@1.6.0/dist/images/marker-shadow.png",
});

// Inline-SVG accent fills follow the runtime theme via `--color-primary-accent`.
// `currentColor` reads the host element's `color`, which we drive from the CSS var.
const LocateIcon = () => (
  <svg width="24" height="24" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg" style={{ color: "var(--color-primary-accent)" }}>
    <path d="M12 8C9.79 8 8 9.79 8 12C8 14.21 9.79 16 12 16C14.21 16 16 14.21 16 12C16 9.79 14.21 8 12 8ZM20.94 11C20.48 6.83 17.17 3.52 13 3.06V1H11V3.06C6.83 3.52 3.52 6.83 3.06 11H1V13H3.06C3.52 17.17 6.83 20.48 11 20.94V23H13V20.94C17.17 20.48 20.48 17.17 20.94 13H23V11H20.94ZM12 19C8.13 19 5 15.87 5 12C5 8.13 8.13 5 12 5C15.87 5 19 8.13 19 12C19 15.87 15.87 19 12 19Z" fill="currentColor" />
  </svg>
);

const SearchIcon = () => (
  <svg width="24" height="24" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg" style={{ color: "var(--color-primary-accent)" }}>
    <path d="M15.5 14H14.71L14.43 13.73C15.41 12.59 16 11.11 16 9.5C16 5.91 13.09 3 9.5 3C5.91 3 3 5.91 3 9.5C3 13.09 5.91 16 9.5 16C11.11 16 12.59 15.41 13.73 14.43L14 14.71V15.5L19 20.49L20.49 19L15.5 14ZM9.5 14C7.01 14 5 11.99 5 9.5C5 7.01 7.01 5 9.5 5C11.99 5 14 7.01 14 9.5C14 11.99 11.99 14 9.5 14Z" fill="currentColor" />
  </svg>
);

const CloseIcon = () => (
  <svg width="24" height="24" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
    <path d="M19 6.41L17.59 5L12 10.59L6.41 5L5 6.41L10.59 12L5 17.59L6.41 19L12 13.41L17.59 19L19 17.59L13.41 12L19 6.41Z" fill="#505A5F" />
  </svg>
);

const PolygonIcon = ({ active }) => (
  <svg width="24" height="24" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg" style={{ color: active ? "var(--color-primary-accent)" : "#505A5F" }}>
    <path d="M3 5H5V3C5 2.45 4.55 2 4 2C3.45 2 3 2.45 3 3V5ZM3 21C3 21.55 3.45 22 4 22C4.55 22 5 21.55 5 21H3V21ZM21 5C21 2.45 21.55 2 21 2C21.55 2 21 2.45 21 3V5H21ZM19 22H21C21.55 22 21 21.55 21 21V19H19V22ZM15 22H17V20H15V22ZM11 22H13V20H11V22ZM7 22H9V20H7V22ZM3 17H5V15H3V17ZM3 13H5V11H3V13ZM3 9H5V7H3V9ZM21 9H23V7H21V9ZM21 13H23V11H21V13ZM21 17H23V15H21V17ZM7 4H9V2H7V4ZM11 4H13V2H11V4ZM15 4H17V2H15V4Z" fill="currentColor" />
    <path d="M7 7H17V17H7V7Z" fill="currentColor" opacity="0.3" />
  </svg>
);

// react-leaflet v3: click handler must be a child component
const MapClickHandler = ({ onClick }) => {
  useMapEvents({ click: onClick });
  return null;
};

// react-leaflet v3: expose map instance via ref
const MapRefSetter = ({ mapRef }) => {
  const map = useMap();
  useEffect(() => { mapRef.current = map; }, [map, mapRef]);
  return null;
};

// Moves the map to the opening view (#2804). A child of MapContainer, so the
// map instance exists by the time it runs; `request` is a fresh object for every
// move, so the same view can be applied twice (open, then Clear). Fitting a
// single small ward stops at street level rather than the tile limit.
const OUTLINE_FIT_MAX_ZOOM = 16;
const OpeningViewSetter = ({ request }) => {
  const map = useMap();
  useEffect(() => {
    if (!request) return;
    const { view, maxZoom } = request;
    if (view.bounds) {
      const { south, west, north, east } = view.bounds;
      map.fitBounds([[south, west], [north, east]], { padding: [16, 16], maxZoom: Math.min(maxZoom, OUTLINE_FIT_MAX_ZOOM) });
    } else {
      map.setView([view.center.lat, view.center.lng], view.zoom);
    }
  }, [map, request]);
  return null;
};

// Reports the citizen's own pans and zooms (#2804), so a late opening view
// never moves the map back. Leaflet fires the same move/zoom events for code
// as for people, so this listens for the input itself: a press or touch
// (drag, pinch, double-click, a pin), the wheel, and the keyboard.
const USER_MAP_INPUT = ["pointerdown", "touchstart", "wheel", "keydown"];
const USER_MAP_INPUT_OPTIONS = { capture: true, passive: true };
const UserInputWatcher = ({ onInput }) => {
  const map = useMap();
  useEffect(() => {
    const container = map.getContainer();
    USER_MAP_INPUT.forEach((type) => container.addEventListener(type, onInput, USER_MAP_INPUT_OPTIONS));
    return () => USER_MAP_INPUT.forEach((type) => container.removeEventListener(type, onInput, USER_MAP_INPUT_OPTIONS));
  }, [map, onInput]);
  return null;
};

const REVERSE_GEOCODE_TIMEOUT_MS = 10000;

// Resolve a pin to a ward polygon. Returns {code, name, parent_subcounty} or null.
const resolveWard = (lat, lng, wardCollection) => {
  if (!wardCollection?.features?.length) return null;
  const pt = turfPoint([lng, lat]);
  const match = wardCollection.features.find((f) => {
    try { return booleanPointInPolygon(pt, f); } catch { return false; }
  });
  if (!match) return null;
  const p = match.properties || {};
  return { code: p.code, name: p.name, parent_subcounty: p.parent_subcounty };
};

// Ward polygon style, lifted from wardwise-whispers-resolver.
// WARD_COLOR is resolved at runtime from MDMS (useMapConfig),
// defaulting to the legacy orange — threaded in per render.
const wardStyleFor = (WARD_COLOR, selectedCode, hoveredCode) => (feature) => {
  const code = feature?.properties?.code;
  if (code === selectedCode) return { color: WARD_COLOR, weight: 2,   opacity: 0.9, fillColor: WARD_COLOR, fillOpacity: 0.55 };
  if (code === hoveredCode)  return { color: WARD_COLOR, weight: 1.5, opacity: 0.8, fillColor: WARD_COLOR, fillOpacity: 0.30 };
  return                          { color: WARD_COLOR, weight: 1,   opacity: 0.6, fillColor: WARD_COLOR, fillOpacity: 0    };
};

const GeoLocations = ({ t, config, onSelect, formData }) => {
  const { t: trans, i18n } = useTranslation();
  // Nominatim Accept-Language is ISO 639-1 — derive from the active i18n
  // locale (e.g. `sw_KE` → `sw`) so place names come back in the user's
  // language on `?Accept-Language=` (closes egovernments/CCRS#520 for the
  // address-text path; map TILE labels are baked into the raster tiles
  // and require a vector-tile provider swap to translate.)
  const nominatimLang = ((i18n?.language || Digit?.StoreData?.getCurrentLanguage?.() || "en") + "").split("_")[0] || "en";

  // Base tile theme, ward highlight, starting position and geocoding scope are
  // all resolved per tenant from MDMS RAINMAKER-PGR.MapConfig, each falling
  // back to the deploy-time globalConfigs key and then to a built-in default.
  const {
    isReady,
    tileUrl,
    tileAttribution,
    wardHighlightColor: wardColor,
    center,
    configuredCenter,
    configuredZoom,
    fallbackCenter,
    defaultZoom,
    minZoom,
    maxZoom,
    geocodeCountryCodes,
    searchViewbox,
  } = useMapConfig();

  const nominatimCountry = useMemo(
    () => (geocodeCountryCodes ? `&countrycodes=${encodeURIComponent(geocodeCountryCodes)}` : ""),
    [geocodeCountryCodes]
  );

  // Forward search only. Nominatim honours `viewbox` alongside `bounded=1`,
  // which discards every result outside the box — so send neither unless the
  // tenant configured one. Unset, the search is merely broad; a box belonging to
  // another city hides every address the citizen could legitimately pick.
  const nominatimSearchScope = useMemo(() => {
    if (!searchViewbox) return nominatimCountry;
    const { minLon, minLat, maxLon, maxLat } = searchViewbox;
    return `${nominatimCountry}&viewbox=${minLon},${minLat},${maxLon},${maxLat}&bounded=1`;
  }, [nominatimCountry, searchViewbox]);

  // 13 is neighbourhood / district level, so the user lands on a frame showing
  // the surrounding area instead of a single block at street level.
  const DEFAULT_CENTER = center;
  const DEFAULT_ZOOM = defaultZoom;
  const [coords, setCoords] = useState(DEFAULT_CENTER);
  const [markerPos, setMarkerPos] = useState(null);
  const [searchQuery, setSearchQuery] = useState("");
  const [suggestions, setSuggestions] = useState([]);
  const [isSearching, setIsSearching] = useState(false);
  const [address, setAddress] = useState("");
  const [showToast, setShowToast] = useState(null);
  const [isPolygonMode, setIsPolygonMode] = useState(false);
  const [polygonPoints, setPolygonPoints] = useState([]);
  const [hoveredWard, setHoveredWard] = useState(null);
  const [selectedWard, setSelectedWard] = useState(null);
  // Tenant ward polygons from boundary-service. Null until the first wards
  // arrive; `partial` while more are still loading.
  const tenantBoundaries = useTenantBoundaries();
  const boundariesDone = tenantBoundaries !== null && !tenantBoundaries.partial;
  // The wards loaded so far, for a reverse geocode that started before more came in.
  const boundariesRef = useRef(tenantBoundaries);
  boundariesRef.current = tenantBoundaries;

  // Where the map opens before a pin exists, and after Clear (#2804): the
  // MapConfig centre, else the tenant's boundary outline, else the deployment
  // default, at city zoom rather than the old continent-wide zoom 5.
  const outline = useMemo(() => boundsOfFeatures(tenantBoundaries), [tenantBoundaries]);
  const openingView = useMemo(
    () => resolveOpeningView({ configCenter: configuredCenter, configZoom: configuredZoom, outline, fallbackCenter, minZoom, maxZoom }),
    [configuredCenter, configuredZoom, outline, fallbackCenter, minZoom, maxZoom]
  );
  const [openingRequest, setOpeningRequest] = useState(null);
  // Key of the opening view last applied (see nextOpeningView).
  const [appliedOpening, setAppliedOpening] = useState(null);
  const showOpeningView = (key) => {
    setCoords(openingView.center);
    setOpeningRequest({ view: openingView, maxZoom });
    setAppliedOpening(key);
  };
  // Without a MapConfig centre the map waits for the wards, but only this long:
  // a slow or hung boundary call must not hold it on the loading state.
  const [waitedOut, setWaitedOut] = useState(false);
  useEffect(() => {
    const timer = setTimeout(() => setWaitedOut(true), OPENING_VIEW_WAIT_MS);
    return () => clearTimeout(timer);
  }, []);
  // Once the citizen has panned, zoomed, searched or used locate-me, a late
  // opening view must not move the map back.
  const [userMoved, setUserMoved] = useState(false);
  const markUserMoved = useCallback(() => setUserMoved(true), []);

  // Tiles that never load leave a blank grey box. Say so, and point at the
  // search box, which works without tiles. Several failures with no tile
  // loading in between show the notice; a tile that loads hides it again.
  const [tilesFailed, setTilesFailed] = useState(false);
  const tileFailures = useRef(null);
  if (!tileFailures.current) tileFailures.current = createTileFailureTracker();
  useEffect(() => {
    tileFailures.current = createTileFailureTracker();
    setTilesFailed(false);
  }, [tileUrl]);
  const tileEvents = useMemo(
    () => ({
      tileload: () => {
        tileFailures.current.loaded();
        setTilesFailed(false);
      },
      tileerror: () => {
        if (tileFailures.current.failed()) setTilesFailed(true);
      },
    }),
    []
  );

  const mapRef = useRef(null);
  const searchInputRef = useRef(null);
  // Coords of the last reverse-geocode ATTEMPT (not success). The formData
  // sync effect below must never re-request coords that were already tried:
  // a failed / rate-limited Nominatim call writes {lat, lng} without an
  // address back into formData via onSelect, and re-fetching on that write
  // turns one failure into an infinite request loop (CCRS#1380 symptom 4).
  const lastReverseAttempt = useRef(null);
  // A clear or a newer selection invalidates earlier reverse-geocoding
  // responses, preventing a slow response from restoring a location the user
  // has already removed or replaced.
  const locationRequestId = useRef(0);
  const reverseGeocodeController = useRef(null);

  // Leaflet writes the stroke as an SVG DOM attribute, which doesn't resolve
  // CSS `var()`. Read the runtime accent at mount so the user-drawn polygon
  // tracks ThemeConfig.primary.accent instead of the legacy orange default.
  const accentColor = useMemo(() => {
    if (typeof window === "undefined" || !window.document) return "#F47738";
    const v = getComputedStyle(document.documentElement).getPropertyValue("--color-primary-accent").trim();
    return v || "#F47738";
  }, []);

  const wardStyle = useMemo(() => wardStyleFor(wardColor, selectedWard, hoveredWard), [wardColor, selectedWard, hoveredWard]);
  const onEachWard = useCallback((feature, layer) => {
    const code = feature?.properties?.code;
    // Live boundaries carry only the code (boundary-relationships has no name
    // field), so localize the code the same way the locality dropdown does —
    // t(<boundaryCode>) against the `rainmaker-boundary-<hierarchy>` module.
    // trans() echoes the key when unmapped, so an unseeded code still shows
    // the raw code rather than blank, and the label re-localizes on language
    // switch (i18n.language is in the dep list).
    const label = (code && trans(code)) || feature?.properties?.name || code;
    // CCSD-1993: Leaflet bindTooltip renders HTML; label is tenant-controlled
    // (boundary code / localization / GeoJSON name) — escape before binding.
    if (label) {
      const safeLabel = String(label).replace(/[&<>"']/g, (ch) =>
        ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[ch]));
      layer.bindTooltip(safeLabel, { sticky: true, direction: "top", className: "ward-tooltip" });
    }
    layer.on({
      mouseover: () => { if (selectedWard !== code) setHoveredWard(code); },
      mouseout:  () => setHoveredWard((c) => (c === code ? null : c)),
    });
  }, [selectedWard, trans, i18n.language]);

  // This key was historically global to the browser session, so it could
  // leak a pin from a previous complaint (and between citizen/employee
  // flows). Wizard-local formData is the sole restoration source now.
  useEffect(() => {
    Digit.SessionStorage.del("PGR_MAP_LOCATION");
  }, []);

  // Opens the map once MapConfig is in (and, without a configured centre, the
  // wards or the wait), then moves to a better view only while the citizen has
  // neither touched the map nor got a pin. A restored pin keeps the map on it.
  const hasPin = hasUsableGeoLocation(formData?.[config.key]);
  useEffect(() => {
    const key = nextOpeningView({ ready: isReady, view: openingView, boundariesDone, waitedOut, applied: appliedOpening, userMoved, hasPin });
    if (key) showOpeningView(key);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [isReady, openingView, boundariesDone, waitedOut, appliedOpening, userMoved, hasPin]);
  const openingPending = !appliedOpening && !waitedOut && !userMoved && !hasPin;

  useEffect(() => () => reverseGeocodeController.current?.abort(), []);

  // Sync FROM formData (wizard restore / re-entering the map step).
  //
  // Depend on the field's VALUES, not the formData object. The wizard
  // rebuilds formData on every patch — including the patch our own
  // fetchAddress issues through onSelect — so keying this effect on object
  // identity made it re-run after every fetch. When the reverse geocode came
  // back without an address (Nominatim error, rate limit, or a response with
  // no display_name), the re-run called fetchAddress again, whose onSelect
  // patched formData again: an infinite request loop that hammered Nominatim
  // (guaranteeing further rate-limit failures that sustained it) and kept the
  // map churning. Reported as CCRS#1380 symptom 4.
  const savedPoint = formData?.[config.key];
  const savedLat = savedPoint?.lat;
  const savedLng = savedPoint?.lng;
  const savedAddress = savedPoint?.address;
  useEffect(() => {
    if (!hasUsableGeoLocation(savedPoint)) return;
    setCoords({ lat: savedLat, lng: savedLng });
    setMarkerPos([savedLat, savedLng]);
    mapRef.current?.setView([savedLat, savedLng], DEFAULT_ZOOM);
    // Restore saved address if available
    if (savedAddress) {
      setAddress(savedAddress);
      setSearchQuery(savedAddress);
    } else if (!address && lastReverseAttempt.current !== `${savedLat},${savedLng}`) {
      // Only reverse-geocode coords that were never attempted (a genuine
      // restore, e.g. Back into the map step with a pin but no address). A
      // failed attempt must not re-trigger itself through the formData
      // round-trip; user actions (pin drop, search, locate-me) always go
      // through fetchAddress directly and are unaffected by this guard.
      fetchAddress(savedLat, savedLng);
    }
    // `address` is deliberately not a dep: it only gates the one-shot restore
    // fetch, and re-running on address changes would undo manual edits.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [savedLat, savedLng, savedAddress]);

  // The map opens on the wards loaded so far, so a pin can land in a ward that
  // hasn't arrived yet. Look again each time more wards come in, until the pin
  // has one; a ward the pin already has is never replaced.
  const savedWardCode = savedPoint?.ward?.code;
  useEffect(() => {
    if (savedWardCode || !hasUsableGeoLocation(savedPoint)) return;
    const ward = resolveWard(savedLat, savedLng, tenantBoundaries);
    if (!ward) return;
    setSelectedWard(ward.code);
    onSelect(config.key, { ...savedPoint, ward });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [tenantBoundaries, savedLat, savedLng, savedWardCode]);

  const fetchAddress = async (lat, lng, requestId = ++locationRequestId.current) => {
    // Record the attempt BEFORE the request so even a throwing fetch marks
    // these coords as tried — the sync effect keys off this to avoid looping.
    lastReverseAttempt.current = `${lat},${lng}`;
    const ward = resolveWard(lat, lng, tenantBoundaries);
    // More wards can arrive while the address loads: write the pin's ward as
    // it stands then, so a ward found in the meantime isn't written over.
    const wardOnWrite = () => ward || resolveWard(lat, lng, boundariesRef.current);
    setSelectedWard(ward?.code || null);
    reverseGeocodeController.current?.abort();
    const controller = new AbortController();
    reverseGeocodeController.current = controller;
    const timeoutId = setTimeout(() => controller.abort(), REVERSE_GEOCODE_TIMEOUT_MS);
    setIsSearching(true);
    try {
      const response = await fetch(
        `https://nominatim.openstreetmap.org/reverse?format=json&lat=${lat}&lon=${lng}&zoom=18&addressdetails=1${nominatimCountry}`,
        {
          headers: { "Accept-Language": nominatimLang },
          signal: controller.signal,
        }
      );
      const data = await response.json();
      if (requestId !== locationRequestId.current) return;
      if (data && data.display_name) {
        setAddress(data.display_name);
        setSearchQuery(data.display_name); // Update search bar with fetched address
        // Extract pincode if available
        let pincode = data.address?.postcode;
        if (!pincode && data.display_name) {
          // Fallback: Try to extract 6-digit pincode from display_name
          const pincodeMatch = data.display_name.match(/\b\d{6}\b/);
          if (pincodeMatch) {
            pincode = pincodeMatch[0];
          }
        }
        const locationData = { lat, lng, pincode, address: data.display_name, ward: wardOnWrite() };
        onSelect(config.key, locationData);
      } else {
        const locationData = { lat, lng, ward: wardOnWrite() };
        onSelect(config.key, locationData);
      }
    } catch (error) {
      if (requestId !== locationRequestId.current) return;
      // Replacements, Clear, unmounts and the timeout all abort deliberately.
      // The coordinate-only selection was already persisted before this
      // enrichment request, so an abort must not write it back a second time.
      if (error?.name === "AbortError") return;
      console.error("Error fetching address:", error);
      onSelect(config.key, { lat, lng, ward: wardOnWrite() });
    } finally {
      clearTimeout(timeoutId);
      if (reverseGeocodeController.current === controller) {
        reverseGeocodeController.current = null;
      }
      if (requestId === locationRequestId.current) setIsSearching(false);
    }
  };

  const updateLocation = async (lat, lng) => {
    if (!hasUsableGeoLocation({ lat, lng })) return;
    const requestId = ++locationRequestId.current;
    const ward = resolveWard(lat, lng, tenantBoundaries);
    setCoords({ lat, lng });
    setMarkerPos([lat, lng]);
    setSelectedWard(ward?.code || null);
    // Close the form-sync race before writing the coordinate-only value. The
    // write can re-render this component immediately; without this marker the
    // restore effect starts a second reverse lookup that supersedes this one.
    lastReverseAttempt.current = `${lat},${lng}`;
    // Persist the explicit user selection before reverse geocoding so a quick
    // Next click cannot lose the pin. Address/pincode enrichment follows.
    onSelect(config.key, { lat, lng, ward });
    await fetchAddress(lat, lng, requestId);
  };

  const handleMapClick = (e) => {
    const { lat, lng } = e.latlng;

    if (isPolygonMode) {
      setPolygonPoints([...polygonPoints, [lat, lng]]);
    } else {
      updateLocation(lat, lng);
      setSuggestions([]); // Clear suggestions on map click
    }
  };

  const fetchSuggestions = async (query) => {
    if (!query || query.length < 3) {
      setSuggestions([]);
      return;
    }
    try {
      const response = await fetch(
        `https://nominatim.openstreetmap.org/search?format=json&q=${encodeURIComponent(query)}&limit=5&addressdetails=1${nominatimSearchScope}`,
        { headers: { "Accept-Language": nominatimLang } }
      );
      const data = await response.json();
      setSuggestions(data);
    } catch (error) {
      console.error("Error fetching suggestions:", error);
    }
  };

  // Debounce the fetchSuggestions function
  const debouncedFetchSuggestions = useCallback(_.debounce(fetchSuggestions, 500), []);

  const handleInputChange = (e) => {
    const value = e.target.value;
    setSearchQuery(value);
    debouncedFetchSuggestions(value);
  };

  const handleSuggestionSelect = async (suggestion) => {
    const lat = parseFloat(suggestion.lat);
    const lng = parseFloat(suggestion.lon);

    setSearchQuery(suggestion.display_name);
    setSuggestions([]); // Clear suggestions
    markUserMoved();

    if (isPolygonMode) {
      setCoords({ lat, lng });
    } else {
      await updateLocation(lat, lng);
    }

    if (mapRef.current) {
      mapRef.current.setView([lat, lng], DEFAULT_ZOOM);
    }
  };

  const handleSearch = async (e) => {
    if (e) e.preventDefault(); // Prevent form submission
    if (!searchQuery.trim()) return;

    setIsSearching(true);
    try {
      const response = await fetch(
        `https://nominatim.openstreetmap.org/search?format=json&q=${encodeURIComponent(searchQuery)}&limit=1${nominatimSearchScope}`,
        { headers: { "Accept-Language": nominatimLang } }
      );
      const data = await response.json();

      if (data && data.length > 0) {
        const { lat, lon } = data[0];
        const latitude = parseFloat(lat);
        const longitude = parseFloat(lon);
        markUserMoved();

        if (isPolygonMode) {
          setCoords({ lat: latitude, lng: longitude });
        } else {
          await updateLocation(latitude, longitude);
        }
        setSuggestions([]);

        if (mapRef.current) {
          mapRef.current.setView([latitude, longitude], DEFAULT_ZOOM);
        }
      } else {
        setShowToast({ key: "error", label: t("CS_LOCATION_NOT_FOUND") });
      }
    } catch (error) {
      console.error("Error searching location:", error);
      setShowToast({ key: "error", label: t("CS_SEARCH_ERROR") });
    } finally {
      setIsSearching(false);
    }
  };

  const handleLocateMe = () => {
    if (navigator.geolocation) {
      setIsSearching(true);
      navigator.geolocation.getCurrentPosition(
        async (position) => {
          const { latitude, longitude } = position.coords;
          markUserMoved();
          if (isPolygonMode) {
            setCoords({ lat: latitude, lng: longitude });
          } else {
            await updateLocation(latitude, longitude);
          }
          if (mapRef.current) {
            mapRef.current.setView([latitude, longitude], DEFAULT_ZOOM);
          }
          setIsSearching(false);
        },
        (error) => {
          console.error("Error getting location:", error);
          setShowToast({ key: "error", label: t("CS_GEOLOCATION_ERROR") });
          setIsSearching(false);
        },
        {
          enableHighAccuracy: true,
          timeout: 10000,
          maximumAge: 0,
        }
      );
    } else {
      setShowToast({ key: "error", label: t("CS_GEOLOCATION_NOT_SUPPORTED") });
    }
  };

  const closeToast = () => {
    setShowToast(null);
  };

  const clearSearch = () => {
    locationRequestId.current += 1;
    reverseGeocodeController.current?.abort();
    reverseGeocodeController.current = null;
    lastReverseAttempt.current = null;
    debouncedFetchSuggestions.cancel();
    Digit.SessionStorage.del("PGR_MAP_LOCATION");
    setSearchQuery("");
    setAddress("");
    setMarkerPos(null);
    setSuggestions([]);
    setPolygonPoints([]);
    setSelectedWard(null);
    setIsSearching(false);
    showOpeningView(openingViewKey(openingView, boundariesDone));
    // Clear location from formData
    onSelect(config.key, null);
  };

  const togglePolygonMode = () => {
    setIsPolygonMode(!isPolygonMode);
    setPolygonPoints([]); // Clear points when toggling
  };

  return (
    <div style={{ marginBottom: "24px" }}>
      <CardLabel>{t("CS_ADDCOMPLAINT_SELECT_GEOLOCATION_TEXT")}</CardLabel>

      <div style={{ position: "relative", height: "calc(100vh - 400px)", minHeight: "390px", width: "100%" }}>

        {/* Map Container - Responsible for the curved look */}
        <div style={{
          position: "absolute",
          top: 0,
          left: 0,
          right: 0,
          bottom: 0,
          borderRadius: "20px",
          overflow: "hidden",
          border: "1px solid #d6d5d4",
          boxShadow: "0 4px 6px rgba(0,0,0,0.1)",
          zIndex: 0
        }}>
          <MapContainer
            center={[coords.lat, coords.lng]}
            zoom={markerPos ? DEFAULT_ZOOM : openingView.zoom}
            minZoom={minZoom}
            maxZoom={maxZoom}
            style={{ height: "100%", width: "100%" }}
            zoomControl={false}
          >
            <MapRefSetter mapRef={mapRef} />
            <OpeningViewSetter request={openingRequest} />
            <UserInputWatcher onInput={markUserMoved} />
            <MapClickHandler onClick={handleMapClick} />
            <TileLayer key={tileUrl} attribution={tileAttribution} url={tileUrl} eventHandlers={tileEvents} />
            {tenantBoundaries?.features?.length > 0 && (
              <GeoJSON
                key={`${selectedWard || "_"}-${hoveredWard || "_"}-${tenantBoundaries.features.length}-${i18n.language}`}
                data={tenantBoundaries}
                style={wardStyle}
                onEachFeature={onEachWard}
              />
            )}
            {!isPolygonMode && markerPos && (
              <Marker position={markerPos}>
                {address && (
                  <Tooltip permanent direction="top" offset={[0, -30]} opacity={1} className="custom-leaflet-tooltip">
                    <div style={{
                      fontSize: "14px",
                      fontWeight: "600",
                      // Inherit the themed tooltip text: the surface is
                      // --color-tooltip-bg (navy on CMS Blue), so a fixed
                      // near-black left the address dark on dark.
                      color: "inherit",
                      padding: "4px 8px",
                      whiteSpace: "normal",
                      textAlign: "center",
                      minWidth: "150px",
                      maxWidth: "300px"
                    }}>
                      {address}
                    </div>
                  </Tooltip>
                )}
              </Marker>
            )}
            {isPolygonMode && polygonPoints.length > 0 && (
              <Polygon positions={polygonPoints} color={accentColor} />
            )}
          </MapContainer>

          {tilesFailed && (
            <div
              role="status"
              style={{
                position: "absolute",
                bottom: "30px",
                left: "20px",
                right: "90px",
                maxWidth: "480px",
                zIndex: 999,
                backgroundColor: "white",
                borderRadius: "12px",
                boxShadow: "0 2px 8px rgba(0,0,0,0.15)",
                padding: "12px 16px",
                fontSize: "14px",
                color: "#0B0C0C"
              }}
            >
              {translateOr(t, "CS_MAP_TILES_FAILED", "Map couldn't load. You can still pick the location by typing the address/area.")}
            </div>
          )}

          {(isSearching || openingPending) && (
            <div style={{
              position: "absolute",
              top: 0,
              left: 0,
              right: 0,
              bottom: 0,
              backgroundColor: "rgba(255,255,255,0.7)",
              zIndex: 1000,
              pointerEvents: "none",
              display: "flex",
              justifyContent: "center",
              alignItems: "center"
            }}>
              <Loader />
            </div>
          )}

          {/* Search Bar Overlay - Shows only when NOT in Polygon Mode */}
          <div style={{
            position: "absolute",
            top: "20px",
            left: "20px",
            zIndex: 999,
            width: "calc(100% - 40px)",
            maxWidth: "600px"
          }}>
            <div style={{
              backgroundColor: "white",
              borderRadius: "24px",
              boxShadow: "0 2px 8px rgba(0,0,0,0.15)",
              display: "flex",
              alignItems: "center",
              padding: "4px 8px 4px 16px",
              height: "48px",
              width: "100%",
              transition: "all 0.3s ease-in-out",
              position: "relative"
            }}>
              <div
                onClick={(e) => handleSearch(e)}
                style={{
                  cursor: "pointer",
                  display: "flex",
                  alignItems: "center",
                  justifyContent: "center",
                  marginRight: "8px"
                }}
              >
                <SearchIcon />
              </div>

              <input
                ref={searchInputRef}
                type="text"
                placeholder={t("CS_COMMON_SEARCH_PLACEHOLDER")}
                value={searchQuery}
                onChange={handleInputChange}
                onKeyPress={(e) => {
                  if (e.key === "Enter") {
                    e.preventDefault();
                    handleSearch(e);
                  }
                }}
                style={{
                  border: "none",
                  outline: "none",
                  width: "100%",
                  padding: "8px 0",
                  fontSize: "16px",
                  color: "#0B0C0C",
                  backgroundColor: "transparent"
                }}
              />

              {searchQuery && (
                <div
                  onClick={clearSearch}
                  style={{
                    cursor: "pointer",
                    padding: "8px",
                    display: "flex",
                    alignItems: "center",
                    justifyContent: "center",
                    color: "#505A5F"
                  }}
                >
                  <CloseIcon />
                </div>
              )}
            </div>

            {/* Suggestions Dropdown */}
            {suggestions.length > 0 && (
              <div style={{
                position: "absolute",
                top: "100%",
                left: 0,
                right: 0,
                backgroundColor: "white",
                borderRadius: "8px",
                boxShadow: "0 4px 12px rgba(0,0,0,0.15)",
                marginTop: "8px",
                maxHeight: "200px",
                overflowY: "auto",
                zIndex: 1000
              }}>
                {suggestions.map((suggestion, index) => (
                  <div
                    key={index}
                    onClick={() => handleSuggestionSelect(suggestion)}
                    style={{
                      padding: "12px 16px",
                      cursor: "pointer",
                      borderBottom: index < suggestions.length - 1 ? "1px solid #eee" : "none",
                      fontSize: "14px",
                      color: "#0B0C0C",
                      transition: "background-color 0.2s"
                    }}
                    onMouseEnter={(e) => e.currentTarget.style.backgroundColor = "#f5f5f5"}
                    onMouseLeave={(e) => e.currentTarget.style.backgroundColor = "white"}
                  >
                    {suggestion.display_name}
                  </div>
                ))}
              </div>
            )}
          </div>

          {/* Polygon Points Table - Top Left, below Search Bar */}
          {isPolygonMode && (
            <div style={{
              position: "absolute",
              top: "80px",
              left: "20px",
              zIndex: 999,
              backgroundColor: "white",
              borderRadius: "12px",
              boxShadow: "0 2px 8px rgba(0,0,0,0.15)",
              padding: "16px",
              width: "auto",
              minWidth: "300px",
              maxWidth: "400px",
              maxHeight: "300px",
              display: "flex",
              flexDirection: "column"
            }}>
              <div style={{ display: "flex", justifyContent: "space-between", alignItems: "center", marginBottom: "12px" }}>
                <div style={{ fontSize: "16px", fontWeight: "600", color: "#0B0C0C" }}>{translateOr(t, "CS_MAP_SELECTED_LOCATIONS", "Selected Locations")}</div>
                {polygonPoints.length > 0 ? (
                  <div
                    onClick={() => setPolygonPoints([])}
                    style={{
                      cursor: "pointer",
                      color: "#B91E1E", // Red color for clear
                      fontSize: "14px",
                      fontWeight: "500"
                    }}
                  >
                    {t("Clear")}
                  </div>
                ) : (
                  <div
                    onClick={togglePolygonMode}
                    style={{
                      cursor: "pointer",
                      color: "#505A5F",
                      display: "flex",
                      alignItems: "center",
                      justifyContent: "center"
                    }}
                    title={t("CS_CLOSE_POLYGON_MODE")}
                  >
                    <CloseIcon />
                  </div>
                )}
              </div>

              {polygonPoints.length > 0 ? (
                <div style={{ overflowY: "auto" }}>
                  <table style={{ width: "100%", borderCollapse: "collapse" }}>
                    <thead>
                      <tr style={{ borderBottom: "1px solid #d6d5d4" }}>
                        <th style={{ textAlign: "left", padding: "8px 4px", fontSize: "12px", color: "#505A5F", fontWeight: "600" }}>{t("Latitude")}</th>
                        <th style={{ textAlign: "left", padding: "8px 4px", fontSize: "12px", color: "#505A5F", fontWeight: "600" }}>{t("Longitude")}</th>
                      </tr>
                    </thead>
                    <tbody>
                      {polygonPoints.map((point, index) => (
                        <tr key={index} style={{ borderBottom: "1px solid #eee" }}>
                          <td style={{ padding: "8px 4px", fontSize: "14px", color: "#0B0C0C" }}>{point[0].toFixed(5)}</td>
                          <td style={{ padding: "8px 4px", fontSize: "14px", color: "#0B0C0C" }}>{point[1].toFixed(5)}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              ) : (
                <div style={{ fontSize: "14px", color: "#505A5F", fontStyle: "italic" }}>
                  {translateOr(t, "CS_MAP_CLICK_TO_SELECT_POINTS", "Click on map to select points")}
                </div>
              )}
            </div>
          )}

          {/* Polygon Toggle Button */}
          <div
            onClick={togglePolygonMode}
            style={{
              position: "absolute",
              bottom: "85px",
              right: "20px",
              zIndex: 999,
              backgroundColor: "white",
              padding: "12px",
              borderRadius: "50%",
              boxShadow: "0 2px 8px rgba(0,0,0,0.15)",
              cursor: "pointer",
              display: "flex",
              alignItems: "center",
              justifyContent: "center",
              transition: "transform 0.2s"
            }}
            onMouseEnter={(e) => e.currentTarget.style.transform = "scale(1.1)"}
            onMouseLeave={(e) => e.currentTarget.style.transform = "scale(1)"}
            title={t("CS_SELECT_AREA")}
          >
            <PolygonIcon active={isPolygonMode} />
          </div>

          {/* Locate Me Button */}
          <div
            onClick={handleLocateMe}
            style={{
              position: "absolute",
              bottom: "30px",
              right: "20px",
              zIndex: 999,
              backgroundColor: "white",
              padding: "12px",
              borderRadius: "50%",
              boxShadow: "0 2px 8px rgba(0,0,0,0.15)",
              cursor: "pointer",
              display: "flex",
              alignItems: "center",
              justifyContent: "center",
              transition: "transform 0.2s"
            }}
            onMouseEnter={(e) => e.currentTarget.style.transform = "scale(1.1)"}
            onMouseLeave={(e) => e.currentTarget.style.transform = "scale(1)"}
            title={t("CS_LOCATE_ME")}
          >
            <LocateIcon />
          </div>

        </div>

      </div>

      {showToast && (
        <Toast
          error={showToast.key === "error"}
          label={showToast.label}
          onClose={closeToast}
          isDleteBtn={true}
          autoDismiss={true}
        />
      )}
    </div>
  );
};

export default GeoLocations;
