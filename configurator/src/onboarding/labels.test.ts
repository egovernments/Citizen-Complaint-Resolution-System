import { readdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import { ONBOARDING_STEPS } from './steps';
import { BRAND_THEMES } from './brandThemes';
import { STEP_REQUIREMENT, WORKSPACE_ERRORS } from './errors';
import { INVITE_ERRORS } from './employees/inviteErrors';
import { PROVISIONING_STEP_LABELS } from '@/api/onboarding';
import { PROVISIONING_ERRORS, SIGNUP_ERRORS, SIGNUP_FIELD_ERRORS, signupFieldKey } from './signup/signupErrors';
import { CONFIDENCE_HINT, CONFIDENCE_LABEL, STATUS_LABEL } from '@/utils/officialBoundaries';
import { TURBOPASS_UNAVAILABLE_MESSAGE } from '@/utils/turbopassSuggestions';
import { GOOGLE_KEY_REJECTED_MESSAGE } from '@/utils/googleMaps';

/**
 * Onboarding's English lives in the code, as each t(key, english) call's fallback. The two
 * configurator-ui copies, the ansible bundle and pgr-services' workspace pack, must carry the same
 * en_IN entries, so translators and the Localization screen see every string.
 *
 * Out of date? Regenerate both: UPDATE_LABELS=1 npx vitest run src/onboarding/labels.test.ts
 * (existing workspaces get new pack entries with the next platform seed version bump).
 */

const CONFIGURATOR = path.resolve(__dirname, '..', '..');
const REPO = path.resolve(CONFIGURATOR, '..');
const ANSIBLE = path.join(REPO, 'local-setup/ansible/files/configurator-localization/configurator-ui.json');
const PACK = path.join(REPO, 'backend/pgr-services/src/main/resources/onboarding/l10n/en_IN/configurator-ui.json');

interface Message {
  code: string;
  message: string;
  module: string;
  locale: string;
}

function sources(dir: string): string[] {
  return readdirSync(dir).flatMap((name) => {
    const file = path.join(dir, name);
    if (statSync(file).isDirectory()) return sources(file);
    return /\.tsx?$/.test(name) && !/\.test\.tsx?$/.test(name) ? [file] : [];
  });
}

/** t('key', 'English') and MessageError('key', 'English') calls, the key as written (bare, or app.* for a shared label). */
function staticCalls(): Map<string, string> {
  const found = new Map<string, string>();
  const call = /\b(?:t|MessageError)\(\s*'([^']+)'\s*,\s*'((?:[^'\\]|\\.)*)'/g;
  // memberActions sits under identity but throws what the Employees step shows; SignupPage is the founder's
  // provisioning screen.
  const extra = ['src/App.tsx', 'src/identity/memberActions.ts', 'src/pages/SignupPage.tsx'].map((file) => path.join(CONFIGURATOR, file));
  for (const file of [...sources(path.join(CONFIGURATOR, 'src/onboarding')), ...extra]) {
    for (const [, key, raw] of readFileSync(file, 'utf8').matchAll(call)) {
      const english = raw.replace(/\\n/g, '\n').replace(/\\'/g, "'");
      const seen = found.get(key);
      if (seen !== undefined && seen !== english) {
        throw new Error(`${key} has two English texts: "${seen}" and "${english}" (${path.relative(REPO, file)})`);
      }
      found.set(key, english);
    }
  }
  return found;
}

/**
 * Keys the code no longer uses, with the text they were seeded with. Workspaces keep what they were
 * seeded with and the upgrader never rewrites a key, so the pack keeps these unchanged and the
 * reworded text lives under a new key.
 */
const RETIRED: Record<string, string> = {
  'employees.signs_in_as': 'They sign in as %{username}.',
  'bulk_employees.got_account': 'User account (username: employee code)',
  // The employee upload's results list every row to fix by number now (#2799, #2800).
  'bulk_employees.more_errors': '...and %{smart_count} more errors',
  'bulk_employees.check_failures': 'Check the failure list below and retry the failed rows.',
  'bulk_employees.failed_rows': 'Failed rows:',
  // Its banner counts every row still to fix, refused or failed, as "%{created} created, %{smart_count} still to fix".
  'bulk_employees.some_created': 'Created %{created}, %{failed} failed',
  'bulk_employees.none_created': 'No employees created — %{failed} failed',
  // #2775: the reference moved to small print under the message.
  'signup.error_reference': 'Something went wrong on our side. Try again, and if it keeps happening, contact support with reference %{code}.',
  // Save and continue no longer tries them again: Retry does, and geography.not_saved_retry_* says so (#2795).
  'geography.save_retry': 'They are still in the list below: Save and continue tries them again.',
  // A count only; geography.not_saved_retry_* now names each area and the server's reason (#2795).
  'geography.create_failures': '%{count} boundaries failed to create.',
  // #2802: the rule now says the code must start with a letter or digit (signup.account_code_rule).
  'signup_fields.account_code': 'The account code must be 2 to 32 characters, using A–Z, 0–9 and hyphens.',
  // A department in use can't be removed any more (#2797), so the confirmation says so under a new key.
  'departments.remove_department_effect': 'Complaints and employees won’t be able to use %{name} after this.',
};

/** The keys built at runtime, from the lists they come from. */
function dynamicKeys(): Map<string, string> {
  const keys = new Map<string, string>();
  for (const step of ONBOARDING_STEPS) {
    keys.set(`steps.${step.id}`, step.label);
    keys.set(`groups.${step.group.toLowerCase()}`, step.group);
  }
  for (const theme of BRAND_THEMES) keys.set(`branding.themes.${theme.id}`, theme.label);
  for (const [step, english] of Object.entries(STEP_REQUIREMENT)) keys.set(`requirements.${step.toLowerCase()}`, english);
  for (const [code, english] of Object.entries(WORKSPACE_ERRORS)) keys.set(`errors.${code}`, english);
  for (const [code, english] of Object.entries(INVITE_ERRORS)) keys.set(`invite_errors.${code}`, english);
  // The signup progress screen (pages/SignupPage) names each provisioning step.
  for (const [step, english] of Object.entries(PROVISIONING_STEP_LABELS)) keys.set(`provisioning_step.${step.toLowerCase()}`, english);
  // ...and puts its errors in words (#2353).
  for (const [code, english] of Object.entries(SIGNUP_ERRORS)) keys.set(`signup_errors.${code}`, english);
  for (const [field, english] of Object.entries(SIGNUP_FIELD_ERRORS)) keys.set(signupFieldKey(field), english);
  for (const [code, english] of Object.entries(PROVISIONING_ERRORS)) keys.set(`provisioning_errors.${code}`, english);
  // Geography shows the official boundary set's labels from @/utils/officialBoundaries, by their key.
  for (const [level, english] of Object.entries(CONFIDENCE_LABEL)) {
    keys.set(`geography.confidence.${level}`, english);
    keys.set(`geography.confidence_short.${level}`, english.replace(/ confidence$/, ''));
  }
  for (const [level, english] of Object.entries(CONFIDENCE_HINT)) keys.set(`geography.confidence_hint.${level}`, english);
  for (const [status, english] of Object.entries(STATUS_LABEL)) keys.set(`geography.level_status.${status}`, english);
  keys.set('geography.turbopass_unavailable', TURBOPASS_UNAVAILABLE_MESSAGE);
  // ...and the Google Maps key check's refusal, from @/utils/googleMaps.
  keys.set('geography.google.rejected', GOOGLE_KEY_REJECTED_MESSAGE);
  for (const [key, english] of Object.entries(RETIRED)) keys.set(key, english);
  return keys;
}

/** Onboarding's own keys, and the shared app.* labels it uses (which a file may already carry). */
function expected(): { own: Map<string, string>; shared: Map<string, string> } {
  const own = new Map<string, string>();
  const shared = new Map<string, string>();
  for (const [key, english] of new Map([...staticCalls(), ...dynamicKeys()])) {
    if (key.startsWith('app.')) shared.set(key, english);
    else own.set(`app.onboarding.${key}`, english);
  }
  return { own, shared };
}

const isOwn = (m: Message) => m.locale === 'en_IN' && m.code.startsWith('app.onboarding.');
const read = (file: string) => JSON.parse(readFileSync(file, 'utf8')) as Message[];
const entries = (own: Map<string, string>): Message[] =>
  [...own].sort(([a], [b]) => a.localeCompare(b)).map(([code, message]) => ({ code, message, module: 'configurator-ui', locale: 'en_IN' }));

// Each file keeps its own layout: the bundle pretty-printed, the pack one message per line.
const FORMAT: Record<string, (list: Message[]) => string> = {
  [ANSIBLE]: (list) => `${JSON.stringify(list, null, 2)}\n`,
  [PACK]: (list) =>
    `[\n${list.map((m) => `{${Object.entries(m).map(([k, v]) => `${JSON.stringify(k)}: ${JSON.stringify(v)}`).join(', ')}}`).join(',\n')}\n]\n`,
};

describe('onboarding labels', () => {
  const { own, shared } = expected();

  it.each([ANSIBLE, PACK].map((file) => [path.relative(REPO, file), file]))('%s carries every onboarding string in en_IN', (_name, file) => {
    const english = (list: Message[]) => new Set(list.filter((m) => m.locale === 'en_IN').map((m) => m.code));
    if (process.env.UPDATE_LABELS) {
      const kept = read(file).filter((m) => !isOwn(m));
      const has = english(kept);
      const missingShared = new Map([...shared].filter(([code]) => !has.has(code)));
      writeFileSync(file, FORMAT[file]([...kept, ...entries(missingShared), ...entries(own)]));
    }
    const list = read(file);
    expect(Object.fromEntries(list.filter(isOwn).map((m) => [m.code, m.message]))).toEqual(Object.fromEntries(own));
    const codes = english(list);
    expect([...shared.keys()].filter((code) => !codes.has(code))).toEqual([]);
  });

  // Onboarding offers English, French, Hindi and Portuguese, so each translated copy carries every key in its
  // locale: the workspace pack all of en_IN's configurator-ui, the ansible bundle (the signup screen, before
  // there is a workspace) every onboarding string. Placeholders and plural forms stay as in English.
  const TRANSLATED = ['fr_FR', 'hi_IN', 'pt_BR'];
  const tokens = (text: string) => [...text.matchAll(/%\{[^}]*\}|\|\|\|\||<\/?[a-z][^>]*>/gi)].map(([token]) => token).sort();
  it.each(TRANSLATED)('%s carries every onboarding string, with the English placeholders', (locale) => {
    const inLocale = (file: string, wanted: string) =>
      new Map(read(file).filter((m) => m.locale === wanted).map((m) => [m.code, m.message]));
    // The workspace pack keeps one file per locale; the bundle holds every locale in one.
    const packFile = path.join(path.dirname(PACK), '..', locale, path.basename(PACK));
    const wanted: [string, string, string[]][] = [
      [PACK, packFile, [...inLocale(PACK, 'en_IN').keys()]],
      [ANSIBLE, ANSIBLE, [...own.keys(), ...shared.keys()]],
    ];
    const problems = wanted.flatMap(([englishFile, file, codes]) => {
      const english = inLocale(englishFile, 'en_IN');
      const messages = inLocale(file, locale);
      return codes.flatMap((code) => {
        const message = messages.get(code);
        const where = `${path.relative(REPO, file)} ${code}`;
        if (!message?.trim()) return [`${where}: missing`];
        return tokens(message).join() === tokens(english.get(code) ?? '').join() ? [] : [`${where}: placeholders differ`];
      });
    });
    expect(problems).toEqual([]);
  });

  it('found the strings', () => {
    expect(own.size).toBeGreaterThan(100);
    expect(own.get('app.onboarding.step.save_continue')).toBe('Save and continue');
  });
});
