package org.egov.pgr.onboarding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.util.*;

@Component
public class PlatformBaseline {
    private static final String PACKS = "classpath*:onboarding/l10n/*/*.json";
    private final JsonNode seed;
    /** locale -> module -> messages; tenant-neutral packs from onboarding/l10n/&lt;locale&gt;/&lt;module&gt;.json. */
    private final Map<String, SortedMap<String, JsonNode>> packs = new HashMap<>();
    private final Set<List<String>> packMessages = new HashSet<>();
    public PlatformBaseline(ObjectMapper mapper) throws IOException {
        try (var input = new ClassPathResource("onboarding/platform-baseline-v1.json").getInputStream()) {
            seed = mapper.readTree(input);
        }
        // The seed version is recorded per workspace as seed_version. Bump it with every content change, here only:
        // records are create-if-absent, so BaselineUpgrader brings workspaces on an older version up to this one.
        if (!seed.path("version").asText().matches("[1-9][0-9]{0,8}")) throw new IOException("Unsupported platform seed");
        validatePostalRules(seed);
        for (Resource pack : new PathMatchingResourcePatternResolver().getResources(PACKS)) {
            String[] path = pack.getURL().getPath().split("/");
            String locale = path[path.length - 2], module = path[path.length - 1].replaceFirst("\\.json$", "");
            JsonNode messages;
            try (var input = pack.getInputStream()) { messages = mapper.readTree(input); }
            if (!messages.isArray() || messages.isEmpty()) throw new IOException("Invalid localization pack " + locale + "/" + module);
            for (JsonNode m : messages) {
                if (!locale.equals(m.path("locale").asText()) || !module.equals(m.path("module").asText())
                        || !m.path("code").isTextual() || !m.path("message").isTextual() || m.size() != 4)
                    throw new IOException("Invalid localization message in " + locale + "/" + module);
                packMessages.add(List.of(locale, module, m.path("code").asText(), m.path("message").asText()));
            }
            packs.computeIfAbsent(locale, k -> new TreeMap<>()).put(module, messages);
        }
        if (!packs.containsKey("en_IN")) throw new IOException("Missing en_IN localization packs");
    }
    public String version() { return seed.path("version").asText(); }
    public int versionNumber() { return Integer.parseInt(version()); }
    public JsonNode schemas() { return seed.path("schemas"); }
    public JsonNode records() { return seed.path("records"); }
    public JsonNode workflows() { return seed.path("workflow"); }
    public JsonNode founderRoles() { return seed.path("founderRoles"); }
    public JsonNode countryMobileRule(String country) {
        return seed.path("countryMobileRules").path(country.toUpperCase(java.util.Locale.ROOT)).deepCopy();
    }
    /**
     * The country's postal-code rule ({"regex": ...}), or a missing node when the seed has none: the workspace then
     * keeps the deployment's CORE_POSTAL_CONFIGS pattern (#2787).
     */
    public JsonNode countryPostalRule(String country) {
        return seed.path("countryPostalRules").path(country.toUpperCase(java.util.Locale.ROOT)).deepCopy();
    }
    /**
     * A postal rule becomes the workspace's common-masters.FormValidations postalCode row, which the browsers apply
     * with new RegExp(regex).test(value): a rule that doesn't compile would be skipped, and an unanchored one would
     * accept any text holding a match. Such a seed is refused at startup instead. So is a rule the browsers read
     * differently from Java (see {@link #browserProblem}), and one whose anchors don't cover all of it: in
     * ^[0-9]{4}|[0-9]{4}-[0-9]{2}$ each anchor binds only its own branch, so "1234xyz" and "abc1234-56" pass. Alternatives go
     * in one group, as in ^(?:[0-9]{4}|[0-9]{4}-[0-9]{2})$.
     */
    static void validatePostalRules(JsonNode seed) throws IOException {
        JsonNode rules = seed.path("countryPostalRules");
        if (rules.isMissingNode()) return;
        if (!rules.isObject()) throw new IOException("Platform seed countryPostalRules must be an object");
        for (var entry : (Iterable<Map.Entry<String, JsonNode>>) rules::fields) {
            String country = entry.getKey();
            JsonNode rule = entry.getValue();
            if (!seed.path("countryMobileRules").has(country))
                throw new IOException("Platform seed countryPostalRules." + country + " is not a supported country");
            String regex = rule.path("regex").asText("");
            if (!rule.isObject() || rule.size() != 1 || !rule.path("regex").isTextual() || !regex.startsWith("^") || !regex.endsWith("$"))
                throw new IOException("Platform seed countryPostalRules." + country + " needs one anchored regex, like ^[0-9]{5}$");
            try { java.util.regex.Pattern.compile(regex); }
            catch (java.util.regex.PatternSyntaxException invalid) {
                throw new IOException("Platform seed countryPostalRules." + country + ".regex does not compile: " + regex, invalid);
            }
            String problem = anchorProblem(regex);
            if (problem == null) problem = browserProblem(regex);
            if (problem != null) throw new IOException("Platform seed countryPostalRules." + country + ".regex " + regex + ": " + problem);
        }
    }

    /** Why ^ and $ don't anchor the whole of a rule that already starts with ^ and ends with $, or null. */
    static String anchorProblem(String regex) {
        int slashes = 0;
        for (int i = regex.length() - 2; i >= 0 && regex.charAt(i) == '\\'; i--) slashes++;
        if (slashes % 2 == 1) return "its last $ is escaped, so it matches a literal $ instead of the end";
        int depth = 0;
        for (int i = 0; i < regex.length(); i++) {
            char c = regex.charAt(i);
            if (c == '\\') i++;
            else if (c == '[') i = classEnd(regex, i);
            else if (c == '(') depth++;
            else if (c == ')') depth--;
            else if (c == '|' && depth == 0)
                return "the | at position " + (i + 1) + " is outside any group, so ^ and $ each anchor one branch; write ^(?:a|b)$";
        }
        return null;
    }

    /** Escaped letters both Java and the browsers' RegExp (no flags) read the same way. Not \v: Java reads it as any
     *  vertical whitespace, the browsers as a vertical tab only. */
    private static final String SHARED_ESCAPES = "dDsSwWbBtnrfxuck";

    /**
     * Why the browsers' RegExp, which applies the rule without flags, would refuse it or read it differently from
     * Java, or null. Refused: inline flags such as (?i) and atomic groups (?>…) (an "Invalid group" in the browser),
     * possessive quantifiers such as ++ or {5}+ ("Nothing to repeat"), and escapes the browser reads as the plain
     * letter: \Q…\E, \p{…} (a property only with the u flag), \A, \z, \h, \v and the like. Lookarounds, (?:…) and named
     * groups are read alike.
     */
    static String browserProblem(String regex) {
        boolean quantified = false, afterLookbehind = false;
        Deque<Boolean> lookbehinds = new ArrayDeque<>(); // one entry per open group: is it a lookbehind?
        for (int i = 0; i < regex.length(); i++) {
            char c = regex.charAt(i);
            String at = " at position " + (i + 1);
            boolean closedLookbehind = false;
            if (c == '\\') {
                String problem = escapeProblem(regex, i);
                if (problem != null) return problem;
                i++; quantified = false;
            } else if (c == '[') {
                int end = classEnd(regex, i), first = i + 1;
                if (first < end && regex.charAt(first) == '^') first++;
                if (first < end && regex.charAt(first) == ']')
                    return "the ] right after [" + at + " is a character in Java but ends an empty class in the browsers; write \\]";
                for (int j = first; j < end; j++) {
                    char k = regex.charAt(j);
                    if (k == '\\') { String problem = escapeProblem(regex, j); if (problem != null) return problem; j++; }
                    else if (k == '[' || k == '&' && j + 1 < end && regex.charAt(j + 1) == '&')
                        return "the class" + at + " nests a class or uses &&, which only Java reads that way";
                }
                i = end; quantified = false;
            } else if (c == '(') {
                boolean lookbehind = false;
                if (i + 1 < regex.length() && regex.charAt(i + 1) == '?') {
                    char kind = i + 2 < regex.length() ? regex.charAt(i + 2) : ' ';
                    char next = i + 3 < regex.length() ? regex.charAt(i + 3) : ' ';
                    lookbehind = kind == '<' && (next == '=' || next == '!');
                    boolean shared = kind == ':' || kind == '=' || kind == '!' || lookbehind || kind == '<' && Character.isLetter(next);
                    if (!shared) return "the group (?" + kind + at + " is an inline flag or an atomic group, which the browsers refuse";
                    i++;
                }
                lookbehinds.push(lookbehind); quantified = false;
            } else if (c == ')') {
                closedLookbehind = !lookbehinds.isEmpty() && lookbehinds.pop();
                quantified = false;
            } else if (c == '*' || c == '+' || c == '?' || c == '{') {
                if (afterLookbehind) return "the lookbehind before" + at + " is repeated, which the browsers refuse";
                if (quantified && c == '+') return "the + after the repetition" + at + " makes it possessive, which the browsers refuse";
                if (quantified && c == '?') { quantified = false; continue; } // lazy, read alike
                if (c == '{') { int close = regex.indexOf('}', i); if (close > i) i = close; }
                quantified = true;
            } else quantified = false;
            afterLookbehind = closedLookbehind;
        }
        return null;
    }

    private static String escapeProblem(String regex, int slash) {
        if (slash + 1 >= regex.length()) return null;
        char e = regex.charAt(slash + 1);
        if (Character.isLetter(e) && SHARED_ESCAPES.indexOf(e) < 0)
            return "\\" + e + " at position " + (slash + 1) + " means something else in the browsers, which read it as the letter " + e;
        if (e == 'x' && slash + 2 < regex.length() && regex.charAt(slash + 2) == '{')
            return "\\x{…} at position " + (slash + 1) + " is Java only; write \\xHH or \\uHHHH";
        return null;
    }

    /** Index of the ] closing the class whose [ is at open (a ] right after [ or [^ is a literal), or the end. */
    private static int classEnd(String regex, int open) {
        int i = open + 1;
        if (i < regex.length() && regex.charAt(i) == '^') i++;
        if (i < regex.length() && regex.charAt(i) == ']') i++;
        for (; i < regex.length(); i++) {
            if (regex.charAt(i) == '\\') i++;
            else if (regex.charAt(i) == ']') return i;
        }
        return regex.length();
    }
    /** ISO 3166-1 alpha-2 codes that have a country mobile rule in the seed. */
    public Set<String> supportedCountries() {
        Set<String> countries = new TreeSet<>();
        seed.path("countryMobileRules").fieldNames().forEachRemaining(code -> countries.add(code.toUpperCase(java.util.Locale.ROOT)));
        return Collections.unmodifiableSet(countries);
    }
    public SortedMap<String, JsonNode> localizationPacks(String locale) { return packs.getOrDefault(locale, new TreeMap<>()); }
    /** Locales with at least one committed pack, sorted. */
    public SortedSet<String> localeCodes() { return new TreeSet<>(packs.keySet()); }
    public boolean isPackMessage(JsonNode m) {
        return packMessages.contains(List.of(m.path("locale").asText(), m.path("module").asText(), m.path("code").asText(), m.path("message").asText()));
    }
}
