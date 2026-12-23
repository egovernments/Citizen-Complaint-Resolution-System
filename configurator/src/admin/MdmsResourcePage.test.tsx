import { QueryClient } from '@tanstack/react-query';
import { act, fireEvent, render, screen, within } from '@testing-library/react';
import { CoreAdminContext, ResourceContextProvider, TestMemoryRouter, testDataProvider } from 'ra-core';
import { describe, expect, it, vi } from 'vitest';
import { MdmsResourcePage } from './MdmsResourcePage';
import { KEYLESS_CARTO_NOTE } from './themeEditor/mapConfigRules';

vi.mock('@/hooks/useSchemaDefinition', () => ({
  useSchemaDefinition: () => ({
    definition: {
      'x-unique': ['code'],
      properties: {
        code: { type: 'string' },
        baseMapTheme: { type: 'string', enum: ['osm', 'voyager', 'light', 'dark'] },
      },
    },
  }),
}));

async function renderList(baseMapTheme: string, tileUrl?: string, resource = 'map-config') {
  const data = [{ id: 'DEFAULT', code: 'DEFAULT', baseMapTheme, tileUrl }];
  const update = vi.fn(async (_resource, { data }) => ({ data }));
  const dataProvider = testDataProvider({ getList: vi.fn().mockResolvedValue({ data, total: data.length }), update });
  render(
    <TestMemoryRouter>
      <CoreAdminContext dataProvider={dataProvider} queryClient={new QueryClient()}>
        <ResourceContextProvider value={resource}>
          <MdmsResourcePage />
        </ResourceContextProvider>
      </CoreAdminContext>
    </TestMemoryRouter>,
  );
  await screen.findByText('DEFAULT');
  return update;
}

describe('Base Map Theme on the Map Configuration list (#2896)', () => {
  it('shows the warning after changing osm to dark inline without reopening the list', async () => {
    const update = await renderList('osm');
    const row = screen.getByRole('row', { name: /DEFAULT/ });
    const theme = within(row).getByRole('combobox');
    expect(theme).toHaveTextContent('osm');
    expect(screen.queryByText(KEYLESS_CARTO_NOTE)).toBeNull();

    // Radix uses these layout APIs when opening the menu in jsdom.
    vi.stubGlobal('ResizeObserver', undefined);
    HTMLElement.prototype.scrollIntoView = vi.fn();
    try {
      fireEvent.keyDown(theme, { key: 'Enter' });
      const dark = await screen.findByRole('option', { name: 'dark' });
      vi.useFakeTimers();
      fireEvent.click(dark);
      // The grid allows five seconds to undo before saving through react-admin.
      await act(async () => { await vi.advanceTimersByTimeAsync(5000); });
    } finally {
      vi.useRealTimers();
      vi.unstubAllGlobals();
      Reflect.deleteProperty(HTMLElement.prototype, 'scrollIntoView');
    }

    expect(update).toHaveBeenCalledWith('map-config', expect.objectContaining({
      id: 'DEFAULT', data: expect.objectContaining({ baseMapTheme: 'dark' }),
    }));
    expect(await screen.findByText(KEYLESS_CARTO_NOTE)).toBeVisible();
    expect(theme).toHaveTextContent('dark');
  });

  it.each(['voyager', 'light', 'dark'])('warns about the fallback and keeps %s selected', async theme => {
    await renderList(theme);
    expect(screen.getByText(KEYLESS_CARTO_NOTE)).toBeVisible();
    const row = screen.getByRole('row', { name: /DEFAULT/ });
    expect(within(row).getByRole('combobox')).toHaveTextContent(theme);
  });

  it.each([
    ['osm', undefined],
    ['dark', 'https://basemaps.cartocdn.com/dark_all/{z}/{x}/{y}.png?key=abc'],
    ['light', 'https://tiles.example.org/{z}/{x}/{y}.png'],
  ])('does not warn when %s needs no fallback', async (theme, url) => {
    await renderList(theme, url);
    expect(screen.queryByText(KEYLESS_CARTO_NOTE)).toBeNull();
  });

  it('also warns when a custom URL overrides osm with keyless CARTO tiles', async () => {
    await renderList('osm', 'https://basemaps.cartocdn.com/light_all/{z}/{x}/{y}.png');
    expect(screen.getByText(KEYLESS_CARTO_NOTE)).toBeVisible();
  });

  it('does not show map warnings on unrelated master lists', async () => {
    await renderList('dark', undefined, 'form-validations');
    expect(screen.queryByText(KEYLESS_CARTO_NOTE)).toBeNull();
  });
});
