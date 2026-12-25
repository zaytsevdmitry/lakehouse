import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Background,
  BackgroundVariant,
  BaseEdge,
  Controls,
  Handle,
  MarkerType,
  Position,
  ReactFlow,
  applyNodeChanges,
  getBezierPath,
} from '@xyflow/react';
import '@xyflow/react/dist/style.css';

const DEFAULT_COLOR = '#2563eb';

/** Shared sizing and connector constants used by both lineage views. */
export const NODE_WIDTH = 220;
export const NODE_GAP_X = 90;
export const NODE_GAP_Y = 36;
export const NODE_HEIGHT = 110;
export const EDGE_CORNER_RADIUS = 16;
export const EDGE_STEP_OFFSET = 20;
export const EDGE_CURVATURE = 0.35;
export const EDGE_TYPE = 'lineageEdge';
export const FIT_VIEW_OPTIONS = { padding: 0.25, maxZoom: 1 };

export const DEPTH_OPTIONS = [
  { value: '1', label: '1' },
  { value: '2', label: '2' },
  { value: '3', label: '3' },
  { value: 'All', label: 'All' },
];

/** Depth values sent to the BFF: `null` means no depth limit. */
export function depthValue(value) {
  return value === 'All' || value == null ? null : Number(value);
}

/** Dataset key of a React Flow node id (Catalog uses `node:<key>`, Modelling uses `<key>`). */
export function nodeKey(id) {
  const text = String(id == null ? '' : id);
  return text.startsWith('node:') ? text.slice(5) : text;
}

export function keyOfNode(node) {
  if (node && node.data && node.data.keyName) return String(node.data.keyName);
  return nodeKey(node && node.id);
}

function asNumber(value) {
  const n = Number(value);
  return Number.isFinite(n) ? n : null;
}

function asPositions(layout) {
  return layout && typeof layout.positions === 'object' && layout.positions ? layout.positions : {};
}

/**
 * Full physical table name `dataSource.databaseSchemaName.tableName` from either a
 * Catalog DataSetDTO or a YAML DataSet document (fields on the top level or in `spec`).
 * Empty/missing segments are skipped so the UI never renders `undefined`/`null`.
 */
export function lineageTableFullName(source) {
  if (!source || typeof source !== 'object') return '';
  const spec = source.spec && typeof source.spec === 'object' ? source.spec : {};
  const fields = { ...source, ...spec };
  let dataSource = fields.dataSourceKeyName || fields.dataSource;
  if (dataSource && typeof dataSource === 'object') dataSource = dataSource.keyName;
  const schema = fields.databaseSchemaName || fields.schemaName || fields.databaseSchema;
  const table = fields.tableName || fields.table;
  return [dataSource, schema, table]
    .map((value) => (value == null ? '' : String(value).trim()))
    .filter(Boolean)
    .join('.');
}

/** Builds the styled directional connector between two dataset keys. */
export function buildFlowEdge(from, to) {
  return {
    id: `${from}->${to}`,
    source: from,
    target: to,
    type: EDGE_TYPE,
    markerEnd: { type: MarkerType.ArrowClosed, color: DEFAULT_COLOR, width: 16, height: 16 },
    style: {
      stroke: DEFAULT_COLOR,
      strokeWidth: 1.5,
      strokeLinecap: 'round',
      strokeLinejoin: 'round',
    },
  };
}

/**
 * Key names of the datasets a DataSet document reads from. The configuration stores them
 * as a map (`sources: {key: {}}`), but a hand-written document may use a list; both forms
 * are accepted, matching what the editor and the lineage endpoint understand.
 */
export function lineageSourceKeys(dsDoc) {
  const sources = dsDoc && dsDoc.sources;
  if (Array.isArray(sources)) {
    return sources
      .map((source) => (typeof source === 'string'
        ? source
        : source && (source.keyName || source.key || source.name)))
      .filter(Boolean);
  }
  return sources && typeof sources === 'object' ? Object.keys(sources) : [];
}

/**
 * Breadth-first distances from {@code start} over the given adjacency map.
 * The center itself is distance 0; unreachable vertices are absent.
 */
function distances(start, adjacency) {
  const dist = new Map([[start, 0]]);
  const queue = [start];
  let qi = 0;
  while (qi < queue.length) {
    const node = queue[qi++];
    (adjacency.get(node) || []).forEach((next) => {
      if (!dist.has(next)) {
        dist.set(next, dist.get(node) + 1);
        queue.push(next);
      }
    });
  }
  return dist;
}

/**
 * Longest-path ranks with `rank(start) = 0` and
 * `rank(key) = max_{key -> next in adjacency}(rank(next) + 1)`, restricted to
 * `allowed` (plus `start`). The `visiting` recursion stack breaks cycles in
 * malformed configs so the computation always terminates.
 */
function longestRanks(start, adjacency, allowed) {
  const memo = new Map([[start, 0]]);
  const visiting = new Set([start]);
  const rank = (key) => {
    if (memo.has(key)) return memo.get(key);
    if (visiting.has(key)) return 0;
    visiting.add(key);
    let best = 0;
    for (const next of adjacency.get(key) || []) {
      if (next === start || allowed.has(next)) {
        best = Math.max(best, rank(next) + 1);
      }
    }
    visiting.delete(key);
    memo.set(key, best);
    return best;
  };
  allowed.forEach((key) => rank(key));
  return memo;
}

/**
 * Shared left-to-right layered layout based on longest-path ranks.
 * Upstream ancestors of `center` go to the left with
 * `layer(u) = max_{u -> v} (layer(v) + 1)` (`layer(center) = 0`), and downstream
 * descendants go to the right with `layer(d) = max_{p -> d} (layer(p) + 1)`.
 * Every edge inside either subgraph therefore spans strictly left to right.
 * Columns are laid out from the center outwards and ordered within each column
 * by the barycentric Y of already placed neighbours in the inner column.
 */
function layoutDirection(mode) {
  return mode === 'reverse'
    ? { sourcePosition: Position.Left, targetPosition: Position.Right }
    : { sourcePosition: Position.Right, targetPosition: Position.Left };
}

function nodeDegreeMaps(vertices, edges) {
  const ids = [...new Set((vertices || []).filter(Boolean))];
  const incoming = new Map(ids.map((id) => [id, 0]));
  const outgoing = new Map(ids.map((id) => [id, 0]));
  (edges || []).forEach((edge) => {
    if (!edge || !edge.from || !edge.to) return;
    if (!outgoing.has(edge.from) || !incoming.has(edge.to)) return;
    outgoing.set(edge.from, (outgoing.get(edge.from) || 0) + 1);
    incoming.set(edge.to, (incoming.get(edge.to) || 0) + 1);
  });
  return { ids, incoming, outgoing };
}

/** Reverse (right-to-left) layout: sources at rightmost column, sinks at leftmost. */
export function buildLineageLayoutReverse(vertices, edges) {
  const { ids, incoming, outgoing } = nodeDegreeMaps(vertices, edges);
  const forward = new Map();
  const backward = new Map();
  const add = (map, key, value) => {
    if (!map.has(key)) map.set(key, []);
    map.get(key).push(value);
  };
  (edges || []).forEach((e) => {
    if (!e || !e.from || !e.to) return;
    if (!incoming.has(e.from) || !incoming.has(e.to)) return;
    add(forward, e.from, e.to);
    add(backward, e.to, e.from);
  });

  const depth = new Map();
  const visiting = new Set();
  const getDepth = (key) => {
    if (depth.has(key)) return depth.get(key);
    if (visiting.has(key)) return 0;
    visiting.add(key);
    let best = 0;
    for (const prev of backward.get(key) || []) {
      best = Math.max(best, getDepth(prev) + 1);
    }
    visiting.delete(key);
    depth.set(key, best);
    return best;
  };
  ids.forEach((id) => getDepth(id));

  const maxDepth = ids.reduce((max, id) => Math.max(max, depth.get(id) || 0), 0);
  const columns = new Map();
  ids.forEach((id) => {
    // Right edge = sources (depth 0), left edge = deepest sinks.
    const col = maxDepth - (depth.get(id) || 0);
    if (!columns.has(col)) columns.set(col, []);
    columns.get(col).push(id);
  });

  const stepX = NODE_WIDTH + NODE_GAP_X;
  const stepY = NODE_HEIGHT + NODE_GAP_Y;
  const placed = new Map();
  const nodes = [];
  const colKeys = [...columns.keys()].sort((a, b) => b - a); // right to left (sources first)
  colKeys.forEach((col) => {
    const keys = [...columns.get(col)].sort((a, b) => {
      // upstream neighbors (to the right, already placed)
      const neighbors = (backward.get(a) || []).map((n) => placed.get(n)).filter(Boolean);
      const neighborsB = (backward.get(b) || []).map((n) => placed.get(n)).filter(Boolean);
      const ba = neighbors.length ? neighbors.reduce((s, p) => s + p.y, 0) / neighbors.length : Number.POSITIVE_INFINITY;
      const bb = neighborsB.length ? neighborsB.reduce((s, p) => s + p.y, 0) / neighborsB.length : Number.POSITIVE_INFINITY;
      if (ba !== bb) return ba - bb;
      return String(a).localeCompare(String(b));
    });
    const x = col * stepX;
    keys.forEach((key, i) => {
      const y = Math.round((i - (keys.length - 1) / 2) * stepY);
      placed.set(key, { x, y });
      nodes.push({
        id: `node:${key}`,
        type: 'lineageNode',
        position: { x, y },
        sourcePosition: Position.Left,
        targetPosition: Position.Right,
        data: { keyName: key, label: key, center: false },
      });
    });
  });

  const nodeIds = new Set(nodes.map((n) => n.id));
  const flowEdges = (edges || [])
    .filter((e) => e && nodeIds.has(`node:${e.from}`) && nodeIds.has(`node:${e.to}`))
    .map((e) => ({
      ...buildFlowEdge(`node:${e.from}`, `node:${e.to}`),
      id: `edge:${e.from}:${e.to}`,
      sourceHandle: undefined,
      targetHandle: undefined,
      source: `node:${e.from}`,
      target: `node:${e.to}`,
    }));
  // mark positions on edges for ReactFlow bezier orientation
  flowEdges.forEach((edge) => {
    edge.sourcePosition = Position.Left;
    edge.targetPosition = Position.Right;
  });

  return { nodes, edges: flowEdges };
}

/**
 * Aligned left-to-right layout: every root (`incoming === 0`) is pinned to the
 * leftmost column (`col = 0`), every sink (`outgoing === 0`) to the rightmost
 * column (`col = maxCol`), and intermediate datasets are ranked by longest path
 * from the roots. The `visiting` recursion stack guards against cycles.
 */
export function buildLineageLayoutAligned(vertices, edges) {
  const { ids, incoming, outgoing } = nodeDegreeMaps(vertices, edges);
  const forward = new Map();
  const backward = new Map();
  const add = (map, key, value) => {
    if (!map.has(key)) map.set(key, []);
    map.get(key).push(value);
  };
  (edges || []).forEach((e) => {
    if (!e || !e.from || !e.to) return;
    if (!incoming.has(e.from) || !incoming.has(e.to)) return;
    add(forward, e.from, e.to);
    add(backward, e.to, e.from);
  });

  const rank = new Map();
  const visiting = new Set();
  const getRank = (key) => {
    if (rank.has(key)) return rank.get(key);
    if (visiting.has(key)) return 0;
    visiting.add(key);
    let best = 0;
    for (const prev of backward.get(key) || []) {
      best = Math.max(best, getRank(prev) + 1);
    }
    visiting.delete(key);
    rank.set(key, best);
    return best;
  };
  ids.forEach((id) => getRank(id));

  const maxCol = Math.max(1, ids.reduce((max, id) => Math.max(max, rank.get(id) || 0), 0));
  const columns = new Map();
  ids.forEach((id) => {
    let col;
    if (incoming.get(id) === 0) {
      col = 0;
    } else if (outgoing.get(id) === 0) {
      col = maxCol;
    } else {
      col = Math.min(Math.max(1, rank.get(id) || 0), maxCol - 1);
    }
    if (!columns.has(col)) columns.set(col, []);
    columns.get(col).push(id);
  });

  const stepX = NODE_WIDTH + NODE_GAP_X;
  const stepY = NODE_HEIGHT + NODE_GAP_Y;
  const placed = new Map();
  const nodes = [];
  const colKeys = [...columns.keys()].sort((a, b) => a - b); // left to right (sources first)
  colKeys.forEach((col) => {
    const keys = [...columns.get(col)].sort((a, b) => {
      // upstream neighbors (to the left, already placed)
      const neighbors = (backward.get(a) || []).map((n) => placed.get(n)).filter(Boolean);
      const neighborsB = (backward.get(b) || []).map((n) => placed.get(n)).filter(Boolean);
      const ba = neighbors.length ? neighbors.reduce((s, p) => s + p.y, 0) / neighbors.length : Number.POSITIVE_INFINITY;
      const bb = neighborsB.length ? neighborsB.reduce((s, p) => s + p.y, 0) / neighborsB.length : Number.POSITIVE_INFINITY;
      if (ba !== bb) return ba - bb;
      return String(a).localeCompare(String(b));
    });
    const x = col * stepX;
    keys.forEach((key, i) => {
      const y = Math.round((i - (keys.length - 1) / 2) * stepY);
      placed.set(key, { x, y });
      nodes.push({
        id: `node:${key}`,
        type: 'lineageNode',
        position: { x, y },
        sourcePosition: Position.Right,
        targetPosition: Position.Left,
        data: { keyName: key, label: key, center: false },
      });
    });
  });

  const nodeIds = new Set(nodes.map((n) => n.id));
  const flowEdges = (edges || [])
    .filter((e) => e && nodeIds.has(`node:${e.from}`) && nodeIds.has(`node:${e.to}`))
    .map((e) => ({
      ...buildFlowEdge(`node:${e.from}`, `node:${e.to}`),
      id: `edge:${e.from}:${e.to}`,
      sourceHandle: undefined,
      targetHandle: undefined,
      source: `node:${e.from}`,
      target: `node:${e.to}`,
      sourcePosition: Position.Right,
      targetPosition: Position.Left,
    }));

  return { nodes, edges: flowEdges };
}

export function buildLineageLayout(center, vertices, edges) {
  const forward = new Map();
  const backward = new Map();
  const add = (map, key, value) => {
    if (!map.has(key)) map.set(key, []);
    map.get(key).push(value);
  };
  (edges || []).forEach((e) => {
    if (!e || !e.from || !e.to) return;
    add(forward, e.from, e.to);
    add(backward, e.to, e.from);
  });

  const fromCenter = distances(center, forward);
  const toCenter = distances(center, backward);
  const upstream = new Set([...toCenter.keys()].filter((key) => key !== center));
  const downstream = new Set([...fromCenter.keys()].filter((key) => key !== center));

  // For each ancestor u: max distance along u -> ... -> center.
  const upstreamRanks = longestRanks(center, forward, upstream);
  // For each descendant d: max distance along center -> ... -> d.
  const downstreamRanks = longestRanks(center, backward, downstream);

  const allVertices = [...new Set([...(vertices || []), center])].filter(Boolean);
  const isolated = allVertices.filter((key) => (
    key !== center && !upstream.has(key) && !downstream.has(key)
  ));
  const isolatedSet = new Set(isolated);
  const isolatedRanks = new Map();
  const isolatedRank = (key, visiting) => {
    if (isolatedRanks.has(key)) return isolatedRanks.get(key);
    if (visiting.has(key)) return 0;
    visiting.add(key);
    let best = 0;
    for (const prev of backward.get(key) || []) {
      if (isolatedSet.has(prev)) best = Math.max(best, isolatedRank(prev, visiting));
    }
    visiting.delete(key);
    const result = best + 1;
    isolatedRanks.set(key, result);
    return result;
  };
  isolated.forEach((key) => isolatedRank(key, new Set()));

  const layers = new Map();
  const layerOf = new Map();
  const place = (key, side, depth) => {
    const layerKey = `${side}:${depth}`;
    if (!layers.has(layerKey)) layers.set(layerKey, []);
    layers.get(layerKey).push(key);
    layerOf.set(key, layerKey);
  };

  allVertices.forEach((key) => {
    if (key === center) return;
    const out = fromCenter.has(key);
    const inc = toCenter.has(key);
    if (inc && (!out || toCenter.get(key) <= fromCenter.get(key))) {
      place(key, 'left', Math.max(1, upstreamRanks.get(key) || 1));
    } else if (out) {
      place(key, 'right', Math.max(1, downstreamRanks.get(key) || 1));
    } else {
      place(key, 'right', Math.max(1, isolatedRanks.get(key) || 1));
    }
  });

  const stepX = NODE_WIDTH + NODE_GAP_X;
  const stepY = NODE_HEIGHT + NODE_GAP_Y;
  const placed = new Map([[center, { x: 0, y: 0 }]]);
  const nodes = [
    {
      id: `node:${center}`,
      type: 'lineageNode',
      position: { x: 0, y: 0 },
      data: { keyName: center, label: center, center: true },
    },
  ];

  /** Mean Y of already placed neighbours in the inner column (towards the center). */
  const barycenter = (key, side, depth) => {
    const innerLayer = `${side}:${depth - 1}`;
    const neighbours = side === 'left' ? (forward.get(key) || []) : (backward.get(key) || []);
    const ys = neighbours
      .filter((n) => (depth === 1 && n === center) || layerOf.get(n) === innerLayer)
      .map((n) => placed.get(n))
      .filter(Boolean)
      .map((p) => p.y);
    if (ys.length === 0) return Number.POSITIVE_INFINITY;
    return ys.reduce((sum, y) => sum + y, 0) / ys.length;
  };

  ['left', 'right'].forEach((side) => {
    const depths = [...layers.keys()]
      .filter((layerKey) => layerKey.startsWith(`${side}:`))
      .map((layerKey) => Number(layerKey.split(':')[1]))
      .sort((a, b) => a - b);
    depths.forEach((depth) => {
      const sorted = [...layers.get(`${side}:${depth}`)].sort((a, b) => {
        const ba = barycenter(a, side, depth);
        const bb = barycenter(b, side, depth);
        if (ba !== bb) return ba - bb;
        return String(a).localeCompare(String(b));
      });
      const x = (side === 'left' ? -1 : 1) * depth * stepX;
      sorted.forEach((key, i) => {
        const y = Math.round((i - (sorted.length - 1) / 2) * stepY);
        placed.set(key, { x, y });
        nodes.push({
          id: `node:${key}`,
          type: 'lineageNode',
          position: { x, y },
          data: { keyName: key, label: key, center: false },
        });
      });
    });
  });

  const nodeIds = new Set(nodes.map((n) => n.id));
  const flowEdges = (edges || [])
    .filter((e) => e && nodeIds.has(`node:${e.from}`) && nodeIds.has(`node:${e.to}`))
    .map((e) => ({
      ...buildFlowEdge(`node:${e.from}`, `node:${e.to}`),
      id: `edge:${e.from}:${e.to}`,
    }));

  return { nodes, edges: flowEdges };
}

/**
 * Derives the ReactFlow graph from the lineage diagram document plus the loaded
 * DataSet documents. Nodes come from `doc.spec.datasets`; edges are computed from
 * each DataSet `sources` map intersected with the datasets on the canvas.
 */
export function buildLineageGraph(doc, dsByKey) {
  const spec = doc && typeof doc.spec === 'object' && doc.spec ? doc.spec : {};
  const datasets = Array.isArray(spec.datasets)
    ? spec.datasets.map((key) => (key == null ? '' : String(key))).filter(Boolean)
    : [];
  const positions = asPositions(spec.layout);

  const nodes = datasets.map((keyName, index) => {
    const stored = positions[keyName] && typeof positions[keyName] === 'object' ? positions[keyName] : null;
    const x = stored ? asNumber(stored.x) : null;
    const y = stored ? asNumber(stored.y) : null;
    const info = dsByKey[keyName];
    const dsDoc = info ? info.doc : null;
    const subtitle = lineageTableFullName(dsDoc);
    return {
      id: keyName,
      type: 'lineageNode',
      position: {
        x: x != null ? x : index * (NODE_WIDTH + NODE_GAP_X),
        y: y != null ? y : 0,
      },
      data: { keyName, label: keyName, subtitle, missing: !info, dsDoc },
    };
  });

  const nodeIds = new Set(nodes.map((node) => node.id));
  const edges = [];
  const outgoing = {};
  const incoming = {};
  for (const keyName of datasets) {
    outgoing[keyName] = 0;
    incoming[keyName] = 0;
  }

  for (const keyName of datasets) {
    const info = dsByKey[keyName];
    const dsDoc = info ? info.doc : null;
    if (!dsDoc) continue;
    for (const sourceKey of lineageSourceKeys(dsDoc)) {
      if (sourceKey === keyName) continue;
      if (!nodeIds.has(sourceKey)) continue;
      edges.push(buildFlowEdge(sourceKey, keyName));
      outgoing[keyName] += 1;
      incoming[sourceKey] += 1;
    }
  }

  for (const node of nodes) {
    node.data.incoming = incoming[node.id] || 0;
    node.data.outgoing = outgoing[node.id] || 0;
  }

  return { nodes, edges };
}

/**
 * Returns a shallow copy of the diagram document with the given node position
 * written into `doc.spec.layout.positions[keyName]` (rounded to whole pixels).
 */
export function setNodePosition(doc, keyName, position) {
  return setNodePositions(doc, { [keyName]: position });
}

/** Writes a map of `{ keyName: {x, y} }` positions into `doc.spec.layout.positions`. */
export function setNodePositions(doc, positions) {
  const spec = doc && typeof doc.spec === 'object' && doc.spec ? doc.spec : {};
  const layout = spec.layout && typeof spec.layout === 'object' ? spec.layout : {};
  const nextPositions = { ...asPositions(layout) };
  for (const [keyName, position] of Object.entries(positions || {})) {
    if (!position) continue;
    const x = asNumber(position.x);
    const y = asNumber(position.y);
    if (x == null || y == null) continue;
    nextPositions[keyName] = { x: Math.round(x), y: Math.round(y) };
  }
  return {
    ...doc,
    spec: {
      ...spec,
      layout: { ...layout, positions: nextPositions },
    },
  };
}

/**
 * Returns a copy of the diagram document with the given data set appended to
 * `spec.datasets` (when it is not already present) and placed at the end of the
 * default horizontal flow.
 */
export function addLineageDataset(doc, keyName) {
  if (!keyName) return doc;
  const spec = doc && typeof doc.spec === 'object' && doc.spec ? doc.spec : {};
  const datasets = Array.isArray(spec.datasets)
    ? spec.datasets.map((key) => (key == null ? '' : String(key))).filter(Boolean)
    : [];
  if (datasets.indexOf(keyName) >= 0) return doc;
  const layout = spec.layout && typeof spec.layout === 'object' ? spec.layout : {};
  return {
    ...doc,
    spec: {
      ...spec,
      datasets: [...datasets, keyName],
      layout: {
        ...layout,
        positions: {
          ...asPositions(layout),
          [keyName]: { x: datasets.length * (NODE_WIDTH + NODE_GAP_X), y: 0 },
        },
      },
    },
  };
}

/**
 * Computes canvas positions for a batch of newly added data sets. `keyNames`
 * may be a plain array (all nodes go into one column) or a map of key name to
 * BFS depth level (each level gets its own column, upstream on the left and
 * downstream on the right of the anchor). Nodes in each column are spread
 * evenly around the anchor's vertical centre so they never overlap.
 */
export function distributeLineagePositions(anchor, keyNames, side) {
  const entries = Array.isArray(keyNames)
    ? keyNames.filter(Boolean).map((key) => [key, 1])
    : Object.entries(keyNames || {}).filter(([key]) => Boolean(key));
  if (entries.length === 0) return {};
  const origin = anchor && Number.isFinite(Number(anchor.x)) && Number.isFinite(Number(anchor.y))
    ? { x: Number(anchor.x), y: Number(anchor.y) }
    : { x: 0, y: 0 };
  const stepX = NODE_WIDTH + NODE_GAP_X;
  const direction = side === 'left' ? -1 : 1;
  const stepY = NODE_HEIGHT + NODE_GAP_Y;

  const columns = new Map();
  entries.forEach(([key, level]) => {
    const depth = Math.max(1, Number(level) || 1);
    if (!columns.has(depth)) columns.set(depth, []);
    columns.get(depth).push(key);
  });

  const positions = {};
  columns.forEach((keys, depth) => {
    const x = origin.x + direction * stepX * depth;
    const startY = origin.y - ((keys.length - 1) * stepY) / 2;
    keys.forEach((key, index) => {
      positions[key] = { x: Math.round(x), y: Math.round(startY + index * stepY) };
    });
  });
  return positions;
}

/**
 * Appends several data sets to `spec.datasets` in one update, registering the
 * supplied positions for the ones that were not already on the canvas. Existing
 * data sets and their positions are left untouched.
 */
export function addLineageDatasets(doc, keyNames, positions = {}) {
  const spec = doc && typeof doc.spec === 'object' && doc.spec ? doc.spec : {};
  const datasets = Array.isArray(spec.datasets)
    ? spec.datasets.map((key) => (key == null ? '' : String(key))).filter(Boolean)
    : [];
  const known = new Set(datasets);
  const added = [];
  for (const rawKey of Array.isArray(keyNames) ? keyNames : []) {
    const keyName = rawKey == null ? '' : String(rawKey);
    if (!keyName || known.has(keyName)) continue;
    known.add(keyName);
    added.push(keyName);
  }
  if (added.length === 0) return doc;
  const layout = spec.layout && typeof spec.layout === 'object' ? spec.layout : {};
  const nextPositions = { ...asPositions(layout) };
  for (const keyName of added) {
    const position = positions && positions[keyName];
    if (!position) continue;
    const x = asNumber(position.x);
    const y = asNumber(position.y);
    if (x == null || y == null) continue;
    nextPositions[keyName] = { x: Math.round(x), y: Math.round(y) };
  }
  return {
    ...doc,
    spec: {
      ...spec,
      datasets: [...datasets, ...added],
      layout: { ...layout, positions: nextPositions },
    },
  };
}

/**
 * Returns a copy of the diagram document with the given data set removed from
 * `spec.datasets` together with its stored canvas position.
 */
export function removeLineageDataset(doc, keyName) {
  if (!keyName) return doc;
  const spec = doc && typeof doc.spec === 'object' && doc.spec ? doc.spec : {};
  const datasets = Array.isArray(spec.datasets) ? spec.datasets : [];
  if (!datasets.includes(keyName)) return doc;
  const layout = spec.layout && typeof spec.layout === 'object' ? spec.layout : {};
  const currentPositions = asPositions(layout);
  const nextPositions = {};
  for (const key of Object.keys(currentPositions)) {
    if (key !== keyName) nextPositions[key] = currentPositions[key];
  }
  return {
    ...doc,
    spec: {
      ...spec,
      datasets: datasets.filter((key) => key !== keyName),
      layout: { ...layout, positions: nextPositions },
    },
  };
}

/** Smooth Bézier connector with a gentle curvature between dataset nodes. */
function LineageEdge({ sourceX, sourceY, targetX, targetY, sourcePosition, targetPosition, markerEnd, style, className }) {
  const [path] = getBezierPath({
    sourceX,
    sourceY,
    sourcePosition,
    targetX,
    targetY,
    targetPosition,
    curvature: EDGE_CURVATURE,
  });
  return <BaseEdge path={path} markerEnd={markerEnd} style={style} className={className} />;
}

function CopyValueButton({ value, label, className = 'lineage-panel-copy' }) {
  const [copied, setCopied] = useState(false);

  useEffect(() => {
    if (!copied) return undefined;
    const timer = setTimeout(() => setCopied(false), 1500);
    return () => clearTimeout(timer);
  }, [copied]);

  const copy = useCallback(async () => {
    if (!value) return;
    try {
      if (navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
        await navigator.clipboard.writeText(value);
        setCopied(true);
      }
    } catch (e) {
      // Clipboard access may be blocked by the browser.
    }
  }, [value]);

  return (
    <button
      type="button"
      className={className}
      title={`Copy ${label}`}
      aria-label={`Copy ${label}`}
      onClick={copy}
      disabled={!value}
    >{copied ? 'Copied' : 'Copy'}</button>
  );
}

const nodeTypes = { lineageNode: LineageNode };
const edgeTypes = { [EDGE_TYPE]: LineageEdge };

function LineageNode({
  data,
  selected,
  sourcePosition: flowSourcePosition,
  targetPosition: flowTargetPosition,
}) {
  const keyName = data.keyName || data.label || '';
  const tableName = data.fullTableName || data.subtitle || '';
  const displayTitle = tableName || keyName;
  const sourcePosition = flowSourcePosition || data.sourcePosition || Position.Right;
  const targetPosition = flowTargetPosition || data.targetPosition || Position.Left;
  const targetSide = targetPosition === Position.Left ? 'lineage-handle--left' : 'lineage-handle--right';
  const sourceSide = sourcePosition === Position.Right ? 'lineage-handle--right' : 'lineage-handle--left';

  return (
    <div
      className={[
        'lineage-node',
        selected ? 'lineage-node--selected' : '',
        data.missing ? 'lineage-node--missing' : '',
        data.center ? 'lineage-node--center' : '',
        data.root ? 'lineage-node--root' : '',
        data.leaf ? 'lineage-node--leaf' : '',
        data.highlighted ? 'lineage-node--highlighted' : '',
        data.dimmed ? 'lineage-node--dimmed' : '',
      ].filter(Boolean).join(' ')}
      title={displayTitle}
    >
      <Handle
        type="target"
        position={targetPosition}
        className={`lineage-handle lineage-handle--target ${targetSide}`}
      />
      <div className="lineage-node-head">
        <div className="lineage-node-title">{displayTitle}</div>
        {tableName && keyName ? <div className="lineage-node-kind">{keyName}</div> : null}
      </div>
      {data.missing ? <div className="lineage-node-warn">dataset file not found</div> : null}
      {data.incoming != null ? (
        <div className="lineage-node-foot">
          <span className="muted">{data.incoming} in</span>
          <span className="muted">{data.outgoing} out</span>
        </div>
      ) : null}
      <Handle
        type="source"
        position={sourcePosition}
        className={`lineage-handle lineage-handle--source ${sourceSide}`}
      />
    </div>
  );
}

const EMPTY_MAP = {};

/**
 * Shared Data Lineage canvas used by both Catalog (`mode="view"`) and Modelling
 * (`mode="edit"`). It renders the ReactFlow graph, the common depth-aware
 * `Add sources` / `Add receivers`, layered auto-layout and fullscreen controls,
 * plus the modelling-only Add / Edit / Remove tools.
 */
export default function DataLineageCanvas({
  mode = 'view',
  nodes = [],
  edges = [],
  centerKeyName,
  metadataByKey = EMPTY_MAP,
  metadataLoadingByKey = EMPTY_MAP,
  depth,
  onDepthChange,
  onAddSources,
  onAddReceivers,
  onAutoLayout,
  onNodeDragStop,
  onSelectionChange,
  readOnly = false,
  busy = false,
  canAdd = true,
  onAdd,
  onEdit,
  onRemove,
  loading = false,
  emptyHint = null,
  hostRef: externalHostRef,
}) {
  const localHostRef = useRef(null);
  const hostRef = externalHostRef || localHostRef;
  const rfInstanceRef = useRef(null);
  const [internalDepth, setInternalDepth] = useState('1');
  const [expanded, setExpanded] = useState(false);
  const [selectedKeyName, setSelectedKeyName] = useState(null);
  const [flowNodes, setFlowNodes] = useState([]);
  const [flowEdges, setFlowEdges] = useState([]);
  const [layoutMode, setLayoutMode] = useState('default');

  const activeDepth = depth === undefined ? internalDepth : depth;
  const setActiveDepth = onDepthChange || setInternalDepth;
  const isEdit = mode === 'edit';

  const nodesSig = JSON.stringify(nodes);
  const edgesSig = JSON.stringify(edges);

  useEffect(() => {
    setFlowNodes(nodes);
  }, [nodesSig]); // eslint-disable-line react-hooks/exhaustive-deps

  useEffect(() => {
    setFlowEdges(edges);
  }, [edgesSig]); // eslint-disable-line react-hooks/exhaustive-deps

  const scheduleFitView = useCallback(() => {
    const raf = typeof requestAnimationFrame === 'function'
      ? requestAnimationFrame
      : (cb) => setTimeout(cb, 0);
    // Two frames let ReactFlow measure node dimensions before computing the bounds.
    raf(() => raf(() => {
      if (rfInstanceRef.current) rfInstanceRef.current.fitView(FIT_VIEW_OPTIONS);
    }));
  }, []);

  const { sourcePosition, targetPosition } = layoutDirection(layoutMode);

  useEffect(() => {
    scheduleFitView();
  }, [centerKeyName, nodesSig, expanded, scheduleFitView]);

  const selectedNodeId = useMemo(() => {
    if (!selectedKeyName) return null;
    const match = flowNodes.find((node) => keyOfNode(node) === selectedKeyName);
    return match ? String(match.id) : null;
  }, [flowNodes, selectedKeyName]);

  const highlight = useMemo(() => {
    if (!selectedNodeId) {
      return { nodeIds: null, edgeIds: null, upstreamCount: 0, downstreamCount: 0 };
    }
    const nodeIds = new Set([selectedNodeId]);
    const edgeIds = new Set();
    const upstreamIds = new Set();
    const downstreamIds = new Set();

    const walkUp = (start) => {
      const visited = new Set([start]);
      const queue = [start];
      let qi = 0;
      while (qi < queue.length) {
        const current = queue[qi++];
        for (const edge of flowEdges) {
          if (String(edge.target) !== current) continue;
          const source = String(edge.source);
          edgeIds.add(String(edge.id));
          if (visited.has(source)) continue;
          visited.add(source);
          nodeIds.add(source);
          upstreamIds.add(source);
          queue.push(source);
        }
      }
    };

    const walkDown = (start) => {
      const visited = new Set([start]);
      const queue = [start];
      let qi = 0;
      while (qi < queue.length) {
        const current = queue[qi++];
        for (const edge of flowEdges) {
          if (String(edge.source) !== current) continue;
          const target = String(edge.target);
          edgeIds.add(String(edge.id));
          if (visited.has(target)) continue;
          visited.add(target);
          nodeIds.add(target);
          downstreamIds.add(target);
          queue.push(target);
        }
      }
    };

    walkUp(selectedNodeId);
    walkDown(selectedNodeId);
    return { nodeIds, edgeIds, upstreamCount: upstreamIds.size, downstreamCount: downstreamIds.size };
  }, [selectedNodeId, flowEdges]);

  const degreeById = useMemo(() => {
    const degree = new Map();
    flowNodes.forEach((node) => degree.set(String(node.id), { in: 0, out: 0 }));
    flowEdges.forEach((edge) => {
      const source = String(edge.source);
      const target = String(edge.target);
      if (!degree.has(source) || !degree.has(target)) return;
      degree.get(source).out += 1;
      degree.get(target).in += 1;
    });
    return degree;
  }, [flowNodes, flowEdges]);

  const renderedNodes = useMemo(() => flowNodes.map((node) => {
    const key = keyOfNode(node);
    const id = String(node.id);
    const degree = degreeById.get(id) || { in: 0, out: 0 };
    const isHighlighted = highlight.nodeIds ? highlight.nodeIds.has(id) : false;
    const isDimmed = highlight.nodeIds ? !highlight.nodeIds.has(id) : false;
    const isRoot = degree.in === 0 && degree.out > 0;
    const isLeaf = degree.out === 0 && degree.in > 0;
    return {
      ...node,
      sourcePosition,
      targetPosition,
      data: {
        ...node.data,
        center: centerKeyName ? key === centerKeyName : Boolean(node.data && node.data.center),
        root: isRoot,
        leaf: isLeaf,
        fullTableName: lineageTableFullName(metadataByKey[key]) || '',
        metadataLoading: Boolean(!metadataByKey[key] && metadataLoadingByKey[key]),
        highlighted: isHighlighted,
        dimmed: isDimmed,
      },
    };
  }), [flowNodes, centerKeyName, metadataByKey, metadataLoadingByKey, highlight, degreeById, sourcePosition, targetPosition]);

  const renderedEdges = useMemo(() => flowEdges.map((edge) => {
    const base = { ...edge, sourcePosition, targetPosition };
    if (!highlight.edgeIds) {
      return {
        ...base,
        className: undefined,
        markerEnd: {
          type: MarkerType.ArrowClosed,
          color: DEFAULT_COLOR,
          width: 18,
          height: 18,
        },
        style: {
          ...(edge.style || {}),
          stroke: DEFAULT_COLOR,
          strokeWidth: 1.5,
          strokeLinecap: 'round',
          strokeLinejoin: 'round',
          opacity: 1,
        },
      };
    }
    const id = String(edge.id);
    const isHighlighted = highlight.edgeIds.has(id);
    return {
      ...base,
      className: isHighlighted ? 'lineage-edge lineage-edge--highlighted' : 'lineage-edge lineage-edge--dimmed',
      markerEnd: {
        type: MarkerType.ArrowClosed,
        color: isHighlighted ? 'var(--accent)' : DEFAULT_COLOR,
        width: 18,
        height: 18,
      },
      style: {
        ...(edge.style || {}),
        stroke: isHighlighted ? 'var(--accent)' : DEFAULT_COLOR,
        strokeWidth: isHighlighted ? 2.2 : 1.5,
        strokeLinecap: 'round',
        strokeLinejoin: 'round',
        opacity: isHighlighted ? 1 : 0.15,
      },
    };
  }), [flowEdges, highlight, sourcePosition, targetPosition]);

  const onNodesChange = useCallback((changes) => {
    setFlowNodes((current) => applyNodeChanges(changes, current));
  }, []);

  const onSelectionChangeInternal = useCallback((selection) => {
    const selected = selection && selection.nodes ? selection.nodes : [];
    const key = selected.length > 0 ? keyOfNode(selected[0]) : null;
    setSelectedKeyName(key);
    if (onSelectionChange) onSelectionChange(key);
  }, [onSelectionChange]);

  const onPaneClick = useCallback(() => {
    setSelectedKeyName(null);
    if (onSelectionChange) onSelectionChange(null);
  }, [onSelectionChange]);

  const hasSelection = Boolean(selectedKeyName && flowNodes.some((n) => keyOfNode(n) === selectedKeyName));
  const relatedDisabled = !hasSelection || busy || (isEdit && readOnly);
  const selectedDepth = depthValue(activeDepth);

  const addRelated = useCallback((side) => {
    if (relatedDisabled) return;
    const callback = side === 'sources' ? onAddSources : onAddReceivers;
    if (callback) callback(selectedKeyName, selectedDepth);
  }, [relatedDisabled, onAddSources, onAddReceivers, selectedKeyName, selectedDepth]);

  const applyLayout = useCallback((mode) => {
    const keys = flowNodes.map(keyOfNode).filter(Boolean);
    if (keys.length === 0) return;
    const pairs = flowEdges
      .map((edge) => ({ from: keyOfNode({ id: edge.source }), to: keyOfNode({ id: edge.target }) }))
      .filter((pair) => pair.from && pair.to);
    const center = [centerKeyName, selectedKeyName, keys[0]].find((key) => key && keys.includes(key));
    const layout = mode === 'reverse'
      ? buildLineageLayoutReverse(keys, pairs)
      : mode === 'aligned'
        ? buildLineageLayoutAligned(keys, pairs)
        : buildLineageLayout(center, keys, pairs);
    const positions = {};
    layout.nodes.forEach((node) => {
      positions[keyOfNode(node)] = node.position;
    });
    if (onAutoLayout) {
      onAutoLayout(positions);
    } else {
      setFlowNodes((current) => current.map((node) => (
        positions[keyOfNode(node)] ? { ...node, position: positions[keyOfNode(node)] } : node
      )));
    }
    scheduleFitView();
  }, [flowNodes, flowEdges, centerKeyName, selectedKeyName, onAutoLayout, scheduleFitView]);

  const onLayoutModeChange = useCallback((event) => {
    const value = event.target.value;
    const mode = value === 'reverse' || value === 'aligned' ? value : 'default';
    setLayoutMode(mode);
    applyLayout(mode);
  }, [applyLayout]);

  const selectedNode = selectedNodeId
    ? flowNodes.find((node) => String(node.id) === selectedNodeId)
    : null;
  const selectedKey = selectedNode ? keyOfNode(selectedNode) : '';
  const selectedTableName = selectedNode ? (
    lineageTableFullName(metadataByKey[selectedKey])
    || (selectedNode.data && selectedNode.data.subtitle)
    || ''
  ) : '';
  const selectedMetadataLoading = Boolean(
    selectedNode
    && !selectedTableName
    && !metadataByKey[selectedKey]
    && metadataLoadingByKey[selectedKey],
  );
  const chainTotal = highlight.upstreamCount + highlight.downstreamCount + 1;

  return (
    <div className="lineage-canvas">
      <div className={`lineage-host${expanded ? ' diagram-fullscreen' : ''}`} ref={hostRef}>
        <ReactFlow
          className="lineage-flow"
          nodes={renderedNodes}
          edges={renderedEdges}
          nodeTypes={nodeTypes}
          edgeTypes={edgeTypes}
          onInit={(instance) => {
            rfInstanceRef.current = instance;
            scheduleFitView();
          }}
          fitView
          fitViewOptions={FIT_VIEW_OPTIONS}
          onNodesChange={onNodesChange}
          onNodeDragStop={onNodeDragStop}
          onSelectionChange={onSelectionChangeInternal}
          onPaneClick={onPaneClick}
          nodesDraggable={!isEdit || !readOnly}
          nodesConnectable={false}
          elementsSelectable
          deleteKeyCode={null}
          minZoom={0.1}
          proOptions={{ hideAttribution: true }}
        >
          <Background variant={BackgroundVariant.Dots} gap={18} size={1.2} />
          <Controls position="bottom-right" />
        </ReactFlow>
        <div className="lineage-overlay">
          <div className="lineage-toolbar">
            {isEdit && !readOnly && (
              <>
                <button type="button" onClick={() => onAdd && onAdd()} disabled={!canAdd}>Add</button>
                <button type="button" onClick={() => onEdit && onEdit(selectedKeyName)} disabled={!hasSelection}>Edit</button>
                <button
                  type="button"
                  className="danger"
                  onClick={() => onRemove && onRemove(selectedKeyName)}
                  disabled={!hasSelection}
                >Remove</button>
              </>
            )}
            <button
              type="button"
              onClick={() => addRelated('sources')}
              disabled={relatedDisabled}
            >Add sources</button>
            <button
              type="button"
              onClick={() => addRelated('receivers')}
              disabled={relatedDisabled}
            >Add receivers</button>
            <label className="lineage-depth">
              Depth
              <select
                aria-label="Depth"
                value={String(activeDepth)}
                onChange={(e) => setActiveDepth(e.target.value)}
              >
                {DEPTH_OPTIONS.map((option) => (
                  <option key={option.value} value={option.value}>{option.label}</option>
                ))}
              </select>
            </label>
            <label className="lineage-layout">
              Auto layout
              <select
                aria-label="Auto layout"
                value={layoutMode}
                onChange={onLayoutModeChange}
                disabled={flowNodes.length === 0}
              >
                <option value="default">Default</option>
                <option value="aligned">Aligned (Left-to-Right)</option>
                <option value="reverse">Reverse (Right-to-Left)</option>
              </select>
            </label>
          </div>
          <div className="lineage-selection-panel">
            {selectedNode ? (
              <>
                <div className="lineage-selection-row">
                  <span className="lineage-selection-table">
                    {selectedTableName || (selectedMetadataLoading ? 'Loading...' : selectedKey)}
                  </span>
                  <CopyValueButton
                    value={selectedTableName}
                    label="full table name"
                    className="lineage-panel-copy nodrag nopan"
                  />
                </div>
                <div className="lineage-selection-row">
                  <span className="lineage-selection-key">{selectedKey}</span>
                  <CopyValueButton
                    value={selectedKey}
                    label="data set key name"
                    className="lineage-panel-copy nodrag nopan"
                  />
                </div>
                <div className="lineage-selection-metrics">
                  <span>In: {highlight.upstreamCount}</span>
                  <span className="sep">·</span>
                  <span>Out: {highlight.downstreamCount}</span>
                  <span className="sep">·</span>
                  <span>Chain: {chainTotal}</span>
                </div>
              </>
            ) : (
              <div className="lineage-selection-metrics">
                Datasets: {flowNodes.length}
              </div>
            )}
          </div>
        </div>
        <button
          type="button"
          className={`diagram-expand${expanded ? ' diagram-expand--on' : ''}`}
          title={expanded ? 'Restore diagram size' : 'Expand diagram to full screen'}
          onClick={() => setExpanded((v) => !v)}
        >{expanded ? '>-<' : '<-->'}</button>
        {loading ? (
          <div className="lineage-loading">Loading data sets…</div>
        ) : emptyHint ? (
          <div className="lineage-empty-hint">{emptyHint}</div>
        ) : null}
      </div>
    </div>
  );
}
