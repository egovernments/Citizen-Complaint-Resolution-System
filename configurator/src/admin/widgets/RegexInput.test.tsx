import { readFileSync } from 'node:fs';
import path from 'node:path';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { CoreAdminContext, Form, TestMemoryRouter, type DataProvider } from 'ra-core';
import { QueryClient } from '@tanstack/react-query';
import polyglotI18nProvider from 'ra-i18n-polyglot';
import englishMessages from 'ra-language-english';
import { RegexInput } from './RegexInput';
import { regexCompiles } from './regexCompiles';
import { WidgetForFieldSpec } from './index';
import { formValidationsDescriptor } from '../schemaDescriptors/form-validations';
import type { FieldSpec } from '../schemaDescriptors/types';

const i18nProvider = polyglotI18nProvider(() => englishMessages, 'en', [], { allowMissing: true });

function renderRule(
  record: Record<string, unknown>,
  onSubmit: (values: unknown) => void,
  spec?: FieldSpec,
  i18n: typeof i18nProvider = i18nProvider,
) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <TestMemoryRouter>
      <CoreAdminContext dataProvider={{} as DataProvider} queryClient={queryClient} i18nProvider={i18n}>
        <Form record={record} onSubmit={onSubmit}>
          {spec ? <WidgetForFieldSpec spec={spec} source={spec.path} /> : <RegexInput source="regex" label="Regex pattern" />}
          <button type="submit">Save</button>
        </Form>
      </CoreAdminContext>
    </TestMemoryRouter>,
  );
}

const submitted = (onSubmit: ReturnType<typeof vi.fn>, call: number) => onSubmit.mock.calls[call][0] as Record<string, unknown>;

// #2787: the postal-code rule is edited here, and a pattern that doesn't compile is skipped by every form
// that reads it, so it must not be saved.
describe('RegexInput', () => {
  it('refuses to save a pattern that does not compile, and saves it once fixed', async () => {
    const onSubmit = vi.fn();
    renderRule({ fieldType: 'postalCode', regex: '^[0-9]{5}$' }, onSubmit);
    const input = screen.getByLabelText('Regex pattern');

    fireEvent.change(input, { target: { value: '^[0-9{4}$' } });
    expect(screen.getByText(/^Regex error:/)).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    // Validation is async: give the refused submit time to settle before changing the value.
    await new Promise((resolve) => setTimeout(resolve, 100));
    expect(onSubmit).not.toHaveBeenCalled();

    fireEvent.change(input, { target: { value: '^[0-9]{4}$' } });
    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    await waitFor(() => expect(onSubmit).toHaveBeenCalled());
    // Only the fixed pattern reached onSubmit: the first Save was refused.
    expect(onSubmit).toHaveBeenCalledTimes(1);
    expect(submitted(onSubmit, 0).regex).toBe('^[0-9]{4}$');
  });

  // The browser compiles these, reading the unclosed "{5" / "{8" as literal text, so the rule would match nothing.
  it.each(['^[0-9]{5', '^[17][0-9]{8'])('refuses %s, which only a lenient browser compiles, and says why', async (bad) => {
    const onSubmit = vi.fn();
    renderRule({ fieldType: 'postalCode', regex: '^[0-9]{5}$' }, onSubmit);
    fireEvent.change(screen.getByLabelText('Regex pattern'), { target: { value: bad } });
    expect(screen.getByText(/^Regex error: "\{" at position \d+ doesn't start a repetition/)).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    await new Promise((resolve) => setTimeout(resolve, 100));
    expect(onSubmit).not.toHaveBeenCalled();
  });

  // #2787 review: the reason was English whatever the admin's language.
  it('shows the reason in the admin\'s language', () => {
    const fr = readFileSync(
      path.resolve(__dirname, '../../../../backend/pgr-services/src/main/resources/onboarding/l10n/fr_FR/configurator-ui.json'),
      'utf8',
    );
    const app: Record<string, Record<string, string>> = { regex: {} };
    for (const m of JSON.parse(fr) as { code: string; message: string }[]) {
      if (m.code.startsWith('app.regex.')) app.regex[m.code.slice('app.regex.'.length)] = m.message;
    }
    const french = polyglotI18nProvider(() => ({ ...englishMessages, app }), 'fr', [], { allowMissing: true });
    renderRule({ fieldType: 'postalCode', regex: '^[0-9]{5}$' }, vi.fn(), undefined, french);
    fireEvent.change(screen.getByLabelText('Regex pattern'), { target: { value: '^[0-9]{5' } });
    expect(
      screen.getByText('Erreur d\'expression régulière : "{" à la position 7 ne commence pas une répétition comme {5} ou {2,4} (écrivez \\{ pour une accolade littérale)'),
    ).toHaveAttribute('data-i18n-key', 'app.regex.repetition');
  });

  it('saves a pattern that compiles', async () => {
    const onSubmit = vi.fn();
    renderRule({ fieldType: 'postalCode', regex: '^[0-9]{5}$' }, onSubmit);
    fireEvent.change(screen.getByLabelText('Regex pattern'), {
      target: { value: '^(?:[1-9][0-9]{3}|[0-9]{4}-[0-9]{2}|[1-3][0-9]{4}-[0-9]{3})$' },
    });
    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    await waitFor(() => expect(onSubmit).toHaveBeenCalled());
    expect(submitted(onSubmit, 0).regex).toBe('^(?:[1-9][0-9]{3}|[0-9]{4}-[0-9]{2}|[1-3][0-9]{4}-[0-9]{3})$');
  });

  // #2787 review: an empty postal regex was saved, and the forms read it as no rule, back on the deployment's pattern.
  it('refuses to save a required pattern left empty, and says so', async () => {
    const onSubmit = vi.fn();
    const spec = formValidationsDescriptor.fields.find((f) => f.path === 'regex')!;
    expect(spec.required).toBe(true);
    renderRule({ fieldType: 'postalCode', regex: '^[0-9]{5}$' }, onSubmit, spec);
    const input = screen.getByLabelText(/^Regex pattern/);
    fireEvent.change(input, { target: { value: '' } });
    fireEvent.blur(input);
    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    await new Promise((resolve) => setTimeout(resolve, 100));
    expect(onSubmit).not.toHaveBeenCalled();
    expect(screen.getByText('Required')).toBeInTheDocument();

    fireEvent.change(input, { target: { value: '^[0-9]{6}$' } });
    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    await waitFor(() => expect(onSubmit).toHaveBeenCalledTimes(1));
    expect(submitted(onSubmit, 0).regex).toBe('^[0-9]{6}$');
  });

  it('still saves an empty pattern on a field that is not required', async () => {
    const onSubmit = vi.fn();
    renderRule({ countryCode: '+254', mobileNumberRegex: '^[17][0-9]{8}$' }, onSubmit,
      { path: 'mobileNumberRegex', widget: 'regex', label: 'Regex pattern' });
    fireEvent.change(screen.getByLabelText(/^Regex pattern/), { target: { value: '' } });
    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    await waitFor(() => expect(onSubmit).toHaveBeenCalledTimes(1));
  });

  it('leaves an empty value to the field\'s own required rule', () => {
    expect(regexCompiles('', {}, {} as never)).toBeUndefined();
    expect(regexCompiles(undefined, {}, {} as never)).toBeUndefined();
    expect(regexCompiles('(', {}, {} as never)).toMatch(/^Regex error:/);
  });
});
