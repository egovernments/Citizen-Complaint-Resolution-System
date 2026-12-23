import { ENDPOINTS, OAUTH_CONFIG } from './endpoints.js';
import { ApiClientError, isSessionExpired } from './errors.js';
import type {
  RequestInfo, UserInfo, MdmsRecord, ApiError,
} from './types.js';

export interface DigitApiClientConfig {
  url: string;
  stateTenantId?: string;
  endpointOverrides?: Record<string, string>;
}


// Every new employee gets CSR so they can file a complaint on a citizen's
// behalf (#2239), whichever roles the caller picked. CSR goes on each tenant
// the employee's other roles are tagged with (the employee UI tags them per
// jurisdiction and its edit form keeps only those; some callers use the state
// root), or on the employee's own tenant when there are no roles.
export function withCsrRole(employee: Record<string, unknown>, tenantId: string): Record<string, unknown> {
  const user = employee.user as Record<string, unknown> | undefined;
  if (!user) return employee;
  const roles = (user.roles as Array<Record<string, unknown>> | undefined) ?? [];
  const tenants = [...new Set(roles.map((role) => role?.tenantId).filter((t): t is string => typeof t === 'string' && !!t))];
  if (!tenants.length) tenants.push((user.tenantId as string) || tenantId);
  const missing = tenants.filter((t) => !roles.some((role) => role?.code === 'CSR' && role?.tenantId === t));
  if (!missing.length) return employee;
  return { ...employee, user: { ...user, roles: [...roles, ...missing.map((t) => ({ code: 'CSR', name: 'Complainant', tenantId: t }))] } };
}

/**
 * Whether an employee row belongs to `tenantId` or one of its cities. A code search in egov-hrms drops the
 * tenant filter unless someone in the tenant has the code as their username, so it also answers with other
 * workspaces' employees that share the code (#2456).
 */
export function inTenant(rowTenantId: unknown, tenantId: string): boolean {
  return typeof rowTenantId === 'string' && (rowTenantId === tenantId || rowTenantId.startsWith(`${tenantId}.`));
}

/**
 * A code search's rows for `tenantId` and its cities. Other workspaces' rows can fill whole pages (inTenant), so
 * every page is read, up to SEARCH_MAX_PAGES. `limit` and `offset` apply to the rows kept, as on any other search.
 */
export async function employeesByCodeInTenant<T extends { tenantId?: unknown }>(
  tenantId: string,
  fetchPage: (limit: number, offset: number) => Promise<T[]>,
  options?: { limit?: number; offset?: number },
): Promise<T[]> {
  const pageSize = DigitApiClient.SEARCH_PAGE_SIZE;
  const start = options?.offset || 0;
  const end = options?.limit ? start + options.limit : Infinity;
  const own: T[] = [];
  for (let page = 0; page < DigitApiClient.SEARCH_MAX_PAGES; page++) {
    const rows = await fetchPage(pageSize, page * pageSize);
    own.push(...rows.filter((row) => inTenant(row.tenantId, tenantId)));
    if (own.length >= end || rows.length < pageSize) return own.slice(start, end);
  }
  throw new Error(`HRMS code search truncated after ${DigitApiClient.SEARCH_MAX_PAGES} pages; refusing to report a partial result`);
}

/**
 * The row whose tenantId is exactly `tenantId`, or undefined when there is none. Codes are unique only per tenant,
 * so a code search can also return a city's employee with the same code; more than one match is an error, never a guess.
 */
export function exactTenantRow<T extends { tenantId?: unknown }>(rows: T[], tenantId: string, id: string): T | undefined {
  const matches = rows.filter((row) => row.tenantId === tenantId);
  if (matches.length > 1) throw new Error(`More than one employee ${id} in ${tenantId}`);
  return matches[0];
}

export class DigitApiClient {
  private baseUrl: string;
  private _stateTenantId: string;
  private overrides: Record<string, string>;
  private authToken: string | null = null;
  private userInfo: UserInfo | null = null;

  private static readonly RETRY_STATUS_CODES = new Set([429, 503]);
  private static readonly MAX_RETRIES = 3;
  // Survives `new DigitApiClient()` on URL change (configureDigitClient).
  private static onSessionExpired: (() => void) | null = null;

  static setSessionExpiredHandler(handler: (() => void) | null): void {
    DigitApiClient.onSessionExpired = handler;
  }

  constructor(config: DigitApiClientConfig) {
    this.baseUrl = config.url;
    this._stateTenantId = config.stateTenantId || '';
    this.overrides = config.endpointOverrides || {};
  }

  // --- Auth ---

  isAuthenticated(): boolean {
    return this.authToken !== null;
  }

  get stateTenantId(): string {
    return this._stateTenantId;
  }

  set stateTenantId(id: string) {
    this._stateTenantId = id;
  }

  getAuthInfo(): { authenticated: boolean; user: UserInfo | null; token: string | null; stateTenantId: string } {
    return { authenticated: this.isAuthenticated(), user: this.userInfo, token: this.authToken, stateTenantId: this._stateTenantId };
  }

  setAuth(token: string, user: UserInfo): void {
    this.authToken = token;
    this.userInfo = user;
  }

  clearAuth(): void {
    this.authToken = null;
    this.userInfo = null;
  }

  // --- Request infrastructure ---

  endpoint(key: keyof typeof ENDPOINTS): string {
    return this.overrides[key] || ENDPOINTS[key];
  }

  buildRequestInfo(action?: string): RequestInfo {
    return {
      apiId: 'Rainmaker',
      ver: '1.0',
      ts: Date.now(),
      action,
      msgId: `${Date.now()}|en_IN`,
      authToken: this.authToken || '',
      userInfo: this.userInfo || undefined,
    };
  }

  basicAuthEncode(user: string, pass: string): string {
    return btoa(`${user}:${pass}`);
  }

  async request<T = unknown>(path: string, body: Record<string, unknown>): Promise<T> {
    const url = `${this.baseUrl}${path}`;
    const headers: Record<string, string> = { 'Content-Type': 'application/json' };
    if (this.authToken) headers['Authorization'] = `Bearer ${this.authToken}`;

    const jsonBody = JSON.stringify(body);
    let lastResponse: Response | undefined;

    for (let attempt = 0; attempt < DigitApiClient.MAX_RETRIES; attempt++) {
      const response = await fetch(url, { method: 'POST', headers, body: jsonBody });

      if (!DigitApiClient.RETRY_STATUS_CODES.has(response.status)) {
        // Kong rejects an expired token with a bodyless (or HTML) 401, so
        // parsing before classifying threw SyntaxError and the session-expired
        // handler never ran — the UI showed "Unexpected end of JSON input"
        // instead of bouncing to login.
        const data = await this.parseJsonBody(response);
        if (!response.ok || (data.Errors as ApiError[] | undefined)?.length) {
          const errors: ApiError[] = (data.Errors as ApiError[]) || [
            { code: `HTTP_${response.status}`, message: (data.message as string) || `Request failed: ${response.status}` },
          ];
          // HRMS / PGR / access-control enforce the token; MDMS and localization
          // often don't. An expired session therefore looks like "employees=0,
          // access roles crashed" while tenants still load. Bounce to login.
          if (isSessionExpired(response.status, errors)) {
            DigitApiClient.onSessionExpired?.();
            throw new ApiClientError(
              [{ code: 'SESSION_EXPIRED', message: 'Your session has expired. Please log in again to continue.' }],
              response.status,
            );
          }
          throw new ApiClientError(errors, response.status);
        }
        return data as T;
      }

      lastResponse = response;
      if (attempt < DigitApiClient.MAX_RETRIES - 1) {
        const retryAfter = response.headers.get('Retry-After');
        const delayMs = retryAfter ? parseInt(retryAfter, 10) * 1000 : (1 << attempt) * 1000;
        await new Promise((resolve) => setTimeout(resolve, delayMs));
      }
    }

    const data = await this.parseJsonBody(lastResponse!);
    const errors: ApiError[] = (data.Errors as ApiError[]) || [
      { code: `HTTP_${lastResponse!.status}`, message: (data.message as string) || `Request failed after ${DigitApiClient.MAX_RETRIES} retries` },
    ];
    throw new ApiClientError(errors, lastResponse!.status);
  }

  /** Empty or non-JSON payloads (gateway 401s, HTML error pages) read as `{}`. */
  private async parseJsonBody(response: Response): Promise<Record<string, unknown>> {
    const text = await response.text().catch(() => '');
    if (!text) return {};
    try {
      const parsed = JSON.parse(text) as unknown;
      return parsed && typeof parsed === 'object' ? parsed as Record<string, unknown> : {};
    } catch {
      return {};
    }
  }

  // --- Login ---

  async login(username: string, password: string, tenantId: string, userType = 'EMPLOYEE'): Promise<{ access_token: string; UserRequest: UserInfo }> {
    const formData = new URLSearchParams();
    formData.append('username', username);
    formData.append('password', password);
    formData.append('userType', userType);
    formData.append('tenantId', tenantId);
    formData.append('scope', OAUTH_CONFIG.scope);
    formData.append('grant_type', OAUTH_CONFIG.grantType);

    const basicAuth = this.basicAuthEncode(OAUTH_CONFIG.clientId, OAUTH_CONFIG.clientSecret);

    const response = await fetch(`${this.baseUrl}${this.endpoint('AUTH')}`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded', Authorization: `Basic ${basicAuth}` },
      body: formData.toString(),
    });

    if (!response.ok) {
      const error = await response.json().catch(() => ({}));
      throw new Error(
        (error as Record<string, string>).error_description ||
        (error as Record<string, string>).message ||
        `Login failed: ${response.status}`
      );
    }

    const data = await response.json() as { access_token: string; UserRequest: UserInfo };
    this.authToken = data.access_token;
    this.userInfo = data.UserRequest;
    const derivedState = tenantId.includes('.') ? tenantId.split('.')[0] : tenantId;
    this._stateTenantId = derivedState;
    return data;
  }

  // --- User service ---

  async userSearch(tenantId: string, options?: {
    userName?: string; mobileNumber?: string; uuid?: string[];
    roleCodes?: string[]; userType?: string; limit?: number; offset?: number;
  }): Promise<Record<string, unknown>[]> {
    const body: Record<string, unknown> = {
      RequestInfo: this.buildRequestInfo(), tenantId,
      pageSize: options?.limit || 100,
      // egov-user reads `pageNumber` as a row offset, not a page index: it keeps the rows ranked
      // (pageNumber, pageNumber + pageSize]. Dividing by the page size re-read the first page.
      pageNumber: options?.offset || 0,
    };
    if (options?.userName) body.userName = options.userName;
    if (options?.mobileNumber) body.mobileNumber = options.mobileNumber;
    if (options?.uuid) body.uuid = options.uuid;
    if (options?.roleCodes) body.roleCodes = options.roleCodes;
    if (options?.userType) body.userType = options.userType;

    const data = await this.request<{ user?: Record<string, unknown>[] }>(this.endpoint('USER_SEARCH'), body);
    return data.user || [];
  }

  /**
   * Every user matching the filters. egov-user returns no total, so one `pageSize: 100` call
   * listed at most 100 citizens however many the workspace had (#2899).
   */
  async userSearchAll(tenantId: string, options?: {
    userName?: string; mobileNumber?: string; uuid?: string[];
    roleCodes?: string[]; userType?: string;
  }): Promise<Record<string, unknown>[]> {
    // The DIGIT gateway can cap a page below the requested size. Unlike MDMS,
    // a short page gives us the next offset, but doesn't tell us we're done.
    const limit = DigitApiClient.SEARCH_PAGE_SIZE;
    const maxRows = limit * DigitApiClient.SEARCH_MAX_PAGES;
    const users: Record<string, unknown>[] = [];
    for (;;) {
      const page = await this.userSearch(tenantId, { ...options, limit, offset: users.length });
      if (page.length === 0) return users;
      if (users.length + page.length > maxRows) {
        throw new Error(`User search exceeds ${maxRows} rows; refusing to report a partial total`);
      }
      users.push(...page);
    }
  }

  async userCreate(user: Record<string, unknown>, tenantId: string): Promise<Record<string, unknown>> {
    const data = await this.request<{ user?: Record<string, unknown>[] }>(this.endpoint('USER_CREATE'), {
      RequestInfo: this.buildRequestInfo(), user: { ...user, tenantId },
    });
    return (data.user || [])[0] || {};
  }

  async userUpdate(user: Record<string, unknown>): Promise<Record<string, unknown>> {
    const data = await this.request<{ user?: Record<string, unknown>[] }>(this.endpoint('USER_UPDATE'), {
      RequestInfo: this.buildRequestInfo(), user,
    });
    return (data.user || [])[0] || {};
  }

  // --- MDMS v2 ---

  /** Default page size for DIGIT search APIs that omit a total. */
  static readonly SEARCH_PAGE_SIZE = 100;
  /** Infinite-loop guard when offset is ignored. Hitting this with a full last page is an error, not a silent truncate. */
  static readonly SEARCH_MAX_PAGES = 200;

  /**
   * Walk offset/limit until a short page. MDMS v2 and boundary-hierarchy
   * search do not return a total, so a single `limit: 100` (or 500) call
   * silently truncates.
   */
  private async collectPages<T>(
    fetchPage: (limit: number, offset: number) => Promise<T[]>,
  ): Promise<T[]> {
    const pageSize = DigitApiClient.SEARCH_PAGE_SIZE;
    const maxPages = DigitApiClient.SEARCH_MAX_PAGES;
    const all: T[] = [];
    let offset = 0;
    let lastWasFull = false;
    for (let i = 0; i < maxPages; i++) {
      const page = await fetchPage(pageSize, offset);
      all.push(...page);
      lastWasFull = page.length === pageSize;
      if (!lastWasFull) return all;
      offset += pageSize;
    }
    throw new Error(
      `DIGIT search truncated after ${maxPages} pages (${all.length} rows); refusing to report a partial total`,
    );
  }

  async mdmsSearch(tenantId: string, schemaCode: string, options?: {
    limit?: number; offset?: number; uniqueIdentifiers?: string[]; isActive?: boolean;
  }): Promise<MdmsRecord[]> {
    const criteria: Record<string, unknown> = { tenantId, limit: options?.limit || 100, offset: options?.offset || 0 };
    if (schemaCode) criteria.schemaCode = schemaCode;
    if (options?.uniqueIdentifiers) criteria.uniqueIdentifiers = options.uniqueIdentifiers;
    // Push isActive to the server so limit/offset paginate over the FILTERED set.
    // Filtering active rows client-side after a raw page is fetched drops rows the
    // page already spent, so a window of soft-deleted rows renders empty under a
    // "showing 1-N of M" footer (MDMS v2 honors this criterion).
    if (options?.isActive !== undefined) criteria.isActive = options.isActive;

    const data = await this.request<{ mdms?: MdmsRecord[] }>(this.endpoint('MDMS_SEARCH'), {
      RequestInfo: this.buildRequestInfo(), MdmsCriteria: criteria,
    });
    return data.mdms || [];
  }

  /**
   * Real total for a schema, backing the configurator's list pagination (issue #953:
   * mdms-v2 had no count endpoint of its own, so `mdmsSearch` + client-side heuristics used
   * to either truncate at a hardcoded limit or fake a total that grew every page). mdms-v2
   * now exposes `_count` alongside `_search`, taking the SAME MdmsCriteria shape and
   * returning `{ ResponseInfo, totalCount }` — no query params, unlike PGR_COUNT.
   */
  async mdmsCount(tenantId: string, schemaCode: string, options?: { isActive?: boolean }): Promise<number> {
    const criteria: Record<string, unknown> = { tenantId, schemaCode };
    if (options?.isActive !== undefined) criteria.isActive = options.isActive;

    const data = await this.request<{ totalCount?: number }>(this.endpoint('MDMS_COUNT'), {
      RequestInfo: this.buildRequestInfo(), MdmsCriteria: criteria,
    });
    return typeof data.totalCount === 'number' ? data.totalCount : 0;
  }

  async mdmsCreate(tenantId: string, schemaCode: string, uniqueIdentifier: string, recordData: Record<string, unknown>): Promise<MdmsRecord> {
    const data = await this.request<{ mdms?: MdmsRecord[] }>(`${this.endpoint('MDMS_CREATE')}/${schemaCode}`, {
      RequestInfo: this.buildRequestInfo(),
      Mdms: { tenantId, schemaCode, uniqueIdentifier, data: recordData, isActive: true },
    });
    const record = (data.mdms || [])[0] as MdmsRecord | undefined;
    if (!record) {
      // MDMS v2 "phantom 200": duplicate creates return 200 with an empty mdms
      // array. Surface it as a typed, matchable error instead of undefined.
      throw new Error(`MDMS_DUPLICATE: create for '${uniqueIdentifier}' returned no record — a record with this uniqueIdentifier already exists (possibly inactive).`);
    }
    return record;
  }

  async mdmsUpdate(record: MdmsRecord, isActive: boolean): Promise<MdmsRecord> {
    const data = await this.request<{ mdms?: MdmsRecord[] }>(`${this.endpoint('MDMS_UPDATE')}/${record.schemaCode}`, {
      RequestInfo: this.buildRequestInfo(),
      Mdms: { tenantId: record.tenantId, schemaCode: record.schemaCode, uniqueIdentifier: record.uniqueIdentifier, id: record.id, data: record.data, auditDetails: record.auditDetails, isActive },
    });
    return (data.mdms || [])[0] as MdmsRecord;
  }

  async mdmsSchemaSearch(tenantId: string, codes?: string[], options?: { limit?: number; offset?: number }): Promise<Record<string, unknown>[]> {
    const data = await this.request<{ SchemaDefinitions?: Record<string, unknown>[] }>(this.endpoint('MDMS_SCHEMA_SEARCH'), {
      RequestInfo: this.buildRequestInfo(),
      SchemaDefCriteria: { tenantId, codes, limit: options?.limit || 200, offset: options?.offset || 0 },
    });
    return data.SchemaDefinitions || [];
  }

  async mdmsSchemaCreate(tenantId: string, code: string, description: string, definition: Record<string, unknown>): Promise<Record<string, unknown>> {
    const data = await this.request<{ SchemaDefinition?: Record<string, unknown> }>(this.endpoint('MDMS_SCHEMA_CREATE'), {
      RequestInfo: this.buildRequestInfo(),
      SchemaDefinition: { tenantId, code, description, definition, isActive: true },
    });
    return data.SchemaDefinition || {};
  }

  // --- HRMS ---

  async employeeSearch(tenantId: string, options?: {
    codes?: string[]; uuids?: string[]; departments?: string[]; limit?: number; offset?: number;
  }): Promise<Record<string, unknown>[]> {
    const params = new URLSearchParams({ tenantId });
    if (options?.codes?.length) params.append('codes', options.codes.join(','));
    if (options?.uuids?.length) params.append('uuids', options.uuids.join(','));
    if (options?.departments?.length) params.append('departments', options.departments.join(','));
    const page = async (limit: number, offset: number) => {
      params.set('limit', String(limit));
      params.set('offset', String(offset));
      const data = await this.request<{ Employees?: Record<string, unknown>[] }>(
        `${this.endpoint('HRMS_EMPLOYEES_SEARCH')}?${params.toString()}`,
        { RequestInfo: this.buildRequestInfo() },
      );
      return data.Employees || [];
    };
    if (options?.codes?.length) return employeesByCodeInTenant(tenantId, page, options);
    return page(options?.limit || 100, options?.offset || 0);
  }

  async employeeCreate(tenantId: string, employees: Record<string, unknown>[]): Promise<Record<string, unknown>[]> {
    const data = await this.request<{ Employees?: Record<string, unknown>[] }>(this.endpoint('HRMS_EMPLOYEES_CREATE'), {
      RequestInfo: this.buildRequestInfo(), Employees: employees.map((emp) => withCsrRole({ ...emp, tenantId }, tenantId)),
    });
    return data.Employees || [];
  }

  async employeeUpdate(tenantId: string, employees: Record<string, unknown>[]): Promise<Record<string, unknown>[]> {
    const data = await this.request<{ Employees?: Record<string, unknown>[] }>(this.endpoint('HRMS_EMPLOYEES_UPDATE'), {
      RequestInfo: this.buildRequestInfo(), Employees: employees,
    });
    return data.Employees || [];
  }

  // --- Boundary ---

  async boundarySearch(tenantId: string, codesOrHierarchyType?: string | string[], options?: { limit?: number; offset?: number }): Promise<Record<string, unknown>[]> {
    // Support searching by codes (array) or hierarchy type (string)
    const isCodes = Array.isArray(codesOrHierarchyType);
    // Spring @ModelAttribute reads ALL fields from query params
    const queryParams = new URLSearchParams();
    queryParams.set('tenantId', tenantId);
    queryParams.set('limit', String(options?.limit || 100));
    queryParams.set('offset', String(options?.offset || 0));
    if (isCodes && codesOrHierarchyType.length) {
      // Spring binds repeated params: ?codes=A&codes=B (NOT comma-separated)
      for (const code of codesOrHierarchyType) queryParams.append('codes', code);
    }
    const url = `${this.endpoint('BOUNDARY_SEARCH')}?${queryParams.toString()}`;
    const data = await this.request<{ Boundary?: Record<string, unknown>[] }>(url, {
      RequestInfo: this.buildRequestInfo(),
    });
    return data.Boundary || [];
  }

  async boundaryRelationshipSearch(tenantId: string, hierarchyType?: string): Promise<Record<string, unknown>[]> {
    // boundary-relationships/_search binds its criteria from QUERY params ONLY
    // (tenantId, hierarchyType, includeChildren) — the request body is just
    // RequestInfo. Passing tenantId in the body silently returns EVERY
    // tenant's relationships (the search runs unscoped), which surfaced as
    // other tenants' boundaries (B1_ADMIN_BLOCK, CITY_001…) bleeding into a
    // city's boundary list. Same QUERY-only binding boundary.ts relies on.
    const qs = new URLSearchParams({ tenantId, includeChildren: 'true' });
    if (hierarchyType) qs.set('hierarchyType', hierarchyType);
    const data = await this.request<{ TenantBoundary?: Record<string, unknown>[] }>(
      `${this.endpoint('BOUNDARY_RELATIONSHIP_SEARCH')}?${qs.toString()}`,
      { RequestInfo: this.buildRequestInfo() },
    );
    return data.TenantBoundary || [];
  }

  async boundaryHierarchySearch(tenantId: string, hierarchyType?: string): Promise<Record<string, unknown>[]> {
    // A typed lookup fits on one page. Unscoped discovery must walk every
    // page — Playwright onboarding leaves 200+ PW_* stubs that fill the
    // first page and hide ADMIN.
    if (hierarchyType) {
      const data = await this.request<{ BoundaryHierarchy?: Record<string, unknown>[] }>(this.endpoint('BOUNDARY_HIERARCHY_SEARCH'), {
        RequestInfo: this.buildRequestInfo(),
        BoundaryTypeHierarchySearchCriteria: { tenantId, hierarchyType, limit: DigitApiClient.SEARCH_PAGE_SIZE, offset: 0 },
      });
      return data.BoundaryHierarchy || [];
    }
    return this.collectPages(async (limit, offset) => {
      const data = await this.request<{ BoundaryHierarchy?: Record<string, unknown>[] }>(this.endpoint('BOUNDARY_HIERARCHY_SEARCH'), {
        RequestInfo: this.buildRequestInfo(),
        BoundaryTypeHierarchySearchCriteria: { tenantId, limit, offset },
      });
      return data.BoundaryHierarchy || [];
    });
  }

  async boundaryCreate(tenantId: string, boundaries: { code: string; geometry?: Record<string, unknown> }[]): Promise<Record<string, unknown>[]> {
    const defaultGeometry = { type: 'Point', coordinates: [0, 0] };
    const data = await this.request<{ Boundary?: Record<string, unknown>[] }>(this.endpoint('BOUNDARY_CREATE'), {
      RequestInfo: this.buildRequestInfo(),
      Boundary: boundaries.map((b) => ({ tenantId, code: b.code, geometry: b.geometry || defaultGeometry })),
    });
    return data.Boundary || [];
  }

  async boundaryHierarchyCreate(tenantId: string, hierarchyType: string, levels: { boundaryType: string; parentBoundaryType: string | null }[]): Promise<Record<string, unknown>> {
    // Server wraps the created record in a single-element *array* under
    // `BoundaryHierarchy` despite the request side being a single object.
    // Accept both shapes so we don't break if a future service version
    // reverts to the singular form.
    const data = await this.request<{ BoundaryHierarchy?: Record<string, unknown> | Record<string, unknown>[] }>(
      this.endpoint('BOUNDARY_HIERARCHY_CREATE'),
      {
        RequestInfo: this.buildRequestInfo(),
        BoundaryHierarchy: { tenantId, hierarchyType, boundaryHierarchy: levels.map((h) => ({ ...h, active: true })) },
      },
    );
    const bh = data.BoundaryHierarchy;
    if (Array.isArray(bh)) return bh[0] ?? {};
    return bh ?? {};
  }

  async boundaryRelationshipCreate(tenantId: string, code: string, hierarchyType: string, boundaryType: string, parent: string | null): Promise<Record<string, unknown>> {
    const data = await this.request<{ BoundaryRelationship?: Record<string, unknown> }>(this.endpoint('BOUNDARY_RELATIONSHIP_CREATE'), {
      RequestInfo: this.buildRequestInfo(),
      BoundaryRelationship: { tenantId, code, hierarchyType, boundaryType, parent: parent || undefined },
    });
    return data.BoundaryRelationship || {};
  }

  async boundaryUpdate(tenantId: string, boundaries: Record<string, unknown>[]): Promise<Record<string, unknown>[]> {
    const data = await this.request<{ Boundary?: Record<string, unknown>[] }>(this.endpoint('BOUNDARY_UPDATE'), {
      RequestInfo: this.buildRequestInfo(),
      Boundary: boundaries.map((b) => ({ ...b, tenantId })),
    });
    return data.Boundary || [];
  }

  async boundaryDelete(tenantId: string, boundaryCodes: string[]): Promise<Record<string, unknown>[]> {
    const data = await this.request<{ Boundary?: Record<string, unknown>[] }>(this.endpoint('BOUNDARY_DELETE'), {
      RequestInfo: this.buildRequestInfo(),
      Boundary: boundaryCodes.map((code) => ({ tenantId, code })),
    });
    return data.Boundary || [];
  }

  async boundaryRelationshipDelete(tenantId: string, code: string, hierarchyType: string): Promise<Record<string, unknown>> {
    const data = await this.request<{ BoundaryRelationship?: Record<string, unknown> }>(this.endpoint('BOUNDARY_RELATIONSHIP_DELETE'), {
      RequestInfo: this.buildRequestInfo(),
      BoundaryRelationship: { tenantId, code, hierarchyType },
    });
    return data.BoundaryRelationship || {};
  }

  async boundaryRelationshipUpdate(tenantId: string, relationship: Record<string, unknown>): Promise<Record<string, unknown>[]> {
    const data = await this.request<{ TenantBoundary?: Record<string, unknown>[] }>(this.endpoint('BOUNDARY_RELATIONSHIP_UPDATE'), {
      RequestInfo: this.buildRequestInfo(),
      BoundaryRelationship: { tenantId, ...relationship },
    });
    return data.TenantBoundary || [];
  }

  // --- Boundary Management ---

  async boundaryMgmtProcess(tenantId: string, resourceDetails: Record<string, unknown>): Promise<Record<string, unknown>> {
    const params = new URLSearchParams({ tenantId });
    const data = await this.request<Record<string, unknown>>(
      `${this.endpoint('BNDRY_MGMT_PROCESS')}?${params.toString()}`,
      { RequestInfo: this.buildRequestInfo(), ResourceDetails: resourceDetails },
    );
    return data;
  }

  async boundaryMgmtProcessSearch(tenantId: string): Promise<Record<string, unknown>[]> {
    const params = new URLSearchParams({ tenantId });
    try {
      const data = await this.request<{ ResourceDetails?: Record<string, unknown>[] }>(
        `${this.endpoint('BNDRY_MGMT_PROCESS_SEARCH')}?${params.toString()}`,
        { RequestInfo: this.buildRequestInfo() },
      );
      return data.ResourceDetails || [];
    } catch (e: unknown) {
      // "invalid path" means no boundary data has been uploaded/processed for this tenant — return empty
      if (e instanceof Error && e.message?.includes('invalid path')) return [];
      throw e;
    }
  }

  async boundaryMgmtGenerate(tenantId: string, resourceDetails: Record<string, unknown>): Promise<Record<string, unknown>> {
    const params = new URLSearchParams({ tenantId });
    const data = await this.request<Record<string, unknown>>(
      `${this.endpoint('BNDRY_MGMT_GENERATE')}?${params.toString()}`,
      { RequestInfo: this.buildRequestInfo(), ResourceDetails: resourceDetails },
    );
    return data;
  }

  async boundaryMgmtGenerateSearch(tenantId: string): Promise<Record<string, unknown>[]> {
    const params = new URLSearchParams({ tenantId });
    try {
      const data = await this.request<{ ResourceDetails?: Record<string, unknown>[] }>(
        `${this.endpoint('BNDRY_MGMT_GENERATE_SEARCH')}?${params.toString()}`,
        { RequestInfo: this.buildRequestInfo() },
      );
      return data.ResourceDetails || [];
    } catch (e: unknown) {
      // "invalid path" means no generated boundary data for this tenant — return empty
      if (e instanceof Error && e.message?.includes('invalid path')) return [];
      throw e;
    }
  }

  // --- PGR ---

  async pgrSearch(tenantId: string, options?: {
    serviceRequestId?: string; status?: string; limit?: number; offset?: number;
    fromDate?: number; toDate?: number; sortBy?: string; sortOrder?: string;
  }): Promise<Record<string, unknown>[]> {
    const params = new URLSearchParams({ tenantId });
    if (options?.serviceRequestId) params.append('serviceRequestId', options.serviceRequestId);
    if (options?.status) params.append('applicationStatus', options.status);
    if (options?.fromDate) params.append('fromDate', String(options.fromDate));
    if (options?.toDate) params.append('toDate', String(options.toDate));
    if (options?.sortBy) params.append('sortBy', options.sortBy);
    if (options?.sortOrder) params.append('sortOrder', options.sortOrder);
    params.append('limit', String(options?.limit || 50));
    params.append('offset', String(options?.offset || 0));

    const data = await this.request<{ ServiceWrappers?: Record<string, unknown>[] }>(
      `${this.endpoint('PGR_SEARCH')}?${params.toString()}`,
      { RequestInfo: this.buildRequestInfo() },
    );
    return data.ServiceWrappers || [];
  }

  async pgrCount(tenantId: string, options?: {
    status?: string; fromDate?: number; toDate?: number;
  }): Promise<number> {
    const params = new URLSearchParams({ tenantId });
    if (options?.status) params.append('applicationStatus', options.status);
    if (options?.fromDate) params.append('fromDate', String(options.fromDate));
    if (options?.toDate) params.append('toDate', String(options.toDate));
    const data = await this.request<{ count?: number }>(
      `${this.endpoint('PGR_COUNT')}?${params.toString()}`,
      { RequestInfo: this.buildRequestInfo() },
    );
    return typeof data.count === 'number' ? data.count : 0;
  }

  async pgrCreate(tenantId: string, serviceCode: string, description: string, address: Record<string, unknown>, citizen?: Record<string, unknown>): Promise<Record<string, unknown>> {
    const citizenInfo = citizen || (this.userInfo ? {
      mobileNumber: this.userInfo.mobileNumber || '0000000000', name: this.userInfo.name, type: 'CITIZEN',
      roles: [{ code: 'CITIZEN', name: 'Citizen', tenantId: this._stateTenantId }], tenantId: this._stateTenantId,
    } : undefined);

    const data = await this.request<{ ServiceWrappers?: Record<string, unknown>[] }>(this.endpoint('PGR_CREATE'), {
      RequestInfo: this.buildRequestInfo(),
      service: { tenantId, serviceCode, description, address: { tenantId, ...address, geoLocation: address?.geoLocation ?? {} }, citizen: citizenInfo, source: 'web', active: true },
      workflow: { action: 'APPLY' },
    });
    return (data.ServiceWrappers || [])[0] || {};
  }

  async pgrUpdate(service: Record<string, unknown>, action: string, options?: {
    comment?: string; assignees?: string[]; rating?: number;
  }): Promise<Record<string, unknown>> {
    // The PGR workflow POJO binds `assignes` (single-e), NOT `assignees`. Sending
    // `assignees` silently drops the assignee, so an ASSIGN runs with no target and
    // pgr-services 400s with a NullPointerException. Send the key the server reads.
    const workflow: Record<string, unknown> = { action, assignes: options?.assignees || [], comments: options?.comment };
    if (options?.rating !== undefined) workflow.rating = options.rating;

    const data = await this.request<{ ServiceWrappers?: Record<string, unknown>[] }>(this.endpoint('PGR_UPDATE'), {
      RequestInfo: this.buildRequestInfo(), service, workflow,
    });
    return (data.ServiceWrappers || [])[0] || {};
  }

  // --- Localization ---

  async localizationSearch(tenantId: string, locale: string, module?: string): Promise<Record<string, unknown>[]> {
    const params = new URLSearchParams({ tenantId, locale });
    if (module) params.append('module', module);
    const data = await this.request<{ messages?: Record<string, unknown>[] }>(
      `${this.endpoint('LOCALIZATION_SEARCH')}?${params.toString()}`,
      { RequestInfo: this.buildRequestInfo() },
    );
    return data.messages || [];
  }

  async localizationUpsert(tenantId: string, locale: string, messages: { code: string; message: string; module: string }[]): Promise<Record<string, unknown>[]> {
    const params = new URLSearchParams({ tenantId, locale });
    const data = await this.request<{ messages?: Record<string, unknown>[] }>(
      `${this.endpoint('LOCALIZATION_UPSERT')}?${params.toString()}`,
      { RequestInfo: this.buildRequestInfo(), tenantId, messages: messages.map((m) => ({ ...m, locale })) },
    );
    return data.messages || [];
  }

  async localizationDelete(tenantId: string, locale: string, messages: { code: string; module: string }[]): Promise<boolean> {
    const data = await this.request<{ successful?: boolean }>(this.endpoint('LOCALIZATION_DELETE'), {
      RequestInfo: this.buildRequestInfo(),
      tenantId,
      messages: messages.map((m) => ({ code: m.code, module: m.module, locale })),
    });
    return data.successful === true;
  }

  // --- Workflow ---

  async workflowBusinessServiceSearch(tenantId: string, businessServices?: string[]): Promise<Record<string, unknown>[]> {
    const params = new URLSearchParams({ tenantId });
    if (businessServices?.length) params.append('businessServices', businessServices.join(','));
    const data = await this.request<{ BusinessServices?: Record<string, unknown>[] }>(
      `${this.endpoint('WORKFLOW_BUSINESS_SERVICE_SEARCH')}?${params.toString()}`,
      { RequestInfo: this.buildRequestInfo() },
    );
    return data.BusinessServices || [];
  }

  async workflowBusinessServiceCreate(tenantId: string, businessService: Record<string, unknown>): Promise<Record<string, unknown>> {
    const data = await this.request<{ BusinessServices?: Record<string, unknown>[] }>(this.endpoint('WORKFLOW_BUSINESS_SERVICE_CREATE'), {
      RequestInfo: this.buildRequestInfo(), BusinessServices: [{ ...businessService, tenantId }],
    });
    return (data.BusinessServices || [])[0] || {};
  }

  async workflowProcessSearch(tenantId: string, businessIds?: string[], options?: {
    limit?: number; offset?: number; history?: boolean;
  }): Promise<Record<string, unknown>[]> {
    const params = new URLSearchParams({ tenantId });
    if (businessIds?.length) params.append('businessIds', businessIds.join(','));
    params.append('history', String(options?.history ?? true));
    params.append('limit', String(options?.limit || 50));
    params.append('offset', String(options?.offset || 0));

    const data = await this.request<{ ProcessInstances?: Record<string, unknown>[] }>(
      `${this.endpoint('WORKFLOW_PROCESS_SEARCH')}?${params.toString()}`,
      { RequestInfo: this.buildRequestInfo() },
    );
    return data.ProcessInstances || [];
  }

  // --- Access Control ---

  async accessActionsSearch(tenantId: string, roleCodes: string[], actionMaster = 'actions-test'): Promise<Record<string, unknown>[]> {
    const data = await this.request<{ actions?: Record<string, unknown>[] }>(this.endpoint('ACCESS_ACTIONS_SEARCH'), {
      RequestInfo: this.buildRequestInfo(),
      roleCodes,
      tenantId,
      actionMaster,
    });
    return data.actions || [];
  }

  // --- ID Generation ---

  async idgenGenerate(tenantId: string, idRequests: { idName: string; tenantId?: string; format?: string }[]): Promise<{ id: string }[]> {
    const data = await this.request<{ idResponses?: { id: string }[] }>(this.endpoint('IDGEN_GENERATE'), {
      RequestInfo: this.buildRequestInfo(),
      idRequests: idRequests.map((r) => ({ idName: r.idName, tenantId: r.tenantId || tenantId, format: r.format })),
    });
    return data.idResponses || [];
  }

  // --- Filestore ---

  async filestoreGetUrl(tenantId: string, fileStoreIds: string[]): Promise<Record<string, unknown>[]> {
    const params = new URLSearchParams({ tenantId, fileStoreIds: fileStoreIds.join(',') });
    const url = `${this.baseUrl}${this.endpoint('FILESTORE_URL')}?${params.toString()}`;
    const headers: Record<string, string> = { 'Content-Type': 'application/json' };
    if (this.authToken) headers['Authorization'] = `Bearer ${this.authToken}`;

    const response = await fetch(url, { method: 'GET', headers });
    const contentType = response.headers.get('content-type') || '';
    if (!contentType.includes('application/json')) {
      const text = await response.text();
      throw new Error(`Filestore returned non-JSON (${response.status}): ${text.slice(0, 200)}`);
    }
    const data = await response.json() as Record<string, unknown>;
    if (!response.ok) throw new Error((data.message as string) || `Filestore URL fetch failed: ${response.status}`);
    return (data.fileStoreIds as Record<string, unknown>[]) || [];
  }

  async filestoreUpload(tenantId: string, module: string, fileName: string, fileContent: Buffer | Uint8Array, contentType?: string): Promise<string> {
    const url = `${this.baseUrl}${this.endpoint('FILESTORE_UPLOAD')}`;
    const formData = new FormData();
    // Cast to BlobPart — Buffer/Uint8Array are valid at runtime but strict TS typing conflicts with ArrayBufferLike
    const blob = new Blob([fileContent as unknown as BlobPart], { type: contentType || 'application/octet-stream' });
    formData.append('file', blob, fileName);
    formData.append('tenantId', tenantId);
    formData.append('module', module);

    const headers: Record<string, string> = {};
    if (this.authToken) headers['Authorization'] = `Bearer ${this.authToken}`;

    const response = await fetch(url, { method: 'POST', headers, body: formData });
    const data = await response.json() as Record<string, unknown>;
    if (!response.ok) {
      const errors = data.Errors as { code?: string; message?: string }[] | undefined;
      const errorMsg = errors?.map((e) => e.message || e.code).join(', ');
      throw new Error(errorMsg || (data.message as string) || `File upload failed: ${response.status}`);
    }
    const files = data.files as { fileStoreId?: string }[] | undefined;
    return files?.[0]?.fileStoreId || '';
  }

  // --- Encryption ---

  async encryptData(tenantId: string, values: string[]): Promise<string[]> {
    const url = `${this.baseUrl}${this.endpoint('ENC_ENCRYPT')}`;
    const response = await fetch(url, {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ encryptionRequests: values.map((value) => ({ tenantId, type: 'Normal', value })) }),
    });
    if (!response.ok) throw new Error(`Encryption failed: HTTP ${response.status}`);
    const data = await response.json();
    return Array.isArray(data) ? data : [];
  }

  async decryptData(tenantId: string, encryptedValues: string[]): Promise<string[]> {
    const url = `${this.baseUrl}${this.endpoint('ENC_DECRYPT')}`;
    const response = await fetch(url, {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(encryptedValues),
    });
    if (!response.ok) throw new Error(`Decryption failed: HTTP ${response.status}`);
    const data = await response.json();
    return Array.isArray(data) ? data : [];
  }

  // --- Inbox ---

  async inboxSearch(tenantId: string, options?: {
    module?: string; businessService?: string; limit?: number; offset?: number;
  }): Promise<Record<string, unknown>[]> {
    const data = await this.request<{ items?: Record<string, unknown>[]; inbox?: Record<string, unknown>[] }>(this.endpoint('INBOX_V2_SEARCH'), {
      RequestInfo: this.buildRequestInfo(),
      inbox: {
        tenantId,
        processSearchCriteria: {
          tenantId,
          moduleName: options?.module,
          businessService: options?.businessService ? [options.businessService] : undefined,
        },
        moduleSearchCriteria: { tenantId },
        limit: options?.limit || 50,
        offset: options?.offset || 0,
      },
    });
    return data.items || data.inbox || [];
  }
}
