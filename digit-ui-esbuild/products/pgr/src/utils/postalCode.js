// Postal-code validation, shared by every PGR create-complaint surface
// (employee form, legacy citizen FormExplorer, citizen v2 flow) so the
// three don't drift the way they used to (CCRS#722).
//
// The pattern is the SINGLE source of truth: a regex already expresses
// length, starting-digit constraints, and alnum shapes in one place, so
// there's no separate length/message field that can go stale relative
// to it. Resolution order matches `resolvePostalRule()` in
// configurator/src/admin/validation.ts — one precedence for one rule,
// so a tenant can't see a different pattern in DIGIT Studio than in the
// PGR create-complaint flows:
//   1. `window.__DIGIT_FORM_VALIDATIONS.postalCode.pattern` — the MDMS
//      channel: a `fieldType: "postalCode"` row in
//      `common-masters.FormValidations`, mirrored onto a window channel
//      named after that master (keyed by fieldType, exactly like the
//      rows themselves) by useMobileValidation here and usePostalRule in
//      the configurator. This is the PRIMARY per-tenant knob: DDH seeds
//      a default 5-digit row at tenant creation, and editing it (DIGIT
//      Studio's FormValidations editor) changes the tenant's rule — it
//      outranks `core_postal_configs`, here AND in Studio, by design.
//   2. `CORE_POSTAL_CONFIGS.postalCodePattern` from globalConfigs (set
//      per-tenant in the ansible inventory, see
//      local-setup/ansible/inventory/host_vars/_example.yml), with the
//      legacy `CORE_POSTAL_CODE_CONFIGS` key honoured too.
//   3. The legacy 5-digit default.
//
// The error message is always derived from this pattern rather than read
// from a config override: when the pattern is a plain `^[0-9]{N}$` shape
// we pull N out of it and resolve a length-parameterized, localized key
// (`CS_COMPLAINT_POSTALCODE_INVALID_ERROR_LEN`, seeded per-locale in the
// `rainmaker-pgr` localization module — see
// utilities/default-data-handler/src/main/resources/localisations/*/rainmaker-pgr.json).
// For non-numeric-length patterns (e.g. UK alnum) we fall back to a
// generic, still-localized message instead of asserting a wrong digit
// count.

export function getPostalCodePattern() {
  if (typeof window === "undefined") return "^[0-9]{5}$";
  const mdmsPattern = window.__DIGIT_FORM_VALIDATIONS?.postalCode?.pattern;
  if (mdmsPattern) return mdmsPattern;
  const getConfig = window.globalConfigs?.getConfig;
  // Select on the field, not the config object: the ansible template
  // (globalConfigs.js.j2) renders CORE_POSTAL_CONFIGS as at least `{}`,
  // which is truthy — an `||` on the object would never reach the legacy
  // key on any ansible-rendered globalConfigs.
  const cfg =
    [getConfig?.("CORE_POSTAL_CONFIGS"), getConfig?.("CORE_POSTAL_CODE_CONFIGS")]
      .find((c) => c?.postalCodePattern) || {};
  return cfg.postalCodePattern || "^[0-9]{5}$";
}

/**
 * Digit count for a whole `^[0-9]{N}$`-shaped pattern, or null for anything
 * else (e.g. alnum shapes like the UK example, which must fall back to the
 * generic message rather than misreporting an unrelated `{N}` quantifier
 * found elsewhere in the pattern). A leading single-digit class counts as one
 * more digit, so India's `^[1-9][0-9]{5}$` (no leading 0) reads as 6 (#2787).
 */
function getPostalCodeDigitLength() {
  const m = String(getPostalCodePattern()).match(/^\^?(\[(?:\d(?:-\d)?)+\])?\[0-9\]\{\s*(\d+)\s*\}\$?$/);
  return m ? String(Number(m[2]) + (m[1] ? 1 : 0)) : null;
}

/**
 * True when the configured pattern is a plain digits-only shape. Used by
 * inputs to decide whether to hint a numeric mobile keyboard
 * (`inputMode="numeric"`) — digit-only tenants (KE 5, MZ 4, IN 6) keep the
 * number pad, while alnum/dash tenants get the full keyboard they need.
 */
export function isPostalCodeNumeric() {
  return getPostalCodeDigitLength() != null;
}

/** Optional field — only the format is enforced, and only when a value is present. */
export function isPostalCodeValid(value) {
  const s = String(value ?? "").trim();
  if (s.length === 0) return true;
  try {
    return new RegExp(getPostalCodePattern()).test(s);
  } catch {
    return true; // a malformed configured pattern must never hard-block the form
  }
}

/**
 * @param {(k: string, opts?: Record<string, unknown>) => string} t  i18n translate
 */
export function getPostalCodeErrorMessage(t) {
  const len = getPostalCodeDigitLength();
  if (len) {
    const key = "CS_COMPLAINT_POSTALCODE_INVALID_ERROR_LEN";
    const out = t(key, { length: len });
    return out === key ? `Please enter a valid ${len}-digit postal code` : out;
  }
  const genericKey = "CS_COMPLAINT_POSTALCODE_INVALID_ERROR_GENERIC";
  const out = t(genericKey);
  return out === genericKey ? "Please enter a valid postal code" : out;
}
