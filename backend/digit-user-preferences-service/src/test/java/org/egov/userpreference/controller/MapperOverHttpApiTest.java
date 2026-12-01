package org.egov.userpreference.controller;

import org.egov.userpreference.support.ApiTestBase;
import org.junit.jupiter.api.Test;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Mapper behaviour that only shows up over HTTP.
 *
 * <p>{@code RequestDeserializationTest} and {@code WireContractTest} check the
 * models against mappers they build themselves. These two check that the
 * mapper actually serving requests honours the same annotations and keeps a
 * stored document intact, which a change of JSON library or of its defaults
 * would break without failing those.
 */
class MapperOverHttpApiTest extends ApiTestBase {

    @Test
    void roundsANonIntegralUserInfoIdOverHttpTheWayGoFormattedIt() throws Exception {
        // FlexibleStringDeserializer is bound with a Jackson 2 @JsonDeserialize.
        // A mapper that ignores it would coerce 42.5 to "42.5", which then
        // matches neither the audit author nor the ownership check.
        String body = """
                {
                  "RequestInfo": { "userInfo": { "id": 42.5 } },
                  "preference": {
                    "userId": "42",
                    "preferenceCode": "USER_PROFILE",
                    "payload": { "k": "v" }
                  }
                }
                """;

        upsert(body)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.preferences[0].auditDetails.createdBy").value("42"));
    }

    @Test
    void keepsLargeIntegersAndNestedNullsInAStoredPayload() throws Exception {
        // 12345678901234567890 does not fit a long, and a JSON null inside the
        // payload is data the caller sent. Both must survive the write and the
        // read back from the table, byte for byte where it matters.
        String body = """
                {
                  "RequestInfo": {},
                  "preference": {
                    "userId": "mapper-user",
                    "preferenceCode": "USER_PROFILE",
                    "payload": { "big": 12345678901234567890, "gone": null, "list": [1, null, "x"] }
                  }
                }
                """;

        upsert(body)
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("\"big\":12345678901234567890")))
                .andExpect(content().string(containsString("\"gone\":null")))
                .andExpect(content().string(containsString("\"list\":[1,null,\"x\"]")));

        search("""
                {"RequestInfo": {}, "criteria": {"userId": "mapper-user"}}
                """)
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("\"big\":12345678901234567890")))
                .andExpect(content().string(containsString("\"gone\":null")))
                .andExpect(content().string(containsString("\"list\":[1,null,\"x\"]")));
    }
}
