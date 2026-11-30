import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;
import java.util.regex.*;

/**
 * Writes regexCompiles.java-properties.json: the \p{…} names java.util.regex accepts, by kind, found by compiling each
 * candidate. The configurator's regex check (src/admin/widgets/regexCompiles.ts) refuses a property not in it, as
 * egov-user's Pattern.compile would. Run with Java 17 from configurator/:
 *
 *   docker run --rm -v "$PWD":/w -w /w eclipse-temurin:17-jdk \
 *     java scripts/regex-java/PropGen.java > src/admin/widgets/regexCompiles.java-properties.json
 */
public class PropGen {
    static boolean ok(String p) { try { Pattern.compile(p); return true; } catch (PatternSyntaxException e) { return false; } }
    static String q(String s) { return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""; }
    static String arr(Collection<String> c) { StringBuilder b = new StringBuilder("["); for (String s : c) { if (b.length() > 1) b.append(", "); b.append(q(s)); } return b.append(']').toString(); }
    public static void main(String[] args) throws Exception {
        String[] plainCands = {"Cn","Lu","Ll","Lt","Lm","Lo","Mn","Me","Mc","Nd","Nl","No","Zs","Zl","Zp","Cc","Cf","Co","Cs","Pd","Ps","Pe","Pc","Po","Sm","Sc","Sk","So","Pi","Pf",
            "L","M","N","Z","C","P","S","LC","LD","L1","all","ASCII","Alnum","Alpha","Blank","Cntrl","Digit","Graph","Lower","Print","Punct","Space","Upper","XDigit",
            "javaLowerCase","javaUpperCase","javaAlphabetic","javaIdeographic","javaTitleCase","javaDigit","javaDefined","javaLetter","javaLetterOrDigit",
            "javaJavaIdentifierStart","javaJavaIdentifierPart","javaUnicodeIdentifierStart","javaUnicodeIdentifierPart","javaIdentifierIgnorable","javaSpaceChar",
            "javaWhitespace","javaISOControl","javaMirrored","javaEmoji","javaEmojiPresentation","javaEmojiModifier","javaEmojiModifierBase","javaEmojiComponent","javaExtendedPictographic",
            "lower","LOWER","alpha","l","lu","LU","Any","Assigned","Cased","LL","Xdigit","xdigit","Word","word"};
        Set<String> plain = new TreeSet<>(); for (String c : plainCands) if (ok("\\p{" + c + "}")) plain.add(c);
        String[] binCands = {"ALPHABETIC","ASSIGNED","CONTROL","HEXDIGIT","HEX_DIGIT","IDEOGRAPHIC","JOINCONTROL","JOIN_CONTROL","LETTER","LOWERCASE",
            "NONCHARACTERCODEPOINT","NONCHARACTER_CODE_POINT","TITLECASE","PUNCTUATION","UPPERCASE","WHITESPACE","WHITE_SPACE","WORD","ALNUM","BLANK","GRAPH","PRINT","DIGIT",
            "EMOJI","EMOJI_PRESENTATION","EMOJIPRESENTATION","EMOJI_MODIFIER","EMOJIMODIFIER","EMOJI_MODIFIER_BASE","EMOJIMODIFIERBASE","EMOJI_COMPONENT","EMOJICOMPONENT",
            "EXTENDED_PICTOGRAPHIC","EXTENDEDPICTOGRAPHIC","CASED","MATH","DASH","SPACE","LOWER","UPPER","ALPHA","PUNCT","CNTRL","XDIGIT","ASCII","ANY"};
        // \p{Is…} tries a binary property, then a category, then a script; keep the binary ones that are neither of the others.
        Set<String> scripts = new TreeSet<>();
        for (Character.UnicodeScript s : Character.UnicodeScript.values()) scripts.add(s.name());
        char[] c4 = new char[4];
        for (int a = 0; a < 26; a++) for (int b = 0; b < 26; b++) for (int c = 0; c < 26; c++) for (int d = 0; d < 26; d++) {
            c4[0] = (char) ('A' + a); c4[1] = (char) ('a' + b); c4[2] = (char) ('a' + c); c4[3] = (char) ('a' + d);
            String code = new String(c4);
            try { Character.UnicodeScript.forName(code); scripts.add(code.toUpperCase(Locale.ROOT)); } catch (IllegalArgumentException e) { }
        }
        Set<String> bin = new TreeSet<>();
        for (String c : binCands) if (ok("\\p{Is" + c + "}") && !plain.contains(c) && !scripts.contains(c)) bin.add(c);
        Set<String> blocks = new TreeSet<>();
        for (Field f : Character.UnicodeBlock.class.getFields()) {
            if (!Modifier.isStatic(f.getModifiers()) || f.getType() != Character.UnicodeBlock.class) continue;
            String name = f.getName();
            for (String form : List.of(name, name.replace("_", " "), name.replace("_", ""))) {
                try { Character.UnicodeBlock.forName(form); blocks.add(form.toUpperCase(Locale.ROOT)); } catch (IllegalArgumentException e) { }
            }
        }
        String comment = "The \\p{…} names java.util.regex (Java " + System.getProperty("java.version") + ") accepts, from configurator/scripts/"
                + "regex-java/PropGen.java: categories are matched as written; binary properties (after Is), scripts and their 4-letter "
                + "aliases (after Is, sc= or script=) and blocks (after In, blk= or block=) in upper case.";
        System.out.println("{\n  \"_comment\": " + q(comment) + ",\n  \"categories\": " + arr(plain) + ",\n  \"binary\": " + arr(bin)
                + ",\n  \"scripts\": " + arr(scripts) + ",\n  \"blocks\": " + arr(blocks) + "\n}");
    }
}
