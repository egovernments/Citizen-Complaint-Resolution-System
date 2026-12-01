package org.egov.handler.web.models;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.*;

import java.util.Map;
import java.util.Set;

@Setter
@Getter
@NoArgsConstructor
@AllArgsConstructor
@Data
@Builder
public class Email {

    private Set<String> emailTo;
    private String subject;
    private String body;
    Map<String, String> fileStoreId;
    private String tenantId;
    @JsonProperty("isHTML")
    private boolean isHTML;

    /**
     * Written out so the JSON name does not depend on Lombok: 1.18.34 copied the field's
     * {@code @JsonProperty} onto the generated {@code setHTML}, 1.18.48 does not, and Jackson then
     * also emitted the getter as a second property, {@code "html"}.
     */
    @JsonProperty("isHTML")
    public boolean isHTML() {
        return isHTML;
    }

}
