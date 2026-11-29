package org.egov.pgr.onboarding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import java.util.stream.*;
import static org.junit.Assert.*;

/** Kong authorizes the exact request URI, so every workspace-setup MDMS write needs a founder grant in the seed. */
public class PlatformBaselineGrantsTest {
    // MDMS writes made by the configurator's workspace setup: ENDPOINTS.MDMS_CREATE/MDMS_UPDATE
    // (configurator/src/api/config.ts) + "/" + schema code, as used by mdmsService.create/update/
    // setActive/upsertMapConfig from configurator/src/onboarding/** (brandingApi.ts,
    // complaints/complaintsApi.ts, departments/mastersApi.ts, geography/BoundaryImport.tsx).
    // configurator/src/identity/workspace.ts (workspace settings) writes identity.invitationPolicy;
    // the Public Dashboard screen (mdmsService.upsertDashboardConfig) writes dss.DashboardConfig.
    // Keep in sync when a setup step writes a new master.
    private static final List<String> WORKSPACE_SETUP_MDMS_WRITES = List.of(
            "/mdms-v2/v2/_update/tenant.tenants",
            "/mdms-v2/v2/_create/common-masters.ThemeConfig", "/mdms-v2/v2/_update/common-masters.ThemeConfig",
            "/mdms-v2/v2/_create/RAINMAKER-PGR.ComplaintHierarchyDefinition", "/mdms-v2/v2/_update/RAINMAKER-PGR.ComplaintHierarchyDefinition",
            "/mdms-v2/v2/_create/RAINMAKER-PGR.ComplaintHierarchy", "/mdms-v2/v2/_update/RAINMAKER-PGR.ComplaintHierarchy",
            "/mdms-v2/v2/_create/common-masters.Department", "/mdms-v2/v2/_update/common-masters.Department",
            "/mdms-v2/v2/_create/common-masters.Designation", "/mdms-v2/v2/_update/common-masters.Designation",
            "/mdms-v2/v2/_create/RAINMAKER-PGR.MapConfig", "/mdms-v2/v2/_update/RAINMAKER-PGR.MapConfig",
            "/mdms-v2/v2/_create/CMS-BOUNDARY.HierarchySchema",
            "/mdms-v2/v2/_create/identity.invitationPolicy", "/mdms-v2/v2/_update/identity.invitationPolicy",
            "/mdms-v2/v2/_create/dss.DashboardConfig", "/mdms-v2/v2/_update/dss.DashboardConfig");

    // MDMS writes the management console makes on a new workspace through the generic master screens:
    // Advanced -> Form Validations edits the postal-code rule sign-up writes (#2787).
    private static final List<String> CONSOLE_MDMS_WRITES = List.of(
            "/mdms-v2/v2/_create/common-masters.FormValidations", "/mdms-v2/v2/_update/common-masters.FormValidations");

    @Test public void everyWorkspaceSetupMdmsWriteIsGrantedToAFounderRole() throws Exception {
        var seed = new PlatformBaseline(new ObjectMapper());
        Set<String> founder = new HashSet<>(); seed.founderRoles().forEach(r -> founder.add(r.asText()));
        Map<String, Set<Long>> actions = new HashMap<>(); Map<Long, Set<String>> grants = new HashMap<>(); Set<Long> ids = new HashSet<>();
        for (JsonNode row : seed.records()) {
            JsonNode data = row.path("data");
            if ("ACCESSCONTROL-ACTIONS-TEST.actions-test".equals(row.path("schemaCode").asText())) {
                assertTrue("duplicate action id " + data.path("id"), ids.add(data.path("id").asLong()));
                // egov-accesscontrol loads actions with filter [*]['id','url'] and never reads "enabled".
                actions.computeIfAbsent(data.path("url").asText(), k -> new HashSet<>()).add(data.path("id").asLong());
            }
            if ("ACCESSCONTROL-ROLEACTIONS.roleactions".equals(row.path("schemaCode").asText()))
                grants.computeIfAbsent(data.path("actionid").asLong(), k -> new HashSet<>()).add(data.path("rolecode").asText());
        }
        for (String uri : concat(WORKSPACE_SETUP_MDMS_WRITES, CONSOLE_MDMS_WRITES))
            assertTrue(uri + " has no founder grant", actions.getOrDefault(uri, Set.of()).stream()
                    .anyMatch(id -> grants.getOrDefault(id, Set.of()).stream().anyMatch(founder::contains)));
    }

    private static List<String> concat(List<String> a, List<String> b) { var all = new ArrayList<>(a); all.addAll(b); return all; }

    private static Map<String, Set<String>> rolesByUrl() throws Exception {
        Map<Long, String> urls = new HashMap<>(); Map<String, Set<String>> roles = new HashMap<>();
        var records = new PlatformBaseline(new ObjectMapper()).records();
        for (JsonNode row : records) if ("ACCESSCONTROL-ACTIONS-TEST.actions-test".equals(row.path("schemaCode").asText()))
            urls.put(row.path("data").path("id").asLong(), row.path("data").path("url").asText());
        for (JsonNode row : records) if ("ACCESSCONTROL-ROLEACTIONS.roleactions".equals(row.path("schemaCode").asText())) {
            String url = urls.get(row.path("data").path("actionid").asLong());
            if (url != null) roles.computeIfAbsent(url, k -> new TreeSet<>()).add(row.path("data").path("rolecode").asText());
        }
        return roles;
    }

    /**
     * #2787 review: Form Validations sits next to Mobile Number Validation under Advanced, so whoever may change the
     * mobile rule may change the postal rule: the same roles on each path, mdms-v2 (MDMS_ADMIN) and egov-mdms-service.
     */
    @Test public void formValidationsIsGrantedAsMobileNumberValidationIs() throws Exception {
        Map<String, Set<String>> roles = rolesByUrl();
        for (String verb : List.of("_create", "_update"))
            for (String base : List.of("/mdms-v2/v2/", "/egov-mdms-service/v2/")) {
                Set<String> sibling = roles.getOrDefault(base + verb + "/common-masters.MobileNumberValidation", Set.of());
                assertFalse(base + verb + ": the sibling is granted", sibling.isEmpty());
                Set<String> granted = roles.getOrDefault(base + verb + "/common-masters.FormValidations", Set.of());
                assertTrue(base + verb + ": " + granted + " lacks some of " + sibling, granted.containsAll(sibling));
            }
    }

    /** digit-ui calls the inbox routes when InboxVisibilityConfig.serverSide is true; a role that can search complaints must reach it. */
    @Test public void inboxSearchAndCountAreGrantedToTheSameEmployeeRolesAsExistingTenants() throws Exception {
        Map<Long, String> urls = new HashMap<>(); Map<String, Set<String>> roles = new HashMap<>();
        var records = new PlatformBaseline(new ObjectMapper()).records();
        for (JsonNode row : records) if ("ACCESSCONTROL-ACTIONS-TEST.actions-test".equals(row.path("schemaCode").asText()))
            urls.put(row.path("data").path("id").asLong(), row.path("data").path("url").asText());
        for (JsonNode row : records) if ("ACCESSCONTROL-ROLEACTIONS.roleactions".equals(row.path("schemaCode").asText())) {
            String url = urls.get(row.path("data").path("actionid").asLong());
            if (url != null) roles.computeIfAbsent(url, k -> new TreeSet<>()).add(row.path("data").path("rolecode").asText());
        }
        // Actions 4559 (_search) and 4560 (_count) on existing tenants: employee endpoints, never CITIZEN.
        // The server-side inbox calls both; the count must not 403 where the search succeeds.
        for (String url : List.of("/pgr-services/v2/request/inbox/_search", "/pgr-services/v2/request/inbox/_count"))
            assertEquals(url, new TreeSet<>(List.of("ACCOUNT_ADMIN", "AUTO_ESCALATE", "CSR", "GRO", "PGR_LME", "SUPERUSER")),
                    roles.getOrDefault(url, Set.of()));
        assertEquals("/pgr-services/v2/request/inbox/_count", urls.get(4560L));
    }

    /**
     * The management console runs as the founder. Every API path the configurator's code names
     * must be open at Kong (AUTH_OPTIONAL or RBAC-exempt in local-setup/kong/kong.yml) or granted
     * to a founder role in the seed, otherwise its screen shows AccessDeniedException on a new
     * workspace (found live: /mdms-v2/v2/_count, /pgr-services/v2/request/_search).
     */
    private static final Map<String, String> NOT_FOUNDER_CALLS = Map.of(
            "/mdms-v2/v2/_create", "prefix only; the real path appends the schema code (checked above)",
            "/mdms-v2/v2/_update", "prefix only; the real path appends the schema code (checked above)",
            "/localization/bulk", "no DIGIT service serves it on any tenant (no action row anywhere)");
    private static final Pattern PATH = Pattern.compile("['\"`](/(?:user|mdms-v2|egov-[a-z-]+|boundary-service|localization|filestore|pgr-services|access|inbox)(?:/[A-Za-z0-9_.-]+)+)['\"`]");

    @Test public void everyConfiguratorCallIsOpenAtKongOrGrantedToAFounderRole() throws Exception {
        // In the image build (build/maven/Dockerfile) the module sits at /app, which has no grandparent.
        Path module = Paths.get("").toAbsolutePath();
        Path repo = module.getParent() == null ? null : module.getParent().getParent();
        org.junit.Assume.assumeTrue("configurator sources not present", repo != null && Files.isDirectory(repo.resolve("configurator/src")));
        String kong = Files.readString(repo.resolve("local-setup/kong/kong.yml"));
        Set<String> open = new HashSet<>(); Matcher m = Pattern.compile("\\[\"(/[^\"]+)\"\\]=true").matcher(kong); while (m.find()) open.add(m.group(1));
        Matcher ex = Pattern.compile("p == \"(/[^\"]+)\"").matcher(kong.substring(kong.indexOf("local RBAC_EXEMPT"), kong.indexOf("local RBAC_EXEMPT") + 4000)); while (ex.find()) open.add(ex.group(1));
        Set<String> called = new TreeSet<>();
        for (String dir : List.of("configurator/src", "configurator/packages/data-provider/src"))
            try (Stream<Path> files = Files.walk(repo.resolve(dir))) {
                for (Path f : files.filter(f -> f.toString().matches(".*\\.(ts|tsx)$") && !f.toString().matches(".*(\\.test\\.|__tests__).*")).toList()) {
                    Matcher c = PATH.matcher(Files.readString(f)); while (c.find()) called.add(c.group(1));
                }
            }
        var seed = new PlatformBaseline(new ObjectMapper());
        Set<String> founder = new HashSet<>(); seed.founderRoles().forEach(r -> founder.add(r.asText()));
        Map<Long, String> urls = new HashMap<>(); Set<String> granted = new HashSet<>();
        for (JsonNode row : seed.records()) if ("ACCESSCONTROL-ACTIONS-TEST.actions-test".equals(row.path("schemaCode").asText()))
            urls.put(row.path("data").path("id").asLong(), row.path("data").path("url").asText());
        for (JsonNode row : seed.records()) if ("ACCESSCONTROL-ROLEACTIONS.roleactions".equals(row.path("schemaCode").asText())
                && founder.contains(row.path("data").path("rolecode").asText())) granted.add(urls.get(row.path("data").path("actionid").asLong()));
        assertTrue("the scan found the configurator's calls", called.size() > 30);
        // A matched string can be a base the code appends to (`${WORKSPACES}/_search`): it is
        // covered when every granted/open action under it is what the code calls, i.e. any exists.
        java.util.function.Predicate<String> coveredBase = p -> granted.stream().anyMatch(g -> g != null && g.startsWith(p + "/"))
                || open.stream().anyMatch(o -> o.startsWith(p + "/"));
        List<String> denied = called.stream().filter(p -> !open.contains(p) && !granted.contains(p) && !NOT_FOUNDER_CALLS.containsKey(p)
                && !coveredBase.test(p)).toList();
        assertEquals("configurator calls a founder would be refused at Kong", List.of(), denied);
    }
}
