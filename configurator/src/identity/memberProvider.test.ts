import { beforeEach, expect, it, vi } from 'vitest';
import type { DataProvider } from 'ra-core';
import { withIdentityMembers } from './memberProvider';
import { linkMember, removeMember } from './api';
vi.mock('./api', () => ({ linkMember: vi.fn(), removeMember: vi.fn() }));
vi.mock('@/api/client', () => ({ apiClient: { getAuth: () => ({ user: { uuid: 'admin' } }) } }));
vi.mock('@/api/services/hrms', () => ({ hrmsService: { searchEmployees: vi.fn(async () => []) } }));
vi.mock('@/api/onboarding', () => ({ session: vi.fn(async () => ({ authenticated: true })) }));
const row = { id: 'u', uuid: 'u', code: 'E1', tenantId: 'acme', isActive: true, user: { id: 1, uuid: 'u', tenantId: 'acme', userName: 'immutable', emailId: 'fresh@example.org' } };
const base = { getOne: vi.fn(async (): Promise<{ data: Record<string, unknown> }> => ({ data: row })), update: vi.fn(async (_r, p) => ({ data: p.data })), create: vi.fn(async (_r, p) => ({ data: { ...p.data, uuid: 'u', id: 'u' } })) };
beforeEach(() => { vi.clearAllMocks(); base.getOne.mockResolvedValue({ data: row }); });
const provider = () => withIdentityMembers(base as unknown as DataProvider, 'acme');
it('preserves fresh identity identifiers and discards submitted password on edit', async () => {
  await provider().update('employees', { id: 'u', data: { user: { name: 'New description', emailId: 'stale@example.org', userName: 'changed', password: 'do-not-write' } }, previousData: row });
  expect(base.update.mock.calls[0][1].data.user).toEqual({ ...row.user, name: 'New description' });
});
it('routes management creates through HRMS then link, replacing a submitted password', async () => {
  await provider().create('employees', { data: { ...row, user: { ...row.user, password: 'do-not-write' } } });
  const { password } = base.create.mock.calls[0][1].data.user;
  expect(password).not.toBe('do-not-write');
  expect(password).toMatch(/^(?=.*\d)(?=.*[a-z])(?=.*[A-Z])(?=.*[@#$%])[A-Za-z\d@#$%]{8,15}$/);
  expect(linkMember).toHaveBeenCalledWith('acme', 'u', 'fresh@example.org');
});
it('routes edit-form deactivation through both HRMS and BFF removal', async () => {
  await provider().update('employees', { id: 'u', data: { ...row, isActive: false }, previousData: row });
  expect(base.update.mock.calls[0][1].data.isActive).toBe(false);
  expect(removeMember).toHaveBeenCalledWith('acme', 'u');
});
it('sends the status and reason picked on the edit form when deactivating (#2897)', async () => {
  base.getOne.mockResolvedValue({ data: { ...row, employeeStatus: 'EMPLOYED', deactivationDetails: [] } });
  const picked = [{ reasonForDeactivation: 'ORDERBYCOMMISSIONER', effectiveFrom: 1 }];
  await provider().update('employees', {
    id: 'u', data: { ...row, employeeStatus: 'INACTIVE', isActive: false, deactivationDetails: picked }, previousData: row,
  });
  const sent = base.update.mock.calls[0][1].data;
  expect(sent.employeeStatus).toBe('INACTIVE');
  expect(sent.deactivationDetails).toEqual(picked);
  expect(sent.isActive).toBe(false);
  // Identity-owned fields still come from the fresh read.
  expect(sent.user).toEqual(row.user);
});
it('still saves an edit to an already-inactive employee, without a second deactivation entry (#2897)', async () => {
  const stored = [{ id: 'd1', reasonForDeactivation: 'OTHERS', effectiveFrom: 1 }];
  base.getOne.mockResolvedValue({ data: { ...row, isActive: false, employeeStatus: 'EMPLOYED', deactivationDetails: stored } });
  vi.mocked(removeMember).mockRejectedValueOnce(new Error('SESSION_REQUIRED'));
  // The form's transform appends a new entry on every save while the status is INACTIVE or RETIRED.
  const submitted = [...stored, { reasonForDeactivation: 'ORDERBYCOMMISSIONER', effectiveFrom: 2 }];
  await expect(provider().update('employees', {
    id: 'u', data: { ...row, employeeStatus: 'RETIRED', isActive: false, deactivationDetails: submitted }, previousData: row,
  })).rejects.toThrow('membership removal is unfinished');
  // The failed removal is reported, but the edit was written first.
  expect(base.update).toHaveBeenCalledTimes(1);
  const sent = base.update.mock.calls[0][1].data;
  expect(sent.employeeStatus).toBe('RETIRED');
  expect(sent.deactivationDetails).toEqual(stored);
  expect(sent.isActive).toBe(false);
  expect(sent.user).toEqual(row.user);
  expect(removeMember).toHaveBeenCalledWith('acme', 'u');
});
it('keeps a legacy inactive employee without deactivation history inactive on rename (#2897)', async () => {
  const inactive = { ...row, isActive: false, employeeStatus: 'INACTIVE', deactivationDetails: null };
  base.getOne.mockResolvedValue({ data: inactive });
  await provider().update('employees', {
    id: 'u', previousData: inactive,
    data: {
      ...inactive, user: { ...row.user, name: 'Renamed' },
      deactivationDetails: [{ reasonForDeactivation: 'OTHERS', effectiveFrom: 2 }],
    },
  });
  expect(base.update.mock.calls[0][1].data).toMatchObject({
    isActive: false, reActivateEmployee: false, user: { name: 'Renamed' }, deactivationDetails: [],
  });
  expect(removeMember).toHaveBeenCalledWith('acme', 'u');
});
it('does not let an admin edit their own inactive record into a self-removal', async () => {
  const self = { ...row, isActive: false, user: { ...row.user, uuid: 'admin' } };
  base.getOne.mockResolvedValue({ data: self });
  await expect(provider().update('employees', { id: 'u', data: { ...self, employeeStatus: 'RETIRED' }, previousData: self })).rejects.toThrow('own membership');
  expect(base.update).not.toHaveBeenCalled(); expect(removeMember).not.toHaveBeenCalled();
});
it('delete still skips the HRMS write for an already-inactive employee and only retries removal', async () => {
  base.getOne.mockResolvedValue({ data: { ...row, isActive: false } });
  await provider().delete('employees', { id: 'u' });
  expect(base.update).not.toHaveBeenCalled();
  expect(removeMember).toHaveBeenCalledWith('acme', 'u');
});
it('refuses cross-workspace removal before HRMS mutation', async () => {
  base.getOne.mockResolvedValue({ data: { ...row, tenantId: 'other' } });
  await expect(provider().delete('employees', { id: 'u' })).rejects.toThrow('this workspace');
  expect(base.update).not.toHaveBeenCalled(); expect(removeMember).not.toHaveBeenCalled();
});
it('refuses direct tenant renames through the generic editor', async () => {
  await expect(provider().update('tenants', { id: 'acme', data: { name: 'New' }, previousData: { id: 'acme', name: 'Old' } })).rejects.toThrow('Workspace settings');
  expect(base.update).not.toHaveBeenCalled();
});
