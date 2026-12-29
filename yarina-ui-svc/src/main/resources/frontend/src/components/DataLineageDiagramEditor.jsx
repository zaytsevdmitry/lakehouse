import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { ReactFlowProvider, useReactFlow } from '@xyflow/react';
import { api, encodePath, fetchLineageReceivers, fetchLineageSources } from '../api.js';
import { parseYaml, stringifyYaml } from '../yaml.js';
import Modal from './Modal';
import FormEditor from './FormEditor';
import { DataSetKeyPickerModal } from './Pickers';
import DataLineageCanvas, {
  EDGE_CORNER_RADIUS,
  EDGE_STEP_OFFSET,
  EDGE_TYPE,
  addLineageDataset,
  addLineageDatasets,
  buildLineageGraph,
  buildLineageLayout,
  depthValue,
  distributeLineagePositions,
  lineageSourceKeys,
  removeLineageDataset,
  setNodePosition,
  setNodePositions,
} from './DataLineageCanvas.jsx';

export {
  EDGE_CORNER_RADIUS,
  EDGE_STEP_OFFSET,
  EDGE_TYPE,
  addLineageDataset,
  addLineageDatasets,
  buildLineageGraph,
  buildLineageLayout,
  distributeLineagePositions,
  lineageSourceKeys,
  removeLineageDataset,
  setNodePosition,
};

/** How many DataSet files the diagram editor fetches concurrently. */
export const DATASET_LOAD_CONCURRENCY = 8;
/** How many fetched DataSet files are collected before the diagram is updated with them. */
export const DATASET_LOAD_FLUSH_EVERY = 25;

/** Computes BFS distance levels of newly discovered datasets relative to the selected node. */
function discoveredLevels(anchorKey, side, discovered, anchorDoc) {
  const levels = {};
  const queue = [anchorKey];
  let qi = 0;
  const reverse = new Map();
  if (side === 'receivers') {
    Object.entries(discovered).forEach(([key, entry]) => {
      lineageSourceKeys(entry.doc).forEach((sourceKey) => {
        if (!reverse.has(sourceKey)) reverse.set(sourceKey, []);
        reverse.get(sourceKey).push(key);
      });
    });
  }
  while (qi < queue.length) {
    const key = queue[qi++];
    const level = levels[key] || 0;
    const doc = key === anchorKey ? anchorDoc : discovered[key] && discovered[key].doc;
    const neighbours = side === 'sources'
      ? lineageSourceKeys(doc)
      : (reverse.get(key) || []);
    for (const neighbour of neighbours) {
      if (neighbour === anchorKey || !discovered[neighbour] || levels[neighbour] != null) continue;
      levels[neighbour] = level + 1;
      queue.push(neighbour);
    }
  }
  Object.keys(discovered).forEach((key) => {
    if (levels[key] == null) levels[key] = 1;
  });
  return levels;
}

export default function DataLineageDiagramEditor(props) {
  return (
    <ReactFlowProvider>
      <ModellingLineageEditor {...props} />
    </ReactFlowProvider>
  );
}

function ModellingLineageEditor({
  doc,
  onChange,
  readOnly,
  tree,
  wsId,
  onNotice,
  schemas,
  uniqueByField,
  dataSetSummaryProvider,
  scriptSummaryProvider,
  catalogProviders,
}) {
  const rf = useReactFlow();
  const hostRef = useRef(null);
  const [dsByKey, setDsByKey] = useState({});
  const [loading, setLoading] = useState(true);
  const [addOpen, setAddOpen] = useState(false);
  const [relatedBusy, setRelatedBusy] = useState(false);
  const [removeTarget, setRemoveTarget] = useState(null);
  const [editTarget, setEditTarget] = useState(null);
  const [editYaml, setEditYaml] = useState('');
  const [editDoc, setEditDoc] = useState(null);
  const [editMode, setEditMode] = useState('form');
  const [editKeyNameEditable, setEditKeyNameEditable] = useState(true);
  const [editBusy, setEditBusy] = useState(false);

  const dsSchema = useMemo(
    () => (Array.isArray(schemas) ? schemas.find((s) => s && s.kind === 'DataSet') || null : null),
    [schemas],
  );

  const dataSetFiles = useMemo(
    () => (Array.isArray(tree) ? tree.filter((entry) => entry && entry.kind === 'DataSet') : []),
    [tree],
  );

  useEffect(() => {
    let alive = true;
    const loaded = {};
    let completed = 0;
    const placed = new Set(
      Array.isArray(doc && doc.spec && doc.spec.datasets) ? doc.spec.datasets.map(String) : [],
    );
    // The datasets on the canvas are the only ones an edge can connect, so they are
    // fetched first: connectors appear as soon as those files are parsed instead of after
    // the thousands of workspace DataSets. The rest fills the "Add data set" picker.
    const entries = dataSetFiles
      .map((entry, index) => ({ entry, index }))
      .sort((a, b) => {
        const aPlaced = placed.has(String(a.entry.keyName)) ? 0 : 1;
        const bPlaced = placed.has(String(b.entry.keyName)) ? 0 : 1;
        return aPlaced - bPlaced || a.index - b.index;
      })
      .map((item) => item.entry);

    let cursor = 0;
    let placedCompleted = 0;
    const placedTotal = entries.filter((entry) => placed.has(String(entry.keyName))).length;
    if (placedTotal === 0) setLoading(false);
    const publish = () => {
      if (alive) setDsByKey({ ...loaded });
    };
    const worker = async () => {
      while (alive && cursor < entries.length) {
        const entry = entries[cursor];
        cursor += 1;
        try {
          const resp = await api(`/api/workspaces/${encodePath(wsId)}/files/${encodePath(entry.path)}`);
          const parsed = parseYaml(resp.yaml || '');
          if (parsed && typeof parsed === 'object' && parsed.keyName)
            loaded[parsed.keyName] = { path: entry.path, keyName: parsed.keyName, doc: parsed, yaml: resp.yaml };
        } catch (e) {
          // unreadable data set file — referenced datasets render as missing nodes
        }
        completed += 1;
        if (placed.has(String(entry.keyName))) {
          // publish each canvas data set immediately so its connectors appear right away
          placedCompleted += 1;
          publish();
          if (placedCompleted >= placedTotal) setLoading(false);
        } else if (completed % DATASET_LOAD_FLUSH_EVERY === 0) {
          publish();
        }
      }
    };
    Promise.all(Array.from(
      { length: Math.min(DATASET_LOAD_CONCURRENCY, entries.length) },
      () => worker(),
    )).then(() => {
      if (!alive) return;
      publish();
      setLoading(false);
    });
    return () => {
      alive = false;
    };
    // The placement order is a snapshot taken when the workspace tree changes: re-sorting on
    // every diagram edit would restart the whole loading.
  }, [dataSetFiles, wsId]); // eslint-disable-line react-hooks/exhaustive-deps

  const { nodes, edges } = useMemo(() => buildLineageGraph(doc, dsByKey), [doc, dsByKey]);
  const metadataByKey = useMemo(() => {
    const result = {};
    for (const [key, info] of Object.entries(dsByKey)) {
      if (info && info.doc) result[key] = info.doc;
    }
    return result;
  }, [dsByKey]);

  const specDatasets = useMemo(
    () => (Array.isArray(doc && doc.spec && doc.spec.datasets) ? doc.spec.datasets : []),
    [doc],
  );
  const totalPlaced = Object.keys(dsByKey).length;
  const placedKeys = useMemo(() => new Set(specDatasets.map((key) => String(key))), [specDatasets]);
  const dataSetChoices = useMemo(() => Object.keys(dsByKey).sort(), [dsByKey]);

  const onNodeDragStop = useCallback((event, node, absolutePositions) => {
    if (readOnly || !onChange) return;
    if (absolutePositions && typeof absolutePositions === 'object' && Object.keys(absolutePositions).length > 0) {
      const placed = Array.isArray(doc && doc.spec && doc.spec.datasets)
        ? new Set(doc.spec.datasets.map(String))
        : null;
      const positions = {};
      Object.entries(absolutePositions).forEach(([key, pos]) => {
        if (!key || String(key).startsWith('ds-group:')) return;
        if (placed && placed.size > 0 && !placed.has(String(key))) return;
        positions[key] = pos;
      });
      if (Object.keys(positions).length > 0) {
        onChange(setNodePositions(doc, positions));
        return;
      }
    }
    if (!node || !node.id || String(node.id).startsWith('ds-group:')) return;
    onChange(setNodePosition(doc, node.id, node.position));
  }, [doc, readOnly, onChange]);

  const onAutoLayout = useCallback((positions) => {
    if (readOnly || !onChange) return;
    onChange(setNodePositions(doc, positions));
  }, [doc, readOnly, onChange]);

  const computeCenter = useCallback(() => {
    const el = hostRef.current;
    if (!el) return { x: 200, y: 200 };
    const rect = el.getBoundingClientRect();
    const point = rf.screenToFlowPosition({
      x: rect.left + rect.width / 2,
      y: rect.top + rect.height / 2,
    });
    return { x: point.x, y: point.y };
  }, [rf]);

  const addDataSet = useCallback((keyName) => {
    if (readOnly || !keyName || !onChange || placedKeys.has(keyName)) return;
    const center = computeCenter();
    onChange(setNodePosition(addLineageDataset(doc, keyName), keyName, {
      x: Math.round(center.x),
      y: Math.round(center.y),
    }));
  }, [readOnly, onChange, placedKeys, computeCenter, doc]);

  /**
   * Loads the depth-limited sources or receivers of the selected node from the
   * workspace lineage endpoints and places them in layered columns on the
   * requested side, leaving already placed nodes untouched.
   */
  const addRelatedDatasets = useCallback(async (side, keyName, requestedDepth) => {
    if (readOnly || !onChange || !keyName) return;
    const depth = depthValue(requestedDepth);
    setRelatedBusy(true);
    try {
      const response = side === 'sources'
        ? await fetchLineageSources(wsId, keyName, depth)
        : await fetchLineageReceivers(wsId, keyName, depth);
      const entries = Array.isArray(response) ? response : [];
      const discovered = {};
      const newKeys = [];
      for (const entry of entries) {
        if (entry == null) continue;
        let parsed = null;
        try {
          if (typeof entry === 'string') parsed = parseYaml(entry);
          else if (entry.doc && typeof entry.doc === 'object') parsed = entry.doc;
          else if (typeof entry.yaml === 'string') parsed = parseYaml(entry.yaml);
          else if (entry.kind) parsed = entry;
        } catch (e) {
          parsed = null;
        }
        if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) continue;
        const entryKey = String(parsed.keyName || entry.keyName || '');
        if (!entryKey || entryKey === String(keyName)) continue;
        if (placedKeys.has(entryKey) || discovered[entryKey]) continue;
        discovered[entryKey] = {
          path: entry.path || '',
          keyName: entryKey,
          doc: parsed,
          yaml: typeof entry.yaml === 'string' ? entry.yaml : stringifyYaml(parsed),
        };
        newKeys.push(entryKey);
      }
      const endpoint = side === 'sources' ? 'sources' : 'receivers';
      if (newKeys.length === 0) {
        if (onNotice) onNotice('success', `No ${endpoint} found for ${keyName}.`);
        return;
      }
      setDsByKey((prev) => ({ ...prev, ...discovered }));
      const anchor = nodes.find((node) => node.id === keyName);
      const levels = discoveredLevels(keyName, side, discovered, dsByKey[keyName] && dsByKey[keyName].doc);
      const positions = distributeLineagePositions(
        anchor && anchor.position ? anchor.position : { x: 200, y: 200 },
        levels,
        side === 'sources' ? 'left' : 'right',
      );
      onChange(addLineageDatasets(doc, newKeys, positions));
      if (onNotice) onNotice('success', `Added ${newKeys.length} ${endpoint} to the diagram.`);
    } catch (e) {
      if (onNotice) onNotice('error', e.message);
    } finally {
      setRelatedBusy(false);
    }
  }, [readOnly, onChange, wsId, placedKeys, nodes, dsByKey, doc, onNotice]);

  const confirmRemove = useCallback(() => {
    if (readOnly || !onChange || !removeTarget) return;
    onChange(removeLineageDataset(doc, removeTarget));
    setRemoveTarget(null);
  }, [readOnly, onChange, removeTarget, doc]);

  const reloadOne = useCallback(async (path) => {
    const resp = await api(`/api/workspaces/${encodePath(wsId)}/files/${encodePath(path)}`);
    const parsed = parseYaml(resp.yaml || '');
    if (!parsed || typeof parsed !== 'object' || !parsed.keyName) return;
    setDsByKey((prev) => ({
      ...prev,
      [parsed.keyName]: { path, keyName: parsed.keyName, doc: parsed, yaml: resp.yaml },
    }));
  }, [wsId]);

  const openEdit = useCallback(async (keyName) => {
    if (!keyName) return;
    const entry = dataSetFiles.find((f) => f.keyName === keyName);
    if (!entry) return;
    setEditBusy(true);
    try {
      const resp = await api(`/api/workspaces/${encodePath(wsId)}/files/${encodePath(entry.path)}`);
      setEditYaml(resp.yaml || '');
      setEditDoc(parseYaml(resp.yaml || '') || {});
      setEditKeyNameEditable(resp.isKeyNameEditable !== false);
      setEditMode(dsSchema ? 'form' : 'yaml');
      setEditTarget(keyName);
    } catch (e) {
      onNotice('error', e.message);
    } finally {
      setEditBusy(false);
    }
  }, [dataSetFiles, wsId, dsSchema, onNotice]);

  const switchEditMode = useCallback(() => {
    if (editMode === 'form') {
      setEditYaml(stringifyYaml(editDoc || {}));
      setEditMode('yaml');
    } else {
      setEditDoc(parseYaml(editYaml) || {});
      setEditMode('form');
    }
  }, [editMode, editDoc, editYaml]);

  const saveEdit = useCallback(async () => {
    if (!editTarget) return;
    const entry = dataSetFiles.find((f) => f.keyName === editTarget);
    if (!entry) return;
    setEditBusy(true);
    try {
      const yamlToSave = editMode === 'form' ? stringifyYaml(editDoc || {}) : editYaml;
      await api(`/api/workspaces/${encodePath(wsId)}/files/${encodePath(entry.path)}`, {
        method: 'PUT',
        body: { path: entry.path, yaml: yamlToSave, keyName: editTarget },
      });
      await reloadOne(entry.path);
      setEditTarget(null);
      onNotice('success', `Saved data set ${editTarget}.`);
    } catch (e) {
      onNotice('error', e.message);
    } finally {
      setEditBusy(false);
    }
  }, [editTarget, editMode, editDoc, editYaml, dataSetFiles, wsId, reloadOne, onNotice]);

  const summaryProvider = useCallback(
    async () => dataSetChoices
      .filter((key) => !placedKeys.has(key))
      .map((key) => ({ keyName: key })),
    [dataSetChoices, placedKeys],
  );

  const emptyHint = loading
    ? null
    : specDatasets.length === 0
      ? `No data sets on the diagram yet.${!readOnly ? ' Use "Add" to place one.' : ''}`
      : totalPlaced === 0
        ? 'No DataSet files found in this workspace, so referenced nodes cannot be resolved.'
        : null;

  return (
    <>
      <DataLineageCanvas
        mode="edit"
        nodes={nodes}
        edges={edges}
        metadataByKey={metadataByKey}
        hostRef={hostRef}
        readOnly={readOnly}
        busy={relatedBusy}
        canAdd={dataSetChoices.length > 0}
        onAdd={() => setAddOpen(true)}
        onEdit={openEdit}
        onRemove={setRemoveTarget}
        onAddSources={(key, d) => addRelatedDatasets('sources', key, d)}
        onAddReceivers={(key, d) => addRelatedDatasets('receivers', key, d)}
        onAutoLayout={onAutoLayout}
        onNodeDragStop={onNodeDragStop}
        emptyHint={emptyHint}
      />

      {addOpen && (
        <DataSetKeyPickerModal
          summaryProvider={summaryProvider}
          onClose={() => setAddOpen(false)}
          onApply={addDataSet}
        />
      )}

      {removeTarget && (
        <Modal title="Remove data set" onClose={() => setRemoveTarget(null)}>
          <p>
            Remove <strong>{removeTarget}</strong> from this diagram?
          </p>
          <div className="btn-row">
            <button className="danger" autoFocus disabled={readOnly} onClick={confirmRemove}>Remove</button>
            <button type="button" onClick={() => setRemoveTarget(null)}>Cancel</button>
          </div>
        </Modal>
      )}

      {editTarget && (
        <Modal title={`kind: DataSet · ${editTarget}`} onClose={() => setEditTarget(null)} wide>
          <div className="btn-row er-edit-head">
            {!readOnly && dsSchema && (
              <button type="button" onClick={switchEditMode}>
                {editMode === 'form' ? 'Raw YAML' : 'Form view'}
              </button>
            )}
          </div>
          {editMode === 'form' && dsSchema ? (
            <FormEditor
              schema={dsSchema}
              value={editDoc || {}}
              onChange={setEditDoc}
              readOnly={readOnly}
              keyNameEditable={editKeyNameEditable && !readOnly}
              uniqueByField={uniqueByField}
              dataSetSummaryProvider={dataSetSummaryProvider}
              scriptSummaryProvider={scriptSummaryProvider}
              catalogProviders={catalogProviders}
            />
          ) : (
            <div className="field">
              <span className="label">YAML</span>
              <textarea
                className="yaml-area er-edit-yaml"
                spellCheck="false"
                rows={20}
                readOnly={readOnly}
                value={editYaml}
                onChange={(e) => setEditYaml(e.target.value)}
              />
            </div>
          )}
          <div className="btn-row">
            <button className="primary" disabled={editBusy} onClick={saveEdit}>Save</button>
            <button type="button" onClick={() => setEditTarget(null)}>Cancel</button>
          </div>
        </Modal>
      )}
    </>
  );
}
