import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import {
  CoreAdminContext,
  EditContextProvider,
  Form,
  ResourceContextProvider,
  TestMemoryRouter,
  type DataProvider,
  type EditControllerResult,
} from 'ra-core';
import { QueryClient } from '@tanstack/react-query';
import { MdmsEditFields } from './MdmsResourceEdit';

function renderEdit(resource: string, record: Record<string, unknown>, onSubmit: (values: unknown) => void) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <TestMemoryRouter>
      <CoreAdminContext dataProvider={{} as DataProvider} queryClient={queryClient}>
        <ResourceContextProvider value={resource}>
          <EditContextProvider value={{ record } as unknown as EditControllerResult}>
            <Form record={record} onSubmit={onSubmit}>
              <MdmsEditFields />
              <button type="submit">Save</button>
            </Form>
          </EditContextProvider>
        </ResourceContextProvider>
      </CoreAdminContext>
    </TestMemoryRouter>,
  );
}

// #2787 review: a descriptor field was always editable, so the record's key (fieldType for Form Validations) could
// be changed on the edit screen, and mdms-v2 then refused the Save (UNIQUE_KEY_UPDATE_ERR).
describe('MdmsEditFields', () => {
  it('shows the Form Validations key but does not let it change, and saves the rest', async () => {
    const onSubmit = vi.fn();
    renderEdit('form-validations', { id: 'postalCode', fieldType: 'postalCode', regex: '^[0-9]{5}$' }, onSubmit);

    const key = screen.getByLabelText(/^fieldType/);
    expect(key).toBeDisabled();
    expect(key).toHaveValue('postalCode');
    const regex = screen.getByLabelText(/^Regex pattern/);
    expect(regex).toBeEnabled();

    fireEvent.change(regex, { target: { value: '^[0-9]{6}$' } });
    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    await waitFor(() => expect(onSubmit).toHaveBeenCalled());
    expect(onSubmit.mock.calls[0][0]).toMatchObject({ fieldType: 'postalCode', regex: '^[0-9]{6}$' });
  });

  it('locks the key on other descriptor screens too', () => {
    renderEdit('mobile-number-validation', { id: '+254', countryCode: '+254', mobileNumberRegex: '^[17][0-9]{8}$' }, vi.fn());
    expect(screen.getByLabelText(/^countryCode/)).toBeDisabled();
    expect(screen.getByLabelText(/^Regex pattern/)).toBeEnabled();
  });
});
