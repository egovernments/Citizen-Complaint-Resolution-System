import { linkMember, removeMember } from './api';
import { session } from '@/api/onboarding';
import { MessageError } from '@/onboarding/i18n';

export interface MemberEmployee {
  tenantId: string;
  code: string;
  uuid?: string;
  isActive?: boolean;
  user: { uuid?: string; emailId?: string; [key: string]: unknown };
  [key: string]: unknown;
}
export function requiredEmail(value: unknown): string {
  const email = typeof value === 'string' ? value.trim().toLowerCase() : '';
  if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email)) throw new MessageError('members.email_required', 'A valid email is required to invite an employee.');
  return email;
}
export function employeeUuid(employee: MemberEmployee): string {
  const uuid = employee.user.uuid || employee.uuid;
  if (!uuid) throw new MessageError('members.no_account_id', 'HRMS did not return the employee account identifier. Reload and retry.');
  return uuid;
}

const LOWER = 'abcdefghijkmnopqrstuvwxyz';
const UPPER = 'ABCDEFGHJKLMNPQRSTUVWXYZ';
const DIGITS = '23456789';
const SPECIAL = '@#$%';
/** Unbiased integer in [0, max) from the browser CSPRNG. */
function randomInt(max: number): number {
  const limit = 2 ** 32 - (2 ** 32 % max);
  const word = new Uint32Array(1);
  do crypto.getRandomValues(word); while (word[0] >= limit);
  return word[0] % max;
}
/**
 * Throwaway password satisfying egov-user's default policy (digit, lower, upper, @#$%, 8-15), as identity-bff's
 * oneTimePassword. Without one HRMS generates its own, which can lack an uppercase letter and is refused (#2713).
 * Staff sign in through Keycloak; identity-bff replaces it at first sign-in.
 */
export function throwawayPassword(length = 12): string {
  const all = LOWER + UPPER + DIGITS + SPECIAL;
  const chars = [LOWER, UPPER, DIGITS, SPECIAL].map(set => set[randomInt(set.length)]);
  while (chars.length < length) chars.push(all[randomInt(all.length)]);
  for (let index = chars.length - 1; index > 0; index -= 1) {
    const swap = randomInt(index + 1);
    [chars[index], chars[swap]] = [chars[swap], chars[index]];
  }
  return chars.join('');
}

/** HRMS has the employee, but linking their sign-in failed. `employee` is the saved record, so the invite can be sent from it. */
export type InviteUnfinished = MessageError & { employee: MemberEmployee; reason: unknown };
export const isInviteUnfinished = (err: unknown): err is InviteUnfinished =>
  err instanceof MessageError && err.key === 'members.invite_unfinished';

/** Search by immutable code on every attempt, including after a lost create response. */
export async function createAndLink<T extends MemberEmployee>(input: T, search: () => Promise<T[]>, create: (employee: T) => Promise<T>): Promise<T> {
  const email = requiredEmail(input.user.emailId);
  const existing = (await search()).find(row => row.code === input.code && row.tenantId === input.tenantId);
  if (existing && (existing.isActive === false || requiredEmail(existing.user.emailId) !== email)) {
    throw new MessageError('members.code_taken', 'This employee code already belongs to a different or inactive employee.');
  }
  // The DIGIT token outlives the identity session, so HRMS would take the employee and the link
  // would then fail, leaving an employee nobody can invite until the admin signs in again (#2456).
  if (!existing && !(await session()).authenticated) {
    throw new MessageError('members.signin_ended', 'Your sign-in has ended, so nobody was added. Sign out, sign in again, and add them again.');
  }
  const saved = existing ?? await create({ ...input, user: { ...input.user, emailId: email, password: throwawayPassword() } });
  // HRMS nulls the password in its response; strip it here too so callers never hold it.
  const employee: T = { ...saved, user: { ...saved.user } };
  delete employee.user.password;
  try {
    await linkMember(input.tenantId, employeeUuid(employee), email);
  } catch (error) {
    const unfinished = new MessageError(
      'members.invite_unfinished',
      'Employee %{code} exists in HRMS; invitation is unfinished. Retry with the same code and email. %{reason}',
      { code: input.code, reason: error instanceof Error ? error.message : '' },
    );
    throw Object.assign(unfinished, { employee, reason: error });
  }
  return employee;
}

/**
 * Always re-read before deactivation; retrying a failed removal skips the completed HRMS write.
 * `saveInactive` is for the edit form, which still has values to save for an employee who is already
 * inactive: they are written as read, with no new deactivation entry (#2897). If HRMS refuses that
 * write, removal is still retried and the admin is told which part succeeded.
 */
export async function deactivateAndRemove<T extends MemberEmployee>(read: () => Promise<T>, update: (employee: T) => Promise<unknown>, actorUuid?: string, saveInactive = false): Promise<T> {
  const employee = await read();
  const uuid = employeeUuid(employee);
  if (actorUuid === uuid) throw new MessageError('members.self_removal', 'You cannot remove your own membership.');
  let saveError: { error: unknown } | undefined;
  if (employee.isActive !== false) {
    const user = { ...employee.user };
    delete user.password;
    await update({
      ...employee, user, isActive: false, reActivateEmployee: false,
      deactivationDetails: [
        ...(Array.isArray(employee.deactivationDetails) ? employee.deactivationDetails : []),
        { reasonForDeactivation: 'OTHERS', effectiveFrom: Date.now() },
      ],
    });
  } else if (saveInactive) {
    // egov-hrms refuses any write to an employee deactivated on an earlier day. The removal below must
    // still be retried, as it was before the edit form's values were sent here; the refusal is reported after.
    try {
      await update(employee);
    } catch (error) {
      saveError = { error };
    }
  }
  try {
    await removeMember(employee.tenantId, uuid);
  } catch (error) {
    if (saveError) throw saveError.error;
    throw new MessageError(
      'members.removal_unfinished',
      'Employee is inactive in HRMS; membership removal is unfinished. Retry removal. %{reason}',
      { reason: error instanceof Error ? error.message : '' },
    );
  }
  if (saveError) {
    throw new MessageError(
      'members.removed_edit_failed',
      'Workspace membership was removed, but HRMS could not save the edit. %{reason}',
      { reason: saveError.error instanceof Error ? saveError.error.message : '' },
    );
  }
  return employee;
}
