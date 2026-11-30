# Changelog
All notable changes to this module will be documented in this file.

## Unreleased

### Breaking changes
- Removed `POST /pgr-services/v2/request/_plainsearch`. It had no callers in the CCRS UIs, configurator, digit-mcp or indexer configs, and it returned complaints across tenants without row-level scoping. Use `/request/_search`. The escalation scheduler still uses unscoped search internally and is not affected.
- Removed the seeded `ACCESSCONTROL-ACTIONS-TEST` action 4558 and its role mappings from `local-setup/db/full-dump.sql` and the k8s `db-seed` copy. Existing databases keep these rows; an operator removes them by hand (see the PR for the SQL).
- **Legacy reindex:** egov-indexer `_legacyindex` calls that pass `uri=.../pgr-services/v2/request/_plainsearch` (the usual way to rebuild `inbox-pgr-services`) now get 404. Point them at `/pgr-services/v2/request/_search` instead. Note that `_search`:
  - takes a single `tenantId`, not `tenantIds`;
  - caps each page at `pgr.search.max.limit` (200 by default). Set the `_legacyindex` batch size to no more than that value. The legacy indexer moves its offset forward by the size it asked for, so a larger batch silently skips complaints and reports no error;
  - applies role-based search scoping, so the indexer must call it as a user that can see the whole tenant.
- A missing tenant no longer means "all tenants". Before, a query with no tenant left out the tenant filter and read every tenant's complaints. Now:
  - `PGRQueryBuilder` throws if a search or count query would carry no tenant predicate: an `isPlainSearch` criteria with empty or blank `tenantIds`, or a criteria with no `tenantId` whose scope has no tenant either (including `PgrSearchScope.UNRESTRICTED`).
  - `/request/_search` and `/request/_count` return 400 `INVALID_SEARCH` when neither the request nor the caller's `userInfo` gives a tenant.

## 3.0.0 - 2026-04-16

### Features
- Domain events integration: PGR service now publishes structured domain events on complaint create/update for downstream notification pipelines (Novu, WhatsApp, SMS)
- Enrich domain events with Twilio/WhatsApp template variables: `submittedDate`, `assigneeName`, `assigneeDesignation`
- Replace assignee UUID with workflow role in complaint domain events
- Resolve service display name from MDMS for domain event notifications
- Enrich service request with department name instead of department code

### Improvements
- Refactored domain event enrichment pipeline for cleaner separation of concerns
- Added topics for inbox integration

## 2.9.0 - 2023-08-10

- Central Instance Library Integration

## 2.8.2 - 2023-02-01

- Transition from 2.8.2-beta version to 2.8.2 version

## 2.8.2-beta - 2022-11-03

- Incorporated privacy decryption for notification flow

## 2.8.1 - 2022-08-03

- Added channel based notification

## 2.8.0 - 2022-01-13

- Updated to log4j2 version 2.17.1

## 1.1.8 - 2023-08-10

- Central Instance Library Integration

## 1.1.7 - 2023-02-01

- Transition from 1.1.7-beta version to 1.1.7 version

## 1.1.7-beta - 2022-11-03

- Incorporated privacy decryption for notification flow

## 1.1.6 - 2022-08-03

- Added channel based notification

## 1.1.4 - 2022-01-13

- Updated to log4j2 version 2.17.1

## 1.1.3 - 2021-07-23

- Fixed HRMS multi-tenant department validation

## 1.1.2 - 2021-05-11

- Fixed security issue of untrusted data pass as user input.

## 1.1.1 - 2021-02-26

- Updated domain name in application.properties.
- Fixed security issue for throwable statement.

## 1.1.0 - 2020-01-15

- PGR v2 API integration with PGR UI/UX revamp

## 1.0.0 - 2020-09-01

- Baseline version released
