import { useEffect, useMemo, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { AlertTriangle, FileText, LayoutGrid, ListTree, MessageSquareText, Plus, UserRoundX } from 'lucide-react';
import { useApp } from '../App';
import { Alert, AlertDescription } from '@/components/ui/alert';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { DigitCard } from '@/components/digit/DigitCard';
import { DeleteConfirmDialog } from '@/components/ui/delete-confirm-dialog';
import { ComplaintHierarchySetup } from '@/components/ComplaintHierarchySetup';
import { toast } from '@/hooks/use-toast';
import type { Employee, MdmsRecord } from '@/api/types';
import { StepHeader } from './StepHeader';
import { EmptyState, OptionCard, StepActions } from './StepParts';
import { adjacentSteps, stepById } from './steps';
import { describeSaveError } from './errors';
import { reportStepError, trackImport, trackMethod, trackRecordSave } from './telemetry';
import { useOnboardingT } from './i18n';
import { listMasters, recordName } from './departments/mastersApi';
import { TypeDialog } from './complaints/TypeDialog';
import { formatHours, RESOLUTION_CHOICES } from './complaints/resolution';
import { departmentsWithoutGro } from './complaints/groCoverage';
import { describeUses, isLiveDepartment, strandedUses } from './departments/departmentUsage';
import { shortList } from './complaints/sheetDepartments';
import { listEmployees } from './employees/employeesApi';
import { pickerChoices } from '@/lib/systemRecords';
import {
  loadComplaints,
  removeSheetComplaints,
  rowsFingerprint,
  saveComplaints,
  subtypeCount,
  hasMixedHours,
  DEFAULT_SLA_HOURS,
  type ComplaintDraft,
  type ComplaintRoute,
  type DraftType,
  type LoadedComplaints,
} from './complaints/complaintsApi';

const STEP = stepById('complaints');
const EMPLOYEES_STEP = stepById('employees');
const DEPARTMENTS_STEP = stepById('departments');
const { previous } = adjacentSteps('complaints');

/**
 * Unsaved work survives a reload, per workspace, until it is saved or
 * discarded. It keeps a fingerprint of the server rows it was made against,
 * so a draft outlived by someone else's changes is dropped, not saved over them.
 */
interface StoredDraft {
  draft: ComplaintDraft;
  basis: string;
}
const draftKey = (tenant: string) => `ccrs-complaints-draft:${tenant}`;
function readDraft(tenant: string): StoredDraft | null {
  try {
    const raw = window.localStorage.getItem(draftKey(tenant));
    const stored = raw ? (JSON.parse(raw) as Partial<StoredDraft>) : null;
    return stored?.draft && typeof stored.basis === 'string' ? (stored as StoredDraft) : null;
  } catch {
    return null;
  }
}
function writeDraft(tenant: string, stored: StoredDraft | null) {
  try {
    if (stored) window.localStorage.setItem(draftKey(tenant), JSON.stringify(stored));
    else window.localStorage.removeItem(draftKey(tenant));
  } catch {
    // Storage unavailable: the draft just lives as long as the page.
  }
}

/**
 * The last step: complaint types from scratch (or from a spreadsheet), the
 * department that handles each, and how long they should take. Finishing it
 * finishes onboarding, and the account moves on to management for good.
 */
export default function ComplaintsStep() {
  const { state, completePhase } = useApp();
  const t = useOnboardingT();
  const navigate = useNavigate();
  const tenant = state.targetTenant || state.tenant;
  const done = state.completedPhases.includes(STEP.number);

  const [loaded, setLoaded] = useState<LoadedComplaints | null>(null);
  // Every department record, removed ones included, so a removed department is named by its name (#2797).
  const [departmentRecords, setDepartmentRecords] = useState<MdmsRecord[]>([]);
  // null until read, or when HRMS can't be read: the server still checks on finish.
  const [employees, setEmployees] = useState<Employee[] | null>(null);
  const [draft, setDraft] = useState<ComplaintDraft | null>(null);
  const [dirty, setDirty] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [reloadKey, setReloadKey] = useState(0);
  const [bulk, setBulk] = useState(false);
  const [editing, setEditing] = useState<{ index: number | null } | null>(null);
  const [customHours, setCustomHours] = useState('');
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState<string | null>(null);

  useEffect(() => {
    let cancelled = false;
    Promise.all([
      loadComplaints(tenant),
      listMasters(tenant, 'department', { includeRemoved: true }),
      listEmployees(tenant).then((list) => list.active).catch(() => null),
    ])
      .then(([result, departmentRecords, employeeRecords]) => {
        if (cancelled) return;
        setLoaded(result);
        setDepartmentRecords(departmentRecords);
        setEmployees(employeeRecords);
        const basis = result.editable ? rowsFingerprint(result.records) : '';
        const saved = result.editable ? readDraft(tenant) : null;
        const stored = saved && saved.basis === basis ? saved.draft : null;
        if (saved && !stored) {
          writeDraft(tenant, null);
          toast({
            title: t('complaints.draft_dropped', 'Unsaved changes dropped'),
            description: t(
              'complaints.draft_dropped_body',
              'The complaint categories were changed somewhere else since, so you’re seeing the saved version.',
            ),
          });
        }
        setDraft(result.editable ? stored ?? result.draft : null);
        setDirty(!!stored);
        setLoadError(null);
      })
      .catch((err) => {
        if (!cancelled) setLoadError(err instanceof Error ? err.message : String(err));
      });
    return () => {
      cancelled = true;
    };
  }, [tenant, reloadKey, t]);

  const reload = () => setReloadKey((key) => key + 1);

  const change = (next: ComplaintDraft) => {
    setDraft(next);
    setDirty(true);
    if (loaded?.editable) writeDraft(tenant, { draft: next, basis: rowsFingerprint(loaded.records) });
  };

  // What a category can go to: departments live by the server's rule (record and its own `active` flag on).
  const departments = useMemo(
    () => departmentRecords.filter(isLiveDepartment).map((record) => ({ code: record.uniqueIdentifier, name: recordName(record) })),
    [departmentRecords],
  );
  // Every department's name, a removed one's too; a live record's wins.
  const departmentName = useMemo(
    () =>
      new Map(
        [...departmentRecords.filter((record) => !isLiveDepartment(record)), ...departmentRecords.filter(isLiveDepartment)].map((record) => [
          record.uniqueIdentifier,
          recordName(record),
        ]),
      ),
    [departmentRecords],
  );

  // Each category people file against and the department it goes to.
  const routes: ComplaintRoute[] = useMemo(
    () =>
      !loaded
        ? []
        : loaded.editable
          ? (draft?.types ?? []).map((type) => ({ name: type.name, department: type.department }))
          : loaded.routes,
    [loaded, draft],
  );
  // A department code the workspace has no record of, removed or not (a sheet's typed name, or 'NA' from
  // before #2806): no GRO can ever cover it, so it is named as what it is, not as a missing GRO.
  const unknownRoutes = useMemo(
    () => routes.filter((route) => route.department && !departmentName.has(route.department)),
    [routes, departmentName],
  );
  const unknownCodes = useMemo(() => new Set(unknownRoutes.map((route) => route.department)), [unknownRoutes]);

  // Categories and employees still on a removed department (#2797): their complaints reach no one who can
  // be added, and HRMS refuses every later save of those employees. Checked as the server's Finish check does.
  // A category on a code with no record at all gets the unknown-department notice instead.
  const stranded = useMemo(
    () =>
      loaded
        ? strandedUses(departmentRecords, {
            employees: employees ?? [],
            categories: routes.filter((route) => !unknownCodes.has(route.department)),
          })
        : null,
    [loaded, departmentRecords, employees, routes, unknownCodes],
  );

  // A removed department is named by its own notice, which says how to fix it; adding a GRO can't.
  const routedDepartments = routes
    .map((route) => route.department)
    .filter((code) => !unknownCodes.has(code) && !stranded?.departments.includes(code));
  const withoutGro = employees ? departmentsWithoutGro(routedDepartments, employees, tenant) : [];
  const blocked = withoutGro.length > 0 || unknownRoutes.length > 0 || !!stranded;
  const groHint =
    unknownRoutes.length > 0
      ? t('complaints.unknown_department_hint', 'Every complaint category needs a department that exists before you can finish.')
      : withoutGro.length > 0
        ? t('complaints.gro_hint', 'Each department needs a GRO before you can finish.')
        : undefined;
  const unknownNotice = unknownRoutes.length > 0 && (
    <Alert data-testid="complaints-unknown-department">
      <AlertTriangle className="h-4 w-4" />
      <AlertDescription className="space-y-1">
        <p>
          {t('complaints.unknown_department', 'Some complaint categories go to a department this workspace doesn’t have: %{list}.', {
            list: shortList(unknownRoutes.map((route) => `${route.name} (“${route.department}”)`)),
          })}
        </p>
        <p>
          {loaded?.editable
            ? t('complaints.unknown_department_fix_edit', 'Edit each one and pick its department from the list.')
            : t(
                'complaints.unknown_department_fix_sheet',
                'Use “Remove and upload again”, then upload the sheet with a department code or name from the Departments step.',
              )}
        </p>
      </AlertDescription>
    </Alert>
  );
  const groNotice = (
    <>
      {unknownNotice}
      {withoutGro.length > 0 && (
        <Alert data-testid="complaints-no-gro">
          <UserRoundX className="h-4 w-4" />
          <AlertDescription className="space-y-3">
            <p>
              {t('complaints.no_gro', 'No one can assign complaints for %{departments}.', {
                departments: withoutGro.map((code) => departmentName.get(code) ?? code).join(', '),
              })}{' '}
              {t(
                'complaints.no_gro_why',
                'Every department a complaint category goes to needs at least one employee with the GRO role. A DGRO doesn’t count.',
              )}{' '}
              {t('complaints.no_gro_categories', 'Complaint categories affected: %{categories}.', {
                categories: shortList(routes.filter((route) => withoutGro.includes(route.department)).map((route) => route.name)),
              })}
            </p>
            <Button variant="outline" size="sm" onClick={() => navigate(EMPLOYEES_STEP.path)}>
              {t('complaints.add_gro', 'Add a GRO in Employees')}
            </Button>
          </AlertDescription>
        </Alert>
      )}
    </>
  );

  // The spreadsheet's rows are switched off, so the step opens on the upload again.
  const removeSheet = async () => {
    try {
      await removeSheetComplaints(tenant);
    } catch (err) {
      reportStepError('complaints', 'remove_sheet', err, tenant);
      throw new Error(describeSaveError(err, t('complaints.remove_sheet_failed', 'Removing the complaint categories failed. Try again.'), t));
    }
    trackRecordSave('complaints', 'complaint_type', 'delete', { method: 'bulk' });
    writeDraft(tenant, null);
    toast({ title: t('complaints.sheet_removed', 'Complaint categories removed. Upload the corrected sheet.') });
    setBulk(true);
    reload();
  };

  const strandedHint = stranded ? t('complaints.removed_department_hint', 'Fix the removed department above to finish.') : undefined;
  const strandedNotice = stranded && (
    <Alert>
      <AlertTriangle className="h-4 w-4" />
      <AlertDescription className="space-y-3">
        <p>
          {t('complaints.removed_department', 'Setup can’t finish yet. A department that was removed, %{departments}, is still used by %{uses}.', {
            // Its name to recognise it by, and its code, which adding it back needs.
            departments: stranded.departments
              .map((code) => {
                const name = departmentName.get(code);
                return name && name !== code ? `${name} (${code})` : code;
              })
              .join(', '),
            uses: describeUses(stranded, t),
          })}{' '}
          {loaded?.editable
            ? t(
                'complaints.removed_department_fix',
                'To bring it back, add it again in Departments with the same code. Or move them to another department: categories on this page, employees in Employees.',
              )
            : // A spreadsheet's categories aren't changed on this page.
              t(
                'complaints.removed_department_fix_sheet',
                'To bring it back, add it again in Departments with the same code. Employees can instead be moved to another department in Employees.',
              )}
        </p>
        <Button variant="outline" size="sm" onClick={() => navigate(DEPARTMENTS_STEP.path)}>
          {t('complaints.open_departments', 'Go to Departments')}
        </Button>
      </AlertDescription>
    </Alert>
  );

  const finish = async () => {
    if (!await completePhase(STEP.number)) return;
    navigate('/manage');
  };

  const save = async () => {
    if (!loaded?.editable || !draft) return;
    setSaving(true);
    setSaveError(null);
    try {
      const filable = await saveComplaints(tenant, loaded, draft);
      trackRecordSave('complaints', 'complaint_type', 'update', {
        count: draft.types.length,
        subtypes: draft.types.reduce((total, type) => total + type.subtypes.length, 0),
        filable,
        sla_hours: draft.slaHours,
      });
      writeDraft(tenant, null);
      toast({
        title:
          filable === 1
            ? t('complaints.ready_one', '%{count} complaint category is ready', { count: filable })
            : t('complaints.ready_other', '%{count} complaint categories are ready', { count: filable }),
      });
      await finish();
    } catch (err) {
      reportStepError('complaints', 'save', err, tenant);
      setSaveError(describeSaveError(err, t('complaints.save_failed', 'Saving your complaint categories failed. Try again.'), t));
    } finally {
      setSaving(false);
    }
  };

  const header = (
    title = t('steps.complaints', 'Complaints Template'),
    text = t(
      'complaints.intro',
      'Set up the kinds of complaints people can raise, which department handles each, and how long they should take to resolve.',
    ),
  ) => (
    <StepHeader eyebrow={t('groups.complaints', 'Complaints')} title={title} done={done}>
      {text}
    </StepHeader>
  );

  if (loadError) {
    return (
      <div className="space-y-8">
        {header()}
        <Alert variant="destructive">
          <AlertDescription className="flex flex-wrap items-center justify-between gap-3">
            <span>{t('complaints.load_failed', 'Couldn’t load your complaint categories.')} {loadError}</span>
            <Button variant="outline" size="sm" onClick={reload}>
              {t('common.try_again', 'Try again')}
            </Button>
          </AlertDescription>
        </Alert>
      </div>
    );
  }

  if (!loaded) {
    return (
      <div className="space-y-8">
        {header()}
        <div className="h-40 rounded-lg border border-dashed border-border bg-muted/40 animate-pulse" aria-busy="true" />
      </div>
    );
  }

  if (bulk) {
    return (
      <div className="space-y-6">
        {header(
          t('complaints.bulk_title', 'Upload complaint categories'),
          t('complaints.bulk_intro', 'Define your levels, fill the template with your complaint categories, and upload it.'),
        )}
        <DigitCard>
          <ComplaintHierarchySetup
            targetTenant={tenant}
            stateTenant={state.tenant}
            departments={pickerChoices(departments, (choice) => choice.code)}
            onError={(message) => {
              reportStepError('complaints', 'import_bulk', new Error(message), tenant);
              setSaveError(message);
            }}
            onDone={({ defs }) => {
              trackImport('complaints', 'complaint_type', { method: 'bulk', count: defs });
              setBulk(false);
              writeDraft(tenant, null);
              toast({
                title:
                  defs === 1
                    ? t('complaints.imported_one', '%{count} complaint subcategory imported', { count: defs })
                    : t('complaints.imported_other', '%{count} complaint subcategories imported', { count: defs }),
              });
              reload();
            }}
          />
        </DigitCard>
        <Button
          variant="ghost"
          onClick={() => {
            setBulk(false);
            trackMethod('complaints', 'bulk', true);
          }}
        >
          {t('common.cancel', 'Cancel')}
        </Button>
      </div>
    );
  }

  // Set up from a spreadsheet with its own levels: shown here, changed in management.
  if (!loaded.editable) {
    return (
      <div className="space-y-8">
        {header()}
        <div className="flex items-start gap-3 rounded-lg border border-border bg-card p-4">
          <div className="w-10 h-10 rounded-md bg-primary/10 text-primary flex items-center justify-center flex-shrink-0">
            <ListTree className="w-5 h-5" />
          </div>
          <div className="text-sm">
            <p className="font-medium text-foreground">
              {loaded.leafCount === 1
                ? t('complaints.from_sheet_one', '%{count} complaint subcategory set up from a spreadsheet', { count: 1 })
                : t('complaints.from_sheet_other', '%{count} complaint subcategories set up from a spreadsheet', { count: loaded.leafCount })}
            </p>
            <p className="mt-1 text-muted-foreground">
              {t('complaints.from_sheet_levels', 'Levels: %{levels}. You can change them in management once setup is finished.', {
                levels: loaded.levels.join(' → '),
              })}
            </p>
            <p className="mt-1 text-muted-foreground">
              {t('complaints.from_sheet_redo', 'Something wrong in the sheet? Remove what it set up and upload a corrected one.')}
            </p>
            <DeleteConfirmDialog
              title={t('complaints.remove_sheet_confirm', 'Remove the complaint categories from the spreadsheet?')}
              description={t(
                'complaints.remove_sheet_effect',
                'Everything the spreadsheet set up is removed: its levels and its complaint categories. You can then upload a corrected sheet, or add categories by hand.',
              )}
              onConfirm={removeSheet}
              trigger={
                <Button variant="outline" size="sm" className="mt-3" data-testid="complaints-remove-sheet">
                  {t('complaints.remove_sheet', 'Remove and upload again')}
                </Button>
              }
            />
          </div>
        </div>
        {strandedNotice}
        {groNotice}
        <StepActions
          onBack={previous ? () => navigate(previous.path) : undefined}
          onContinue={finish}
          continueLabel={t('complaints.finish', 'Finish setup')}
          disabled={loaded.leafCount === 0 || blocked}
          hint={strandedHint ?? groHint}
        />
      </div>
    );
  }

  const current: ComplaintDraft = draft ?? { types: [], slaHours: DEFAULT_SLA_HOURS };
  const { types, slaHours } = current;
  const presetHours = RESOLUTION_CHOICES.some((choice) => choice.hours === slaHours);
  const editingType = editing?.index != null ? types[editing.index] : undefined;

  return (
    <div className="space-y-8">
      <div className="flex flex-wrap items-start justify-between gap-3">
        {header()}
        {dirty && (
          <span className="rounded-full border border-border px-2 py-0.5 text-xs font-medium text-muted-foreground">
            {t('complaints.unsaved', 'Unsaved')}
          </span>
        )}
      </div>

      {types.length === 0 ? (
        <div className="space-y-6">
          <EmptyState icon={MessageSquareText} title={t('complaints.empty_title', 'No complaint categories yet')}>
            {t(
              'complaints.empty_body',
              'A complaint category is what someone picks when reporting: a pothole, a broken street light. Add the first one to get going.',
            )}
          </EmptyState>
          <section className="space-y-4">
            <h3 className="text-lg font-semibold text-foreground">
              {t('complaints.how_to_add', 'How do you want to add your complaint categories?')}
            </h3>
            <div className="grid max-w-xl grid-cols-1 gap-4 sm:grid-cols-2">
              <OptionCard
                icon={FileText}
                title={t('complaints.from_scratch', 'Start from scratch')}
                action={t('common.start_adding', 'Start adding')}
                onClick={() => {
                  setEditing({ index: null });
                  trackMethod('complaints', 'form');
                }}
              >
                {t('complaints.from_scratch_body', 'Name each category and its subcategories yourself.')}
              </OptionCard>
              <OptionCard icon={LayoutGrid} title={t('common.bulk_upload', 'Bulk upload')} action={t('common.upload_file', 'Upload a file')} onClick={() => {
                setBulk(true);
                trackMethod('complaints', 'bulk');
              }}>
                {t('complaints.bulk_body', 'Upload a list and we will bring them in.')}
              </OptionCard>
            </div>
          </section>
        </div>
      ) : (
        <>
          <div className="grid max-w-2xl grid-cols-2 gap-4">
            {[
              { label: t('complaints.categories', 'Complaint categories'), value: types.length },
              { label: t('complaints.subcategories_stat', 'Complaint subcategories'), value: subtypeCount(current) },
            ].map((stat) => (
              <div key={stat.label} className="rounded-lg border border-border bg-card p-4">
                <p className="text-sm text-muted-foreground">{stat.label}</p>
                <p className="mt-1 text-3xl font-semibold text-foreground">{stat.value}</p>
              </div>
            ))}
          </div>

          <section className="space-y-3">
            <div className="flex flex-wrap items-center gap-2">
              <h3 className="text-lg font-semibold text-foreground">{t('complaints.categories', 'Complaint categories')}</h3>
              <div className="ml-auto">
                <Button size="sm" onClick={() => setEditing({ index: null })} className="h-9 gap-1.5">
                  <Plus className="w-4 h-4" />
                  {t('complaints.add_category_button', 'Add complaint category')}
                </Button>
              </div>
            </div>
            <ul className="space-y-3">
              {types.map((type, index) => (
                <li key={type.code ?? type.name} className="rounded-lg border border-border bg-card p-4">
                  <div className="flex flex-wrap items-start gap-3">
                    <div className="min-w-0 flex-1">
                      <p className="font-medium text-foreground">{type.name}</p>
                      <p className="text-sm text-muted-foreground">
                        {t('complaints.handled_by', 'Handled by %{department}', { department: departmentName.get(type.department) ?? type.department })}
                      </p>
                      <p className="text-sm text-muted-foreground">
                        {type.slaHours === undefined
                          ? t('complaints.resolve_within_default', 'Resolve within %{time} (default)', { time: formatHours(slaHours, t) })
                          : t('complaints.resolve_within', 'Resolve within %{time}', { time: formatHours(type.slaHours, t) })}
                        {hasMixedHours(type) && t('complaints.some_own_time', '; some subcategories have their own time')}
                      </p>
                    </div>
                    <div className="flex gap-1">
                      <Button variant="ghost" size="sm" onClick={() => setEditing({ index })} aria-label={t('common.edit_named', 'Edit %{name}', { name: type.name })}>
                        {t('common.edit', 'Edit')}
                      </Button>
                      <Button
                        variant="ghost"
                        size="sm"
                        className="text-destructive hover:text-destructive"
                        aria-label={t('common.remove_named', 'Remove %{name}', { name: type.name })}
                        onClick={() => change({ ...current, types: types.filter((_, i) => i !== index) })}
                      >
                        {t('common.remove', 'Remove')}
                      </Button>
                    </div>
                  </div>
                  {type.subtypes.length > 0 ? (
                    <ul className="mt-3 flex flex-wrap gap-2">
                      {type.subtypes.map((sub) => (
                        <li key={sub.code ?? sub.name} className="rounded-full bg-muted px-2.5 py-1 text-xs text-foreground">
                          {sub.name}
                          {sub.slaHours !== undefined && <span className="text-muted-foreground"> · {formatHours(sub.slaHours, t)}</span>}
                        </li>
                      ))}
                    </ul>
                  ) : (
                    <p className="mt-2 text-xs text-muted-foreground">
                      {t('complaints.no_subcategories', 'No subcategories: people report this category as it is.')}
                    </p>
                  )}
                </li>
              ))}
            </ul>
          </section>

          <fieldset className="space-y-3">
            <legend className="text-lg font-semibold text-foreground">{t('complaints.default_time', 'Default resolution time')}</legend>
            <p className="text-sm text-muted-foreground">
              {t(
                'complaints.default_time_body',
                'This is your own target, not a legal SLA. Complaints past it show as overdue. It’s the default for every category; to give one category its own time, edit it.',
              )}
            </p>
            <div className="flex flex-wrap items-center gap-2">
              {RESOLUTION_CHOICES.map((choice) => {
                const selected = slaHours === choice.hours;
                return (
                  <button
                    key={choice.hours}
                    type="button"
                    aria-pressed={selected}
                    onClick={() => {
                      setCustomHours('');
                      change({ ...current, slaHours: choice.hours });
                    }}
                    className={`h-9 rounded-full border px-4 text-sm transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring ${
                      selected ? 'border-primary bg-primary/10 text-primary font-medium' : 'border-border bg-card text-foreground hover:border-primary/50'
                    }`}
                  >
                    {formatHours(choice.hours, t)}
                  </button>
                );
              })}
              <label className="flex items-center gap-2 text-sm text-muted-foreground">
                {t('complaints.or', 'or')}
                <Input
                  type="number"
                  min={1}
                  inputMode="numeric"
                  aria-label={t('complaints.custom_hours', 'Custom resolution time in hours')}
                  placeholder={t('complaints.hours_placeholder', 'Hours')}
                  value={presetHours ? customHours : customHours || String(slaHours)}
                  onChange={(event) => {
                    setCustomHours(event.target.value);
                    const hours = Math.round(Number(event.target.value));
                    if (hours > 0) change({ ...current, slaHours: hours });
                  }}
                  className={`h-9 w-24 bg-card ${presetHours ? '' : 'border-primary'}`}
                />
                {t('complaints.hours_unit', 'hours')}
              </label>
            </div>
          </fieldset>
        </>
      )}

      {saveError && (
        <Alert variant="destructive">
          <AlertDescription>{saveError}</AlertDescription>
        </Alert>
      )}

      {strandedNotice}
      {groNotice}

      <div className="flex flex-wrap items-center gap-3">
        <StepActions
          onBack={previous ? () => navigate(previous.path) : undefined}
          onContinue={save}
          continueLabel={t('complaints.finish', 'Finish setup')}
          busy={saving}
          disabled={types.length === 0 || blocked}
          hint={types.length === 0 ? t('complaints.finish_hint', 'Add at least one complaint category to finish.') : strandedHint ?? groHint}
        />
        {dirty && loaded.draft.types.length > 0 && (
          <Button
            variant="ghost"
            className="text-muted-foreground"
            onClick={() => {
              writeDraft(tenant, null);
              setDraft(loaded.draft);
              setDirty(false);
            }}
          >
            {t('complaints.discard', 'Discard changes')}
          </Button>
        )}
      </div>

      <TypeDialog
        open={!!editing}
        type={editingType}
        departments={pickerChoices(departments, (choice) => choice.code, editingType ? [editingType.department] : [])}
        takenNames={types.filter((_, i) => i !== editing?.index).map((type) => type.name)}
        defaultHours={slaHours}
        onOpenChange={(open) => !open && setEditing(null)}
        onSave={(type: DraftType) => {
          const next = editing?.index != null ? types.map((existing, i) => (i === editing.index ? type : existing)) : [...types, type];
          change({ ...current, types: next });
        }}
      />
    </div>
  );
}
