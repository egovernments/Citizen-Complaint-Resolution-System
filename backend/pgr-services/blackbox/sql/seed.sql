-- Two complaints as egov-persister would have written them from save-pgr-request, plus the
-- workflow rows egov-workflow-v2 owns, so search/count/plainsearch and the dashboard grains
-- have data. Citizen 11111111-... filed both.
INSERT INTO eg_pgr_service_v2 (id, tenantid, servicecode, servicerequestid, description, accountid,
  additionaldetails, applicationstatus, rating, source, createdby, createdtime, lastmodifiedby, lastmodifiedtime, active)
VALUES
 ('bb-svc-1', 'pg.citya', 'StreetLightNotWorking', 'PG-PGR-BB-0001', 'Seeded open complaint',
  '11111111-1111-4111-8111-111111111111', '{"department": "DEPT_1", "serviceName": "Street light not working"}',
  'PENDINGFORASSIGNMENT', NULL, 'web', '11111111-1111-4111-8111-111111111111', 1764560000000,
  '11111111-1111-4111-8111-111111111111', 1764560000000, true),
 ('bb-svc-2', 'pg.citya', 'StreetLightNotWorking', 'PG-PGR-BB-0002', 'Seeded resolved complaint',
  '11111111-1111-4111-8111-111111111111', '{"department": "DEPT_1"}',
  'RESOLVED', 4, 'mobile', '11111111-1111-4111-8111-111111111111', 1764570000000,
  '11111111-1111-4111-8111-111111111111', 1764580000000, true);

INSERT INTO eg_pgr_address_v2 (tenantid, id, parentid, landmark, city, pincode, locality, latitude, longitude,
  createdby, createdtime, additionaldetails)
VALUES
 ('pg.citya', 'bb-addr-1', 'bb-svc-1', 'Market gate', 'City A', '00100', 'LOC1', 12.500000, 77.2500000,
  '11111111-1111-4111-8111-111111111111', 1764560000000, '{"note": "seeded"}'),
 ('pg.citya', 'bb-addr-2', 'bb-svc-2', 'Bus stop', 'City A', '00100', 'LOC1', NULL, NULL,
  '11111111-1111-4111-8111-111111111111', 1764570000000, NULL);

INSERT INTO eg_wf_state_v2 (uuid, tenantid, businessserviceid, state, applicationstatus, sla, isstartstate,
  isterminatestate, createdby, createdtime, lastmodifiedby, lastmodifiedtime, seq)
VALUES
 ('bb-st-open', 'pg', 'bb-bs', 'PENDINGFORASSIGNMENT', 'PENDINGFORASSIGNMENT', NULL, false, false, 'x', 1, 'x', 1, 1),
 ('bb-st-resolved', 'pg', 'bb-bs', 'RESOLVED', 'RESOLVED', NULL, false, true, 'x', 1, 'x', 1, 5);

INSERT INTO eg_wf_processinstance_v2 (id, tenantid, businessservice, businessid, action, status, assigner,
  createdby, createdtime, lastmodifiedby, lastmodifiedtime, modulename)
VALUES
 ('bb-pi-1', 'pg.citya', 'PGR', 'PG-PGR-BB-0001', 'APPLY', 'bb-st-open', '11111111-1111-4111-8111-111111111111',
  '11111111-1111-4111-8111-111111111111', 1764560000000, 'x', 1764560000000, 'rainmaker-pgr'),
 ('bb-pi-2', 'pg.citya', 'PGR', 'PG-PGR-BB-0002', 'RESOLVE', 'bb-st-resolved', '11111111-1111-4111-8111-111111111111',
  '11111111-1111-4111-8111-111111111111', 1764580000000, 'x', 1764580000000, 'rainmaker-pgr');
