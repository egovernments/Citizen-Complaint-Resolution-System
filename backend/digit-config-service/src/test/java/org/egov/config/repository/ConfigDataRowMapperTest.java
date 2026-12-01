package org.egov.config.repository;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.egov.config.repository.rowmapper.ConfigDataRowMapper;
import org.egov.config.web.model.ConfigData;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PGobject;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Row mapping for both column representations of {@code data}: a Postgres JSONB value
 * arrives as a {@link PGobject}, an H2 TEXT value as a String.
 */
class ConfigDataRowMapperTest {

    private final ConfigDataRowMapper mapper = new ConfigDataRowMapper(new ObjectMapper());

    private static ResultSet oneRow(Object data) throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject("data")).thenReturn(data);
        when(rs.getString("id")).thenReturn("id-1");
        when(rs.getString("tenantid")).thenReturn("pg.citya");
        when(rs.getString("schemacode")).thenReturn("TemplateBinding");
        when(rs.getString("uniqueidentifier")).thenReturn("EVT.SMS");
        when(rs.getBoolean("isactive")).thenReturn(true);
        when(rs.getString("createdby")).thenReturn("u-1");
        when(rs.getLong("createdtime")).thenReturn(1700000000000L);
        when(rs.getString("lastmodifiedby")).thenReturn("u-2");
        when(rs.getLong("lastmodifiedtime")).thenReturn(1700000000001L);
        return rs;
    }

    @Test
    void mapsAPostgresJsonbValue() throws Exception {
        PGobject jsonb = new PGobject();
        jsonb.setType("jsonb");
        jsonb.setValue("{\"channel\": \"SMS\", \"n\": 9007199254740993, \"list\": [1, null]}");

        List<ConfigData> rows = mapper.extractData(oneRow(jsonb));

        assertThat(rows).hasSize(1);
        ConfigData cd = rows.get(0);
        assertThat(cd.getData().get("channel").asText()).isEqualTo("SMS");
        assertThat(cd.getData().get("n").asLong()).isEqualTo(9007199254740993L);
        assertThat(cd.getData().get("list").get(1).isNull()).isTrue();
        assertThat(cd.getId()).isEqualTo("id-1");
        assertThat(cd.getTenantId()).isEqualTo("pg.citya");
        assertThat(cd.getSchemaCode()).isEqualTo("TemplateBinding");
        assertThat(cd.getUniqueIdentifier()).isEqualTo("EVT.SMS");
        assertThat(cd.getIsActive()).isTrue();
        assertThat(cd.getAuditDetails().getCreatedBy()).isEqualTo("u-1");
        assertThat(cd.getAuditDetails().getCreatedTime()).isEqualTo(1700000000000L);
        assertThat(cd.getAuditDetails().getLastModifiedBy()).isEqualTo("u-2");
        assertThat(cd.getAuditDetails().getLastModifiedTime()).isEqualTo(1700000000001L);
    }

    @Test
    void mapsAStringValueAndANullValue() throws Exception {
        assertThat(mapper.extractData(oneRow("{\"a\":1}")).get(0).getData().get("a").asInt()).isEqualTo(1);
        assertThat(mapper.extractData(oneRow(null)).get(0).getData()).isNull();
    }

    @Test
    void invalidJsonIsAnSqlException() throws Exception {
        Throwable t = catchThrowable(() -> mapper.extractData(oneRow("{not json")));
        assertThat(t).isInstanceOf(SQLException.class).hasMessage("Failed to parse JSON data column");
    }
}
