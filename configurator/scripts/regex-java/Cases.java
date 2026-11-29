import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/**
 * Records Java's verdict for the configurator's regex check (src/admin/widgets/regexCompiles.java-cases.json). Reads one
 * pattern per line and prints "1<TAB>pattern" when Pattern.compile accepts it, "0<TAB>pattern" when it refuses. Run with
 * Java 17 from configurator/:
 *
 *   docker run --rm -v "$PWD":/w -w /w eclipse-temurin:17-jdk java scripts/regex-java/Cases.java patterns.txt
 */
public class Cases {
    public static void main(String[] args) throws Exception {
        for (String line : Files.readAllLines(Path.of(args[0]))) {
            boolean ok;
            try { Pattern.compile(line); ok = true; } catch (PatternSyntaxException e) { ok = false; }
            System.out.println((ok ? "1" : "0") + "\t" + line);
        }
    }
}
