import type { Validator } from 'ra-core';
import javaProperties from './regexCompiles.java-properties.json';

// Letters Java's java.util.regex accepts after a backslash, outside and inside [ ]. Any other letter is an
// "Illegal/unsupported escape sequence" there, while the browser reads it as the plain letter.
const ESCAPE_LETTERS = new Set('tnrfaecxuNdDhHsSvVwWpPbBAGZzRXk');
const CLASS_ESCAPE_LETTERS = new Set('tnrfaecxuNdDhHsSvVwWpP');
// Escapes that stand for a set of characters, which can't end a range like a-\d.
const SET_ESCAPES = new Set('dDhHsSvVwWpP');
const GROUP_NAME = /^[A-Za-z][A-Za-z0-9]*$/;
const HEX2 = /^[0-9A-Fa-f]{2}/;
const HEX4 = /^[0-9A-Fa-f]{4}/;

/**
 * The English of each reason a pattern is refused, in polyglot form. RegexInput shows it translated, as
 * app.regex.<key> in the configurator-ui packs, inside app.regex.error; regexProblem returns the English.
 */
export const REGEX_MESSAGES = {
  error: 'Regex error: %{problem}',
  no_q: '\\E at position %{position} has no \\Q before it',
  octal: '\\0 at position %{position} needs an octal digit after it, as in \\012',
  group_ref_in_class: "\\%{digit} at position %{position} can't refer to a group inside [ ]",
  bad_escape: "\\%{letter} at position %{position} isn't a valid escape",
  hex_code_point: '\\x{…} at position %{position} needs a hex code point, as in \\x{41}',
  hex2: '\\x at position %{position} needs two hex digits, as in \\x41',
  hex4: '\\u at position %{position} needs four hex digits, as in \\u0041',
  control: '\\c at position %{position} needs a letter after it',
  backref_name: '\\k at position %{position} must name a group defined before it, as in (?<code>…)\\k<code>',
  named_char: '\\N at position %{position} is read as the letter N by the browsers; write the character, or \\u and its code',
  property_missing: '\\%{letter} at position %{position} needs a property, as in \\%{letter}{L}',
  property_unknown: "\\%{letter}%{name} at position %{position} isn't a property Java knows, such as L, Nd, Alpha, IsLatin or InGreek",
  range_end: "the range at position %{position} can't end in %{token}",
  class_open: '"[" at position %{position} is never closed',
  repetition: '"{" at position %{position} doesn\'t start a repetition like {5} or {2,4} (write \\{ for a literal brace)',
  group_name: 'the group name at position %{position} must be letters and digits, starting with a letter',
  group_name_used: 'the group name %{name} at position %{position} is already used; each group needs its own name',
} as const;

/** Why a pattern is refused: a REGEX_MESSAGES key and its values, or the browser's own message (key "browser"). */
export interface RegexIssue {
  key: Exclude<keyof typeof REGEX_MESSAGES, 'error'> | 'browser';
  args: Record<string, string>;
  /** The reason in English. */
  text: string;
}

const fill = (template: string, args: Record<string, string>) =>
  template.replace(/%\{(\w+)\}/g, (_, name: string) => args[name] ?? '');

function issue(key: Exclude<RegexIssue['key'], 'browser'>, at: number, args: Record<string, string> = {}): RegexIssue {
  const all = { ...args, position: String(at + 1) };
  return { key, args: all, text: fill(REGEX_MESSAGES[key], all) };
}

type Step = { next: number; set: boolean } | { problem: RegexIssue };

// The \p{…} names Java 17 accepts, recorded from Java itself by configurator/scripts/regex-java/PropGen.java.
const CATEGORIES = new Set(javaProperties.categories); // matched as written: Lu, Alpha, javaLowerCase…
const BINARY = new Set(javaProperties.binary); // upper case, after Is: IsAlphabetic, IsWhite_Space…
const SCRIPTS = new Set(javaProperties.scripts); // upper case, names and 4-letter aliases: IsLatin, sc=Latn…
const BLOCKS = new Set(javaProperties.blocks); // upper case: InBasicLatin, InBasic_Latin, blk=Greek…

/** Whether java.util.regex knows \p{name}, resolved the way its Pattern.family() does. */
function javaKnowsProperty(name: string): boolean {
  const eq = name.indexOf('=');
  if (eq >= 0) {
    const key = name.slice(0, eq).toLowerCase();
    const value = name.slice(eq + 1);
    if (key === 'sc' || key === 'script') return SCRIPTS.has(value.toUpperCase());
    if (key === 'blk' || key === 'block') return BLOCKS.has(value.toUpperCase());
    if (key === 'gc' || key === 'general_category') return CATEGORIES.has(value);
    return false;
  }
  if (name.startsWith('In')) return BLOCKS.has(name.slice(2).toUpperCase());
  if (name.startsWith('Is')) {
    const rest = name.slice(2);
    return BINARY.has(rest.toUpperCase()) || CATEGORIES.has(rest) || SCRIPTS.has(rest.toUpperCase());
  }
  return CATEGORIES.has(name);
}

/**
 * Why `pattern` can't be used as a rule, or null when it can.
 *
 * The pattern must compile in the browser, which applies it in the complaint forms, and in Java, which
 * applies the mobile rule in egov-user. Browsers read regexes in a lenient mode that quietly turns many
 * mistakes into literal text: `^[0-9]{5` (no closing brace) compiles there, but then matches only the text
 * "{5", so every postal code is refused. Java refuses the same pattern, so checking Java's rules as well
 * catches these typos (#2787). So does checking a \p{…} name and a group name the way Java does: the browser
 * accepts \p{Ndd} and a reused group name, and egov-user's Pattern.compile would then fail on every user it
 * creates. \N{…} is refused, since the browsers read it as the letter N.
 */
export function regexProblem(pattern: string): string | null {
  return regexIssue(pattern)?.text ?? null;
}

/** regexProblem's reason with its message key, for showing it translated. */
export function regexIssue(pattern: string): RegexIssue | null {
  try {
    new RegExp(pattern);
  } catch (e) {
    // Older engines (Node 20, Chrome before 125) refuse a group name reused in another alternative, which newer
    // ones accept. Name it the same way on both, so the reason doesn't depend on the browser.
    const reused = javaProblem(pattern);
    if (reused?.key === 'group_name_used') return reused;
    const detail = e instanceof Error ? e.message : 'invalid regex';
    return { key: 'browser', args: { detail }, text: detail };
  }
  return javaProblem(pattern);
}

function javaProblem(p: string): RegexIssue | null {
  const names = new Set<string>();

  const escape = (i: number, inClass: boolean): Step => {
    const e = p[i + 1];
    if (e === undefined) return { next: i + 1, set: false };
    if (e === 'Q') {
      const end = p.indexOf('\\E', i + 2);
      return { next: end < 0 ? p.length : end + 2, set: false };
    }
    if (e === 'E') return { problem: issue('no_q', i) };
    if (e >= '0' && e <= '9') {
      if (e === '0') {
        if (!/[0-7]/.test(p[i + 2] ?? '')) return { problem: issue('octal', i) };
        return { next: i + 3, set: false };
      }
      if (inClass) return { problem: issue('group_ref_in_class', i, { digit: e }) };
      return { next: i + 2, set: false };
    }
    if (!/[A-Za-z]/.test(e)) return { next: i + 2, set: false };
    if (!(inClass ? CLASS_ESCAPE_LETTERS : ESCAPE_LETTERS).has(e)) {
      return { problem: issue('bad_escape', i, { letter: e }) };
    }
    const rest = p.slice(i + 2);
    switch (e) {
      case 'x': {
        if (rest.startsWith('{')) {
          const m = /^\{([0-9A-Fa-f]+)\}/.exec(rest);
          if (!m || parseInt(m[1], 16) > 0x10ffff) {
            return { problem: issue('hex_code_point', i) };
          }
          return { next: i + 2 + m[0].length, set: false };
        }
        if (!HEX2.test(rest)) return { problem: issue('hex2', i) };
        return { next: i + 4, set: false };
      }
      case 'u':
        if (!HEX4.test(rest)) return { problem: issue('hex4', i) };
        return { next: i + 6, set: false };
      case 'c':
        if (rest === '') return { problem: issue('control', i) };
        return { next: i + 3, set: false };
      case 'k': {
        const m = /^<([^>]*)>/.exec(rest);
        if (!m || !names.has(m[1])) {
          return { problem: issue('backref_name', i) };
        }
        return { next: i + 2 + m[0].length, set: false };
      }
      case 'N':
        // Java reads \N{name} as the named character; the browsers read \N as the letter N.
        return { problem: issue('named_char', i) };
      case 'p':
      case 'P': {
        const m = /^(\{([^}]+)\}|[A-Za-z])/.exec(rest);
        if (!m) return { problem: issue('property_missing', i, { letter: e }) };
        if (!javaKnowsProperty(m[2] ?? m[1])) {
          return { problem: issue('property_unknown', i, { letter: e, name: m[1] }) };
        }
        return { next: i + 2 + m[0].length, set: true };
      }
      case 'b':
        return { next: rest.startsWith('{g}') ? i + 5 : i + 2, set: false };
      default:
        return { next: i + 2, set: SET_ESCAPES.has(e) };
    }
  };

  // The character class whose "[" is at `open`, read the way Java reads it: a "]" right after "[" or "[^"
  // is a literal, and a "[" inside opens a nested class. Returns the index after its closing "]".
  const charClass = (open: number): { next: number } | { problem: RegexIssue } => {
    let i = open + 1;
    if (p[i] === '^') i++;
    let lastStart = -1; // where the last single character began, while it can still start a range
    let rangeStart = -1; // where an open range like "a-" began
    if (p[i] === ']') {
      lastStart = i;
      i++;
    }
    while (i < p.length) {
      const c = p[i];
      if (c === ']') return { next: i + 1 };
      const start = i;
      let set: boolean;
      if (c === '[') {
        const inner = charClass(i);
        if ('problem' in inner) return inner;
        i = inner.next;
        set = true;
      } else if (c === '&' && p[i + 1] === '&') {
        i += 2;
        lastStart = -1;
        rangeStart = -1;
        continue;
      } else if (c === '\\') {
        const step = escape(i, true);
        if ('problem' in step) return step;
        if (rangeStart >= 0 && step.set) {
          return { problem: issue('range_end', rangeStart, { token: p.slice(i, step.next) }) };
        }
        i = step.next;
        set = step.set;
      } else if (c === '-' && lastStart >= 0 && rangeStart < 0 && p[i + 1] !== ']') {
        rangeStart = lastStart;
        i++;
        continue;
      } else {
        i++;
        set = false;
      }
      // A finished range like a-z can't start another one.
      lastStart = !set && rangeStart < 0 ? start : -1;
      rangeStart = -1;
    }
    return { problem: issue('class_open', open) };
  };

  let i = 0;
  while (i < p.length) {
    const c = p[i];
    if (c === '\\') {
      const step = escape(i, false);
      if ('problem' in step) return step.problem;
      i = step.next;
    } else if (c === '[') {
      const cls = charClass(i);
      if ('problem' in cls) return cls.problem;
      i = cls.next;
    } else if (c === '{') {
      const m = /^\{\d+(,\d*)?\}/.exec(p.slice(i));
      if (!m) return issue('repetition', i);
      i += m[0].length;
    } else if (p.startsWith('(?<', i) && p[i + 3] !== '=' && p[i + 3] !== '!') {
      const m = /^\(\?<([^>]*)>/.exec(p.slice(i));
      if (!m || !GROUP_NAME.test(m[1])) {
        return issue('group_name', i);
      }
      if (names.has(m[1])) return issue('group_name_used', i, { name: m[1] });
      names.add(m[1]);
      i += m[0].length;
    } else {
      i++;
    }
  }
  return null;
}

/** Refuses a pattern that can't be used as a rule; see regexProblem. */
export const regexCompiles: Validator = (value) => {
  if (typeof value !== 'string' || value === '') return undefined;
  const problem = regexProblem(value);
  return problem ? `Regex error: ${problem}` : undefined;
};
