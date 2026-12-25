import React from 'react';
import { describe, expect, it, beforeEach, vi } from 'vitest';
import { act, render, screen, fireEvent, waitFor, within } from '@testing-library/react';
import LineageTab, { buildLineageLayout } from '../LineageTab';
import RelationsTab, { buildRelationsLayout } from '../RelationsTab';
import { fetchLineage, fetchDataSet } from '../../api.js';

vi.mock('../../api.js', () => ({
  fetchLineage: vi.fn(),
  fetchDataSet: vi.fn(),
}));

// jsdom does not implement SVG geometry; React Flow measures edge labels with it.
if (!SVGElement.prototype.getBBox) {
  SVGElement.prototype.getBBox = () => ({ x: 0, y: 0, width: 0, height: 0 });
}

const CENTER = 'orders';
const CUSTOMER = 'customer';

const CUSTOMER_DS = {
  keyName: CUSTOMER,
  dataSourceKeyName: 'pg',
  databaseSchemaName: 'public',
  tableName: 'customer',
  columnSchema: [{ name: 'id', dataType: 'int' }],
  constraints: {},
};

const ORDERS_DS = {
  keyName: CENTER,
  dataSourceKeyName: 'pg',
  databaseSchemaName: 'public',
  tableName: 'orders',
  columnSchema: [{ name: 'id', dataType: 'int' }],
  constraints: {
    fk_customer: { type: 'foreign', columns: 'customer_id', reference: { dataSetKeyName: CUSTOMER } },
  },
};

const UPSTREAM_DS = {
  keyName: 'upstream',
  dataSourceKeyName: 'pg',
  databaseSchemaName: 'raw',
  tableName: 'upstream_orders',
};

const LINEAGE = {
  vertices: ['root_source', 'upstream', CENTER, 'downstream', 'leaf_receiver'],
  edges: [
    { from: 'root_source', to: 'upstream' },
    { from: 'upstream', to: CENTER },
    { from: CENTER, to: 'downstream' },
    { from: 'downstream', to: 'leaf_receiver' },
  ],
};

function nodeById(nodes, key) {
  return nodes.find((n) => n.id === `node:${key}`);
}

function flowNode(container, key) {
  return container.querySelector(`.react-flow__node[data-id="node:${key}"]`);
}

beforeEach(() => {
  fetchLineage.mockReset();
  fetchDataSet.mockReset();
  fetchLineage.mockResolvedValue(LINEAGE);
  fetchDataSet.mockImplementation(async (key) => ({
    [CENTER]: ORDERS_DS,
    [CUSTOMER]: CUSTOMER_DS,
    upstream: UPSTREAM_DS,
  }[key] || null));
});

describe('buildLineageLayout', () => {
  it('places incoming data sets on the left and outgoing ones on the right', () => {
    const { nodes } = buildLineageLayout(CENTER, LINEAGE.vertices, LINEAGE.edges);

    expect(nodeById(nodes, CENTER).position).toEqual({ x: 0, y: 0 });
    expect(nodeById(nodes, 'upstream').position.x).toBeLessThan(0);
    expect(nodeById(nodes, 'root_source').position.x).toBeLessThan(nodeById(nodes, 'upstream').position.x);
    expect(nodeById(nodes, 'downstream').position.x).toBeGreaterThan(0);
    expect(nodeById(nodes, 'leaf_receiver').position.x).toBeGreaterThan(nodeById(nodes, 'downstream').position.x);
  });

  it('keeps every vertex of the response on the canvas', () => {
    const { nodes } = buildLineageLayout(CENTER, [...LINEAGE.vertices, 'floating'], LINEAGE.edges);
    expect(nodes).toHaveLength(LINEAGE.vertices.length + 1);
    expect(nodeById(nodes, 'floating')).toBeDefined();
  });
});

describe('LineageTab', () => {
  it('offers auto-layout modes and toggles full screen', async () => {
    const { container } = render(<LineageTab dataSetKeyName={CENTER} />);

    expect(await screen.findByText(CENTER)).toBeInTheDocument();
    const layoutSelect = screen.getByRole('combobox', { name: 'Auto layout' });
    expect(layoutSelect).toHaveValue('default');
    expect([...layoutSelect.options].map((option) => option.value))
      .toEqual(['default', 'aligned', 'reverse']);
    expect(screen.queryByRole('button', { name: 'Auto layout' })).not.toBeInTheDocument();
    expect(flowNode(container, CENTER).querySelector('.lineage-handle--source').className)
      .toContain('react-flow__handle-right');

    fireEvent.change(layoutSelect, { target: { value: 'aligned' } });
    expect(layoutSelect).toHaveValue('aligned');
    await waitFor(() => {
      const rootX = Number(flowNode(container, 'root_source').style.transform.match(/translate\((-?\d+)px/)[1]);
      const leafX = Number(flowNode(container, 'leaf_receiver').style.transform.match(/translate\((-?\d+)px/)[1]);
      expect(rootX).toBeLessThan(leafX);
    });
    expect(flowNode(container, CENTER).querySelector('.lineage-handle--source').className)
      .toContain('react-flow__handle-right');

    fireEvent.change(layoutSelect, { target: { value: 'reverse' } });
    expect(layoutSelect).toHaveValue('reverse');
    await waitFor(() => {
      expect(flowNode(container, CENTER).querySelector('.lineage-handle--source').className)
        .toContain('react-flow__handle-left');
    });

    const host = container.querySelector('.lineage-host');
    expect(host).not.toHaveClass('diagram-fullscreen');

    fireEvent.click(screen.getByRole('button', { name: '<-->' }));
    await waitFor(() => expect(host).toHaveClass('diagram-fullscreen'));

    fireEvent.click(screen.getByRole('button', { name: '>-<' }));
    await waitFor(() => expect(host).not.toHaveClass('diagram-fullscreen'));
  });

  it('marks the nodes as draggable for manual rearrangement', async () => {
    render(<LineageTab dataSetKeyName={CENTER} />);
    const nodeEl = (await screen.findByText(CENTER)).closest('.react-flow__node');
    expect(nodeEl).not.toBeNull();
    expect(nodeEl).toHaveClass('draggable');
    expect(nodeEl).not.toHaveClass('nodrag');
  });

  it('loads a depth-limited cone and hides modelling-only buttons', async () => {
    render(<LineageTab dataSetKeyName={CENTER} />);
    await screen.findByText(CENTER);
    expect(fetchLineage).toHaveBeenCalledWith(CENTER, { upstreamDepth: 1, downstreamDepth: 1 });
    expect(screen.queryByRole('button', { name: 'Add' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Edit' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Remove' })).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Add sources' })).toBeDisabled();
  });

  it('adds directional sources and receivers with the selected depth', async () => {
    render(<LineageTab dataSetKeyName={CENTER} />);
    fireEvent.click((await screen.findByText(CENTER)).closest('.react-flow__node'));
    fireEvent.change(screen.getByRole('combobox', { name: 'Depth' }), { target: { value: '2' } });

    fetchLineage.mockImplementation(async (key, options) => {
      if (options.upstreamDepth === 2 && options.downstreamDepth === 0) {
        return { vertices: ['deep_source'], edges: [{ from: 'deep_source', to: key }] };
      }
      return LINEAGE;
    });
    fireEvent.click(screen.getByRole('button', { name: 'Add sources' }));
    expect(await screen.findByText('deep_source')).toBeInTheDocument();
    expect(fetchLineage).toHaveBeenCalledWith(CENTER, { upstreamDepth: 2, downstreamDepth: 0 });

    fetchLineage.mockImplementation(async (key, options) => {
      if (options.upstreamDepth === 0 && options.downstreamDepth === 2) {
        return { vertices: ['deep_receiver'], edges: [{ from: key, to: 'deep_receiver' }] };
      }
      return LINEAGE;
    });
    fireEvent.click(screen.getByRole('button', { name: 'Add receivers' }));
    expect(await screen.findByText('deep_receiver')).toBeInTheDocument();
    expect(fetchLineage).toHaveBeenCalledWith(CENTER, { upstreamDepth: 0, downstreamDepth: 2 });
  });

  it('preloads metadata for all graph vertices so cards show full table names on load', async () => {
    const { container } = render(<LineageTab dataSetKeyName={CENTER} />);
    await waitFor(() => {
      const calls = fetchDataSet.mock.calls.map(([key]) => key);
      expect(calls.sort()).toEqual([...LINEAGE.vertices].sort());
    });
    await waitFor(() => {
      expect(flowNode(container, CENTER).querySelector('.lineage-node-title'))
        .toHaveTextContent('pg.public.orders');
    });
    expect(flowNode(container, CENTER).querySelector('.lineage-node-kind')).toHaveTextContent(CENTER);
    expect(flowNode(container, 'upstream').querySelector('.lineage-node-title'))
      .toHaveTextContent('pg.raw.upstream_orders');
    expect(flowNode(container, CENTER).querySelector('.lineage-node').getAttribute('title'))
      .toBe('pg.public.orders');
    expect(flowNode(container, 'root_source').querySelector('.lineage-node').getAttribute('title'))
      .toBe('root_source');
    expect(container.textContent).not.toContain('DATASET');
  });

  it('highlights the center data set and shows its table, key and two Copy buttons in the selection panel', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true });
    const { container } = render(<LineageTab dataSetKeyName={CENTER} />);
    await waitFor(() => expect(flowNode(container, CENTER)).not.toBeNull());
    expect(flowNode(container, CENTER).querySelector('.lineage-node')).toHaveClass('lineage-node--center');
    expect(flowNode(container, 'upstream').querySelector('.lineage-node'))
      .not.toHaveClass('lineage-node--center');
    expect(flowNode(container, 'root_source').querySelector('.lineage-node'))
      .toHaveClass('lineage-node--root');
    expect(flowNode(container, 'leaf_receiver').querySelector('.lineage-node'))
      .toHaveClass('lineage-node--leaf');
    expect(container.querySelector('.lineage-popover')).toBeNull();

    const panel = container.querySelector('.lineage-selection-panel');
    expect(within(panel).getByText(`Datasets: ${LINEAGE.vertices.length}`)).toBeInTheDocument();

    fireEvent.click(flowNode(container, CENTER));
    await waitFor(() => expect(within(panel).getByText('pg.public.orders')).toHaveClass('lineage-selection-table'));
    expect(within(panel).getByText(CENTER)).toHaveClass('lineage-selection-key');
    expect(within(panel).getAllByRole('button', { name: /^Copy/ })).toHaveLength(2);
    expect(within(panel).getByText('In: 2')).toBeInTheDocument();
    expect(within(panel).getByText('Out: 2')).toBeInTheDocument();
    expect(within(panel).getByText('Chain: 5')).toBeInTheDocument();

    fireEvent.click(within(panel).getByRole('button', { name: 'Copy full table name' }));
    await waitFor(() => expect(writeText).toHaveBeenCalledWith('pg.public.orders'));
    fireEvent.click(within(panel).getByRole('button', { name: 'Copy data set key name' }));
    await waitFor(() => expect(writeText).toHaveBeenCalledWith(CENTER));

    fireEvent.click(flowNode(container, 'upstream'));
    await waitFor(() => expect(within(panel).getByText('pg.raw.upstream_orders')).toBeInTheDocument());

    // Re-selecting a cached data set does not trigger another catalog request.
    fireEvent.click(flowNode(container, CENTER));
    expect(fetchDataSet.mock.calls.filter(([key]) => key === CENTER)).toHaveLength(1);
  });

  it('shows Loading... in the selection panel until the data set metadata arrives', async () => {
    const pending = [];
    fetchDataSet.mockImplementation(() => new Promise((done) => { pending.push(done); }));
    const { container } = render(<LineageTab dataSetKeyName={CENTER} />);
    await waitFor(() => expect(flowNode(container, CENTER)).not.toBeNull());
    fireEvent.click(flowNode(container, CENTER));
    expect(await screen.findByText('Loading...')).toBeInTheDocument();

    await act(async () => { pending.forEach((done) => done(ORDERS_DS)); });
    await waitFor(() => {
      expect(within(container.querySelector('.lineage-selection-panel')).getByText('pg.public.orders'))
        .toBeInTheDocument();
    });
  });
});

describe('buildRelationsLayout', () => {
  it('keeps the selected table on the left and referenced tables on the right', () => {
    const nodes = buildRelationsLayout(ORDERS_DS, [CUSTOMER_DS]);

    expect(nodes[0].position).toEqual({ x: 0, y: 0 });
    expect(nodes[0].id).toBe(`node:${CENTER}`);
    expect(nodes[1].position.x).toBeGreaterThan(0);
  });
});

describe('RelationsTab', () => {
  it('renders the referenced table at the right and toggles full screen', async () => {
    const { container } = render(<RelationsTab dataSet={ORDERS_DS} />);

    expect(await screen.findByText(CUSTOMER)).toBeInTheDocument();
    expect(await screen.findByText('fk_customer')).toBeInTheDocument();
    expect(screen.getByText(CUSTOMER).closest('.react-flow__node')).toHaveClass('draggable');

    const host = container.querySelector('.relations-host');
    expect(host).not.toHaveClass('diagram-fullscreen');

    fireEvent.click(screen.getByRole('button', { name: '<-->' }));
    await waitFor(() => expect(host).toHaveClass('diagram-fullscreen'));

    fireEvent.click(screen.getByRole('button', { name: '>-<' }));
    await waitFor(() => expect(host).not.toHaveClass('diagram-fullscreen'));
  });
});
