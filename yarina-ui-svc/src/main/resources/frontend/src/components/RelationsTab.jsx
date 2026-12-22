import React, { useCallback, useEffect, useState } from 'react';
import {
  applyNodeChanges,
  Background,
  BackgroundVariant,
  Controls,
  Handle,
  MarkerType,
  Position,
  ReactFlow,
} from '@xyflow/react';
import '@xyflow/react/dist/style.css';
import { fetchDataSet } from '../api.js';
import RefreshButton from './RefreshButton.jsx';
import useRefreshable from '../hooks/useRefreshable.js';

const COLUMN_WIDTH = 320;
const ROW_GAP = 60;

function compositeName(dataSet) {
  return [dataSet.dataSourceKeyName, dataSet.databaseSchemaName, dataSet.tableName]
    .filter(Boolean)
    .join('.');
}

const HANDLE_SIDES = [
  { id: 'top', position: Position.Top },
  { id: 'right', position: Position.Right },
  { id: 'bottom', position: Position.Bottom },
  { id: 'left', position: Position.Left },
];

function EntityNode({ data }) {
  return (
    <div className="er-node">
      {HANDLE_SIDES.map((side) => (
        <Handle
          key={`target-${side.id}`}
          id={`target-${side.id}`}
          type="target"
          position={side.position}
          className={`er-handle er-handle--${side.id}`}
        />
      ))}
      {HANDLE_SIDES.map((side) => (
        <Handle
          key={`source-${side.id}`}
          id={`source-${side.id}`}
          type="source"
          position={side.position}
          className={`er-handle er-handle--${side.id}`}
        />
      ))}
      <div className="er-node-title">{data.label}</div>
      <div className="er-node-subtitle">{data.composite}</div>
      <div className="er-node-columns">
        {(data.columns || []).map((column, idx) => (
          <div className="er-node-column" key={idx}>
            <span className="er-node-column-name">{column.name}</span>
            <span className="er-node-column-type">{column.dataType}</span>
          </div>
        ))}
      </div>
    </div>
  );
}

const NODE_TYPES = { erNode: EntityNode };

function toNode(dataSet, position) {
  return {
    id: `node:${dataSet.keyName}`,
    type: 'erNode',
    position,
    data: {
      label: dataSet.keyName,
      composite: compositeName(dataSet),
      columns: dataSet.columnSchema || [],
    },
  };
}

/**
 * Lays the relations out left-to-right. The selected data set is the source of
 * every FOREIGN reference, so the referenced (outgoing) data sets are stacked in
 * a column on the right; the layout is not clamped to the viewport, so a long
 * list simply extends beyond the edges and can be panned/dragged.
 */
export function buildRelationsLayout(center, neighbors) {
  const nodes = [toNode(center, { x: 0, y: 0 })];
  const sorted = [...(neighbors || [])].sort((a, b) => String(a.keyName).localeCompare(String(b.keyName)));
  sorted.forEach((neighbor, i) => {
    nodes.push(toNode(neighbor, {
      x: COLUMN_WIDTH,
      y: (i - (sorted.length - 1) / 2) * ROW_GAP,
    }));
  });
  return nodes;
}

/**
 * Refresh reloads the selected data set as well as all referenced (foreign key)
 * neighbor data sets so the ER diagram reflects current metadata.
 */
export default function RelationsTab({ dataSet }) {
  const dataSetKey = dataSet ? dataSet.keyName : null;

  const buildLayout = useCallback(async (center) => {
    const constraints = center.constraints || {};
    const foreignRefs = Object.entries(constraints)
      .filter(([, constraint]) => constraint && constraint.type === 'foreign')
      .map(([name, constraint]) => ({
        name,
        dataSetKeyName: constraint.reference ? constraint.reference.dataSetKeyName : null,
      }))
      .filter((ref) => ref.dataSetKeyName);

    const uniqueKeys = [...new Set(foreignRefs.map((ref) => ref.dataSetKeyName))];
    const neighbors = await Promise.all(uniqueKeys.map((key) => fetchDataSet(key)));

    const neighborByKey = new Map();
    uniqueKeys.forEach((key, i) => neighborByKey.set(key, neighbors[i]));

    return {
      nodes: buildRelationsLayout(center, [...neighborByKey.values()]),
      edges: foreignRefs.map((ref) => ({
        id: `edge:${center.keyName}:${ref.dataSetKeyName}:${ref.name}`,
        source: `node:${center.keyName}`,
        target: `node:${ref.dataSetKeyName}`,
        label: ref.name,
        sourceHandle: 'source-right',
        targetHandle: 'target-left',
        markerEnd: { type: MarkerType.ArrowClosed },
      })),
    };
  }, []);

  const centerRef = React.useRef(dataSet);
  centerRef.current = dataSet;
  const manualRefreshRef = React.useRef(false);

  const { data: layout, loading, error, refresh: refreshLayout } = useRefreshable(
    async () => {
      if (manualRefreshRef.current) {
        manualRefreshRef.current = false;
        centerRef.current = (await fetchDataSet(dataSetKey)) || dataSet;
      }
      return buildLayout(centerRef.current);
    },
    [dataSetKey],
    { immediate: Boolean(dataSetKey) }
  );

  const refresh = useCallback(() => {
    // Manual refresh reloads both the center data set and all its neighbors
    // through the same guarded request (button disabled + hook loading guard).
    manualRefreshRef.current = true;
    refreshLayout();
  }, [refreshLayout]);

  const [nodes, setNodes] = useState([]);
  const [edges, setEdges] = useState([]);
  const [expanded, setExpanded] = useState(false);

  useEffect(() => {
    if (!layout) return;
    setNodes(layout.nodes);
    setEdges(layout.edges);
  }, [layout]);

  // Relations are movable: drag/selection changes are applied to the local nodes.
  const onNodesChange = useCallback((changes) => {
    setNodes((nds) => applyNodeChanges(changes, nds));
  }, []);

  if (!dataSet) {
    return <div className="empty-box">Select a table in the tree.</div>;
  }

  return (
    <div className="relations-tab">
      <div className="tab-toolbar">
        <RefreshButton loading={loading} onClick={() => load(true)} title="Обновить связи" />
      </div>
      {error && <div className="error-box">Error: {error}</div>}
      {!layout && loading && <div className="empty-box">Loading...</div>}
      {layout && (
        <div className={`relations-host${expanded ? ' diagram-fullscreen' : ''}`}>
          <ReactFlow
            key={dataSetKey}
            className="relations-flow"
            nodes={nodes}
            edges={edges}
            nodeTypes={NODE_TYPES}
            onNodesChange={onNodesChange}
            fitView
            fitViewOptions={{ padding: 0.2, minZoom: 0.8, maxZoom: 1 }}
            minZoom={0.1}
            nodesConnectable={false}
            elementsSelectable
            deleteKeyCode={null}
            proOptions={{ hideAttribution: true }}
          >
            <Background variant={BackgroundVariant.Dots} gap={18} size={1.2} />
            <Controls />
          </ReactFlow>
          <button
            type="button"
            className={`diagram-expand${expanded ? ' diagram-expand--on' : ''}`}
            title={expanded ? 'Restore diagram size' : 'Expand diagram to full screen'}
            onClick={() => setExpanded((v) => !v)}
          >{expanded ? '>-<' : '<-->'}</button>
        </div>
      )}
    </div>
  );
}
