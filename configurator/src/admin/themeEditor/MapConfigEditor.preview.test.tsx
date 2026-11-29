import { describe, it, expect } from 'vitest';
import { render } from '@testing-library/react';
import { MapPreview } from './MapConfigEditor';

// The preview draws real Leaflet in jsdom, so the credit line is the one the
// attribution control actually shows (#2804).
const credit = (container: HTMLElement) => container.querySelector('.leaflet-control-attribution')?.textContent ?? null;

describe('Map Configuration preview credit (#2804)', () => {
  it('shows the OpenStreetMap credit the citizen map shows', () => {
    const { container } = render(<MapPreview data={{ code: 'DEFAULT' }} setField={() => {}} />);
    expect(credit(container)).toMatch(/© OpenStreetMap contributors/);
  });

  it('follows a custom tile URL and its credit line', () => {
    const { container, rerender } = render(
      <MapPreview data={{ tileUrl: 'https://tiles.example.org/{z}/{x}/{y}.png' }} setField={() => {}} />,
    );
    expect(credit(container)).toMatch(/© tiles\.example\.org/);
    expect(credit(container)).not.toMatch(/OpenStreetMap contributors/);

    rerender(<MapPreview data={{ tileUrl: 'https://tiles.example.org/{z}/{x}/{y}.png', tileAttribution: 'Example tiles' }} setField={() => {}} />);
    expect(credit(container)).toMatch(/Example tiles/);
    expect(credit(container)).not.toMatch(/tiles\.example\.org/);
  });

  // Review of #2819: Leaflet writes the credit with innerHTML.
  it('shows markup in a custom credit line as text, and creates no element from it', () => {
    const attack = '<img src=x onerror=alert(document.cookie)>';
    const { container } = render(
      <MapPreview data={{ tileUrl: 'https://tiles.example.org/{z}/{x}/{y}.png', tileAttribution: attack }} setField={() => {}} />,
    );
    const control = container.querySelector('.leaflet-control-attribution')!;
    expect(control.querySelector('img')).toBeNull();
    expect(control.textContent).toContain(attack);
  });

  it('keeps the links in the built-in credit and in a custom one', () => {
    const { container, rerender } = render(<MapPreview data={{ code: 'DEFAULT' }} setField={() => {}} />);
    const links = () => [...container.querySelectorAll('.leaflet-control-attribution a')].map((a) => a.getAttribute('href'));
    expect(links()).toContain('https://www.openstreetmap.org/copyright');

    rerender(
      <MapPreview
        data={{ tileUrl: 'https://tiles.example.org/{z}/{x}/{y}.png', tileAttribution: '&copy; <a href="https://example.org/copyright" onclick="steal()">Example</a>' }}
        setField={() => {}}
      />,
    );
    expect(links()).toContain('https://example.org/copyright');
    expect(container.querySelector('.leaflet-control-attribution a[onclick]')).toBeNull();
  });
});
