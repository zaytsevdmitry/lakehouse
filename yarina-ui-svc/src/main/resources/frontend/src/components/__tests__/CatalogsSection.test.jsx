import React from 'react';
import { act, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import CatalogsSection from '../CatalogsSection.jsx';
import {
  fetchConstraints,
  fetchDataSet,
  fetchDataSource,
  fetchLineage,
  fetchStates,
} from '../../api.js';

vi.mock('../../api.js', () => ({
  fetchCatalogTree: vi.fn(),
  fetchDataSet: vi.fn(),
  fetchConstraints: vi.fn(),
  fetchLineage: vi.fn(),
  fetchDataSource: vi.fn(),
  fetchStates: vi.fn(),
  fetchScript: vi.fn(),
  fetchDataSetModelScript: vi.fn(),
}));

const TREE = [
  {
    keyName: 'pg',
    badge: 2,
    children: [
      {
        keyName: 'public',
        badge: 2,
        children: [
          { keyName: 'ds.orders', tableName: 'orders', badge: 0, children: [] },
          { keyName: 'ds.users', tableName: 'users', badge: 0, children: [] },
        ],
      },
      {
        keyName: 'sales',
        badge: 1,
        children: [
          { keyName: 'ds.invoices', tableName: 'invoices', badge: 0, children: [] },
        ],
      },
    ],
  },
  {
    keyName: 'mysql',
    badge: 1,
    children: [
      {
        keyName: 'analytics',
        badge: 1,
        children: [
          { keyName: 'ds.events', tableName: 'events', badge: 0, children: [] },
        ],
      },
    ],
  },
];

function renderCatalog(props = {}) {
  return render(
    <CatalogsSection
      catalogs={TREE}
      error=""
      loading={false}
      onRefresh={() => {}}
      {...props}
    />
  );
}

async function typeFilter(value) {
  const input = screen.getByLabelText('Filter');
  fireEvent.change(input, { target: { value } });
  // filter is debounced (200ms)
  await act(async () => {
    await new Promise((r) => setTimeout(r, 250));
  });
}

describe('CatalogsSection tree filter', () => {
  it('pins the filter above the scrollable tree container', () => {
    const { container } = renderCatalog();
    const pane = container.querySelector('.catalog-pane--tree');
    const filter = pane.querySelector('.catalog-tree-filter');
    const scroll = pane.querySelector('.catalog-tree-scroll');
    expect(filter).not.toBeNull();
    expect(scroll).not.toBeNull();
    expect(filter.nextElementSibling).toBe(scroll);
    expect(scroll.querySelector('.tree')).not.toBeNull();
  });

  beforeEach(() => {
    vi.useRealTimers();
    fetchDataSet.mockResolvedValue({ keyName: 'ds.orders', columnSchema: [], constraints: {} });
    fetchConstraints.mockResolvedValue([]);
    fetchStates.mockResolvedValue([]);
    fetchLineage.mockResolvedValue({ columns: [], referencedDataSet: [] });
    fetchDataSource.mockResolvedValue(null);
  });
  afterEach(() => {
    vi.useRealTimers();
  });

  it('filters by dataset name (case-insensitive, trim) and shows context ancestors', async () => {
    renderCatalog();
    // schema nodes are collapsed by default (depth 1) - expand to confirm initial state
    // datasource pg is expanded (depth 0)
    expect(screen.getByText('pg')).toBeInTheDocument();

    await typeFilter('  ORDERS  ');

    expect(screen.getByText('orders')).toBeInTheDocument();
    expect(screen.getByText('public')).toBeInTheDocument();
    expect(screen.getByText('pg')).toBeInTheDocument();
    // non-matching siblings/branches hidden
    expect(screen.queryByText('users')).not.toBeInTheDocument();
    expect(screen.queryByText('invoices')).not.toBeInTheDocument();
    expect(screen.queryByText('sales')).not.toBeInTheDocument();
    expect(screen.queryByText('mysql')).not.toBeInTheDocument();
    expect(screen.queryByText('events')).not.toBeInTheDocument();
  });

  it('shows all datasets when schema matches', async () => {
    renderCatalog();
    await typeFilter('public');

    expect(screen.getByText('public')).toBeInTheDocument();
    expect(screen.getByText('orders')).toBeInTheDocument();
    expect(screen.getByText('users')).toBeInTheDocument();
    // other schema in same source hidden
    expect(screen.queryByText('sales')).not.toBeInTheDocument();
    expect(screen.queryByText('invoices')).not.toBeInTheDocument();
  });

  it('shows whole source branch when source matches', async () => {
    renderCatalog();
    await typeFilter('mysql');

    expect(screen.getByText('mysql')).toBeInTheDocument();
    expect(screen.getByText('analytics')).toBeInTheDocument();
    expect(screen.getByText('events')).toBeInTheDocument();
    expect(screen.queryByText('pg')).not.toBeInTheDocument();
  });

  it('shows empty state when nothing matches and clears back to full tree', async () => {
    renderCatalog();
    await typeFilter('zzzzzz');

    expect(screen.getByText(/No matches for "zzzzzz"/)).toBeInTheDocument();
    expect(screen.queryByText('pg')).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: 'Clear' }));
    // Clear updates filterQuery immediately but debouncedQuery follows after debounce
    await act(async () => {
      await new Promise((r) => setTimeout(r, 250));
    });

    expect(screen.queryByText(/No matches/)).not.toBeInTheDocument();
    expect(screen.getByText('pg')).toBeInTheDocument();
    expect(screen.getByText('mysql')).toBeInTheDocument();
  });

  it('keeps filter when catalogs are refreshed and does not reset selection when filtered out', async () => {
    const { rerender } = renderCatalog();
    // datasource is expanded by default (depth 0); schema is collapsed (depth 1)
    fireEvent.click(screen.getByText('public')); // expand schema
    fireEvent.click(screen.getByText('orders')); // select dataset
    expect(screen.getByRole('button', { name: 'Dataset' })).toBeInTheDocument();
    expect(screen.queryByText('Select an item in the tree.')).not.toBeInTheDocument();

    await typeFilter('mysql'); // hides orders
    expect(screen.queryByText('orders')).not.toBeInTheDocument();
    // selection should not be reset; right pane still shows selected dataset tabs
    expect(screen.queryByText('Select an item in the tree.')).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Dataset' })).toBeInTheDocument();

    // refresh tree (same data) keeps filter
    rerender(
      <CatalogsSection
        catalogs={[...TREE]}
        error=""
        loading={false}
        onRefresh={() => {}}
      />
    );
    expect(screen.getByLabelText('Filter')).toHaveValue('mysql');
    expect(screen.queryByText('orders')).not.toBeInTheDocument();
    expect(screen.getByText('mysql')).toBeInTheDocument();
  });
});
