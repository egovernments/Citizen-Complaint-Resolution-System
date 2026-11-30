// Excel Parsing Utilities
import * as XLSX from 'xlsx';
import type {
  TenantExcelRow,
  BoundaryExcelRow,
  DepartmentExcelRow,
  DesignationExcelRow,
  ComplaintTypeExcelRow,
  EmployeeExcelRow,
  ValidationResult,
  ValidationError,
  ValidationWarning,
} from '@/api/types';
import { matchDepartment, noDepartmentMessage, type DepartmentChoice } from '@/onboarding/complaints/sheetDepartments';
import { englishT, type OnboardingT } from '@/onboarding/i18n';

// ============================================
// Generic Excel Parser
// ============================================

interface SheetData<T> {
  sheetName: string;
  rows: T[];
  headers: string[];
}

export function parseExcelFile(file: File): Promise<XLSX.WorkBook> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = (e) => {
      try {
        const data = new Uint8Array(e.target?.result as ArrayBuffer);
        const workbook = XLSX.read(data, { type: 'array' });
        resolve(workbook);
      } catch (error) {
        reject(new Error('Failed to parse Excel file'));
      }
    };
    reader.onerror = () => reject(new Error('Failed to read file'));
    reader.readAsArrayBuffer(file);
  });
}

export function getSheetNames(workbook: XLSX.WorkBook): string[] {
  return workbook.SheetNames;
}

export function parseSheet<T>(
  workbook: XLSX.WorkBook,
  sheetName: string,
  headerRowIndex: number = 0
): SheetData<T> {
  const sheet = workbook.Sheets[sheetName];
  if (!sheet) {
    throw new Error(`Sheet "${sheetName}" not found`);
  }

  const jsonData = XLSX.utils.sheet_to_json<T>(sheet, {
    header: headerRowIndex,
    defval: '',
  });

  // Get headers from first row
  const headers = jsonData.length > 0 ? Object.keys(jsonData[0] as object) : [];

  return {
    sheetName,
    rows: jsonData,
    headers,
  };
}

// ============================================
// Tenant Excel Parser
// ============================================

interface TenantBrandingData {
  tenant: TenantExcelRow;
  branding: {
    bannerUrl?: string;
    logoUrl?: string;
    logoUrlWhite?: string;
    stateLogo?: string;
  };
}

export function parseTenantExcel(workbook: XLSX.WorkBook): {
  data: TenantBrandingData | null;
  validation: ValidationResult;
} {
  const errors: ValidationError[] = [];
  const warnings: ValidationWarning[] = [];

  // Try to find the Tenant sheet
  const tenantSheetNames = ['Tenant Info', 'Tenant', 'TenantMaster', 'Tenant Master', 'tenants'];
  let tenantSheet: XLSX.WorkSheet | undefined;
  let tenantSheetName = '';

  for (const name of tenantSheetNames) {
    if (workbook.Sheets[name]) {
      tenantSheet = workbook.Sheets[name];
      tenantSheetName = name;
      break;
    }
  }

  // If no specific tenant sheet, use first sheet
  if (!tenantSheet) {
    tenantSheetName = workbook.SheetNames[0];
    tenantSheet = workbook.Sheets[tenantSheetName];
  }

  if (!tenantSheet) {
    errors.push({
      field: 'file',
      message: 'No valid sheet found in Excel file',
      code: 'NO_SHEET',
    });
    return { data: null, validation: { valid: false, errors, warnings } };
  }

  const jsonData = XLSX.utils.sheet_to_json<Record<string, unknown>>(tenantSheet);

  if (jsonData.length === 0) {
    errors.push({
      field: 'file',
      message: 'Excel sheet is empty',
      code: 'EMPTY_SHEET',
    });
    return { data: null, validation: { valid: false, errors, warnings } };
  }

  // Parse first row as tenant data (expecting single tenant per file)
  const row = jsonData[0];

  // Helper function to find value by checking multiple possible column names
  const getValue = (row: Record<string, unknown>, ...keys: string[]): string => {
    for (const key of keys) {
      // Check exact match first
      if (row[key] !== undefined && row[key] !== null && row[key] !== '') {
        return String(row[key]).trim();
      }
      // Check case-insensitive and partial matches
      for (const [rowKey, value] of Object.entries(row)) {
        const normalizedRowKey = rowKey.toLowerCase().replace(/[*\n\r]/g, '').replace(/\s+/g, ' ').trim();
        const normalizedKey = key.toLowerCase().replace(/[*\n\r]/g, '').replace(/\s+/g, ' ').trim();
        if (normalizedRowKey === normalizedKey || normalizedRowKey.includes(normalizedKey)) {
          if (value !== undefined && value !== null && value !== '') {
            return String(value).trim();
          }
        }
      }
    }
    return '';
  };

  // Map column names (handle various naming conventions including template format)
  const tenantCode = getValue(row,
    'tenantCode', 'TenantCode', 'Tenant Code', 'tenant_code',
    'Tenant Code*', 'tenant code (to be filled by admin)'
  );
  const tenantName = getValue(row,
    'tenantName', 'TenantName', 'Tenant Name', 'tenant_name',
    'displayName', 'DisplayName', 'Display Name',
    'Tenant Display Name*', 'Tenant Display Name'
  );
  const displayName = getValue(row,
    'displayName', 'DisplayName', 'Display Name',
    'Tenant Display Name*', 'Tenant Display Name'
  ) || tenantName;
  const tenantType = getValue(row,
    'tenantType', 'TenantType', 'Tenant Type', 'Tenant Type*', 'type'
  ) || 'ULB';
  const cityName = getValue(row,
    'cityName', 'CityName', 'City Name', 'city'
  );
  const districtName = getValue(row,
    'districtName', 'DistrictName', 'District Name', 'district'
  );
  const logoPath = getValue(row,
    'logoPath', 'LogoPath', 'Logo Path', 'Logo File Path*', 'Logo File Path'
  );

  // Parse coordinates. `parseFloat(...) || undefined` coerces a legit
  // 0 (Greenwich Meridian / Equator) to undefined — use NaN-check
  // instead so 0.0 round-trips.
  const latitudeStr = getValue(row, 'latitude', 'Latitude');
  const longitudeStr = getValue(row, 'longitude', 'Longitude');
  const latNum = latitudeStr ? parseFloat(latitudeStr) : NaN;
  const lngNum = longitudeStr ? parseFloat(longitudeStr) : NaN;
  const latitude = Number.isFinite(latNum) ? latNum : undefined;
  const longitude = Number.isFinite(lngNum) ? lngNum : undefined;

  // Validate required fields
  if (!tenantCode) {
    errors.push({
      row: 1,
      field: 'tenantCode',
      message: 'Tenant code is required',
      code: 'REQUIRED_FIELD',
    });
  } else if (!/^[a-zA-Z. ]*$/.test(tenantCode)) {
    // Mirrors egov-user's server-side Pattern.createUserRequest.user.tenantId
    // constraint (`^[a-zA-Z. ]*$`) — no digits allowed. A tenant code that
    // fails this check passes tenant creation but breaks employee creation
    // three phases later, so it must be rejected here at upload time.
    errors.push({
      row: 1,
      field: 'tenantCode',
      value: tenantCode,
      message: 'Tenant code must contain only letters, dots, and spaces (numbers are not supported)',
      code: 'INVALID_FORMAT',
    });
  }

  if (!tenantName) {
    errors.push({
      row: 1,
      field: 'tenantName',
      message: 'Tenant name is required',
      code: 'REQUIRED_FIELD',
    });
  }

  // Warnings for optional but recommended fields
  if (!cityName) {
    warnings.push({
      row: 1,
      field: 'cityName',
      message: 'City name is recommended for proper display',
    });
  }

  if (!districtName) {
    warnings.push({
      row: 1,
      field: 'districtName',
      message: 'District name is recommended',
    });
  }

  // Try to parse branding from a separate sheet or same sheet
  const brandingSheetNames = ['Tenant Branding Details', 'Branding', 'BrandingMaster', 'branding'];
  let branding: TenantBrandingData['branding'] = {};

  for (const name of brandingSheetNames) {
    if (workbook.Sheets[name]) {
      const brandingData = XLSX.utils.sheet_to_json<Record<string, string>>(workbook.Sheets[name]);
      if (brandingData.length > 0) {
        const bRow = brandingData[0];
        // Helper for branding sheet (reuse same pattern)
        const getBrandingValue = (...keys: string[]): string | undefined => {
          for (const key of keys) {
            if (bRow[key]) return String(bRow[key]).trim();
            for (const [rowKey, value] of Object.entries(bRow)) {
              const normalizedRowKey = rowKey.toLowerCase().replace(/[*\n\r]/g, '').replace(/\s+/g, ' ').trim();
              const normalizedKey = key.toLowerCase().replace(/[*\n\r]/g, '').replace(/\s+/g, ' ').trim();
              if (normalizedRowKey === normalizedKey || normalizedRowKey.includes(normalizedKey)) {
                if (value) return String(value).trim();
              }
            }
          }
          return undefined;
        };
        branding = {
          bannerUrl: getBrandingValue('bannerUrl', 'BannerUrl', 'Banner URL'),
          logoUrl: getBrandingValue('logoUrl', 'LogoUrl', 'Logo URL'),
          logoUrlWhite: getBrandingValue('logoUrlWhite', 'LogoUrlWhite', 'Logo White', 'Logo URL (White)', 'Logo URL White'),
          stateLogo: getBrandingValue('stateLogo', 'StateLogo', 'State Logo'),
        };
        break;
      }
    }
  }

  // If no branding sheet, check main tenant sheet for branding columns
  if (!branding.logoUrl) {
    branding = {
      bannerUrl: getValue(row, 'bannerUrl', 'BannerUrl', 'Banner URL') || undefined,
      logoUrl: getValue(row, 'logoUrl', 'LogoUrl', 'Logo URL') || logoPath || undefined,
      logoUrlWhite: getValue(row, 'logoUrlWhite', 'LogoUrlWhite', 'Logo URL (White)', 'Logo URL White') || undefined,
      stateLogo: getValue(row, 'stateLogo', 'StateLogo', 'State Logo') || undefined,
    };
  }

  const tenant: TenantExcelRow = {
    tenantCode,
    tenantName,
    displayName,
    tenantType,
    cityName: cityName || undefined,
    districtName: districtName || undefined,
    latitude,
    longitude,
    logoPath: logoPath || undefined,
  };

  return {
    data: errors.length === 0 ? { tenant, branding } : null,
    validation: {
      valid: errors.length === 0,
      errors,
      warnings,
    },
  };
}

// ============================================
// Boundary Excel Parser
// ============================================

export function parseBoundaryExcel(workbook: XLSX.WorkBook): {
  data: BoundaryExcelRow[];
  hierarchyLevels: string[];
  validation: ValidationResult;
} {
  const errors: ValidationError[] = [];
  const warnings: ValidationWarning[] = [];
  const boundaries: BoundaryExcelRow[] = [];
  const hierarchyLevels: string[] = [];

  // Try to find boundary sheet
  const sheetNames = ['Boundary', 'Boundaries', 'BoundaryMaster', 'boundary'];
  let sheet: XLSX.WorkSheet | undefined;

  for (const name of sheetNames) {
    if (workbook.Sheets[name]) {
      sheet = workbook.Sheets[name];
      break;
    }
  }

  if (!sheet) {
    errors.push({
      field: 'file',
      message: `No boundary sheet found. Expected one of: ${sheetNames.join(', ')}. Got sheets in this file: ${workbook.SheetNames.join(', ')}.`,
      code: 'WRONG_SHEET',
    });
    return { data: [], hierarchyLevels: [], validation: { valid: false, errors, warnings } };
  }

  const jsonData = XLSX.utils.sheet_to_json<Record<string, unknown>>(sheet);

  // Track seen boundary types for hierarchy
  const seenTypes = new Set<string>();
  // The sheet rows each code is on. boundary-service keeps one boundary per code, so a repeated
  // code would become one boundary, named by whichever row's label was written last (#2456).
  const rowsByCode = new Map<string, number[]>();

  jsonData.forEach((row, index) => {
    const code = String(row['code'] || row['Code'] || row['boundaryCode'] || '').trim();
    const name = String(row['name'] || row['Name'] || row['boundaryName'] || '').trim();
    const boundaryType = String(row['boundaryType'] || row['BoundaryType'] || row['type'] || '').trim();
    const parentCode = String(row['parentCode'] || row['ParentCode'] || row['parent'] || '').trim() || undefined;

    // Parse coordinates — keep 0.0 as a legit value (Equator / Greenwich).
    const latRaw = row['latitude'] ?? row['Latitude'];
    const lngRaw = row['longitude'] ?? row['Longitude'];
    const latNum = latRaw == null || latRaw === '' ? NaN : parseFloat(String(latRaw));
    const lngNum = lngRaw == null || lngRaw === '' ? NaN : parseFloat(String(lngRaw));
    const latitude = Number.isFinite(latNum) ? latNum : undefined;
    const longitude = Number.isFinite(lngNum) ? lngNum : undefined;

    if (!code) {
      errors.push({
        row: index + 2,
        field: 'code',
        message: 'Boundary code is required',
        code: 'REQUIRED_FIELD',
      });
      return;
    }
    // Blank rows aren't in jsonData, so the sheet's own row number comes from xlsx.
    const sheetRow = ((row as { __rowNum__?: number }).__rowNum__ ?? index + 1) + 1;
    rowsByCode.set(code, [...(rowsByCode.get(code) ?? []), sheetRow]);

    if (!name) {
      errors.push({
        row: index + 2,
        field: 'name',
        message: 'Boundary name is required',
        code: 'REQUIRED_FIELD',
      });
      return;
    }

    if (!boundaryType) {
      errors.push({
        row: index + 2,
        field: 'boundaryType',
        message: 'Boundary type is required',
        code: 'REQUIRED_FIELD',
      });
      return;
    }

    // Track hierarchy levels in order of appearance
    if (!seenTypes.has(boundaryType)) {
      seenTypes.add(boundaryType);
      hierarchyLevels.push(boundaryType);
    }

    boundaries.push({
      code,
      name,
      boundaryType,
      parentCode,
      latitude,
      longitude,
      row: sheetRow,
    });
  });

  for (const [code, rows] of rowsByCode) {
    if (rows.length < 2) continue;
    errors.push({
      row: rows[0],
      rows,
      field: 'code',
      value: code,
      message: `The code "${code}" is used on rows ${rows.join(', ')}. Each boundary needs its own code.`,
      code: 'DUPLICATE_CODE',
    });
  }

  return {
    data: boundaries,
    hierarchyLevels,
    validation: {
      valid: errors.length === 0,
      errors,
      warnings,
    },
  };
}

// ============================================
// Department Excel Parser
// ============================================

export function parseDepartmentExcel(workbook: XLSX.WorkBook): {
  data: DepartmentExcelRow[];
  validation: ValidationResult;
} {
  const errors: ValidationError[] = [];
  const warnings: ValidationWarning[] = [];
  const departments: DepartmentExcelRow[] = [];

  const sheetNames = ['Department', 'Departments', 'DepartmentMaster', 'department'];
  let sheet: XLSX.WorkSheet | undefined;

  for (const name of sheetNames) {
    if (workbook.Sheets[name]) {
      sheet = workbook.Sheets[name];
      break;
    }
  }

  if (!sheet) {
    errors.push({
      field: 'file',
      message: `No department sheet found. Expected one of: Department, Departments, DepartmentMaster, department. Got sheets in this file: ${workbook.SheetNames.join(', ')}.`,
      code: 'WRONG_SHEET',
    });
    return { data: [], validation: { valid: false, errors, warnings } };
  }

  const jsonData = XLSX.utils.sheet_to_json<Record<string, unknown>>(sheet);

  jsonData.forEach((row, index) => {
    // Blank rows aren't in jsonData, so the sheet's own row number comes from xlsx.
    const sheetRow = ((row as { __rowNum__?: number }).__rowNum__ ?? index + 1) + 1;
    const code = String(row['code'] || row['Code'] || row['departmentCode'] || '').trim();
    const name = String(row['name'] || row['Name'] || row['departmentName'] || '').trim();
    // Use ?? not || — when LibreOffice / Google Sheets renders a `FALSE`
    // cell as the JS boolean `false`, `||` treats it as falsy and falls
    // through to the default `'true'`, flipping every deactivated row to
    // active. ?? only short-circuits on null/undefined (closes
    // egovernments/CCRS#472 — bulk-import boolean parsing).
    const rawActive = row['active'] ?? row['Active'] ?? row['isActive'] ?? 'true';
    const activeStr = String(rawActive).trim().toLowerCase();
    const active = activeStr === 'true' || activeStr === 'yes' || activeStr === '1';

    if (!code) {
      errors.push({
        row: sheetRow,
        field: 'code',
        message: 'Department code is required',
        code: 'REQUIRED_FIELD',
      });
      return;
    }

    if (!name) {
      errors.push({
        row: sheetRow,
        field: 'name',
        message: 'Department name is required',
        code: 'REQUIRED_FIELD',
      });
      return;
    }

    departments.push({ code, name, active, row: sheetRow });
  });

  return {
    data: departments,
    validation: {
      valid: errors.length === 0,
      errors,
      warnings,
    },
  };
}

// ============================================
// Designation Excel Parser
// ============================================

export function parseDesignationExcel(workbook: XLSX.WorkBook): {
  data: DesignationExcelRow[];
  validation: ValidationResult;
} {
  const errors: ValidationError[] = [];
  const warnings: ValidationWarning[] = [];
  const designations: DesignationExcelRow[] = [];

  const sheetNames = ['Designation', 'Designations', 'DesignationMaster', 'designation'];
  let sheet: XLSX.WorkSheet | undefined;

  for (const name of sheetNames) {
    if (workbook.Sheets[name]) {
      sheet = workbook.Sheets[name];
      break;
    }
  }

  if (!sheet) {
    errors.push({
      field: 'file',
      message: `No designation sheet found. Expected one of: Designation, Designations, DesignationMaster, designation. Got sheets in this file: ${workbook.SheetNames.join(', ')}.`,
      code: 'WRONG_SHEET',
    });
    return { data: [], validation: { valid: false, errors, warnings } };
  }

  const jsonData = XLSX.utils.sheet_to_json<Record<string, unknown>>(sheet);

  jsonData.forEach((row, index) => {
    // Blank rows aren't in jsonData, so the sheet's own row number comes from xlsx.
    const sheetRow = ((row as { __rowNum__?: number }).__rowNum__ ?? index + 1) + 1;
    const code = String(row['code'] || row['Code'] || row['designationCode'] || '').trim();
    const name = String(row['name'] || row['Name'] || row['designationName'] || '').trim();
    const description = String(row['description'] || row['Description'] || '').trim() || name;
    const deptRaw = String(row['department'] || row['Department'] || '').trim();
    const department = deptRaw ? deptRaw.split(',').map(s => s.trim()).filter(Boolean) : undefined;
    // Use ?? — see Department parser note for the FALSE-coalescing bug.
    const rawActive = row['active'] ?? row['Active'] ?? row['isActive'] ?? 'true';
    const activeStr = String(rawActive).trim().toLowerCase();
    const active = activeStr === 'true' || activeStr === 'yes' || activeStr === '1';

    if (!code) {
      errors.push({
        row: sheetRow,
        field: 'code',
        message: 'Designation code is required',
        code: 'REQUIRED_FIELD',
      });
      return;
    }

    if (!name) {
      errors.push({
        row: sheetRow,
        field: 'name',
        message: 'Designation name is required',
        code: 'REQUIRED_FIELD',
      });
      return;
    }

    designations.push({ code, name, description, department, active, row: sheetRow });
  });

  return {
    data: designations,
    validation: {
      valid: errors.length === 0,
      errors,
      warnings,
    },
  };
}

// ============================================
// Complaint Type Excel Parser
// ============================================

export function parseComplaintTypeExcel(workbook: XLSX.WorkBook): {
  data: ComplaintTypeExcelRow[];
  validation: ValidationResult;
} {
  const errors: ValidationError[] = [];
  const warnings: ValidationWarning[] = [];
  const complaintTypes: ComplaintTypeExcelRow[] = [];

  const sheetNames = ['ComplaintType', 'ComplaintTypes', 'ServiceDefs', 'servicedefs', 'PGR'];
  let sheet: XLSX.WorkSheet | undefined;

  for (const name of sheetNames) {
    if (workbook.Sheets[name]) {
      sheet = workbook.Sheets[name];
      break;
    }
  }

  if (!sheet) {
    errors.push({
      field: 'file',
      message: `No complainttype sheet found. Expected one of: ComplaintType, ComplaintTypes, ServiceDefs, servicedefs, PGR. Got sheets in this file: ${workbook.SheetNames.join(', ')}.`,
      code: 'WRONG_SHEET',
    });
    return { data: [], validation: { valid: false, errors, warnings } };
  }

  const jsonData = XLSX.utils.sheet_to_json<Record<string, unknown>>(sheet);



  jsonData.forEach((row, index) => {
    // Operator-friendly format: "Complaint Type*" (menu group) +
    // "Complaint sub type*" (the service) — same vocabulary as the county
    // tracker sheets. serviceCode/menuPath are DERIVED; explicit columns
    // (legacy template files) still win when present.
    const groupName = String(
      row['Complaint Type*'] || row['Complaint Type'] || row['menuName'] || row['MenuName'] || ''
    ).trim();
    const subTypeName = String(
      row['Complaint sub type*'] || row['Complaint sub type'] || ''
    ).trim();
    const name =
      String(row['name'] || row['Name'] || row['serviceName'] || row['ServiceName'] || '').trim() ||
      subTypeName;
    const serviceCode =
      String(row['serviceCode'] || row['ServiceCode'] || row['code'] || '').trim() ||
      (groupName && name ? toPascal(`${groupName} ${name}`) : '');
    const menuPath =
      String(row['menuPath'] || row['MenuPath'] || row['Menu Path'] || '').trim() ||
      (groupName ? toPascal(groupName) : 'Complaint');
    const keywordsRaw = String(row['keywords'] || row['Keywords'] || row['Search Words (comma separated)'] || '').trim();
    const keywords = keywordsRaw || name.toLowerCase().replace(/\s+/g, ',');
    const department = String(row['department'] || row['Department'] || row['Department Name*'] || '').trim();
    const slaHours = parseInt(String(row['slaHours'] || row['SlaHours'] || row['sla'] || '24'), 10) || 24;
    // Use ?? — see Department parser note for the FALSE-coalescing bug.
    const rawActive = row['active'] ?? row['Active'] ?? row['isActive'] ?? 'true';
    const activeStr = String(rawActive).trim().toLowerCase();
    const active = activeStr === 'true' || activeStr === 'yes' || activeStr === '1';

    if (!serviceCode) {
      errors.push({
        row: index + 2,
        field: 'serviceCode',
        message:
          'Could not determine the service code — fill "Complaint Type*" + "Complaint sub type*" (or a legacy serviceCode column)',
        code: 'REQUIRED_FIELD',
      });
      return;
    }

    if (!name) {
      errors.push({
        row: index + 2,
        field: 'name',
        message: '"Complaint sub type*" (the complaint name) is required',
        code: 'REQUIRED_FIELD',
      });
      return;
    }

    if (!department) {
      errors.push({
        row: index + 2,
        field: 'department',
        message: 'Department is required',
        code: 'REQUIRED_FIELD',
      });
      return;
    }

    complaintTypes.push({
      serviceCode,
      name,
      keywords,
      department,
      slaHours,
      active,
      menuPath,
      menuName: groupName || undefined,
    });
  });

  return {
    data: complaintTypes,
    validation: {
      valid: errors.length === 0,
      errors,
      warnings,
    },
  };
}

// ============================================
// Employee Excel Parser
// ============================================

/** A sheet row the parser kept, with its row number in the sheet (the header is row 1). */
export type ParsedEmployeeRow = EmployeeExcelRow & { row: number };

/**
 * A sheet row the parser couldn't use, with what it read and why. The bulk
 * import lists these in its preview as errors, so no row leaves the sheet
 * unaccounted for (#2800). Every cell is as the sheet has it, a date of birth
 * it refused included, so the preview shows the value a problem is about.
 */
export type RejectedEmployeeRow = ParsedEmployeeRow & { problems: ValidationError[] };

export function parseEmployeeExcel(workbook: XLSX.WorkBook): {
  data: ParsedEmployeeRow[];
  /** Rows left out of `data`, each with its problems (also in validation.errors). */
  rejected: RejectedEmployeeRow[];
  validation: ValidationResult;
} {
  const errors: ValidationError[] = [];
  const warnings: ValidationWarning[] = [];
  const employees: ParsedEmployeeRow[] = [];
  const rejected: RejectedEmployeeRow[] = [];

  const sheetNames = ['Employee', 'Employees', 'EmployeeMaster', 'HRMS', 'employee'];
  let sheet: XLSX.WorkSheet | undefined;

  for (const name of sheetNames) {
    if (workbook.Sheets[name]) {
      sheet = workbook.Sheets[name];
      break;
    }
  }

  if (!sheet) {
    errors.push({
      field: 'file',
      message: `No employee sheet found. Expected one of: Employee, Employees, EmployeeMaster, HRMS, employee. Got sheets in this file: ${workbook.SheetNames.join(', ')}.`,
      code: 'WRONG_SHEET',
    });
    return { data: [], rejected: [], validation: { valid: false, errors, warnings } };
  }

  const jsonData = XLSX.utils.sheet_to_json<Record<string, unknown>>(sheet);

  jsonData.forEach((row, index) => {
    // The row's number as the spreadsheet app shows it. sheet_to_json skips
    // blank rows, so the index alone would miscount after one.
    const rowNum = (row as { __rowNum__?: unknown }).__rowNum__;
    const sheetRow = typeof rowNum === 'number' ? rowNum + 1 : index + 2;
    const employeeCode = String(row['employeeCode'] || row['EmployeeCode'] || row['code'] || '').trim();
    const name = String(row['name'] || row['Name'] || row['employeeName'] || '').trim();
    const userName = String(row['userName'] || row['UserName'] || row['username'] || '').trim();
    const mobileNumber = String(row['mobileNumber'] || row['MobileNumber'] || row['mobile'] || row['phone'] || '').trim();
    const emailId = String(row['emailId'] || row['EmailId'] || row['email'] || '').trim() || undefined;
    const gender = String(row['gender'] || row['Gender'] || '').trim() || undefined;
    const dobRaw = row['dob'] ?? row['DOB'] ?? row['dateOfBirth'];
    const department = String(row['department'] || row['Department'] || '').trim();
    const designation = String(row['designation'] || row['Designation'] || '').trim();
    const roles = String(row['roles'] || row['Roles'] || row['role'] || 'EMPLOYEE').trim();
    const jurisdictions = String(row['jurisdictions'] || row['Jurisdictions'] || row['boundary'] || '').trim();
    // Same three-shape handling as dob below: spreadsheet apps often store
    // typed dates as Excel serial NUMBERS (e.g. 46023 for 2026-01-01).
    // Stringifying a serial and feeding it to `new Date("46023")` parses as
    // the YEAR 46023 → a 16-digit epoch → HRMS rejects with
    // ERR_HRMS_INVALID_DATE_OF_APPOINTMENT. Normalize to ISO here instead.
    const doaRaw = row['dateOfAppointment'] ?? row['DateOfAppointment'] ?? row['doa'];
    let dateOfAppointment: string | undefined;
    if (doaRaw instanceof Date) {
      dateOfAppointment = doaRaw.toISOString().slice(0, 10);
    } else if (typeof doaRaw === 'number') {
      // Excel epoch adjustment to JS epoch ms: (serial - 25569) * 86400 * 1000.
      const jsDate = new Date((doaRaw - 25569) * 86400 * 1000);
      dateOfAppointment = Number.isNaN(jsDate.getTime()) ? undefined : jsDate.toISOString().slice(0, 10);
    } else {
      dateOfAppointment = String(doaRaw ?? '').trim() || undefined;
    }

    // employeeCode is optional: the bulk imports give a blank one the next free
    // EMP_ code (planEmployeeCodes, #2456).

    // What keeps this row out of `data`. Every problem is recorded, not just
    // the first, so one pass over the sheet fixes them all (#2800).
    const problems: ValidationError[] = [];
    const refuse = (problem: Omit<ValidationError, 'row'>) => {
      const error = { row: sheetRow, ...problem };
      errors.push(error);
      problems.push(error);
    };

    if (!name) {
      refuse({ field: 'name', message: 'Employee name is required', code: 'REQUIRED_FIELD' });
    }

    // userName is not used: HRMS makes every employee's username their code
    // (#2456), so the templates no longer have the column and an older sheet's
    // value is ignored.

    if (!mobileNumber) {
      refuse({ field: 'mobileNumber', message: 'Mobile number is required', code: 'REQUIRED_FIELD' });
    } else if (!/^\d{9,10}$/.test(mobileNumber)) {
      // Loosened from `^\d{10}$` so 9-digit MDMS-valid Kenyan numbers
      // (`712345678`) survive parsing. EmployeeBulkImport's tenant-aware
      // validateRow then enforces the per-tenant rule from MDMS, and
      // `normalizeMobileForHrms` pads to 10 before HRMS submission.
      // Advisory: the row is kept, for the tenant's own rule to decide.
      errors.push({
        row: sheetRow,
        field: 'mobileNumber',
        value: mobileNumber,
        message: 'Mobile number must be 9 or 10 digits',
        code: 'INVALID_FORMAT',
      });
    }

    if (!department) {
      refuse({ field: 'department', message: 'Department is required', code: 'REQUIRED_FIELD' });
    }

    if (!designation) {
      refuse({ field: 'designation', message: 'Designation is required', code: 'REQUIRED_FIELD' });
    }

    // Date of birth is OPTIONAL (egovernments/CCRS#1949). A blank cell parses
    // to `undefined` and the row is still imported — egov-hrms guards every DOB
    // rule with a null check, and the Employee edit screen has always allowed
    // clearing it. A cell that IS filled keeps every format and range check
    // below, and a malformed one still keeps the row out.
    let dob: string | undefined;
    // A cell holding only whitespace is a blank cell, not a bad date.
    const dobIsBlank =
      dobRaw === undefined || dobRaw === null || (!(dobRaw instanceof Date) && String(dobRaw).trim() === '');

    if (!dobIsBlank) {
      let parts: [number, number, number] | null = null;

      if (dobRaw instanceof Date) {
        parts = [dobRaw.getUTCFullYear(), dobRaw.getUTCMonth() + 1, dobRaw.getUTCDate()];
      } else if (typeof dobRaw === 'number') {
        // Excel epoch adjustment to JS epoch ms: (serial - 25569) * 86400 * 1000.
        const jsDate = new Date((dobRaw - 25569) * 86400 * 1000);
        if (Number.isNaN(jsDate.getTime())) {
          refuse({
            field: 'dob',
            value: String(dobRaw),
            message: 'Date of birth is not a valid Excel date serial',
            code: 'INVALID_FORMAT',
          });
        } else {
          parts = [jsDate.getUTCFullYear(), jsDate.getUTCMonth() + 1, jsDate.getUTCDate()];
        }
      } else {
        const dobStr = String(dobRaw).trim();
        const match = /^(\d{4})-(\d{2})-(\d{2})$/.exec(dobStr);
        if (match) {
          parts = [Number(match[1]), Number(match[2]), Number(match[3])];
        } else {
          refuse({
            field: 'dob',
            value: dobStr,
            message: 'Date of birth must be ISO format YYYY-MM-DD',
            code: 'INVALID_FORMAT',
          });
        }
      }

      if (parts) {
        const [dobYear, dobMonth, dobDay] = parts;
        const iso = `${dobYear}-${String(dobMonth).padStart(2, '0')}-${String(dobDay).padStart(2, '0')}`;
        const maxYear = new Date().getFullYear() - 18;
        if (dobYear < 1920 || dobYear > maxYear) {
          refuse({
            field: 'dob',
            value: iso,
            message: `Date of birth year must be between 1920 and ${maxYear} (employee must be at least 18)`,
            code: 'INVALID_FORMAT',
          });
        } else {
          dob = iso;
        }
      }
    }

    if (problems.length > 0) {
      const dobRefused = problems.find((problem) => problem.field === 'dob')?.value;
      rejected.push({
        row: sheetRow,
        employeeCode,
        name,
        userName,
        mobileNumber,
        emailId,
        gender,
        dob: dob ?? dobRefused,
        department,
        designation,
        roles,
        jurisdictions,
        dateOfAppointment,
        problems,
      });
      return;
    }

    if (!jurisdictions) {
      warnings.push({
        row: sheetRow,
        field: 'jurisdictions',
        message: 'No jurisdictions specified - employee may not have access to any areas',
      });
    }

    employees.push({
      row: sheetRow,
      employeeCode,
      name,
      userName,
      mobileNumber,
      emailId,
      gender,
      dob,
      department,
      designation,
      roles,
      jurisdictions,
      dateOfAppointment,
    });
  });

  return {
    data: employees,
    rejected,
    validation: {
      valid: errors.length === 0,
      errors,
      warnings,
    },
  };
}

// ============================================
// Complaint Hierarchy (configurable N-level) Parser
// ============================================

/**
 * The template's department column. It takes a department's code or its name; the headers older
 * templates used are still read.
 */
export const COMPLAINT_DEPARTMENT_HEADER = 'Department (code or name)*';
const DEPARTMENT_HEADERS = [COMPLAINT_DEPARTMENT_HEADER, 'Department (code or name)', 'Department Name*', 'Department Name', 'department', 'Department'];

/**
 * A PascalCase code from a display name, punctuation stripped: codes feed MDMS
 * uniqueIdentifiers and localization keys, where & / ' and the like break
 * lookups. "Street lights / not working" gives StreetLightsNotWorking. Mirrors
 * nameToPascalCode in digit-mcp/src/utils/xlsx-reader.ts; the Complaints step
 * uses it too, so types built by hand and from a sheet get the same codes.
 */
export const toPascal = (s: string): string =>
  words(s.replace(/[&/'’().,]+/g, ' '))
    .map((w) => w.charAt(0).toUpperCase() + w.slice(1).toLowerCase())
    .join('');

/** Split on whitespace, underscore and hyphen; shared by toPascal and levelLabel. */
const words = (s: string): string[] => s.split(/[\s_-]+/).filter(Boolean);

/** Display labels of the two levels the typed-in Complaints step creates; the sheet route uses the same captions. */
export const KNOWN_LEVEL_LABELS: Record<string, string> = {
  COMPLAINT_TYPE: 'Complaint Category',
  SUB_TYPE: 'Complaint Subcategory',
};

// Short all-caps words that are ordinary words, not acronyms.
const PLAIN_SHORT_WORDS = new Set(['SUB', 'NO', 'OF', 'AND', 'THE', 'TO', 'BY', 'IN', 'ON', 'FOR', 'ARE', 'NEW', 'OLD']);

/**
 * A readable label from a level code, for a hierarchy definition's
 * `levels[].label`: AUTHORITY_TYPE gives "Authority Type". digit-ui shows it
 * when the level has no localized name, so a raw code there reads as a bug.
 * The two levels the Complaints step creates keep its captions; camelCase is
 * split ("subType" gives "Sub Type") and all-caps words of up to 3 letters are
 * kept as acronyms (ULB_TYPE gives "ULB Type").
 */
export const levelLabel = (code: string): string =>
  KNOWN_LEVEL_LABELS[code] ??
  words(code.replace(/([a-z])([A-Z])/g, '$1 $2'))
    .map((w) =>
      /^[A-Z]{1,3}$/.test(w) && !PLAIN_SHORT_WORDS.has(w) ? w : w.charAt(0).toUpperCase() + w.slice(1).toLowerCase(),
    )
    .join(' ');

// One row of the single 2-master ComplaintHierarchy adjacency list. Interior
// nodes and leaves share this shape; LEAF rows ALSO carry the leaf fields
// (department/departments/slaHours/keywords). `menuPath` is gone — grouping is
// carried by `parentCode` / the parent node's name.
export interface ComplaintHierarchyRow {
  hierarchyType: string;
  levelCode: string;
  code: string;
  name: string;
  parentCode: string | null;
  order: number;
  active: boolean;
  path: string;
  /** Leaf-only: set on rows at the leaf (isLeafServiceCode) level. */
  isLeaf?: boolean;
  department?: string;
  departments?: string[];
  slaHours?: number;
  keywords?: string;
}

// Back-compat alias — older imports referenced ClassificationNodeRow.
export type ClassificationNodeRow = ComplaintHierarchyRow;

export interface ComplaintHierarchyParseResult {
  /** Every node in the hierarchy: interior classification nodes AND leaves. */
  nodes: ComplaintHierarchyRow[];
  /** Convenience view — just the leaf rows (nodes where isLeaf === true). */
  leaves: ComplaintHierarchyRow[];
  validation: ValidationResult;
}

/**
 * Parse an uploaded complaint-hierarchy workbook against the operator-defined
 * levels. One column per level (top→leaf) plus leaf attribute columns. Produces
 * ONE de-duped node array for the single ComplaintHierarchy master: interior
 * cells become interior nodes; each leaf row becomes a leaf node carrying the
 * leaf fields (department/slaHours/keywords). Codes are PascalCase of the cell
 * text (matching the rest of the loader stack); a leaf's `parentCode` points at
 * its immediate (sector) node so the citizen renderer can group leaves by it.
 */
export function parseComplaintHierarchyExcel(
  workbook: XLSX.WorkBook,
  hierarchyType: string,
  levelCodes: string[],
  {
    departments: choices,
    t = englishT,
  }: {
    /**
     * The workspace's departments. Given, each department cell must name one of them, by code or
     * by name, and is saved as its code; a value that matches none is an error on its row.
     */
    departments?: DepartmentChoice[];
    t?: OnboardingT;
  } = {}
): ComplaintHierarchyParseResult {
  const levels = levelCodes.filter((l) => l && l.trim());
  const leafIdx = levels.length - 1;
  const errors: ValidationError[] = [];
  const warnings: ValidationWarning[] = [];

  const sheetName =
    ['ComplaintHierarchy', 'Complaint Hierarchy', 'ComplaintType', 'PGR'].find(
      (n) => workbook.Sheets[n]
    ) || workbook.SheetNames[0];
  const sheet = sheetName ? workbook.Sheets[sheetName] : undefined;
  if (!sheet) {
    return {
      nodes: [],
      leaves: [],
      validation: {
        valid: false,
        errors: [{ row: 0, field: 'sheet', message: 'No sheet found in workbook', code: 'NO_SHEET' }],
        warnings,
      },
    };
  }
  const json = XLSX.utils.sheet_to_json<Record<string, unknown>>(sheet, { defval: '' });

  const cell = (row: Record<string, unknown>, ...keys: string[]): string => {
    for (const k of keys) {
      const v = row[k];
      if (v !== undefined && v !== null && String(v).trim() !== '') return String(v).trim();
    }
    return '';
  };

  // ONE map for the whole hierarchy: interior nodes AND leaves share it, so the
  // output is the single adjacency list the ComplaintHierarchy master expects.
  const nodeMap = new Map<string, ComplaintHierarchyRow>();
  const seen = new Set<string>();

  json.forEach((row, idx) => {
    const rowNo = idx + 2;
    const pathVals = levels.map((lc) => cell(row, lc, lc.replace(/_/g, ' ')));
    if (pathVals.every((v) => !v)) return; // blank row
    const missing = levels.filter((_, i) => !pathVals[i]);
    if (missing.length) {
      errors.push({ row: rowNo, field: missing.join(','), message: `Row ${rowNo}: missing ${missing.join(', ')}`, code: 'MISSING_LEVEL' });
      return;
    }

    let parentCode: string | null = null;
    const codeChain: string[] = [];
    for (let i = 0; i < leafIdx; i++) {
      const name = pathVals[i];
      // Scope each non-leaf code by its parent so the SAME label under
      // different ancestors (e.g. "Complaint" under both IGE and IGSAE) yields
      // DISTINCT node codes. Without this they collapse into one node and
      // collide on MDMS's (hierarchyType, code) uniqueIdentifier, mis-parenting
      // one authority's subtree under another.
      const code: string = parentCode ? `${parentCode}_${toPascal(name)}` : toPascal(name);
      codeChain.push(code);
      const key = code; // globally unique within the hierarchy now
      if (!nodeMap.has(key)) {
        nodeMap.set(key, {
          hierarchyType,
          levelCode: levels[i],
          code,
          name,
          parentCode,
          order: nodeMap.size + 1,
          active: true,
          path: codeChain.join('.'),
        });
      }
      parentCode = code;
    }
    const sectorCode = parentCode || '';

    const leafName = pathVals[leafIdx];
    // The leaf's code IS the serviceCode stored verbatim on a complaint.
    const serviceCode = toPascal(`${leafIdx > 0 ? pathVals[leafIdx - 1] + ' ' : ''}${leafName}`);
    if (seen.has(serviceCode)) {
      warnings.push({ row: rowNo, field: 'serviceCode', message: `Row ${rowNo}: duplicate ${serviceCode} skipped`, code: 'DUP' });
      return;
    }
    seen.add(serviceCode);
    // ── MULTI-DEPT (revertible) ──────────────────────────────────────────────
    //  The department cell may be a comma-separated list (one complaint type → many
    //  departments). department = first (primary); departments[] = all (trimmed,
    //  de-duped). REVERT: keep only the first value and remove the `departments,`
    //  line from the nodeMap.set() below.
    const departmentRaw = cell(row, ...DEPARTMENT_HEADERS);
    const typed = [...new Set(departmentRaw.split(',').map((s) => s.trim()).filter(Boolean))];
    // ── end MULTI-DEPT ───────────────────────────────────────────────────────
    // Each value is a department's code or name, saved as its code. A blank cell or a value
    // that matches no department stops the whole sheet: it used to be saved as typed (or as
    // 'NA'), which no GRO can ever cover, so the workspace could not finish setup (#2806).
    const departments: string[] = [];
    if (typed.length === 0) {
      errors.push({ row: rowNo, field: 'department', message: noDepartmentMessage(rowNo, t), code: 'NO_DEPT' });
    } else if (!choices) {
      departments.push(...typed);
    } else {
      // The whole cell first, so a name with a comma in it ("Roads, Bridges and Drains") is one
      // department; it is read as a list only when the whole cell names none.
      const whole = matchDepartment(departmentRaw, rowNo, choices, t);
      const splitUp = !whole.ok && !whole.ambiguous && departmentRaw.includes(',');
      const matches = splitUp
        ? typed.map((value) => [value, matchDepartment(value, rowNo, choices, t)] as const)
        : [[departmentRaw, whole] as const];
      for (const [value, match] of matches) {
        if (match.ok) {
          if (!departments.includes(match.code)) departments.push(match.code);
        } else {
          errors.push({ row: rowNo, field: 'department', message: match.message, code: 'UNKNOWN_DEPT', value });
        }
      }
    }
    const department = departments[0] || '';
    const slaHours = parseInt(cell(row, 'Resolution Time (Hours)*', 'Resolution Time (Hours)', 'slaHours', 'sla') || '24', 10) || 24;
    const keywords = cell(row, 'Search Words*', 'Search Words (comma separated)*', 'Search Words', 'keywords');

    // Leaf row: a node at the leaf level carrying the leaf fields. Lives in the
    // SAME node array as the interior nodes (single-master adjacency list).
    nodeMap.set(serviceCode, {
      hierarchyType,
      levelCode: levels[leafIdx],
      code: serviceCode,
      name: leafName,
      parentCode: sectorCode || null,
      order: nodeMap.size + 1,
      active: true,
      path: [...codeChain, serviceCode].join('.'),
      isLeaf: true,
      department,
      departments, // ── MULTI-DEPT (revertible): remove this line to revert ──
      slaHours,
      keywords,
    });
  });

  const nodes = Array.from(nodeMap.values());
  return {
    nodes,
    leaves: nodes.filter((n) => n.isLeaf),
    validation: { valid: errors.length === 0, errors, warnings },
  };
}
