import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { Employee, MdmsRecord } from '@/api/types';
import ComplaintsStep from './ComplaintsStep';
import { loadComplaints, removeSheetComplaints, type LoadedComplaints } from './complaints/complaintsApi';
import { listMasters } from './departments/mastersApi';
import { listEmployees } from './employees/employeesApi';
import { MessageError } from './i18n';

const app = { state: { tenant: 'acme', completedPhases: [] as number[] }, completePhase: vi.fn(async () => true) };
vi.mock('@/App', () => ({ useApp: () => app }));

vi.mock('./complaints/complaintsApi', async (importOriginal) => ({
  ...(await importOriginal<typeof import('./complaints/complaintsApi')>()),
  loadComplaints: vi.fn(),
  removeSheetComplaints: vi.fn(async () => undefined),
}));
vi.mock('./departments/mastersApi', async (importOriginal) => ({
  ...(await importOriginal<typeof import('./departments/mastersApi')>()),
  listMasters: vi.fn(),
}));
vi.mock('./employees/employeesApi', async (importOriginal) => ({
  ...(await importOriginal<typeof import('./employees/employeesApi')>()),
  listEmployees: vi.fn(),
}));

const department = (code: string, name: string, over: Partial<MdmsRecord> = {}, data: Record<string, unknown> = {}): MdmsRecord => ({
  id: code,
  tenantId: 'acme',
  schemaCode: 'common-masters.Department',
  uniqueIdentifier: code,
  data: { code, name, active: true, ...data },
  isActive: true,
  ...over,
});

const gro = (dept: string) =>
  ({
    code: 'S001',
    isActive: true,
    user: { active: true, roles: [{ code: 'GRO', tenantId: 'acme' }] },
    assignments: [{ department: dept, isCurrentAssignment: true }],
  }) as unknown as Employee;

/** E002, a GRO whose one assignment is in ROADS. */
const e002 = {
  code: 'E002',
  tenantId: 'acme',
  user: { name: 'E002', active: true, roles: [{ code: 'GRO', tenantId: 'acme' }] },
  assignments: [{ department: 'ROADS', designation: 'GRO_OFF', isCurrentAssignment: true }],
} as unknown as Employee;

const potholes: LoadedComplaints = {
  editable: true,
  hasDefinition: true,
  records: [],
  draft: { slaHours: 72, types: [{ code: 'Potholes', name: 'Potholes', department: 'ROADS', subtypes: [] }] },
};

// C-5: three levels, one row whose department was typed as the name.
const stuckSheet: LoadedComplaints = {
  editable: false,
  leafCount: 1,
  levels: ['SERVICE', 'COMPLAINT_TYPE', 'SUB_TYPE'],
  routes: [{ name: 'Uncollected waste', department: 'Sanitation Services' }],
};

const load = vi.mocked(loadComplaints);

beforeEach(() => {
  vi.clearAllMocks();
  window.localStorage.clear();
});

const renderStep = () =>
  render(
    <MemoryRouter>
      <ComplaintsStep />
    </MemoryRouter>,
  );

describe('ComplaintsStep: a spreadsheet hierarchy that blocks Finish (#2806)', () => {
  beforeEach(() => {
    vi.mocked(listMasters).mockResolvedValue([department('SANIT', 'Sanitation Services'), department('ROADS', 'Roads')]);
    vi.mocked(listEmployees).mockResolvedValue({ active: [gro('SANIT')], codes: ['S001'] });
  });

  it('names the unknown department and its category, not a missing GRO', async () => {
    load.mockResolvedValue(stuckSheet);
    renderStep();

    const notice = await screen.findByTestId('complaints-unknown-department');
    expect(notice.textContent).toContain(
      'Some complaint categories go to a department this workspace doesn’t have: Uncollected waste (“Sanitation Services”).',
    );
    expect(notice.textContent).toContain('Use “Remove and upload again”');
    expect(screen.queryByTestId('complaints-no-gro')).toBeNull();
    expect(screen.getByRole('button', { name: 'Finish setup' })).toBeDisabled();
  });

  it('names the categories a department without a GRO holds up', async () => {
    load.mockResolvedValue({ ...stuckSheet, routes: [{ name: 'Pothole', department: 'ROADS' }, { name: 'Broken kerb', department: 'ROADS' }] });
    renderStep();

    const notice = await screen.findByTestId('complaints-no-gro');
    expect(notice.textContent).toContain('No one can assign complaints for Roads.');
    expect(notice.textContent).toContain('Complaint categories affected: Pothole, Broken kerb.');
    expect(screen.queryByTestId('complaints-unknown-department')).toBeNull();
  });

  it('removes the sheet after a confirm and opens the upload again', async () => {
    load.mockResolvedValueOnce(stuckSheet).mockResolvedValue({
      editable: true,
      draft: { types: [], slaHours: 72 },
      records: [],
      hasDefinition: false,
    });
    renderStep();

    fireEvent.click(await screen.findByTestId('complaints-remove-sheet'));
    expect(removeSheetComplaints).not.toHaveBeenCalled();
    expect(await screen.findByText('Remove the complaint categories from the spreadsheet?')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'Delete' }));

    await waitFor(() => expect(removeSheetComplaints).toHaveBeenCalledWith('acme'));
    expect(await screen.findByTestId('complaint-hierarchy-setup')).toBeTruthy();
  });

  it('says why when the remove is refused, and stays on the sheet', async () => {
    vi.mocked(removeSheetComplaints).mockRejectedValueOnce(
      new MessageError(
        'complaints.remove_sheet_shared',
        'These complaint categories can’t be removed here: the cities in this workspace (%{cities}) use them too, and complaints there would stop working.',
        { cities: 'ke.nairobi' },
      ),
    );
    load.mockResolvedValue(stuckSheet);
    renderStep();

    fireEvent.click(await screen.findByTestId('complaints-remove-sheet'));
    fireEvent.click(await screen.findByRole('button', { name: 'Delete' }));

    expect(await screen.findByText(/the cities in this workspace \(ke\.nairobi\) use them too/)).toBeTruthy();
    expect(screen.queryByTestId('complaint-hierarchy-setup')).toBeNull();
    expect(load).toHaveBeenCalledTimes(1);
  });

  it('tells a hand-built category with an unknown department to pick one from the list (C-3)', async () => {
    load.mockResolvedValue({
      editable: true,
      draft: { types: [{ code: 'Garbage', name: 'Garbage', department: 'Sanitation Services', subtypes: [] }], slaHours: 72 },
      records: [],
      hasDefinition: true,
    });
    renderStep();

    const notice = await screen.findByTestId('complaints-unknown-department');
    expect(notice.textContent).toContain('Garbage (“Sanitation Services”)');
    expect(notice.textContent).toContain('Edit each one and pick its department from the list.');
    expect(screen.getByRole('button', { name: 'Finish setup' })).toBeDisabled();
  });
});

describe('ComplaintsStep with a removed department (#2797)', () => {
  beforeEach(() => {
    load.mockResolvedValue(potholes);
    vi.mocked(listEmployees).mockResolvedValue({ active: [e002], codes: ['E002'] });
  });

  it('names what still uses it and keeps Finish setup off', async () => {
    vi.mocked(listMasters).mockResolvedValue([department('WATER', 'Water'), department('ROADS', 'Roads', { isActive: false })]);
    renderStep();
    expect(
      await screen.findByText(
        /Setup can’t finish yet\. A department that was removed, Roads \(ROADS\), is still used by 1 employee \(E002\) and 1 complaint category \(Potholes\)\./,
      ),
    ).toBeTruthy();
    expect(screen.getByText(/add it again in Departments with the same code/)).toBeTruthy();
    expect(screen.queryByTestId('complaints-unknown-department')).toBeNull();
    expect(screen.getByRole('button', { name: 'Finish setup' })).toHaveProperty('disabled', true);
    expect(screen.getByText('Fix the removed department above to finish.')).toBeTruthy();
  });

  it('calls a category on a code no department record has unknown, not removed (#2806)', async () => {
    // No ROADS record at all, removed or live: the category gets the unknown-department notice; E002's
    // assignment, which HRMS still refuses, stays in the removed-department one.
    vi.mocked(listMasters).mockResolvedValue([department('WATER', 'Water')]);
    renderStep();
    const unknown = await screen.findByTestId('complaints-unknown-department');
    expect(unknown.textContent).toContain('Potholes (“ROADS”)');
    expect(screen.getByText(/A department that was removed, ROADS, is still used by 1 employee \(E002\)\./)).toBeTruthy();
    expect(screen.queryByText(/complaint category \(Potholes\)/)).toBeNull();
    expect(screen.getByRole('button', { name: 'Finish setup' })).toHaveProperty('disabled', true);
    expect(screen.getByText('Fix the removed department above to finish.')).toBeTruthy();
  });

  it('names a removed department by its name, with the code adding it back needs', async () => {
    vi.mocked(listMasters).mockResolvedValue([department('WATER', 'Water'), department('ROADS', 'Roads and Highways', { isActive: false })]);
    renderStep();
    expect(await screen.findByText(/A department that was removed, Roads and Highways \(ROADS\), is still used by/)).toBeTruthy();
    expect(screen.getByText('Handled by Roads and Highways')).toBeTruthy();
    expect(listMasters).toHaveBeenCalledWith('acme', 'department', { includeRemoved: true });
  });

  it('counts a department off by its own active flag as removed, as the server does', async () => {
    vi.mocked(listMasters).mockResolvedValue([department('ROADS', 'Roads', {}, { active: false })]);
    renderStep();
    expect(await screen.findByText(/A department that was removed, Roads \(ROADS\), is still used by/)).toBeTruthy();
    expect(screen.getByRole('button', { name: 'Finish setup' })).toHaveProperty('disabled', true);
  });

  it('shows only the removed-department notice, not a GRO notice it would contradict', async () => {
    vi.mocked(listMasters).mockResolvedValue([department('WATER', 'Water'), department('ROADS', 'Roads', { isActive: false })]);
    vi.mocked(listEmployees).mockResolvedValue({ active: [], codes: [] });
    renderStep();
    expect(await screen.findByText(/A department that was removed, Roads \(ROADS\), is still used by 1 complaint category \(Potholes\)\./)).toBeTruthy();
    expect(screen.queryByText(/No one can assign complaints for/)).toBeNull();
  });

  it('skips the founder, as the server does', async () => {
    const founder = {
      ...e002,
      code: 'EMP_0001',
      assignments: [{ department: 'ONBOARDING_ADMIN', designation: 'ONBOARDING_FOUNDER', isCurrentAssignment: true }],
    } as unknown as Employee;
    vi.mocked(listMasters).mockResolvedValue([department('ROADS', 'Roads'), department('ONBOARDING_ADMIN', 'Administration', { isActive: false })]);
    vi.mocked(listEmployees).mockResolvedValue({ active: [e002, founder], codes: ['E002', 'EMP_0001'] });
    renderStep();
    expect(await screen.findByText('Handled by Roads')).toBeTruthy();
    expect(screen.queryByText(/A department that was removed/)).toBeNull();
    expect(screen.getByRole('button', { name: 'Finish setup' })).toHaveProperty('disabled', false);
  });

  it('points a spreadsheet setup at Departments, not at categories on this page', async () => {
    vi.mocked(loadComplaints).mockResolvedValue({
      editable: false,
      leafCount: 1,
      levels: ['MAIN', 'SUB'],
      routes: [{ name: 'Potholes', department: 'ROADS' }],
    });
    vi.mocked(listMasters).mockResolvedValue([department('ROADS', 'Roads', { isActive: false })]);
    renderStep();
    expect(await screen.findByText(/A department that was removed, Roads \(ROADS\), is still used by/)).toBeTruthy();
    expect(screen.getByText(/Employees can instead be moved to another department in Employees\./)).toBeTruthy();
    expect(screen.queryByText(/categories on this page/)).toBeNull();
    expect(screen.getByRole('button', { name: 'Finish setup' })).toHaveProperty('disabled', true);
  });

  it('finishes normally once the department is back', async () => {
    vi.mocked(listMasters).mockResolvedValue([department('ROADS', 'Roads')]);
    renderStep();
    expect(await screen.findByText('Handled by Roads')).toBeTruthy();
    expect(screen.queryByText(/A department that was removed/)).toBeNull();
    expect(screen.getByRole('button', { name: 'Finish setup' })).toHaveProperty('disabled', false);
  });
});
