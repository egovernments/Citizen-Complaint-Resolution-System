import { beforeEach, describe, expect, it, vi } from 'vitest';
import { createAndLink, deactivateAndRemove, isInviteUnfinished, throwawayPassword, type MemberEmployee } from './memberActions';
import { linkMember, removeMember } from './api';
import { session } from '@/api/onboarding';
vi.mock('./api', () => ({ linkMember: vi.fn(), removeMember: vi.fn() }));
vi.mock('@/api/onboarding', () => ({ session: vi.fn() }));
// egov-user's default policy: a digit, a lowercase and an uppercase letter, one of @#$%, 8-15 long.
const POLICY = /^(?=.*\d)(?=.*[a-z])(?=.*[A-Z])(?=.*[@#$%])[A-Za-z\d@#$%]{8,15}$/;
const input: MemberEmployee = { tenantId: 'acme', code: 'E1', isActive: true, user: { emailId: ' PERSON@EXAMPLE.ORG ', password: 'must-not-send' } };
beforeEach(() => { vi.resetAllMocks(); vi.mocked(session).mockResolvedValue({ authenticated: true }); });

describe('member actions', () => {
  it('requires email before creating HRMS records', async () => {
    const create = vi.fn(); const search = vi.fn();
    await expect(createAndLink({ ...input, user: {} }, search, create)).rejects.toThrow('valid email');
    expect(create).not.toHaveBeenCalled(); expect(search).not.toHaveBeenCalled();
  });
  it('creates with a fresh policy-compliant password and links the returned user uuid', async () => {
    const create = vi.fn(async row => ({ ...row, user: { ...row.user, uuid: 'u1' } }));
    const saved = await createAndLink(input, async () => [], create);
    // HRMS's own fallback can lack an uppercase letter, which egov-user refuses (#2713).
    const password = create.mock.calls[0][0].user.password;
    expect(password).not.toBe('must-not-send');
    expect(password).toMatch(POLICY);
    expect(saved.user).not.toHaveProperty('password');
    expect(linkMember).toHaveBeenCalledWith('acme', 'u1', 'person@example.org');
  });
  it('makes every throwaway password meet the policy, not just most of them', () => {
    // One sample misses a dropped character class most of the time; a thousand do not.
    for (let i = 0; i < 1000; i += 1) expect(throwawayPassword()).toMatch(POLICY);
  });
  it('retries linking after HRMS succeeds without creating another employee', async () => {
    const rows: MemberEmployee[] = [];
    const create = vi.fn(async row => { const saved = { ...row, uuid: 'u1' }; rows.push(saved); return saved; });
    vi.mocked(linkMember).mockRejectedValueOnce(new Error('temporarily unavailable')).mockResolvedValueOnce({ binding: { state: 'pending' } });
    await expect(createAndLink(input, async () => rows, create)).rejects.toThrow('invitation is unfinished');
    await createAndLink(input, async () => rows, create);
    expect(create).toHaveBeenCalledTimes(1); expect(linkMember).toHaveBeenCalledTimes(2);
  });
  it('adds nobody once the identity session has ended, since the invite could not follow', async () => {
    vi.mocked(session).mockResolvedValue({ authenticated: false });
    const create = vi.fn();
    await expect(createAndLink(input, async () => [], create)).rejects.toThrow('sign-in has ended');
    expect(create).not.toHaveBeenCalled(); expect(linkMember).not.toHaveBeenCalled();
  });
  it('hands back the saved employee when only the invite failed', async () => {
    const create = vi.fn(async row => ({ ...row, uuid: 'u1' }));
    const refused = new Error('An identity session is required');
    vi.mocked(linkMember).mockRejectedValueOnce(refused);
    const error = await createAndLink(input, async () => [], create).catch((err: unknown) => err);
    expect(isInviteUnfinished(error)).toBe(true);
    expect(isInviteUnfinished(error) && error.employee).toMatchObject({ code: 'E1', uuid: 'u1' });
    expect(isInviteUnfinished(error) && error.reason).toBe(refused);
  });
  it('recovers a lost HRMS create response by searching the immutable code', async () => {
    const create = vi.fn();
    const found = await createAndLink(input, async () => [{ ...input, uuid: 'u1' }], create);
    expect(create).not.toHaveBeenCalled(); expect(linkMember).toHaveBeenCalledWith('acme', 'u1', 'person@example.org');
    expect(found.user).not.toHaveProperty('password');
  });
  it('does not bind a colliding employee code with a different email', async () => {
    await expect(createAndLink(input, async () => [{ ...input, uuid: 'u1', user: { emailId: 'other@example.org' } }], vi.fn())).rejects.toThrow('different or inactive');
    expect(linkMember).not.toHaveBeenCalled();
  });
  it('does not remove a binding when HRMS deactivation fails', async () => {
    await expect(deactivateAndRemove(async () => ({ ...input, uuid: 'u1' }), async () => { throw new Error('HRMS down'); })).rejects.toThrow('HRMS down');
    expect(removeMember).not.toHaveBeenCalled();
  });
  it('retries only removal once HRMS is already inactive', async () => {
    let row = { ...input, uuid: 'u1' };
    const update = vi.fn(async value => { row = value; });
    vi.mocked(removeMember).mockRejectedValueOnce(new Error('BFF down')).mockResolvedValueOnce({});
    await expect(deactivateAndRemove(async () => row, update)).rejects.toThrow('membership removal is unfinished');
    await deactivateAndRemove(async () => row, update);
    expect(update).toHaveBeenCalledTimes(1); expect(removeMember).toHaveBeenCalledTimes(2);
  });
  it('writes an already-inactive employee as read when the edit form asks, adding no deactivation entry (#2897)', async () => {
    const row = { ...input, uuid: 'u1', isActive: false, deactivationDetails: [{ id: 'd1' }] };
    const update = vi.fn();
    await deactivateAndRemove(async () => row, update, undefined, true);
    expect(update).toHaveBeenCalledWith(row);
    expect(removeMember).toHaveBeenCalledWith('acme', 'u1');
  });
  it('still retries removal when HRMS refuses the edit of an already-inactive employee (#2897)', async () => {
    // egov-hrms refuses any write to an employee whose deactivation entry is dated before today.
    const row = { ...input, uuid: 'u1', isActive: false, deactivationDetails: [{ id: 'd1' }] };
    const update = vi.fn(async () => { throw new Error('effective date should be current date only'); });
    await expect(deactivateAndRemove(async () => row, update, undefined, true)).rejects.toThrow(
      'Workspace membership was removed, but HRMS could not save the edit. effective date should be current date only',
    );
    expect(removeMember).toHaveBeenCalledWith('acme', 'u1');
  });
  it('reports the refused edit, not the removal, when both fail for an already-inactive employee (#2897)', async () => {
    const row = { ...input, uuid: 'u1', isActive: false };
    vi.mocked(removeMember).mockRejectedValueOnce(new Error('BFF down'));
    const refusal = new Error('current date only');
    const update = vi.fn(async () => { throw refusal; });
    await expect(deactivateAndRemove(async () => row, update, undefined, true)).rejects.toBe(refusal);
    expect(removeMember).toHaveBeenCalledTimes(1);
  });
  it('refuses self removal before deactivating HRMS', async () => {
    const update = vi.fn();
    await expect(deactivateAndRemove(async () => ({ ...input, uuid: 'self' }), update, 'self')).rejects.toThrow('own membership');
    expect(update).not.toHaveBeenCalled();
  });
});
