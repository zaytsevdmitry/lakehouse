import React from 'react';
import { readFileSync } from 'node:fs';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, render, screen, fireEvent, waitFor, within } from '@testing-library/react';
import DataLineageCanvas, {
  EDGE_CURVATURE,
  FIT_VIEW_OPTIONS,
  GROUP_PAD_TOP,
  GROUP_PAD_X,
  buildLineageLayout,
  buildLineageLayoutAligned,
  buildLineageLayoutReverse,
  buildLineageLayoutSourced,
  collectAbsoluteDatasetPositions,
  depthValue,
  keyOfNode,
  lineageDataSourceName,
  lineageTableFullName,
} from '../DataLineageCanvas.jsx';

if (!SVGElement.prototype.getBBox) {
  SVGElement.prototype.getBBox = () => ({ x: 0, y: 0, width: 0, height: 0 });
}

const NODES = [
  { id: 'node:orders', type: 'lineageNode', position: { x: 0, y: 0 }, data: { keyName: 'orders', label: 'orders', center: true } },
  { id: 'node:customer', type: 'lineageNode', position: { x: -310, y: 0 }, data: { keyName: 'customer', label: 'customer' } },
  { id: 'node:mart', type: 'lineageNode', position: { x: 310, y: 0 }, data: { keyName: 'mart', label: 'mart', missing: true } },
];

const EDGES = [
  { id: 'edge:customer:orders', source: 'node:customer', target: 'node:orders' },
  { id: 'edge:orders:mart', source: 'node:orders', target: 'node:mart' },
];

function renderCanvas(props = {}) {
  return render(
    <DataLineageCanvas nodes={NODES} edges={EDGES} centerKeyName="orders" {...props} />,
  );
}

describe('DataLineageCanvas', () => {
  it('renders shared controls, selection panel and root/leaf markers', async () => {
    const { container } = renderCanvas({ mode: 'view' });
    await screen.findByText('orders');

    expect(screen.getByRole('button', { name: 'Add sources' })).toBeDisabled();
    expect(screen.getByRole('button', { name: 'Add receivers' })).toBeDisabled();
    expect(screen.getByRole('combobox', { name: 'Depth' })).toHaveValue('1');
    expect(screen.queryByRole('button', { name: 'Auto layout' })).not.toBeInTheDocument();
    expect(screen.getByRole('combobox', { name: 'Auto layout' })).toHaveValue('default');
    expect(screen.getByRole('button', { name: '<-->' })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Add' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Edit' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Remove' })).not.toBeInTheDocument();

    const overlay = container.querySelector('.lineage-overlay');
    expect(overlay.querySelector('.lineage-toolbar')).not.toBeNull();
    const panel = overlay.querySelector('.lineage-selection-panel');
    expect(panel).not.toBeNull();
    expect(within(panel).getByText('Datasets: 3')).toBeInTheDocument();
    expect(container.querySelector('.lineage-popover')).toBeNull();

    const centerNode = container.querySelector('.react-flow__node[data-id="node:orders"] .lineage-node');
    const customerNode = container.querySelector('.react-flow__node[data-id="node:customer"] .lineage-node');
    const martNode = container.querySelector('.react-flow__node[data-id="node:mart"] .lineage-node');
    expect(centerNode).toHaveClass('lineage-node--center');
    expect(customerNode).toHaveClass('lineage-node--root');
    expect(martNode).toHaveClass('lineage-node--leaf');
    expect(martNode).toHaveClass('lineage-node--missing');
    expect(container.textContent).not.toContain('DATASET');
    expect(centerNode.querySelector('.lineage-node-title')).toHaveTextContent('orders');
    expect(centerNode.querySelector('.lineage-node-kind')).toBeNull();
    expect(centerNode.getAttribute('title')).toBe('orders');
    expect(centerNode.querySelector('.lineage-node-title').getAttribute('title')).toBeNull();
  });

  it('passes the selected key name and depth to add callbacks', async () => {
    const onAddSources = vi.fn();
    const onAddReceivers = vi.fn();
    renderCanvas({ mode: 'view', onAddSources, onAddReceivers });
    fireEvent.click((await screen.findByText('mart')).closest('.react-flow__node'));

    const addSources = screen.getByRole('button', { name: 'Add sources' });
    const addReceivers = screen.getByRole('button', { name: 'Add receivers' });
    await waitFor(() => expect(addSources).not.toBeDisabled());
    fireEvent.click(addSources);
    expect(onAddSources).toHaveBeenCalledWith('mart', 1);

    fireEvent.change(screen.getByRole('combobox', { name: 'Depth' }), { target: { value: 'All' } });
    fireEvent.click(addReceivers);
    expect(onAddReceivers).toHaveBeenCalledWith('mart', null);
  });

  it('renders edit tools only in edit mode and honors readOnly', async () => {
    const { rerender } = renderCanvas({ mode: 'edit', canAdd: true });
    await screen.findByText('orders');
    expect(screen.getByRole('button', { name: 'Add' })).not.toBeDisabled();
    expect(screen.getByRole('button', { name: 'Edit' })).toBeDisabled();

    fireEvent.click((await screen.findByText('customer')).closest('.react-flow__node'));
    await waitFor(() => expect(screen.getByRole('button', { name: 'Edit' })).not.toBeDisabled());

    rerender(
      <DataLineageCanvas
        mode="edit"
        readOnly
        nodes={NODES}
        edges={EDGES}
        centerKeyName="orders"
        canAdd
      />,
    );
    expect(screen.queryByRole('button', { name: 'Add' })).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Add sources' })).toBeDisabled();
  });

  it('computes layered positions on auto layout and offers modes in order', async () => {
    const onAutoLayout = vi.fn();
    renderCanvas({ mode: 'view', onAutoLayout });
    await screen.findByText('orders');
    const layoutSelect = screen.getByRole('combobox', { name: 'Auto layout' });
    expect([...layoutSelect.options].map((option) => [option.value, option.textContent])).toEqual([
      ['default', 'Default'],
      ['aligned', 'Aligned (Left-to-Right)'],
      ['reverse', 'Reverse (Right-to-Left)'],
      ['sourced', 'Sourced'],
    ]);

    fireEvent.change(layoutSelect, { target: { value: 'aligned' } });
    expect(onAutoLayout).toHaveBeenLastCalledWith({
      customer: { x: 0, y: 0 },
      orders: { x: 310, y: 0 },
      mart: { x: 620, y: 0 },
    });

    fireEvent.change(layoutSelect, { target: { value: 'reverse' } });
    fireEvent.change(layoutSelect, { target: { value: 'default' } });
    expect(onAutoLayout).toHaveBeenCalledWith(expect.objectContaining({
      orders: { x: 0, y: 0 },
      customer: { x: -310, y: 0 },
      mart: { x: 310, y: 0 },
    }));
  });

  it('toggles fullscreen', async () => {
    const { container } = renderCanvas();
    await screen.findByText('orders');
    const host = container.querySelector('.lineage-host');
    fireEvent.click(screen.getByRole('button', { name: '<-->' }));
    expect(host).toHaveClass('diagram-fullscreen');
    fireEvent.click(screen.getByRole('button', { name: '>-<' }));
    expect(host).not.toHaveClass('diagram-fullscreen');
  });

  it('shows table name as card title, key name as subtitle and both names in the selection panel', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true });
    const longKey = 'domain.very_long_data_set_key_name_without_truncation';
    const fullTableName = 'pg.public.long_table_name';
    const nodes = [
      {
        id: `node:${longKey}`,
        type: 'lineageNode',
        position: { x: 0, y: 0 },
        data: { keyName: longKey, label: longKey },
      },
    ];
    const metadataByKey = {
      [longKey]: { dataSourceKeyName: 'pg', databaseSchemaName: 'public', tableName: 'long_table_name' },
    };
    const { container } = render(
      <DataLineageCanvas nodes={nodes} edges={[]} centerKeyName={longKey} metadataByKey={metadataByKey} />,
    );
    const card = container.querySelector('.lineage-node');
    expect(card.querySelector('.lineage-node-title')).toHaveTextContent(fullTableName);
    expect(card.querySelector('.lineage-node-kind')).toHaveTextContent(longKey);
    expect(card.getAttribute('title')).toBe(fullTableName);
    expect(container.textContent).not.toContain('DATASET');
    expect(container.querySelector('.lineage-popover')).toBeNull();

    const panelBefore = container.querySelector('.lineage-selection-panel');
    expect(within(panelBefore).getByText('Datasets: 1')).toBeInTheDocument();

    fireEvent.click(card.closest('.react-flow__node'));
    const panel = await waitFor(() => container.querySelector('.lineage-selection-panel'));
    expect(within(panel).getByText(fullTableName)).toHaveClass('lineage-selection-table');
    expect(within(panel).getByText(longKey)).toHaveClass('lineage-selection-key');
    expect(within(panel).getAllByRole('button', { name: /^Copy/ })).toHaveLength(2);

    fireEvent.click(within(panel).getByRole('button', { name: 'Copy full table name' }));
    await waitFor(() => expect(writeText).toHaveBeenCalledWith(fullTableName));
    fireEvent.click(within(panel).getByRole('button', { name: 'Copy data set key name' }));
    await waitFor(() => expect(writeText).toHaveBeenCalledWith(longKey));

    // Panel sits below the toolbar inside the same upper-left overlay.
    expect(panel.parentElement).toBe(container.querySelector('.lineage-overlay'));
    expect(panel.previousElementSibling).toBe(container.querySelector('.lineage-toolbar'));
  });

  it('falls back to keyName on the card and disables table Copy when metadata is absent', async () => {
    const { container } = renderCanvas();
    const card = container.querySelector('.react-flow__node[data-id="node:mart"] .lineage-node');
    expect(card.querySelector('.lineage-node-title')).toHaveTextContent('mart');
    expect(card.querySelector('.lineage-node-kind')).toBeNull();
    expect(card.getAttribute('title')).toBe('mart');
    expect(card.querySelector('.lineage-node-warn')).toHaveTextContent('dataset file not found');

    fireEvent.click(card.closest('.react-flow__node'));
    const panel = await waitFor(() => container.querySelector('.lineage-selection-panel'));
    expect(within(panel).getByRole('button', { name: 'Copy full table name' })).toBeDisabled();
    expect(within(panel).getByRole('button', { name: 'Copy data set key name' })).not.toBeDisabled();
  });

  it('shows a loading hint in the selection panel while metadata is still loading', async () => {
    const { container } = renderCanvas({ metadataLoadingByKey: { customer: true } });
    fireEvent.click((await screen.findByText('customer')).closest('.react-flow__node'));
    const panel = await waitFor(() => container.querySelector('.lineage-selection-panel'));
    expect(within(panel).getByText('Loading...')).toBeInTheDocument();
    expect(within(panel).getByRole('button', { name: 'Copy full table name' })).toBeDisabled();
  });

  it('shows total dataset count and chain metrics in the selection panel', async () => {
    const nodes = [
      { id: 'node:A', type: 'lineageNode', position: { x: 0, y: 0 }, data: { keyName: 'A', label: 'A' } },
      { id: 'node:B', type: 'lineageNode', position: { x: 310, y: 0 }, data: { keyName: 'B', label: 'B' } },
      { id: 'node:C', type: 'lineageNode', position: { x: 620, y: 0 }, data: { keyName: 'C', label: 'C' } },
      { id: 'node:D', type: 'lineageNode', position: { x: 0, y: 200 }, data: { keyName: 'D', label: 'D' } },
    ];
    const edges = [
      { id: 'edge:A:B', source: 'node:A', target: 'node:B', type: 'lineageEdge' },
      { id: 'edge:B:C', source: 'node:B', target: 'node:C', type: 'lineageEdge' },
      { id: 'edge:A:D', source: 'node:A', target: 'node:D', type: 'lineageEdge' },
    ];
    const { container } = render(<DataLineageCanvas nodes={nodes} edges={edges} centerKeyName="B" />);
    await screen.findByText('A');

    const panel = container.querySelector('.lineage-selection-panel');
    expect(within(panel).getByText('Datasets: 4')).toBeInTheDocument();
    expect(panel.textContent).not.toContain('In:');

    fireEvent.click(container.querySelector('.react-flow__node[data-id="node:B"]'));
    await waitFor(() => expect(within(panel).getByText('In: 1')).toBeInTheDocument());
    expect(within(panel).getByText('Out: 1')).toBeInTheDocument();
    expect(within(panel).getByText('Chain: 3')).toBeInTheDocument();

    fireEvent.click(container.querySelector('.react-flow__pane'));
    await waitFor(() => expect(within(panel).getByText('Datasets: 4')).toBeInTheDocument());
  });

  it('marks root and leaf nodes while keeping center and missing styling', async () => {
    const { container } = renderCanvas();
    expect(container.querySelector('.react-flow__node[data-id="node:customer"] .lineage-node'))
      .toHaveClass('lineage-node--root');
    expect(container.querySelector('.react-flow__node[data-id="node:orders"] .lineage-node'))
      .not.toHaveClass('lineage-node--root');
    const leaf = container.querySelector('.react-flow__node[data-id="node:mart"] .lineage-node');
    expect(leaf).toHaveClass('lineage-node--leaf');
    expect(leaf).toHaveClass('lineage-node--missing');
  });

  it('switches to reverse right-to-left layout and connector directions', async () => {
    const onAutoLayout = vi.fn();
    const { container } = renderCanvas({ onAutoLayout });
    await screen.findByText('orders');

    fireEvent.change(screen.getByRole('combobox', { name: 'Auto layout' }), { target: { value: 'reverse' } });
    expect(screen.getByRole('combobox', { name: 'Auto layout' })).toHaveValue('reverse');
    expect(onAutoLayout).toHaveBeenCalledWith({
      customer: { x: 620, y: 0 },
      orders: { x: 310, y: 0 },
      mart: { x: 0, y: 0 },
    });
    await waitFor(() => {
      const card = container.querySelector('.react-flow__node[data-id="node:orders"] .lineage-node');
      expect(card.querySelector('.lineage-handle--source').className).toContain('react-flow__handle-left');
      expect(card.querySelector('.lineage-handle--target').className).toContain('react-flow__handle-right');
    });
  });

  it('renders smooth Bézier edges and uses centered fitView options', async () => {
    const { container } = renderCanvas();
    await screen.findByText('orders');
    const edgePath = container.querySelector('.react-flow__edge-path');
    expect(edgePath).not.toBeNull();
    expect(edgePath.getAttribute('d')).toMatch(/\bC\b/);
    expect(FIT_VIEW_OPTIONS).toEqual({ padding: 0.25, maxZoom: 1 });
    expect(EDGE_CURVATURE).toBe(0.35);
  });

  it('lays out diamond upstream dependencies in strict topological columns', () => {
    const edges = [
      { from: 'A', to: 'B' },
      { from: 'B', to: 'C' },
      { from: 'C', to: 'Center' },
      { from: 'A', to: 'Center' },
    ];
    const { nodes } = buildLineageLayout('Center', ['A', 'B', 'C', 'Center'], edges);
    const x = Object.fromEntries(nodes.map((n) => [n.data.keyName, n.position.x]));

    expect(x.Center).toBe(0);
    expect(x.A).toBeLessThan(x.B);
    expect(x.B).toBeLessThan(x.C);
    expect(x.C).toBeLessThan(x.Center);
    edges.forEach(({ from, to }) => expect(x[from]).toBeLessThan(x[to]));
  });

  it('lays out aligned layout with all roots leftmost, all leaves rightmost and intermediates between', () => {
    const vertices = ['A', 'B', 'C', 'D', 'E', 'F'];
    const edges = [
      { from: 'A', to: 'C' },
      { from: 'B', to: 'C' },
      { from: 'C', to: 'D' },
      { from: 'A', to: 'E' },
      { from: 'E', to: 'F' },
      { from: 'D', to: 'F' },
    ];
    const incoming = new Map(vertices.map((key) => [key, 0]));
    const outgoing = new Map(vertices.map((key) => [key, 0]));
    edges.forEach(({ from, to }) => {
      outgoing.set(from, outgoing.get(from) + 1);
      incoming.set(to, incoming.get(to) + 1);
    });
    const { nodes } = buildLineageLayoutAligned(vertices, edges);
    const x = Object.fromEntries(nodes.map((n) => [n.data.keyName, n.position.x]));

    const roots = vertices.filter((key) => incoming.get(key) === 0);
    const leaves = vertices.filter((key) => outgoing.get(key) === 0);
    const intermediates = vertices.filter((key) => (
      incoming.get(key) > 0 && outgoing.get(key) > 0
    ));
    expect(roots).toEqual(['A', 'B']);
    expect(leaves).toEqual(['F']);
    expect(new Set(roots.map((key) => x[key])).size).toBe(1);
    expect(new Set(leaves.map((key) => x[key])).size).toBe(1);
    const minX = Math.min(...roots.map((key) => x[key]));
    const maxX = Math.max(...leaves.map((key) => x[key]));
    expect(maxX).toBeGreaterThan(minX);
    intermediates.forEach((key) => {
      expect(x[key]).toBeGreaterThan(minX);
      expect(x[key]).toBeLessThan(maxX);
    });
    edges.forEach(({ from, to }) => expect(x[from]).toBeLessThan(x[to]));
    nodes.forEach((n) => {
      expect(n.sourcePosition).toBe('right');
      expect(n.targetPosition).toBe('left');
    });
  });

  it('keeps aligned layout finite on cyclic graphs', () => {
    const { nodes } = buildLineageLayoutAligned(['A', 'B', 'C'], [
      { from: 'A', to: 'B' },
      { from: 'B', to: 'A' },
      { from: 'B', to: 'C' },
    ]);
    expect(nodes).toHaveLength(3);
    nodes.forEach((n) => {
      expect(Number.isFinite(n.position.x)).toBe(true);
      expect(Number.isFinite(n.position.y)).toBe(true);
    });
  });

  it('applies aligned layout from the select with left-to-right connectors', async () => {
    const onAutoLayout = vi.fn();
    const { container } = renderCanvas({ onAutoLayout });
    await screen.findByText('orders');

    fireEvent.change(screen.getByRole('combobox', { name: 'Auto layout' }), { target: { value: 'aligned' } });
    expect(screen.getByRole('combobox', { name: 'Auto layout' })).toHaveValue('aligned');
    expect(onAutoLayout).toHaveBeenCalledWith({
      customer: { x: 0, y: 0 },
      orders: { x: 310, y: 0 },
      mart: { x: 620, y: 0 },
    });
    await waitFor(() => {
      const card = container.querySelector('.react-flow__node[data-id="node:orders"] .lineage-node');
      expect(card.querySelector('.lineage-handle--source').className).toContain('react-flow__handle-right');
      expect(card.querySelector('.lineage-handle--target').className).toContain('react-flow__handle-left');
    });
  });

  it('lays out reverse layout with sources rightmost and sinks leftmost', () => {
    const edges = [
      { from: 'A', to: 'B' },
      { from: 'B', to: 'C' },
    ];
    const { nodes } = buildLineageLayoutReverse(['A', 'B', 'C'], edges);
    const x = Object.fromEntries(nodes.map((n) => [n.data.keyName, n.position.x]));

    expect(x.A).toBeGreaterThan(x.B);
    expect(x.B).toBeGreaterThan(x.C);
    nodes.forEach((n) => {
      expect(n.sourcePosition).toBe('left');
      expect(n.targetPosition).toBe('right');
    });
  });

  it('uses one column per step on deep chains without clamping the depth', () => {
    const chain = ['U3', 'U2', 'U1', 'Center', 'D1', 'D2', 'D3', 'D4'];
    const edges = chain.slice(1).map((key, i) => ({ from: chain[i], to: key }));
    const { nodes } = buildLineageLayout('Center', chain, edges);
    const x = nodes.map((n) => n.position.x);

    // Center first, then upstream columns from the center outwards, then downstream.
    expect(x).toEqual([0, -310, -620, -930, 310, 620, 930, 1240]);
    expect(new Set(x).size).toBe(chain.length);
    edges.forEach(({ from, to }) => {
      const fromX = nodes.find((n) => n.data.keyName === from).position.x;
      const toX = nodes.find((n) => n.data.keyName === to).position.x;
      expect(fromX).toBeLessThan(toX);
    });
  });

  it('orders nodes within a column by the barycenter of placed neighbours', () => {
    const edges = [
      { from: 'Center', to: 'M1' },
      { from: 'Center', to: 'M2' },
      { from: 'M1', to: 'X2' },
      { from: 'M2', to: 'X1' },
    ];
    const { nodes } = buildLineageLayout('Center', ['Center', 'M1', 'M2', 'X1', 'X2'], edges);
    const y = Object.fromEntries(nodes.map((n) => [n.data.keyName, n.position.y]));

    expect(y.M1).toBeLessThan(y.M2);
    expect(y.X2).toBeLessThan(y.X1);
  });

  it('terminates on cyclic configs and keeps finite positions', () => {
    const edges = [
      { from: 'A', to: 'B' },
      { from: 'B', to: 'A' },
      { from: 'B', to: 'Center' },
      { from: 'Center', to: 'D' },
      { from: 'D', to: 'B' },
    ];
    const { nodes } = buildLineageLayout('Center', ['A', 'B', 'Center', 'D'], edges);
    expect(nodes).toHaveLength(4);
    nodes.forEach((n) => {
      expect(Number.isFinite(n.position.x)).toBe(true);
      expect(Number.isFinite(n.position.y)).toBe(true);
    });
  });

  it('highlights the selected node chain and dims unrelated nodes and edges', async () => {
    const nodes = [
      { id: 'node:A', type: 'lineageNode', position: { x: 0, y: 0 }, data: { keyName: 'A', label: 'A' } },
      { id: 'node:B', type: 'lineageNode', position: { x: 310, y: 0 }, data: { keyName: 'B', label: 'B' } },
      { id: 'node:C', type: 'lineageNode', position: { x: 620, y: 0 }, data: { keyName: 'C', label: 'C' } },
      { id: 'node:D', type: 'lineageNode', position: { x: 0, y: 200 }, data: { keyName: 'D', label: 'D' } },
    ];
    const edges = [
      { id: 'edge:A:B', source: 'node:A', target: 'node:B', type: 'lineageEdge' },
      { id: 'edge:B:C', source: 'node:B', target: 'node:C', type: 'lineageEdge' },
      { id: 'edge:A:D', source: 'node:A', target: 'node:D', type: 'lineageEdge' },
    ];
    const { container } = render(
      <DataLineageCanvas nodes={nodes} edges={edges} centerKeyName="B" />,
    );
    await screen.findByText('A');

    fireEvent.click(container.querySelector('.react-flow__node[data-id="node:B"]'));

    await waitFor(() => {
      expect(container.querySelector('.react-flow__node[data-id="node:A"] .lineage-node'))
        .toHaveClass('lineage-node--highlighted');
      expect(container.querySelector('.react-flow__node[data-id="node:B"] .lineage-node'))
        .toHaveClass('lineage-node--highlighted');
      expect(container.querySelector('.react-flow__node[data-id="node:C"] .lineage-node'))
        .toHaveClass('lineage-node--highlighted');
    });

    const nodeD = container.querySelector('.react-flow__node[data-id="node:D"] .lineage-node');
    expect(nodeD).toHaveClass('lineage-node--dimmed');
    expect(nodeD).not.toHaveClass('lineage-node--highlighted');

    const edgeAB = container.querySelector('.react-flow__edge[data-id="edge:A:B"]');
    const edgeBC = container.querySelector('.react-flow__edge[data-id="edge:B:C"]');
    const edgeAD = container.querySelector('.react-flow__edge[data-id="edge:A:D"]');
    expect(edgeAB.className.baseVal || edgeAB.getAttribute('class')).toContain('lineage-edge--highlighted');
    expect(edgeBC.className.baseVal || edgeBC.getAttribute('class')).toContain('lineage-edge--highlighted');
    expect(edgeAD.className.baseVal || edgeAD.getAttribute('class')).toContain('lineage-edge--dimmed');
  });

  it('clears chain highlighting when selection is removed by pane click', async () => {
    const nodes = [
      { id: 'node:A', type: 'lineageNode', position: { x: 0, y: 0 }, data: { keyName: 'A', label: 'A' } },
      { id: 'node:B', type: 'lineageNode', position: { x: 310, y: 0 }, data: { keyName: 'B', label: 'B' } },
      { id: 'node:C', type: 'lineageNode', position: { x: 620, y: 0 }, data: { keyName: 'C', label: 'C' } },
      { id: 'node:D', type: 'lineageNode', position: { x: 0, y: 200 }, data: { keyName: 'D', label: 'D' } },
    ];
    const edges = [
      { id: 'edge:A:B', source: 'node:A', target: 'node:B', type: 'lineageEdge' },
      { id: 'edge:B:C', source: 'node:B', target: 'node:C', type: 'lineageEdge' },
      { id: 'edge:A:D', source: 'node:A', target: 'node:D', type: 'lineageEdge' },
    ];
    const { container } = render(
      <DataLineageCanvas nodes={nodes} edges={edges} centerKeyName="B" />,
    );
    await screen.findByText('A');

    fireEvent.click(container.querySelector('.react-flow__node[data-id="node:B"]'));
    await waitFor(() => {
      expect(container.querySelector('.react-flow__node[data-id="node:D"] .lineage-node'))
        .toHaveClass('lineage-node--dimmed');
    });

    fireEvent.click(container.querySelector('.react-flow__pane'));
    await waitFor(() => {
      expect(container.querySelector('.lineage-node--dimmed')).toBeNull();
      expect(container.querySelector('.lineage-node--highlighted')).toBeNull();
    });
    expect(container.querySelector('.lineage-edge--dimmed')).toBeNull();
    expect(container.querySelector('.lineage-edge--highlighted')).toBeNull();
  });

  it('maps depth labels, node ids and table names consistently', () => {
    expect(depthValue('1')).toBe(1);
    expect(depthValue('All')).toBeNull();
    expect(keyOfNode({ id: 'node:orders' })).toBe('orders');
    expect(keyOfNode({ id: 'orders' })).toBe('orders');
    expect(lineageTableFullName({
      spec: { dataSource: { keyName: 'kafka' }, databaseSchemaName: 'public', tableName: 'events' },
    })).toBe('kafka.public.events');
    expect(lineageTableFullName({ dataSourceKeyName: 'pg', databaseSchemaName: null, tableName: 'orders' }))
      .toBe('pg.orders');
    expect(lineageTableFullName({})).toBe('');
    const layout = buildLineageLayout('orders', ['customer', 'orders', 'mart'], [
      { from: 'customer', to: 'orders' },
      { from: 'orders', to: 'mart' },
    ]);
    expect(layout.nodes).toHaveLength(3);
    expect(layout.edges).toHaveLength(2);
  });
});

function parseTranslate(el) {
  const match = /translate\(\s*(-?[\d.eE]+)px,\s*(-?[\d.eE]+)px\)/.exec((el && el.style && el.style.transform) || '');
  return match ? { x: Number(match[1]), y: Number(match[2]) } : { x: NaN, y: NaN };
}

function flowNodeEl(container, id) {
  return container.querySelector(`.react-flow__node[data-id="${id}"]`);
}

function groupElZIndex(container, id) {
  const el = flowNodeEl(container, id);
  return Number(el && el.style.zIndex);
}

async function dragElement(el, from, to) {
  const view = document.defaultView._globalProxy;
  const mid = { x: from.x + 3, y: from.y + 3 };
  fireEvent.mouseDown(el, {
    view, clientX: from.x, clientY: from.y, button: 0, bubbles: true, cancelable: true,
  });
  // First move crosses RF's drag threshold and initializes lastPos; second move moves the node.
  fireEvent.mouseMove(view, {
    view, clientX: mid.x, clientY: mid.y, button: 0, bubbles: true, cancelable: true,
  });
  fireEvent.mouseMove(view, {
    view, clientX: to.x, clientY: to.y, button: 0, bubbles: true, cancelable: true,
  });
  fireEvent.mouseUp(view, {
    view, clientX: to.x, clientY: to.y, button: 0, bubbles: true, cancelable: true,
  });
  await act(async () => {
    await new Promise((resolve) => setTimeout(resolve, 20));
  });
}

async function readBlobText(blob) {
  if (blob && typeof blob.text === 'function') return blob.text();
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(String(reader.result));
    reader.onerror = () => reject(reader.error);
    reader.readAsText(blob);
  });
}

describe('Sourced auto layout', () => {
  it('extracts dataSource names from strings, objects, dataSourceKeyName and spec', () => {
    expect(lineageDataSourceName({ dataSource: 'pg' })).toBe('pg');
    expect(lineageDataSourceName({ dataSource: { keyName: 'k1', name: 'n1' } })).toBe('k1');
    expect(lineageDataSourceName({ dataSource: { name: 'n1' } })).toBe('n1');
    expect(lineageDataSourceName({ dataSourceKeyName: 'ds-col' })).toBe('ds-col');
    expect(lineageDataSourceName({ spec: { dataSource: { keyName: 'spec-ds' } } })).toBe('spec-ds');
    expect(lineageDataSourceName({ spec: { dataSourceKeyName: 'spec-col' } })).toBe('spec-col');
    expect(lineageDataSourceName({ dataSource: '', dataSourceKeyName: 'fallback' })).toBe('fallback');
    expect(lineageDataSourceName({})).toBe('');
    expect(lineageDataSourceName({ dataSource: {} })).toBe('');
    expect(lineageDataSourceName(null)).toBe('');
    expect(lineageDataSourceName(undefined)).toBe('');
  });

  it('groups datasets by dataSource with parents before children and keeps missing dataSource outside', () => {
    const keys = ['orders', 'customer', 'customer2', 'events', 'orphan'];
    const pairs = [
      { from: 'customer', to: 'orders' },
      { from: 'customer', to: 'customer2' },
      { from: 'orders', to: 'events' },
    ];
    const metadataByKey = {
      orders: { dataSource: { name: 'snowflake' } },
      customer: { dataSource: 'postgres' },
      customer2: { dataSourceKeyName: 'postgres' },
      events: { spec: { dataSource: { keyName: 'kafka' } } },
    };
    const { groupNodes, childNodes, positionsByKey } = buildLineageLayoutSourced(keys, pairs, metadataByKey);
    const all = [...groupNodes, ...childNodes];

    expect(groupNodes.map((g) => g.data.label)).toEqual(['kafka', 'postgres', 'snowflake']);
    groupNodes.forEach((g) => {
      expect(g.type).toBe('dataSourceGroup');
      expect(g.parentId).toBeUndefined();
      expect(g.id).toBe(`ds-group:${g.data.label}`);
    });
    const groupCount = groupNodes.length;
    expect(childNodes.length).toBeGreaterThan(0);
    // Strictly before children in the combined nodes array.
    const combined = buildLineageLayoutSourced(keys, pairs, metadataByKey, {
      sourceNodes: keys.map((k) => ({ id: `node:${k}`, data: { keyName: k } })),
    });
    const combinedIds = [...combined.groupNodes, ...combined.childNodes].map((n) => n.id);
    const lastGroupIdx = Math.max(...combined.groupNodes.map((g) => combinedIds.indexOf(g.id)));
    const firstChildIdx = Math.min(...combined.childNodes.map((c) => combinedIds.indexOf(c.id)));
    expect(lastGroupIdx).toBeLessThan(firstChildIdx);
    expect(groupCount).toBe(3);
    expect(groupNodes.some((g) => g.data.label === 'Unknown')).toBe(false);

    const byKey = Object.fromEntries(childNodes.map((c) => [keyOfNode(c), c]));
    ['customer', 'customer2'].forEach((k) => {
      expect(byKey[k].parentId).toBe('ds-group:postgres');
      expect(byKey[k].extent).toBe('parent');
      expect(byKey[k].position.y).toBeGreaterThanOrEqual(GROUP_PAD_TOP);
      expect(byKey[k].position.x).toBeGreaterThanOrEqual(GROUP_PAD_X);
    });

    // Absolute positions map = group position + child relative position.
    const absCheck = collectAbsoluteDatasetPositions(all);
    expect(absCheck).toEqual(positionsByKey);
    const pgGroup = groupNodes.find((g) => g.data.label === 'postgres');
    expect(absCheck.customer.x - pgGroup.position.x).toBeCloseTo(byKey.customer.position.x, 0);
    expect(absCheck.customer.y - pgGroup.position.y).toBeCloseTo(byKey.customer.position.y, 0);

    // Dataset without dataSource is outside frames, without parentId/extent, below groups.
    expect(byKey.orphan.parentId).toBeUndefined();
    expect(byKey.orphan.extent).toBeUndefined();
    const maxGroupBottom = Math.max(...groupNodes.map((g) => g.position.y + g.style.height));
    expect(absCheck.orphan.y).toBeGreaterThanOrEqual(maxGroupBottom);
  });

  it('preserves source node ids and data and leaves draggable governed by the canvas', () => {
    const sourceNodes = [
      { id: 'node:orders', type: 'lineageNode', position: { x: 5, y: 6 }, data: { keyName: 'orders', label: 'orders', center: true } },
      { id: 'node:orphan', type: 'lineageNode', position: { x: 7, y: 8 }, data: { keyName: 'orphan', label: 'orphan' } },
    ];
    const { groupNodes, childNodes } = buildLineageLayoutSourced(
      ['orders', 'orphan'],
      [],
      { orders: { dataSource: 'pg' } },
      { sourceNodes },
    );
    const orders = childNodes.find((c) => c.data.keyName === 'orders');
    const orphan = childNodes.find((c) => c.data.keyName === 'orphan');
    expect(orders.id).toBe('node:orders');
    expect(orders.data.center).toBe(true);
    expect(orders.parentId).toBe(groupNodes[0].id);
    expect(orders.draggable).toBeUndefined();
    expect(orphan.id).toBe('node:orphan');
    expect(orphan.parentId).toBeUndefined();
    expect(orphan.draggable).toBeUndefined();
  });

  it('renders Sourced group frames, keeps ungrouped datasets outside and restores flat layouts cleanly', async () => {
    const metadataByKey = {
      orders: { dataSourceKeyName: 'pg_main' },
      customer: { dataSource: 'pg_main' },
      // mart has no dataSource -> must stay outside any frame.
    };
    const onAutoLayout = vi.fn();
    const { container } = render(
      <DataLineageCanvas
        nodes={NODES}
        edges={EDGES}
        centerKeyName="orders"
        metadataByKey={metadataByKey}
        onAutoLayout={onAutoLayout}
      />,
    );
    await waitFor(() => expect(flowNodeEl(container, 'node:orders')).not.toBeNull());

    fireEvent.change(screen.getByRole('combobox', { name: 'Auto layout' }), { target: { value: 'sourced' } });

    await waitFor(() => expect(container.querySelectorAll('.lineage-datasource-group')).toHaveLength(1));
    expect(container.querySelector('.lineage-datasource-group-title')).toHaveTextContent('pg_main');
    // Group frame wrapper sits behind edges/cards and stays above the pane background.
    expect(groupElZIndex(container, 'ds-group:pg_main')).toBe(-1);
    const css = readFileSync(`${process.cwd()}/src/styles.css`, 'utf8');
    const groupRuleIdx = css.indexOf('.lineage-canvas .react-flow__node .lineage-datasource-group {');
    expect(groupRuleIdx).toBeGreaterThan(-1);
    const groupRule = css.slice(groupRuleIdx, css.indexOf('}', groupRuleIdx));
    expect(groupRule).toContain('border-radius: 12px');
    expect(groupRule).toContain('background: rgba(128, 128, 128, 0.3)');
    expect(within(container.querySelector('.lineage-selection-panel')).getByText('Datasets: 3')).toBeInTheDocument();

    const onAutoLayoutSourced = onAutoLayout.mock.calls.at(-1)[0];
    expect(Object.keys(onAutoLayoutSourced).sort()).toEqual(['customer', 'mart', 'orders']);

    const groupEl = flowNodeEl(container, 'ds-group:pg_main');
    const gp = parseTranslate(groupEl);
    const gw = parseFloat(groupEl.style.width);
    const gh = parseFloat(groupEl.style.height);
    expect(gw).toBeGreaterThan(0);
    expect(gh).toBeGreaterThan(0);

    for (const key of ['orders', 'customer']) {
      const childPos = parseTranslate(flowNodeEl(container, `node:${key}`));
      expect(childPos.x).toBeGreaterThanOrEqual(gp.x);
      expect(childPos.y).toBeGreaterThanOrEqual(gp.y + GROUP_PAD_TOP - 2);
      expect(childPos.x + 200).toBeLessThanOrEqual(gp.x + gw + 2);
      expect(childPos.y + 110).toBeLessThanOrEqual(gp.y + gh + 2);
      // Absolute position reported to onAutoLayout matches rendered positionAbsolute.
      expect(Math.round(onAutoLayoutSourced[key].x)).toBe(Math.round(childPos.x));
      expect(Math.round(onAutoLayoutSourced[key].y)).toBe(Math.round(childPos.y));
    }

    // Group wrapper precedes dataset wrappers inside .react-flow__nodes.
    const wrappers = [...container.querySelectorAll('.react-flow__nodes > .react-flow__node')];
    expect(wrappers[0].getAttribute('data-id')).toBe('ds-group:pg_main');

    // Ungrouped dataset sits below the group frame (no overlap).
    const martPos = parseTranslate(flowNodeEl(container, 'node:mart'));
    expect(martPos.y).toBeGreaterThanOrEqual(gp.y + gh);
    expect(martPos.x).toBeGreaterThanOrEqual(0);

    // Switching back to Default / Aligned / Reverse removes frames and parentId/extent.
    for (const mode of ['default', 'aligned', 'reverse']) {
      fireEvent.change(screen.getByRole('combobox', { name: 'Auto layout' }), { target: { value: 'sourced' } });
      await waitFor(() => expect(container.querySelectorAll('.lineage-datasource-group')).toHaveLength(1));
      fireEvent.change(screen.getByRole('combobox', { name: 'Auto layout' }), { target: { value: mode } });
      await waitFor(() => expect(container.querySelectorAll('.lineage-datasource-group')).toHaveLength(0));
      expect(flowNodeEl(container, 'ds-group:pg_main')).toBeNull();
      const lastPos = onAutoLayout.mock.calls.at(-1)[0];
      expect(Object.keys(lastPos).sort()).toEqual(['customer', 'mart', 'orders']);
      for (const key of ['orders', 'customer', 'mart']) {
        const pos = parseTranslate(flowNodeEl(container, `node:${key}`));
        expect(pos.x).toBeCloseTo(lastPos[key].x, 0);
        expect(pos.y).toBeCloseTo(lastPos[key].y, 0);
      }
    }
  });

  it('regroups when async metadataByKey arrives while Sourced is active', async () => {
    const nodes = [
      { id: 'node:orders', type: 'lineageNode', position: { x: 0, y: 0 }, data: { keyName: 'orders', label: 'orders' } },
      { id: 'node:customer', type: 'lineageNode', position: { x: 310, y: 0 }, data: { keyName: 'customer', label: 'customer' } },
      { id: 'node:events', type: 'lineageNode', position: { x: 620, y: 0 }, data: { keyName: 'events', label: 'events' } },
    ];
    const { container, rerender } = render(
      <DataLineageCanvas nodes={nodes} edges={[]} centerKeyName="orders" metadataByKey={{}} />,
    );
    await waitFor(() => expect(flowNodeEl(container, 'node:orders')).not.toBeNull());
    fireEvent.change(screen.getByRole('combobox', { name: 'Auto layout' }), { target: { value: 'sourced' } });
    // No metadata yet: no group frames, datasets still rendered without errors.
    expect(container.querySelectorAll('.lineage-datasource-group')).toHaveLength(0);
    expect(within(container.querySelector('.lineage-selection-panel')).getByText('Datasets: 3')).toBeInTheDocument();

    // Async metadata arrives: orders -> pg_b, customer -> pg_a, events has none.
    rerender(
      <DataLineageCanvas
        nodes={nodes}
        edges={[]}
        centerKeyName="orders"
        metadataByKey={{
          orders: { dataSource: { keyName: 'pg_b' } },
          customer: { dataSource: 'pg_a' },
          events: null,
        }}
      />,
    );
    await waitFor(() => expect(container.querySelectorAll('.lineage-datasource-group')).toHaveLength(2));
    expect([...container.querySelectorAll('.lineage-datasource-group-title')].map((el) => el.textContent))
      .toEqual(['pg_a', 'pg_b']);
    expect(flowNodeEl(container, 'node:events').parentElement).toBe(container.querySelector('.react-flow__nodes'));
    const posEvents = parseTranslate(flowNodeEl(container, 'node:events'));
    const groupBottoms = [...container.querySelectorAll('.react-flow__node[data-id^="ds-group:"]')].map((g) => (
      parseTranslate(g).y + parseFloat(g.style.height)
    ));
    expect(posEvents.y).toBeGreaterThanOrEqual(Math.max(...groupBottoms));

    // Metadata update moves customer from pg_a into pg_b -> pg_a frame disappears.
    rerender(
      <DataLineageCanvas
        nodes={nodes}
        edges={[]}
        centerKeyName="orders"
        metadataByKey={{
          orders: { dataSource: { keyName: 'pg_b' } },
          customer: { dataSource: 'pg_b' },
          events: null,
        }}
      />,
    );
    await waitFor(() => expect(container.querySelectorAll('.lineage-datasource-group')).toHaveLength(1));
    expect(container.querySelector('.lineage-datasource-group-title')).toHaveTextContent('pg_b');
    const pgB = flowNodeEl(container, 'ds-group:pg_b');
    const gp = parseTranslate(pgB);
    const customerPos = parseTranslate(flowNodeEl(container, 'node:customer'));
    expect(customerPos.x).toBeGreaterThanOrEqual(gp.x);
    expect(customerPos.y).toBeGreaterThanOrEqual(gp.y + GROUP_PAD_TOP - 2);
    expect(customerPos.x + 200).toBeLessThanOrEqual(gp.x + parseFloat(pgB.style.width) + 2);
  });

  it('highlights BFS chain, shows In/Out/Chain and clears on pane click in Sourced', async () => {
    const nodes = [
      { id: 'node:A', type: 'lineageNode', position: { x: 0, y: 0 }, data: { keyName: 'A', label: 'A' } },
      { id: 'node:B', type: 'lineageNode', position: { x: 310, y: 0 }, data: { keyName: 'B', label: 'B' } },
      { id: 'node:C', type: 'lineageNode', position: { x: 620, y: 0 }, data: { keyName: 'C', label: 'C' } },
      { id: 'node:D', type: 'lineageNode', position: { x: 620, y: 200 }, data: { keyName: 'D', label: 'D' } },
    ];
    const edges = [
      { id: 'edge:A:B', source: 'node:A', target: 'node:B' },
      { id: 'edge:B:C', source: 'node:B', target: 'node:C' },
      { id: 'edge:A:D', source: 'node:A', target: 'node:D' },
    ];
    const metadataByKey = {
      A: { dataSource: 'src_one' },
      B: { dataSource: 'src_one' },
      C: { dataSource: 'src_two' },
      D: { dataSource: 'src_two' },
    };
    const { container } = render(
      <DataLineageCanvas nodes={nodes} edges={edges} centerKeyName="B" metadataByKey={metadataByKey} />,
    );
    await waitFor(() => expect(flowNodeEl(container, 'node:B')).not.toBeNull());
    fireEvent.change(screen.getByRole('combobox', { name: 'Auto layout' }), { target: { value: 'sourced' } });
    await waitFor(() => expect(container.querySelectorAll('.lineage-datasource-group')).toHaveLength(2));

    fireEvent.click(flowNodeEl(container, 'node:B'));
    const panel = container.querySelector('.lineage-selection-panel');
    await waitFor(() => expect(within(panel).getByText('In: 1')).toBeInTheDocument());
    expect(within(panel).getByText('Out: 1')).toBeInTheDocument();
    expect(within(panel).getByText('Chain: 3')).toBeInTheDocument();
    expect(flowNodeEl(container, 'node:A').querySelector('.lineage-node')).toHaveClass('lineage-node--highlighted');
    expect(flowNodeEl(container, 'node:C').querySelector('.lineage-node')).toHaveClass('lineage-node--highlighted');
    expect(flowNodeEl(container, 'node:D').querySelector('.lineage-node')).toHaveClass('lineage-node--dimmed');
    expect(container.querySelector('.react-flow__edge[data-id="edge:A:B"]')).toHaveClass('lineage-edge--highlighted');
    expect(container.querySelector('.react-flow__edge[data-id="edge:A:D"]')).toHaveClass('lineage-edge--dimmed');

    fireEvent.click(container.querySelector('.react-flow__pane'));
    await waitFor(() => expect(within(panel).getByText('Datasets: 4')).toBeInTheDocument());
    expect(container.querySelector('.lineage-node--dimmed')).toBeNull();
    expect(container.querySelector('.lineage-node--highlighted')).toBeNull();
    expect(container.querySelectorAll('.lineage-datasource-group')).toHaveLength(2);
  });

  it('keeps dragged child inside its frame below the title and emits absolute positions on drag stop', async () => {
    const nodes = [
      { id: 'node:orders', type: 'lineageNode', position: { x: 0, y: 0 }, data: { keyName: 'orders', label: 'orders' } },
      { id: 'node:customer', type: 'lineageNode', position: { x: 310, y: 0 }, data: { keyName: 'customer', label: 'customer' } },
    ];
    const edges = [{ id: 'edge:customer:orders', source: 'node:customer', target: 'node:orders' }];
    const metadataByKey = {
      orders: { dataSource: 'pg_core' },
      customer: { dataSource: 'pg_core' },
    };
    const onNodeDragStop = vi.fn();
    const { container } = render(
      <DataLineageCanvas
        mode="view"
        nodes={nodes}
        edges={edges}
        centerKeyName="orders"
        metadataByKey={metadataByKey}
        onNodeDragStop={onNodeDragStop}
      />,
    );
    await waitFor(() => expect(flowNodeEl(container, 'node:orders')).not.toBeNull());
    fireEvent.change(screen.getByRole('combobox', { name: 'Auto layout' }), { target: { value: 'sourced' } });
    await waitFor(() => expect(container.querySelectorAll('.lineage-datasource-group')).toHaveLength(1));

    const groupEl = flowNodeEl(container, 'ds-group:pg_core');
    const childEl = flowNodeEl(container, 'node:orders');

    // 1) Ordinary in-bounds drag moves the child and emits absolute positions.
    await dragElement(childEl, { x: 300, y: 300 }, { x: 350, y: 330 });
    await waitFor(() => expect(onNodeDragStop).toHaveBeenCalledTimes(1));
    const [, movedNode, movedAbs] = onNodeDragStop.mock.calls.at(-1);
    expect(movedAbs.orders.x).toBeCloseTo(parseTranslate(childEl).x, 0);
    expect(movedAbs.orders.y).toBeCloseTo(parseTranslate(childEl).y, 0);
    expect(movedNode.position).toEqual(movedAbs.orders);
    expect(parseTranslate(childEl).y).toBeGreaterThanOrEqual(parseTranslate(groupEl).y + GROUP_PAD_TOP - 2);

    // 2) Drag far up-left to try to leave the frame and overlap its title.
    await dragElement(childEl, { x: 350, y: 330 }, { x: 20, y: -200 });

    await waitFor(() => expect(onNodeDragStop.mock.calls.length).toBeGreaterThanOrEqual(2));
    const [, outNode, absPositions] = onNodeDragStop.mock.calls.at(-1);
    expect(outNode.id).toBe('node:orders');
    expect(outNode.parentId).toBeUndefined();
    expect(outNode.extent).toBeUndefined();
    expect(absPositions['ds-group:pg_core']).toBeUndefined();
    expect(Object.keys(absPositions).sort()).toEqual(['customer', 'orders']);

    const gp = parseTranslate(groupEl);
    const cp = parseTranslate(childEl);
    const gw = parseFloat(groupEl.style.width);
    const gh = parseFloat(groupEl.style.height);
    // Child absolute DOM position matches group + relative (>= GROUP_PAD_TOP below title).
    expect(absPositions.orders.x).toBeCloseTo(cp.x, 0);
    expect(absPositions.orders.y).toBeCloseTo(cp.y, 0);
    expect(outNode.position).toEqual(absPositions.orders);
    expect(cp.x - gp.x).toBeGreaterThanOrEqual(GROUP_PAD_X - 2);
    expect(cp.y - gp.y).toBeGreaterThanOrEqual(GROUP_PAD_TOP - 2);
    expect(cp.x + 200).toBeLessThanOrEqual(gp.x + gw + 2);
    expect(cp.y + 110).toBeLessThanOrEqual(gp.y + gh + 2);

    // Peer child keeps its parentId and position inside the same frame.
    const peerPos = parseTranslate(flowNodeEl(container, 'node:customer'));
    expect(absPositions.customer.x).toBeCloseTo(peerPos.x, 0);
    expect(absPositions.customer.y).toBeCloseTo(peerPos.y, 0);
  });
});

describe('Save SVG export', () => {
  const originalPicker = window.showSaveFilePicker;
  const originalCreateObjectURL = URL.createObjectURL;
  const originalRevokeObjectURL = URL.revokeObjectURL;

  afterEach(() => {
    vi.restoreAllMocks();
    if (originalPicker === undefined) delete window.showSaveFilePicker;
    else window.showSaveFilePicker = originalPicker;
    URL.createObjectURL = originalCreateObjectURL;
    URL.revokeObjectURL = originalRevokeObjectURL;
    document.documentElement.removeAttribute('data-theme');
  });

  function renderSourcedForExport(extraProps = {}) {
    const metadataByKey = {
      orders: { dataSourceKeyName: 'pg', databaseSchemaName: 'public', tableName: 'orders' },
      customer: { dataSource: { keyName: 'pg' }, databaseSchemaName: 'public', tableName: 'customer' },
      mart: null,
    };
    return render(
      <DataLineageCanvas
        nodes={NODES}
        edges={EDGES}
        centerKeyName="orders"
        metadataByKey={metadataByKey}
        {...extraProps}
      />,
    );
  }

  it('uses showSaveFilePicker to write a full vector SVG of the graph and closes the stream', async () => {
    const write = vi.fn().mockResolvedValue(undefined);
    const close = vi.fn().mockResolvedValue(undefined);
    const createWritable = vi.fn().mockResolvedValue({ write, close });
    window.showSaveFilePicker = vi.fn().mockResolvedValue({ createWritable });
    const createObjectURL = vi.fn();
    URL.createObjectURL = createObjectURL;

    const fiveNodes = [
      ...NODES,
      { id: 'node:otherA', type: 'lineageNode', position: { x: 0, y: 300 }, data: { keyName: 'otherA', label: 'otherA' } },
      { id: 'node:otherB', type: 'lineageNode', position: { x: 310, y: 300 }, data: { keyName: 'otherB', label: 'otherB' } },
    ];
    const threeEdges = [
      ...EDGES,
      { id: 'edge:otherA:otherB', source: 'node:otherA', target: 'node:otherB', type: 'lineageEdge' },
    ];
    const { container } = renderSourcedForExport({ nodes: fiveNodes, edges: threeEdges });
    await waitFor(() => expect(flowNodeEl(container, 'node:orders')).not.toBeNull());
    fireEvent.change(screen.getByRole('combobox', { name: 'Auto layout' }), { target: { value: 'sourced' } });
    await waitFor(() => expect(container.querySelectorAll('.lineage-datasource-group')).toHaveLength(1));

    // Select orders so highlight/dim styles exist in export too (otherA/otherB are off-chain).
    fireEvent.click(flowNodeEl(container, 'node:orders'));
    await waitFor(() => expect(container.querySelector('.lineage-node--dimmed')).not.toBeNull());

    fireEvent.click(within(container.querySelector('.lineage-toolbar')).getByRole('button', { name: 'Save' }));

    await waitFor(() => expect(write).toHaveBeenCalledTimes(1));
    expect(window.showSaveFilePicker).toHaveBeenCalledWith({
      suggestedName: 'lineage-orders.svg',
      types: [{ description: 'SVG Image', accept: { 'image/svg+xml': ['.svg'] } }],
    });
    expect(createWritable).toHaveBeenCalledTimes(1);
    expect(close).toHaveBeenCalledTimes(1);
    expect(createObjectURL).not.toHaveBeenCalled();

    const blob = write.mock.calls[0][0];
    expect(blob).toBeInstanceOf(Blob);
    expect(blob.type).toBe('image/svg+xml;charset=utf-8');
    const svgText = await readBlobText(blob);

    const doc = new DOMParser().parseFromString(svgText, 'image/svg+xml');
    expect(doc.querySelector('parsererror')).toBeNull();
    expect(doc.documentElement.tagName.toLowerCase()).toBe('svg');

    const groupRects = [...doc.querySelectorAll('rect.lineage-datasource-group')];
    expect(groupRects).toHaveLength(1);
    expect(groupRects[0].getAttribute('rx')).toBe('12');
    expect(svgText).not.toContain('Unknown');
    expect(svgText).toContain('pg');
    expect(svgText).toContain('orders');

    const edgePaths = [...doc.querySelectorAll('path.react-flow__edge-path')];
    expect(edgePaths.length).toBeGreaterThanOrEqual(2);
    edgePaths.forEach((p) => expect(p.getAttribute('marker-end')).toMatch(/^url\(#/));
    expect(doc.querySelectorAll('marker').length).toBeGreaterThanOrEqual(1);
    expect(doc.querySelectorAll('foreignObject')).toHaveLength(0);

    // Group frames drawn first, then edges above frames, then cards above edges.
    const groupIdx = svgText.indexOf('class="lineage-datasource-group"');
    const edgeIdx = svgText.indexOf('class="react-flow__edge-path"');
    const cardIdx = svgText.indexOf('class="lineage-node-bg"');
    expect(groupIdx).toBeGreaterThan(-1);
    expect(groupIdx).toBeLessThan(edgeIdx);
    expect(edgeIdx).toBeLessThan(cardIdx);

    // Dimmed & highlighted states and root/leaf/center styling present.
    expect(svgText).toContain('lineage-node--dimmed');
    expect(svgText).toContain('lineage-node--highlighted');
    expect(svgText).toContain('lineage-node--center');
    expect(svgText).toContain('opacity="0.25"');
    expect(svgText).toContain('opacity="0.15"');
    expect(svgText).not.toContain('var(');

    // viewBox covers union of all frames + cards (and group titles sit inside).
    const [vx, vy, vw, vh] = doc.documentElement.getAttribute('viewBox').split(/\s+/).map(Number);
    groupRects.forEach((r) => {
      const x = Number(r.getAttribute('x'));
      const y = Number(r.getAttribute('y'));
      expect(x).toBeGreaterThan(vx);
      expect(y).toBeGreaterThan(vy);
      expect(x + Number(r.getAttribute('width'))).toBeLessThan(vx + vw);
      expect(y + Number(r.getAttribute('height'))).toBeLessThan(vy + vh);
    });
    const cardRects = [...doc.querySelectorAll('rect.lineage-node-bg')];
    expect(cardRects.length).toBe(5);
    cardRects.forEach((r) => {
      const x = Number(r.getAttribute('x'));
      const y = Number(r.getAttribute('y'));
      expect(x).toBeGreaterThan(vx);
      expect(y).toBeGreaterThan(vy);
      expect(x + Number(r.getAttribute('width'))).toBeLessThan(vx + vw);
      expect(y + Number(r.getAttribute('height'))).toBeLessThan(vy + vh);
    });
  });

  it('falls back to an <a download> blob URL when showSaveFilePicker is unavailable and honors dark theme', async () => {
    delete window.showSaveFilePicker;
    document.documentElement.setAttribute('data-theme', 'dark');
    const createObjectURL = vi.fn(() => 'blob:mock-svg-url');
    const revokeObjectURL = vi.fn();
    URL.createObjectURL = createObjectURL;
    URL.revokeObjectURL = revokeObjectURL;
    const downloads = [];
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function mockClick() {
      downloads.push({ download: this.download, href: this.getAttribute('href') });
    });

    const { container } = renderSourcedForExport({ centerKeyName: undefined });
    await waitFor(() => expect(flowNodeEl(container, 'node:orders')).not.toBeNull());
    fireEvent.change(screen.getByRole('combobox', { name: 'Auto layout' }), { target: { value: 'sourced' } });
    await waitFor(() => expect(container.querySelectorAll('.lineage-datasource-group')).toHaveLength(1));

    fireEvent.click(within(container.querySelector('.lineage-toolbar')).getByRole('button', { name: 'Save' }));

    await waitFor(() => expect(downloads).toHaveLength(1));
    expect(downloads[0]).toEqual({ download: 'lineage-diagram.svg', href: 'blob:mock-svg-url' });
    expect(createObjectURL).toHaveBeenCalledTimes(1);
    expect(createObjectURL.mock.calls[0][0]).toBeInstanceOf(Blob);
    expect(revokeObjectURL).toHaveBeenCalledWith('blob:mock-svg-url');

    const svgText = await readBlobText(createObjectURL.mock.calls[0][0]);
    // Dark theme card panel (#111111), group title text (#e5e7eb), up (#22c55e) and danger (#f87171) tokens used.
    expect(svgText).toContain('fill="#111111"');
    expect(svgText).toContain('fill="#e5e7eb"');
    expect(svgText).toContain('#22c55e');
    expect(svgText).toContain('#f87171');
    expect(svgText).toContain('class="lineage-datasource-group"');
    expect(svgText).not.toContain('foreignObject');
  });

  it('treats showSaveFilePicker AbortError as a silent cancellation', async () => {
    window.showSaveFilePicker = vi.fn().mockRejectedValue(
      Object.assign(new Error('User cancelled'), { name: 'AbortError' }),
    );
    const createObjectURL = vi.fn(() => 'blob:should-not-be-used');
    URL.createObjectURL = createObjectURL;
    const clickSpy = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {});

    const { container } = renderSourcedForExport();
    await waitFor(() => expect(flowNodeEl(container, 'node:orders')).not.toBeNull());

    fireEvent.click(within(container.querySelector('.lineage-toolbar')).getByRole('button', { name: 'Save' }));

    await waitFor(() => expect(window.showSaveFilePicker).toHaveBeenCalledTimes(1));
    await act(async () => {
      await new Promise((resolve) => setTimeout(resolve, 30));
    });
    expect(createObjectURL).not.toHaveBeenCalled();
    expect(clickSpy).not.toHaveBeenCalled();
  });
});
