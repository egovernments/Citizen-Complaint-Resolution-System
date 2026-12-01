package org.egov.config.repository;

import org.egov.config.repository.querybuilder.ConfigDataQueryBuilder;
import org.egov.config.web.model.ConfigDataCriteria;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SQL and bind parameters for every repository query, in both dialects. The Postgres
 * dialect is what production runs (JSONB containment); the H2 dialect is what the Maven
 * tests run. The black-box suite executes the Postgres SQL against a real database.
 */
class ConfigDataQueryBuilderTest {

    private static final String COLUMNS = "SELECT id, tenantid, uniqueidentifier, schemacode, data, isactive, "
            + "createdby, lastmodifiedby, createdtime, lastmodifiedtime FROM eg_config_data";

    private static String norm(String sql) {
        return sql.replaceAll("\\s+", " ").trim();
    }

    private static ConfigDataCriteria fullCriteria() {
        Map<String, Object> filter = new LinkedHashMap<>();
        filter.put("channel", "SMS");
        filter.put("meta", Map.of("region", "north"));
        return ConfigDataCriteria.builder()
                .tenantId("pg.citya")
                .ids(new LinkedHashSet<>(List.of("id-1", "id-2")))
                .uniqueIdentifiers(Set.of("uid-1"))
                .schemaCode("TemplateBinding")
                .criteria(filter)
                .isActive(true)
                .limit(5)
                .offset(10)
                .build();
    }

    @Test
    void postgresSearchUsesJsonbContainmentAndPaging() {
        List<Object> params = new ArrayList<>();
        String sql = new ConfigDataQueryBuilder("org.postgresql.Driver").buildSearchQuery(fullCriteria(), params);
        assertThat(norm(sql)).isEqualTo(COLUMNS
                + " WHERE tenantid = ? AND id IN (?, ?) AND uniqueidentifier IN (?) AND schemacode = ?"
                + " AND data @> CAST(? AS jsonb) AND isactive = ? ORDER BY lastmodifiedtime DESC LIMIT ? OFFSET ?");
        assertThat(params).containsExactly("pg.citya", "id-1", "id-2", "uid-1", "TemplateBinding",
                "{\"channel\":\"SMS\",\"meta\":{\"region\":\"north\"}}", true, 5, 10);
    }

    @Test
    void postgresCountSharesTheWhereClauseWithoutPaging() {
        List<Object> params = new ArrayList<>();
        String sql = new ConfigDataQueryBuilder("org.postgresql.Driver").buildCountQuery(fullCriteria(), params);
        assertThat(norm(sql)).isEqualTo("SELECT COUNT(*) FROM eg_config_data"
                + " WHERE tenantid = ? AND id IN (?, ?) AND uniqueidentifier IN (?) AND schemacode = ?"
                + " AND data @> CAST(? AS jsonb) AND isactive = ?");
        assertThat(params).hasSize(7).endsWith(true);
    }

    @Test
    void emptyCriteriaHasNoWhereClause() {
        List<Object> params = new ArrayList<>();
        String sql = new ConfigDataQueryBuilder("org.postgresql.Driver")
                .buildSearchQuery(ConfigDataCriteria.builder().limit(10).offset(0).criteria(Map.of()).build(), params);
        assertThat(norm(sql)).isEqualTo(COLUMNS + " ORDER BY lastmodifiedtime DESC LIMIT ? OFFSET ?");
        assertThat(params).containsExactly(10, 0);
    }

    @Test
    void postgresResolveOrdersByTenantChainPosition() {
        List<Object> params = new ArrayList<>();
        Map<String, Object> filter = new LinkedHashMap<>();
        filter.put("channel", "SMS");
        String sql = new ConfigDataQueryBuilder("org.postgresql.Driver")
                .buildResolveQuery("TemplateBinding", filter, List.of("pg.citya", "pg", "*"), params);
        assertThat(norm(sql)).isEqualTo(COLUMNS
                + " WHERE schemacode = ? AND isactive = true AND data @> CAST(? AS jsonb)"
                + " AND tenantid IN (?, ?, ?) ORDER BY CASE tenantid WHEN ? THEN 0 WHEN ? THEN 1 WHEN ? THEN 2"
                + " ELSE 3 END LIMIT 1");
        assertThat(params).containsExactly("TemplateBinding", "{\"channel\":\"SMS\"}",
                "pg.citya", "pg", "*", "pg.citya", "pg", "*");
    }

    @Test
    void resolveWithoutCriteriaSkipsTheJsonFilter() {
        List<Object> params = new ArrayList<>();
        String sql = new ConfigDataQueryBuilder("org.postgresql.Driver")
                .buildResolveQuery("X", null, List.of("pg", "*"), params);
        assertThat(norm(sql)).doesNotContain("jsonb").contains("WHERE schemacode = ? AND isactive = true AND tenantid IN (?, ?)");
        assertThat(params).containsExactly("X", "pg", "*", "pg", "*");
    }

    @Test
    void h2DialectFallsBackToLikePerFilterEntry() {
        List<Object> params = new ArrayList<>();
        Map<String, Object> filter = new LinkedHashMap<>();
        filter.put("channel", "SMS");
        filter.put("enabled", true);
        String sql = new ConfigDataQueryBuilder("org.h2.Driver").buildSearchQuery(
                ConfigDataCriteria.builder().tenantId("pg").criteria(filter).limit(1).offset(0).build(), params);
        assertThat(norm(sql)).isEqualTo(COLUMNS
                + " WHERE tenantid = ? AND data LIKE ? AND data LIKE ? ORDER BY lastmodifiedtime DESC LIMIT ? OFFSET ?");
        assertThat(params).containsExactly("pg", "%channel\"%:%SMS%", "%enabled\"%:%true%", 1, 0);
    }
}
