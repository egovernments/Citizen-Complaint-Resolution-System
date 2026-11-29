package org.egov.pgr.onboarding;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;
import static org.junit.Assert.*;

/** #2787: the postal-code rule each signup country gets, written as the workspace's FormValidations postalCode row. */
public class PlatformBaselinePostalRulesTest {
    private final ObjectMapper mapper = new ObjectMapper();

    /** The values asked for on #2787 (MZ verbatim, pending confirmation), and KE's existing 5 digits. */
    @Test public void everySignupCountryHasItsPostalRule() throws Exception {
        var seed = new PlatformBaseline(mapper);
        Map<String, String> expected = Map.of("IN", "^[1-9][0-9]{5}$", "KE", "^[0-9]{5}$", "ET", "^[0-9]{4}$",
                "MZ", "^(?:[1-9][0-9]{3}|[0-9]{4}-[0-9]{2}|[1-3][0-9]{4}-[0-9]{3})$");
        assertEquals(expected.keySet(), seed.supportedCountries());
        for (var country : expected.entrySet())
            assertEquals(country.getKey(), country.getValue(), seed.countryPostalRule(country.getKey()).path("regex").asText());
        assertTrue(seed.countryPostalRule("ZZ").isMissingNode());
    }

    /** What each rule accepts and refuses, tested as the browsers do (RegExp.test, i.e. find; the rules anchor themselves). */
    @Test public void eachRuleAcceptsItsCountrysCodesOnly() throws Exception {
        var seed = new PlatformBaseline(mapper);
        Map<String, List<String>> accepted = Map.of(
                "KE", List.of("00100", "20200", "40100"),
                "IN", List.of("110001", "560034"),
                "ET", List.of("1000", "3060"),
                "MZ", List.of("1100", "1102", "1234-56", "12345-678"));
        Map<String, List<String>> refused = Map.of(
                "KE", List.of("0010", "001000", "A0100", " 00100"),
                "IN", List.of("011001", "56003", "5600345"),
                "ET", List.of("100", "10000", "1000-1"),
                // 123456: the issue's description lists plain 6 digits, its regex does not; the regex is what ships.
                "MZ", List.of("0110", "123", "12345", "123456", "42345-678", "1234-567"));
        for (String country : accepted.keySet()) {
            Pattern rule = Pattern.compile(seed.countryPostalRule(country).path("regex").asText());
            for (String code : accepted.get(country)) assertTrue(country + " accepts " + code, rule.matcher(code).find());
            for (String code : refused.get(country)) assertFalse(country + " refuses " + code, rule.matcher(code).find());
        }
    }

    @Test public void aBrokenRuleIsRefusedAtStartup() throws Exception {
        Map<String, String> broken = Map.of(
                "unanchored", "{\"KE\": {\"regex\": \"[0-9]{5}\"}}",
                "does not compile", "{\"KE\": {\"regex\": \"^[0-9{5}$\"}}",
                "not a signup country", "{\"ZZ\": {\"regex\": \"^[0-9]{5}$\"}}",
                "extra field", "{\"KE\": {\"regex\": \"^[0-9]{5}$\", \"default\": true}}",
                "not text", "{\"KE\": {\"regex\": 5}}",
                "not an object", "[]");
        for (var rules : broken.entrySet()) {
            var seed = mapper.readTree("{\"countryMobileRules\": {\"KE\": {}}, \"countryPostalRules\": " + rules.getValue() + "}");
            assertThrows(rules.getKey(), IOException.class, () -> PlatformBaseline.validatePostalRules(seed));
        }
        PlatformBaseline.validatePostalRules(mapper.readTree("{\"countryMobileRules\": {\"KE\": {}}}"));
        PlatformBaseline.validatePostalRules(mapper.readTree("{\"countryMobileRules\": {\"KE\": {}}, \"countryPostalRules\": {\"KE\": {\"regex\": \"^[0-9]{5}$\"}}}"));
    }

    private void refused(String why, String regex) throws Exception {
        var seed = mapper.createObjectNode();
        seed.putObject("countryMobileRules").putObject("KE");
        seed.putObject("countryPostalRules").putObject("KE").put("regex", regex);
        assertThrows(why + ": " + regex, IOException.class, () -> PlatformBaseline.validatePostalRules(seed));
    }
    private void accepted(String regex) throws Exception {
        var seed = mapper.createObjectNode();
        seed.putObject("countryMobileRules").putObject("KE");
        seed.putObject("countryPostalRules").putObject("KE").put("regex", regex);
        PlatformBaseline.validatePostalRules(seed);
    }

    /**
     * #2787 review: ^ and $ were checked as text. In ^123|456$ each anchors one branch, so in ^[0-9]{4}|[0-9]{4}-[0-9]{2}$
     * the browser's RegExp.test accepts "1234xyz" (first branch) and "abc1234-56" (second).
     */
    @Test public void anchorsMustCoverTheWholeRule() throws Exception {
        for (String junk : List.of("1234xyz", "abc1234-56"))
            assertTrue(junk, Pattern.compile("^[0-9]{4}|[0-9]{4}-[0-9]{2}$").matcher(junk).find());
        refused("top-level alternation", "^123|456$");
        refused("top-level alternation", "^[0-9]{4}|[0-9]{4}-[0-9]{2}$");
        refused("top-level alternation after a group", "^(?:[0-9]{4})|([0-9]{5})$");
        refused("escaped end anchor", "^[0-9]{5}\\$");
        accepted("^(?:[1-9][0-9]{3}|[0-9]{4}-[0-9]{2}|[1-3][0-9]{4}-[0-9]{3})$");
        accepted("^[0-9]{5}(?:-[0-9]{4}|-[0-9]{2})?$");
        accepted("^[|0-9]{5}$"); // a | inside a class is a character
        accepted("^[0-9]{4}\\|$"); // an escaped | is a character
        accepted("^[0-9]{5}\\\\$"); // an escaped backslash, then the anchor
    }

    /**
     * #2787 review: a rule Java compiles but the browsers' RegExp refuses is skipped by the forms (any value passes), and
     * one the browsers read differently checks something else. Startup refuses both.
     */
    @Test public void aRuleTheBrowsersReadDifferentlyIsRefused() throws Exception {
        refused("inline flag", "^(?i)[a-z0-9 ]{5,8}$");
        refused("scoped inline flag", "^(?i:[a-z]{2})[0-9]{3}$");
        refused("atomic group", "^(?>[0-9]{5})$");
        refused("possessive", "^[0-9]++$");
        refused("possessive", "^[0-9]{5}+$");
        refused("possessive", "^[0-9]*+$");
        refused("possessive", "^[0-9]?+[0-9]{4}$");
        refused("quotation", "^\\Q12345\\E$");
        refused("Java property", "^\\p{IsDigit}{5}$");
        refused("Java block", "^\\p{InBasicLatin}{5}$");
        refused("property without the u flag", "^\\p{N}{5}$");
        refused("property in a class", "^[\\p{L}0-9]{5}$");
        refused("Java-only anchor", "^\\A[0-9]{5}\\z$");
        refused("Java-only class", "^\\h?[0-9]{5}$");
        refused("vertical whitespace", "^[0-9]{5}\\v?$");
        refused("Java-only hex", "^\\x{31}[0-9]{4}$");
        refused("nested class", "^[0-9[a-z]]{5}$");
        refused("class intersection", "^[0-9&&[^0]]{5}$");
        refused("nested class at the start", "^[[0-9]]{5}$");
        refused("] first in a class", "^[]0-9]{5}$");
        refused("repeated lookbehind", "^(?<=x)?[0-9]{5}$");
        for (String fine : List.of("^[0-9]{5}$", "^\\d{5}$", "^[0-9]{3} ?[0-9]{2}$", "^[0-9]+?$", "^[0-9]{3,5}?$",
                "^(?:[0-9]{5})$", "^(?=[1-9])[0-9]{6}$", "^(?![0]{5})[0-9]{5}$", "^[0-9]{5}(?<![0]{5})$", "^[0-9]{5}(?<=[1-9])$", "^(?<code>[0-9]{5})\\k<code>?$",
                "^[A-Z]{1,2}[0-9R][0-9A-Z]? ?[0-9][A-Z]{2}$", "^\\+?[0-9]{5}$", "^[\\-0-9]{5}$", "^\\x31[0-9]{4}$", "^\\u0031[0-9]{4}$",
                "^[+*]+[0-9]{5}$", "^[^0][0-9]{4}$", "^[0-9\\]]{5}$")) {
            Pattern.compile(fine);
            accepted(fine);
        }
    }
}
