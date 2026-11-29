// Pins how the complaint forms read the postal rule's shape: a plain N-digit
// rule gets the number pad and an "N-digit" error, anything else the full
// keyboard and the generic error.
// Run from digit-ui-esbuild/:  node --test tests/postalCode.test.js

const { test, afterEach } = require("node:test");
const assert = require("node:assert/strict");
const path = require("path");
const fs = require("fs");
const os = require("os");
const esbuild = require("esbuild");

const ENTRY = path.join(__dirname, "../products/pgr/src/utils/postalCode.js");
const OUT = path.join(os.tmpdir(), `postalCode.cjs.${process.pid}.js`);
esbuild.buildSync({ entryPoints: [ENTRY], bundle: true, format: "cjs", platform: "neutral", outfile: OUT });
process.on("exit", () => {
  try {
    fs.unlinkSync(OUT);
  } catch {
    // Best effort; the temp file is process-scoped.
  }
});
const { isPostalCodeNumeric, getPostalCodeErrorMessage, isPostalCodeValid } = require(OUT);

// An i18n t() with no translations, so the English fallbacks show.
const t = (key) => key;
const rule = (pattern) => {
  globalThis.window = { __DIGIT_FORM_VALIDATIONS: { postalCode: { pattern } } };
};
afterEach(() => {
  delete globalThis.window;
});

test("a plain N-digit rule gets the number pad and the N-digit message", () => {
  rule("^[0-9]{5}$");
  assert.equal(isPostalCodeNumeric(), true);
  assert.equal(getPostalCodeErrorMessage(t), "Please enter a valid 5-digit postal code");
});

// #2787: sign-up gives an India workspace ^[1-9][0-9]{5}$ (no leading 0).
test("a leading single-digit class counts as one more digit", () => {
  rule("^[1-9][0-9]{5}$");
  assert.equal(isPostalCodeNumeric(), true);
  assert.equal(getPostalCodeErrorMessage(t), "Please enter a valid 6-digit postal code");
  assert.equal(isPostalCodeValid("110001"), true);
  assert.equal(isPostalCodeValid("012345"), false);
});

test("other shapes get the full keyboard and the generic message", () => {
  for (const pattern of ["^[A-Z][0-9]{5}$", "^(?:[1-9][0-9]{3}|[0-9]{4}-[0-9]{2}|[1-3][0-9]{4}-[0-9]{3})$", "^[0-9]{5}(-[0-9]{4})?$"]) {
    rule(pattern);
    assert.equal(isPostalCodeNumeric(), false, pattern);
    assert.equal(getPostalCodeErrorMessage(t), "Please enter a valid postal code", pattern);
  }
});
