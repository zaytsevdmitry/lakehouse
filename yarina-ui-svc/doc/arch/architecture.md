# Yarina UI — Frontend Architecture Review

> Commit-state audit of the React frontend located at
> `yarina-ui-svc/src/main/resources/frontend`.
>
> Scope: `index.html`, `public/`, `vite.config.js`, `package.json`, `test/`
> (Vitest setup), `src/` (JSX source, styles, API client, YAML tooling, hooks,
> component tests). Purpose: high-level
> understanding for the system architect and formulation of isolated feature
> tasks.
>
> Diagrams (PlantUML sources in `diagrams/`):

| Diagram | File |
|---|---|
| Component decomposition | `diagrams/overview.png` |
| Component placement & composition | `diagrams/placement.png` |
| Section switching logic | `diagrams/section-switching.png` |
| Data flow / API integration | `diagrams/data-flow.png` |
| State ownership | `diagrams/state-management.png` |

---

## 1. Architectural Approach & Patterns

The frontend is a **single-page application (SPA)** built with **React 18**,
bundled by **Vite**. The decomposition model is a **flat, component-based,
feature-oriented structure** — close in spirit to a lightweight Feature-Sliced
/ Layered pattern without formal enforcement:

- **Root / app layer** — `main.jsx` (entry, `createRoot`) and `App.jsx`
  (shell: header, section switcher, theme, shared state, deep-link init).
- **Feature sections** — one top-level component per UI domain
  (`ServicesSection`, `CatalogsSection`, `SchedulesSection`,
  `SparkJobsSection`, `VcsSection`, `ModellerSection`). Each section is
  self-contained: it owns its data fetching, its sub-views and its local
  state. The `ModellerSection` (the **Modelling** tab) manages a picker→
  editor→admin flow implemented by a dedicated group of components, but still
  reuses the shared session, CSRF and identity handling.
- **Shared infrastructure** — `api.js` (the only network-access point),
  `styles.css` (global styles + design tokens), `yaml.js` (schema-agnostic
  YAML read/write for configuration documents), `hooks/useResizableSplit.js`
  (shared drag-to-resize behaviour).
- **Sub-view / editor components** — smaller components inside a feature
  section (`LineageTab`, `RelationsTab`, `ModelTab`, `PipelineSection`,
  recursive `TreeNode`); the modeller group adds `WorkspacePicker`,
  `EditorView`, `AdminView`, `FormEditor`, `ErDiagramEditor`,
  `DataLineageDiagramEditor`, `DagEditor`, `Pickers`, `CodeEditor`, `Modal`.

Key code-organization rules that guided the implementation:

1. **One component = one file** in `src/components/`, named after the UI
   concept; tab/sub-view components live next to the section that owns them.
2. **Single source of truth for I/O** — all HTTP access goes through
   `api.js`; components never call `fetch` directly.
3. **Separation of concerns** — `api.js` (transport/auth/CSRF), components
   (render + interaction state), `styles.css` (presentation), `yaml.js`
   (YAML (de)serialization), `hooks/` (transient UI behaviour worth reusing).
   Business logic is deliberately *not* extracted into stores — it stays
   inside the sections and the modeller services behind the BFF.
4. **Lazy-mount, keep-alive sections** — sections are mounted on first use and
   kept alive afterwards (see §6): switching preserves per-section state.
5. **Props-down, state-up** — cross-section data flows top-down as props;
   there is no global store.
6. **URL-driven entry (deep links)** — `App.jsx` reads `section` and
   `workspace` query parameters once (module scope) and uses them as the
   initial section and, for the Modelling section, the workspace to auto-open.
   This enables the "open workspace in a new tab" workflow.

---

![Component decomposition](diagrams/overview.png)

---

## 2. Project & Repository Structure

```
src/main/resources/frontend
├── index.html              # HTML shell, <div id="root">, loads /src/main.jsx
├── package.json            # deps: react, react-dom, @xyflow/react,
│                           #       react-syntax-highlighter; dev: vite,
│                           #       vitest, jsdom, @testing-library/*;
│                           #       scripts: dev / build / preview / test
├── package-lock.json
├── vite.config.js          # dev server :5173, /api proxy -> :8091,
│                           # build outDir -> ../static (served by Spring Boot),
│                           # test block (jsdom, test/setup.js); see §7
├── public/                 # static assets copied verbatim to the build output
│                           #   (favicon.ico)
├── test
│   └── setup.js            # Vitest setup: jsdom polyfills required by
│                           #   React Flow (ResizeObserver, DOMMatrixReadOnly,
│                           #   pointer capture, offsetWidth/Height,
│                           #   getBoundingClientRect)
└── src
    ├── main.jsx            # entry: createRoot(...).render(<App/>)
    ├── App.jsx             # shell: header, section switcher (nav), main
    │                       #       area; global state (active/created sections,
    │                       #       theme, services, catalog, username, errors)
    │                       #       + deep-link init (section / workspace params)
    ├── api.js              # fetch wrappers (CSRF, 401 → login) + all REST calls,
    │                       #       incl. workspaceUrl() deep-link helper
    ├── yaml.js             # hand-rolled YAML (subset) reader/writer used by the
    │                       #       modeller editors
    ├── styles.css          # global CSS: tokens (CSS custom properties),
    │                       #       all component styles (~3.3k lines)
    ├── hooks
    │   ├── useResizableSplit.js   # shared drag-to-resize splitter behaviour
    │   └── useRefreshable.js      # refresh button state/lock helper
    └── components
        ├── ServicesSection.jsx    # service graph (React Flow) + status cards
        ├── CatalogsSection.jsx    # catalog tree (recursive TreeNode) + tabs
        │                          #   pane (dataset / states / columns /
        │                          #   constraints / lineage / model / relations);
        │                          #   pinned filter above scrollable tree
        ├── SchedulesSection.jsx   # schedule names + runs + PipelineSection
        ├── SparkJobsSection.jsx   # Spark submissions list + details + actions
        ├── VcsSection.jsx         # VCS sync log + object log (uses
        │                          #   hooks/useResizableSplit)
        ├── ModellerSection.jsx    # Modelling: workspace picker / editor / admin
        ├── WorkspacePicker.jsx    # per-domain branch tree, "my workspaces",
        │                          #   create branch modal; "Open" navigates
        │                          #   via workspaceUrl()
        ├── EditorView.jsx         # per-workspace file tree + editor pane
        │                          #   (the largest single component, ~1k lines)
        ├── AdminView.jsx          # admin content: all workspaces, cleanup TTL, logs
        ├── FormEditor.jsx         # schema-driven form renderer for config docs
        ├── ErDiagramEditor.jsx    # ER-diagram visual editing (React Flow)
        ├── DataLineageDiagramEditor.jsx  # modeller data-lineage adapter over
        │                          #   DataLineageCanvas (edit mode)
        ├── DataLineageCanvas.jsx  # shared React Flow data-lineage renderer:
        │                          #   toolbar (depth/auto-layout/fit/fullscreen),
        │                          #   selection panel + metrics/copy,
        │                          #   chain highlight, root/leaf styling,
        │                          #   Default/Aligned/Reverse layout
        ├── DagEditor.jsx          # generic DAG visual editing (React Flow)
        ├── Pickers.jsx            # reference pickers (data set / script / DS…)
        ├── CodeEditor.jsx         # lightweight code editor w/ syntax highlight
        ├── Modal.jsx              # shared modal shell
        ├── RefreshButton.jsx      # shared refresh control
        ├── PipelineSection.jsx    # schedule-instance DAG (acts + nested tasks)
        ├── LineageTab.jsx         # Catalog lineage adapter over
        │                          #   DataLineageCanvas (view mode, depth,
        │                          #   metadata preload/cache)
        ├── ModelTab.jsx           # model scripts w/ syntax highlighting
        ├── RelationsTab.jsx       # ER-diagram view (React Flow)
        └── __tests__/             # Vitest/RTL unit tests (catalog, modeller,
                                   #   lineage canvas, refresh) — see §7
```

Purpose of each folder/file:

- **`components/`** — feature sections and their sub-views; the only directory
  for UI components. The modeller group forms its own namespace
  (`ModellerSection` + `WorkspacePicker/EditorView/AdminView/FormEditor/
  ErDiagramEditor/DataLineageDiagramEditor/DagEditor/Pickers/CodeEditor/Modal`)
  plus a test folder `__tests__/` for it. No `context/`,
  `services/`, `utils/`, `types/` folders exist; equivalent logic lives inline
  in the components.
- **`hooks/`** — extracted reusable UI behaviour:
  `useResizableSplit` (drag-to-resize panes, `horizontal`/`vertical`) and
  `useRefreshable` (shared refresh/loading state guard used by refresh controls).
- **`yaml.js`** — dependency-free YAML subset parser/serializer built for
  yarina configuration documents (maps, lists, scalars, quoted strings,
  indent nesting, `|`/`|-`/`|+` block scalars). Comments are dropped; the
  backend re-validates every document with its own YAML parser.
- **`api.js`** — the backend integration layer (see §4).
- **`styles.css`** — a single global stylesheet; theming via CSS custom
  properties switched with the `data-theme` attribute (`light`/`dark`).
- **`App.jsx`** — orchestrator: tells the browser *which component is
  rendered where* (see §6).

---

## 3. State Management

**Technologies: native `useState` only.** There is **no** Redux Toolkit,
Zustand, MobX or React Context anywhere in the codebase. All state is local,
owned by the component that uses it.

Scopes and responsibilities:

- **Module / app-level** (`App.jsx`):
  - `services`, `catalogTree`, `username` — data loaded once at startup and
    passed down as props;
  - `catalogError`, `servicesError` — derived fetch failures;
  - `theme` — `light`/`dark`, read from `localStorage` key `yarina-theme`
    and written back on every change (a `useEffect` also sets
    `document.documentElement.dataset.theme`);
  - `activeSection`, `createdSections` — the placement/switching driver (see
    §6): which section is visible and which sections have been mounted;
  - `INITIAL_SECTION` / `INITIAL_WORKSPACE_ID` — read once from
    `location.search` (`?section=…&workspace=…`) and used to pre-activate the
    Modelling section and auto-open a workspace.
- **Section-level** — each `*Section` holds its own data, filters and UI
  flags:
  - `CatalogsSection` (`selectedNode`, `dataSet`, `activeTab`, …); the left
    catalog pane keeps the filter input fixed above a scrollable tree
    (`.catalog-tree-scroll`) so long trees do not move the filter out of view.
  - `SchedulesSection`, `SparkJobsSection`, `VcsSection` (listed in
    `state-management.puml`);
  - `ModellerSection` —   `profile` (from `/api/user`), `openWorkspace`,
    `adminTab`, `notice` (auto-expiring banner), `autoOpenResolved`;
  - `WorkspacePicker` — `domains`, `workspaces`, `loading`, `working`,
    `branchModal`;
  - `EditorView` — `schemas`, `tree`, `dirs`, `selected`, `selectedFolder`,
    `filter`, `yaml`, `doc`, `keyNameEditable`, `mode` (`form`|`yaml`),
    `dirty`, `busy`, modal flags, `pendingOpen` (unsaved-changes guard);
    `readOnly` is a UX hint derived from `profile.domains[<domain>].editor` for
    the domain of the currently selected file/folder (editable only with the
    `editor` capability on that domain).
- **Sub-view / tab-level** — `LineageTab`, `RelationsTab`, `ModelTab`,
  `PipelineSection`, `FormEditor`, `ErDiagramEditor`, `DataLineageDiagramEditor`,
  `DagEditor`
  (`SchemaService`'s per-kind schemas inflate `FormEditor`'s form model; the
  graph editors derive their node/edge lists from `doc`).
- **Data lineage canvas** — `DataLineageCanvas` is the shared React Flow renderer
  used by `LineageTab` (catalog, read-only) and `DataLineageDiagramEditor`
  (modeller, edit). It owns canvas UI state: selected node key, `upstream`/`downstream`
  depth, auto-layout mode (`default` / `aligned` / `reverse`), full-screen flag,
  and computed chain highlight (`upstream`/`downstream` BFS over visible edges).
  Node ids are normalized (`node:<key>` in catalog, `<key>` in modeller) so
  selection/fit/highlight work in both modes. The upper-left overlay panel is
  always visible: without selection it shows `Datasets: <N>`; with selection it
  shows full table name (`dataSource.databaseSchemaName.tableName`, fallback
  `keyName`) and `keyName` with copy actions plus metrics
  `In/Out/Chain` (`upstreamCount`, `downstreamCount`, unique ancestor+descendant
  chain count including selected).
- **Lineage metadata** — `LineageTab` preloads DataSet metadata for graph vertices
  via `fetchDataSet` + `Promise.allSettled`, deduping in-flight requests and
  caching results in a ref (`metadataCache`) for the component lifetime; selection
  also triggers metadata load. `DataLineageDiagramEditor` passes metadata from its
  own `dsByKey` map. Metadata is supplied as props (`metadataByKey`/
  `metadataLoadingByKey`) and is not written into node positions.
- **Diagram editors** — `ErDiagramEditor` and `DataLineageDiagramEditor`
  additionally own the loaded referenced DataSet documents and their dialog
  state: `dsByKey`/`dsByPath`, `loading`, `selectedKeyName`/`selectedNodeId`,
  `addOpen`, `relatedBusy` (a recursive lineage expansion is in flight),
  remove-confirmation target, edit-modal state (`editTarget`, `editYaml`,
  `editDoc`, `editMode` `form`|`yaml`, `editKeyNameEditable`, `editBusy`) and
  the full-screen flag `expanded` (`<-->`/`>-<` toggle). The data-lineage
  editor also derives `selectedIsDataset` from the diagram's `spec.datasets`
  to enable the `Add sources`/`Add receivers` actions only for placed nodes.
- **Tool-managed** — `@xyflow/react` (React Flow) keeps its own internal
  store (viewport, node selection, drag state); nodes/edges themselves are
  owned by the section and synced into the flow via props.

Cross-section communication happens exclusively **top-down through props**
and **bottom-up through the single shared shell** (`App.jsx`). Example:
`ModellerSection` passes `profile`, `workspace` and `onNotice` down to
`WorkspacePicker`/`EditorView`; `EditorView` passes `doc` and `onDocChange`
(`onChange` for the data-lineage editor) into
`FormEditor`/`ErDiagramEditor`/`DataLineageDiagramEditor`.

![State ownership](diagrams/state-management.png)

---

## 4. Data Flow & API Integration

**Network library: native Fetch API** (no Axios, no RTK Query, no React
Query). All calls are centralized in `src/api.js`, which exports two wrappers:

- `apiFetch(url, options)` — the original wrapper; for every non-safe method
  (`POST/PUT/PATCH/DELETE`) it reads the CSRF token from the `XSRF-TOKEN`
  cookie and adds the `X-XSRF-TOKEN` header.
- `api(path, { method, body })` — the JSON wrapper used by the modeller
  (`WorkspacePicker`, `EditorView`, `AdminView`). It sets
  `Content-Type: application/json`, attaches the CSRF header for
  state-changing verbs, returns `null` for `204`, normalizes server `error`
  payloads and — on any `401` — redirects the browser to the Keycloak login
  entry point.

**Authentication / token handling.** The UI does not deal with JWT tokens
directly. Authentication is handled server-side by the Spring Boot **BFF**
(`yarina-ui-svc`):

- The browser authenticates against **Keycloak** via the OAuth2
  authorization-code flow; on success Spring Security issues a `JSESSIONID`
  session cookie (`HttpOnly`).
- The app runs under the same origin as the BFF, so requests are same-origin
  with credentials sent implicitly.
- **CSRF**: Spring exposes the token in the `XSRF-TOKEN` cookie. Both
  wrappers add the `X-XSRF-TOKEN` header for non-safe verbs.
- **RBAC**: access is **domain-driven**. Keycloak realm roles carry a domain
  prefix — `<domain>:<ROLE>` with `ROLE` in `VIEWER / EDITOR / CONTROL`
  (`VIEWER` is implied by the other two; `EDITOR` and `CONTROL` are orthogonal:
  `EDITOR` does not allow stopping tasks, `CONTROL` does not allow editing). The
  domain is a case-insensitive identifier canonicalized to lower case on both
  sides (role parsing and configuration keys). A global, non-domain
  `WORKSPACE_ADMIN` role governs the workspace-admin endpoints. `GET /api/user`
  returns the per-domain **capabilities** map
  `domains: {<domain>: {viewer, editor, control}}`; the frontend uses it only to
  reflect rights (e.g. the Modeller read-only hint), while the backend stays the
  single enforcement point and answers `403` on any denied mutation. Because
  capabilities are explicit flags, holding both `<domain>:CONTROL` and
  `<domain>:EDITOR` keeps both rights — roles open capabilities and never mask
  each other.

**Deep linking.** `workspaceUrl(workspaceId)` in `api.js` builds
`?section=modeller&workspace=<id>` on the current path. Workspace picker uses
it both as an `<a target="_blank">` (existing workspaces) and, after a
synchronous `window.open('', '_blank')` (pop-up-safe), as the `location` of
the new tab once `POST /api/vcs/workspace` returns the created workspace.

**Integration layer.** `api.js` also exports typed convenience functions, one
per endpoint — e.g. `fetchCatalogTree`, `fetchDataSet`, `fetchLineage`,
`fetchSchedules`, `fetchScheduleInstanceDAG`, `fetchSparkSubmissions`,
`fetchVcsSyncLogs`, `logout`, … Each performs the request against the BFF,
checks `response.ok`, and returns parsed JSON/text or throws an `Error` that
sections render in `.error-box` blocks.

**How components fetch data.** Sections call the API functions inside
`useEffect`/event handlers and store results with `useState`:
- **Mount-time fetch** — `App.jsx` loads catalog/services/user; `EditorView`
  loads `/api/schema` + workspace tree/dirs; `WorkspacePicker` loads the
  per-domain branches + workspaces; the diagram editors (`ErDiagramEditor`,
  `DataLineageDiagramEditor`) load the referenced DataSet documents on mount
  (`GET /api/workspaces/{id}/files/**`) to build their nodes.
- **User-triggered fetch** — stateless *load* functions bound to buttons
  (dates, filters), e.g. states, schedules, submissions, VCS logs.
- **Drill-down fetch** — selecting a tree node or table row triggers a fetch
  for the detail payload (`fetchDataSet`, `fetchSparkProperties`,
  `fetchScheduleInstanceDAG`, `GET /api/workspaces/{id}/files/**`).
- **In-place DataSet editing** — both diagram editors' **Edit** action opens a
  modal (`kind: DataSet · <key>`) that re-fetches the referenced file, edits it
  via `FormEditor` or a raw-YAML textarea, and **PUTs** the document back
  (`api(path, { method: 'PUT', body: { path, yaml, keyName } })`), after which
  the node is refreshed from the server (`reloadOne`).
- **Recursive lineage expansion** — `DataLineageDiagramEditor`'s
  `Add sources`/`Add receivers` actions call
  `GET /api/workspaces/{id}/lineage/sources?keyName=…&depth=…` or
  `.../lineage/receivers?keyName=…&depth=…` for the selected node. The BFF walks
  the workspace's DataSet `sources` declarations with depth-limited traversal
  (DFS for sources, BFS for receivers), drops duplicates/cycles, filters
  documents by domain visibility and returns a flat `FileContentResponse[]`.
  The editor parses the returned YAML, merges the documents into `dsByKey`, and
  calls `onChange(addLineageDatasets(doc, keys, distributeLineagePositions(...)))`;
  sources are laid out in a column left of the selected node and receivers in a
  column to its right, centered vertically.
- **Catalog lineage (read-only)** — `LineageTab` loads graph edges via
  `fetchLineage(keyName, { upstreamDepth, downstreamDepth })` (`GET /api/catalog/dataset/{key}/lineage?upstreamDepth=…&downstreamDepth=…`).
  After the graph loads, it preloads DataSet metadata for visible vertices with
  `fetchDataSet` (`Promise.allSettled`, component-level cache + in-flight dedup)
  so the shared canvas can render full table names and the selection panel.

**Dev-mode proxying.** `vite.config.js` proxies `/api` → `http://localhost:8091`
so the dev server talks to the BFF exactly like production.

![Data flow](diagrams/data-flow.png)

Backend endpoints consumed (all relative, proxied by the BFF):

| Area | api.js function | Endpoint |
|---|---|---|
| Catalog | `fetchCatalogTree` | `GET /api/catalog/tree` |
| Catalog | `fetchDataSet` / `fetchDataSource` | `GET /api/catalog/dataset/{key}` / `.../datasource/{key}` |
| Catalog | `fetchLineage` | `GET /api/catalog/dataset/{key}/lineage?upstreamDepth=&downstreamDepth=` (depth optional) |
| Catalog | `fetchConstraints`, `fetchScript`, `fetchDataSetModelScript` | `GET /api/catalog/...` |
| Catalog | `fetchStates` | `POST /api/states` |
| Schedules | `fetchSchedules`, `fetchScheduleHeaders`, `fetchScheduleInstanceDAG` | `/api/schedules*` |
| Services | `fetchServices`, `fetchServiceEdges`, `fetchServiceVertices` | `/api/services*` |
| Spark | `fetchSparkSubmissions`, `createSparkSubmission`, `fetchSparkStatus`, `killSparkSubmission`, `killAllSparkSubmissions`, `clearSparkCompleted`, `fetchSparkProperties` | `/api/spark-proxy/*` |
| VCS | `fetchVcsSyncLogs`, `fetchVcsObjectLogs` | `/api/vcs/logs`, `/api/vcs/objects` (both filterable by `domainKeyName`) |
| User | `fetchCurrentUser`, `logout` | `GET /api/user`, `POST /logout` |
| Modeller | `api()` calls in `WorkspacePicker` / `EditorView` / `DataLineageDiagramEditor` / `AdminView` | `GET /api/vcs/workspaces`, `/api/vcs/branches`, `GET/POST/DELETE /api/vcs/workspace[/{id}]`, `POST /api/vcs/branch`, `POST /api/vcs/review/{id}`, `POST /api/vcs/workspace/{id}/restore`, `GET /api/schema[/{kind}]`, `/api/workspaces/{id}/tree|dirs|files`, `GET /api/workspaces/{id}/lineage/sources?keyName=…&depth=…`, `GET /api/workspaces/{id}/lineage/receivers?keyName=…&depth=…`, `POST /api/workspaces/{id}/files(rename|move)`, `POST /api/workspaces/{id}/dirs(move)`, `/api/workspace/admin/workspaces`, `/api/workspace/admin/settings/cleanup-ttl-hours`, `/api/workspace/admin/sync-logs` |

---

## 5. Component Layer & Styling

**Component library / design system: none. Custom components + plain CSS.**
There is no Ant Design / Material UI / Tailwind / styled-components / CSS
Modules. Reusability is a simple **component decomposition**:

- **Feature sections** (`*Section`) — each is a self-contained page-level
  unit rendered inside the shell's `main` area.
- **Tab components** (`.tabs` / `.tab-list` / `.tab` / `.tab-content`) — the
  shared in-page navigation pattern (used in Catalog, Model, VCS and the
  Modeller's `My workspaces / Admin` switch).
- **Generic presentational helpers** defined in-module and reused locally:
  `Field`, `ServicePropertiesTable`, `DescriptionList`, `StatesTab`,
  `ColumnsTab`, `ConstraintsTab`, `TreeNode` (recursive tree rendering).
- **Modeller primitives** — the modeller has its own reusable building
  blocks:
  - `Modal` — shared dialog shell (branch creation, confirmations, review).
  - `CodeEditor` — lightweight editor with line numbers, syntax highlighting
    and a keyword/Jinja completion model (no third-party editor).
  - `Pickers` — reference pickers (data set key, script key, namespace,
    data source / task / service-group / driver) backed by providers that
    *read the workspace documents themselves*.
  - `FormEditor` — a **schema-driven renderer**: every configuration kind is
    described by a `KindSchema` (`GET /api/schema`) and `FormEditor` renders
    scalar fields, lists/objects, code (`code` type), and named-item pickers
    from that schema, producing/updating the same `doc` object.
  - `ErDiagramEditor` / `DataLineageCanvas` / `DataLineageDiagramEditor` /
    `DagEditor` — graph editors built on React Flow that translate documents
    to/from nodes+edges. `DataLineageCanvas` is the shared data-lineage renderer
    (used by Catalog `LineageTab` and modeller `DataLineageDiagramEditor`) and
    provides: depth select (`Depth`, `1`/`2`/`3`/`All`, default `1`, shared for
    upstream and downstream),
    `Auto layout` (`Default`, `Aligned (Left-to-Right)`, `Reverse (Right-to-Left)`),
    `Fit view`, optional full-screen toggle, an always-visible upper-left
    selection/info panel (datasets count or selected table/key/copy/metrics),
    chain highlighting (upstream/downstream BFS, dimming non-chain nodes/edges),
    and root/leaf coloring by in/out degree. `DataLineageDiagramEditor` adds
    edit actions on top (`Add`/`Edit`/`Remove`, `Add sources`/`Add receivers`
    with selected depth) plus picker/confirm/edit modals; `Add sources`/`Add receivers`
    append related datasets left/right of the selected node using fixed layout
    metrics (`NODE_WIDTH=220`, `NODE_HEIGHT=110`, `NODE_GAP_X=90`, `NODE_GAP_Y=36`).
    `ErDiagramEditor` keeps its own on-canvas toolbar/edit modals; `DagEditor`
    is a generic node/edge editor driven by `nodeField`/`edgeField` props.
- **Graph/diagram views** — use **React Flow (`@xyflow/react` v12)** with
  custom node types:
  - `ServiceNode` (ServicesSection) — status-colored `UP`/`DOWN` node;
  - `PipelineActNode` / `PipelineTaskNode` (PipelineSection) — activity
    containers with nested task tiles (`parentId` + `extent: 'parent'`);
  - `LineageNode` (`DataLineageCanvas`) — shared catalog/modeller lineage node:
    full table name + optional `keyName`, selection/root/leaf/missing/center
    accents, four handles (left/right, each source+target) for both layout
    directions.
  - `EntityNode` (RelationsTab) — ER entity card with columns and handles on
    all four sides.
  - `ErDiagramEditor`/`DataLineageCanvas`/`DagEditor` reuse flow nodes with
    entity/edge handles for visual editing of ER, data-lineage and DAG
    documents.

**Styling approach: global `styles.css` (~3.3k lines).** Layout is driven by CSS
flex/grid utility classes and a consistent set of component classes; the
modeller styles are namespaced by `.modeller`, `.editor`, `.picker`, `.tabs`,
`.banner`, `.lineage-*`, `.er-*`, `.diagram-expand` etc. Theming is done
exclusively through **CSS custom properties**
(tokens): `--bg`, `--panel`, `--border`, `--text`, `--muted`, `--accent`,
`--up`, `--down`, ... Two palettes are declared under `:root[data-theme='light']`
and `:root[data-theme='dark']`; the `data-theme` attribute is toggled by
`App.jsx`.

---

## 6. Routing & Navigation

### 6.1 Overview

**There is no URL-based router (no React Router).** Navigation is pure
component state, complemented by a URL-entry deep link. The app is a single
page with one interactive feature visible at a time, switched by a top
navigation bar. Three complementary mechanisms implement navigation:

1. **Section switcher** — the navigation bar in `App.jsx` decides *which
   feature section is placed in the main area* (component placement).
2. **In-section tab state** — `activeTab` in each section decides *which
   sub-view* (tab) is placed inside the section body.
3. **Deep link on load** — `?section=…&workspace=…` query parameters define
   the initial section and (for `section=modeller`) the workspace to auto-open.

### 6.2 Component placement logic

The shell (`App.jsx`) defines a fixed vertical composition:

```
<div class="app">                        <!-- full-width page -->
  <header class="app-header">
    <h1>Yarina</h1>
    <div class="header-actions">   user label · Switch user · theme toggle
  <nav class="section-switcher">   Services | Catalog | Schedules | SparkJobs | VCS | Modelling
  <main class="app-main">          one section-pane per feature (see below)
```

Inside `main`, the placed sections are:

| Placement key | Button | Rendered component |
|---|---|---|
| `services` | Services | `ServicesSection` (graph + status cards) |
| `catalog` | Catalog | `CatalogsSection` (tree + tabs pane) |
| `schedules` | Schedules | `SchedulesSection` (names + runs + `PipelineSection`) |
| `sparkjobs` | SparkJobs | `SparkJobsSection` (table + details pane) |
| `vcs` | VCS | `VcsSection` (log / objects tabs) |
| `modeller` | Modelling | `ModellerSection` (picker → editor / admin) |

Each placement key renders as:

```jsx
{createdSections.has(key) && (
  <div className="section-pane" hidden={activeSection !== key}>
    <Section .../>
  </div>
)}
```

Composition rules:

- **Deep-link init**: `INITIAL_SECTION`/`INITIAL_WORKSPACE_ID` are read from
  `location.search`; `activeSection`/`createdSections` start from
  `INITIAL_SECTION`, and `ModellerSection` receives `initialWorkspaceId` to
  auto-open.
- **Lazy mount**: a section is mounted only after its navigation button has
  been clicked at least once (`createdSections` guards the render).
  `services` is pre-mounted because it is the initial section.
- **Keep-alive**: a mounted section is *never unmounted*. Switching hides it
  with the HTML `hidden` attribute. Per-section `useState` data (filters,
  selection, loaded tables) therefore survives navigation.
- **Nested placement**: inside sections the same two-column + splitter
  pattern (`catalogs-layout`, `catalog-pane`, `catalog-splitter`) is reused
  to place two panels side-by-side (tree ↔ tabs, names ↔ runs, table ↔
  details, graph ↔ details, log ↔ objects). Splitters are draggable and
  resize panels via the `%` width/height; the `PipelineSection` in Schedules
  is rendered *below* the layout, not in a tab. The modeller `EditorView`
  uses an `aside.sidebar` (file tree) + `section.main` (editor) split; the
  pane divider is handled by `hooks/useResizableSplit`. The sidebar is
  `min-height: 0; overflow: hidden`, while `.modeller .tree` is the scrolling
  flex child (`flex: 1 1 auto; min-height: 0; overflow: auto`). Its
  `.tree-inner` wrapper is sized `width: max-content; min-width: 100%`, and
  folder/file names no longer ellipsize, so deep or long paths scroll
  horizontally while the tree scrolls vertically without widening the editor
  pane.

![Component placement](diagrams/placement.png)

### 6.3 Switching between sections

State kept in `App.jsx`:

- `activeSection` — the placement key of the visible section
  (initial value `INITIAL_SECTION || 'services'`);
- `createdSections` — `Set` of placement keys that have been mounted
  (initial `new Set([INITIAL_SECTION || 'services'])`).

The single transition function is `activateSection(section)`:

```js
const activateSection = (section) => {
  setActiveSection(section);
  setCreatedSections((current) =>
    current.has(section) ? current : new Set([...current, section])
  );
};
```

Behaviour:

1. Clicking a nav button calls `activateSection(key)`.
2. `activeSection` is set → all `section-pane` divs recompute their `hidden`
   attribute; only the pane matching the key becomes visible.
3. The key is added to `createdSections` if absent → the pane (and its
   component) receives its first mount, preserving the lazy-mount invariant.
4. Any previously mounted pane stays mounted but hidden → its interactive
   state is retained when switching back.

![Section switching](diagrams/section-switching.png)

### 6.4 In-section navigation

Inside sections, `activeTab` (`useState`) drives the same reveal/hide pattern
with `props`/state instead of `hidden`:

- **CatalogsSection** — `TableTabs` switches among Dataset / States / Columns
  / Constraints / Lineage / Model / Relations; the tree selection resets
  `activeTab` to `'dataset'`. The left filter is pinned above the scrollable
  tree so it stays visible while browsing long catalogs.
- **ModelTab** — vertical tab rail toggles Scripts / Complete.
- **VcsSection** — VCSLog / VCSObjectsSearch tabs.
- **ModellerSection** — the `tabbed` header with My workspaces / Admin is
  rendered only when `profile.roles` contains the global `WORKSPACE_ADMIN`
  role; they render `WorkspacePicker` and `AdminView` respectively. Users
  without that role go straight to `WorkspacePicker`, so the client never
  offers an admin surface the BFF would reject.
- **WorkspacePicker → EditorView** — the modifier flow is *state driven*
  (`openWorkspace` in `ModellerSection`): the workspace picker "Open" action
  navigates into the editor for the selected `(domain, branch)` set (either in the same tab via
  `onOpen`, or in a new tab via `workspaceUrl()`). `EditorView` sub-navigates
  with `selected`/`mode` (`form`↔`yaml`) and its modal flags.
- **DataSourcePanel** — DataSource / Service tabs.

### 6.5 "Protected routes"

There are no client-side guards. Access protection is entirely **server-side
in the BFF** (Spring Security): unauthenticated requests are redirected to
the Keycloak login and the session cookie gates every `/api` call. The
frontend just renders the auth state it sees (username label, `logout`).
Logout is a full-page `POST /logout`: Spring Security invalidates the local
BFF session and redirects the browser through `SecurityConfig`'s
`LogoutSuccessHandler` to Keycloak's `end_session_endpoint` with
`id_token_hint` and the registered `post_logout_redirect_uri`; the endpoint is
configured by `yarina.security.keycloak.end-session-uri` (derived from
`KEYCLOAK_ISSUER_URI` by default) and falls back to a local logout when empty
(e.g. in tests). The BFF enforces domain-driven RBAC: mutations require
`EDITOR` (config/repo changes) or `CONTROL` (task stop) for the domain of the
entity, `/api/workspace/admin/**` requires the global `WORKSPACE_ADMIN` role,
and the recursive lineage reads require `VIEWER`/`EDITOR`/`CONTROL` for the
target domain while filtering discovered documents by domain visibility; the
modeller additionally enforces per-user workspace ownership (`workspace.own`).
The editor's `readOnly` hint is driven by the domain of the selected file, not
by a global role.

---

## 7. Build & Configuration Tools

| Concern | Tool / config |
|---|---|
| Bundler / dev server | **Vite 6** (`vite.config.js`) |
| React plugin | **@vitejs/plugin-react** |
| Build output | `build.outDir = '../static'`, `emptyOutDir: true` → produced static bundle is served by Spring Boot from classpath `static/` |
| Static assets | `public/` → copied into `static/` (e.g. `favicon.ico`) |
| Dev proxy | `/api` → `http://localhost:8091` (`server.proxy`) |
| Module format / target | ESM (`"type": "module"`), Vite default targets |
| Language | **JavaScript (JSX)** — no TypeScript |
| Linting / formatting | **None configured** (no ESLint, no Prettier, no `lint` script) |
| Tests | **Vitest 3 + React Testing Library** (jsdom): `npm test` runs `vitest run`; configured in the `test` block of `vite.config.js` (`globals`, `environment: 'jsdom'`, `setupFiles: ['./test/setup.js']`, `include: src/**/*.test.{js,jsx}`). The suite covers the modeller and catalog UI, including `DataLineageCanvas` (selection panel/metrics, root/leaf, chain highlight, Default/Aligned/Reverse layout), `DataLineageDiagramEditor` (graph translation, position persistence, add/edit/remove, depth-aware sources/receivers expansion), `CatalogDiagramTabs`/`LineageTab` integration (depth, metadata preload, layout modes), `CatalogsSection` (tree filter + pinned filter layout), `FormEditor`, `EditorView`, `WorkspacePicker`, and refresh controls. `test/setup.js` polyfills the browser APIs React Flow needs in jsdom (ResizeObserver, `DOMMatrixReadOnly`, pointer capture, `getBoundingClientRect`, `offsetWidth/Height`). |
| Package manager | npm (`package.json` + `package-lock.json`) |

Scripts: `dev` (`vite`), `build` (`vite build`), `preview` (`vite preview`),
`test` (`vitest run`).

Notable runtime dependencies:

- `react` / `react-dom` `^18.3.1`;
- `@xyflow/react` `^12.11.2` — React Flow: flow graphs in Services (graph),
  Schedules (pipeline DAG), Catalog (lineage, relations) and the modeller's
  ER/DAG editors;
- `react-syntax-highlighter` `^16.1.1` — PrismLight syntax highlighting for
  SQL / Scala / Python / R / Go / Java model scripts.

Notable *non*-dependencies: the modeller's YAML handling (`yaml.js`) is
hand-rolled on purpose — no `js-yaml` dependency, and the code editor
(`CodeEditor.jsx`) is a custom implementation (no `react-codemirror` /
`monaco`).

Development/test dependencies: `vitest`, `jsdom`, `@testing-library/react`,
`@testing-library/jest-dom` (all scoped to the `test` toolchain of §7); no
TypeScript or linting tooling is present.

---

## 8. Architectural Recommendations (Technical Debt)

Priorities for refactoring before the application scales:

1. **Hand-rolled YAML subset (`yaml.js`).** The parser covers maps, lists,
   scalars, `|`-blocks — but drops comments/anchors by design and cannot
   round-trip arbitrary documents. The backend re-validates everything, so the
   risk is bounded, but a real `js-yaml` (or a backend round-trip endpoint)
   would make the editor lossless and future-proof.
2. **Automated verification is still partial.** A Vitest + React Testing Library
   suite covers the shared lineage canvas/modeller lineage adapters, catalog
   lineage tabs/section behavior, form/editor/workspace-picker flows, and
   refresh controls. The rest of the app — `ErDiagramEditor`, `DagEditor`,
   Services/Schedules/Spark/VCS sections, the section switcher, and full
   save/review flows — still has limited or no automated coverage; there is also
   no lint and no type check. Minimum viable step: add ESLint + extend the RTL
   suite to remaining editors/sections and save/restore flows; later a
   Playwright suite for the section switcher and the full editor workflow.
3. **No TypeScript.** All state flows through dynamic JS objects and props
   (`doc` from `parseYaml`, `KindSchema.fields`, `profile`, `WorkspaceResponse`)
   whose shapes are only documented implicitly. Typing `api.js` responses,
   the modeller DTOs and section props would prevent a whole class of
   "undefined is not a function" regressions.
4. **Single monolithic `styles.css` (~3.3k lines).** Global className coupling
   makes isolated feature work risky: shared tokens are good, but section
   styles should be co-located (CSS Modules or scoped files) so a change in
   one feature cannot silently break another — with four canvas surfaces in
   the modeller (form, ER, data-lineage, DAG) this becomes concrete.
5. **No formal state, routing or data-fetching layer.** The keep-alive +
   `hidden` switcher (plus the `section`/`workspace` deep links) is simple
   today, but as sections grow: (a) introduce `@tanstack/react-query` (or
   similar) to dedupe/centralize the manual `fetch`-then-`setState` flows and
   loading/error handling; (b) consider React Router with URL-driven tabs and
   the workspace id in the path to make the new-tab workspace workflow
   bookmarkable and back/forward-safe; (c) extract cross-section state into a
   context/selector store only when the coupling becomes bidirectional and
   reusable beyond `App`.
6. **Layout & graph-layout logic still duplicated.** `hooks/useResizableSplit`
   now covers the VCS and modeller UIs, but `CatalogsSection`,
   `SchedulesSection`, `SparkJobsSection` and `PipelineSection` still
   re-implement the splitter inline. Data-lineage layout is now centralized in
   `DataLineageCanvas` (`Default`/`Aligned`/`Reverse`), but layered/graph layout
   algorithms still exist separately in `ServicesSection`, `PipelineSection`
   (`computeLayers`) and modeller `DagEditor`/`ErDiagramEditor` — unify where
   semantics match into a shared graph-layout utility.
7. **Mixed imperatives inside components.** `FormEditor` (~1.3k lines) and
   `EditorView` (~1k lines) mix data fetching, complex forms, graph building
   and dialogs in one file. Splitting each into *container/hook + view +
   schema/DAG-transform* modules would match the FSD/layer intent of §1 and
   make the files unit-testable.
8. **No caching of heavy catalog/graph data.** Every dataset selection
   re-fetches the dataset and (in `RelationsTab`) its neighbors;
   schedules/pipeline re-fetch per run selection; `EditorView` builds its
   picker providers by re-reading workspace documents per open. `LineageTab`
   keeps only a component-level metadata cache for the current canvas session.
   Each `Add sources`/`Add receivers` click also invokes a backend lineage
   endpoint that re-scans and re-parses every YAML file in the workspace before
   the frontend re-fetches the discovered documents, so expansion cost grows
   with workspace size. A small keyed cache in the API layer (and an index/cache
   inside `EditorService` for lineage scans) would cut repeated network and
   parse chatter.
9. **Error handling is per-component and duplicated.** `api()` normalizes the
   modeller errors, but the other sections repeat `response.ok` checks +
   `.error-box` rendering. Centralize error mapping in `api.js` and render via
   a small `FetchState`/error-boundary pattern.
10. **RBAC is still partly coarse.** `SecurityConfig` gates the admin surface by
    the global `WORKSPACE_ADMIN` role while the domain checks (`EDITOR`/
    `CONTROL`) live in the services; the Spark kill gate is coarse — it accepts
    `CONTROL` in *any* domain because submissions carry no domain yet (see
    §9.4). Thread the domain through Spark submissions so the check becomes
    per-task-domain.
11. **Accessibility gaps.** Icon-only tab buttons, color-only status badges
    and the modeller's drag-and-drop tree rely mainly on color/outline; add
    `aria-*`/keyboard support, semantic `nav`/`tablist`, and focus management
    for the switcher and editor.

---

## 9. Data Access Model (RBAC)

### 9.1 Roles and where permissions come from

The frontend has **no permission model of its own**. Authorization is decided
server-side in the BFF (`yarina-ui-svc`), Keycloak is the identity provider, and
the SPA only *reflects* the decision it is handed.

- **Keycloak realm roles (domain-driven).** Access is carried by realm roles of
  the form **`<domain>:<ROLE>`** (e.g. `finance:EDITOR`, `marketing:CONTROL`,
  `hr:VIEWER`). The domain is a case-insensitive identifier canonicalized to
  lower case at every boundary (`ModellerRoleSupport.canonicalDomain`) — so
  `Analytics:EDITOR` and `analytics:EDITOR` mean the same domain, and configured
  domain keys are normalized the same way (two configured domains colliding
  case-insensitively fail the startup fast). `ROLE` is one of `VIEWER`, `EDITOR`,
  `CONTROL` and is matched case-insensitively. `VIEWER` is **implied** by the
  other two, and `EDITOR`/`CONTROL` are orthogonal: `EDITOR` allows config/repo
  changes but **not** stopping tasks, `CONTROL` allows stopping tasks but **not**
  editing. A global, non-domain role `WORKSPACE_ADMIN` (no colon) is kept out of
  the domain map and governs the workspace-admin endpoints only.
- **Claim mapping.** Roles reach the BFF in the JWT / OIDC claims
  (`realm_access.roles`, with `roles` and `resource_access.<client>.roles`
  fallbacks) and are mapped to Spring authorities, while the (legacy) hierarchy
  is declared by the `RoleHierarchy` bean (`SecurityConfig.roleHierarchy`).
- **The `/api/user` endpoint.** The SPA never parses the JWT. It calls
  `GET /api/user` (`UserController`) and receives the profile
  `{username, name, email, roles[], domains:{<domain>:{viewer, editor, control}}}`.
  The `domains` map exposes the orthogonal capabilities of each domain's role
  set as explicit booleans (`UserContext.domainCapabilities`) — never a lossy
  single label. A user holding both `finance:EDITOR` and `finance:CONTROL` gets
  `{viewer:true, editor:true, control:true}` for that domain, so roles **open**
  capabilities and never mask each other. The SPA uses `domains` **only to
  reflect rights** (e.g. the Modeller read-only hint) — never to decide access.
- **The session cookie.** Every `/api/**` call is same-origin and rides on the
  `JSESSIONID` session established by the OAuth2 authorization-code login; the
  SPA never sends a `Bearer` token (see §4).

Inside the modeller the frontend adds one more dimension on top of the role:
**ownership**. `WorkspaceResponse.own` tells whether the current user owns the
opened workspace; ownership is enforced by the backend (a non-owner gets `403`),
and it no longer drives the editor's `readOnly` — that is derived per-domain from
the `EDITOR` role (see §9.3).

### 9.2 Role capability matrix

Roles are per **domain** (`<domain>:<ROLE>`), plus the global `WORKSPACE_ADMIN`.

| Role | Backend (enforced) | Frontend (reflected) |
|---|---|---|
| No role / anonymous | `/api/**` (except the whitelist) → `401`, browser navigation → Keycloak login | No SPA access; `api()` redirects to `/oauth2/authorization/keycloak` on `401` |
| `VIEWER` on a domain | Read that domain's datasets/schedules/VCS logs (BFF filters by domain); open a workspace for reading; recursively resolve lineage inside a workspace (results still filtered by visible domains); delete own workspace | Monitoring tabs show only the allowed domains (empty list otherwise); Modeller editor is read-only for that domain |
| `EDITOR` on a domain | + create/edit/rename/move/delete files & dirs, create branch, submit review, restore — for that domain | + "New branch", file/folder CRUD, drag-and-drop, **Submit review** (editor is editable for that domain) |
| `CONTROL` on a domain | + stop/kill Spark submissions | Stop/kill buttons are always shown; a missing `CONTROL` surfaces the backend `403` as an error |
| `WORKSPACE_ADMIN` (global, non-domain) | + everything under `/api/workspace/admin/**` | Admin tab content (`AdminView`): all workspaces, force-delete, cleanup TTL, sync logs |

The monitoring sections (Services, Catalog, Schedules, SparkJobs, VCS) are
**filtered by domain on the backend**: the BFF intersects the user's domains with
the configured ones (`DomainAccess.allowedDomains`) and drops rows whose
`domainKeyName` is not allowed; when nothing remains the response is a valid
empty array (`[]`). The UI renders the empty tables and never filters by itself.

**Audit.** Mutations (Spark task stop, workspace creation/deletion, VCS
synchronisation, config review/save) are logged in the audit system **under the
real Keycloak `username`** of the authenticated user. Writing audit records under
the technical name `system` for user-initiated actions is **forbidden**.

### 9.3 Where access decisions are made in the code

There is **no client-side router and therefore no route guard** (§6); access is
enforced at the API/service boundary and merely *reflected* by conditional
rendering.

- **API-level enforcement.** `SecurityConfig.securityFilterChain` keeps only the
  whitelist public and gates the administrative surface: `/api/workspace/admin/**`
  → `hasRole('WORKSPACE_ADMIN')`; everything else → `authenticated()`.
- **Domain / ownership enforcement (authoritative).** The domain checks live in
  the services and throw `ForbiddenException` (mapped to `403` by the global
  exception handler):
  - `EditorService.requireEditor(...)` on every file/dir mutation;
  - `EditorService.requireViewer(...)` on `lineageSources`/`lineageReceivers`
    for the selected data set's domain; each discovered document is then
    checked with `canView(...)` and omitted when its domain is not visible;
  - `VcsService.requireDomainRole(...)` on `openWorkspace` (`VIEWER`/`EDITOR`/
    `CONTROL`), `restore` and `createBranch` (`EDITOR`);
  - `ReviewService.submit(...)` requires `EDITOR` for **every** selected domain;
  - `SparkProxyController.requireControl(...)` on `kill`/`killall`;
  - `AdminWorkspaceService.requireWorkspaceAdmin(...)` on the admin service
    methods (defence in depth on top of `SecurityConfig`);
  - workspace **ownership** is re-checked on every modeller call (`workspace.own`).
  The frontend cannot bypass these rules — its rendering is cosmetic.
- **Server-side filtering.** `CatalogService`, `ScheduleService` and
  `VcsLogService` call `DomainAccess.allowedDomains(...)` (which logs a `WARN`
  for a user domain that is not configured and ignores it) and filter the
  downstream lists by `domainKeyName`; an all-filtered result becomes `[]`.
- **401 handoff.** `api()` in `api.js` turns any `401` into
  `redirectToLogin()` → `/oauth2/authorization/keycloak`; this is the only
  "guard"-like redirect in the SPA.
- **Conditional rendering (reflection only).** The profile drives a few
  *hints*, never access:
  - `ModellerSection` renders the `My workspaces / Admin` tab header only when
    `profile.roles` contains `WORKSPACE_ADMIN`; other users see
    `WorkspacePicker` directly and never open an admin surface
    (`ModellerSection.jsx`).
  - `WorkspacePicker` disables the **New branch** button unless the user has the
    `editor` capability in at least one domain (`WorkspacePicker.jsx`).
  - `EditorView` derives `readOnly` from the domain of the currently selected
    file/folder (`profile.domains[<domain>].editor`); it no longer
    depends on `workspace.own` (`EditorView.jsx`). `FormEditor`, `CodeEditor`,
    `ErDiagramEditor`, `DataLineageDiagramEditor` and `DagEditor` receive that
    hint, but the save/review actions stay visible — a denied mutation returns
    the backend error.
- **Error surfacing.** A `403` from an ownership/role check surfaces through
  `api()` as an `Error` (rendered in a `.banner`/`.error-box`), not as a hidden
  control.

In short: the JWT carries `<domain>:<ROLE>` roles plus the global
`WORKSPACE_ADMIN`; `/api/user` exposes the per-domain `domains` capabilities map;
`SecurityConfig` (admin surface) and the domain checks in the services are the
single enforcement point; the React components only decide **what to show**,
never **what is allowed**.

### 9.4 Known limitations (technical debt)

- **Coarse Spark kill gate.** Spark submissions carry no domain yet, so
  `requireControl(...)` accepts `CONTROL` in *any* domain. Threading the domain
  through the submission is a separate task, after which the check must become
  per-task-domain.
- **Unfiltered Services / Spark submissions.** `ServiceNodeDTO` and the Spark
  submission DTOs have no domain attribute, so those tabs are not filtered by
  domain; adding the attribute to the DTO is a separate task.
- **Unfiltered script/data-source endpoints.** `GET /api/catalog/script/{key}`
  and `GET /api/catalog/datasource/{key}` have no dataset-domain mapping and are
  left gated only by "authenticated".
- **No TTL-expiry modal.** Workspace deletion on TTL expiry does not yet show a
  confirmation modal (only the explicit user-close path uses `window.confirm`);
  a dedicated modal is a separate task.

---

### Appendix A — PlantUML sources

All diagrams are generated from PlantUML sources kept in
`doc/arch/diagrams/*.puml`:

```bash
java -Djava.awt.headless=true -jar plantuml.jar -tpng diagrams/*.puml
```