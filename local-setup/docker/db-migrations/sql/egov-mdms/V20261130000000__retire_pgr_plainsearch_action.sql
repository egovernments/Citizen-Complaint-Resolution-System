-- Retire the access-control rows for the removed /pgr-services/v2/request/_plainsearch.
--
-- pgr-services no longer serves _plainsearch. full-dump.sql no longer seeds its
-- ACCESSCONTROL-ACTIONS-TEST action (id 4558 on pg) or the six ACCESSCONTROL-ROLEACTIONS
-- rows granting it, but a box seeded earlier still holds them, so egov-accesscontrol
-- keeps authorizing a route that now returns 404.
--
-- The rows are DELETED, not set isactive = false: egov-accesscontrol reads them via
-- the mdms-v2 v1 search, which does not filter on isactive, so a deactivated grant
-- would still be honoured.
--
-- Matched by url, not by id, on every tenant: a root may have been seeded under a
-- different action id. Role-actions are removed first, for each tenant's own action
-- id, so no grant is left pointing at a missing action. A box without the rows, and
-- a re-run, are no-ops.

BEGIN;

WITH retired AS (
       SELECT tenantid, data ->> 'id' AS action_id
         FROM eg_mdms_data
        WHERE schemacode = 'ACCESSCONTROL-ACTIONS-TEST.actions-test'
          AND data ->> 'url' = '/pgr-services/v2/request/_plainsearch')
DELETE FROM eg_mdms_data ra
 USING retired r
 WHERE ra.schemacode = 'ACCESSCONTROL-ROLEACTIONS.roleactions'
   AND ra.tenantid = r.tenantid
   AND ra.data ->> 'actionid' = r.action_id;

DELETE FROM eg_mdms_data
 WHERE schemacode = 'ACCESSCONTROL-ACTIONS-TEST.actions-test'
   AND data ->> 'url' = '/pgr-services/v2/request/_plainsearch';

COMMIT;
