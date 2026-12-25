import React from 'react';
import { describe, expect, it, vi } from 'vitest';
import { render, screen, fireEvent, waitFor, within } from '@testing-library/react';
import DataLineageCanvas, {
  EDGE_CURVATURE,
  FIT_VIEW_OPTIONS,
  buildLineageLayout,
  buildLineageLayoutAligned,
  buildLineageLayoutReverse,
  depthValue,
  keyOfNode,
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
