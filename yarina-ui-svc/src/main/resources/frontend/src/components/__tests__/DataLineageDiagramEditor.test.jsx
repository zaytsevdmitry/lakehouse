import React from 'react';
import { describe, expect, it, beforeEach, vi } from 'vitest';
import { act, render, screen, waitFor, fireEvent, within } from '@testing-library/react';
import { MarkerType } from '@xyflow/react';
import DataLineageDiagramEditor, {
  buildLineageGraph,
  setNodePosition,
  addLineageDataset,
  addLineageDatasets,
  distributeLineagePositions,
  removeLineageDataset,
  EDGE_TYPE,
} from '../DataLineageDiagramEditor';
import { api } from '../../api.js';

vi.mock('../../api.js', () => {
  const api = vi.fn();
  const encodePath = (path) => String(path).split('/').map((part) => encodeURIComponent(part)).join('/');
  const lineagePath = (wsId, side, keyName, depth) => {
    const params = new URLSearchParams({ keyName });
    if (depth != null) params.set('depth', String(depth));
    return `/api/workspaces/${encodePath(wsId)}/lineage/${side}?${params.toString()}`;
  };
  return {
    api,
    encodePath,
    fetchLineageSources: (wsId, keyName, depth) => api(lineagePath(wsId, 'sources', keyName, depth)),
    fetchLineageReceivers: (wsId, keyName, depth) => api(lineagePath(wsId, 'receivers', keyName, depth)),
  };
});

const DATASET_A_YAML = 'kind: DataSet\nkeyName: DataSet_A\nsources: {}\n';
const DATASET_B_YAML = (
  'kind: DataSet\n'
  + 'keyName: DataSet_B\n'
  + 'sources:\n'
  + '  DataSet_A:\n'
  + '    properties: {}\n'
);

const tree = [
  { path: 'datasets/DataSet_A.yaml', kind: 'DataSet', keyName: 'DataSet_A' },
  { path: 'datasets/DataSet_B.yaml', kind: 'DataSet', keyName: 'DataSet_B' },
];

const wsId = 'ws-test';

function makeDoc(positions = {}) {
  return {
    kind: 'DataLineageDiagram',
    spec: {
      datasets: ['DataSet_A', 'DataSet_B'],
      layout: { positions },
    },
  };
}

function mockWorkspaceReads() {
  api.mockImplementation(async (path) => {
    if (String(path).includes('DataSet_A')) return { yaml: DATASET_A_YAML };
    if (String(path).includes('DataSet_B')) return { yaml: DATASET_B_YAML };
    throw new Error('no data set file for ' + path);
  });
}

beforeEach(() => {
  api.mockReset();
  mockWorkspaceReads();
});

describe('buildLineageGraph', () => {
  it('exposes exactly two nodes', () => {
    const { nodes } = buildLineageGraph(makeDoc(), {
      DataSet_A: { keyName: 'DataSet_A', doc: { kind: 'DataSet', keyName: 'DataSet_A', sources: {} } },
      DataSet_B: {
        keyName: 'DataSet_B',
        doc: { kind: 'DataSet', keyName: 'DataSet_B', sources: { DataSet_A: { properties: {} } } },
      },
    });
    expect(nodes).toHaveLength(2);
    expect(nodes.map((n) => n.id)).toEqual(['DataSet_A', 'DataSet_B']);
    expect(nodes.every((n) => n.type === 'lineageNode')).toBe(true);
  });

  it('flows horizontally by default when no positions are stored', () => {
    const { nodes } = buildLineageGraph(makeDoc(), {});
    const [a, b] = nodes;
    expect(a.position.x).toBe(0);
    expect(a.position.y).toBe(0);
    expect(b.position.x).toBeGreaterThan(a.position.x);
  });

  it('creates a single directional A->B edge from DataSet.B sources', () => {
    const { edges } = buildLineageGraph(makeDoc(), {
      DataSet_A: { keyName: 'DataSet_A', doc: { kind: 'DataSet', keyName: 'DataSet_A', sources: {} } },
      DataSet_B: {
        keyName: 'DataSet_B',
        doc: { kind: 'DataSet', keyName: 'DataSet_B', sources: { DataSet_A: { properties: {} } } },
      },
    });
    expect(edges).toHaveLength(1);
    expect(edges[0].source).toBe('DataSet_A');
    expect(edges[0].target).toBe('DataSet_B');
    expect(edges[0].markerEnd.type).toBe(MarkerType.ArrowClosed);
    expect(edges[0]).not.toEqual(expect.objectContaining({ sourceHandle: expect.anything() }));
  });

  it('draws the connectors with the rounded custom edge type', () => {
    const { edges } = buildLineageGraph(makeDoc(), {
      DataSet_A: { keyName: 'DataSet_A', doc: { kind: 'DataSet', keyName: 'DataSet_A', sources: {} } },
      DataSet_B: {
        keyName: 'DataSet_B',
        doc: { kind: 'DataSet', keyName: 'DataSet_B', sources: { DataSet_A: { properties: {} } } },
      },
    });
    expect(edges[0].type).toBe(EDGE_TYPE);
    expect(edges[0].type).not.toBe('smoothstep');
    expect(edges[0].style.strokeLinecap).toBe('round');
    expect(edges[0].style.strokeLinejoin).toBe('round');
  });

  it('skips sources that are not part of the diagram', () => {
    const { edges } = buildLineageGraph(makeDoc(), {
      DataSet_B: {
        keyName: 'DataSet_B',
        doc: { kind: 'DataSet', keyName: 'DataSet_B', sources: { DataSet_Unknown: { properties: {} } } },
      },
    });
    expect(edges).toHaveLength(0);
  });

  it('accepts a sources list as well as the sources map', () => {
    const { edges } = buildLineageGraph(makeDoc(), {
      DataSet_A: { keyName: 'DataSet_A', doc: { kind: 'DataSet', keyName: 'DataSet_A', sources: [] } },
      DataSet_B: {
        keyName: 'DataSet_B',
        doc: { kind: 'DataSet', keyName: 'DataSet_B', sources: [{ keyName: 'DataSet_A' }] },
      },
    });
    expect(edges).toHaveLength(1);
    expect(edges[0].source).toBe('DataSet_A');
    expect(edges[0].target).toBe('DataSet_B');
  });
});

describe('setNodePosition', () => {
  it('writes rounded coordinates into doc.spec.layout.positions', () => {
    const doc = makeDoc({ DataSet_A: { x: 12.6, y: -3.2 } });
    const next = setNodePosition(doc, 'DataSet_A', { x: 41.4, y: 72.8 });
    expect(next).not.toBe(doc);
    expect(next.spec.layout.positions).toEqual({ DataSet_A: { x: 41, y: 73 } });
    expect(doc.spec.layout.positions.DataSet_A).toEqual({ x: 12.6, y: -3.2 });
  });

  it('preserves existing positions of peer nodes', () => {
    const doc = makeDoc({ DataSet_A: { x: 10, y: 20 } });
    const next = setNodePosition(doc, 'DataSet_B', { x: 5, y: 6 });
    expect(next.spec.layout.positions).toEqual({
      DataSet_A: { x: 10, y: 20 },
      DataSet_B: { x: 5, y: 6 },
    });
  });

  it('creates spec.layout.positions when missing', () => {
    const doc = { kind: 'DataLineageDiagram', spec: { datasets: ['DataSet_A'] } };
    const next = setNodePosition(doc, 'DataSet_A', { x: 100, y: 200 });
    expect(next.spec.layout.positions.DataSet_A).toEqual({ x: 100, y: 200 });
    expect(next.spec.datasets).toEqual(doc.spec.datasets);
  });
});

describe('addLineageDataset', () => {
  it('appends a key to spec.datasets and places it after the existing nodes', () => {
    const next = addLineageDataset(makeDoc(), 'DataSet_C');
    expect(next.spec.datasets).toEqual(['DataSet_A', 'DataSet_B', 'DataSet_C']);
    expect(next.spec.layout.positions.DataSet_C).toEqual({ x: 620, y: 0 });
  });

  it('does not duplicate an existing data set', () => {
    const doc = makeDoc();
    const next = addLineageDataset(doc, 'DataSet_A');
    expect(next).toBe(doc);
    expect(next.spec.datasets).toEqual(['DataSet_A', 'DataSet_B']);
  });

  it('creates spec.datasets when the diagram is brand new', () => {
    const doc = { kind: 'DataLineageDiagram', keyName: 'lineage_1' };
    const next = addLineageDataset(doc, 'DataSet_A');
    expect(next.spec.datasets).toEqual(['DataSet_A']);
    expect(next.spec.layout.positions.DataSet_A).toEqual({ x: 0, y: 0 });
  });
});

describe('removeLineageDataset', () => {
  it('drops the key from spec.datasets and its stored position', () => {
    const doc = makeDoc({ DataSet_A: { x: 0, y: 0 }, DataSet_B: { x: 310, y: 40 } });
    const next = removeLineageDataset(doc, 'DataSet_A');
    expect(next.spec.datasets).toEqual(['DataSet_B']);
    expect(next.spec.layout.positions).toEqual({ DataSet_B: { x: 310, y: 40 } });
  });

  it('returns the same document when the key is not on the diagram', () => {
    const doc = makeDoc();
    expect(removeLineageDataset(doc, 'DataSet_C')).toBe(doc);
  });
});

describe('distributeLineagePositions', () => {
  it('places a source batch in one column left of the anchor and spreads it on Y', () => {
    const positions = distributeLineagePositions({ x: 1000, y: 500 }, ['A', 'B', 'C'], 'left');
    expect(Object.keys(positions)).toEqual(['A', 'B', 'C']);
    expect(Object.values(positions).every((position) => position.x === 690)).toBe(true);
    expect(positions.A.y).toBeLessThan(positions.B.y);
    expect(positions.B.y).toBeLessThan(positions.C.y);
    expect(positions.B.y).toBe(500);
    expect(positions.A.y).toBe(500 - (positions.B.y - positions.A.y));
    expect(positions.C.y).toBe(500 + (positions.B.y - positions.A.y));
  });

  it('places a receiver batch in one column right of the anchor', () => {
    const positions = distributeLineagePositions({ x: 10, y: 0 }, ['X', 'Y'], 'right');
    expect(Object.values(positions).every((position) => position.x === 320)).toBe(true);
    expect(positions.X.y).toBe(-73);
    expect(positions.Y.y).toBe(73);
  });

  it('keeps a single node at the anchor height and handles an empty batch', () => {
    expect(distributeLineagePositions({ x: 300, y: 120 }, ['Only'], 'left')).toEqual({
      Only: { x: -10, y: 120 },
    });
    expect(distributeLineagePositions({ x: 300, y: 120 }, [], 'right')).toEqual({});
  });
});

describe('addLineageDatasets', () => {
  it('appends a batch once and registers all supplied positions', () => {
    const positions = { C: { x: 1.6, y: 2.4 }, D: { x: -30, y: 40 } };
    const next = addLineageDatasets(makeDoc({ DataSet_A: { x: 5, y: 6 } }), ['C', 'D'], positions);
    expect(next.spec.datasets).toEqual(['DataSet_A', 'DataSet_B', 'C', 'D']);
    expect(next.spec.layout.positions.DataSet_A).toEqual({ x: 5, y: 6 });
    expect(next.spec.layout.positions.C).toEqual({ x: 2, y: 2 });
    expect(next.spec.layout.positions.D).toEqual({ x: -30, y: 40 });
  });

  it('ignores data sets already on the canvas and returns the same document', () => {
    const doc = makeDoc();
    expect(addLineageDatasets(doc, ['DataSet_A', 'DataSet_B'], {})).toBe(doc);
  });

  it('creates the layout when the diagram has none', () => {
    const doc = { kind: 'DataLineageDiagram', spec: { datasets: ['A'] } };
    const next = addLineageDatasets(doc, ['B'], { B: { x: 10, y: 20 } });
    expect(next.spec.datasets).toEqual(['A', 'B']);
    expect(next.spec.layout.positions).toEqual({ B: { x: 10, y: 20 } });
  });
});

describe('DataLineageDiagramEditor', () => {
  it('mounts and resolves workspace data set documents', async () => {
    render(<DataLineageDiagramEditor doc={makeDoc()} onChange={vi.fn()} tree={tree} wsId={wsId} />);
    expect(await screen.findByText('DataSet_A')).toBeInTheDocument();
    expect(screen.getByText('DataSet_B')).toBeInTheDocument();
  });

  it('loads the data sets on the canvas before the rest of the workspace', async () => {
    const unrelated = Array.from({ length: 30 }, (_, i) => ({
      path: `datasets/unrelated_${i}.yaml`, kind: 'DataSet', keyName: `Unrelated_${i}`,
    }));
    const requested = [];
    api.mockImplementation(async (path) => {
      requested.push(String(path));
      if (String(path).includes('DataSet_A.yaml')) return { yaml: DATASET_A_YAML };
      if (String(path).includes('DataSet_B.yaml')) return { yaml: DATASET_B_YAML };
      return new Promise(() => {}); // the rest of the workspace keeps loading
    });
    const { container } = render(
      <DataLineageDiagramEditor doc={makeDoc()} onChange={vi.fn()} tree={[...unrelated, ...tree]} wsId={wsId} />,
    );

    await waitFor(() => {
      expect(container.querySelectorAll('.react-flow__edge')).toHaveLength(1);
    });
    expect(requested.slice(0, 2)).toEqual([
      expect.stringContaining('DataSet_A.yaml'),
      expect.stringContaining('DataSet_B.yaml'),
    ]);
  });

  it('hands exactly 2 nodes and 1 directional edge over to the flow canvas', async () => {
    const { container } = render(
      <DataLineageDiagramEditor doc={makeDoc()} onChange={vi.fn()} tree={tree} wsId={wsId} />,
    );
    await screen.findByText('DataSet_A');
    await waitFor(() => {
      expect(container.querySelectorAll('.react-flow__node')).toHaveLength(2);
      expect(container.querySelectorAll('.react-flow__edge')).toHaveLength(1);
    });
    const firstNode = [...container.querySelectorAll('.react-flow__node')][0];
    expect(firstNode).toHaveClass('react-flow__node-lineageNode');
    expect(container.querySelectorAll(`.react-flow__edge-${EDGE_TYPE}`)).toHaveLength(1);
  });

  it('marks the left handle as target and the right handle as source', async () => {
    const { container } = render(
      <DataLineageDiagramEditor doc={makeDoc()} onChange={vi.fn()} tree={tree} wsId={wsId} />,
    );
    await screen.findByText('DataSet_A');
    await waitFor(() => {
      const left = container.querySelector('.lineage-handle--left');
      const right = container.querySelector('.lineage-handle--right');
      expect(left).not.toBeNull();
      expect(right).not.toBeNull();
      expect(left).toHaveClass('react-flow__handle-left', 'target');
      expect(right).toHaveClass('react-flow__handle-right', 'source');
    });
  });

  it('persists a dragged node position through onChange into spec.layout.positions', async () => {
    const onChange = vi.fn();
    render(<DataLineageDiagramEditor doc={makeDoc()} onChange={onChange} tree={tree} wsId={wsId} />);
    const nodeEl = (await screen.findByText('DataSet_A')).closest('.react-flow__node');
    expect(nodeEl).not.toBeNull();

    const view = document.defaultView._globalProxy;
    fireEvent.mouseDown(nodeEl, { view, clientX: 200, clientY: 200, button: 0, bubbles: true, cancelable: true });
    fireEvent.mouseMove(view, { view, clientX: 260, clientY: 210, button: 0, bubbles: true, cancelable: true });
    fireEvent.mouseUp(view, { view, clientX: 260, clientY: 210, button: 0, bubbles: true, cancelable: true });

    await waitFor(() => {
      expect(onChange).toHaveBeenCalledTimes(1);
      const next = onChange.mock.calls[0][0];
      const position = next.spec.layout.positions.DataSet_A;
      expect(position).toEqual({ x: expect.any(Number), y: expect.any(Number) });
      expect(Array.isArray(next.spec.datasets)).toBe(true);
    });
  });

  it('renders Add/Remove/Edit on the canvas when editable', async () => {
    const { container } = render(
      <DataLineageDiagramEditor doc={makeDoc()} onChange={vi.fn()} tree={tree} wsId={wsId} />,
    );
    await screen.findByText('DataSet_A');
    await waitFor(() => {
      expect(container.querySelector('.lineage-toolbar')).not.toBeNull();
    });
    expect(screen.getByRole('button', { name: 'Add' })).not.toBeDisabled();
    expect(screen.getByRole('button', { name: 'Remove' })).toBeDisabled();
  });

  it('hides modelling tools in read-only mode while keeping shared controls', async () => {
    const { container } = render(
      <DataLineageDiagramEditor doc={makeDoc()} onChange={vi.fn()} tree={tree} wsId={wsId} readOnly />,
    );
    await screen.findByText('DataSet_A');
    await waitFor(() => {
      expect(container.querySelector('.react-flow__node')).not.toBeNull();
      expect(container.querySelector('.lineage-toolbar')).not.toBeNull();
    });
    expect(screen.queryByRole('button', { name: 'Add' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Edit' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Remove' })).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Add sources' })).toBeDisabled();
    expect(screen.getByRole('button', { name: 'Add receivers' })).toBeDisabled();
  });

  it('adds a data set through the picker modal', async () => {
    const onChange = vi.fn();
    const { container } = render(
      <DataLineageDiagramEditor
        doc={{ kind: 'DataLineageDiagram', spec: { datasets: ['DataSet_A'], layout: { positions: {} } } }}
        onChange={onChange}
        tree={tree}
        wsId={wsId}
      />,
    );
    await screen.findByText('DataSet_A');
    fireEvent.click(screen.getByRole('button', { name: 'Add' }));
    const pickerRow = await waitFor(() => screen.getByText('DataSet_B'));
    fireEvent.click(pickerRow);
    fireEvent.click(within(container.querySelector('.modal-backdrop')).getByRole('button', { name: 'Save' }));
    await waitFor(() => {
      expect(onChange).toHaveBeenCalledTimes(1);
      const next = onChange.mock.calls[0][0];
      expect(next.spec.datasets).toEqual(['DataSet_A', 'DataSet_B']);
      expect(next.spec.layout.positions.DataSet_B).toEqual({ x: expect.any(Number), y: expect.any(Number) });
    });
  });

  it('asks for confirmation before removing the selected node', async () => {
    const onChange = vi.fn();
    render(<DataLineageDiagramEditor doc={makeDoc()} onChange={onChange} tree={tree} wsId={wsId} />);
    const nodeEl = (await screen.findByText('DataSet_A')).closest('.react-flow__node');
    fireEvent.click(nodeEl);
    const toolbarRemove = await waitFor(() => screen.getByRole('button', { name: 'Remove' }));
    await waitFor(() => expect(toolbarRemove).not.toBeDisabled());
    fireEvent.click(toolbarRemove);
    expect(await screen.findByRole('heading', { name: 'Remove data set' })).toBeInTheDocument();
    fireEvent.click(screen.getAllByRole('button', { name: 'Remove' })[1]);
    await waitFor(() => {
      expect(onChange).toHaveBeenCalledTimes(1);
      expect(onChange.mock.calls[0][0].spec.datasets).toEqual(['DataSet_B']);
    });
  });

  it('cancelling the remove confirmation keeps the diagram intact', async () => {
    const onChange = vi.fn();
    render(<DataLineageDiagramEditor doc={makeDoc()} onChange={onChange} tree={tree} wsId={wsId} />);
    const nodeEl = (await screen.findByText('DataSet_A')).closest('.react-flow__node');
    fireEvent.click(nodeEl);
    const toolbarRemove = await waitFor(() => screen.getByRole('button', { name: 'Remove' }));
    await waitFor(() => expect(toolbarRemove).not.toBeDisabled());
    fireEvent.click(toolbarRemove);
    fireEvent.click(await screen.findByRole('button', { name: 'Cancel' }));
    await waitFor(() => {
      expect(onChange).not.toHaveBeenCalled();
      expect(screen.queryByRole('heading', { name: 'Remove data set' })).not.toBeInTheDocument();
    });
  });

  it('toggles the diagram to full-screen and back', async () => {
    const { container } = render(
      <DataLineageDiagramEditor doc={makeDoc()} onChange={vi.fn()} tree={tree} wsId={wsId} />,
    );
    await screen.findByText('DataSet_A');
    const host = container.querySelector('.lineage-host');
    expect(host).not.toHaveClass('diagram-fullscreen');
    fireEvent.click(screen.getByRole('button', { name: '<-->' }));
    await waitFor(() => expect(host).toHaveClass('diagram-fullscreen'));
    fireEvent.click(screen.getByRole('button', { name: '>-<' }));
    await waitFor(() => expect(host).not.toHaveClass('diagram-fullscreen'));
  });

  it('enables Add sources / Add receivers only for a selected data set node', async () => {
    render(<DataLineageDiagramEditor doc={makeDoc()} onChange={vi.fn()} tree={tree} wsId={wsId} />);
    await screen.findByText('DataSet_A');
    const addSources = screen.getByRole('button', { name: 'Add sources' });
    const addReceivers = screen.getByRole('button', { name: 'Add receivers' });
    expect(addSources).toBeDisabled();
    expect(addReceivers).toBeDisabled();

    fireEvent.click((await screen.findByText('DataSet_B')).closest('.react-flow__node'));
    await waitFor(() => expect(addSources).not.toBeDisabled());
    expect(addReceivers).not.toBeDisabled();
  });

  it('adds the recursively discovered sources left of the selected node', async () => {
    api.mockImplementation(async (path) => {
      const target = String(path);
      if (target.includes('/lineage/sources')) {
        return [
          { path: 'datasets/DataSet_Src1.yaml', kind: 'DataSet', keyName: 'DataSet_Src1', yaml: 'kind: DataSet\nkeyName: DataSet_Src1\nsources: {}\n' },
          { path: 'datasets/DataSet_Src2.yaml', kind: 'DataSet', keyName: 'DataSet_Src2', yaml: 'kind: DataSet\nkeyName: DataSet_Src2\nsources: {}\n' },
        ];
      }
      if (target.includes('DataSet_A')) return { yaml: DATASET_A_YAML };
      if (target.includes('DataSet_B')) return { yaml: DATASET_B_YAML };
      throw new Error('unexpected ' + target);
    });
    const onChange = vi.fn();
    render(<DataLineageDiagramEditor doc={makeDoc({ DataSet_A: { x: 0, y: 0 }, DataSet_B: { x: 310, y: 0 } })} onChange={onChange} tree={tree} wsId={wsId} />);
    fireEvent.click((await screen.findByText('DataSet_B')).closest('.react-flow__node'));
    const button = screen.getByRole('button', { name: 'Add sources' });
    await waitFor(() => expect(button).not.toBeDisabled());
    fireEvent.click(button);

    await waitFor(() => expect(onChange).toHaveBeenCalledTimes(1));
    const next = onChange.mock.calls[0][0];
    expect(next.spec.datasets).toEqual(['DataSet_A', 'DataSet_B', 'DataSet_Src1', 'DataSet_Src2']);
    const sourceX = next.spec.layout.positions.DataSet_Src1.x;
    expect(sourceX).toBeLessThan(next.spec.layout.positions.DataSet_B.x);
    expect(next.spec.layout.positions.DataSet_Src2.x).toBe(sourceX);
    expect(next.spec.layout.positions.DataSet_Src1.y)
      .not.toBe(next.spec.layout.positions.DataSet_Src2.y);
    const lineageCall = api.mock.calls.find(([path]) => String(path).includes('/lineage/sources'));
    expect(lineageCall).toBeTruthy();
    expect(lineageCall[0]).toContain('keyName=DataSet_B');
    expect(lineageCall[0]).toContain('depth=1');
  });

  it('passes the selected depth to the BFF when adding sources', async () => {
    api.mockImplementation(async (path) => {
      const target = String(path);
      if (target.includes('/lineage/sources')) return [];
      if (target.includes('DataSet_A')) return { yaml: DATASET_A_YAML };
      if (target.includes('DataSet_B')) return { yaml: DATASET_B_YAML };
      throw new Error('unexpected ' + target);
    });
    render(<DataLineageDiagramEditor doc={makeDoc()} onChange={vi.fn()} tree={tree} wsId={wsId} />);
    fireEvent.click((await screen.findByText('DataSet_B')).closest('.react-flow__node'));
    fireEvent.change(screen.getByRole('combobox', { name: 'Depth' }), { target: { value: '3' } });
    fireEvent.click(screen.getByRole('button', { name: 'Add sources' }));

    await waitFor(() => {
      const call = api.mock.calls.find(([path]) => String(path).includes('/lineage/sources'));
      expect(call).toBeTruthy();
      expect(call[0]).toContain('depth=3');
    });
  });

  it('adds the recursively discovered receivers right of the selected node', async () => {
    api.mockImplementation(async (path) => {
      const target = String(path);
      if (target.includes('/lineage/receivers')) {
        return [
          { path: 'datasets/DataSet_Recv1.yaml', kind: 'DataSet', keyName: 'DataSet_Recv1', yaml: 'kind: DataSet\nkeyName: DataSet_Recv1\nsources: { DataSet_A: {} }\n' },
          { path: 'datasets/DataSet_Recv2.yaml', kind: 'DataSet', keyName: 'DataSet_Recv2', yaml: 'kind: DataSet\nkeyName: DataSet_Recv2\nsources: { DataSet_A: {} }\n' },
        ];
      }
      if (target.includes('DataSet_A')) return { yaml: DATASET_A_YAML };
      if (target.includes('DataSet_B')) return { yaml: DATASET_B_YAML };
      throw new Error('unexpected ' + target);
    });
    const onChange = vi.fn();
    render(<DataLineageDiagramEditor doc={makeDoc({ DataSet_A: { x: 0, y: 0 }, DataSet_B: { x: 310, y: 0 } })} onChange={onChange} tree={tree} wsId={wsId} />);
    fireEvent.click((await screen.findByText('DataSet_A')).closest('.react-flow__node'));
    const button = screen.getByRole('button', { name: 'Add receivers' });
    await waitFor(() => expect(button).not.toBeDisabled());
    fireEvent.click(button);

    await waitFor(() => expect(onChange).toHaveBeenCalledTimes(1));
    const next = onChange.mock.calls[0][0];
    expect(next.spec.datasets).toEqual(['DataSet_A', 'DataSet_B', 'DataSet_Recv1', 'DataSet_Recv2']);
    const receiverX = next.spec.layout.positions.DataSet_Recv1.x;
    expect(receiverX).toBeGreaterThan(next.spec.layout.positions.DataSet_A.x);
    expect(next.spec.layout.positions.DataSet_Recv2.x).toBe(receiverX);
    expect(next.spec.layout.positions.DataSet_Recv1.y)
      .not.toBe(next.spec.layout.positions.DataSet_Recv2.y);
    const lineageCall = api.mock.calls.find(([path]) => String(path).includes('/lineage/receivers'));
    expect(lineageCall[0]).toContain('keyName=DataSet_A');
    expect(lineageCall[0]).toContain('depth=1');
  });

  it('edits the selected data set in an in-canvas modal like ERDiagram', async () => {
    const onChange = vi.fn();
    const onNotice = vi.fn();
    const { container } = render(
      <DataLineageDiagramEditor
        doc={makeDoc()}
        onChange={onChange}
        tree={tree}
        wsId={wsId}
        onNotice={onNotice}
      />,
    );
    const nodeEl = (await screen.findByText('DataSet_A')).closest('.react-flow__node');
    fireEvent.click(nodeEl);
    const edit = await waitFor(() => screen.getByRole('button', { name: 'Edit' }));
    await waitFor(() => expect(edit).not.toBeDisabled());
    fireEvent.click(edit);
    expect(await screen.findByRole('heading', { name: 'kind: DataSet · DataSet_A' })).toBeInTheDocument();
    expect(container.querySelector('textarea.er-edit-yaml')).not.toBeNull();
    fireEvent.click(within(container.querySelector('.modal-backdrop')).getByRole('button', { name: 'Save' }));
    await waitFor(() => {
      const putCall = api.mock.calls.find(([path, opts]) => opts && opts.method === 'PUT');
      expect(putCall).toBeTruthy();
      expect(onNotice).toHaveBeenCalledWith('success', expect.stringContaining('DataSet_A'));
    });
  });
});
describe('Sourced layout absolute YAML positions', () => {
  const GROUP_PAD_TOP = 44;
  const GROUP_PAD_X = 24;

  const sourcedYamlByKey = {
    DataSet_A: (
      'kind: DataSet\n'
      + 'keyName: DataSet_A\n'
      + 'dataSource: pg_one\n'
      + 'databaseSchemaName: public\n'
      + 'tableName: tbl_a\n'
      + 'sources: {}\n'
    ),
    DataSet_B: (
      'kind: DataSet\n'
      + 'keyName: DataSet_B\n'
      + 'dataSource: pg_one\n'
      + 'databaseSchemaName: public\n'
      + 'tableName: tbl_b\n'
      + 'sources:\n'
      + '  DataSet_A:\n'
      + '    properties: {}\n'
    ),
    DataSet_C: (
      'kind: DataSet\n'
      + 'keyName: DataSet_C\n'
      + 'dataSourceKeyName: alpha_ds\n'
      + 'databaseSchemaName: public\n'
      + 'tableName: tbl_c\n'
      + 'sources: {}\n'
    ),
    DataSet_D: (
      'kind: DataSet\n'
      + 'keyName: DataSet_D\n'
      + 'databaseSchemaName: public\n'
      + 'tableName: tbl_d\n'
      + 'sources: {}\n'
    ),
  };

  const sourcedTree = Object.keys(sourcedYamlByKey).map((key) => ({
    path: `datasets/${key}.yaml`,
    kind: 'DataSet',
    keyName: key,
  }));

  const INITIAL_POSITIONS = {
    DataSet_A: { x: 40, y: 50 },
    DataSet_B: { x: 380, y: 50 },
    DataSet_C: { x: 720, y: 50 },
    DataSet_D: { x: 1200, y: 200 },
  };

  function makeSourcedDoc(positions = INITIAL_POSITIONS) {
    return {
      kind: 'DataLineageDiagram',
      spec: {
        datasets: ['DataSet_A', 'DataSet_B', 'DataSet_C', 'DataSet_D'],
        layout: { positions: JSON.parse(JSON.stringify(positions)) },
      },
    };
  }

  function ControlledEditor({ initialDoc, onChangeSpy, readOnly = false }) {
    const [doc, setDoc] = React.useState(initialDoc);
    return (
      <DataLineageDiagramEditor
        doc={doc}
        onChange={(next) => {
          onChangeSpy(next);
          setDoc(next);
        }}
        tree={sourcedTree}
        wsId={wsId}
        readOnly={readOnly}
      />
    );
  }

  function nodeEl(container, id) {
    return container.querySelector(`.react-flow__node[data-id="${id}"]`);
  }

  function translateOf(el) {
    const m = /translate\(\s*(-?[\d.eE]+)px,\s*(-?[\d.eE]+)px\)/.exec((el && el.style.transform) || '');
    return m ? { x: Number(m[1]), y: Number(m[2]) } : { x: NaN, y: NaN };
  }

  async function dragNode(el, from, to) {
    const view = document.defaultView._globalProxy;
    const mid = { x: from.x + 3, y: from.y + 3 };
    fireEvent.mouseDown(el, { view, clientX: from.x, clientY: from.y, button: 0, bubbles: true, cancelable: true });
    // First move crosses RF's drag threshold; second move updates the node position.
    fireEvent.mouseMove(view, { view, clientX: mid.x, clientY: mid.y, button: 0, bubbles: true, cancelable: true });
    fireEvent.mouseMove(view, { view, clientX: to.x, clientY: to.y, button: 0, bubbles: true, cancelable: true });
    fireEvent.mouseUp(view, { view, clientX: to.x, clientY: to.y, button: 0, bubbles: true, cancelable: true });
    await act(async () => {
      await new Promise((resolve) => setTimeout(resolve, 30));
    });
  }

  async function renderInSourced(onChangeSpy, { initialDoc = makeSourcedDoc(), readOnly = false } = {}) {
    const rendered = render(
      <ControlledEditor initialDoc={initialDoc} onChangeSpy={onChangeSpy} readOnly={readOnly} />,
    );
    const { container } = rendered;
    // Wait until every DataSet file has loaded so metadataByKey is fully populated.
    await screen.findByText('pg_one.public.tbl_a');
    await screen.findByText('pg_one.public.tbl_b');
    await screen.findByText('alpha_ds.public.tbl_c');
    await screen.findByText('public.tbl_d');

    fireEvent.change(screen.getByRole('combobox', { name: 'Auto layout' }), { target: { value: 'sourced' } });
    await waitFor(() => expect(container.querySelectorAll('.lineage-datasource-group')).toHaveLength(2));
    await waitFor(() => expect(nodeEl(container, 'ds-group:pg_one')).not.toBeNull());
    return rendered;
  }

  beforeEach(() => {
    api.mockImplementation(async (path) => {
      const match = /\/files\/datasets\/([^/]+)\.yaml$/.exec(String(path));
      if (match && sourcedYamlByKey[match[1]]) return { yaml: sourcedYamlByKey[match[1]] };
      throw new Error(`unexpected api path ${path}`);
    });
  });

  it('groups by dataSource/dataSourceKeyName and persists absolute child coordinates on child drag', async () => {
    const onChange = vi.fn();
    const { container } = await renderInSourced(onChange);

    const titles = [...container.querySelectorAll('.lineage-datasource-group-title')].map((el) => el.textContent);
    expect(titles).toEqual(['alpha_ds', 'pg_one']);
    expect(within(container.querySelector('.lineage-selection-panel')).getByText('Datasets: 4')).toBeInTheDocument();
    expect(nodeEl(container, 'ds-group:pg_one')).not.toBeNull();

    const pgGroupEl = nodeEl(container, 'ds-group:pg_one');
    const gp = translateOf(pgGroupEl);
    // pg_one is the second alphabetical group so its absolute x is well above 0.
    expect(gp.x).toBeGreaterThan(100);

    const absFromDom = collectAbsFromDom(container);
    // Child nodes render at absolute DOM coordinates (group position + relative offset).
    for (const key of ['DataSet_A', 'DataSet_B']) {
      expect(absFromDom[key].x).toBeGreaterThanOrEqual(gp.x + GROUP_PAD_X - 2);
      expect(absFromDom[key].y).toBeGreaterThanOrEqual(gp.y + GROUP_PAD_TOP - 2);
    }
    // Dataset without a dataSource is placed outside frames (below group bottoms).
    const groupBottoms = ['alpha_ds', 'pg_one'].map((name) => {
      const gEl = nodeEl(container, `ds-group:${name}`);
      return translateOf(gEl).y + parseFloat(gEl.style.height);
    });
    expect(absFromDom.DataSet_D.y).toBeGreaterThanOrEqual(Math.max(...groupBottoms));

    onChange.mockClear();
    const bEl = nodeEl(container, 'DataSet_B');
    const beforeB = translateOf(bEl);
    // Drag inside the frame to a new spot.
    await dragNode(bEl, { x: 400, y: 300 }, { x: 470, y: 350 });

    await waitFor(() => expect(onChange).toHaveBeenCalledTimes(1));
    const nextDoc = onChange.mock.calls[0][0];
    const positions = nextDoc.spec.layout.positions;

    // Write happened once and contains only dataset keys (never group frame ids).
    expect(Object.keys(positions).sort()).toEqual(['DataSet_A', 'DataSet_B', 'DataSet_C', 'DataSet_D']);
    expect(Object.keys(positions).some((k) => k.startsWith('ds-group:'))).toBe(false);

    const afterB = translateOf(bEl);
    expect(afterB.x).not.toBe(beforeB.x);
    // Persisted coordinates match absolute DOM coordinates, not relative child coords.
    expect(positions.DataSet_B.x).toBeGreaterThanOrEqual(afterB.x - 3);
    expect(positions.DataSet_B.x).toBeLessThanOrEqual(afterB.x + 3);
    expect(positions.DataSet_B.y).toBeGreaterThanOrEqual(afterB.y - 3);
    expect(positions.DataSet_B.y).toBeLessThanOrEqual(afterB.y + 3);

    // Relative position = abs - group; clearly different from abs (group.x > 100).
    const relativeX = positions.DataSet_B.x - translateOf(pgGroupEl).x;
    expect(Math.abs(positions.DataSet_B.x - relativeX)).toBeGreaterThan(100);
    expect(relativeX).toBeGreaterThanOrEqual(GROUP_PAD_X - 3);
    expect(positions.DataSet_B.y - translateOf(pgGroupEl).y).toBeGreaterThanOrEqual(GROUP_PAD_TOP - 3);

    // Sibling in same group, other group child and ungrouped dataset keep their positions.
    expect(positions.DataSet_A.x).toBeCloseTo(absFromDom.DataSet_A.x, 0);
    expect(positions.DataSet_A.y).toBeCloseTo(absFromDom.DataSet_A.y, 0);
    expect(positions.DataSet_C.x).toBeCloseTo(absFromDom.DataSet_C.x, 0);
    expect(positions.DataSet_C.y).toBeCloseTo(absFromDom.DataSet_C.y, 0);
    expect(positions.DataSet_D.x).toBeCloseTo(absFromDom.DataSet_D.x, 0);
    expect(positions.DataSet_D.y).toBeCloseTo(absFromDom.DataSet_D.y, 0);
  });

  function collectAbsFromDom(container) {
    const out = {};
    ['DataSet_A', 'DataSet_B', 'DataSet_C', 'DataSet_D'].forEach((key) => {
      out[key] = translateOf(nodeEl(container, key));
    });
    return out;
  }

  it('persists absolute child coordinates when dragging a group frame without group keys or sibling shifts', async () => {
    const onChange = vi.fn();
    const { container } = await renderInSourced(onChange);

    const pgGroupEl = nodeEl(container, 'ds-group:pg_one');
    const gpBefore = translateOf(pgGroupEl);
    const before = collectAbsFromDom(container);

    onChange.mockClear();
    await dragNode(pgGroupEl, { x: 500, y: 300 }, { x: 620, y: 390 });

    await waitFor(() => expect(onChange).toHaveBeenCalledTimes(1));
    const positions = onChange.mock.calls[0][0].spec.layout.positions;

    expect(Object.keys(positions).sort()).toEqual(['DataSet_A', 'DataSet_B', 'DataSet_C', 'DataSet_D']);
    expect(Object.keys(positions).some((k) => k.startsWith('ds-group:'))).toBe(false);

    const gpAfter = translateOf(pgGroupEl);
    const dx = gpAfter.x - gpBefore.x;
    const dy = gpAfter.y - gpBefore.y;
    expect(Math.abs(dx) + Math.abs(dy)).toBeGreaterThan(20);

    const after = collectAbsFromDom(container);
    for (const key of ['DataSet_A', 'DataSet_B']) {
      // Child DOM absolute position shifted with group by (dx, dy).
      expect(after[key].x).toBeCloseTo(before[key].x + dx, 0);
      expect(after[key].y).toBeCloseTo(before[key].y + dy, 0);
      // YAML persisted absolute = DOM absolute.
      expect(positions[key].x).toBeGreaterThanOrEqual(after[key].x - 3);
      expect(positions[key].x).toBeLessThanOrEqual(after[key].x + 3);
      expect(positions[key].y).toBeGreaterThanOrEqual(after[key].y - 3);
      expect(positions[key].y).toBeLessThanOrEqual(after[key].y + 3);
    }

    // Datasets in other groups and outside groups did not move.
    for (const key of ['DataSet_C', 'DataSet_D']) {
      expect(positions[key].x).toBeCloseTo(before[key].x, 0);
      expect(positions[key].y).toBeCloseTo(before[key].y, 0);
    }
  });

  it('does not persist positions on drag when readOnly', async () => {
    const onChange = vi.fn();
    const { container } = await renderInSourced(onChange, { readOnly: true });
    onChange.mockClear();

    await dragNode(nodeEl(container, 'ds-group:pg_one'), { x: 500, y: 300 }, { x: 600, y: 380 });
    await dragNode(nodeEl(container, 'DataSet_B'), { x: 500, y: 300 }, { x: 580, y: 340 });
    expect(onChange).not.toHaveBeenCalled();
  });

  it('reopens saved positions at exact coordinates and survives Default/Sourced/Aligned round trips', async () => {
    const savedPositions = {
      DataSet_A: { x: 123, y: 456 },
      DataSet_B: { x: 789, y: 654 },
      DataSet_C: { x: 345, y: 987 },
      DataSet_D: { x: -120, y: 333 },
    };
    const onChange = vi.fn();
    const first = render(
      <DataLineageDiagramEditor
        doc={makeSourcedDoc(savedPositions)}
        onChange={onChange}
        tree={sourcedTree}
        wsId={wsId}
      />,
    );
    await screen.findByText('pg_one.public.tbl_b');
    const { container } = first;

    // Opens in Default mode with exact saved coordinates and no group frames.
    expect(container.querySelectorAll('.lineage-datasource-group')).toHaveLength(0);
    for (const [key, pos] of Object.entries(savedPositions)) {
      const p = translateOf(nodeEl(container, key));
      expect(p.x).toBe(pos.x);
      expect(p.y).toBe(pos.y);
    }
    expect(onChange).not.toHaveBeenCalled();
    first.unmount();

    // Reopen persisted doc in a fresh editor and cycle Sourced -> Default -> Sourced.
    const second = render(
      <ControlledEditor initialDoc={makeSourcedDoc(savedPositions)} onChangeSpy={onChange} />,
    );
    const c2 = second.container;
    await screen.findByText('pg_one.public.tbl_b');
    for (const [key, pos] of Object.entries(savedPositions)) {
      const p = translateOf(nodeEl(c2, key));
      expect(p.x).toBe(pos.x);
      expect(p.y).toBe(pos.y);
    }

    const selectLayout = (value) => {
      fireEvent.change(screen.getByRole('combobox', { name: 'Auto layout' }), { target: { value } });
    };

    selectLayout('sourced');
    await waitFor(() => expect(c2.querySelectorAll('.lineage-datasource-group')).toHaveLength(2));
    let gp = translateOf(nodeEl(c2, 'ds-group:pg_one'));
    expect(gp.x).toBeGreaterThan(0);
    for (const key of ['DataSet_A', 'DataSet_B']) {
      const p = translateOf(nodeEl(c2, key));
      expect(Number.isFinite(p.x)).toBe(true);
      expect(Number.isFinite(p.y)).toBe(true);
      expect(p.x).toBeGreaterThanOrEqual(gp.x + GROUP_PAD_X - 2);
      expect(p.y).toBeGreaterThanOrEqual(gp.y + GROUP_PAD_TOP - 2);
    }

    selectLayout('default');
    await waitFor(() => expect(c2.querySelectorAll('.lineage-datasource-group')).toHaveLength(0));
    selectLayout('aligned');
    await waitFor(() => expect(c2.querySelectorAll('.lineage-datasource-group')).toHaveLength(0));

    selectLayout('sourced');
    await waitFor(() => expect(c2.querySelectorAll('.lineage-datasource-group')).toHaveLength(2));
    gp = translateOf(nodeEl(c2, 'ds-group:pg_one'));
    for (const key of ['DataSet_A', 'DataSet_B']) {
      const p = translateOf(nodeEl(c2, key));
      expect(p.x).toBeGreaterThanOrEqual(gp.x + GROUP_PAD_X - 2);
      expect(p.y).toBeGreaterThanOrEqual(gp.y + GROUP_PAD_TOP - 2);
    }

    selectLayout('default');
    await waitFor(() => expect(c2.querySelectorAll('.lineage-datasource-group')).toHaveLength(0));
    // Flat layout positions are all distinct (not reset or piled at (0,0)).
    const lastPositions = onChange.mock.calls.at(-1)[0].spec.layout.positions;
    const renderedKeys = ['DataSet_A', 'DataSet_B', 'DataSet_C', 'DataSet_D'].map((key) => {
      const p = translateOf(nodeEl(c2, key));
      expect(lastPositions[key].x).toBe(p.x);
      expect(lastPositions[key].y).toBe(p.y);
      return `${p.x},${p.y}`;
    });
    expect(new Set(renderedKeys).size).toBe(4);
  });
});
