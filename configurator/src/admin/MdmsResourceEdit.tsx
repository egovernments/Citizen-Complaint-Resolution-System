import { DigitEdit } from './DigitEdit';
import { DigitFormInput } from './DigitFormInput';
import { BooleanInput } from './widgets/BooleanInput';
import { WidgetForFieldSpec } from './widgets';
import { useEditContext, useResourceContext } from 'ra-core';
import { useParams } from 'react-router-dom';
import { getResourceConfig, getResourceLabel, DUPLICATE_ACTIVE_KEYS } from '@/providers/bridge';
import { getDescriptor } from './schemaDescriptors';
import { DescriptorNotice } from './DescriptorNotice';
import { customEditors } from './themeEditor';
import { useNotificationFormGuard } from '@/resources/notification-configure/useNotificationGuard';
import { GuardBanner } from '@/resources/notification-configure/NotificationFindings';

// DUPLICATE_ACTIVE_KEYS: data-level flags that duplicate the MDMS envelope's root isActive in some
// masters (e.g. NotificationRouting.active, MobileNumberValidation.isActive).
// Enable/disable is driven only by the root flag (the `_isActive` checkbox
// below); update() mirrors it into these on save so they never disagree.
function isDuplicateActiveFlag(key: string, value: unknown): boolean {
  return DUPLICATE_ACTIVE_KEYS.includes(key) && typeof value === 'boolean';
}

export function MdmsEditFields() {
  const resource = useResourceContext() ?? '';
  const config = getResourceConfig(resource);
  const idField = config?.idField ?? 'id';
  const descriptor = getDescriptor(config?.schema);
  const { record } = useEditContext();

  if (!record) return null;

  // 1. Render descriptor-defined fields first (including nested paths).
  const descriptorPaths = new Set(descriptor?.fields.map((f) => f.path) ?? []);
  const groupedOrder = descriptor?.groups?.flatMap((g) => g.fields) ?? [];
  const descriptorFields = descriptor
    ? [...groupedOrder, ...(descriptor.fields.map((f) => f.path).filter((p) => !groupedOrder.includes(p)))]
    : [];

  // 2. Fall back to the existing generic loop for everything else.
  const topLevelKeys = Object.keys(record as Record<string, unknown>)
    .filter((k) => !k.startsWith('_') && k !== 'id')
    .filter((k) => !descriptorPaths.has(k));

  return (
    <>
      {/* "Prefer the guided screen" and similar, when the descriptor carries one. */}
      <DescriptorNotice descriptor={descriptor} />

      {descriptorFields.map((path) => {
        const spec = descriptor?.fields.find((f) => f.path === path);
        if (!spec || spec.hidden === 'edit' || spec.hidden === 'always') return null;
        if (spec.widget === 'boolean' && DUPLICATE_ACTIVE_KEYS.includes(path)) return null;
        // The record's key is one of its x-unique fields, and mdms-v2 refuses an update that changes one
        // (UNIQUE_KEY_UPDATE_ERR, #1252), so it is shown but can't be edited, as in the generic loop below.
        return <WidgetForFieldSpec key={path} spec={spec} source={path} readOnly={path === idField} />;
      })}

      {topLevelKeys.map((key) => {
        const value = (record as Record<string, unknown>)[key];
        const displayKey = key.replace(/([A-Z])/g, ' $1').replace(/^./, (s) => s.toUpperCase());
        const isId = key === idField;

        // Skip complex objects the descriptor didn't handle — same behavior as before.
        if (value != null && typeof value === 'object') return null;

        if (isDuplicateActiveFlag(key, value)) return null;

        // Boolean fields must render as a checkbox so the form value stays a
        // real bool. Falling back to a text input lets operators type 'false',
        // which the MDMS JSON Schema rejects with `expected type: Boolean,
        // found: String` (closes egovernments/CCRS#483).
        if (typeof value === 'boolean') {
          return <BooleanInput key={key} source={key} label={displayKey} />;
        }

        return (
          <DigitFormInput
            key={key}
            source={key}
            label={displayKey}
            disabled={isId}
            type={typeof value === 'number' ? 'number' : 'text'}
          />
        );
      })}

      {/* The MDMS envelope's own root-level isActive (normalizeMdmsRecord's
          `_isActive`), not a schema field — every master gets this the same
          way, and it is the only enable/disable control (duplicate in-`data`
          isActive/active flags are hidden above). dataProvider.ts's update()
          reads this back out of the submit payload; a caller that doesn't
          send it keeps the record's current status. Unchecking + Save is the
          same soft-delete `mdmsUpdate(..., false)` path as the resource's
          Delete action. */}
      <BooleanInput source="_isActive" label="Active" />
    </>
  );
}

export function MdmsResourceEdit() {
  const resource = useResourceContext() ?? '';
  const config = getResourceConfig(resource);
  const descriptor = getDescriptor(config?.schema);
  const label = getResourceLabel(resource);
  // The route id IS the MDMS uniqueIdentifier (normalizeMdmsRecord sets
  // record.id from it), which is the x-unique tuple joined with '.' — exactly
  // the natural key the guard needs in order to REPLACE the edited row rather
  // than validate against a config holding both the old and the new one.
  const { id } = useParams();
  const guard = useNotificationFormGuard(resource, { editingId: id });

  // Escape hatch: if the descriptor names a custom editor, mount that instead.
  if (descriptor?.customEditor) {
    const Editor = customEditors[descriptor.customEditor];
    if (Editor) return <Editor />;
    // Fall through to the generic form if the key is missing — dev warning.
    // eslint-disable-next-line no-console
    console.warn(`[descriptor] customEditor "${descriptor.customEditor}" not registered for schema ${config?.schema}; falling back to generic form.`);
  }

  return (
    <DigitEdit title={`Edit ${label}`} validate={guard.enabled ? guard.validate : undefined}>
      <MdmsEditFields />
      {guard.result && (
        <GuardBanner blocking={guard.result.blocking} advisory={guard.result.advisory} />
      )}
    </DigitEdit>
  );
}
