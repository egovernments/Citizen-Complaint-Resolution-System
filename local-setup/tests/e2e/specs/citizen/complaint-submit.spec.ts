/**
 * Citizen full complaint-submit regression (ethiopia, 2026-06-11).
 *
 * Repro: the create-complaint wizard completed every step but the final
 * SUBMIT was vetoed with "Sorry we are not providing service in this
 * city" (CS_COMMON_PINCODE_NOT_SERVICABLE). Two stacked causes: the
 * default-data-handler template seeded pg's Indian pincode allowlist
 * (143001–143005) onto the new tenant, and the client-side gate only
 * honored the map-resolved ward — never the manually selected one,
 * which is the only kind a tenant without boundary polygons can produce.
 *
 * The test drives the whole wizard as a citizen — complaint type,
 * map-pin confirm, the service-driven boundary cascade (whatever shape
 * the tenant's hierarchy is — ethiopia is Region→Ward, ke is
 * County→SubCounty→Ward) PLUS a typed postal code (the exact input that
 * used to trip the false veto) — through SUBMIT, and asserts the
 * response page confirms submission. At each boundary level it also
 * asserts the dropdown label and option text are localized, so a
 * tenant shipping raw localization keys (BOUNDARY.OROMIA,
 * ADMIN_KE_NAIROBI, …) fails fast instead of submitting a complaint
 * whose location chip is unreadable. One real complaint is created per
 * run, consistent with the other lifecycle suites.
 *
 * A second test in the same describe.serial block opens a fresh page and
 * clicks "My Complaints" on the citizen home, verifying that the
 * complaint we just filed shows up in the list. The citizen-side
 * inbox is the citizen's only confirmation surface — if filing succeeds
 * but the inbox doesn't render the new reference, the workflow is
 * broken from the user's POV even though pgr-services holds the row.
 */
import { test, expect, type Page } from '@playwright/test';
import { citizenLoginViaApi } from '../../utils/citizen-auth';
import { appBase } from '../../utils/auth';
import { pickSelectOption } from '../../utils/select';

// Visible text that looks like a raw localization key: uppercase
// letter/digit run with at least one `.`/`_` separator. Matches
// BOUNDARY.OROMIA, ADMIN_KE_NAIROBI, SERVICEDEFS.DRAINS,
// CS_COMMON_COMPLAINT_SUBMITTED. Does NOT match real display names
// ("Oromia", "Nairobi County", "Bomet") or dashed identifiers
// (PGR-2026-06-13-004235).
const RAW_KEY_RE = /\b[A-Z][A-Z0-9]*(?:[._][A-Z0-9]+)+\b/g;
const rawKeysIn = (text: string) =>
  [...new Set(text.match(RAW_KEY_RE) || [])];

type LocFetch = { url: string; messageCount: number };
function captureLoc(page: Page, sink: LocFetch[]) {
  page.on('response', async (resp) => {
    if (!resp.url().includes('/localization/messages/v1/_search')) return;
    try {
      const body = await resp.json();
      const msgs = Array.isArray(body?.messages) ? body.messages : [];
      sink.push({ url: resp.url(), messageCount: msgs.length });
    } catch {
      /* aborted/non-JSON */
    }
  });
}

/**
 * A postal code that passes the tenant's postal rule, read the way the
 * wizard reads it (products/pgr utils/postalCode.js: the MDMS FormValidations
 * row, then globalConfigs CORE_POSTAL_CONFIGS). Built from the rule, so it is
 * in no allowlist a stale bootstrap could have copied.
 */
async function validPostalCode(page: Page): Promise<string> {
  const pattern = await page.evaluate(() => {
    const w = window as any;
    const getConfig = w.globalConfigs?.getConfig;
    return w.__DIGIT_FORM_VALIDATIONS?.postalCode?.pattern
      || [getConfig?.('CORE_POSTAL_CONFIGS'), getConfig?.('CORE_POSTAL_CODE_CONFIGS')].find((c: any) => c?.postalCodePattern)?.postalCodePattern
      || '^[0-9]{5}$';
  });
  // A leading single-digit class counts as one more digit (India's ^[1-9][0-9]{5}$ is 6), as in the app.
  const m = String(pattern).match(/^\^?(\[(?:\d(?:-\d)?)+\])?\[0-9\]\{\s*(\d+)\s*\}\$?$/);
  const digits = m ? Number(m[2]) + (m[1] ? 1 : 0) : null;
  if (!m || !digits) throw new Error(`Postal rule ${pattern} is not an N-digit rule; extend validPostalCode for it`);
  // Start with a digit the leading class allows, e.g. 2 for [2-9].
  return (m[1] ? m[1].charAt(1) : '1').padEnd(digits, '0');
}


test.describe.serial('Citizen complaint submit + view', () => {
  test.slow();

  // Shared across the serial pair — the submit test captures the new
  // reference; the view test asserts it shows up in "My Complaints".
  let filedComplaintRef: string | null = null;

  test('full wizard with typed postal code submits successfully', async ({ page }) => {
    // Pin the map's reverse-geocode to an answer WITHOUT a postcode.
    // When Nominatim returns one, the postal field is map-filled and
    // read-only, formData.postalCode stays unset, and the allowlist
    // gate is bypassed — i.e. the typed-postal path under test never
    // runs. Stubbing keeps that branch deterministic (and the run
    // independent of OSM availability/rate limits).
    await page.route('**nominatim.openstreetmap.org/reverse*', (route) =>
      route.fulfill({
        contentType: 'application/json',
        body: JSON.stringify({
          display_name: 'Meskel Square, Addis Ababa, Ethiopia',
          address: { city: 'Addis Ababa', country: 'Ethiopia' },
        }),
      })
    );

    await citizenLoginViaApi(page);
    await page.goto(`${appBase()}/citizen/pgr/create-complaint/complaint-type`);

    const nextBtn = page.getByRole('button', { name: /^next$/i });

    // ── Step 1, Complaint Details: description, then each complaint-type
    // level (#lvl-0, #lvl-1, …) until the chosen branch ends ──
    const description = page.locator('#complaint-description');
    await description.waitFor({ state: 'visible', timeout: 30_000 });
    await description.fill('e2e submit regression — typed postal code, manual ward selection');
    for (let level = 0; level < 6; level++) {
      const typeCombo = page.locator(`#lvl-${level}`);
      if (!await typeCombo.isVisible().catch(() => false)) break;
      await expect(typeCombo).toBeEnabled({ timeout: 15_000 });
      console.log(`COMPLAINT TYPE level ${level}:`, await pickSelectOption(page, typeCombo));
    }
    await expect(nextBtn).toBeEnabled({ timeout: 10_000 });
    await nextBtn.click();

    // ── Step 2, Location: service-driven boundary cascade + typed
    // postal code. The hierarchy is fetched from boundary-service per
    // tenant, so walk every `[id^="boundary-"]` dropdown in DOM order
    // rather than hardcoding level names. At each level assert (a) the
    // dropdown's label is not a raw localization key and (b) no option
    // text is a raw key — a citizen cannot tell BOUNDARY.OROMIA /
    // ADMIN_KE_NAIROBI apart from a real area name.
    //
    // No boundary polygons on this tenant, so the map never auto-fills
    // the cascade; the citizen picks manually. This manual selection is
    // exactly what must supersede the pincode allowlist at submit.

    const pickedLevels: string[] = [];
    for (let level = 0; level < 6; level++) {
      const combo = page.locator('[id^="boundary-"]').nth(level);
      try {
        await combo.waitFor({
          state: 'visible',
          timeout: level === 0 ? 30_000 : 15_000,
        });
      } catch {
        break; // cascade exhausted
      }

      const comboId = (await combo.getAttribute('id')) || `boundary-${level}`;

      // (a) label localized
      const labelText = await page
        .locator(`label[for="${comboId}"]`)
        .innerText()
        .catch(() => '');
      const ariaLabel = (await combo.getAttribute('aria-label')) || '';
      const labelKeys = rawKeysIn(labelText + '\n' + ariaLabel);
      expect(
        labelKeys,
        `boundary "${comboId}" label is unlocalized: ${labelKeys.join(
          ', '
        )} (label="${labelText.trim()}" aria="${ariaLabel}")`
      ).toHaveLength(0);

      // (b) options localized
      await combo.click();
      const options = page.getByRole('option');
      await expect
        .poll(async () => options.count(), { timeout: 20_000 })
        .toBeGreaterThan(0);
      const optionLabels = await options.allInnerTexts();
      const optionKeys = rawKeysIn(optionLabels.join('\n'));
      expect(
        optionKeys,
        `boundary "${comboId}" options contain raw keys: ${optionKeys
          .slice(0, 5)
          .join(', ')} (sample: ${optionLabels.slice(0, 5).join(' | ')})`
      ).toHaveLength(0);

      // Commit by keyboard: the popover can sit outside the viewport (see utils/select.ts).
      const pickedLabel = (await options.first().innerText()).trim();
      await page.keyboard.press('Enter');
      await expect(combo).toContainText(pickedLabel);
      pickedLevels.push(`${comboId}=${pickedLabel}`);
      console.log(`BOUNDARY ${comboId}: ${pickedLabel}`);
    }

    expect(
      pickedLevels.length,
      'no boundary cascade dropdowns rendered — boundary hierarchy missing or wizard structure changed'
    ).toBeGreaterThan(0);

    const postal = page.locator('#postal-code');
    const postalCode = await validPostalCode(page);
    await expect(postal).toBeEnabled();
    await postal.click();
    // Type key-by-key — the field once disabled itself after the first
    // keystroke (fixed in d3caecb1), which fill() would mask.
    await page.keyboard.type(postalCode, { delay: 60 });
    await expect(postal).toHaveValue(postalCode);

    await expect(nextBtn).toBeEnabled({ timeout: 10_000 });
    await nextBtn.click();

    // ── Step 3, Review → Submit complaint ──
    const submitBtn = page.getByRole('button', { name: /submit complaint/i });
    await expect(submitBtn).toBeEnabled({ timeout: 15_000 });
    await submitBtn.click();

    // The old bug surfaced here: an inline serviceability veto instead
    // of navigation. Assert the veto never shows AND we land on the
    // response page with a success headline + complaint reference.
    await page.waitForURL((url) => url.pathname.includes('/pgr/response'), { timeout: 30_000 });
    const bodyText = await page.locator('body').innerText();

    expect(bodyText).not.toMatch(/not providing service|NOT_SERVICABLE/i);
    expect(bodyText).toMatch(/complaint submitted|CS_COMMON_COMPLAINT_SUBMITTED/i);
    expect(bodyText).not.toMatch(/couldn't be submitted|NOT_SUBMITTED/i);

    // Complaint reference chip (serviceRequestId, e.g. PGR-2026-06-11-001234).
    const refMatch = bodyText.match(/PGR[-/][A-Z0-9-/]+/i);
    expect(refMatch, `no complaint reference visible on response page:\n${bodyText.slice(0, 600)}`).toBeTruthy();
    filedComplaintRef = refMatch?.[0] ?? null;
    console.log('COMPLAINT REFERENCE:', filedComplaintRef);
  });

  test('filed complaint appears in the citizen "My Complaints" list', async ({
    page,
  }) => {
    expect(
      filedComplaintRef,
      'submit step did not capture a complaint reference; nothing to verify in the inbox'
    ).toBeTruthy();
    const ref = filedComplaintRef!;

    const locFetches: LocFetch[] = [];
    captureLoc(page, locFetches);

    // New page context: the SPA builds a fresh DIGIT session from the
    // worker's citizen sign-in. The inbox is server-driven (tied to the
    // citizen's DIGIT user UUID), so the just-filed reference must be
    // retrievable from a clean session, not just the one that submitted it.
    await citizenLoginViaApi(page);
    await page.goto(`${appBase()}/citizen`);

    // "My Complaints" on the V2 citizen home is a card / link / button
    // depending on the layout — match on accessible name, click
    // whatever interactive element exposes it.
    const myComplaints = page
      .getByRole('link', { name: /my complaints/i })
      .or(page.getByRole('button', { name: /my complaints/i }))
      .or(page.getByText(/my complaints/i))
      .first();
    await myComplaints.waitFor({ state: 'visible', timeout: 30_000 });
    await myComplaints.click();

    // Don't pin the route — V2 has used /pgr/inbox and /pgr/complaints
    // in different revisions; the assertion is that the reference is
    // visible somewhere on the resulting page within the network +
    // render budget.
    await expect
      .poll(
        async () => (await page.locator('body').innerText()).includes(ref),
        { timeout: 30_000 }
      )
      .toBe(true);
    console.log('VERIFIED COMPLAINT VISIBLE IN MY COMPLAINTS:', ref);

    // The inbox is the citizen's confirmation surface — status labels,
    // complaint-type names, action buttons must all be localized text,
    // not raw keys. A row that shows "CS_COMMON_PENDING" /
    // "SERVICEDEFS.DRAINS" is a regression even if the reference is
    // present, since the citizen cannot read what state their
    // complaint is in.
    const inboxText = await page.locator('body').innerText();
    const rawKeys = rawKeysIn(inboxText);
    if (rawKeys.length) {
      console.log('LOCALIZATION FETCHES:');
      for (const f of locFetches) {
        console.log(`  msgs=${f.messageCount} ${f.url}`);
      }
    }
    expect(
      rawKeys,
      `"My Complaints" page shows raw localization keys: ${rawKeys
        .slice(0, 10)
        .join(', ')}`
    ).toHaveLength(0);
  });
});
