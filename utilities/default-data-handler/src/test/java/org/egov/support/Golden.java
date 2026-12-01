package org.egov.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Approval-style JSON pins. A golden file under {@code src/test/resources/golden/} holds the exact
 * JSON the unmodified service produced; the test compares JSON trees (key order is ignored,
 * nulls, types and values are not).
 *
 * <p>Golden files are (re)written only when the build is run with {@code -Dddh.golden.write=true},
 * which is done once on unchanged code and then reviewed by hand. A normal run only reads them.</p>
 */
public final class Golden {

    private static final ObjectMapper JSON = new ObjectMapper();

    private Golden() { }

    public static void assertMatches(String name, JsonNode actual) {
        try {
            if (Boolean.getBoolean("ddh.golden.write")) {
                Path file = Path.of("src/test/resources/golden", name + ".json");
                Files.createDirectories(file.getParent());
                Files.writeString(file, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(actual) + "\n");
                return;
            }
            try (InputStream in = Golden.class.getResourceAsStream("/golden/" + name + ".json")) {
                assertNotNull(in, "missing golden file golden/" + name + ".json");
                JsonNode expected = JSON.readTree(in);
                assertEquals(expected, actual, "JSON differs from golden/" + name + ".json");
            }
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }
}
