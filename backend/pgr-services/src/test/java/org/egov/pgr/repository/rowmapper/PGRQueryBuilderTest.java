package org.egov.pgr.repository.rowmapper;

import org.egov.common.contract.request.RequestInfo;
import org.egov.common.contract.request.Role;
import org.egov.common.contract.request.User;
import org.egov.pgr.config.PGRConfiguration;
import org.egov.pgr.policy.PgrSearchScope;
import org.egov.pgr.policy.PolicyDrivenScopeResolver;
import org.egov.pgr.util.Principals;
import org.egov.pgr.web.models.RequestSearchCriteria;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * Verifies the RBAC scope predicates added for the access-control policy reference rule
 * (citizen-self / employee-department / tenant search scoping) — that a null scope is fail-closed
 * (throws, rather than silently unrestricting), and that {@link PgrSearchScope#UNRESTRICTED} is
 * the only way to opt out, leaving the query byte-for-byte unaffected for escalation/legacy callers.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PGRQueryBuilderTest {

    @Mock
    private PGRConfiguration config;

    private PGRQueryBuilder queryBuilder;

    @BeforeEach
    void setup() {
        when(config.getStateLevelTenantIdLength()).thenReturn(1);
        queryBuilder = new PGRQueryBuilder(config);
    }

    @Test
    void nullScopeThrowsRatherThanSilentlyUnrestricting() {
        RequestSearchCriteria criteria = RequestSearchCriteria.builder().tenantId("pg.city").build();
        List<Object> preparedStmtList = new ArrayList<>();

        assertThrows(IllegalStateException.class,
                () -> queryBuilder.getPGRSearchQuery(criteria, preparedStmtList, null, null));
    }

    @Test
    void plainSearchWithoutTenantIdsThrowsRatherThanReadingEveryTenant() {
        RequestSearchCriteria criteria = RequestSearchCriteria.builder()
                .tenantId("pg.city").isPlainSearch(true).build();
        List<Object> preparedStmtList = new ArrayList<>();

        assertThrows(IllegalStateException.class,
                () -> queryBuilder.getPGRSearchQuery(criteria, preparedStmtList, null, PgrSearchScope.UNRESTRICTED));
    }

    @Test
    void plainSearchWithABlankTenantIdThrows() {
        RequestSearchCriteria criteria = RequestSearchCriteria.builder()
                .tenantIds(java.util.Set.of("pg.city", " ")).isPlainSearch(true).build();

        assertThrows(IllegalStateException.class,
                () -> queryBuilder.getPGRSearchQuery(criteria, new ArrayList<>(), null, PgrSearchScope.UNRESTRICTED));
    }

    @Test
    void unrestrictedSearchWithoutATenantThrowsRatherThanReadingEveryTenant() {
        RequestSearchCriteria criteria = RequestSearchCriteria.builder()
                .ids(java.util.Set.of("some-id")).build();

        assertThrows(IllegalStateException.class,
                () -> queryBuilder.getPGRSearchQuery(criteria, new ArrayList<>(), null, PgrSearchScope.UNRESTRICTED));
        assertThrows(IllegalStateException.class,
                () -> queryBuilder.getCountQuery(criteria, new ArrayList<>(), null, PgrSearchScope.UNRESTRICTED));
    }

    @Test
    void scopedSearchWithoutCriteriaTenantUsesTheScopeTenant() {
        RequestSearchCriteria criteria = RequestSearchCriteria.builder().build();
        List<Object> preparedStmtList = new ArrayList<>();
        PgrSearchScope scope = new PgrSearchScope("pg.city", false, null, null, null);

        String query = queryBuilder.getPGRSearchQuery(criteria, preparedStmtList, null, scope);

        assertTrue(query.contains("ser.tenantId = ?"), query);
        assertTrue(preparedStmtList.contains("pg.city"));
    }

    @Test
    void scopedSearchWithNoTenantAnywhereThrows() {
        RequestSearchCriteria criteria = RequestSearchCriteria.builder().build();
        PgrSearchScope scope = new PgrSearchScope(null, false, "citizen-uuid", null, null);

        assertThrows(IllegalStateException.class,
                () -> queryBuilder.getPGRSearchQuery(criteria, new ArrayList<>(), null, scope));
    }

    @Test
    void plainSearchFiltersOnItsTenantIds() {
        RequestSearchCriteria criteria = RequestSearchCriteria.builder()
                .tenantIds(java.util.Set.of("pg.city")).isPlainSearch(true).build();
        List<Object> preparedStmtList = new ArrayList<>();

        String query = queryBuilder.getPGRSearchQuery(criteria, preparedStmtList, null, PgrSearchScope.UNRESTRICTED);

        assertTrue(query.contains("ser.tenantId IN ( ? )"), query);
        assertEquals("pg.city", preparedStmtList.get(0));
    }

    @Test
    void unrestrictedSentinelAddsNoExtraPredicate() {
        RequestSearchCriteria criteria = RequestSearchCriteria.builder().tenantId("pg.city").build();
        List<Object> preparedStmtList = new ArrayList<>();

        String query = queryBuilder.getPGRSearchQuery(criteria, preparedStmtList, null, PgrSearchScope.UNRESTRICTED);

        assertFalse(query.contains("accountId"));
        assertFalse(query.contains("department"));
    }

    @Test
    void stateLevelScopeMatchesTheTenantAndItsSubtreeButNotASibling() {
        RequestSearchCriteria criteria = RequestSearchCriteria.builder().tenantId("pg").build();
        List<Object> preparedStmtList = new ArrayList<>();
        PgrSearchScope scope = new PgrSearchScope("pg", true, null, null, null);

        String query = queryBuilder.getPGRSearchQuery(criteria, preparedStmtList, null, scope);

        // `LIKE 'pg%'` alone also matches the unrelated tenant `pgx.city`; the delimiter has to
        // be in the pattern, and the tenant itself matched separately.
        assertTrue(query.contains("(ser.tenantId = ? OR ser.tenantId LIKE ?)"), query);
        assertTrue(preparedStmtList.contains("pg"));
        assertTrue(preparedStmtList.contains("pg.%"));
        assertFalse(preparedStmtList.contains("pg%"));
    }

    @Test
    void aSiblingRootIsNotInsideTheSubtree() {
        // The reachable case at state.level.tenantid.length=1: two ROOTS sharing a character
        // prefix. Root pg must not read root pgx. The scope comes from the real resolver, so the
        // test pins the state production produces (stateLevel=true for a one-segment id).
        PgrSearchScope scope = new PolicyDrivenScopeResolver(config, null, null, new Principals(), null, null)
                .resolve(citizen("pg"), "pg", 1, null);
        assertTrue(scope.tenantStateLevel);

        RequestSearchCriteria criteria = RequestSearchCriteria.builder().tenantId("pg").build();
        List<Object> preparedStmtList = new ArrayList<>();
        String query = queryBuilder.getPGRSearchQuery(criteria, preparedStmtList, null, scope);

        assertTrue(query.contains("(ser.tenantId = ? OR ser.tenantId LIKE ?)"), query);
        // The criteria predicate binds its own "pg", "pg.%" first; the scope predicate's pair is
        // the second one. Pin both, so a regression in either is caught on its own.
        assertEquals(List.of("pg", "pg.%", "pg", "pg.%"), preparedStmtList.subList(0, 4));
        String pattern = (String) preparedStmtList.get(preparedStmtList.lastIndexOf("pg") + 1);
        assertEquals("pg.%", pattern);
        assertTrue(likeMatches(pattern, "pg.city"));
        assertFalse(likeMatches(pattern, "pgx"), "a bare 'pg%' would also match root pgx");
        assertFalse(likeMatches(pattern, "pgx.city"));
    }

    @Test
    void anEmptyTenantIdMatchesNothingAtStateLevelLengthOne() {
        // With state.level.tenantid.length=1, "" has one segment and takes the subtree branch.
        // It used to bind '%' and match every tenant's rows.
        RequestSearchCriteria criteria = RequestSearchCriteria.builder().tenantId("").build();
        List<Object> preparedStmtList = new ArrayList<>();

        queryBuilder.getPGRSearchQuery(criteria, preparedStmtList, null, PgrSearchScope.UNRESTRICTED);

        assertEquals(List.of("", ".%"), preparedStmtList.subList(0, 2));
        assertFalse(preparedStmtList.contains("%"));
        assertFalse(likeMatches(".%", "pg"));
        assertFalse(likeMatches(".%", "pg.city"));
    }

    @Test
    void anEmptyTenantIdMatchesNothingAtLongerStateLevels() {
        // With a two-segment state level, "" takes the exact-match branch instead: = '' matches
        // no tenant either.
        when(config.getStateLevelTenantIdLength()).thenReturn(2);
        RequestSearchCriteria criteria = RequestSearchCriteria.builder().tenantId("").build();
        List<Object> preparedStmtList = new ArrayList<>();

        String query = queryBuilder.getPGRSearchQuery(criteria, preparedStmtList, null, PgrSearchScope.UNRESTRICTED);

        assertTrue(query.contains("ser.tenantid=?"), query);
        assertEquals("", preparedStmtList.get(0));
        assertFalse(preparedStmtList.contains("%"));
    }

    private static RequestInfo citizen(String homeTenantId) {
        User user = new User();
        user.setUuid("citizen-1");
        user.setUserName("citizen-1");
        user.setType("CITIZEN");
        user.setTenantId(homeTenantId);
        user.setRoles(List.of(Role.builder().code("CITIZEN").build()));
        RequestInfo requestInfo = new RequestInfo();
        requestInfo.setUserInfo(user);
        return requestInfo;
    }

    /** PostgreSQL LIKE with the default backslash escape, enough to check a bound pattern. */
    private static boolean likeMatches(String pattern, String value) {
        StringBuilder regex = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '\\' && i + 1 < pattern.length()) regex.append(Pattern.quote(String.valueOf(pattern.charAt(++i))));
            else if (c == '%') regex.append(".*");
            else if (c == '_') regex.append('.');
            else regex.append(Pattern.quote(String.valueOf(c)));
        }
        return value.matches(regex.toString());
    }

    @Test
    void likeMetacharactersInATenantIdAreEscaped() {
        // An unescaped '_' matches any single character, silently widening the subtree.
        RequestSearchCriteria criteria = RequestSearchCriteria.builder().tenantId("pg_a").build();
        List<Object> preparedStmtList = new ArrayList<>();
        PgrSearchScope scope = new PgrSearchScope("pg_a", true, null, null, null);

        queryBuilder.getPGRSearchQuery(criteria, preparedStmtList, null, scope);

        assertTrue(preparedStmtList.contains("pg\\_a.%"), preparedStmtList.toString());
    }

    @Test
    void cityLevelScopeAddsTenantEqualsPredicate() {
        RequestSearchCriteria criteria = RequestSearchCriteria.builder().tenantId("pg.city").build();
        List<Object> preparedStmtList = new ArrayList<>();
        PgrSearchScope scope = new PgrSearchScope("pg.city", false, null, null, null);

        String query = queryBuilder.getPGRSearchQuery(criteria, preparedStmtList, null, scope);

        assertTrue(query.contains("ser.tenantId = ?"));
        assertTrue(preparedStmtList.contains("pg.city"));
    }

    @Test
    void citizenScopeAddsAccountIdPredicate() {
        RequestSearchCriteria criteria = RequestSearchCriteria.builder().tenantId("pg.city").build();
        List<Object> preparedStmtList = new ArrayList<>();
        PgrSearchScope scope = new PgrSearchScope("pg.city", false, "citizen-1", null, null);

        String query = queryBuilder.getPGRSearchQuery(criteria, preparedStmtList, null, scope);

        assertTrue(query.contains("ser.accountId = ?"));
        assertTrue(preparedStmtList.contains("citizen-1"));
    }

    @Test
    void departmentScopeAddsInPredicate() {
        RequestSearchCriteria criteria = RequestSearchCriteria.builder().tenantId("pg.city").build();
        List<Object> preparedStmtList = new ArrayList<>();
        PgrSearchScope scope = new PgrSearchScope("pg.city", false, null, List.of("SANITATION", "ROADS"), null);

        String query = queryBuilder.getPGRSearchQuery(criteria, preparedStmtList, null, scope);

        assertTrue(query.contains("ser.additionaldetails->>'department' IN"));
        assertTrue(preparedStmtList.contains("SANITATION"));
        assertTrue(preparedStmtList.contains("ROADS"));
    }

    @Test
    void countQueryAppliesTheSameScope() {
        RequestSearchCriteria criteria = RequestSearchCriteria.builder().tenantId("pg.city").build();
        List<Object> preparedStmtList = new ArrayList<>();
        PgrSearchScope scope = new PgrSearchScope("pg.city", false, "citizen-1", null, null);

        String query = queryBuilder.getCountQuery(criteria, preparedStmtList, null, scope);

        assertTrue(query.contains("ser.accountId = ?"));
        assertEquals(1, preparedStmtList.stream().filter("citizen-1"::equals).count());
    }

    @Test
    void jurisdictionScopeAddsLocalityInPredicate() {
        RequestSearchCriteria criteria = RequestSearchCriteria.builder().tenantId("pg.city").build();
        List<Object> preparedStmtList = new ArrayList<>();
        PgrSearchScope scope = new PgrSearchScope("pg.city", false, null, List.of("SANITATION"), List.of("WARD_5", "WARD_6"));

        String query = queryBuilder.getPGRSearchQuery(criteria, preparedStmtList, null, scope);

        assertTrue(query.contains("ads.locality IN"));
        assertTrue(preparedStmtList.contains("WARD_5"));
        assertTrue(preparedStmtList.contains("WARD_6"));
    }

    @Test
    void nullJurisdictionCodesAddNoLocalityPredicate() {
        RequestSearchCriteria criteria = RequestSearchCriteria.builder().tenantId("pg.city").build();
        List<Object> preparedStmtList = new ArrayList<>();
        PgrSearchScope scope = new PgrSearchScope("pg.city", false, null, List.of("SANITATION"), null);

        String query = queryBuilder.getPGRSearchQuery(criteria, preparedStmtList, null, scope);

        assertFalse(query.contains("ads.locality IN"));
    }

    // A non-null EMPTY list means "this axis IS restricted and resolved to zero allowed values" —
    // distinct from null ("axis not restricted"). ScopePolicyEngine.resolve always hands back a
    // non-empty sentinel list instead today, but applyScope must independently deny-all here if
    // that contract ever regresses upstream, rather than silently dropping the axis and returning
    // unrestricted rows (#1441 review).
    @Test
    void emptyNonNullDepartmentCodesDenyAllRatherThanDroppingTheAxis() {
        RequestSearchCriteria criteria = RequestSearchCriteria.builder().tenantId("pg.city").build();
        List<Object> preparedStmtList = new ArrayList<>();
        PgrSearchScope scope = new PgrSearchScope("pg.city", false, null, List.of(), null);

        String query = queryBuilder.getPGRSearchQuery(criteria, preparedStmtList, null, scope);

        assertTrue(query.contains("1 = 0"));
        assertFalse(query.contains("ser.additionaldetails->>'department' IN"));
    }

    @Test
    void emptyNonNullJurisdictionCodesDenyAllRatherThanDroppingTheAxis() {
        RequestSearchCriteria criteria = RequestSearchCriteria.builder().tenantId("pg.city").build();
        List<Object> preparedStmtList = new ArrayList<>();
        PgrSearchScope scope = new PgrSearchScope("pg.city", false, null, null, List.of());

        String query = queryBuilder.getPGRSearchQuery(criteria, preparedStmtList, null, scope);

        assertTrue(query.contains("1 = 0"));
        assertFalse(query.contains("ads.locality IN"));
    }

    // Live repro: GRO (WATER, county) assigned a WT_WARD_B complaint to an LME scoped to
    // WT_WARD_A; the LME's search returned nothing. The scope predicate must admit the caller's
    // own-assigned complaints, OR'd only against the department/jurisdiction axes.
    @Test
    void ownAssignedComplaintsAreOrdIntoDepartmentAndJurisdictionScope() {
        RequestSearchCriteria criteria = RequestSearchCriteria.builder().tenantId("pg.city").build();
        List<Object> preparedStmtList = new ArrayList<>();
        PgrSearchScope scope = new PgrSearchScope("pg.city", false, null, List.of("WATER"), List.of("WT_WARD_A"),
                java.util.Set.of("PGR-ASSIGNED"));

        String query = queryBuilder.getPGRSearchQuery(criteria, preparedStmtList, null, scope);
        String flat = query.replaceAll("\\s+", " ");

        // tenant stays ANDed outside the OR; dept AND jurisdiction are grouped, then OR own-assigned
        assertTrue(flat.contains("AND ser.tenantId = ? AND ( ( 1 = 1 AND ser.additionaldetails->>'department' IN ( ? ) AND ads.locality IN ( ? ) ) OR ser.serviceRequestId IN ( ? ) )"),
                flat);
        assertTrue(preparedStmtList.contains("PGR-ASSIGNED"));
        assertTrue(preparedStmtList.contains("WT_WARD_A"));
        assertTrue(preparedStmtList.contains("WATER"));
        // placeholders and bind values stay aligned
        assertEquals(query.chars().filter(c -> c == '?').count(), preparedStmtList.size());
    }

    @Test
    void withoutOwnAssignedTheScopeStillExcludesOutOfJurisdictionComplaints() {
        RequestSearchCriteria criteria = RequestSearchCriteria.builder().tenantId("pg.city").build();
        List<Object> preparedStmtList = new ArrayList<>();
        PgrSearchScope scope = new PgrSearchScope("pg.city", false, null, List.of("WATER"), List.of("WT_WARD_A"));

        String query = queryBuilder.getPGRSearchQuery(criteria, preparedStmtList, null, scope);

        assertTrue(query.contains("ads.locality IN"));
        assertFalse(query.contains(" OR ser.serviceRequestId IN"));
    }

    @Test
    void ownAssignedNeverRelaxesCitizenOrUnrestrictedScopes() {
        RequestSearchCriteria criteria = RequestSearchCriteria.builder().tenantId("pg.city").build();
        List<Object> preparedStmtList = new ArrayList<>();
        // No department/jurisdiction restriction => nothing to OR into; citizen-self stays ANDed.
        PgrSearchScope scope = new PgrSearchScope("pg.city", false, "citizen-1", null, null,
                java.util.Set.of("PGR-ASSIGNED"));

        String query = queryBuilder.getPGRSearchQuery(criteria, preparedStmtList, null, scope);

        assertTrue(query.contains("ser.accountId = ?"));
        assertFalse(query.contains("ser.serviceRequestId IN"));
        assertFalse(preparedStmtList.contains("PGR-ASSIGNED"));
    }

    @Test
    void ownAssignedNeverLoosensADenyAllScope() {
        // #2281 review: deny-all is encoded with a sentinel department, so it looks like a
        // department restriction — the own-assigned OR must still never wrap it.
        RequestSearchCriteria criteria = RequestSearchCriteria.builder().tenantId("pg.city").build();
        List<Object> preparedStmtList = new ArrayList<>();
        PgrSearchScope scope = PgrSearchScope.deniedAll("pg.city", false).withOwnAssigned(java.util.Set.of("PGR-ASSIGNED"));

        String query = queryBuilder.getPGRSearchQuery(criteria, preparedStmtList, null, scope);

        assertTrue(preparedStmtList.contains("__scope_denied__"));
        assertFalse(query.contains("ser.serviceRequestId IN"));
        assertFalse(preparedStmtList.contains("PGR-ASSIGNED"));
    }
}
