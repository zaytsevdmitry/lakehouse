import React, { useCallback, useEffect, useRef, useState } from 'react';
import { fetchDataSet, fetchLineage } from '../api.js';
import useRefreshable from '../hooks/useRefreshable.js';
import RefreshButton from './RefreshButton.jsx';
import DataLineageCanvas, {
  buildFlowEdge,
  buildLineageLayout,
  depthValue,
  keyOfNode,
} from './DataLineageCanvas.jsx';

export { buildLineageLayout };

function mergeGraph(current, delta) {
  const vertices = [...new Set([...(current.vertices || []), ...(delta.vertices || [])])];
  const seen = new Set((current.edges || []).map((e) => `${e.from}>${e.to}`));
  const edges = [...(current.edges || [])];
  (delta.edges || []).forEach((edge) => {
    const key = `${edge.from}>${edge.to}`;
    if (!seen.has(key)) {
      seen.add(key);
      edges.push(edge);
    }
  });
  return { vertices, edges };
}

function LineageTab({ dataSetKeyName }) {
  const [depth, setDepth] = useState('1');
  const [graph, setGraph] = useState({ vertices: [], edges: [] });
  const [nodes, setNodes] = useState([]);
  const [edges, setEdges] = useState([]);
  const [busy, setBusy] = useState(false);
  const [addError, setAddError] = useState('');
  const [metadataByKey, setMetadataByKey] = useState({});
  const [metadataLoadingByKey, setMetadataLoadingByKey] = useState({});
  const metadataCache = useRef({});
  const metadataInFlight = useRef(new Map());
  // Guards against an in-flight depth reload overwriting datasets/positions that
  // were added via Add sources / Add receivers after the reload started.
  const graphRevisionRef = useRef(0);
  const lastDataSetKeyRef = useRef(dataSetKeyName);
  if (lastDataSetKeyRef.current !== dataSetKeyName) {
    lastDataSetKeyRef.current = dataSetKeyName;
    graphRevisionRef.current = 0;
  }

  const fetcher = useCallback(async () => {
    const limit = depthValue(depth);
    const revision = graphRevisionRef.current;
    const lineage = await fetchLineage(dataSetKeyName, {
      upstreamDepth: limit,
      downstreamDepth: limit,
    });
    const vertices = lineage.vertices || [];
    const pairs = lineage.edges || [];
    return {
      revision,
      lineage: { vertices, edges: pairs },
      layout: buildLineageLayout(dataSetKeyName, vertices, pairs),
    };
  }, [dataSetKeyName, depth]);

  const { data: loaded, loading, error, refresh } = useRefreshable(
    fetcher,
    [dataSetKeyName, depth],
    { immediate: Boolean(dataSetKeyName) }
  );

  /** Loads and caches a DataSet DTO once per key, deduplicating concurrent requests. */
  const loadMetadata = useCallback((key) => {
    if (!key) return Promise.resolve(null);
    if (Object.prototype.hasOwnProperty.call(metadataCache.current, key)) {
      return Promise.resolve(metadataCache.current[key]);
    }
    if (metadataInFlight.current.has(key)) return metadataInFlight.current.get(key);

    const promise = (async () => {
      setMetadataLoadingByKey((current) => ({ ...current, [key]: true }));
      let dto = null;
      try {
        dto = (await fetchDataSet(key)) || null;
      } catch (e) {
        dto = null;
      } finally {
        metadataCache.current[key] = dto;
        metadataInFlight.current.delete(key);
        setMetadataByKey((current) => ({ ...current, [key]: dto }));
        setMetadataLoadingByKey((current) => ({ ...current, [key]: false }));
      }
      return dto;
    })();
    metadataInFlight.current.set(key, promise);
    return promise;
  }, []);

  /** Preloads metadata for every graph vertex so table names appear on the cards immediately. */
  const preloadMetadata = useCallback((keys) => {
    const missing = [...new Set((keys || []).filter(Boolean))].filter((key) => (
      !Object.prototype.hasOwnProperty.call(metadataCache.current, key)
      && !metadataInFlight.current.has(key)
    ));
    if (missing.length === 0) return Promise.resolve([]);
    return Promise.allSettled(missing.map((key) => loadMetadata(key)));
  }, [loadMetadata]);

  useEffect(() => {
    if (!loaded) return;
    if (loaded.revision !== graphRevisionRef.current) return;
    setGraph(loaded.lineage);
    setNodes(loaded.layout.nodes);
    setEdges(loaded.layout.edges);
    preloadMetadata(loaded.lineage.vertices);
  }, [loaded, preloadMetadata]);

  const addRelated = useCallback(async (key, side, requestedDepth) => {
    const limit = depthValue(requestedDepth);
    graphRevisionRef.current += 1;
    setBusy(true);
    setAddError('');
    try {
      const delta = await fetchLineage(key, side === 'sources'
        ? { upstreamDepth: limit, downstreamDepth: 0 }
        : { upstreamDepth: 0, downstreamDepth: limit });
      const merged = mergeGraph(graph, delta);
      const relatedLayout = buildLineageLayout(key, delta.vertices || [], delta.edges || []);
      const anchor = nodes.find((n) => keyOfNode(n) === key);
      const origin = anchor && anchor.position ? anchor.position : { x: 0, y: 0 };
      const existing = new Set(nodes.map(keyOfNode));
      const appended = relatedLayout.nodes
        .filter((node) => !existing.has(keyOfNode(node)))
        .map((node) => ({
          ...node,
          position: {
            x: Math.round(origin.x + node.position.x),
            y: Math.round(origin.y + node.position.y),
          },
        }));
      const nodeKeys = new Set([...existing, ...appended.map(keyOfNode)]);
      const flowEdges = merged.edges
        .filter((e) => e && nodeKeys.has(e.from) && nodeKeys.has(e.to))
        .map((e) => ({
          ...buildFlowEdge(`node:${e.from}`, `node:${e.to}`),
          id: `edge:${e.from}:${e.to}`,
        }));
      setGraph(merged);
      setNodes((current) => [...current, ...appended]);
      setEdges(flowEdges);
      preloadMetadata(appended.map(keyOfNode));
    } catch (e) {
      setAddError(e && e.message ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }, [graph, nodes, preloadMetadata]);

  const onAutoLayout = useCallback((positions) => {
    setNodes((current) => current.map((node) => (
      positions[keyOfNode(node)] ? { ...node, position: positions[keyOfNode(node)] } : node
    )));
  }, []);

  /** Ensures metadata is available when a node is selected (e.g. added dynamically). */
  const onSelectionChange = useCallback((key) => {
    loadMetadata(key);
  }, [loadMetadata]);

  if (!dataSetKeyName) {
    return <div className="empty-box">Select a table in the tree.</div>;
  }

  return (
    <div className="lineage-tab">
      <div className="tab-toolbar">
        <RefreshButton loading={loading} onClick={refresh} title="Обновить lineage" />
      </div>
      {(error || addError) && <div className="error-box">Error: {error || addError}</div>}
      <DataLineageCanvas
        mode="view"
        nodes={nodes}
        edges={edges}
        centerKeyName={dataSetKeyName}
        metadataByKey={metadataByKey}
        metadataLoadingByKey={metadataLoadingByKey}
        onSelectionChange={onSelectionChange}
        depth={depth}
        onDepthChange={setDepth}
        onAddSources={(key, d) => addRelated(key, 'sources', d)}
        onAddReceivers={(key, d) => addRelated(key, 'receivers', d)}
        onAutoLayout={onAutoLayout}
        busy={busy}
        loading={!loaded && loading}
      />
    </div>
  );
}

export default LineageTab;
