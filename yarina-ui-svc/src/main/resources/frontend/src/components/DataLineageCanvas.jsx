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

export function isGroupNode(node) {
  return Boolean(node && (node.type === 'dataSourceGroup' || (node.id && String(node.id).startsWith('ds-group:'))));
}

function groupNodeId(name) {
  return `ds-group:${name}`;
}

/**
 * Extracts the data source name from a Catalog DataSet DTO or a DataSet YAML
 * document (top-level fields or `spec`): string `dataSource` or an object
 * `dataSource.keyName` / `dataSource.name`, with `dataSourceKeyName` support.
 */
export function lineageDataSourceName(source) {
  if (!source || typeof source !== 'object') return '';
  const spec = source.spec && typeof source.spec === 'object' ? source.spec : {};
  const fields = { ...source, ...spec };
  const extract = (value) => {
    if (value && typeof value === 'object') return String(value.keyName || value.name || '').trim();
    return value == null ? '' : String(value).trim();
  };
  return extract(fields.dataSource) || extract(fields.dataSourceKeyName);
}

export const GROUP_PAD_X = 24;
export const GROUP_PAD_TOP = 44;
export const GROUP_PAD_BOTTOM = 20;
const GROUP_GAP_X = 80;
const GROUP_GAP_Y = 60;
const GROUP_MIN_WIDTH = NODE_WIDTH + GROUP_PAD_X * 2;
const GROUP_MIN_HEIGHT = NODE_HEIGHT + GROUP_PAD_TOP + GROUP_PAD_BOTTOM;

function groupBoxSize(groupNode) {
  const style = (groupNode && groupNode.style) || {};
  const width = Number(style.width ?? groupNode?.width ?? groupNode?.measured?.width) || GROUP_MIN_WIDTH;
  const height = Number(style.height ?? groupNode?.height ?? groupNode?.measured?.height) || GROUP_MIN_HEIGHT;
  return { width, height };
}

/** Clamps a child's relative position so it stays inside its frame below the title. */
export function clampChildToGroup(position, groupNode) {
  const { width, height } = groupBoxSize(groupNode);
  const maxX = Math.max(GROUP_PAD_X, width - NODE_WIDTH - GROUP_PAD_X);
  const maxY = Math.max(GROUP_PAD_TOP, height - NODE_HEIGHT - GROUP_PAD_BOTTOM);
  const x = Number(position && position.x);
  const y = Number(position && position.y);
  return {
    x: Math.min(Math.max(Number.isFinite(x) ? x : GROUP_PAD_X, GROUP_PAD_X), maxX),
    y: Math.min(Math.max(Number.isFinite(y) ? y : GROUP_PAD_TOP, GROUP_PAD_TOP), maxY),
  };
}

/** Carries ReactFlow's controlled `selected` flag across node-list replacements. */
function carrySelection(nextNodes, currentNodes) {
  const selectedIds = new Set(
    (currentNodes || []).filter((n) => n && n.selected).map((n) => String(n.id)),
  );
  if (selectedIds.size === 0) return nextNodes;
  return nextNodes.map((node) => (
    selectedIds.has(String(node.id)) ? { ...node, selected: true } : node
  ));
}

/**
 * Keeps nested nodes within the content area of their parent frame (never over
 * the group title, never outside the frame) and expands the parent frame box
 * when its children need more room. Group nodes are never reparented.
 */
export function applyGroupConstraints(nodes) {
  const list = (nodes || []).map((n) => ({ ...n, position: { ...n.position } }));
  const byId = new Map(list.map((n) => [String(n.id), n]));

  // First keep children out of the header / left edge while letting them push
  // the right and bottom frame bounds outward.
  for (const child of list) {
    if (!child.parentId || isGroupNode(child) || !byId.has(String(child.parentId))) continue;
    const x = Number(child.position.x);
    const y = Number(child.position.y);
    child.position = {
      x: Math.max(Number.isFinite(x) ? x : GROUP_PAD_X, GROUP_PAD_X),
      y: Math.max(Number.isFinite(y) ? y : GROUP_PAD_TOP, GROUP_PAD_TOP),
    };
  }

  const groups = list.filter((n) => isGroupNode(n));
  for (const group of groups) {
    const children = list.filter((c) => c.parentId && String(c.parentId) === String(group.id));
    if (children.length === 0) continue;
    let requiredW = groupBoxSize(group).width;
    let requiredH = groupBoxSize(group).height;
    for (const child of children) {
      requiredW = Math.max(requiredW, child.position.x + NODE_WIDTH + GROUP_PAD_X);
      requiredH = Math.max(requiredH, child.position.y + NODE_HEIGHT + GROUP_PAD_BOTTOM);
    }
    const prevStyle = group.style || {};
    group.style = { ...prevStyle, width: Math.ceil(requiredW), height: Math.ceil(requiredH), zIndex: -1 };
  }

  // Then apply the full bounds clamp against the (possibly expanded) frame box.
  for (const child of list) {
    if (!child.parentId || isGroupNode(child)) continue;
    const group = byId.get(String(child.parentId));
    if (!group) continue;
    child.position = clampChildToGroup(child.position, group);
  }

  return list;
}

/**
 * Converts a mixed list of group frame nodes (absolute `position`) and dataset
 * nodes (relative `position` when `parentId` is set, absolute otherwise) into a
 * map of `{ [keyName]: { x, y } }` with **absolute** dataset coordinates.
 */
export function collectAbsoluteDatasetPositions(nodes) {
  const byId = new Map((nodes || []).map((n) => [String(n.id), n]));
  const result = {};
  for (const node of nodes || []) {
    if (isGroupNode(node)) continue;
    let x = Number(node.position && node.position.x) || 0;
    let y = Number(node.position && node.position.y) || 0;
    if (node.parentId) {
      const parent = byId.get(String(node.parentId));
      if (parent) {
        x += Number(parent.position && parent.position.x) || 0;
        y += Number(parent.position && parent.position.y) || 0;
      }
    }
    result[keyOfNode(node)] = { x: Math.round(x), y: Math.round(y) };
  }
  return result;
}

function stripGroupFields(node) {
  const { parentId, extent, zIndex, ...rest } = node;
  return rest;
}

function datasetPairsFor(flowEdgesList, nodesList) {
  const keyById = new Map();
  (nodesList || []).forEach((n) => {
    if (!isGroupNode(n)) keyById.set(String(n.id), keyOfNode(n));
  });
  return (flowEdgesList || [])
    .map((edge) => ({
      from: keyById.get(String(edge.source)) || nodeKey(edge.source),
      to: keyById.get(String(edge.target)) || nodeKey(edge.target),
    }))
    .filter((pair) => pair.from && pair.to);
}

function roundedPositionsEqual(a, b) {
  const ka = Object.keys(a || {});
  const kb = Object.keys(b || {});
  if (ka.length !== kb.length) return false;
  for (const k of ka) {
    if (!Object.prototype.hasOwnProperty.call(b, k)) return false;
    if (Math.round(Number(a[k] && a[k].x) || 0) !== Math.round(Number(b[k] && b[k].x) || 0)) return false;
    if (Math.round(Number(a[k] && a[k].y) || 0) !== Math.round(Number(b[k] && b[k].y) || 0)) return false;
  }
  return true;
}

function groupMembershipSignature(nodesList) {
  const groups = (nodesList || [])
    .filter(isGroupNode)
    .map((g) => [String(g.id), (g.data && g.data.label) || '']);
  const assignments = {};
  (nodesList || []).forEach((n) => {
    if (isGroupNode(n)) return;
    assignments[keyOfNode(n)] = n.parentId ? String(n.parentId) : '';
  });
  return JSON.stringify({ groups, assignments });
}

function mergeDatasetData(currentNodes, incomingNodes) {
  const byId = new Map((incomingNodes || []).map((n) => [String(n.id), n]));
  let changed = false;
  const next = (currentNodes || []).map((node) => {
    if (isGroupNode(node)) return node;
    const inc = byId.get(String(node.id));
    if (!inc || !inc.data) return node;
    const prevData = node.data || {};
    const mergedData = { ...prevData, ...inc.data, keyName: keyOfNode(node) };
    const keys = new Set([...Object.keys(prevData), ...Object.keys(mergedData)]);
    for (const k of keys) {
      if (!Object.is(prevData[k], mergedData[k])) {
        changed = true;
        return { ...node, data: mergedData };
      }
    }
    return node;
  });
  return changed ? next : currentNodes;
}

/** Removes group frames and converts relative child positions to absolute ones. */
export function flattenLineageNodes(nodes) {
  const byId = new Map((nodes || []).map((n) => [String(n.id), n]));
  return (nodes || [])
    .filter((n) => !isGroupNode(n))
    .map((node) => {
      const clean = stripGroupFields(node);
      if (!node.parentId) return clean;
      const parent = byId.get(String(node.parentId));
      const px = parent ? Number(parent.position && parent.position.x) || 0 : 0;
      const py = parent ? Number(parent.position && parent.position.y) || 0 : 0;
      return {
        ...clean,
        position: {
          x: Math.round(px + (Number(node.position && node.position.x) || 0)),
          y: Math.round(py + (Number(node.position && node.position.y) || 0)),
        },
      };
    });
}

/**
 * Groups dataset nodes by `dataSource` from `metadataByKey` into movable frame
 * nodes (`type: 'dataSourceGroup'`). Group frames are listed strictly before
 * dataset nodes. Datasets without a `dataSource` stay outside any frame (no
 * `parentId`), placed below the group frames so they never overlap them.
 *
 * `options.sourceNodes` (optional) supplies original node `id`/`data`/`type`
 * values so both Catalog (`node:<key>`) and Modelling (`<key>`) edge endpoints
 * keep matching.
 */
export function buildLineageLayoutSourced(keys, edges, metadataByKey = {}, options = {}) {
  const sourceNodes = Array.isArray(options.sourceNodes) ? options.sourceNodes : null;
  const metaByNodeId = new Map();
  const idByKey = new Map();
  const dataByKey = new Map();
  if (sourceNodes) {
    sourceNodes.forEach((node) => {
      if (isGroupNode(node)) return;
      const key = keyOfNode(node);
      idByKey.set(key, node.id);
      dataByKey.set(key, node.data || {});
      metaByNodeId.set(key, node);
    });
  }

  const rawKeys = (keys || []).map((item) => (
    item && typeof item === 'object' ? keyOfNode(item) : String(item)
  ));
  const ids = [...new Set(rawKeys.filter(Boolean))];
  const idSet = new Set(ids);
  const pairs = (edges || []).filter((e) => e && e.from && e.to && idSet.has(e.from) && idSet.has(e.to));

  const groups = new Map();
  const ungrouped = [];
  ids.forEach((key) => {
    const meta = metadataByKey ? metadataByKey[key] : undefined;
    const ds = lineageDataSourceName(meta);
    if (!ds) {
      ungrouped.push(key);
      return;
    }
    if (!groups.has(ds)) groups.set(ds, []);
    groups.get(ds).push(key);
  });

  const groupEntries = [...groups.entries()].sort((a, b) => String(a[0]).localeCompare(String(b[0])));
  const groupNodes = [];
  const childNodes = [];
  const positionsByKey = {};

  const buildChild = (key, position, parentGroupId, relPos) => {
    const id = idByKey.get(key) || `node:${key}`;
    const baseData = dataByKey.get(key) || {};
    const sourceNode = metaByNodeId.get(key) || {};
    const node = {
      ...sourceNode,
      id,
      type: 'lineageNode',
      position: { x: Math.round(position.x), y: Math.round(position.y) },
      sourcePosition: Position.Right,
      targetPosition: Position.Left,
      data: { ...baseData, keyName: key, label: baseData.label || key },
    };
    delete node.draggable;
    if (typeof sourceNode.draggable === 'boolean') node.draggable = sourceNode.draggable;
    if (parentGroupId) {
      node.parentId = parentGroupId;
      node.extent = 'parent';
      node.position = { x: Math.round(relPos.x), y: Math.round(relPos.y) };
      node.zIndex = 1;
    } else {
      delete node.parentId;
      delete node.extent;
      node.zIndex = 1;
    }
    return node;
  };

  let cursorX = 0;
  let maxGroupBottom = 0;

  groupEntries.forEach(([dsName, groupKeys]) => {
    const local = buildLineageLayoutAligned(groupKeys, pairs);
    let minX = Infinity;
    let minY = Infinity;
    let maxX = -Infinity;
    let maxY = -Infinity;
    local.nodes.forEach((n) => {
      minX = Math.min(minX, n.position.x);
      minY = Math.min(minY, n.position.y);
      maxX = Math.max(maxX, n.position.x);
      maxY = Math.max(maxY, n.position.y);
    });
    if (!Number.isFinite(minX)) { minX = 0; minY = 0; maxX = 0; maxY = 0; }
    const contentWidth = Math.max(GROUP_MIN_WIDTH - GROUP_PAD_X * 2, (maxX - minX) + NODE_WIDTH);
    const contentHeight = Math.max(GROUP_MIN_HEIGHT - GROUP_PAD_TOP - GROUP_PAD_BOTTOM, (maxY - minY) + NODE_HEIGHT);
    const width = contentWidth + GROUP_PAD_X * 2;
    const height = contentHeight + GROUP_PAD_TOP + GROUP_PAD_BOTTOM;
    const groupX = cursorX;
    const groupY = 0;
    const id = groupNodeId(dsName);
    groupNodes.push({
      id,
      type: 'dataSourceGroup',
      position: { x: groupX, y: groupY },
      data: { label: dsName },
      style: { width, height, zIndex: -1 },
      draggable: true,
      selectable: false,
      zIndex: -1,
    });

    local.nodes.forEach((n) => {
      const key = keyOfNode(n);
      const relX = Math.round((n.position.x - minX) + GROUP_PAD_X);
      const relY = Math.round((n.position.y - minY) + GROUP_PAD_TOP);
      positionsByKey[key] = { x: groupX + relX, y: groupY + relY };
      childNodes.push(buildChild(key, { x: groupX + relX, y: groupY + relY }, id, { x: relX, y: relY }));
    });

    cursorX += width + GROUP_GAP_X;
    maxGroupBottom = Math.max(maxGroupBottom, height);
  });

  // Datasets without a dataSource are placed outside frames, below all groups.
  if (ungrouped.length > 0) {
    const local = buildLineageLayoutAligned(ungrouped, pairs);
    let minX = Infinity;
    let minY = Infinity;
    local.nodes.forEach((n) => { minX = Math.min(minX, n.position.x); minY = Math.min(minY, n.position.y); });
    if (!Number.isFinite(minX)) { minX = 0; minY = 0; }
    const baseY = groupNodes.length > 0 ? maxGroupBottom + GROUP_GAP_Y : 0;
    local.nodes.forEach((n) => {
      const key = keyOfNode(n);
      const abs = {
        x: Math.round((n.position.x - minX)),
        y: Math.round((n.position.y - minY) + baseY),
      };
      positionsByKey[key] = abs;
      childNodes.push(buildChild(key, abs, null, abs));
    });
  }

  return { groupNodes, childNodes, positionsByKey };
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
  if (dataSource && typeof dataSource === 'object') dataSource = dataSource.keyName || dataSource.name;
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

function DataSourceGroupNode({ data }) {
  const label = (data && data.label) || '';
  return (
    <div className="lineage-datasource-group">
      <div className="lineage-datasource-group-title" title={label}>
        {label}
      </div>
    </div>
  );
}

const nodeTypes = { lineageNode: LineageNode, dataSourceGroup: DataSourceGroupNode };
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

const SVG_EXPORT_PADDING = 48;
const SVG_FONT_FAMILY = "system-ui, -apple-system, 'Segoe UI', Roboto, sans-serif";

const SVG_PALETTES = {
  light: {
    panel: '#ffffff',
    text: '#1f2933',
    muted: '#6b7280',
    border: '#d9dee3',
    accent: '#2563eb',
    accentDark: '#1d4ed8',
    danger: '#dc2626',
    up: '#16a34a',
    rootHead: '#b45309',
    rootText: '#ffffff',
    rootBorder: '#92400e',
    leafHead: '#fef08a',
    leafText: '#1f2937',
    leafBorder: '#eab308',
    centerText: '#ffffff',
    groupStroke: '#9ca3af',
    groupText: '#1f2933',
  },
  dark: {
    panel: '#111111',
    text: '#e5e7eb',
    muted: '#9ca3af',
    border: '#2a2a2a',
    accent: '#60a5fa',
    accentDark: '#7ba1f0',
    danger: '#f87171',
    up: '#22c55e',
    rootHead: '#b45309',
    rootText: '#ffffff',
    rootBorder: '#92400e',
    leafHead: '#fef08a',
    leafText: '#1f2937',
    leafBorder: '#eab308',
    centerText: '#052e16',
    groupStroke: '#6b7280',
    groupText: '#e5e7eb',
  },
};

export function currentLineageTheme() {
  if (typeof document !== 'undefined' && document.documentElement) {
    return document.documentElement.getAttribute('data-theme') === 'dark' ? 'dark' : 'light';
  }
  return 'light';
}

function escapeXml(value) {
  return String(value == null ? '' : value)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&apos;');
}

function truncateLabel(text, maxChars) {
  const str = String(text == null ? '' : text);
  if (str.length <= maxChars) return str;
  return `${str.slice(0, Math.max(1, maxChars - 1))}…`;
}

function resolveSvgColor(value, palette) {
  if (typeof value !== 'string' || !value) return value;
  return value
    .replace(/var\(--accent\)/g, palette.accent)
    .replace(/var\(--up\)/g, palette.up)
    .replace(/var\(--danger\)/g, palette.danger)
    .replace(/var\(--border\)/g, palette.border)
    .replace(/var\(--panel\)/g, palette.panel)
    .replace(/var\(--text\)/g, palette.text)
    .replace(/var\(--muted\)/g, palette.muted);
}

function topRoundedRectPath(x, y, w, h, r) {
  const rad = Math.max(0, Math.min(r, w / 2, h));
  return `M ${x} ${y + h} L ${x} ${y + rad} Q ${x} ${y} ${x + rad} ${y} L ${x + w - rad} ${y} Q ${x + w} ${y} ${x + w} ${y + rad} L ${x + w} ${y + h} Z`;
}

function handleAnchor(rect, position, fallback) {
  switch (position) {
    case Position.Left: return { x: rect.x, y: rect.y + rect.height / 2 };
    case Position.Right: return { x: rect.x + rect.width, y: rect.y + rect.height / 2 };
    case Position.Top: return { x: rect.x + rect.width / 2, y: rect.y };
    case Position.Bottom: return { x: rect.x + rect.width / 2, y: rect.y + rect.height };
    default: return fallback;
  }
}

function estimateCardHeight(data, tableName, keyName) {
  const headH = 28 + (tableName && keyName ? 14 : 0);
  const warnH = data && data.missing ? 22 : 0;
  const footH = data && data.incoming != null ? 26 : 0;
  return Math.max(54, headH + warnH + footH);
}

export function lineageSvgFilename(baseKey) {
  const raw = String(baseKey == null ? '' : baseKey).trim() || 'diagram';
  const safe = raw.replace(/[^\w.-]+/g, '_').replace(/^\.+/, '') || 'diagram';
  return `lineage-${safe}.svg`;
}

/**
 * Builds a standalone vector SVG document of the whole lineage graph (all
 * nodes, group frames, edges and arrow markers, independent of the current
 * pan/zoom viewport) using pure SVG primitives (`rect`, `path`, `line`, `text`).
 */
export function buildLineageSvg({
  nodes = [],
  edges = [],
  selectedNodeId = null,
  theme,
  hostElement = null,
  padding = SVG_EXPORT_PADDING,
} = {}) {
  const palette = SVG_PALETTES[theme || currentLineageTheme()] || SVG_PALETTES.light;
  const list = Array.isArray(nodes) ? nodes : [];
  const byId = new Map(list.map((n) => [String(n.id), n]));

  const groupRects = [];
  const groupTitles = [];
  const cardModels = [];
  const rectByNodeId = new Map();

  const domEdges = new Map();
  if (hostElement && typeof hostElement.querySelectorAll === 'function') {
    hostElement.querySelectorAll('.react-flow__edge').forEach((edgeEl) => {
      const id = edgeEl.getAttribute('data-id');
      if (id != null) domEdges.set(String(id), edgeEl);
    });
  }

  const defaultMarkerId = 'lineage-svg-arrow';
  const accentMarkerId = 'lineage-svg-arrow-accent';
  // Self-contained arrowheads with concrete colors (no CSS variables) so arrow
  // markers render identically in standalone viewers outside the application.
  const builtInMarkers = [
    `<marker id="${defaultMarkerId}" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="10" markerHeight="10" orient="auto-start-reverse" markerUnits="userSpaceOnUse"><path d="M 0 1 L 10 5 L 0 9 z" fill="${DEFAULT_COLOR}"/></marker>`,
    `<marker id="${accentMarkerId}" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="10" markerHeight="10" orient="auto-start-reverse" markerUnits="userSpaceOnUse"><path d="M 0 1 L 10 5 L 0 9 z" fill="${palette.accent}"/></marker>`,
  ];

  for (const node of list) {
    if (!node) continue;
    if (isGroupNode(node)) {
      const x = Number(node.position && node.position.x) || 0;
      const y = Number(node.position && node.position.y) || 0;
      const { width, height } = groupBoxSize(node);
      groupRects.push({ x, y, width, height });
      groupTitles.push({ x, y, label: (node.data && (node.data.label || node.data.name)) || '' });
      continue;
    }

    let absX = Number(node.position && node.position.x) || 0;
    let absY = Number(node.position && node.position.y) || 0;
    if (node.parentId) {
      const parent = byId.get(String(node.parentId));
      if (parent && parent.position) {
        absX += Number(parent.position.x) || 0;
        absY += Number(parent.position.y) || 0;
      }
    }

    const data = node.data || {};
    const keyName = String(data.keyName || data.label || nodeKey(node.id) || '');
    const tableName = String(data.fullTableName || data.subtitle || '');
    const displayTitle = tableName || keyName;
    const measuredW = Number(node.measured && node.measured.width);
    const measuredH = Number(node.measured && node.measured.height);
    const width = measuredW > 0 ? Math.round(measuredW) : (Number(node.style && node.style.width) || NODE_WIDTH);
    const height = measuredH > 0 ? Math.round(measuredH) : estimateCardHeight(data, tableName, keyName);

    const rect = { x: absX, y: absY, width, height };
    rectByNodeId.set(String(node.id), rect);

    const isCenter = Boolean(data.center);
    const isRoot = Boolean(data.root);
    const isLeaf = Boolean(data.leaf);
    const isMissing = Boolean(data.missing);
    const isHighlighted = Boolean(data.highlighted);
    const isDimmed = Boolean(data.dimmed);
    const isSelected = Boolean(node.selected) || (selectedNodeId != null && String(node.id) === String(selectedNodeId));

    let stroke = palette.border;
    if (isSelected) stroke = palette.accentDark;
    if (isRoot) stroke = palette.rootBorder;
    if (isLeaf) stroke = palette.leafBorder;
    if (isCenter) stroke = palette.up;
    if (isHighlighted && !isCenter && !isMissing) stroke = palette.accent;
    if (isMissing) stroke = palette.danger;

    let headBg = palette.accent;
    let headText = '#ffffff';
    if (isRoot) { headBg = palette.rootHead; headText = palette.rootText; }
    if (isLeaf) { headBg = palette.leafHead; headText = palette.leafText; }
    if (isCenter) { headBg = palette.up; headText = palette.centerText; }

    cardModels.push({
      id: String(node.id),
      className: [
        'lineage-node',
        isSelected ? 'lineage-node--selected' : '',
        isMissing ? 'lineage-node--missing' : '',
        isCenter ? 'lineage-node--center' : '',
        isRoot ? 'lineage-node--root' : '',
        isLeaf ? 'lineage-node--leaf' : '',
        isHighlighted ? 'lineage-node--highlighted' : '',
        isDimmed ? 'lineage-node--dimmed' : '',
      ].filter(Boolean).join(' '),
      x: absX,
      y: absY,
      width,
      height,
      stroke,
      dash: isMissing ? ' stroke-dasharray="4 3"' : '',
      headBg,
      headText,
      headH: Math.min(height - 8, tableName && keyName ? 42 : 28),
      hasKind: Boolean(tableName && keyName),
      title: displayTitle,
      keyName,
      missing: isMissing,
      incoming: data.incoming,
      outgoing: data.outgoing,
      dimmed: isDimmed,
    });
  }

  const edgeModels = [];
  for (const edge of edges || []) {
    if (!edge) continue;
    const id = String(edge.id);
    const sourceRect = rectByNodeId.get(String(edge.source));
    const targetRect = rectByNodeId.get(String(edge.target));
    const domEdge = domEdges.get(id);
    const domPath = domEdge && domEdge.querySelector ? domEdge.querySelector('.react-flow__edge-path') : null;
    let d = domPath ? domPath.getAttribute('d') : '';
    const sourcePos = edge.sourcePosition || (domPath && domPath.getAttribute('data-source-position')) || Position.Right;
    const targetPos = edge.targetPosition || Position.Left;
    if (!d && sourceRect && targetRect) {
      const s = handleAnchor(sourceRect, sourcePos, { x: sourceRect.x + sourceRect.width, y: sourceRect.y + sourceRect.height / 2 });
      const t = handleAnchor(targetRect, targetPos, { x: targetRect.x, y: targetRect.y + targetRect.height / 2 });
      [d] = getBezierPath({
        sourceX: s.x,
        sourceY: s.y,
        sourcePosition: sourcePos,
        targetX: t.x,
        targetY: t.y,
        targetPosition: targetPos,
        curvature: EDGE_CURVATURE,
      });
    }
    if (!d) continue;
    const style = edge.style || {};
    const className = String(edge.className || '');
    const isHighlighted = className.includes('lineage-edge--highlighted') || style.stroke === 'var(--accent)';
    const stroke = resolveSvgColor(style.stroke || (isHighlighted ? palette.accent : DEFAULT_COLOR), palette);
    const strokeWidth = style.strokeWidth != null ? style.strokeWidth : (isHighlighted ? 2.2 : 1.5);
    const opacity = style.opacity != null ? style.opacity : 1;
    edgeModels.push({
      id,
      d,
      stroke,
      strokeWidth,
      opacity,
      markerUrl: `url(#${isHighlighted ? accentMarkerId : defaultMarkerId})`,
    });
  }

  const allBounds = [...groupRects, ...cardModels.map((c) => ({ x: c.x, y: c.y, width: c.width, height: c.height }))];
  let minX = 0;
  let minY = 0;
  let viewW = 400;
  let viewH = 240;
  if (allBounds.length > 0) {
    minX = Math.floor(Math.min(...allBounds.map((r) => r.x)) - padding);
    minY = Math.floor(Math.min(...allBounds.map((r) => r.y)) - padding);
    const maxX = Math.max(...allBounds.map((r) => r.x + r.width));
    const maxY = Math.max(...allBounds.map((r) => r.y + r.height));
    viewW = Math.ceil(maxX - minX + padding);
    viewH = Math.ceil(maxY - minY + padding);
  }

  const parts = [];
  parts.push(`<defs>${builtInMarkers.join('')}</defs>`);

  parts.push('<g class="lineage-datasource-groups">');
  groupRects.forEach((rect, index) => {
    const title = groupTitles[index];
    parts.push(`<rect class="lineage-datasource-group" x="${rect.x}" y="${rect.y}" width="${rect.width}" height="${rect.height}" rx="12" ry="12" fill="#808080" fill-opacity="0.3" stroke="${palette.groupStroke}" stroke-width="1"/>`);
    parts.push(`<text class="lineage-datasource-group-title" x="${rect.x + 14}" y="${rect.y + 24}" font-size="13" font-weight="600" fill="${palette.groupText}">${escapeXml(title.label)}</text>`);
  });
  parts.push('</g>');

  parts.push('<g class="lineage-svg-edges">');
  edgeModels.forEach((edge) => {
    parts.push(`<g class="react-flow__edge" data-id="${escapeXml(edge.id)}" opacity="${escapeXml(edge.opacity)}"><path class="react-flow__edge-path" d="${escapeXml(edge.d)}" fill="none" stroke="${escapeXml(edge.stroke)}" stroke-width="${escapeXml(edge.strokeWidth)}" stroke-linecap="round" stroke-linejoin="round" marker-end="${escapeXml(edge.markerUrl)}"/></g>`);
  });
  parts.push('</g>');

  parts.push('<g class="lineage-svg-nodes">');
  cardModels.forEach((card) => {
    parts.push(`<g class="${escapeXml(card.className)}" data-id="${escapeXml(card.id)}"${card.dimmed ? ' opacity="0.25"' : ''}>`);
    parts.push(`<rect class="lineage-node-bg" x="${card.x}" y="${card.y}" width="${card.width}" height="${card.height}" rx="8" fill="${palette.panel}" stroke="${escapeXml(card.stroke)}" stroke-width="1.2"${card.dash}/>`);
    parts.push(`<path class="lineage-node-head" d="${topRoundedRectPath(card.x, card.y, card.width, card.headH, 8)}" fill="${card.headBg}"/>`);
    const maxTitleChars = Math.max(8, Math.floor((card.width - 20) / 7));
    parts.push(`<text class="lineage-node-title" x="${card.x + 10}" y="${card.y + 19}" font-size="13" font-weight="600" fill="${card.headText}">${escapeXml(truncateLabel(card.title, maxTitleChars))}</text>`);
    if (card.hasKind) {
      parts.push(`<text class="lineage-node-kind" x="${card.x + 10}" y="${card.y + 35}" font-size="10" fill="${card.headText}" opacity="0.85">${escapeXml(truncateLabel(card.keyName, Math.floor(maxTitleChars * 1.3)))}</text>`);
    }
    let cursorY = card.y + card.headH;
    if (card.missing) {
      cursorY += 4;
      parts.push(`<rect class="lineage-node-warn-bg" x="${card.x + 10}" y="${cursorY}" width="122" height="16" rx="4" fill="${palette.danger}"/>`);
      parts.push(`<text class="lineage-node-warn" x="${card.x + 16}" y="${cursorY + 12}" font-size="10" fill="#ffffff">dataset file not found</text>`);
    }
    if (card.incoming != null) {
      const footY = card.y + card.height - 25;
      parts.push(`<line class="lineage-node-foot-border" x1="${card.x}" y1="${footY}" x2="${card.x + card.width}" y2="${footY}" stroke="${palette.border}" stroke-width="1"/>`);
      parts.push(`<text class="lineage-node-foot-in" x="${card.x + 10}" y="${footY + 16}" font-size="11" fill="${palette.muted}">${escapeXml(`${card.incoming} in`)}</text>`);
      parts.push(`<text class="lineage-node-foot-out" x="${card.x + card.width - 10}" y="${footY + 16}" text-anchor="end" font-size="11" fill="${palette.muted}">${escapeXml(`${card.outgoing || 0} out`)}</text>`);
    }
    parts.push('</g>');
  });
  parts.push('</g>');

  return `<svg xmlns="http://www.w3.org/2000/svg" width="${viewW}" height="${viewH}" viewBox="${minX} ${minY} ${viewW} ${viewH}" font-family="${escapeXml(SVG_FONT_FAMILY)}">${parts.join('')}</svg>`;
}

/**
 * Saves SVG text via the File System Access API when available, falling back
 * to an `<a download>` + `Blob` object URL download in other browsers.
 */
export async function saveLineageSvgFile(svgText, suggestedName) {
  const blob = new Blob([svgText], { type: 'image/svg+xml;charset=utf-8' });
  if (typeof window !== 'undefined' && typeof window.showSaveFilePicker === 'function') {
    try {
      const handle = await window.showSaveFilePicker({
        suggestedName,
        types: [{ description: 'SVG Image', accept: { 'image/svg+xml': ['.svg'] } }],
      });
      const writable = await handle.createWritable();
      await writable.write(blob);
      await writable.close();
      return 'file-system';
    } catch (err) {
      if (err && err.name === 'AbortError') return 'cancelled';
      // Otherwise fall back to regular browser download below.
    }
  }
  const url = URL.createObjectURL(blob);
  try {
    const link = document.createElement('a');
    link.href = url;
    link.download = suggestedName;
    link.rel = 'noopener';
    document.body.appendChild(link);
    link.click();
    link.remove();
  } finally {
    if (typeof URL.revokeObjectURL === 'function') URL.revokeObjectURL(url);
  }
  return 'download';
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

  const flowNodesRef = useRef(flowNodes);
  const flowEdgesRef = useRef(flowEdges);
  const propsNodesRef = useRef(nodes);
  const metadataRef = useRef(metadataByKey);
  const onAutoLayoutRef = useRef(onAutoLayout);
  const centerKeyRef = useRef(centerKeyName);
  const selectedKeyRef = useRef(selectedKeyName);
  const layoutModeRef = useRef(layoutMode);
  const lastAutoLayoutRef = useRef(null);

  useEffect(() => {
    flowNodesRef.current = flowNodes;
  }, [flowNodes]);

  useEffect(() => {
    flowEdgesRef.current = flowEdges;
  }, [flowEdges]);

  useEffect(() => {
    propsNodesRef.current = nodes;
    metadataRef.current = metadataByKey;
    onAutoLayoutRef.current = onAutoLayout;
    centerKeyRef.current = centerKeyName;
    selectedKeyRef.current = selectedKeyName;
    layoutModeRef.current = layoutMode;
  });

  const nodesSig = JSON.stringify(nodes);
  const edgesSig = JSON.stringify(edges);
  const dsNamesSig = JSON.stringify(
    (nodes || []).map((n) => lineageDataSourceName(metadataByKey[keyOfNode(n)])),
  );

  const scheduleFitView = useCallback(() => {
    const raf = typeof requestAnimationFrame === 'function'
      ? requestAnimationFrame
      : (cb) => setTimeout(cb, 0);
    // Two frames let ReactFlow measure node dimensions before computing the bounds.
    raf(() => raf(() => {
      if (rfInstanceRef.current) rfInstanceRef.current.fitView(FIT_VIEW_OPTIONS);
    }));
  }, []);

  /**
   * Lays out dataset nodes for `mode` and updates local `flowNodes` state.
   * Group frames are never written to `onAutoLayout`; all positions handed to
   * `onAutoLayout` and stored on dataset nodes are absolute canvas coordinates.
   */
  const applyLayout = useCallback((mode, options = {}) => {
    const background = Boolean(options.background);
    const currentNodes = flowNodesRef.current || [];
    const currentEdges = flowEdgesRef.current || [];
    const metadata = options.metadataByKey || metadataRef.current || {};
    const flat = Array.isArray(options.sourceNodes)
      ? flattenLineageNodes(options.sourceNodes)
      : flattenLineageNodes(currentNodes);
    const baseNodes = flat.length > 0 ? flat : flattenLineageNodes(propsNodesRef.current || []);
    const keys = [...new Set(baseNodes.map(keyOfNode).filter(Boolean))];
    if (keys.length === 0) {
      if (!background && currentNodes.length > 0) {
        flowNodesRef.current = [];
        setFlowNodes([]);
      }
      return;
    }
    const pairs = datasetPairsFor(options.sourceEdges || currentEdges, baseNodes);

    if (mode === 'sourced') {
      const layout = buildLineageLayoutSourced(keys, pairs, metadata, { sourceNodes: baseNodes });
      const nextNodes = carrySelection([...layout.groupNodes, ...layout.childNodes], currentNodes);
      if (background && groupMembershipSignature(currentNodes) === groupMembershipSignature(nextNodes)) {
        return;
      }
      flowNodesRef.current = nextNodes;
      setFlowNodes(nextNodes);
      if (options.notify !== false && onAutoLayoutRef.current) {
        const currentAbs = collectAbsoluteDatasetPositions(currentNodes);
        if (!background || !roundedPositionsEqual(currentAbs, layout.positionsByKey)) {
          lastAutoLayoutRef.current = layout.positionsByKey;
          onAutoLayoutRef.current(layout.positionsByKey);
        }
      }
      scheduleFitView();
      return;
    }

    const layout = mode === 'reverse'
      ? buildLineageLayoutReverse(keys, pairs)
      : mode === 'aligned'
        ? buildLineageLayoutAligned(keys, pairs)
        : buildLineageLayout(
          [centerKeyRef.current, selectedKeyRef.current, keys[0]].find((key) => key && keys.includes(key)),
          keys,
          pairs,
        );
    const positions = {};
    layout.nodes.forEach((node) => {
      positions[keyOfNode(node)] = { ...node.position };
    });
    const nextSourcePos = layoutDirection(mode).sourcePosition;
    const nextTargetPos = layoutDirection(mode).targetPosition;
    const nextNodes = carrySelection(baseNodes.map((node) => ({
      ...stripGroupFields(node),
      position: positions[keyOfNode(node)] || { ...node.position },
      sourcePosition: nextSourcePos,
      targetPosition: nextTargetPos,
    })), currentNodes);
    flowNodesRef.current = nextNodes;
    setFlowNodes(nextNodes);
    if (options.notify !== false && onAutoLayoutRef.current) {
      lastAutoLayoutRef.current = positions;
      onAutoLayoutRef.current(positions);
    }
    scheduleFitView();
  }, [scheduleFitView]);

  useEffect(() => {
    propsNodesRef.current = nodes;
    const current = flowNodesRef.current || [];
    if (layoutMode !== 'sourced') {
      const next = carrySelection(flattenLineageNodes(nodes), current);
      flowNodesRef.current = next;
      setFlowNodes(next);
      return;
    }
    const currentKeys = new Set(current.filter((n) => !isGroupNode(n)).map(keyOfNode));
    const incomingKeys = new Set((nodes || []).map(keyOfNode));
    const sameKeys = currentKeys.size === incomingKeys.size && [...incomingKeys].every((k) => currentKeys.has(k));
    if (!sameKeys || current.length === 0) {
      if ((nodes || []).length > 0 || current.length > 0) {
        applyLayout('sourced', { sourceNodes: nodes, sourceEdges: flowEdgesRef.current });
      }
      return;
    }
    const incomingAbs = collectAbsoluteDatasetPositions(nodes || []);
    const currentAbs = collectAbsoluteDatasetPositions(current);
    const echoOfAutoLayout = Boolean(lastAutoLayoutRef.current)
      && roundedPositionsEqual(incomingAbs, lastAutoLayoutRef.current);
    if (!roundedPositionsEqual(incomingAbs, currentAbs) && !echoOfAutoLayout) {
      applyLayout('sourced', { sourceNodes: nodes, sourceEdges: flowEdgesRef.current });
      return;
    }
    const merged = mergeDatasetData(current, nodes || []);
    if (merged !== current) {
      flowNodesRef.current = merged;
      setFlowNodes(merged);
    }
  }, [nodesSig]); // eslint-disable-line react-hooks/exhaustive-deps

  useEffect(() => {
    flowEdgesRef.current = edges;
    setFlowEdges(edges);
  }, [edgesSig]); // eslint-disable-line react-hooks/exhaustive-deps

  // Rebuild the `Sourced` grouping + fitView when metadata arrives/updates asynchronously.
  useEffect(() => {
    if (layoutMode !== 'sourced') return;
    applyLayout('sourced', { metadataByKey, background: true });
  }, [metadataByKey, dsNamesSig]); // eslint-disable-line react-hooks/exhaustive-deps

  const { sourcePosition, targetPosition } = layoutDirection(layoutMode);

  useEffect(() => {
    scheduleFitView();
  }, [centerKeyName, nodesSig, expanded, scheduleFitView]);

  const selectedNodeId = useMemo(() => {
    if (!selectedKeyName) return null;
    const match = flowNodes.find((node) => !isGroupNode(node) && keyOfNode(node) === selectedKeyName);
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
    flowNodes.forEach((node) => {
      if (!isGroupNode(node)) degree.set(String(node.id), { in: 0, out: 0 });
    });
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
    if (isGroupNode(node)) {
      return {
        ...node,
        type: 'dataSourceGroup',
        selectable: false,
        focusable: false,
        draggable: !isEdit || !readOnly,
        zIndex: -1,
        style: { ...(node.style || {}), zIndex: -1 },
        data: { label: (node.data && node.data.label) || '' },
      };
    }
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
  }), [flowNodes, centerKeyName, metadataByKey, metadataLoadingByKey, highlight, degreeById, sourcePosition, targetPosition, isEdit, readOnly]);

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
    const base = flowNodesRef.current || [];
    const updated = applyNodeChanges(changes, base);
    const next = layoutModeRef.current === 'sourced' ? applyGroupConstraints(updated) : updated;
    flowNodesRef.current = next;
    setFlowNodes(next);
  }, []);

  /**
   * Persists absolute coordinates on drag stop and never changes a child's
   * `parentId`. Group frame drags shift every nested dataset's absolute position
   * by the frame's position delta.
   */
  const handleNodeDragStop = useCallback((event, node, nodes) => {
    let current = flowNodesRef.current || [];
    if (layoutModeRef.current === 'sourced') {
      const draggedById = new Map((nodes || []).map((n) => [String(n.id), n]));
      if (node) draggedById.set(String(node.id), node);
      const merged = current.map((n) => {
        const d = draggedById.get(String(n.id));
        return d && d.position ? { ...n, position: { ...d.position } } : n;
      });
      current = applyGroupConstraints(merged);
    } else if (node || (nodes && nodes.length > 0)) {
      const draggedById = new Map((nodes || []).map((n) => [String(n.id), n]));
      if (node) draggedById.set(String(node.id), node);
      current = current.map((n) => {
        const d = draggedById.get(String(n.id));
        return d && d.position ? { ...n, position: { ...d.position } } : n;
      });
    }
    flowNodesRef.current = current;
    setFlowNodes(current);
    if (onNodeDragStop) {
      const absPositions = collectAbsoluteDatasetPositions(current);
      let outNode = current.find((n) => node && String(n.id) === String(node.id)) || node;
      if (outNode && !isGroupNode(outNode)) {
        const { parentId, extent, ...clean } = outNode;
        outNode = { ...clean, position: absPositions[keyOfNode(outNode)] || { ...outNode.position } };
      }
      onNodeDragStop(event, outNode, absPositions);
    }
  }, [onNodeDragStop]);

  const onSelectionChangeInternal = useCallback((selection) => {
    const selected = (selection && selection.nodes ? selection.nodes : []).filter((n) => !isGroupNode(n));
    const key = selected.length > 0 ? keyOfNode(selected[0]) : null;
    setSelectedKeyName(key);
    if (onSelectionChange) onSelectionChange(key);
  }, [onSelectionChange]);

  const onPaneClick = useCallback(() => {
    setSelectedKeyName(null);
    if (onSelectionChange) onSelectionChange(null);
  }, [onSelectionChange]);

  const datasetCount = useMemo(
    () => flowNodes.reduce((count, n) => (isGroupNode(n) ? count : count + 1), 0),
    [flowNodes],
  );
  const hasSelection = Boolean(
    selectedKeyName && flowNodes.some((n) => !isGroupNode(n) && keyOfNode(n) === selectedKeyName),
  );
  const relatedDisabled = !hasSelection || busy || (isEdit && readOnly);
  const selectedDepth = depthValue(activeDepth);

  const addRelated = useCallback((side) => {
    if (relatedDisabled) return;
    const callback = side === 'sources' ? onAddSources : onAddReceivers;
    if (callback) callback(selectedKeyName, selectedDepth);
  }, [relatedDisabled, onAddSources, onAddReceivers, selectedKeyName, selectedDepth]);

  const onLayoutModeChange = useCallback((event) => {
    const value = event.target.value;
    const mode = (value === 'reverse' || value === 'aligned' || value === 'sourced') ? value : 'default';
    setLayoutMode(mode);
    layoutModeRef.current = mode;
    applyLayout(mode);
  }, [applyLayout]);

  const handleSaveSvg = useCallback(() => {
    const internalById = new Map();
    if (rfInstanceRef.current && typeof rfInstanceRef.current.getNodes === 'function') {
      (rfInstanceRef.current.getNodes() || []).forEach((n) => internalById.set(String(n.id), n));
    }
    const nodesForExport = renderedNodes.map((node) => {
      const internal = internalById.get(String(node.id));
      if (!internal || !internal.measured) return node;
      return { ...node, measured: internal.measured };
    });
    const svg = buildLineageSvg({
      nodes: nodesForExport,
      edges: renderedEdges,
      selectedNodeId,
      theme: currentLineageTheme(),
      hostElement: hostRef.current,
    });
    const filename = lineageSvgFilename(centerKeyName || selectedKeyName || '');
    return saveLineageSvgFile(svg, filename);
  }, [renderedNodes, renderedEdges, selectedNodeId, centerKeyName, selectedKeyName, hostRef]);

  const selectedNode = selectedNodeId
    ? flowNodes.find((node) => !isGroupNode(node) && String(node.id) === selectedNodeId)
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
          onNodeDragStop={handleNodeDragStop}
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
                disabled={datasetCount === 0}
              >
                <option value="default">Default</option>
                <option value="aligned">Aligned (Left-to-Right)</option>
                <option value="reverse">Reverse (Right-to-Left)</option>
                <option value="sourced">Sourced</option>
              </select>
            </label>
            <button
              type="button"
              onClick={handleSaveSvg}
              title="Save diagram as SVG"
            >Save</button>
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
                Datasets: {datasetCount}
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
