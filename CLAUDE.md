# CLAUDE.md

## Project overview

**Iceberg Lens** is a read-only desktop application for inspecting Apache Iceberg, Apache Paimon and Delta Lake table structure from local filesystems. It renders an interactive graph visualization (table → metadata → snapshots → manifests → data files → sample rows) alongside a detailed inspector panel.

## Tech stack

- **Kotlin 2.3.10** + **JetBrains Compose Desktop 1.10.1** + **Material3**
- **Apache Avro 1.12.1** / **Avro4k 2.10.0** — manifest list & manifest file deserialization
- **DuckDB JDBC 1.4.4.0** — Parquet and Avro sample row queries (no ORC reader exists for it)
- **Eclipse ELK 0.11.0** — layered graph layout engine
- **Kotlinx Serialization 1.10.0** — JSON metadata parsing
- **Gradle 9.0.0** with Kotlin DSL; requires **Java 17+**

## Architecture

Four Gradle modules, one engine and three shells. The split is load-bearing, not cosmetic:
`core` is the engine every shell sits over, and it may not depend on a UI toolkit. A Gradle check
(`:core:noComposeOnCoreClasspath`) fails the build if a Compose or AndroidX artifact reaches
core's compile classpath, because a convention that is only written down erodes.

```
core/     — headless engine. Readers, decoders, model, analysis, ELK layout. No UI.
desktop/  — shell #1. Compose Desktop over core, in-process: direct java.nio and DuckDB JDBC,
            no server, no network. A `server/` would be a sibling here.
intellij/ — shell #2. An IDE tool window over core, drawn with the IDE's own Swing components.
cli/      — shell #3. `icelens` in a terminal: the table as the strip's tree, a node's rows,
            the integrity check as an exit code, the exports written to a file.
```

**Shell #2 does not reuse shell #1's cards, and that is forced rather than chosen.** Compose
Desktop 1.10.1 binds to Skiko **0.9.37.4**; IntelliJ 2026.2 ships Skiko **0.144.5** with its own
native library, and a plugin cannot override a platform class. Bundling Compose produced
`UnsatisfiedLinkError: org.jetbrains.skia.paragraph.ParagraphStyleKt._nSetFontRastrSettings` on the
first text layout — the Kotlin bindings of one version calling into the native library of another.
The IDE also ships no Material3 at all; Jewel replaces it. So `intellij/` depends on **`:core` only**
and draws with `Tree` and `JBTable`, which is the better tool window anyway: it matches the editor
beside it, follows the IDE theme and font size for free, and a docked panel is tall and narrow —
the shape a node-and-edge drawing reads worst in and a tree reads best in. What *is* shared is
everything worth sharing: the readers, the model, the analysis, and `GraphNode.displayLabel()`.

Where the boundary sits, and why:

- **Layout positions are core; drags are shell.** `GraphModel.layoutPositions` is an immutable
  `Map<String, Point>` — `Point` exists so core needs no toolkit geometry type. The user's drags
  live in `ui/NodePositions`, which is Compose-observable and main-thread-only. That keeps a
  `GraphModel` cacheable, comparable, serialisable and safe to build off-thread.
- **`SnapshotFilter` is core**, not UI: it manipulates the graph, and the desktop shell is only
  one of its callers.
- **`ToolWindowTypes` is desktop**, because it holds an `ImageVector`.

```
core/src/main/kotlin/
├── export/
│   └── GraphExport.kt         # The graph as SVG, JSON and CSV — pure text, no toolkit
├── model/
│   ├── IcebergSchema.kt       # @Serializable Iceberg data classes (metadata, snapshot, manifest, data file)
│   ├── IcebergPaths.kt        # Shared path utilities (normalizeFilePath, metadataVersionFromFileName)
│   ├── UnifiedModel.kt        # Aggregated data layer — reads & links all Iceberg artifacts into a tree
│   ├── PaimonSchema.kt        # @Serializable Paimon data classes (snapshot, schema, manifest list, manifest entry), and PaimonType — a field's type as the tree the JSON writes for a ROW, ARRAY or MAP
│   ├── PaimonUnifiedModel.kt  # Aggregated Paimon data layer — reads & links snapshots, schemas, manifests
│   ├── GraphTypes.kt          # Point, GraphModel (nodeById, layoutPositions, groups), GraphNode (sealed incl. Paimon + GroupNode), AggregationKind, GraphEdge, TableSummary/ContentStats
│   ├── IcebergTypes.kt        # Iceberg type model + parser (field-id → type, from a manifest's own schema)
│   ├── FileColumnTree.kt      # A data file's columns as a tree with the id each records — what a nested column is placed by
│   ├── SingleValueDecoder.kt  # Appendix D: bytes + type → DecodedValue (bounds, partition values)
│   ├── PuffinSchema.kt        # Puffin footer JSON + DeletionVector (positions, and the two figures it is checked against)
│   ├── PartitionStatistics.kt # A partition statistics file's rows, read through DuckDB, and the record they are checked against
│   ├── PartitionDecoder.kt    # partition-spec parsing, transform result types, DecodedPartition
│   ├── BucketTransform.kt     # Iceberg's bucket[N], via the same Guava murmur3 the writer uses
│   ├── SnapshotDiff.kt        # Two snapshots' live file sets, and the set difference between them
│   ├── ScanTaskPlan.kt        # How many tasks a read takes — TableScanUtil.planTasks's row-group splits, the open-file cost and the scan's bin packing, and Spark's adaptive split size
│   ├── PaimonSplitPlan.kt     # The Paimon twin — SnapshotReaderImpl.generateSplits's three generators over each bucket, packForOrdered, and the input partitions Spark repacks the raw splits into
│   ├── SchemaEvolution.kt     # Each schema against the one before it, by field id — added, dropped, renamed, moved, promoted — with the first snapshot written under it, both formats
│   ├── ManifestMergePlan.kt   # What the next commit does to the manifest list — ManifestMergeManager's bins and verdicts
│   ├── MaintenanceInput.kt    # The newest metadata and the current snapshot's node, carried on the table node for the planners — never read off the drawn graph
│   ├── MaintenanceSummary.kt  # Every maintenance procedure summed to a line — verdict, detail, where, tone — the desktop's Maintenance section and `icelens plan`
│   ├── MaintenanceDetail.kt   # One of those lines planned in full — notes and tables of what it acts on, in the desktop's words — `icelens plan <table> <procedure>`
│   ├── Figures.kt             # formatCount / formatCounted / formatBytes — the figures every shell prints
│   ├── FileHistory.kt         # One file across the retained snapshots — added by, removed by, still listed live by — on either format
│   ├── Integrity.kt           # Every recorded figure against the same figure counted, over the whole table at once — the panels' checks, run everywhere
│   ├── UnreferencedFiles.kt   # What is under the table root that no metadata version names — the orphan question, asked from the directory
│   ├── OrphanRemovalPlan.kt   # What remove_orphan_files would delete of that now — listed or not, older than the cutoff or not, per format
│   ├── MissingFiles.kt        # The converse: what the retained snapshots need that is not there — a stat per needed file, both formats
│   ├── PaimonUnexistingFilesPlan.kt # What sys.remove_unexisting_files would commit for those on Paimon — the latest snapshot's scanned data files, and the missing files it never reaches
│   ├── StatsCheck.kt          # A data file's recorded column bounds and counts against the same figures counted from its rows — a file read, behind its own click
│   ├── MetricsConfig.kt       # `write.metadata.metrics.*` read as MetricsConfig.from reads it — each column's mode and the rule that set it — and whether a file records that shape
│   ├── PaimonStatsMode.kt     # The Paimon twin: `metadata.stats-mode` and its siblings per value column, at the level the file was written to, against its `_VALUE_STATS`
│   ├── FileStatsSweep.kt      # The same over the current snapshot's live files from the model, capped — the table panel's second click under Integrity
│   ├── TimeTravel.kt          # Which snapshot a read as of a time lands on — Iceberg's last log entry at or before, Paimon's latest snapshot at or before
│   ├── RowLookup.kt           # What finding a row takes, off the current snapshot: the live data files, the delete files, and their pairing — and the fates a hit can have, both formats
│   ├── RowHistory.kt          # The retained snapshots on main with what looking a row up in each takes, and what each commit did to the matching rows — appeared, changed, gone
│   ├── ReadProjection.kt      # A sampled row as a read returns it: the file's cells placed onto the current schema by field id, a renamed column under its new name, a dropped one not at all, an added one as its initial default
│   ├── NameMapping.kt         # `schema.name-mapping.default`, and the one rule placing a file's columns — its own field ids first, the mapping's tree for a column recording none, at every level
│   ├── PaimonRowLookup.kt     # What reading a Paimon snapshot takes: the live files by bucket, the index manifest's vectors, the merge rule — for the row lookup and the merged count
│   ├── PaimonMergeRule.kt     # What a read does with a key's records under each merge engine, and which level-0 files it never reads
│   ├── ScanFilterSql.kt       # A ScanFilter as DuckDB's WHERE clause, every literal bound and cast to its column's type
│   ├── MetadataCleanupPlan.kt # Which partition specs and schemas clean_expired_metadata drops — the ones no retained snapshot reaches
│   ├── ExpiryFilePlan.kt      # Which files an expiry frees — the Spark procedure's reachable diff, and the core API's incremental cleanup at one ref
│   ├── PaimonExpiryFilePlan.kt # Which files a Paimon expiry frees — ExpireSnapshotsImpl's four passes, and what a tag holds
│   ├── PaimonPurgePlan.kt     # What sys.purge_files takes and keeps — FileStoreTable.purgeFiles's six steps, folded to one file list
│   ├── PaimonFullCompaction.kt # What sys.compact does to a primary-key bucket — pickFullCompaction and MergeTreeCompactTask's sections, upgrades and rewrites
│   ├── PaimonManifestMergePlan.kt # What the next Paimon commit does to the base manifest list — ManifestFileMerger's full and minor compactions
│   ├── FastForwardPlan.kt     # fast_forward on both formats — Iceberg's ref move under the ancestor rule, Paimon's replacement of main from the branch's earliest snapshot on, and what that leaves
│   ├── IcebergRollbackPlan.kt # rollback_to_snapshot, set_current_snapshot and rollback_to_timestamp — the ancestor rule, what main moves past, and the metadata the commit writes for the expiry after
│   ├── CherryPickPlan.kt      # What cherrypick_snapshot does with a snapshot — fast-forward, publish, or one of five refusals — CherryPickOperation's order
│   ├── RewriteTablePathPlan.kt # What rewrite_table_path stages and lists for a copy of the table — every version, list and manifest rewritten, the live files to copy, and what refuses it
│   ├── PaimonReplay.kt        # Paimon's delta-over-base replay: per-manifest figures, the file set, and a per-entry trace — one walk
│   ├── SchemaFieldRows.kt     # A schema as one row per field, nested fields under their path with the ids the format evolves them by — both schema panels' table
│   ├── IcebergExport.kt       # The Iceberg metadata a Paimon table writes beside its own, against the table it exports — which of its live files an Iceberg reader sees
│   ├── SnapshotFilter.kt      # Snapshot filter options and graph filtering (pure graph work — core, not UI)
│   ├── ManifestTally.kt       # manifest_file's six counts against the same figures folded from its entries
│   ├── PartitionSummaryTally.kt # manifest_file's partition summaries — the bounds a scan prunes on — against the entries' decoded partitions
│   ├── PartitionBoundsCheck.kt # A data file's partition tuple against its own column bounds — the pair no read path compares, both formats
│   ├── MetadataTally.kt       # metadata.json's own figures against its contents — the ids the next DDL allocates from, what a reader refuses on; Paimon's highestFieldId and a snapshot's schemaId
│   ├── ManifestLedger.kt      # Per-entry: what it added to a manifest's figures, or which rule dropped it
│   ├── ScanPruning.kt         # Predicate → which manifests a scan would skip, and which term did it
│   ├── GraphNavigation.kt     # Arrow keys → the next node, decided from where the nodes are drawn
│   ├── GraphSearch.kt         # What each node kind can be found by, and the matches in drawn order
│   ├── GraphTree.kt           # The graph as a tree and what each node lists as rows — the narrow shells' vocabulary, the IDE strip's and the command line's
│   ├── PuffinSchema.kt        # @Serializable Puffin footer + the decoded DeletionVector
│   ├── DeltaSchema.kt         # @Serializable Delta log actions (commitInfo, metaData, protocol, add, remove, cdc, txn, domainMetadata, sidecar), add.stats, and the Spark schema as a DeltaType tree
│   ├── DeltaUnifiedModel.kt   # DeltaUnifiedTableModel — the log listed, every commit read, checkpoints read on first use, stateAt(version) replayed by the protocol's reconciliation rules; path and deletion-vector resolution
│   ├── DeltaChecks.kt         # operationMetrics against the commit's actions, a checkpoint against the replay, _last_checkpoint against its checkpoint
│   ├── DeltaRead.kt           # A version as a RowLookupInput — the Iceberg read path over the log's adds, vectors and partition values — and the row history's inputs
│   ├── DeltaChangeFeed.kt     # What the change data feed publishes per version — its cdc files, or its file actions and vectors — as CDCReader.changesToDF builds it
│   ├── DeltaUniForm.kt        # UniForm's Iceberg metadata under metadata/, read as an Iceberg table, against the Delta version its delta-version names
│   ├── DeltaRowTracking.kt    # A row's _row_id and _row_commit_version — the materialised column, else the file's base plus its position — and rowIdHighWaterMark against the ids handed out
│   ├── DeltaVacuumPlan.kt     # What VACUUM deletes — the table directory listed as VacuumCommand.gc lists it, against the state's adds, the tombstones within the retention and their vectors
│   ├── DeltaOptimizePlan.kt   # What OPTIMIZE rewrites in each mode — compaction's candidates packed per partition, a bin of one left; ZORDER BY's every file per partition; a clustered table's unclustered files and small cubes of its columns, packed into new cubes; a WHERE over partition columns first, read exactly, and the predicate a commit records read back from Catalyst's toString
│   ├── DeltaLogCleanupPlan.kt # What the cleanup after a checkpoint deletes from _delta_log/ — the cutoff to UTC midnight, the times made increasing, a run decided by its last file
│   ├── Z85.kt                 # ZeroMQ's Base85, which a Delta deletion vector's location and inline bytes are written in
│   └── WorkspaceTypes.kt      # WorkspaceItem sealed class (Warehouse / SingleTable), serialization
├── service/
│   ├── AvroReader.kt          # Shared Avro file reader (reified readAvro<T>), used by both Iceberg and Paimon
│   ├── PuffinReader.kt        # Puffin footer + deletion-vector blob → the row positions it marks
│   ├── IcebergReader.kt       # Iceberg JSON/Avro reading (delegates Avro to AvroReader)
│   ├── PaimonReader.kt        # Paimon JSON snapshot/schema + Avro manifest list/manifest reading
│   ├── SampleRowReader.kt     # DuckDB JDBC queries for sample rows (Parquet and Avro, the table function chosen by extension; ORC refused with the reason — max 50)
│   ├── AvroRows.kt            # An Avro data file's first rows read in this process — the row cards' way through a codec DuckDB refuses
│   ├── AvroTranscode.kt       # A copy of such a file under deflate, once per session, bounded — the SQL readers' way through the same
│   ├── LocalCopyCache.kt      # Copies of files on this machine for DuckDB, once per session, bounded, under the file's own name — the Avro copies' and HDFS's
│   ├── RowLookup.kt           # The rows a filter matches, read through DuckDB, and each one's fate under the delete files paired with its file
│   ├── PaimonRowLookup.kt     # The same on Paimon: a record's fate under its file's vector, its own `_VALUE_KIND`, and the bucket's later writes for its key
│   ├── RowHistoryTrace.kt     # Either lookup run at every retained snapshot on main, one file read per trace on Iceberg
│   ├── PaimonMergedCount.kt   # What `SELECT count(*)` returns as of a Paimon snapshot: the merge over each bucket's files, less retractions and vector-marked keys
│   ├── LiveRowCount.kt        # The same on Iceberg: each data file's record_count less the rows the delete files the scan pairs with it remove
│   ├── FileProjection.kt      # A data file as a `FROM` under the schema's names — every column placed by field id or the mapping, a missing one its initial default or NULL — so a lookup, a count or a check names columns the way the schema does
│   ├── StatsCheckReader.kt    # One DuckDB statement per file — count, min, max, nulls per recorded column, NaNs kept out — for StatsCheck; columns found by field id where the Parquet file carries one
│   ├── PaimonDeletionVectorReader.kt # A Paimon index file's vector at (offset, length) → the row positions it marks; v1 32-bit, v2 as Iceberg's blob
│   ├── PaimonSequenceGroups.kt # partial-update's remove-record-on-sequence-group, folded over a key's records in sequence order
│   ├── StorageLocation.kt     # A location string → the Path that opens it. The one place a scheme is resolved
│   ├── DuckDb.kt              # The shared DuckDB connection, and the object-store credentials configured on it
│   ├── ObjectStorage.kt       # Listing and reading remote storage, with the caches that make it viable — object storage through DuckDB, HDFS through WebHdfs
│   ├── ObjectFileSystem.kt    # A read-only java.nio FileSystem over ObjectStorage (s3/gs/gcs/r2, webhdfs/swebhdfs)
│   ├── WebHdfs.kt             # HDFS over the namenode's HTTP API — LISTSTATUS, OPEN, a user per location, and local copies for DuckDB
│   ├── PuffinReader.kt        # Puffin footer + `deletion-vector-v1` blob → the row positions a v3 vector marks
│   ├── IcebergGraphBuilder.kt # Iceberg-specific graph construction: UnifiedTableModel → nodes + edges
│   ├── PaimonGraphBuilder.kt  # Paimon-specific graph construction: PaimonUnifiedTableModel → nodes + edges
│   ├── DeltaReader.kt         # The _delta_log/ listing (commits, three checkpoint namings, log compactions, _last_checkpoint), commit JSON lines, checkpoints and sidecars through DuckDB's to_json
│   ├── DeltaGraphBuilder.kt   # Delta graph construction: versions → the file actions each commit wrote → rows; checkpoints beside a version's files
│   ├── DeltaChangeFeedTrace.kt # The change data feed read for a filter through the lookup's projection — a cdc file with its _change_type, a data file's rows selected by its vectors
│   ├── GraphAggregation.kt    # Format-agnostic: long sibling runs → one expandable GroupNode
│   ├── SiblingOrder.kt        # One order per kind — read by layout AND by aggregation
│   ├── SnapshotTracks.kt      # Which column each snapshot draws in, and which branch names it
│   ├── GraphLayoutAlgorithm.kt # The four shapes on offer, and which one gets the refinements
│   ├── GraphLayoutService.kt  # Format-agnostic ELK layout + post-processing (ordering, alignment, overlap prevention)
│   └── TableFormatDetector.kt # Directory-based table format detection — Paimon asked first, since a Paimon table can carry both markers

desktop/src/main/kotlin/
├── Main.kt                    # Entry point, window state persistence (multi-monitor aware)
└── ui/
    ├── AppState.kt            # Business logic: workspace mgmt, table loading, caching, snapshot filter (testable, no UI)
    ├── App.kt                 # Thin UI layer — the window, keyboard shortcuts, dialogs, LaunchedEffects (delegates to AppState)
    ├── DockState.kt           # Where the tool windows sit, which are hidden, pane sizes, a drag in flight — persisted, testable
    ├── DockLayout.kt          # The dock drawn from a DockState: bars, stacked side panes, the bottom strip, drop targets
    ├── Toolbar.kt             # The row above the canvas, and the snapshot-filter menu. Stateless
    ├── NodePositions.kt       # Drag state layered over core's immutable layout positions (Compose-observable)
    ├── ToolWindowTypes.kt     # ToolWindowAnchor enum, ToolWindowConfig (holds an ImageVector → shell, not core)
    ├── AboutDialog.kt         # About dialog with version info, diagnostics, cheat sheet
    ├── Theme.kt               # Color schemes, dark surface detection, selection highlight
    ├── CommonComponents.kt    # Reusable widgets: draggable dividers, toolbar group/icon button
    ├── FormatUtils.kt         # Timestamp/count/byte formatting, long set serialization
    ├── WorkspaceUtils.kt      # Table detection, recursive scanning, native file chooser, workspace dedup
    ├── GraphCanvas.kt         # Interactive graph: zoom/pan, node selection/drag, marquee, mini-map, viewport culling
    ├── NodeComponents.kt      # Node card composables (Iceberg + Paimon node types) + tooltip + copy buttons
    ├── NodeDetails.kt         # Inspector panel — header, multi-select, the shared sections and helpers the panels reach for
    ├── MaintenanceSections.kt # The planners' sections — rewrite, manifest merge, expiry and its files, compaction — and the summary drawn from core's maintenanceSummary
    ├── FileHistorySection.kt  # A file's life on both file panels: which commit removed it, and what still keeps it on disk
    ├── IntegritySection.kt    # The whole-table check behind a click on the table panel, and its findings
    ├── PaimonMergedCountSection.kt # The rows a read of a Paimon snapshot returns, behind a click on a primary-key table
    ├── LiveRowsSection.kt     # The rows a read of an Iceberg snapshot returns, behind a click where a delete manifest is listed
    ├── StatsCheckSection.kt   # A data file's recorded statistics beside the counted ones, behind a click on either format's file panel
    ├── RowDeletesSection.kt   # Whether a read returns a sampled Iceberg row: the delete files paired with its file, asked for it behind a click
    ├── PaimonRowMergeSection.kt # The same on Paimon: the merge engine over the record's key, the row lookup run for it behind a click
    ├── ReadAsSection.kt       # An Iceberg row as a read returns it, where the schema has moved on since the file — drawn only when it differs
    ├── TimeTravelSection.kt   # A typed time and the snapshot it resolves to, on the metadata panel and the Paimon table panel
    ├── RewriteTablePathSection.kt # Two prefixes and what rewrite_table_path would stage and list under them, on the Iceberg table panel
    ├── RowLookupSection.kt    # The scan filter one step further: the matching rows read from the files it leaves, each with its fate — both formats; under it the history and, on Paimon, the changelog
    ├── NodePanels.kt          # Table, row, error and group panels
    ├── IcebergNodePanels.kt   # Metadata, snapshot, manifest and file panels
    ├── PaimonNodePanels.kt    # Paimon snapshot, schema, manifest list, manifest and data file panels
    ├── DeltaNodePanels.kt     # Delta version, file action and checkpoint panels
    ├── DeltaMaintenanceSections.kt # The Delta table panel's Optimize (the bare call, and WHERE and ZORDER BY under two fields), Log Cleanup and Vacuum sections, the last behind a listing
    ├── RemoteLocations.kt      # A location in object storage or on HDFS and how to reach it — persisted, minus the secret
    ├── RemoteLocationDialog.kt # The form for a location no file chooser can browse to
    ├── Sidebar.kt             # Workspace panel — add/remove roots, search, drag-to-reorder, format badges (ICE/PMN)
    ├── NavigationTree.kt      # Structure tree view — flatten graph, search, expand/collapse
    ├── ScanPruningSection.kt  # The filter form and its per-manifest verdicts, in the table inspector
    ├── ScanTasksSection.kt    # How many tasks a read of the snapshot takes, and Spark's partitions at a typed parallelism — with the filter, the files the scan leaves
    ├── PaimonScanSplitsSection.kt # The same on the Paimon snapshot panel: the splits per bucket, raw or merged, and Spark's repacking of the raw ones
    ├── GraphStatusBadge.kt    # Canvas overlay: how much of the table is drawn, and the page size
    └── ToolWindow.kt          # Draggable tool window bars and panes
```

intellij/src/main/kotlin/plugin/
├── IceLensToolWindowFactory.kt # Attaches the panel to the tool window
├── IceLensPanel.kt             # Tree + details, with the read on a Task.Backgroundable
├── SwingTree.kt                # core's GraphTree.Item as the Swing node the IDE's Tree draws
├── IceLensService.kt           # Which table is open, per project
└── OpenInIceLensAction.kt      # "Open in Iceberg Lens" on a directory in the Project view

cli/src/main/kotlin/cli/
├── Main.kt                     # `icelens <command> …` → exit code
└── IceLensCli.kt               # summary, tree, show, check, lookup, plan, export — text or --json, over GraphTree, integrityReport, the lookups, maintenanceSummary, maintenanceDetail and GraphExport

## Build & run

```bash
./gradlew run          # Run the application
./gradlew build        # Build
./gradlew :desktop:packageDmg   # macOS installer
./gradlew :desktop:packageMsi   # Windows installer
./gradlew :desktop:packageDeb   # Linux installer

./gradlew resolveAndLockAll --write-locks   # after ANY dependency change

./gradlew :intellij:buildPlugin   # the installable zip, in intellij/build/distributions/
./gradlew :intellij:runIde        # a sandbox IDE with the plugin loaded
# Both download an IDE on first use. To build against one already installed:
#   -PintellijLocalPath="$HOME/Applications/IntelliJ IDEA.app"

./gradlew :cli:installDist        # the command line, at cli/build/install/icelens/bin/icelens
# The installers carry it too, as a second launcher beside the app's: Contents/MacOS/icelens in
# the .app, bin/icelens under /opt/iceberglens, icelens.exe beside IcebergLens.exe
./gradlew :desktop:createDistributable            # the .app without the .dmg — the image the
                                                  # installers are packaged from, quicker to run
./gradlew :desktop:createReleaseDistributable     # the same through ProGuard
cli/build/install/icelens/bin/icelens check example/iceberg/default/mor   # or summary, tree, show, export
./gradlew :cli:run --args="tree example/paimon/db.db/dv --depth 2"        # the same without installing
```

## Key conventions

- State is persisted via `java.util.prefs.Preferences` under `com.github.mmdemirbas.icelens`
- All data access is read-only — no table modifications
- Node colors are hardcoded per node type in `NodeComponents.kt` (`getGraphNodeColor` / `getGraphNodeBorderColor`)
- Dark mode detection uses `perceivedBrightness()` (0.2126R + 0.7152G + 0.0722B < 0.5)
- Graph layout flow: `FormatTableModel` → `GraphLayoutService.layoutGraph()` dispatches to the
  format-specific builder → `GraphBuildResult` → `GraphAggregation.apply()` → sample rows attached
  for the surviving data files → `GraphAggregation.apply()` again, which only rows can be affected
  by → `layoutNodes()` → `GraphModel` → `GraphCanvas`. **The order is
  load-bearing**: the builder emits a node for every artifact the metadata describes, aggregation
  decides which are drawn, and only then are rows read — building them first costs a filesystem
  stat and up to five nodes per data file in the table. A file gets `RowNode.countFor(recordCount)`
  nodes — its recorded row count, capped at five — because the count is metadata and a one-row file
  drew four empty cards beside its one
- `GraphModel.nodeById` provides a lazy `Map<String, GraphNode>` — use it instead of `nodes.find`/`nodes.associateBy`
- Manifest lists and manifests resolve via `resolveRecordedOrRelative()`: the recorded path when
  it is absolute and the file exists, else `resolveForceRelative()` (file name against the local
  metadata dir). The fallback is what opens a table copied down from object storage; the recorded
  path is what opens a `write.metadata.path` layout. **Manifests resolve against their manifest
  list's directory**, not the table's metadata dir. **Data files follow the same recorded-first
  rule** with a different fallback: the recorded table prefix is stripped and the sub-path rebuilt
  under the local table root, so `data/name=alpha/…` survives. The traversal check applies to that
  rebuilt branch only — a recorded path landing outside the table root is the table's own
  statement, and `UnifiedDataFile.pathResolution` / `FileNode.pathResolution` carry which rule ran
  so the inspector can say it. **A data file recorded outside the table has a third rule.** A
  `write.data.path` file (`/wh/extdata-files/x.parquet` for a table at `/wh/default/extdata`) has
  no sub-path under the table to rebuild, and the sub-path rule put it at `<table>/wh/…`, where
  nothing is. `rebuildBesideTable` re-roots it instead: the recorded table directory and the local
  one agree on their trailing segments (`default/extdata`), what is above those is the warehouse
  in each world, and the recorded path is moved from the one to the other —
  `PathResolution.REBUILT_BESIDE_TABLE`. It stands down (null, and the older rule runs) when no
  trailing segment is shared, the recorded path is not under the recorded warehouse, or the result
  escapes the local one. `extdata` is the engine-written oracle: the table holds `metadata/` and
  no `data/`, and its two files sit under `example/iceberg/extdata-files/` beside the table, the
  way they sat under `/wh`. **`wmp` is the same rule from the other side** — `write.metadata.path`
  rather than `write.data.path`: the table is opened from the directory holding `metadata/`
  (`/wh/default/wmp`), its `location` is `/wh/wmp-data`, and the data files re-root the same way
  onto `example/iceberg/wmp-data/data/`. It is written by Iceberg's own `JdbcCatalog` over a
  SQLite file (`docs/fixtures/wmp.sql`), because a HadoopCatalog table keeps its metadata under
  its location whatever the property says (`HadoopTableOperations` derives every path from the
  location) and only `BaseMetastoreTableOperations.metadataFileLocation` reads it — which is why
  the layout had only ever been built at runtime (`RecordedPathResolutionTest`) until this
  table. Two traps in producing it: `InMemoryCatalog` runs every statement and writes nothing to
  disk, its FileIO being `InMemoryFileIO` whatever `io-impl` says; and the SQLite driver has to
  be on `--driver-class-path`, since a jar given to `--jars` alone is not one `DriverManager`
  finds. The app opens it with no code change — `WriteMetadataPathFixtureTest` holds the
  resolution, the lookup, the count and the two walks
- **A data file's `sort_order_id` is the writer's claim, and the table's default is put beside
  it because the two are not one fact.** `SortOrder.describe(nameOf)` renders an order the way
  `WRITE ORDERED BY` states it (`id DESC NULLS LAST, name ASC NULLS FIRST`; order 0 is
  `unsorted`), with source ids resolved through the schema the caller supplies — the manifest's
  own for a file, the current one for the metadata panel. `FileNode.sortOrder` and
  `.defaultSortOrder` are both looked up in the **newest** metadata's `sort-orders`, which is
  right because orders only accumulate. The `sorted` fixture settled what the panel has to say:
  three commits under three orders, then a `rewrite_data_files(strategy => 'sort')`: the rows
  inside each file **in the order that was in force**, the compacted file's nine in the default
  order, and `sort_order_id 0` on every one of them — Spark's writer sorts through the write's requested
  ordering and builds `SparkFileWriterFactory` without a `dataSortOrder`, so `DataFiles.Builder`
  keeps `SortOrder.unsorted().orderId()`. So a file's 0 is not a statement that its rows are
  unordered, only that the metadata does not claim an order; the `Table Default Order` row is
  drawn when the two ids differ and says whose it is. The script's header first predicted 0, 1
  and 2 — the manifests corrected it, which is the reason the fixture is an oracle
- Workspace serialization uses `W|path` / `T|path` items joined by `;`. The path component
  percent-encodes `%`, `;`, and `|` so paths containing those characters round-trip safely.
- `normalizeFilePath` handles `file:` URIs (including `file://host/path` authority,
  reconstructed UNC-style as `//host/path`), Windows backslashes, UNC paths, and passes
  through cloud URIs (`s3://`, `hdfs://`, `gs://`, `abfs://`, …) as-is
- `loadRequestId` is an `AtomicLong`; the cache-hit branch in `loadTable` also bumps it so
  any in-flight load/reapply coroutine fails its staleness check and bails out
- **A computed figure is folded from its explanation, never stored beside it.**
  `TableSummary.current` / `.history` are getters over `currentDerivation.total` /
  `historyDerivation.total`; `StatsDerivation.total` folds a `List<ManifestContribution>`.
  Adding a new aggregate follows the same shape — an explanation computed separately is a second
  implementation of the number, and two implementations drift. One contribution per *manifest*,
  not per entry, so memory tracks manifests while drill-down stays available by re-running the
  accumulator scoped to one. Contributions may be negative (Paimon's delta manifest list removes
  files its base still lists), so never clamp a delta at zero
- **Summary figures are always deduplicated.** Both formats share structure on purpose (one
  manifest is referenced by every snapshot that carries its files forward; every Iceberg
  snapshot is re-listed in every later metadata.json), so a per-visit counter multiplies with
  commit history. `TableSummary` carries two `ContentStats`: `current` (manifest closure of
  `current-snapshot-id`, live entries only) and `history` (everything reachable from any
  retained snapshot, deduplicated by manifest and data-file path). `manifestEntryCount` is
  status-blind in both — it measures scan cost — while file/record/byte totals cover live
  entries only. Delete-file `record_count` goes to `deleteRecordCount`, never `recordCount`.
- **The same fold at three depths, never three implementations.** `manifestLedger` decides what
  one entry contributes and which rule dropped it; `ContentStatsAccumulator.contributionOf` folds
  it into one `ManifestContribution` per manifest; `StatsDerivation.total` folds those into the
  table's figures. The manifest inspector's drill-down calls the same function with a *fresh*
  `seenFileKeys` set, which scopes deduplication to that manifest — and says so on screen, because
  the table's totals also drop a file another manifest counted first and that cannot be seen from
  inside one. `ManifestLedgerTest` replays `mor`'s whole traversal through the ledger and requires
  every contribution to come out identical; a drill-down computed separately would pass its own
  unit tests and drift from the number it explains
- **What a commit did is read from the manifests it wrote, not from its closure.**
  `model/SnapshotChange.kt` answers "what changed here" at a snapshot, and the rule that makes it
  correct is `manifest_file.added_snapshot_id`: an entry's `status` is relative to the snapshot
  that created the *manifest* holding it, and a manifest is carried forward unchanged into every
  later snapshot that still needs its files — so a manifest written by commit 3 still says `ADDED`
  when commit 9 lists it. Counting statuses across the closure credits every commit with all of
  its ancestors' work. The figures are folded from `files`, never stored beside it, and
  `SnapshotChange.tallies` puts each one against the snapshot `summary` the engine wrote, which
  is the same idea as `manifestTallies` a level up — `SnapshotChangeTest` checks 120 such pairs
  across ten checked-in tables and is the suite's strongest oracle, because nothing here
  produced any of the summaries. Fourteen figures: files, rows and bytes in and out, **rows in
  delete files by kind** (`added-position-deletes` and `added-equality-deletes` are positions and
  key tuples, not files — `rewrite_position_delete_files` on `maint` records three positions out
  and one in, the two dangling deletes and the live one), and **the manifest list's own split**
  (`manifests-created` / `manifests-kept`, which only `rewrite_manifests` records and which check
  the `added_snapshot_id` attribution rule itself rather than the entries read under it — kept
  as `SnapshotChange.manifestTallies`, drawn only where recorded, since the split is stated in
  prose on every commit). Two things `maint` settled: **the rewritten delete file keeps the
  sequence number of the delete it replaces**, recorded explicitly on the entry — a delete
  applies at or below its number, and taking the rewrite's would apply it to rows committed in
  between — and **a manifest holding only `DELETED` entries is dropped from the very next
  commit's list**, so a manifest rewrite finds four to replace where seven were written. Two things the fixtures settled that a reading of the spec did
  not: **`added-dvs` is a breakdown of `added-delete-files`, not a v3 replacement for it** (one
  vector records both as 1, so summing them double-counts), and **`added-files-size` counts a
  deletion vector's `content_size_in_bytes`, not its Puffin file's size** — one container holds a
  blob per data file it covers, so charging the container once per vector counts the same bytes
  repeatedly
- **What a commit left is checked against its closure, which is the other half of the summary.**
  `model/SnapshotTotals.kt` puts the six `total-*` figures — data files, delete files, records,
  files size, position and equality deletes — beside the same figures folded from `liveFilesOf`,
  the walk the table's `current` figures and the two-snapshot comparison already run, so it is a
  third reading of one walk and not a second implementation. The writer keeps a total by
  arithmetic, previous plus added minus removed, so a total that disagrees has been wrong since
  some earlier commit; nothing on a read path checks it. `total-files-size` charges a deletion
  vector at its `content_size_in_bytes` — `EntryContribution.chargedSizeBytes`, beside the file
  size that is on disk — which the `v3` fixture settles: charging the Puffin container instead
  disagrees with the writer by exactly the container-minus-blob difference. `SnapshotTotalsTest`
  checks 336 such pairs across fourteen tables, the same oracle shape as `SnapshotChangeTest`
- **Two snapshots are compared as sets, never as a replay of the commits between them.**
  `model/SnapshotDiff.kt` answers "what is different between these two", which is not the question
  `SnapshotChange` answers and cannot be built out of it: `SnapshotChange` is defined only against
  a commit's *parent*, so a branch tip against `main` has no path to fold along, and a snapshot on
  a path that aggregation folded into a group is not in the drawn graph to fold. `liveFilesOf`
  runs the **same `manifestLedger`** the table's `current` figures are folded from, with one shared
  `seenFileKeys` across the closure — which is why `SnapshotDiffTest` can use `TableSummary.current`
  as an oracle on all eight fixtures, two ways of counting one set. The walk is a `DeferredRead` on
  `SnapshotNode`, so a table of twenty commits never walks twenty closures to answer a question
  about two. The panel is reached by selecting exactly two snapshots — the multi-select branch of
  `NodeDetailsContent`, not a picker — and orders them oldest-first by **sequence number**, because
  a timestamp is a clock and two commits from a fast writer can share one. `MAX_DIFF_ROWS` caps the
  file list at 500 and says so on screen when it bites; files on both sides are counted and not
  listed, because on any real table they are almost all of it. **Each side can be stepped while
  the other stays pinned**: `GraphModel.stepComparableSnapshot` (core, `SnapshotDiff.kt`) answers
  the neighbour in the same commit order the panel sorts the pair by, skipping expired snapshots,
  and the panel's two rows of older / newer buttons call `onSelectNodes` with the pair moved —
  stepping *is* selecting, so the panel holds no state and the canvas highlights what it shows. A
  button at the end of history is disabled, not dropped, so the row keeps its shape; each names the
  commit it would move to. `SnapshotSteppingTest` pins the order and the ends
- **A partition statistics file is shown against the live files of the snapshot it names.**
  `checkPartitionStatistics` in `model/PartitionStatistics.kt` puts each row of the file beside
  the `PartitionShare` folded from `liveFilesOf` for that snapshot — the `manifestTallies` rule one
  level up, and for the same reason: a planner reads the file instead of walking the manifests,
  which is exactly what lets the two drift, and nothing on the read path checks it again. A
  partition on one side only is a disagreement of its own kind (the file omits a live partition;
  the file lists one that holds no live file), and a figure that differs is named with both
  values. The panel leads the per-partition table with the verdict, reaches the snapshot's
  deferred walk through `snap_<id>` in the drawn graph, and says "not checked" when that snapshot
  is not drawn rather than walking it itself. `PartitionStatsCheckTest` holds `pstats` to full
  agreement and plants three kinds of drift to see each named
- **A snapshot's partition breakdown is folded from the same live set the comparison uses.**
  `List<LiveFile>.partitionBreakdown()` in `model/SnapshotDiff.kt` groups a snapshot's live files
  by their decoded partition — `LiveFile.partition`, carried out of `liveFilesOf` by zipping the
  ledger's contributions with the entries they came from, and out of the Paimon replay, whose live
  map now holds the entries rather than their file metadata — into one `PartitionShare` per
  partition, largest data first. It is the question Iceberg's `.partitions` metadata table answers
  and the `Partitions` section on both snapshot panels draws it; `PartitionBreakdownTest` holds it
  to the per-partition rows Iceberg 1.10's `compute_partition_stats` wrote for `pstats` and to the
  row counts `paimon-pt.sql` put into each partition. A tuple that did not decode is grouped under
  `UNDECODED_PARTITION` and coloured, never dropped: a partition that silently loses its files is
  the one wrong this section must not be. The section costs no read of its own — `TotalsSection`
  already ran the walk — and an unpartitioned table is one line rather than a one-row table
- **The comparison is format-agnostic; the two ways of answering it are not.** `ComparableSnapshot`
  in `GraphTypes.kt` is the seam — six questions the panel asks and neither node type's own
  vocabulary — so `SnapshotComparison` never asks which format it is drawing. Underneath, Iceberg
  *filters* (`manifestLedger`: a `DELETED` entry contributes nothing, a repeated path is a
  duplicate, so entries fold in any order) and Paimon *replays* (`replayPaimonSnapshot`: the delta
  manifest list applies over the base, so a `_KIND=1` entry removes a file the base still lists and
  an entry's meaning depends on the entries before it). That is why the shared per-entry ledger
  cannot cover Paimon and why a Paimon contribution may be negative. **The replay emits both the
  per-manifest figures and the file set it ends on, from one walk**, because two walks would be two
  implementations of one rule — `PaimonSnapshotDiffTest` asserts the two halves describe the same
  walk rather than trusting the source. Paimon's node reports **no parent**: `id - 1` is a
  convention nothing states and a rolled-back table breaks it, so the panel says the format records
  none rather than inferring lineage
- **Paimon's per-entry drill-down is a replay trace, and it is a different shape from Iceberg's
  ledger on purpose.** `manifestLedger` gives a *verdict per entry* — counted, records a removal,
  already counted — because an Iceberg entry can be decided on its own, which is also what lets the
  drill-down be re-run scoped to one manifest. A Paimon entry has no such reading: `_KIND=1` means
  "remove what is there", so what it did depends on what the entries before it left. So
  `PaimonEntryTrace` records **the state the entry met** and the effect the two produced together —
  `ADDED`, `REPLACED`, `REMOVED`, `REMOVED_ABSENT` — and it is emitted by `replayPaimonSnapshot`
  itself, under a `traceFor` naming one manifest. One manifest, because recording every entry of
  every manifest would hold the whole table's entry list in memory for a panel that shows one; and
  it still costs the **whole replay**, because the manifest's own entries are not enough to decide
  them. `PaimonManifestNode.replayTrace` is therefore a `DeferredRead` — deferred not to avoid a
  file open but to avoid a replay per manifest at build time. **The oracle is that the trace sums
  to the contribution it explains**, on files, records and bytes at once, which is the same
  "two readings of one walk" rule `PaimonSnapshotDiffTest` holds the figures and the file set to.
  **That oracle cannot see a wrong reading of `DELETE`** — both readings come from the one walk and
  move together, and a mutation making `DELETE` behave as `ADD` passed every sum-oracle in both
  classes. What catches it is `dv`: its compactions are the first real removals any Paimon fixture
  reaches, and the tests pin the replay against the snapshot's own `deltaRecordCount` and
  `totalRecordCount`, figures the writer recorded. An upgrade compaction there is `DELETE` at level
  0 then `ADD` of the same file at level 5, so the trace shows `[REMOVED, ADDED]` and the
  contribution is zero — a set comparison of the two snapshots sees nothing, correctly.
  The colour marks `REPLACED` and `REMOVED_ABSENT` only: adding and removing are both ordinary in a
  compaction, while a rewrite whose record delta is a *difference* and a removal that **found
  nothing to remove** are the two rows invisible in every figure above them
- **Which delete files a scan pairs with which data files is answered from the metadata, and the
  interesting answer is "none".** `model/DeleteAssignment.kt` applies the four rules
  `DeleteFileIndex.forDataFile` applies (1.8.1), none of which needs a file opened. **Sequence:** a positional delete or a v3 vector reaches a
  data file at or below its own number, an equality delete only one strictly below — the difference
  is what makes equality deletes safe to write, since they must not touch rows a later commit adds.
  **Target:** a vector names its file in `referenced_data_file`, and a v2 positional delete records
  **bounds on its own `file_path` column** (reserved field 2147483546) — the same thing Iceberg's
  planner prunes with, and the reason this needs no scatter-gather. Bounds that *meet* name one file
  and settle it; bounds that span only rule paths out. An equality delete has no target and every
  candidate stays unsettled, which is why `reaches` and `mayReach` are separate lists: "the metadata
  ruled everything out" and "the metadata could rule nothing out" would otherwise both read as an
  empty list, and only the first means the file is **dangling**. **Partition:** a delete is filed
  under the spec id and partition tuple it was written under and weighed only against data files
  under the same key (`PartitionScope`, spec id included — the same tuple under another spec is
  another key) — except an equality delete under an *unpartitioned* spec, which is global and
  weighed against every file, and except a vector or a positional delete that names one file,
  which is keyed by path and never asked. A partition this could not decode is not compared,
  since a wrong exclusion here hides a delete and an unsettled pair is only the absence of a
  proof. **Bounds:** an equality delete is ruled out when, on any of its equality columns, its
  bounds and the data file's cannot meet — `canContainEqDeletesForFile`: a delete holding no
  null against a file all null on the column and the reverse, a required column never null, and
  otherwise the two ranges compared as values through `compareValues`; a missing figure on either
  side leaves the column undecided (`equalityDeleteMayTouch`). It is the one rule that can rule
  an equality delete out short of sequence, and `fupp` is where it does: Flink's upsert sink
  writes an equality delete for every key it inserts, so commit 2's delete for a new key names
  nothing any earlier file holds and is dangling by its own bounds. `mor` was already documented
  as having two dangling deletes and nothing asserted it, because nothing could compute it;
  `DeleteAssignmentTest` now does, from the delete files' own bounds against the live paths. **The same pairing is asked from both
  ends and they are one implementation**: `deleteReach(snapshot)` walks a closure and answers per
  delete file, `deleteCandidatesFor(dataFile, drawn)` needs no walk at all — both operands' sequence
  numbers and targets are facts about the files — and both fold `reachVerdict`. The per-file
  direction is therefore scoped to *what the graph draws* rather than to a snapshot, which is the
  scope `evaluateScan` already answers in and gives up only liveness; the panel says so. `mor` is
  where the two rules separate: of the two delete files that miss the compacted file, one is ruled
  out by its target and the other by sequence, having been written before that file existed.
  **And the pairing is held to Iceberg's own**: `iceberg-scan-plans.scala` prints
  `FileScanTask.deletes()` for every data file of every checked-in table's current snapshot —
  `DeleteFileIndex`'s pairing — into `core/src/test/resources/iceberg-scan-plans/deletes.txt`,
  and `IcebergDeletePairingPlanTest` asserts both directions over 31 tables and 89 files: a
  delete Iceberg applies is reached or unsettled here, a reach proved here is one Iceberg
  applies, and — since no positional delete or vector in the corpus is left unsettled — the
  plan's deletes are exactly the proved ones plus the equality deletes left unsettled. `test` is
  the one table left out, its manifest list recorded at the path it was written to. A target rule
  weakened to "unsettled" is caught on `eqdel`, and the sequence rule's boundary both ways on
  `fup` — the Flink upsert sink is the one writer that puts a delete in the same commit as the
  data file it can apply to: commit 1 holds a data file, a positional delete for its position 0
  and an equality delete for its keys at one sequence number, and Iceberg attaches the first and
  not the second. The bounds rule is caught on `fupp` and the partition rule on `eqpart`, which
  exists because `fupp` cannot separate the two: its partition column is an equality column, so
  the bounds on it already differ across partitions. `eqpart`'s deletes are on `id` alone over
  files that all hold ids 1..2 — the one under the partitioned spec in `p=y` is attached to the
  `p=y` file alone, and the one under the unpartitioned spec the table started with is attached
  to all three, the spec-0 file included; dropping the partition rule, the global rule or the
  bounds rule each fails the plan test on one of the two
- **The live row count exists only by reading the delete files, and the pairing is what makes that
  cheap.** `record_count` counts rows *before* deletes, and subtracting the delete files' own
  `record_count` is wrong the moment one is dangling — on `mor` that subtraction gives 3 where the
  table holds 5, which `MergeOnReadFixtureTest` pins precisely so nobody ships it. So
  `SampleRowReader.queryDeletedRowCount` counts the positions that land in *one* data file, over the
  candidates `deleteCandidatesFor` already narrowed to, behind a click for the same reason
  `queryPositionalDeleteTargets` is. **`count(DISTINCT pos)` over one `UNION ALL`, not a sum of
  per-file counts**: two delete files may mark the same position, and a sum can exceed the row count
  it is subtracted from — a plausible wrong number of exactly the kind a reader cannot catch. Every
  value is bound; the SQL text is generated only because `read_parquet` takes one file per call. A
  deletion vector is not queried at all — it was decoded exactly — and the two figures are reported
  side by side rather than added, because the union of an in-process bitmap and a DuckDB aggregate
  is not something either of them can compute. On `mor` the answer is *1 of 6 rows deleted, 5 live*,
  which is the figure the table actually has and the first time this app could say it
- **A row is found by reading the files the filter leaves, and its fate is decided by the delete
  files paired with its file — the one question about a merge-on-read table the metadata cannot
  settle.** `model/RowLookup.kt` reads what it takes off the current snapshot (`TableNode.rowLookup`,
  a `DeferredRead` on Iceberg): every live data file with the path DuckDB opens it at, every
  delete file with what deciding needs — a vector's blob offset and length, an equality delete's
  `equality_ids` resolved to the current schema's names — and `deleteReach`'s pairing, sequence
  rule included. `model/ScanFilterSql.kt` renders the same `ScanFilter` the pruning rules read
  against bounds as DuckDB's `WHERE`, every literal bound as text and **cast to the column's
  type** (`duckDbTypeOf`) — DuckDB compares a typed column with a text parameter only through a
  cast, and the parser keeps literals as text for exactly the reason a cast is needed here. Then
  `service/RowLookup.kt` opens each file the drawn graph's pruning did not rule out (`MAX_FILES`
  64 a click, the rest a page per click and folded with `RowLookupResult.plus` — the sweep's
  paging shape, and on Paimon a page never lands inside a data-evolution split, since a split is
  read whole or not at all; `MAX_HITS_PER_FILE` 20, a file not drawn is read rather than guessed
  at) with
  `file_row_number = true`, and puts every hit to its file's delete files in the order a scan
  finds them decisive: a vector by the position's bit, a positional delete by `(file_path, pos)`
  **with the path as the manifest recorded it** (the container's `/wh/…`, not the local one — a
  lookup by the local path finds nothing and looks like a live row), an equality delete by the
  row's own values in its columns, which is the one delete kind the metadata cannot resolve and
  the bytes can. `RowLookupFixtureTest` is three delete kinds on three tables and one oracle:
  the rows each script's final table holds, by id, are found live exactly and no others —
  `mor` 1,3,4,5,6 (2 compacted away without a trace, 7 by position, 5 as `echo-updated`),
  `eqdel` 1,4,5,7 (2 and 6 by equality across both files, 3 by position), `v3` 1,3,4,5 (2 by a
  vector; 4 twice, the old row marked and `delta-updated` live). An Avro hit has no
  position and its fate is `not decided`, said rather than guessed — as is a hit whose delete file
  could not be read or whose vector was decoded past `MAX_POSITIONS`, since "no delete proved it
  gone" is not "live" when one was never applied
- **DuckDB reads Parquet and Avro and not ORC, and every reader chooses its table function by
  the file's extension.** `SampleRowReader.readerCall` is the one place that choice is made —
  `read_parquet` or `read_avro`, `hive_partitioning = false` on both — and every DuckDB read in
  `service/` goes through it. Before it, every reader called `read_parquet` under a comment
  saying DuckDB "auto-detects Parquet, ORC and Avro": it does not, an Avro file fails on its
  magic bytes, and no ORC table function exists for 1.4.4 (`INSTALL orc FROM community` is a
  404) — a claim that stood because every fixture was Parquet. Three things follow, each with a
  fixture. **Only Parquet answers `file_row_number`**, so an Avro row has no position
  (`hasRowPositions`): a sampled row's `Position` is absent, a hit's fate against a positional
  delete is `not decided`, the live-row count reports the file uncounted, a vector's positions
  cannot be put to a Paimon record, and a data-evolution split cannot be stitched — said, never
  guessed from the result's order. `avrofmt` settled one more: **Iceberg's Avro writer records
  no column metrics**, so its positional delete has no `file_path` bounds and Iceberg's own plan
  attaches it to every file of the partition (`deletes.txt`), which is what the pairing calls
  `mayReach`; the statistics check finds the row count and nothing else to compare. **An ORC
  file is refused at `resolveForQuery` with `ORC_UNREADABLE`**, before any query, so the row
  cards (`RowNode.readError`, a red line where the cells would be — the cards drew blank
  before, with the DuckDB error in the log), the row panel, the IDE strip, the live-row count,
  the row lookup and the statistics sweep all say the same sentence; `orcfmt` holds that. **And
  DuckDB's Avro reader decompresses `null`, `deflate` and `snappy` and refuses `zstandard` and
  `bzip2`** ("File header contains an unknown codec", a line that does not name the codec) —
  measured on files written with each; Iceberg's default is deflate and Paimon's `file.compression`
  default is zstd, so a Paimon Avro table on its defaults is one DuckDB cannot open as written.
  **Two ways through, one per cost.** The row cards' sample is the file's first block, so
  `querySampleRows` reads such a file in this process through the Avro library that reads the
  manifests (`service/AvroRows.kt`, `zstd-jni` already on the classpath), with the file's
  logical types applied so a `date` is a `LocalDate` and a `decimal` a `BigDecimal` — the shape
  DuckDB gives a Parquet row's, near enough for a card — and a null cell spelled `"null"` as
  DuckDB's arrive, so the two readers give one shape of row (`paz` against `pav`). The readers
  that run SQL over the whole file — the lookup, the merged count, the live count, the
  statistics sweep — cannot take rows read here without becoming a second query engine, so
  `resolveForQuery` hands them **a copy under `deflate`** (`service/AvroTranscode.kt`): made
  block by block with `appendAllFrom(reader, recompress = true)`, no record decoded, the
  header's metadata carried over, once per session, in a temp directory removed at exit. The
  copy **keeps the file's name** in a directory of its own, because the Paimon readers tell a
  `UNION ALL`'s files apart by the `filename` column's last segment. The cache is bounded
  (`MAX_CACHE_BYTES`, 2 GiB, least recently used copies evicted) and a file no copy can be kept
  for is refused by the codec's name (`avroCodecUnreadable`), since DuckDB's own line does not
  name it. `pav` is written under `deflate` and `paz` on the default, and the count, the sweep
  and the lookup answer the same on both. `resolveDataFile` is the resolve without the codec
  step, for the in-process read and for `fileColumnsOf`
- **A Paimon row is found the same way, and what decides it is the merge a read runs, applied
  to one record.** `model/PaimonRowLookup.kt` reads what it takes off the latest snapshot on
  `main` (`TableNode.paimonRowLookup`): the replay's live files with their partition and bucket,
  the index manifest's `_DELETIONS_VECTORS_RANGES` with the index file each sits in, the
  schema, the trimmed primary keys and `merge-engine`. `service/PaimonRowLookup.kt` reads the
  files the filter leaves through the same DuckDB statement and decides a hit in the order the
  format does: the vector its index file holds for the file, by position, first — the file's own
  statement; then its `_VALUE_KIND`, since a `-D` or `-U` is the marker a delete or an update
  wrote and not a row; then whether a later write for its key exists in the bucket, which under
  `deduplicate` shadows it. **That last one needs the bucket's other files whether or not the
  filter left them** — `lk`'s `v = 'b'` matches the old record of a key whose new value is `B`,
  and the new record is in a file the filter never opens — so the bucket is asked once per bucket
  the hits fall in (`UNION ALL` over its live files, the hit keys bound and cast, `max` and
  `arg_max` per key), never once per hit. **And the bucket's files are pruned by their
  `_KEY_STATS` before that read** (`PaimonRowLookup.filesForKeys`): the hits' keys as one
  `OR` of per-key conjunctions through the same `evaluateFilePruning` the scan panel's file
  stage runs, against `PaimonLookupFile.keyStats` — the file's key bounds in `ColumnStats`
  shape, the `paimonKeyColumnStats` the primary-key pruning already reads — which is
  `KeyValueFileStoreScan.filterByStats` over a key predicate; a file whose key range excludes
  every key asked holds no record of any. A file recording no key bounds, or a literal its
  bounds' type cannot read, is opened; the files the hits came from always are.
  `RowLookupResult.bucketFilesRead` / `.bucketFilesPruned` carry the figures to the
  headline. `pc` is the oracle — a key found in one of its three live files leaves the other
  two unopened, seven keys open all three — and `pu`'s `a IN ('a1', 'a3-again')` pins the
  `OR`: the `-D` file holding key 3 alone is opened for key 3 though it excludes key 1, which
  one conjunction would have left unopened, losing the retraction. A merge engine that combines versions rather than
  picking one is reported and not applied: a key with one record is that record, a key with
  several is `not decided`. An append table has neither keys nor sequence, so a hit is live
  unless its vector marks it (`ad`). `service/PaimonDeletionVectorReader.kt` decodes the vector
  from the layout `DeletionVector.read` reads at 1.3.1 and the `dv` index's own bytes confirm:
  a version byte opens the file; at each range's offset a big-endian size, a magic, the bitmap,
  a big-endian CRC-32 over magic and bitmap — and the range's recorded length is the size, so it
  excludes the size and CRC fields where a Puffin manifest's `content_size_in_bytes` includes
  them. Magic `1581511376` is a 32-bit portable Roaring bitmap, which is a Puffin vector's inner
  bitmap without the bucket wrapper, so `PuffinReader.readRoaring32` decodes it; magic
  `1681511377` read little-endian is the bytes `D1 D3 39 64`, Iceberg's own blob copied over, and
  the whole range goes through `PuffinReader.decodeDeletionVector` — `v3`'s Puffin blob is its
  oracle. `PaimonRowLookupFixtureTest` holds `lk`, `dv`, `ad` and `pc` to their scripts, and
  both formats land in one `RowLookupResult` with one `RowFate`, which is why the section is one
  composable: `RETRACTION` and `SUPERSEDED` are the two fates Iceberg has no need of
- **A schema's changes are read by field id against the schema before it, and the first
  snapshot written under each is named beside them.** `model/SchemaEvolution.kt` walks a
  table's schemas in id order and answers each step as a list of `SchemaChange` — added,
  dropped, renamed, moved, type changed, nullability, default, identifier fields; on Paimon the
  keys, the options and the comment too — decided by **id**, which is what makes `evolved`'s
  `name → label` a rename and `promoted`'s `label` a drop rather than a drop and an add twice
  over. Nested fields are compared as the leaves they are (`deep`: `addr.city → addr.town`,
  said of the leaf and not of the struct), and a **move** is the fewest columns whose move
  turns one sibling order into the other — everything outside a longest common subsequence of
  the ids both schemas keep (`movedIds`) — so a drop or an add beside a column is not a move
  of it, and `a b c → c a b` is one move of `c` and not three neighbours changing. Each step
  names the first snapshot written under it (`schema-id` on the snapshot, the lowest sequence
  number), which is the reader's question — which data was written under which shape — and
  is null for a schema DDL wrote between two inserts. `TableNode.schemaEvolution` carries the
  steps from the **model** on both formats (the section it replaces read the *drawn* metadata
  nodes, which aggregation folds, and diffed top-level fields with an algorithm its test
  duplicated rather than called); the table panel draws one table of every step's changes with
  a drop in the error colour and a type change that is not a promotion the spec allows, a
  Paimon schema node draws its own step, and the IDE strip prints it as a row.
  `SchemaEvolutionFixtureTest` holds `evolved`, `deep`, `defaults`, `pse` and `pkr` to their
  scripts' DDL step by step, and every Iceberg fixture to a first step of columns and a change
  on every later one, since a schema id is assigned only when the schema differs. The table
  panel's `Table Properties` had the same flaw and takes the same cure:
  `MetadataVersionInfo.properties` carries every version's properties on the summary, and
  `MaintenanceInputTest`'s page size of one holds both evolutions to the model
- **The same lookup run at every retained snapshot on `main` is a row's history, and the fate at
  the current snapshot cannot stand in for it.** A row deleted three commits ago and one deleted
  by the last commit look the same there; `model/RowHistory.kt` names the commit. The table node
  carries `rowHistory`, a `DeferredRead<RowHistoryInputs>` both builders fill from the model —
  Iceberg's current-ancestor chain (`currentAncestorIds`, newest first) with `rowLookupInputOf`
  run for each, Paimon's `snapshot/` by descending id with `paimonReadInputOf` off each one's
  replay — capped at `MAX_HISTORY_SNAPSHOTS` (20) with `onMain` beside it, since a trace that
  stops at the cap has to say the horizon is the cap and not the table's first commit.
  `RowLookupInput` and `PaimonReadInput` implement one `LookupInput` marker, so
  `service/RowHistoryTrace.kt` dispatches on the type and the trace has no format in it. Each
  step compares **the live rows a read returns, on the row's own columns**, with the step
  before: `appeared`, `changed`, `gone`, `unchanged`, and null for the oldest traced, which has
  nothing older to stand against. The row's own columns, because a Paimon record's
  `_SEQUENCE_NUMBER` moves when the same value is written again, which is not a change a read
  shows. On both formats every snapshot is read under the newest schema — the question is
  asked in the table's current names, and a file is placed by its own ids onto whichever
  schema it is read under — so a column renamed between two commits is one column at every
  step and the rows compare column for column; read under each snapshot's own schema, a
  time travel's rule, `der`'s `aa = 1` named a column snapshot 1 lacks and the row read as
  appearing at the commit that only patched it. On Iceberg a data file's matching rows are
  therefore the same at every snapshot listing it: `RowLookup.lookup` takes a `reads` map and
  the trace passes one, so a file is opened once per trace rather than once per snapshot.
  Paimon reads per snapshot, since a record's fate depends on the bucket's other files as of
  that snapshot.
  `RowHistoryFixtureTest` holds `mor`'s rows to the script commit by commit — 7 appears at the
  second append and is gone at the last delete; 5 changes at the update and not at the
  compaction that rewrote its file, where both versions are found, the old one deleted by
  position; 2 is gone at the first delete and the compaction leaves nothing to find — `eqdel`'s
  2 to gone at the equality delete with nothing to appear at, being in the first insert, and
  `lk`'s key 2 to changed at the append that superseded its value and unchanged at every
  `COMPACT`. The `History` stage sits under the lookup's result behind a second click, and its
  change column marks the exception: `unchanged` is printed on the rest so a column of them reads
  as a history rather than a table with holes. **And the same lookup is offered as of one
  snapshot, on its panel** (`SnapshotRowLookupSection`, under `Live Rows` / `Merged Rows`),
  reading the snapshot node's own `readInput` — the input the live-row count and the merged
  count read from — with the table panel's filter named on it, since the form sits there. It is
  the answer the history cannot give: a branch tip, a tag-only snapshot, or a commit past
  `MAX_HISTORY_SNAPSHOTS`, none of which the walk down `main` reaches. `branched`'s audit tip
  holds id 5 and main never received it; `br`'s dev tip k 5 and main k 6 — both fixture tests
  hold the lookup as of each tip to exactly that. `RowLookupSection` and it share one
  `LookupSection` body, the table's adding the history and changelog stages under the result
- **What each commit *published* for a row is the other side of `changelog-producer`, and it is
  read from the changelog files the snapshot names.** The history above is what a batch read
  returns at each snapshot; a downstream consumer receives the changelog, and the two differ
  by producer on the same statements. `model/PaimonChangelog.kt` (`paimonChangelogInputs`, a
  `DeferredRead` on `TableNode.paimonChangelog` where any commit names a changelog) lists, per
  line — `main` and then each branch (`paimonChangelogLines`) — the commits whose changelog
  manifest list names files, oldest first, capped at `MAX_HISTORY_SNAPSHOTS`, each with its
  `changelogRecordCount`: the retained snapshots **and the long-lived changelogs under
  `changelog/`**, which a streaming reader is handed where the snapshot has expired
  (`NextSnapshotFetcher.getNextSnapshot` at release-1.3.1) — `pcl` publishes at 5 from
  `changelog/`, while its `COMPACT` at 6 publishes nothing under `input`. A branch publishes a
  stream of its own and is read under its latest schema; a branch created from a tag starts with
  the tag's snapshot, changelog list included. `pbc` is the oracle for the branch, Paimon's own
  `paimon_incremental_query` over each line's `$audit_log` under `incremental-between-scan-mode
  = changelog`, one snapshot at a time; the stage draws one table per line under its name when
  there is more than one, and the history's `Published` column takes `main`'s, the line the
  history walks; `service/PaimonChangelogTrace.kt`
  reads every file for the lookup's filter through the lookup's own projection (a changelog file
  is a key-value file — `_KEY_*`, `_SEQUENCE_NUMBER`, `_VALUE_KIND`, the values — under the latest
  schema's names) in file order, and the `Changelog` stage under the lookup lists each record's
  kind, commit, sequence number and cells with the retractions coloured, under a sentence stating
  the producer's rule. `lk` and `cl` are the oracle, one INSERT of key 2 twice and a DELETE of
  key 3 on both: under `lookup` the change is computed at commit time and published by the
  **COMPACT after the append** — `+I (2, b)` at snapshot 2, `-U (2, b)` and `+U (2, B)` at 4,
  `-D (3, c)` at 6 — while under `input` the APPEND publishes the input as it arrived, so the
  same update is a bare `+I (2, B)` at snapshot 2 with no before image, which is what the
  history's "changed at the APPEND" and the changelog's "-U/+U at the COMPACT" say between
  them. `PaimonChangelogFixtureTest` holds both, `pbc`'s two lines and `pcl`'s long-lived
  changelog to their scripts, and every changelog-naming commit of every line of every Paimon
  fixture, unfiltered, to its own `changelogRecordCount`
- **The one question asked from the directory rather than from the metadata is "what is here that
  nothing names".** `model/UnreferencedFiles.kt` walks the table root and subtracts every path the
  model resolved — manifest lists, manifests, data and delete files, Puffin vectors and statistics,
  metadata versions and the ones `metadata-log` names, the version hint; Paimon's snapshot and
  schema files, its three manifest lists, index manifests and index files, statistics, changelog
  files. **The test that carries the weight is that twelve engine-written tables report nothing**:
  a file kind missed by the referenced set is a false orphan on a checked-in table, which is where
  it should fail first. `cl` is the oracle for the other direction — the changelog file Paimon
  wrote for an overwrite and declined to commit. "Referenced" means named by *any* metadata version
  on disk, which is the literal reading and never produces a false orphan; Iceberg's
  `remove_orphan_files` reaches from the current metadata only and can delete more; Paimon's
  follows tags, as this does, and branches, which this leaves out of the walk with `consumer/`.
  Both are said on the panel, under the answer. Hidden files are skipped — Hadoop's `.crc`
  sidecars and `.DS_Store` are the filesystem's.
  It is a `DeferredRead` on `TableNode` behind a click, because it is the one thing on the table
  panel that scales with the data rather than the metadata, and on a remote table it is a subtree
  listing. A `Path` is an `Iterable<Path>` of its own segments, so the referenced set is built with
  `add`, never `+=`, which would append the segments and compile
- **What `remove_orphan_files` would delete is planned over that walk, and the two procedures are
  held to a run each.** Both decide a file by two things: whether they list its directory, and
  whether it was modified before `older_than` — Iceberg's default `now - 3 days`
  (`DeleteOrphanFilesSparkAction`, 1.8.1), Paimon's `now - 1 day` (`OrphanFilesClean`,
  release-1.3.1). The walk decides the first (`UnreferencedFile.unlistedBecause`, with the model
  in hand) and records the mtime; `model/OrphanRemovalPlan.kt` decides the second against a clock
  and gives every file a fate — `REMOVED`, `TOO_YOUNG`, `UNLISTED` — because the question a
  reader brings is "why did the call delete nothing", and the answer is almost always the age.
  **Iceberg's reach is smaller than the walk's**: `validFileIdentDS` is the *current* metadata
  file and its `metadata-log`, the version hint, its statistics files, and for the snapshots it
  lists the manifest lists, manifests and **live** entries' files (`ReadManifest` iterates
  `ManifestReader.iterator()`, which drops `DELETED`), so an older `metadata.json` the log has
  dropped under `write.metadata.previous-versions-max`, an expired snapshot's list an expiry
  left behind, or a data file whose only entry is the `DELETED` one a copy-on-write delete wrote
  are orphans to the procedure and referenced to the walk — `UnreferencedFilesReport.unreachedFromCurrent`
  lists them and the plan marks them. It lists the whole location through `HiddenPathFilter`
  (a `_` or `.` name, a partition directory exempt), and its procedure refuses an `older_than`
  inside 24 hours unless `spark.testing` is set. **Paimon's lists exactly**: the files inside
  `manifest/`, `index/`, `statistics/`, every `bucket-*` at partition depth (`name=value`
  directories only), the external paths, and per branch the files in `snapshot/` and
  `changelog/` not named as the directory's own — used names come from every snapshot, tag and
  long-lived changelog on every branch, every entry whatever its `_KIND`, joined by file *name*;
  `older_than` must be in the past. `orph`/`orpha` (`docs/fixtures/orph.scala`) and `po`/`poa`
  (`paimon-po.sql`) are each a table copied before the procedure ran on the original —
  `orph` built with `previous-versions-max = 2`, an expiry under `cleanExpiredFiles(false)` and
  three strays, `po` with a rollback's leftovers and six strays, one per rule — and
  `OrphanRemovalPlanFixtureTest` requires the plan past the cutoff to name exactly the files the
  second copy lacks (ten on Iceberg: v1..v3, three lists, a manifest, a data file, two strays,
  the `_stray` kept; eleven on Paimon, `junk-at-root`, `p=x/stray-in-partition` and
  `schema/junk` kept), and the sweep holds every other fixture to nothing unreached from the
  current metadata. The section leads with the bare call's verdict and colours `REMOVED`; the
  table panel's `Maintenance` summary carries a `remove_orphan_files` row planned from the same
  report once the walk has run (`DeferredRead.isRead`, and the panel hands the section's result
  to the summary) and says `not walked` until then, since a summary must not start a walk
- **The converse is asked from the metadata: what the retained snapshots need that is not there.**
  `model/MissingFiles.kt` is the question a `NoSuchFileException` at query time asks after the
  fact, and it is scoped to what a reader can still be asked for — every snapshot the newest
  Iceberg metadata retains (an expired one is a state, `UnifiedSnapshot.expired`, and the files
  only it listed are gone by design: `expired` and `swept` must report nothing), and every Paimon
  snapshot under `snapshot/`, a tag or a branch. For each: its manifest list, its manifests, the
  data and delete files **live** in it — an Iceberg `DELETED` entry and a Paimon `_KIND = 1` entry
  name a file the commit removed, which no read opens — and on Paimon the index manifest and
  index files, the changelog files, the statistics and the schema file it names; on Iceberg the
  newest metadata's statistics files. **A snapshot only a tag retains needs no changelog**: an
  expiry deletes a tagged snapshot's changelog list and files (`tg`, `pea`), since a tag retains
  data and not the stream — the first version required them and reported both fixtures broken.
  Older `metadata.json` versions are not needed either; `write.metadata.delete-after-commit.enabled`
  removes them on purpose. Each missing file is named with its kind and the snapshots that read
  it (`MissingFile.neededBy`), which is what decides whether a query fails today or only a time
  travel does. It is a stat per needed file behind a click, `TableNode.missingFiles`, the shape
  of the walk it mirrors; the panel's `Missing Files` section sits under `Unreferenced Files`,
  and the IDE strip prints it as a deferred row beside `Iceberg Export`. `MissingFilesTest`
  holds every checked-in table to nothing missing and deletes a data file, a manifest, a manifest
  list, a tag-only Paimon data file and a schema file from copies to see each named with its
  readers
- **What `sys.remove_unexisting_files` does about them is planned over that report, and it
  reaches less than the report lists.** `model/PaimonUnexistingFilesPlan.kt` reads
  `ListUnexistingFiles` and Spark's `RemoveUnexistingFilesProcedure` at release-1.3.1: partition
  by partition, the data files of every split the latest snapshot's **batch scan** plans are
  stat-ed, and the absent ones are committed as one `CommitMessage` per bucket with them as
  `deletedFiles` — an `APPEND` with a `DELETE` entry per file, `deltaRecordCount` minus their
  rows, `commitIdentifier` `Long.MAX_VALUE` (every Spark batch commit's); `dry_run` lists the
  same and commits nothing, and nothing listed commits nothing. So a missing file is `REMOVED`
  when it is live in the latest snapshot and the scan opens it, `not scanned` when it is a
  level-0 file of a primary-key table under deletion vectors or `first-row`
  (`batchScanSkipLevel0`: neither read nor listed, and no batch read fails on it), and `not
  reached` otherwise — a manifest, a list, an index or changelog file, or a data file only an
  older snapshot, a tag or a branch names, which is why a time travel to that snapshot fails
  after the fix as before. `docs/fixtures/paimon-pru.sql` is the oracle, the `pe`/`pea` shape:
  `pru` a partitioned primary-key table with the one-row files of snapshots 2 and 3 deleted from
  disk, `prua` after the procedure — snapshot 4, two `DELETE` entries, `-2`, `2` — with the
  level rule run on two copies of `fr` (its level-0 file gone: nothing listed and `SELECT *`
  unchanged; its level-4 file gone: listed). `PaimonUnexistingFilesFixtureTest` holds the plan
  on `pru` to the commit `prua` carries and the plan on `prua` to two files not reached, the
  `fr` copies to the level rule, and a missing manifest to not reached; the sweeps that open
  every live file leave `pru` out by name, and `PaimonMergedCountFixtureTest` holds its count
  to failing on both buckets. The table panel's `Missing Files` leads each row with the verdict
  on Paimon, and `Maintenance` carries a `remove_unexisting_files` row once the stat has run
- **Which statistics a column has is a configuration, and the file panel names the rule that
  gave each column its mode.** `model/MetricsConfig.kt` reads `write.metadata.metrics.*` the
  way `MetricsConfig.from` reads it at 1.8.1 — the configured default, else `truncate(16)`, or
  past `write.metadata.metrics.max-inferred-column-defaults` (100) top-level columns
  `truncate(16)` for the first that many (nested leaves included) and `none` for the rest, a
  property nobody sets and the reason a wide table's later columns prune on nothing; a sort
  column promoted to `truncate(16)` where the default is `none` or `counts`; then
  `write.metadata.metrics.column.<dotted name>`, an invalid spelling falling back with a
  warning only the writer's log sees — and `metricsModeChecks` puts each column's recorded
  shape (nothing, counts, counts and bounds; a string bound's length under `truncate(N)`)
  beside its mode. **A file is judged under the configuration and schema of the version that
  committed its snapshot** (`MetricsConfigHistory`, the lowest version listing the id), since a
  file written before a property change keeps the older shape and a column added later has
  nothing to record — never a DELETED entry, whose `snapshot_id` names the commit that removed
  the file. Three rules sit beside the modes, each seen on the corpus before it was read:
  **a leaf under a list or map records counts and never bounds** (`ParquetUtil.shouldStoreBounds`
  keeps bounds only for a column reached through structs — `deep`'s `tags.element`,
  `props.key`, `props.value`); **a positional delete's `file_path` and `pos` record bounds or
  nothing, never counts** (`MetricsConfig.forPositionDelete` makes them `full` and
  `PositionDeleteWriter.metrics` strips the counts, and the bounds too when the file references
  several data files — which is the pairing's `mayReach` shape); and an equality delete holds
  its equality columns alone. The Avro writer records no metrics under any mode, so an Avro
  file is not judged. `metrics` and `metricsw` are the fixtures, one column per rule, with the
  writer's `readable_metrics` printed in the script; `MetricsConfigTest` sweeps every
  engine-written file to its configuration (400-odd columns agreeing, every mode met) and
  plants bounds under `counts`, a five-character bound under `truncate(4)`, nothing under
  `counts`, and an all-null column, which is not judged. The file panel's `Metrics Modes`
  section draws it under the statistics check, the integrity check counts it under
  `METRICS_MODES`, the IDE strip folds it into the file's `Checks` row, and the scan-pruning
  table's "not evaluated" names the mode where the mode is why (`explainMetricsModes`: `tag`
  under `none` records nothing, `id` under `counts` no bound)
- **A v3 `variant` column opens with no code change, records counts and no bounds by rule, and
  reaches the cards as JSON.** `variant` is the fixture — `(id INT, v VARIANT)` at format-version
  3, eighteen rows covering every shape the Variant binary encoding has (an object, a nested one,
  a long string, an array of numbers at every width, `{}`, `[]`, a SQL NULL, and one typed value
  cast to `VARIANT` per row: a date, a timestamp with and without zone, a decimal, a float, a
  binary, an int64, an int8, an int16, an array, a struct through `to_variant_object`) — and
  it is the one table written by a Spark other than the image's: Spark 3.5 has no `VARIANT` type, so
  `docs/fixtures/variant.sql` runs on `apache/spark:4.0.2-scala2.13-java17-ubuntu` with the
  released `iceberg-spark-runtime-4.0_2.13-1.10.0.jar`. Four things the run settled. **Spark
  4.0.2 writes the column unshredded** — a Parquet group carrying the schema's field id, of a
  `metadata` and a `value` `BYTE_ARRAY` with no ids of their own — and **Iceberg 1.10.0 records
  the `metadata` column's value and null counts for it and no bounds and no column size**
  (`ParquetMetrics.variant`: counts from `metadata`, bounds only for shredded fields as a
  variant object of their bounds), so `metricsModeChecks` holds a variant to counts alone under
  a mode that records bounds, with the note the scan's file stage appends to a term on it
  (`explainMetricsModes` reads a `counts only:` note off the check now, which gives a list or map
  leaf its reason too). **Spark 4.0.2 refuses `CAST(<struct> AS VARIANT)`**
  (`DATATYPE_MISMATCH.CAST_WITHOUT_SUGGESTION`), typed fields or not; `to_variant_object` is the
  way in. **Iceberg 1.8.1 refuses the table outright** (`Cannot parse type string to primitive:
  variant`), and 1.10.0's core plans it while its Spark 3.5 module's DataFrame read refuses the
  type (`UnsupportedOperationException: Unsupported type: variant`) — which is why `variant`'s
  sections in `deletes.txt` and `tasks.txt` come from a 1.10.0 run and its partition line is a
  `!` the test reads as the refusal. **DuckDB 1.4.4 decodes the Parquet variant to JSON text**
  (`org.duckdb.JsonNode`), a decimal quoted, a binary as base64, a timestamp with zone in this
  machine's zone, so every card, panel and lookup gets the JSON with nothing added.
  `VariantFixtureTest` holds all of it, the script's `to_json(v)` as the oracle for the cells;
  `graph-cards-variant` and `row-node-variant` are the captures
- **The Paimon twin reads `metadata.stats-mode` off the schema the file names, at the level the
  file was written to.** `model/PaimonStatsMode.kt` follows `StatsCollectorFactories.createStatsFactories`
  (release-1.3.1): `fields.<name>.stats-mode` first; a system column `truncate(128)` whatever the
  table says, which is why `_KEY_STATS` keep bounds under a `none` table (`sm`); past
  `metadata.stats-keep-first-n-columns` (default -1) columns `none`; else the level's mode —
  `metadata.stats-mode.per.level` (`0:none`) for a key-value file's level, `metadata.stats-mode`
  (`truncate(16)`) where unlisted. A `SET TBLPROPERTIES` writes a new schema, so a file's
  `_SCHEMA_ID` names the options it was written under (`psm`'s two files on `tag`). **The level
  that decides is the one the file was written to**: `psl`'s full compaction upgraded a lone
  level-0 file to level 5 without rewriting it — the delta's `DELETE` at 0 and `ADD` at 5 name
  one file — so it carries level 0's nothing at level 5, and an `APPEND`-sourced file is judged
  at level 0, a `COMPACT`-sourced one at its own (`paimonStatsWriteLevel`). Two more rules the
  corpus showed first (`ParquetSimpleStatsExtractor.toFieldStats`): a nested column records
  nothing under any mode, the Parquet statistics being keyed by leaf path and none found under
  its name (`pne`'s `addr`, `items`); a timestamp past precision 6 records the null count and no
  bounds. A bound of a type this does not decode (`PaimonColumnBounds.decoded = false`)
  counts as recorded, and an empty `_VALUE_STATS_COLS` is a statistics
  row with nothing in it, not one that could not be placed. The Paimon file panel's `Stats
  Modes`, the integrity check's `METRICS_MODES`, the IDE `Checks` row; `PaimonStatsModeTest`
  sweeps every Paimon fixture and plants each disagreement
- **A data file's own statistics are the last recorded figures, and they are checked behind a
  click.** `model/StatsCheck.kt` puts each column's recorded lower and upper bound, null count
  and (Iceberg) value and NaN count beside the same figures `service/StatsCheckReader.kt` counts
  from the file's rows in one DuckDB statement, and the entry's row count beside `count(*)`.
  They are what a scan prunes on without opening the file, so nothing on the read path checks
  them, and a bound a writer got wrong loses rows with nothing failing — which is why the
  table-level `Integrity` check leaves them out (a file read per entry) and the file panel
  offers them behind a button on both formats. The comparison is **one-sided on the bounds and
  exact on the counts**: Iceberg truncates string metrics to sixteen characters and increments
  the upper one, so a bound may be wider than the values and disagrees only when a row lies
  outside it. NaNs are kept out of a float's bounds by both writers, so they are counted apart
  with `FILTER (WHERE isnan(...))`. A positional delete's reserved `file_path` and `pos` columns are in no table
  schema, so their bounds are decoded by the types the spec fixes and checked too. Columns are
  found by **field id** through `parquet_schema`, so a column renamed since the file was
  written is still its column. `StatsCheckFixtureTest` sweeps every Parquet file of every
  fixture — 100-odd Iceberg files and 129 Paimon ones, every type the corpus carries, nothing
  left "not checked" but a column a rewritten manifest records for a file that never had it —
  and moves one bound past a row to see the disagreement named, since a check that never
  disagrees may not be looking. **The same check runs over the table behind a second click
  under `Integrity`.** `model/FileStatsSweep.kt` takes the current snapshot's live files from
  the **model** (`TableNode.fileStats`, filled by both builders like `integrity`; a deletion
  vector left out, its Puffin container having no rows), reads up to `MAX_FILE_STATS_CHECKS`
  (64) of them through `StatsCheckReader`, and turns each disagreement into an
  `IntegrityFinding` under `FILE_STATISTICS`, one per figure — `StatsProblem` is the structured
  form the per-column `reason` sentence is joined from, so the table lists `id lower bound:
  5 / a smaller 4` on the file rather than a sentence — listed in the same table as the metadata
  findings and folded into the section's title. A file that could not be read is named with the
  reason, never counted as agreeing. **A table past the cap is read a page at a time**:
  `sweepFileStats` takes `from`, the next click reads the next `MAX_FILE_STATS_CHECKS` from
  the files read so far and `FileStatsSweep.plus` folds the pages into one, so the whole table
  is reachable and no click opens more than a page — the stage keeps the pages read on screen
  while the next is opened, which is why it holds an accumulator under a `LaunchedEffect`
  rather than a `produceState` that clears on each request, and `IntegritySection.pageSize` is
  a parameter so `integrity-files-paged` can show the button on `parted`'s four files.
  `FileStatsSweepTest` holds every fixture's targets to exactly the live set (a page size of
  one shows the graph draws fewer than the sweep reads) and every target to no finding through
  DuckDB, and folds injected reads to see a throwing read become one unreadable file, a moved
  bound one finding, the cap stated, and two pages fold to the one sweep.
  **The same read puts the entry's two layout figures beside the file** (`FileLayoutCheck` in
  `model/StatsCheck.kt`, carried on `StatsCheckResult.layout` and folded into its `figures`
  and `problems`, so the sweep lists them under `FILE_STATISTICS` with the column findings):
  `file_size_in_bytes` against the size on disk, and `split_offsets` against where the Parquet
  footer says the row groups start. Both are figures a reader takes without a stat —
  `FileIO.newInputFile(DataFile)` opens the file at the recorded length and
  `HadoopInputFile.getLength()` answers it without asking the filesystem (1.8.1), so a wrong size
  is a failed footer read; and `OffsetsAwareSplitScanTaskIterator` makes one task per recorded
  offset, from it to the next and the last to the file's length, which is why
  `BaseFile.splitOffsets()` hands the list out only while its last offset is below
  `file_size_in_bytes` (`hasWellDefinedOffsets`, #8925) and otherwise drops it without a word,
  the file then split by size. A row group starts where its first column chunk does — the
  dictionary page where one precedes the data page, else the data page
  (`ColumnChunkMetaData.getStartingPos`), read off DuckDB's `parquet_metadata` for column 0 —
  and the sweep over every fixture is what holds that reading: four files in the corpus open
  with a dictionary page, and reading the data page's offset instead disagrees on all four. `rgs`
  is the fixture with more than one row group (thirteen, under
  `write.parquet.row-group-size-bytes = 8192`; every other file's list is `[4]`), and two facts
  the corpus settled: **a file `add_files` registered records no offsets** — `migrated` and
  `migdeep`, since `TableMigrationUtil.buildDataFile` sets the size and the metrics and nothing
  else, so a scan splits a migrated file by size alone — and **Iceberg's Avro writer records none
  either** (`avrofmt`), where DuckDB lists no blocks to compare against. Paimon records `_FILE_SIZE`
  and no offsets, so its files get the size line alone. `FileLayoutCheckFixtureTest` holds every
  live file of every fixture to agreement and plants a size off by one, an offset moved by one and
  a list ending past the file size, the last of which the panel names as the list Iceberg drops
- **A recorded figure is shown against the same figure counted.** `manifestTallies` in
  `model/ManifestTally.kt` puts each of `manifest_file`'s six counts beside what the manifest's
  own entries add up to. A scan trusts those counts without opening the manifest and nothing on
  the read path checks them, so the inspector does. It is also the suite's only assertion that
  compares what this code decoded against what Iceberg recorded about the same bytes — a status
  misread or an entry dropped shows up as a disagreement on a checked-in table. **The seventh
  figure is `min_sequence_number`, and it is the one a wrong value loses rows through.**
  `ManifestWriter.addEntry` folds it from the *live* entries' data sequence numbers (1.8.1), an
  added entry recording none taking the commit's — `V2Metadata` assigns the commit's number
  where no live entry recorded one, so a DELETED-only manifest carries its own — and the next
  commit prunes delete files by it: `MergingSnapshotProducer.apply` takes the lowest over the
  data manifests it keeps and `dropDeleteFilesOlderThan` removes every delete file below it as
  one that "cannot match any existing rows". A figure above the oldest live file's lets a delete
  that still reaches that file be dropped, and its rows come back, with nothing failing. The
  status-blind fold disagrees with the writer on `expired`, `lineage` and every compaction
  manifest — 1,460 recorded figures across 42 tables hold the live-only one — and a v1 list
  records none, so nothing is compared there. **A seventh
  tally is the manifest's length against the file**, because `manifest_length` is not a count a
  scan plans with but the length a reader opens the manifest at — `FileIO.newInputFile(ManifestFile)`
  is `newInputFile(path, manifest.length())` at 1.8.1, never a stat — so a wrong one fails the
  read of the manifest, not a figure on a panel. `UnifiedManifest.sizeOnDisk` is stat-ed where
  the manifest is read (on a remote table that is the bytes just cached) and carried to
  `ManifestNode.sizeOnDisk`; the tally is left out, not drawn as a disagreement, where the file
  could not be measured. The same on Paimon: a manifest list entry's `_FILE_SIZE` is what
  `ManifestFile.read(fileName, fileSize)` hands the Avro reader as the end of the file
  (release-1.3.1, `AvroBulkFormat.AvroReader.end`), so a size short of the file drops the blocks
  past it without an error — `paimonManifestTallies` puts it beside `PaimonUnifiedManifest.sizeOnDisk`
  as `File size`. Both tally sweeps hold every checked-in manifest to its length, and the
  integrity check lists a disagreement under `MANIFEST_COUNTS` with the counts.
  **The partition summaries get the same treatment**, and they are the figures that matter more:
  a scan skips or opens a manifest on `partitions[i].lower_bound` / `upper_bound` /
  `contains_null` before it reads any count. `partitionSummaryTallies` in
  `model/PartitionSummaryTally.kt` folds every entry's decoded partition — every entry whatever
  its status, because `ManifestWriter.addEntry` runs `stats.update` after the status switch
  (1.8.1) — and compares bounds as values through `compareValues`, never as text. A field with
  an undecoded entry or two incomparable values is *not counted*, which is not a disagreement;
  `contains_nan` and a null `lower_bound` are compared only where recorded. The manifest panel's
  `Partition Ranges` leads each row with the verdict and puts the counted bound beside the
  recorded one; `PartitionSummaryTallyTest` holds every engine-written manifest to agreement
  across every transform the corpus carries, moves one bound by hand to see one figure
  disagree, and holds `lineage`'s DELETED-only manifests to recording their removed files'
  partitions as bounds — the status-blind fold seen, not read
- **`metadata.json`'s own figures are folded from its contents, and two of them are the ones
  that corrupt.** `model/MetadataTally.kt` puts `last-column-id` beside the highest field id any
  schema carries (nested leaves included) and `last-partition-id` beside the highest partition
  field id any spec carries (999 for an unpartitioned spec, `PartitionSpec.lastAssignedFieldId`),
  because `SchemaUpdate` hands the next added column `last-column-id + 1` and
  `TableMetadata.Builder` the next partition field `last-partition-id + 1` (1.8.1) and **nothing
  checks either** — a figure below the highest id in use gives a new column or field an id an
  old one already has, silently, until a file written under the old id is read under the new
  column. The rest are what `TableMetadata` refuses the table on as it opens: a snapshot's
  `sequence-number` above `last-sequence-number`, `last-updated-ms` more than a minute before
  the last log entry (the tolerance is for clock skew between committers, and is kept), a
  `current-snapshot-id` no snapshot has, `main` naming another snapshot than the current one
  (a v1 table's missing `main` is allowed), a ref naming a snapshot the list lacks, a
  `current-schema-id` no schema has, a snapshot log running backwards by more than a minute;
  `next-row-id` against the furthest `first-row-id + added-rows` any commit reached, which is
  the same allocation rule as the ids; and **every child's sequence number above its parent's**,
  which no reader checks and which delete application rests on — a delete applies to data files
  at or below its own number. Each tally carries what the figure decides, since
  a disagreement here is not a wrong panel. The metadata panel's `Recorded Figures` draws every
  version's; the integrity report runs the newest under `METADATA_FIGURES`. Paimon's
  `highestFieldId` is the same figure with the same consequence (`SchemaManager` assigns from
  `highestFieldId + 1`, release-1.3.1), folded from the fields with nested row fields included
  (`pne`), on the schema panel; a snapshot's `schemaId` against the schema files its line has, on
  the snapshot panel. `MetadataTallyTest` holds every version of every fixture to agreement on
  both formats and moves each figure by hand; a strict `>` and a zero tolerance were each run and
  caught
- **A file's partition tuple is checked against its own column bounds, and it is the one pair
  of recorded figures about a file that no read path compares.** A scan prunes on the partition
  before it looks at a bound, so a file registered under the wrong partition — `add_files` takes
  the partition from the directory a file sits in, a hand-built `DataFile` from whatever it was
  given — is skipped for the value its rows hold and read for one they do not, with nothing
  failing. `model/PartitionBoundsCheck.kt`: every row's source value transforms to the partition
  value, so the transform of the lower bound and of the upper bound must both be it —
  `transformBridge` (the pruning bridge, `internal` now) for `identity`, `year`, `month`, `day`,
  `hour` and `truncate`; `BucketTransform.bucketOf` for `bucket[N]` where the bounds are one
  value, since a range of values says nothing about a bucket; `void` records nothing. Exact
  for a number, a date or a timestamp; **contained for a string**, whose bound is a sixteen-
  character prefix and an incremented one, so the value is held to lie between them — the
  statistics check's one-sidedness, said in the reason. A null partition value means every
  row's source is null, and a non-null one that no row's is: a file with `null_value_count > 0`
  under `region=eu` is a disagreement, since Iceberg files a null under the null partition.
  Paimon's `_PARTITION` is identity by name against `_VALUE_STATS`, with the row count as the
  value count. Both file panels draw `Partition Against Bounds` under the partition (metadata
  only, no click; `partition-bounds-disagreeing` is the planted capture), and the integrity
  report lists a difference under `FILE_PARTITIONS` per entry — per entry, since a rewritten
  manifest carries its own copy of both figures. `PartitionBoundsCheckTest` holds every
  partitioned entry of every fixture on both formats to agreement, requires every transform the
  corpus carries on the agreeing side (`parted`'s one-row files make even `bucket` decidable),
  and plants each way the two can disagree; a bucket count off by one and a containment rule
  applied to numbers were each run and caught
- **What a positional delete file removes is counted by DuckDB, behind a button.**
  `SampleRowReader.queryPositionalDeleteTargets` runs `GROUP BY file_path` over the delete file's
  own rows, so what crosses back is one row per targeted data file whether the file holds one
  position or four hundred thousand — grouping in this process would pull the whole file into
  memory to produce a handful of counts. Nothing in the metadata answers this: `record_count` is
  how many positions the file holds and `referenced_data_file` exists only when the writer made
  one file per target, so the breakdown is the file's contents. It sits behind an action for the
  same reason `deletionVectorLoader` is a lambda — a graph is built for every artifact the
  metadata names, and reading each delete file at build time is a file open per delete on a table
  where most are never looked at. The counted total is put beside the manifest's `record_count`,
  and `PositionalDeleteTallyTest` is where that comparison is asserted on `mor`'s real
  Spark-written deletes. **The result state is one a click produces**, so
  `PositionalDeleteTargets` takes `startRequested` (the `sectionCollapse` rule) *and* an
  `onSettled` callback: the read is genuinely async, an `ImageComposeScene` only advances its
  dispatcher when rendered, and sixty frames in a tight loop finish long before a DuckDB query
  does — the first capture attempt was a PNG of the loading line. `renderUntil` polls with a
  deadline and fails rather than capturing a spinner
- **What an equality delete file removes is counted the same way, and the candidates come from
  the pairing.** An equality delete names no target — the metadata can rule a data file *out*
  (sequence, partition, bounds) and never in — so `service/EqualityDeleteTargets.kt` opens every
  candidate `deleteReach` leaves at `mayReach` for the delete at one snapshot and counts, per
  data file, the rows some row of the delete equals on every equality column: both files
  projected onto the snapshot's schema by field id (`FileProjection`, so `eqren`'s delete holding
  `name` joins the table's `label`), `IS NOT DISTINCT FROM` as Iceberg compares, one `EXISTS`
  statement per candidate — `LiveRowCount`'s join asked from the delete's end. A delete every
  candidate answers zero for **removes nothing**, which is the equality kind's dangling and the
  one thing the metadata cannot reach; a delete the pairing leaves no candidate for is dangling
  by the metadata alone and nothing is read. The scope is a commit: `EqualityDeleteTargetsSection`
  on the delete file's panel counts at the newest drawn, unexpired snapshot listing the file's
  manifest (`newestSnapshotListing`, walked over the graph's structural edges — a manifest
  carried forward is listed by every later snapshot, and the newest is where the delete is still
  live if anywhere), through that snapshot's `readInput`, and says which; a delete that snapshot
  no longer pairs is said to be not live there. `EqualityDeleteTargetsFixtureTest` holds it to
  the scripts: `eqdel` one row from each of two files, `eqren` the same through the rename with
  the later row not a candidate, `eqpart`'s partition-keyed delete one row from the `p=y` file
  alone and its global one from each of three, `fup`'s commit-2 delete `(2, b)` from commit 1's
  file and its commit-1 delete paired with nothing — and, on every table, no delete matching
  more rows of a file than `LiveRowCount` removes from it. `equality-delete-targets` and
  `-dangling` are the captures
- **A sampled row is the file's, and what a read returns for it is projected onto the current
  schema by field id — the rule every Iceberg reader applies and the card does not.** The card
  prints the file's columns under the file's names, which on a table that evolved after the file
  was written is not what a query returns: `evolved`'s first file holds `name`, a column renamed
  to `label` and then dropped, and lacks `note`; `defaults`' first file predates `region` and
  `score`. `model/ReadProjection.kt` (`projectRow`) places each cell by the file's own field ids —
  a Parquet footer's `field_id` per top-level column, walked past a struct's children by the
  children counts `parquet_schema` lists; an Avro header's `field-id` prop, read with
  `getObjectProp` because it is a JSON number — against the newest metadata's current schema: a
  renamed column reads under its new name, a dropped one is listed as *not read* with the value
  the file holds, an added one reads as its **`initial-default`** (v3; `TableSchemaField` /
  `NestedField` carry `initial-default` and `write-default` now, and the metadata panel's schema
  table draws both where any field records one) or as null, and a column recording no field id
  is *unmatched* — a read resolves it through a name mapping this does not apply. `RowNode.readAs`
  is a `DeferredRead`, since the footer is a read; `UnifiedDataFile.fieldIds` is its lazy source.
  `ReadAsSection` on the row panel is drawn only when the projection differs from the file, with
  the count in its title; the IDE strip fills a `Read as` row the way it fills `History`. The
  oracle is Iceberg 1.10's own read of `defaults` — `1 alpha eu 0 / 2 bravo eu 0 / 3 charlie us 7`,
  printed by the script — and `ReadProjectionFixtureTest` holds the first two rows to it; the
  same script shows `updateColumnDefault` moving `write-default` to `us` and leaving
  `initial-default` at `eu`, which is the difference between the two figures
- **Every DuckDB read of a data file under a filter goes through the file projected onto the
  schema, and a file that records no field ids is placed through the name mapping.**
  `SELECT * FROM read_parquet(?) WHERE …` addresses a file by its own column names, and a
  filter names the schema's: on `evolved`, `note = 'fifth'` came back as a DuckDB *error* on the
  two files that predate `note`, where a read returns their rows with `note` null — and
  `note IS NULL` is true of every row in them, which no error can say. `service/FileProjection.kt`
  builds the `FROM` a lookup (`RowLookup.readMatches`), a live-row count's equality join
  (`LiveRowCount`, both the data file and the delete file) and the statistics check
  (`StatsCheckReader`, its placement) run over: each schema field aliased from the file column
  `placeFileColumns` places for it — the file's own field id first, the table's
  `schema.name-mapping.default` (`model/NameMapping.kt`) for a column recording none, which is
  every file `add_files` or `migrate` registered — a field the file lacks as its
  `initial-default` bound and cast to the column's type, or `NULL`. `migrated` is the fixture:
  a plain-Spark Parquet file brought in with `add_files`, then `RENAME COLUMN name TO label`, and
  the rename **appends** `label` to the mapping's names for field 2 (`["name", "label"]`), so a
  filter on `label` reads the file's `name`. Three more things it settled. **`add_files` records
  the source's `file:/wh/plain-files/…` URI**, and compared raw against the manifest's `/wh/…`
  prefix it shared nothing and was rebuilt as `<table>/file:/wh/…`; the resolver normalises
  both sides now, and the file lands under `example/iceberg/plain-files/` beside the table, the
  `extdata` rule. **`add_files` appends a manifest, and a `manifest_file` carries no byte
  total**, so the commit's summary has `added-records` and no `added-files-size`, and
  `total-files-size` starts at 0 and stays short by the registered bytes on every later commit
  (`SnapshotSummary.MetricsUpdate.addedManifest` at 1.8.1 adds counts only) — the integrity
  check's `SNAPSHOT_TOTALS` finds it (`0` against `916`, then `943` against `1859`), and
  `IntegrityFixtureTest` / `SnapshotTotalsTest` hold `migrated` to exactly that rather than to
  agreement. And the manifest `add_files` wrote still names field 2 `name`, so the *statistics*
  check matched the file by name even before the mapping; it is a read that needs it.
  **The mapping is a tree and is applied as one.** `NameMapping.applyTo` fills every id a
  file's column tree records nowhere the way Iceberg's `ApplyNameMapping` does (1.8.1): a
  struct's field by its name under the struct's mapped field, a list's element and a map's key
  and value by role — the walk normalises those to `element`, `key` and `value` whatever the
  file calls them, and `MappingUtil.create` writes them under those names. `FileProjection` and
  `projectRow` place the nested fields off that filled tree, so on `migdeep` — `migrated` with a
  struct, a list of structs and a map, then `RENAME COLUMN addr.city TO town`, `ADD COLUMN
  addr.country` and `RENAME COLUMN items.element.sku TO code`, each of which updated the
  mapping's tree — `addr.town = 'Ankara'` finds the plain file's row and its `addr` reads
  `{'town': Ankara, 'zip': 6000, 'country': NULL}`. Before this the top level placed through the
  mapping and every field *inside* the struct was looked up by an id the file did not have, so
  the struct read as all-null on exactly the files a migrated table is made of, with nothing
  failing; `MigratedNestedFixtureTest` is the regression, and reverting the two call sites
  makes it fail with the all-null struct
  **An equality delete file is read the same way**, because it is a Parquet file whose columns
  are named as the schema named them when it was written and a scan matches it by field id
  (`equality_ids`): `eqren` is `eqdel` with `name` renamed to `label` *after* the equality
  delete on it, and read by name the delete file answered `label` with an error, so id 2 and
  6 came back *not decided* where Spark deletes them. `RowLookup.equalityMatches` projects the
  delete file now, `decide` carries the schema and mapping for it, and the row panel puts the
  row's cells under the schema's names — `RowNode.cellsForRead`, the projection's cells with an
  absent column null, else the card's — since the delete's columns are the schema's and the
  card's are the file's; `GraphModel.newestIcebergMetadata()` is where both panels get the
  metadata to read under. `eqren`'s row 8 is the contrast: `label` bravo, written after the
  delete at a higher sequence number, which Iceberg's own plan does not attach the delete to
  (`deletes.txt`) — Spark reads `1 4 5 7 8`, and `RowLookupFixtureTest`, `RowFateFixtureTest`
  and `LiveRowCountFixtureTest` hold the lookup, the panel's decision and the count to it
- **A Paimon row is projected the same way, and its columns are placed by the schema the file's
  own `_SCHEMA_ID` names — never by an id inside the file.** Paimon evolves a read from the
  file's schema id (`SchemaEvolutionUtil`), so `paimonFileColumns` in `model/PaimonPruningBridge.kt`
  gives each physical column the id *that* schema gives its name and a system column (`_KEY_*`,
  `_SEQUENCE_NUMBER`, `_VALUE_KIND`) none; the ids a Paimon Parquet file records happen to be the
  schema's, and a Paimon **Avro** file records none at all — the first version placed by the
  file's ids and `pav`'s lookup found nothing. `paimonSchemaAsIceberg` puts the latest schema in
  the shape `projectRow` and `FileProjection` read, with a field's `defaultValue` carried as a
  **write default and no initial default**: a Paimon default (`ALTER COLUMN … SET DEFAULT`,
  `DataField.defaultValue` in the schema JSON, `PaimonField.defaultValue`) is filled in when a
  write omits the column and is not applied on read — the first run of `paimon-pse.sql` set
  `fields.w.default-value = 7` as a table option and Paimon 1.3's read still returned null for
  every row it could have applied to. So `PaimonUnifiedDataFile.fileColumns` and
  `PaimonGraphBuilder`'s `RowNode.readAs` project onto the latest schema on `main` (a row node
  is built once per file, whichever snapshots list it; none on a data-evolution table, whose
  read is a stitch), `PaimonRowLookup.readMatches` reads the file through `FileProjection.of`
  with the system columns passed through under their own names (`passThrough`) — the merge is
  decided on them, and five of the lookup's fixture tests fail without it — and the Paimon
  schema panel draws a `Default` column where any field records one. `pse` is the fixture, an
  append table because a primary-key table's compaction rewrites the old file under the new
  schema and leaves nothing to read across the evolution (`se`): `1 a null / 2 b null / 3 c 30 /
  4 d 7`, the first file's `v` read as `label` and its missing `w` as null, the 7 the DDL
  default put into a row that omitted `w`; `PaimonReadProjectionFixtureTest` holds the
  projection, the placement on both `pse` and `pav`, and the lookup on `label`, `w IS NULL` and
  `w = 7` to it. **A key-value file's system columns are placed by id too, and a bucket read is
  a `UNION ALL` of projections.** Paimon 1.3.1 lets a *primary key* be renamed (`SchemaManager`
  guards partition keys only, and `primaryKeys` follow), so a bucket holds `_KEY_k` in one
  file and `_KEY_id` in the next for one key — which the first version, passing `_`-columns
  through under their own names, asked every file for `_KEY_id` and hit `Binder Error:
  Referenced column "_KEY_id" not found` on the old one. `PaimonSystemColumns` carries
  `SpecialFields`' ids — a key field at `KEY_FIELD_ID_START (1073741823) + field id`,
  `_SEQUENCE_NUMBER` at `Integer.MAX_VALUE - 1`, `_VALUE_KIND` at `- 2` — `paimonFileColumns`
  derives them from the file's own schema, `paimonSchemaAsIceberg(schema, systemColumns =
  true)` leads a primary-key schema with them (`PaimonReadInput.readSchema`), and
  `PaimonRowLookup.BucketSources` is the bucket's files each projected onto it, which
  `latestPerKeySql`, `sequenceGroupRecords` and `readMatches` all read through and bind
  through (`FileProjection.of` gained `filename` for the `UNION ALL`). The row panel's `Merge`
  asks the key under the schema's name from `RowNode.cellsForRead`, since the card's is
  `_KEY_k`. `pkr` is the fixture — Paimon reads `1 A / 2 b / 3 c` across the rename — and
  `PaimonRowLookupFixtureTest` holds key 1's old record to superseded by the file written after
  the rename. A data-evolution split's stitch (`readSplit`) goes through the same projections,
  one per file of the split, joined on `file_row_number` — `der` is where that mattered.
  **A nested type is an object in the schema JSON, and the nested fields evolve by id too.**
  `PaimonField.type` was a `String`, and a `ROW`, `ARRAY`, `MULTISET` or `MAP` is written as
  `{"type": "ROW", "fields": [...]}` (`DataTypeJsonParser` at 1.3.1, `NOT NULL` in the head
  string) — so every schema of a table with any such column was a read error and the table
  opened as nothing else, on the ordinary shape of a table with an address column.
  `PaimonFieldSerializer` reads either form into `PaimonType` (a tree; a row's fields are
  `PaimonField`s with ids of their own) and `type` is Paimon's SQL spelling of it
  (`ROW<town STRING, zip INT, country STRING>`), so every reader of the string sees a type.
  Paimon evolves inside a row by `DataField.id()` (`SchemaEvolutionUtil.createRowCastExecutor`,
  arrays and maps through their element), so `paimonSchemaAsIceberg` carries the tree as a
  struct with those ids — the element, key and value at the ids `SpecialFields` derives
  (`base + parent × 1024 + depth`, which is the `536875008` the Parquet footer records on an
  array's element) — `paimonFileColumnTree` places a file's tree by name under its own schema
  at every level, and `FileProjection` / `projectRow` rebuild the struct exactly as on Iceberg.
  `pne` is `pse` one level down: `RENAME COLUMN addr.city TO town`, `ADD COLUMN addr.country`,
  `RENAME COLUMN items.element.sku TO code`, Paimon's read printed in the script; the schema
  steps name the change where it happened (`renamed addr.town: city → town`, `renamed
  items.element.code`) rather than a type change on the parent, since `paimonFieldChanges`
  recurses into a row and compares everything else by its spelling without nullability.
  **Both schema panels list nested fields as rows.** `model/SchemaFieldRows.kt` walks either
  schema depth-first into one `SchemaFieldRow` per field — the dotted path a filter and
  Iceberg's metadata tables use, the id, a container's kind alone (`struct`, `list`, `map`;
  `ROW`, `ARRAY`, `MAP`) with its fields as the rows under it — and `SchemaFieldsTable` in
  `ui/NodeDetails.kt` draws it on the metadata panel and the Paimon schema panel. The Iceberg
  table printed a nested type as its JSON and the Paimon one as `ROW<…>` in one cell, which
  hid the one fact about a nested column a reader comes for: the id it is placed and renamed
  by. A Paimon element, key or value is listed at the id its Parquet writer derives
- **A sampled row's position is asked for, not inferred.** DuckDB is given
  `read_parquet(?, file_row_number = true)`, and `UnifiedRow.position` carries the answer as
  something separate from the row's cells — it is DuckDB's statement about the file, not a column
  the table declares. That position is the coordinate an Iceberg positional delete and a v3
  deletion vector both address, so it is what `RowNode.isDeletedByVector` is decided against;
  taking the row's ordinal in the result set instead would be a guess about scan order that
  nothing in the result could contradict. The set of deleted positions reaches the row from
  another node — the vector is a file node under some manifest, found by its
  `referenced_data_file` — through an index built on first use, one vector opened per drawn data
  file rather than every `.puffin` in the table. A deleted row card carries the word, the strike
  and the fade: green at full strength is the colour of a live row, which would be colour arguing
  against the label printed on it. **A positional or equality delete is asked behind a click on
  the row's panel**, because either is a file read: `RowDeletesSection` takes the row's parent
  file, the delete files `deleteCandidatesFor` leaves for it — the same pairing the file's own
  panel lists — and `RowLookup.fateOf`, the decision the lookup makes for a hit with the row's
  position and cells already in hand. The v2 merge-on-read shape Spark writes is the common one,
  and until this the panel's `Deleted` row said *not by a deletion vector* of a row a positional
  delete had removed — it now says how many delete files the pairing leaves for the file and that
  they are asked under `Delete Files`, from the same `rowDeleteCandidates` the section draws from,
  so the two lines cannot disagree. `RowFateFixtureTest` holds `mor`'s id 7 to deleted under the compacted file
  and live under the copy the compaction removed — the delete written after it does not reach
  that file — and `eqdel`'s 2 and 3 to their two kinds. `PaimonRowMergeSection` is the Paimon
  twin on the same panel: a record is a version of a row and its fate depends on the key's
  other records in other files, so it runs the table's row lookup for the record's own key,
  leads with the record's line and lists the key's other records under it — `lk`'s superseded
  record is the capture. On a data-evolution table the same section is `Read As`: an append
  table merges nothing, but a whole file's cells on a patched column are the values a patch
  replaced, so `PaimonRowLookup.stitchedRowAt` reads the split at the row's position and the
  panel prints the row a read returns with each patched column's file named
- **A deletion vector is decoded, and decoded lazily.** `service/PuffinReader.kt` reads the
  Puffin container and the `deletion-vector-v1` blob inside it — a 4-byte big-endian length, the
  magic `D1 D3 39 64`, a 64-bit "portable" Roaring bitmap, and a 4-byte big-endian **CRC-32**
  (not CRC-32C; the fixture's own bytes settled that before any code shipped). It is written
  against the two published specs rather than against the fixture, because the fixture holds
  exactly one shape — one array container, one position — and a decoder written from that agrees
  with itself and fails on the first table with more than 4,096 deleted rows in a 64k block.
  `FileNode.deletionVectorLoader` is a `DeferredRead`, not a value: the graph is built for every
  artifact the metadata names and drawn for a page of them, so reading every vector at build time
  would open a file per delete on a table where most are never looked at. **A deferred read is
  kept out of the node's identity, and `DeferredRead` in `GraphTypes.kt` is what makes that
  true** — a bare `private val` lambda does not, because a private primary-constructor parameter
  is still a component of a data class's generated `equals`, so two nodes for the same entry
  built by two graph builds compared unequal while a comment claimed the opposite. Any future
  deferred read on a node goes through the same type; `DeferredReadTest` pins it.
  **Two recorded figures sit beside what was decoded**,
  for the same reason `manifestTallies` exists: the blob's own CRC-32, and the *manifest's*
  `record_count`, which the spec requires to equal the cardinality and which a scan plans against
  without opening the Puffin file at all. Both are passed in by the builder, not read here.
- **A statistics file is read as a record, and its blobs are read as rows.** `statistics` and
  `partition-statistics` in `metadata.json` were `List<JsonElement>` and rendered as one JSON blob
  per cell, which was invisible because every fixture carried `[]` — `docs/fixtures/stats.sql`
  exists so they are exercised full. The shape that matters is that the list is *files*, each
  holding *blobs*, and the question a reader has is about neither: it is "how many distinct values
  does this column have", which `model/TableStatistics.kt` answers as one row per blob. **A blob's
  `fields` are field ids resolved against the schema its own snapshot used**, never the table's
  current one — the same rule that decodes a manifest against the partition spec it records, and
  for the same reason: a statistics file describes one commit, and a column renamed after it would
  otherwise put a name against a figure never measured for it. A field no schema names is printed
  as its id rather than guessed at. The `ndv` a `apache-datasketches-theta-v1` blob declares is a
  *property string*, and it is the figure a planner uses without opening the sketch. **The sketch
  is decoded too, because it says what the figure is** (`model/ThetaSketch.kt`): a compact theta
  sketch keeps every hash while a column's distinct values fit its nominal entries (4,096 by
  default) and the count is then *exact*; past that it keeps the hashes below a threshold θ and
  the count is `retained ÷ θ`, an *estimate* — `ndv 20158` on a column of 20,000, with nothing in
  the record saying which. The layout is `PreambleUtil`'s (datasketches-java 6.1.1, serialization
  version 3): a preamble of 1, 2 or 3 longs by what the sketch holds — empty; a single item with
  its one hash; exact with the retained count and the hashes; estimating with θ at byte 16 — in
  the writer's byte order, which a flag bit names. `PuffinReader.readBlob` reads the blob and
  decompresses `zstd` (what `PuffinWriter` compresses a sketch with; LZ4 refused by name), the
  builder decodes each theta blob with the footer (`StatisticsFileFooter.sketches`), the panel's
  `Sketch` column says `exact, 7 hashes` / `estimate, 4,096 hashes kept below θ 0.2032` / `single
  value` / `empty`, and `StatisticsFilesCheck` holds the sketch's own `(long) estimate` to the
  recorded `ndv` as a second figure per blob. `ndv` is the fixture — 20,000 distinct ids, seven
  buckets, one value, an all-null column: the four preamble shapes in one file — and its oracle is
  the writer's own `ndv` per blob, which the decoded estimate reproduces to the integer; a θ
  moved by a tenth of a percent fails it
- **And the record is shown against the file it describes**, the same rule as `manifestTallies` one
  level up. `metadata.json` carries a *copy* of the blob metadata so a planner never has to open
  the `.stats` file, which is precisely what lets the two drift: a statistics file removed by an
  orphan-file cleanup leaves its record behind and nothing on the read path notices.
  `MetadataNode.statisticsFooters` is a `DeferredRead` — opened on the first render of that panel,
  not at build time, where it would be a file open per metadata version of the table — and the
  path resolves recorded-first like a manifest list's, which is what opens it for a table written
  at some container's `/wh` or copied down from a bucket. `StatisticsBlobRow.fileRead` is carried
  rather than inferred from the file-side fields being null, because **"the file was not read" and
  "the file was read and holds no such blob" would otherwise look identical**, and the second is
  the one that means the table is pointing a planner at statistics that are gone. The file also
  answers three things the record cannot: each blob's compressed size, its codec, and `created-by`.
  **The record's two lengths are checked against the file too** — `file-size-in-bytes` and
  `file-footer-size-in-bytes`, which Iceberg's `PuffinReader` takes as given (1.8.1): the footer
  is read as the last `footerSize` bytes of `fileSize` and required to be magic + payload +
  the 12-byte struct, so either figure wrong is a failed read of the statistics file.
  `PuffinReader.readSizes` measures both off the trailer (`PuffinFileSizes`; the footer length is
  from its leading magic to the end, which is what `PuffinWriter.footerSize` wrote),
  `StatisticsFileFooter.sizeOnDisk` / `.footerSizeOnDisk` carry them, the metadata panel's `Size`
  and `Footer Size` rows read `recorded, the same in the file`, and `checkStatisticsFiles` counts
  them among the figures and lists a difference under `STATISTICS_FILES`
- **A partition statistics file is the same shape one level over, and its rows are Parquet.**
  `partition-statistics` in `metadata.json` names a file per snapshot and nothing more; the
  figures — one row per partition, `data_record_count`, `data_file_count`, the size, the delete
  counts, `last_updated_snapshot_id` — are inside it, which is what a planner reads instead of
  walking every manifest. `model/PartitionStatistics.kt` reads them through the same DuckDB
  connection a data file's rows go through (`SampleRowReader.queryPartitionStats`, with the
  `partition` struct rendered `p=eu` the way a path carries it), under `MAX_PARTITION_STATS_ROWS`
  rather than the sample cap, since a table has as many rows here as partitions.
  `MetadataNode.partitionStatistics` is a `DeferredRead` for the reason `statisticsFooters` is,
  and the panel puts the size on disk beside the size the record claims. `pstats` is the fixture,
  written with the 1.10 runtime because `compute_partition_stats` does not exist in 1.8.1, and it
  has **two oracles**: the writer's own `pstats.partitions` output, printed by the script, and this
  app's live-file walk of the current snapshot grouped by partition — two ways of counting one set.
  `total_record_count` is optional in the spec and 1.10 writes it null, which the panel says
  rather than printing a figure
- **Pruning has two stages and they prune on different things.** `evaluateScan` in
  `model/ScanPruning.kt` returns a `ScanPlan` carrying both: a manifest is ruled out by the
  partition summaries its list records, a **file** by the `lower_bounds`/`upper_bounds` it records
  about its own columns. Only a partitioned column reaches the first; every column reaches the
  second, which is why `prunableColumns` offers the union and why `id > 1000` on an unpartitioned
  table is now a question this answers. The file stage needs no transform bridge — a column
  statistic's bounds *are* the source values — and it can settle one term the manifest stage never
  can: `IS NOT NULL` is proved empty when `null_value_count == value_count`. **The two are composed
  in one function on purpose**: a scan that ruled a manifest out never opens the entries inside it,
  so a file under it is `NOT_REACHED` and not `SKIPPED`, whatever its own bounds say. Reporting it
  as skipped would credit the wrong term and double-count it against the file stage. **Both
  stages are held to Iceberg's own plans**: `docs/fixtures/iceberg-scan-plans.scala` runs
  `table.newScan().filter(expr).planFiles()` on 1.8.1 over `parted`, `respec`, `evolved`, `pstats`
  and `mor` — `ManifestEvaluator` over the partition summaries and `InclusiveMetricsEvaluator`
  over the file bounds, the two `evaluateScan` reproduces — and prints the data files each of 41
  plans opens; `IcebergScanPlanTest` requires every file a plan opens to be *would be read* here,
  which is the direction that loses rows, and pins that all 48 filtered plans agree file for file.
  Every other pruning test reads its expectation off the script that wrote the rows, which is an
  oracle for the rows and not for the planner: a wrong skip of a file holding no matching row
  passes it. An `Or` proved by one branch — the unsound reading — is caught by `id IN (1, 2)` on
  `parted` skipping the two files Iceberg opens
- **How many tasks a read takes is planned the way `TableScanUtil.planTasks` plans them, and
  held to the planner on every table.** `model/ScanTaskPlan.kt` reads `BaseTableScan.planTasks`
  at 1.8.1: `splitFiles` cuts each data file — a Parquet, ORC or Avro file with well-defined
  `split_offsets` (strictly ascending, the last below the file's size, #8925) into **one split
  per row group whatever the target size**, any other into `read.split.target-size` (128 MiB)
  slices, an unsplittable format or an empty file left whole — then each split weighs the
  greater of its bytes plus its paired delete files' content bytes (a vector at its blob,
  `ScanTaskUtil.contentSizeInBytes`) and `(1 + delete files) × read.split.open-file-cost`
  (4 MiB), and `binPack` packs them to the target with `read.split.planning-lookback` (10) bins
  open, the heaviest closed first; a task is a bin, and adjacent splits of one file are joined
  back into one entry (`BaseCombinedScanTask`, `TableScanUtil.mergeTasks`). The pairing is
  `deleteReach`'s, `mayReach` included, as the rewrite's is. Spark's `adjustSplitSize` sits
  beside it (`adjustedSplitSize`): under `read.split.adaptive-size.enabled`, with fewer
  target-size splits than the job's parallelism, the target becomes the greater of the scan's
  bytes over the parallelism and 16 MiB, so a table small enough for one task at 128 MiB reads
  as a task per 16 MiB of weight. Two things the run settled: **a row group is a split before it
  is a task**, so `rgs`'s thirteen row groups are fourteen splits paying fourteen open costs —
  56 MiB into one task, four partitions under Spark's 16 MiB, seven tasks at an 8 MiB target;
  and **with several data manifests the files arrive in the worker pool's order**
  (`ManifestGroup.planFiles` over `ThreadPools.getWorkerPool()`), so the packing follows an
  order this cannot know — the oracle prints the default plan twice, and 24 tables packed
  differently with the same counts. The third part of `docs/fixtures/iceberg-scan-plans.scala`
  prints every table's tasks under the defaults (twice), `split=8MiB` and `split=32KiB cost=0`,
  and Spark's partition count at parallelism 200, into
  `core/src/test/resources/iceberg-scan-plans/tasks.txt`; `ScanTaskPlanTest` holds the count
  everywhere, the packing where the snapshot lists one data manifest, and the partition count.
  `LiveFile` carries `format` and `splitOffsets` for it. The Iceberg snapshot panel's `Scan
  Tasks` (`ui/ScanTasksSection.kt`) draws the plan under the table's `read.split.*` off the
  newest metadata — one row per task entry, a parallelism field on the Spark line it decides,
  the packing caveat where the snapshot lists several data manifests — and under the table
  panel's filter a second plan over the files the scan leaves, the `Rewrite` section's `where`
  rule; the table panel's pruning headline says how many tasks the filtered read takes at the
  current snapshot, off the maintenance input's walk the summary above it already ran. The
  headline is `ScanTaskPlan.describe`, which the IDE strip prints too as a deferred `Scan tasks`
  row on an unexpired snapshot (`GraphTree.SCAN_TASKS`, with `describeSpark` at the strip's
  fixed parallelism of 200) — a walk, so not in `details`
- **The Paimon twin plans splits per bucket, and Spark repacks the raw ones by a bound the
  vectors are charged to but not counted in.** `model/PaimonSplitPlan.kt` reads
  `SnapshotReaderImpl.generateSplits` at release-1.3.1: the read files ([`PaimonReadInput.readFiles`],
  level 0 left out where a batch read skips it) grouped by partition and bucket in plan order,
  each bucket cut by the table's `SplitGenerator` — a primary-key table's `MergeTreeSplitGenerator`
  packs the files whole, every split raw, when every one is above level 0 with no `-D` row and
  the table has deletion vectors, is `first-row`, or holds them all at one level, and otherwise
  cuts them into sections of intersecting key ranges (the `paimonIntervalSections` the compaction
  and the raw-convertible rule already use) and packs the sections, a split raw only when it
  holds one file; an append table's `AppendOnlySplitGenerator` sorts by `_MIN_SEQUENCE_NUMBER`
  and packs; a data-evolution table's `DataEvolutionSplitGenerator` packs the groups sharing a
  first row id, sorted by it then by `_MAX_SEQUENCE_NUMBER` descending. Packing is
  `BinPacking.packForOrdered` (`packForOrdered`, shared with `paimonRawConvertible` now) to
  `source.split.target-size`, an item weighing its bytes or `source.split.open-file-cost`,
  whichever is more: never reordered, and an item past the target on its own is a split of one.
  `PaimonLookupFile` carries `fileSize`, `deleteRowCount`, `minSequenceNumber` and `keyRange`
  for it. **Spark then plans its input partitions from the splits** (`ScanHelper.getInputPartitions`,
  `paimonSparkPartitions`): a split that is not raw-convertible is a partition of its own; the
  raw splits' files are walked in order and repacked under
  `min(source.split.target-size, max(open cost, Σ(fileSize + openCost) over the raw files /
  minPartitionNum))` — `spark.sql.files.minPartitionNum`, else `spark.sql.leafNodeDefaultParallelism`,
  else `sparkContext.defaultParallelism` — each file charged its size, the open cost, **and its
  vector's length under deletion vectors**, which is charged to the partition and left out of
  the bound: so at a parallelism of one `dv`, `ad` and `pid` read as two partitions of two files
  where a table without vectors reads as one, and at 200 the bound is the open cost and every
  raw file is a partition. `docs/fixtures/paimon-scan-splits.scala` prints every checked-in
  table's splits — bucket, rawness, files — and the DataFrame's partition count at parallelism 1
  (`local[1]`) and 200 (`spark.sql.leafNodeDefaultParallelism`) into
  `core/src/test/resources/paimon-scan-plans/splits.txt` (the run needs the Paimon catalog confs:
  the image's default catalog is a REST catalog at a host that is not there, and a read by path
  resolves through it), and `PaimonSplitPlanTest` holds all 62 tables to it on both counts;
  the two clauses the corpus cannot tell — `oneLevel`, and the bound from the raw bytes alone —
  are pinned on synthetic buckets, since dropping either passed every table. The Paimon
  snapshot panel's `Scan Splits` (`ui/PaimonScanSplitsSection.kt`) is the `Scan Tasks` shape —
  one row per file under its split, raw or merged, the parallelism field on Spark's line, the
  filtered plan under the table panel's filter — and the pruning headline on a Paimon table
  panel says how many splits the filtered read takes at the latest snapshot. `PaimonSplitPlan.describe`
  and `PaimonSparkPlan.describe` are the headline on both shells, the IDE's as a deferred
  `Scan splits` row (`GraphTree.SCAN_SPLITS`) on a snapshot with a replay
- **A filter's column binds by field id through the current schema, the way a scan binds it,
  and a nested leaf is named by its path.** `ColumnBinder` in `model/ScanPruning.kt`:
  `BySchema` resolves a column to the current schema's field id (`IcebergSchemaModel.idOfPath`
  — `label`, or `addr.town`) and a manifest's partition source and a file's statistics are then
  matched by that id; `ByName` is what a graph with no schema drawn (the synthetic tests) falls
  back to. Matching by name — the only rule until this — stopped pruning at the first rename:
  `eqren`'s two older manifests still call field 2 `name`, so `label = 'alpha'` evaluated
  nothing on them and the app read three files where Iceberg's plan opens one, and
  `prunableColumns` listed `name` and `label` as two columns of one table. Now the columns are
  the current schema's leaves by path, each once (`prunableColumnsOf`), and a column the schema
  lacks is *not evaluated* with the reason on screen rather than matched against whatever an
  old manifest called it. Nested columns arrived with the same change, and `deep` is their
  fixture — a struct, a list and a map, `addr.city` renamed to `addr.town` and `addr.country`
  added after the first file: Iceberg records bounds and counts per **leaf** id, so
  `fieldsById` now descends into a list's element and a map's key and value (`tags.element`,
  `props.key`, `props.value`, ids 8–10), `pathsById` / `pathOf` name every field by its dotted
  path, `ColumnStats.columnName` is that path, and `TableMetadata.fieldsEverDefined()` is the
  one definition of "every field any schema defined, newest winning, by path" that the builder
  and the file-statistics sweep both take (they had drifted: the sweep's oldest definition won).
  Two things `deep` recorded that a reading would not predict: **an empty list or map counts as
  one null element** in `value_counts` / `null_value_counts` (`['a','b'], ['c'], []` is 4 and 1),
  and a file written before a column existed records nothing for it, which Iceberg reads as
  "cannot prune" (`addr.country = 'TR'` opens both files) — where **Paimon reads the same file
  as null in every row**: `AppendOnlyFileStoreScan.filterByStats` keeps a filter on a field the
  file predates (`keepNewFieldFilter = true`) and `SimpleStatsEvolution` evolves the stats with
  `nullCount = rowCount` for it, so `w = 7` skips `pse`'s first file and `w IS NULL` keeps it;
  `paimonEvolvedColumnStats` adds those all-null statistics for every column the file's own
  schema lacks — its schema, not its `stats-mode`, so `sm` stays unevaluated. Paimon's
  partition summaries bind by id too (`PaimonPartitionValue.fieldId`, carried out of
  `decodePaimonRow`). Both oracles were rerun: `eqren` and `deep` on the Iceberg side (48 cases),
  `pse` and `pkr` on the Paimon side, every case agreeing file for file. The row lookup reads a
  nested leaf as struct access (`quoteSqlColumnPath`: `"addr"."zip"`, the type through
  `idOfPath`), and **a rename inside a struct is read through the file's struct rebuilt by
  id**: `SampleRowReader.fileColumnTreeOf` reads a file's columns as a tree (`FileColumn` —
  Parquet's `parquet_schema` walked by children count with the `LIST` wrapper and the `MAP`
  `key_value` folded away, an Avro schema by its `field-id` / `element-id` / `key-id` /
  `value-id`), and `FileProjection` places a struct's fields by id the way it places the
  top-level ones, emitting `struct_pack(town := f.addr.city, zip := f.addr.zip, country :=
  CAST(NULL AS VARCHAR))` where the file's shape is not the schema's and the bare column where
  it is; a list's element and a map's key and value go through `list_transform` with DuckDB's
  `lambda` form. So `addr.town = 'Ankara'` finds the two rows in the file written when it was
  `city`, and `addr.country IS NULL` the three rows that predate the column. The tree is the
  one reader and the flat map is its top level, so nothing that placed by name changed. The
  row panel's `Read As` rebuilds the same struct from the DuckDB value the card holds
  (`projectRow` over the tree: a `java.sql.Struct`'s attributes are in the file's field
  order, matched to the schema's fields by id and printed in DuckDB's own spelling), marks the
  cell `rebuilt` so the section is drawn and says why, and leaves a value whose shape is the
  schema's exactly as DuckDB prints it — `row-node-read-as-nested` is the capture. What is
  still by name: a map's key and value on the row panel, left as they print
- **A filter is a boolean expression, and `NOT` is removed before anything is evaluated.**
  `model/ScanFilter.kt` holds `Term`/`And`/`Or`/`Not`; `evaluateScan`, `evaluatePruning` and
  `evaluateFilePruning` each take one, and the list form every existing caller passes is wrapped
  as a conjunction so behaviour is unchanged. The rules follow from pruning being a **one-sided
  proof** — bounds can show an artifact *cannot* hold a matching row and can never show it does.
  So an `And` is proved by one branch, an `Or` only by every branch, and **`Not` is rewritten
  away**: negating a one-sided proof yields no proof, so a `Not` left in the tree would silently
  stop the pruning underneath it. `pushNegation` does De Morgan through the connectives and
  `PredicateOp.negated` at each leaf, which is what Iceberg's own `Expressions.not` does and is
  sound with nulls for the same reason SQL's is. **The predicates are evaluated once and the
  verdict folded over the tree afterwards**, not during: folding as it evaluates would skip the
  branches an `And` short-circuits, and the panel could then not say why the other half was never
  looked at. A `Not` that somehow reaches the fold answers "might match" rather than being guessed
  at — the absence of a proof is the only safe answer, and a wrong skip is the one pruning bug
  that loses rows
- **There are two ways to write the filter, and which one is shown is decided by the filter.**
  The rows carry the prunable columns in a menu, which is where a reader who does not know what
  the table is partitioned on has to start; the clause editor (`parseScanFilter`) is the only
  input that can say `OR`, `NOT` or a group. `ScanFilter.asConjunction()` returns null for
  anything the rows cannot represent, and the panel then **keeps the reader in the editor** —
  offering "use the form" for `a = 1 OR b = 2` would have to drop the `OR`, and a control that
  silently discards half of what was typed is worse than no control. The clause's text is local
  state seeded when the editor opens, never re-derived from the filter per keystroke: rendering it
  each frame would rewrite `a=1` to `a = 1` under the cursor. It is pushed out only when it
  parses, so a half-typed clause leaves the last good verdicts on screen instead of clearing them.
  A parse failure carries the **offset**, and the panel shows a word-snapped window around it —
  the first version cut at a fixed offset and produced `…D name =`, the tail of `AND` reading as a
  word of its own. **Literals stay text in the parser**: `2024-03-05` is a date to one column and a
  string to another, and only the artifact being evaluated knows which, so `parseLiteral` stays the
  one place a literal becomes a value — and **what a literal needs quoting back to is the
  tokenizer's rule, kept beside the tokenizer** (`quoteScanLiteral`), because a renderer deciding
  that separately drifts from what the parser accepts and the drift arrives as the reader's own
  filter reading as an error: `ts > '2024-03-05 10:00:00'` rendered as `ts > 2024-03-05 10:00:00`,
  which is two literals and parses as neither. **The field wraps rather than scrolling sideways**, which is
  a decision about the width the panel is actually used at: it opens at 300dp and drags to 200dp,
  where one line showed `name IN ('alph` of a filter four times that long — so a reader could not
  see whether their own parentheses balanced, and the error message's word-window was carrying that
  alone. It is capped at four lines, because a filter is not a document and the verdicts it explains
  have to stay on screen. Wrapping is also what exposed Material3's `lineHeight = 24.sp` surviving
  in a `textStyle` that overrode only `fontSize` — the same trap `CardColumn` exists for, invisible
  on one line and double-spaced on three
- **`IN` and `BETWEEN` are parser sugar, and a leaf for either would have been a second
  implementation of a rule already written.** `IN (a, b)` is `= a OR = b` and `BETWEEN lo AND hi` is
  `>= lo AND <= hi` — SQL's own definitions — so `ScanFilter` gained no node and the evaluator no
  case: a manifest is ruled out by an `IN` exactly when every value is ruled out, which is what
  `Or` already says. The negated forms go the same way, `x NOT IN (…)` parsing to a `Not` around the
  disjunction so `pushNegation` works out De Morgan rather than the parser writing it a second time.
  Three things follow. The `AND` inside a `BETWEEN` is consumed by it and never by the connective
  parser — read as a connective it drops the upper bound, which prunes *less* and looks correct.
  `render()` writes both back as the shape being evaluated (`a = 1 OR a = 2`), because there is no
  node to render as `IN`. And the parser **splices a branch of the same connective into its
  parent**: `BETWEEN` desugars to an `And`, so without that `a = 1 AND d BETWEEN 2 AND 3` is a
  nested `And`, `asConjunction` answers null, and the panel keeps the reader in the editor for a
  filter the rows can show perfectly well
- **`LIKE` is the one pattern operator with a leaf, and it proves only what a prefix can.** Bounds
  are a range of strings, so the only thing a pattern can be disproved against is the text it pins
  at the *start*. `likePattern` in `model/ScanPruning.kt` takes the text before the first wildcard;
  `%pha` pins nothing and reports that it did not evaluate. The comparison runs over **the shorter
  of the prefix and the bound**, which is what keeps it sound where the bound is itself a prefix —
  Iceberg truncates string metrics at 16 characters and a `truncate[W]` partition value is a prefix
  by construction, so comparing `alph` against a three-character `alp` would skip a manifest holding
  `alpha`, which is the one pruning bug that loses rows. **`NOT LIKE` runs the proof the other way**
  and needs *every* value to match, so it is answered only where the bounds are the values
  themselves — an identity field, or a file's own column statistics — and only for `text%`, since
  every value starting `abc` is not every value matching `abc_`. A wildcard-free pattern is
  equality: the clause parser reads it as `=`, which is settled by any bound that excludes the
  value, while the row form can still produce a bare `LIKE` and the whole pattern is its prefix
- **`bucket[N]` prunes on equality, and only because the hash is the writer's own.**
  `BucketTransform` calls `Hashing.murmur3_32_fixed()` — the same Guava function Iceberg's
  `Bucket` transform calls — so nothing here re-derives a hash, and the only thing left to get
  wrong is how a value becomes bytes. That part is checked against the writer, not the spec text:
  `BucketTransformTest` reproduces the `id_bucket` Spark recorded for each data file of `parted`
  and `respec` from the file's own bounds, at **two different bucket counts**, so a modulus applied
  at the wrong point cannot pass both. `c = v` implies `bucket(c) = bucket(v)`, so a literal whose
  bucket falls outside a manifest's recorded bucket range is a proof — **and nothing else crosses**:
  a range of bucket numbers says nothing about a range of values, so every other operator still
  reports it did not evaluate. `BucketPruningTest` checks the direction that matters, that no value
  the table actually holds is pruned away; a wrong sign still skips *something*, so "a manifest was
  skipped" proves nothing on its own
- **A manifest is evaluated against its own partition spec, never the table's current one.**
  `evaluatePruning(graph, predicates)` in `model/ScanPruning.kt` reads each
  `ManifestNode.partitionSummaries`, decoded against the spec that manifest records — the same
  rule the bounds themselves follow. The bridge from a source literal to a partition value
  exists only for order-preserving transforms (`identity`, `year`, `month`, `day`, `hour`,
  `truncate[W]`). `bucket[N]` reports that it did not evaluate rather than a verdict that might
  be wrong: pruning equality on a bucket means reproducing Iceberg's 32-bit murmur3 over its own
  serialisation, and a hash re-implemented from a spec agrees with itself long before it agrees
  with the writer. **`SKIPPED` is a proof; "would be read" is only the absence of one** — so a
  manifest nothing could be evaluated against is counted and coloured separately, never folded
  in with the ones that were checked and kept
- **The reason a row gives has to explain the verdict beside it, not the best any single term
  managed.** Once a filter could hold an `OR`, "some term ruled this out" stopped meaning "this is
  ruled out" — one proved branch of `a = 1 OR b = 2` proves nothing — so `summarise` takes the
  verdict as a parameter rather than reading a proof off the outcomes. Without it a row printed
  `would be read` beside the reason a skip would have had, contradicting itself in two adjacent
  cells with nothing failing. When the verdict *is* a skip, **every** proving term is listed rather
  than the first: under a conjunction there is usually one, under a disjunction there is one per
  branch and all of them were needed, and listing them is true of both. `ManifestPruneResult.skippedBy`
  is deliberately not what the panel reads — it answers "did any term rule its own condition out",
  which can be true while `isSkipped` is false
- **A verdict column marks the exception, not every row.** `WideTable` takes `leadCellColors`,
  one entry per row for the leading cell, and bolds that cell **only where a colour was supplied**
  — so a verdict table passes `null` for the ordinary outcome and it stays at body colour and body
  weight. `Theme.kt` carries the two that are not ordinary (`verdictSkippedColor` /
  `verdictUnevaluatedColor`, lightened on a dark surface, since #0A7048 sits below it); there is
  deliberately no third for "would be read". The word stays — colour is never the only signal —
  but a column of "would be read" with one "SKIPPED" in it has to be findable without reading
  every row, and a column bolded on every row has spent its emphasis before the exception
  arrives. The reason cell names the partition **field**, not the whole condition: the condition is
  already in the form above and the reason names the literal, so printing it again put the same
  date in one cell three times
- **Partition transforms do not share a result type.** `day` produces a `date`; `year`, `month`
  and `hour` produce `int` ordinals counted from the epoch (a `year` partition for 2024 stores
  `54`). All four are four little-endian bytes, so the wrong choice yields a plausible value,
  never an error. `partitionResultType` in `PartitionDecoder.kt` is the single place this is
  decided, and `PartitionValue` keeps both the stored value and Iceberg's own rendering
- **The partition spec comes from the manifest, not from `metadata.json`** — same rule as the
  schema for bounds. A repartitioned table describes each file by the spec in force when it was
  written, and using the current spec mis-decodes silently
- **The manifest's schema is right for a file written under it, and a rewritten manifest lists
  files that were not.** `rewrite_manifests` writes every live entry into a manifest under the
  table's *current* schema and copies each file's bounds verbatim — bytes keyed by field id — so a
  file written before `int → long` sits under a schema that says `long` with four-byte bounds, and
  a file written before a `DROP COLUMN` carries a bound for a field id that schema no longer has.
  Two rules follow, and `promoted` (`evolved` plus a rewrite) is the oracle for both.
  `decodeSingleValue` reads four bytes under a `long` as an `int` and under a `double` as a
  `float` and widens, which is what Iceberg's own `Conversions.fromByteBuffer` does ("type was
  later promoted"); `DecodedValue.writtenAs` says which width it came from and the panel prints
  `1 (written as int)`. Only those two, because they are the spec's promotions and the value is the
  same number either way — two bytes is still a failure, and a four-byte timestamp is not read as
  anything. And a field the manifest's schema lacks is named and typed by **the newest table
  schema that had it** (`FileNode.tableFieldsById`, every field any `metadata.json` schema
  defined, newest definition winning — `label`, not `name`, for a column renamed and then
  dropped), with `ColumnStats.dropped` set so the panel says `label (dropped)`. That type is safe
  to decode with because a type only ever widens, so the newest definition is the widest. The
  fallback answers *only* where the manifest's schema does not, so `evolved` decodes exactly as
  before. `promoted` ends with a `rewrite_data_files` for the contrast: a **data** rewrite
  re-encodes — its one file has eight-byte bounds and none for the dropped column — while the
  DELETED entries beside it in the same manifest still carry the old file's four bytes
- **A v3 row id is read by inheritance at three levels, and the running sum is the part that
  needs a fixture.** A snapshot's `first-row-id` is `next-row-id` as it stood; a manifest's
  `first_row_id` is assigned in manifest-list order from that; a data file's is the manifest's
  **plus the record counts of the files before it in the manifest that also recorded none**, so
  it is decided in `UnifiedModel` where the entries are in order — `UnifiedDataFile.firstRowId` /
  `.firstRowIdInherited`, carried to `FileNode` like the sequence number is — and a row's
  `_row_id` is the file's plus its position unless the file wrote the column, which a rewrite does
  so its rows keep their ids; a null `_last_updated_sequence_number` is the file's data sequence
  number. `IcebergGraphBuilder.sampleRowFactory` fills both where absent, and a DuckDB null arrives
  as the string `"null"`, so "absent" has two spellings there. Three things `lineage` settled that
  the spec text states but a reader would not predict: an entry **carried into a rewritten
  manifest has its inherited id written in** (0 and 2 on the update's DELETED and EXISTING
  entries); a manifest with only existing rows still advances the allocation by them, so an
  `UPDATE` of one row moved `next-row-id` by three and **ids 7 and 8 are burned**; and the added
  file of that update inherits 6 though its one row carries `_row_id` 2. A deletion vector's
  manifest and entry record none. And a `rewrite_data_files` at the end **carries every row's id
  and last-updated number into the files it writes**, columns copied from the rows — the promise
  of row lineage, and the reason the writer's own per-row printout is identical before and after
  it — while its files still inherit 9 and 12 and `next-row-id` moves to 14. `lineage` is
  partitioned so one INSERT writes two files into one manifest, which is the only shape that
  exercises the sum. **The burn is recorded, as `added-rows`.** The spec's worked example calls it
  the sum of added rows, but `SnapshotProducer` writes `writer.nextRowId() - base.nextRowId()` —
  the id space the commit took, existing rows included — so it is 3 on the update whose
  `added-records` is 1, `first-row-id + added-rows` is the `next-row-id` of the metadata that
  introduced the snapshot on every commit of `lineage`, and `Snapshot.describeRowIds()` prints the
  range with the summary's figure beside it where the two differ. It is one function in core
  because both shells list it and two spellings of "the other 2 went to existing rows" drift
- **A ref's retention settings replace the table's and the procedure's for the snapshots that
  ref reaches.** `retained`'s first run gave the branch `WITH SNAPSHOT RETENTION 2 SNAPSHOTS 7
  DAYS`, and `expire_snapshots(older_than => 2099)` removed **nothing**: a branch's own
  `max-snapshot-age-ms` stands in for `older_than` on every snapshot the branch reaches, none was
  seven days old, and every snapshot of that table — main's two included — was an ancestor of the
  branch tip. The checked-in fixture sets no age, so the branch falls back to `older_than`, keeps
  its `min-snapshots-to-keep` two, and snapshots 1 and 3 expire: two manifest lists deleted, no
  manifest and no data file, since later snapshots carry them forward. The refs table prints the
  three settings as ages (`formatRetentionMs`: `30 days (2,592,000,000 ms)`) with `not set` where
  the table's defaults apply, instead of the bare milliseconds it printed as `N/A` on every
  fixture before this one
- **What an expiry would remove is decided the way `RemoveSnapshots` decides it, and checked
  against two expiries Iceberg ran.** `model/ExpiryPlan.kt` reads the rules off that class rather
  than the docs, because the docs call `older_than` the cutoff and the code makes it only the
  *default* one: a ref survives if it is `main` or younger than its `max-ref-age-ms`; a surviving
  ref keeps its snapshot; a surviving branch keeps ancestors from the tip while fewer than its
  `min-snapshots-to-keep` are kept **or** the ancestor is newer than *its* cutoff — its own
  `max-snapshot-age-ms` if set, else `older_than` — stopping at the first that is neither; a
  snapshot on no surviving ref is kept only while newer than the default cutoff. Each keep is a
  `Keep(rule, ref)`, so the panel can say `newer than the cutoff of main, audit; referenced by
  release` rather than one string per ref. `ExpiryPlanTest` plans from the metadata *before*
  `retained`'s and `expired`'s expiries and requires the retained set to equal what the metadata
  *after* lists, and reproduces `retained`'s first run — a 7-day branch age, nothing removed — by
  adding the age back. The metadata panel's `Expiry` section draws two columns, the table's
  defaults and `older_than = now`, because the reader's question is "what protects this snapshot"
  and only the age rule moves between them; ages are measured from `LocalExpiryClock`, which the
  render tests pin to the table's last write so a capture does not change with the calendar
- **Which files an expiry frees is a second plan over the first, and there are two engines with
  two rules.** `model/ExpiryFilePlan.kt` takes the snapshot ids `ExpiryPlan` would drop and
  reads the manifest lists and manifest entries of the table *as it stands* — which is why it is
  planned before the expiry and cannot be checked on `expired` or `retained`, whose removed
  manifests are gone. **The Spark procedure's cleanup is a reachability diff whatever the ref
  count**: `ExpireSnapshotsSparkAction.expireFiles` commits with `cleanExpiredFiles(false)` and
  deletes `fileDS(original, expiredIds) EXCEPT fileDS(updated)` — every manifest list, manifest,
  statistics file and *live* content file (`BaseSparkAction.ReadManifest` iterates the live
  entries) the expired snapshots reach that no retained snapshot reaches (`ExpiryCleanup.REACHABLE`,
  the default). **The core API** — `table.expireSnapshots().commit()` from Java, Flink or Trino,
  `RemoveSnapshots.cleanExpiredSnapshots` — picks that same rule with more than one ref, or
  whenever a snapshot id was specified, and `IncrementalFileCleanup` for an age-based call with
  exactly one ref (`coreApiCleanup`), which frees a data file only when
  an expired commit on the live line recorded it `DELETED` (the entry's own snapshot gone too) or
  an expired commit *off* the live line — rolled back, or on no ref — recorded it `ADDED`. The
  first version of this bullet said the ref count picked the rule for both; `mor` is where the
  two separate, and it was run to find out: `expire_snapshots(snapshot_ids => array(<the
  overwrite>))` freed `00000-7-a310efbe…-00001.parquet`, added by an ancestor's manifest and
  removed by the retained compaction's, which neither incremental branch reaches
  (`docs/fixtures/expire-by-id.sql`). Both sections say which rule they show and what the other
  would leave on disk, named by nothing. A cherry-picked commit, or one picked from the live line,
  is left entirely alone. The oracle is `docs/fixtures/cleanup.sql`, which copies each table on
  disk *before* running `expire_snapshots` on the original in place — same file names in both —
  so `ExpiryFilePlanFixtureTest` requires the plan from `sweep` to name exactly the files missing
  from `swept` (four lists, three manifests, a file removed on the live line and a file added by
  the rolled-back commit — the two rules agree there, and the test says so) and the plan from
  `sweepb` to name what `sweptb` lost (three lists and the delete's rewritten manifest, no data
  file — the branch still reads it). The sweep every fixture is held to is the one wrong the
  planner must not do: no planned data or delete file is live in a retained snapshot, which is
  where the ancestor rule earns its keep on the two tables with a `rewrite_manifests`. The
  metadata panel's `Expiry Files` section plans the `older_than = now` column's removals from
  `TableNode.expiryFiles`, a `DeferredRead` the builder fills from the **model** — never from the
  drawn nodes, because aggregation folds the snapshots and manifests past the page size out of
  the graph, and those are exactly the older lists an expiry removes; the first version read the
  graph and was complete only on tables small enough to draw whole. Data files first and in the
  error colour, `MAX_EXPIRY_FILE_ROWS` (200) listed
- **`clean_expired_metadata` drops the specs no retained manifest records and the schemas no
  retained snapshot was written under.** `model/MetadataCleanupPlan.kt` reads
  `RemoveSnapshots.apply` at 1.10.0: reachable specs are the default plus every retained
  snapshot's manifests' `partition_spec_id` — data and delete manifests alike, whatever their
  entries' statuses, so a spec lives on through a filtered manifest of `DELETED` entries until
  the next commit drops that manifest from the list — and reachable schemas the current plus
  every retained snapshot's `schema-id`; the rest go. At 1.8.1 the core API cleans specs alone
  and the Spark procedure has no such parameter, so the runs are on the 1.10.0 runtime
  (`docs/fixtures/clean-expired-metadata.sql`): `respec` rewritten whole, written to once more
  and expired to that commit kept spec 3 alone of four; `evolved` under `retain_last => 2` kept
  schemas 4 and 5 of six; `promoted` under `retain_last => 1` kept 5. `planMetadataCleanup`
  reads the manifest lists `ExpiryFileInput` already holds, `MetadataCleanupFixtureTest` holds
  the three tables to the runs (`respec` on the checked-in table drops 1 and 2 alone, its current
  snapshot still carrying a spec-0 manifest; the run's end state is the same input with the
  current list filtered to spec 3) and every fixture to the default and current never going and a
  removed spec in no retained list. The metadata panel's `Metadata Cleanup` sits under `Expiry
  Files`, drawn only on a table holding more than one spec or schema
- **Expiring one snapshot by id is refused by the refs and cuts the history before it.**
  `ExpiryOptions.snapshotIds` follows `RemoveSnapshots.expireSnapshotId` (1.8.1): a listed id a
  *surviving* ref names — after the ref-age rule — refuses the whole call with `Cannot expire
  <id>. Still referenced by refs: [...]` (`ExpiryPlan.refusal`; the ref order printed is a
  `HashMap`'s, so the test compares a set) and nothing is removed; otherwise the id goes whatever
  its age or its place under a branch's `min-snapshots-to-keep`, the age rules running beside it,
  and its children keep a `parent-snapshot-id` the table no longer holds. **The snapshot log is
  cut, not gapped**: `TableMetadata.Builder.updateSnapshotLog` drops the removed entry *and every
  entry before it*, since `[(t1, s1), (t3, s3)]` would read s3 as current between t2 and t3 —
  `List<SnapshotLogEntry>.afterRemoving`, `ExpiryPlan.logAfter` — so a bare expiry, which mostly
  removes the oldest snapshots, loses little more, while an id expired from the middle of the line
  moves the earliest `TIMESTAMP AS OF` that resolves up to its child's commit, with `VERSION AS
  OF` still reading the retained snapshots before it (`mor`'s `.history` afterwards: two entries
  of six). The four expiries the corpus ran hold the rule, and `sweepb` is the bare call that
  shows it: the branch keeps a snapshot whose entry sits before three removed ones, and `sweptb`'s
  log is its tip alone. `ExpireByIdFixtureTest` holds `branched`'s three refusals and its first
  commit's list-only removal, `mor`'s overwrite and `rolled`'s abandoned commit to the run, and
  every snapshot of every fixture to refused-iff-named. The Iceberg snapshot panel's `Expire By Id`
  section, under `Cherry-Pick`, says the verdict, the children, the log cut and the files
- **"Is this table consistent" is one click, and it runs the panels' own checks.**
  `model/Integrity.kt` runs `metadataTallies` on the newest metadata, `manifestTallies`, `partitionSummaryTallies` and `partitionBoundsChecks` on every distinct manifest, each commit's
  `snapshotChangeOf(...).tallies` and `snapshotTotals` on its closure (Iceberg), and
  `paimonManifestTallies` on every distinct manifest with `paimonRecordTallies` on every
  snapshot's replay across main, the branches and the tag-only snapshots (Paimon) — and, under
  `METADATA_FIGURES`, the lengths a Paimon snapshot records for the files it names against the
  files: `baseManifestListSize` and siblings, which `ManifestList.read` opens each list at
  (release-1.3.1, `ObjectsFile.read(fileName, fileSize)`, the manifest `_FILE_SIZE` rule one
  level up), and each index file's `_FILE_SIZE` in the index manifest, the figure the expiry
  plan charges (`paimonSnapshotTallies`, `paimonIndexFileTallies`; `PaimonSnapshotSizes` is
  the stat, once per file through `PaimonManifestCache.sizeOf`, since an index file is carried
  into every later snapshot's index manifest). A list the snapshot names that is not there —
  a tag-only snapshot's changelog list, deleted by the expiry — has nothing to compare and is
  not counted; the snapshot panel draws the list lengths under `Recorded Figures` and the index
  file's on its own row of `Index Files`, the IDE strip folds both into `Checks` — and lists the
  pairs that disagree with where they are — nothing of its own, so it cannot say anything a
  node's panel would not. `checked` counts only pairs with both sides; a figure a writer did not
  record is not a comparison. The two checks that walk a closure per snapshot stop after
  `MAX_CLOSURE_CHECKS` (50), newest first, and the report says how far they got; the statistics
  files and the data files are file reads, behind a second click under the report
  (`FileStatsSweep.kt` and `StatisticsFilesCheck.kt`, below). It rides `TableNode.integrity` behind a
  click, the `UnreferencedFilesSection` shape. `IntegrityFixtureTest` holds every engine-written
  table to no findings but the two the format wrote — `tg` and `pea` each keep a tag on a
  snapshot whose changelog list the expiry deleted, so the tag's `changelogRecordCount` stands
  against nothing — and proves the report reaches the checks the other way, by changing two
  summary figures in a copy's newest `metadata.json` and requiring exactly those two findings.
  **The second click opens the statistics files too** (`model/StatisticsFilesCheck.kt`,
  `TableNode.statisticsFiles`, Iceberg only): each `statistics` file's Puffin footer against
  the blob records `metadata.json` keeps of it — an `ndv` the two disagree on, or a blob the
  record names and the file lacks (`STATISTICS_FILES`) — and each `partition-statistics` file's
  size on disk against `file-size-in-bytes` and its rows against the live files of the snapshot
  it names, through the metadata panel's own `checkPartitionStatistics`
  (`PARTITION_STATISTICS`; `PartitionStatsVerdict.differences` is structured now, the strings
  the panel prints derived from it). A file that cannot be opened is listed with the reason
  under the stage, which is the finding that matters: the record is a copy kept so a planner
  never opens the file, and an orphan cleanup that deleted the file leaves nothing on the read
  path to notice. The readers are the builder's (`readStatisticsFooters`,
  `readPartitionStatisticsFiles`), the check takes their results, and `StatisticsFilesCheckTest`
  holds `stats` and `pstats` to agreement, sweeps every fixture, and plants a blob dropped from
  a footer, a partition figure moved, a partition dropped and a file gone
- **A file's history is a third reading of the walks the suite already trusts, and it is asked
  of one file at a time.** `model/FileHistory.kt` answers the two questions a missing-file error
  raises — which commit removed it, and what still lists it live, which is what keeps it on disk
  — for either format, and each format answers its own way. Iceberg *filters*: a retained
  snapshot lists the file live when any manifest in its list holds a non-`DELETED` entry for the
  path, and the commit whose manifest (`added_snapshot_id`) holds the `ADDED` or `DELETED` entry
  is the one that did it, which is `snapshotChangeOf`'s rule. Paimon *replays*: the file is live
  when the last entry for it across the base manifests then the delta manifests, a manifest
  once, is an `ADD` — `replayPaimonSnapshot`'s order applied to one file — and the delta's
  entries are its events; a level upgrade writes `DELETE` then `ADD` of one name in one delta,
  which is `FileEvent.REWRITTEN` and leaves the file live (`dv`). Neither runs `liveFilesOf` or
  the replay per snapshot: those walk a closure to answer about one file, so this reads each
  distinct manifest once for the one path — and it is a `DeferredRead` on both file nodes
  (`history`), with the key the ledger already uses (`UnifiedDataFile.ledgerFileKey`,
  `paimonDataFileKey`), none on a changelog entry. `FileHistoryFixtureTest` holds "live" to
  `liveFilesOf` and the events to `snapshotChangeOf` on every retained snapshot of every Iceberg
  fixture, and "live" to the replay on every Paimon fixture and branch with an event required at
  every transition between **adjacent** commits — adjacent, because the earliest retained
  snapshot's base carries what expired commits added, and a tag-only snapshot stands apart from
  the next retained one with the expired commits between (`cs`, `pea` each caught a stricter
  version). **On Iceberg an expired commit is still credited**: the manifest it wrote outlives
  it in every later snapshot's list, and its `added_snapshot_id` names the commit — so a file the
  expiry's survivors carry is `added by snapshot X (append), since expired`, with the operation
  and time from the summary an older metadata version keeps (`expired` is the fixture), marked
  `expired` in the table, never live, and outside the "listed by k of N retained" count. Paimon
  records no writer on an entry, so a file older than the earliest retained snapshot is
  `carried in`. A snapshot the table no longer retains can otherwise be neither credited nor
  blamed, and the panel says so under the table. **Under the line the panel says whether the expiry the table
  panel plans would free the file** — `older_than = now` on Iceberg, `retain_min = 1` with
  `older_than = now` on Paimon — from the same `planExpiryFiles` the `Expiry Files` sections
  draw, and when not, which listed-live snapshot is kept and by what rule, or which tag holds
  it. Only for a file that is not live now, since an expiry keeps the current snapshot, and not
  on a Paimon branch, whose ids are its own (`FileHistory.branch`). `sweep` and `pe` hold the
  history to the expiries that ran: a file the expiry deleted was not live now, and a file live
  now was not deleted
- **The table panel sums the maintenance procedures to a line each, and computes none of them.**
  `maintenanceSummary` in `model/MaintenanceSummary.kt` asks the planners at the table's current
  snapshot — `planRewrite`, `planManifestMerge`, `planExpiry` with `planExpiryFiles` on Iceberg;
  `planCompaction` / `paimonAppendVerdict` and the two `PaimonExpiryOptions` calls on Paimon —
  and gives a verdict, a detail and the panel that holds the reasoning per procedure, with a
  `MaintenanceTone` — `ACTS` where a procedure would act, `ALERT` where it would destroy data,
  be refused or block a writer — which `MaintenanceSection` in `ui/MaintenanceSections.kt`
  colours and `icelens plan` marks `*` and `!`. It is core so the two shells cannot word one
  table two ways; the counts and sizes in it go through `formatCounted` / `formatBytes`, core's
  now (`model/Figures.kt`) for that reason. It is on the table
  panel because that is where a reader starts and the verdicts otherwise sit three panels deep;
  it calls the same functions the detail sections call, so it cannot drift from them, and it
  costs the current snapshot's deferred walk once. `formatCounted` agrees
  a count with its noun, because `1 candidates in 1 groups` was the first render. **What it
  plans from rides the table node** — `TableNode.maintenance`, a `MaintenanceInput` the builder
  fills off its full node set with the newest metadata and the current snapshot's node — and the
  snapshot panel's `Rewrite` and `Manifest Merge` read the newest metadata's options from the
  same place. All three first looked them up on the drawn graph, and both are the last of their
  siblings in drawn order, so a page size or a snapshot filter that folded them left the sections
  planning under an older version's options with nothing failing, or not drawn at all.
  `MaintenanceInputTest` is the page size of one that did it
- **What `rewrite_data_files` would rewrite is planned the way `SizeBasedDataRewriter` plans it,
  and checked against the three rewrites the fixtures ran.** `model/RewritePlan.kt` reads the
  rules at Iceberg 1.8.1: one task per live data file carrying the delete files the scan pairs with
  it (the same `deleteReach`, `mayReach` included, since the scan pairs an equality delete by
  sequence alone); grouped by partition, a file under a spec that is not current going into the
  empty partition with every other such file; a **candidate** when outside 75%–180% of
  `write.target-file-size-bytes`, or with `delete-file-threshold` deletes, or with *file-scoped*
  deletes — a vector, or a positional delete whose path bounds meet, which is exactly
  `DeleteTargets.namesOneFile` and exactly Iceberg's `ContentFileUtil.referencedDataFile` — marking
  `delete-ratio-threshold` (30%) of its rows; bin-packed in scan order with one open bin; a group
  **rewritten** with `min-input-files` (5) or more, more than the target in bytes, or any file past
  a delete threshold. So every small file is a candidate and it still takes five of them, which is
  what a reader asking "why did rewrite_data_files do nothing" needs to hear. `mor`, `maint` and
  `sorted` each ran it with `min-input-files = 2` and left a `replace` snapshot;
  `RewritePlanFixtureTest` plans from the snapshot before under that option and requires the
  rewritten set to equal what the replace took out — `sorted` counts because the sort strategy
  shares the planner. What the defaults would have done is read, not run, and said so: `maint` and
  `sorted` left alone, `mor` still rewritten by both rules. `LiveFile.specId` exists for the
  spec rule; the snapshot panel's `Rewrite` section takes the target size and the current spec
  off the latest metadata node
- **`where => …` picks the rewrite's files the way a scan does, and `remove-dangling-deletes`
  removes by sequence, never by target.** `RewriteDataFilesSparkAction.planFileGroups` (1.8.1)
  plans `newScan().filter(where).ignoreResiduals().planFiles()`, so `planRewrite` takes the
  files `evaluateScan` rules out (`ScanPlan.ruledOutFileKeys` — `SKIPPED` or `NOT_REACHED`, the
  key the readers match a file by; the row lookup opens around the same set now, where it took
  `SKIPPED` alone) as `RewritePlan.filteredOut`: no candidate, no group, and a file left is
  rewritten whole. `planDanglingDeletes` is `RemoveDanglingDeletesSparkAction`, run only after a
  rewrite that planned a group: per spec and partition the lowest data sequence number over the
  data files *as the rewrite leaves them* — a rewritten group's output lands at the starting
  snapshot's number (`use-starting-sequence-number`), which is what moves the floor — and a
  positional delete or vector below it, an equality delete at or below it, or any delete in a
  partition with no data file, goes in a `replace` of its own. `DeleteReach.partitionMinDataSequence`
  / `.isDanglingBySequence` is the same rule on the table as it stands, drawn as `Partition
  Floor` beside the pairing's dangling verdict, since the two separate on `mor`: one of its two
  target-dangling deletes sits at the floor. Two things the runs settled
  (`docs/fixtures/rewrite-where.sql`): **on an unpartitioned table with one spec the action
  returns nothing** — its comment says the commit's `ManifestFilterManager` drops such deletes,
  but `dropDeleteFilesOlderThan` is applied only inside a delete manifest the commit opens for a
  delete file it removes by path, and a data-file rewrite removes none, so `mor` rewritten whole
  under the option kept all three delete files, two of them below the new file's number 6; and
  **`fupp` rewritten whole lost all five**. `RewriteWhereFixtureTest` holds `evolved` (`id = 2`
  nothing; `note = 'fifth'` and `id > 1000` two files each into one), `eqren` (`label = 'bravo'`
  two files with their deletes applied; `label > 'f'` nothing), `mor` and `fupp` to the runs, and
  every fixture to a removed delete reaching no kept data file. The section renders the where
  as Spark SQL (`ScanFilter.renderSparkSql`, strings quoted) because in `spark-sql` a quote
  inside the string is `\'` — `''` is two literals joined, and `note = ''fifth''` arrived as
  `note = fifth` and failed on a column named `fifth`
- **`rewrite_position_delete_files` is planned the same way, and what it drops is read.**
  `model/PositionDeleteRewritePlan.kt` reads `RewritePositionDeleteFilesSparkAction` and
  `SizeBasedPositionDeletesRewriter` at 1.8.1: the current snapshot's live positional delete
  files grouped by partition, a candidate when outside 75%–180% of
  `write.delete.target-file-size-bytes` (64 MB) unless `rewrite-all`, packed into
  `max-file-group-size-bytes` bins in scan order, a bin rewritten with `min-input-files` (5) or
  more, more than the target in bytes, or more than the maximum — the data rewriter's three size
  rules and neither of its delete rules (`packBins` and `numOutputFiles` are shared). **The
  action refuses a v3 table** (`Cannot rewrite position deletes for V3 table`), so a deletion
  vector is never planned and `v3` is the refusal. What the rewrite writes is the other half
  and takes reading: `SparkBinPackPositionDeletesRewriter.doRewrite` keeps a position whose
  `file_path` names a live data file of the group's partition (a left-semi join against
  `data_files` filtered to the partition) and drops the rest — the dangling records a compaction
  leaves, which is why the procedure is run after one. `service/PositionDeleteRewriteDrops.kt`
  opens each rewritten file through `queryPositionalDeleteTargets` and marks each target kept or
  dropped against the snapshot's live data files by path and partition. **The oracle is
  `maint`'s own rewrite**: planned on the snapshot before it under the script's `rewrite-all`,
  the plan names the three files its summary counts as `removed-position-delete-files`, and the
  read keeps one position and drops two — `added-position-deletes` and `removed-position-deletes`
  less added — with the two dangling files naming the compacted-away data files and the bare
  call leaving all three alone, three short of five. `mor` holds the read's dangling verdict to
  the pairing's file by file. The snapshot panel's `Position Delete Rewrite` draws the bare
  call and `rewrite-all` as two plans, the read behind a button under them; the table panel's
  maintenance summary carries the line
- **`rewrite_manifests` is planned from `RewriteManifestsSparkAction`, and the three figures it
  records are the plan's.** `model/ManifestRewritePlan.kt`: per content kind, data then deletes,
  the current snapshot's manifests under the output spec (`spec-id`, else the table's current
  spec) are rewritten whole into their total `manifest_length` over
  `commit.manifest.target-size-bytes` (8 MB) rounded up — **unless the kind is one manifest
  that fits one target**, the only skip — and a manifest under another spec is never matched
  and is kept; a matching manifest without file counts refuses the kind (`No file counts in
  manifest`). `BaseRewriteManifests.apply` records `manifests-created` (the manifests added),
  `manifests-kept` (the list's manifests neither rewritten nor deleted) and `manifests-replaced`
  (the rewritten ones), and `ManifestRewriteFixtureTest` holds the plan on the snapshot before
  `maint`'s rewrite to that commit's own summary — two data and two delete manifests into one
  each: created 2, kept 0, replaced 4 — and the plan on the rewrite itself to nothing to do;
  the script header's first run (one kind of two, one of one: created 1, kept 1) is planted,
  with a manifest past the target splitting into three and a spec-0 manifest under an output
  spec of 1 kept whatever its size. The snapshot panel's `Manifest Rewrite` leads with the
  three figures and draws a row per kind; the table panel's maintenance summary carries the
  line, so every procedure `maint` ran — data rewrite, position-delete rewrite, manifest
  rewrite, expiry — and the merge every commit runs are planned there
- **What the next commit does to the manifest list is planned the way `ManifestMergeManager`
  does it, and it runs on every batch write.** `model/ManifestMergePlan.kt`, read at 1.8.1: the
  manifests a commit is about to list — the one it wrote, then the ones it kept in list order,
  minus any with neither added nor existing files — are grouped by partition spec and packed
  **from the oldest end** into `commit.manifest.target-size-bytes` (8 MB) bins; a bin of one is
  kept, a bin holding the *first* manifest (the commit's own, else the newest) is kept under
  `commit.manifest.min-count-to-merge` (100), and **any other bin of two or more is merged whatever
  the count**. That last clause is the one a reading of the docs misses, and `mergespec` is its
  oracle: an append after `ADD PARTITION FIELD` merged the two spec-0 manifests under the default
  hundred, because the new manifest is in the spec-1 group and theirs holds no first. `merged`
  (`min-count-to-merge = 2`) shows the ordinary path — every append after the first folds the
  list into one manifest with the earlier `ADDED` turned `EXISTING` and an earlier snapshot's
  `DELETED` dropped — and its last commit runs with merging off. `mergedel` is the delete side,
  and settled something else on the way: Spark 3.5 on 1.8.1 deletes at **file granularity**
  (`SparkWriteConf` defaults it since #11478), so a second `DELETE` on a file that already has a
  positional delete rewrites it — the new delete file holds both positions and the old one is
  `DELETED` in the same commit, which is what a merged delete manifest of `1 ADDED + 1 DELETED`
  means where the script's header had predicted `1 ADDED + 1 EXISTING`. `ManifestMergeFixtureTest`
  sweeps every append and delete in every Iceberg fixture, reading whether the commit wrote a
  manifest of each content off its own summary, and requires the plan from the parent to land on
  the child's count; the snapshot panel's `Manifest Merge` section plans the next append and the
  next merge-on-read delete from `SnapshotNode.manifestList` under the table's current options
- **What the next Paimon commit does to the base manifest list is planned the way
  `ManifestFileMerger.merge` does it, and it runs on every commit.** `model/PaimonManifestMergePlan.kt`,
  read at release-1.3.1: `FileStoreCommitImpl.tryCommitOnce` rebuilds the base list from the
  previous snapshot's base and delta manifests in that order (`readDataManifests`), trying a
  **full** compaction first — when the manifests that must change (any with a `DELETE` entry, or
  under `manifest.target-file-size`, 8 MB) sum to `manifest.full-compaction-threshold-size`
  (16 MB), every `DELETE` is read, a manifest that need not change and holds none of the
  deleted partitions is set aside, and the rest are rewritten with the `DELETE`s and the `ADD`s
  they cancel dropped, unless that leaves one or none — then the **minor** one: the manifests
  fill a bin in list order until its bytes reach the target size, which merges it, and the
  leftover bin merges only at `manifest.merge-min-count` (30) manifests. A merge folds the
  entries through `FileEntry.mergeEntries` — an `ADD` is put, a `DELETE` removes the `ADD` of the
  same identifier (partition, bucket, level, file name, extra files, external path) when the bin
  holds it and stays otherwise — so a merged manifest holds fewer entries than its inputs and
  nothing at all writes no file. The Iceberg twin bins by spec and merges any bin of two that
  holds no new manifest; Paimon bins by order and merges on a count, which is why a Paimon
  table sits at twenty-nine small manifests and an Iceberg one never does. A small table never
  reaches either size, so `pmm` sets `manifest.merge-min-count = 5`: twelve commits whose base
  lists run `0, 1, 2, 3, 4, 1, 2, 3, 4, 1, 2, 3` — the merge shows one commit after the count is
  reached — and the second merge folds nine entries to seven, the DELETE of the removed file
  cancelling its ADD. `PaimonManifestMergeFixtureTest` holds every adjacent pair of retained
  snapshots on every fixture and branch to the plan (the names kept, the list's length, a
  merged manifest's entry count), which is the no-merge direction on every other table; the full
  compaction and the bin that closes on size are read from the source and pinned on synthetic
  inputs only. **`sys.compact_manifest` is the same merge with both figures at 1**
  (`FileStoreCommitImpl.compactManifestOnce`: `merge-min-count` 1, threshold 1), so every
  manifest under the target size or holding a `DELETE` is rewritten at once, and a list that
  comes out as the same set commits nothing — `pmma` is `pmm` after one call, four small
  manifests into one of ten entries as a `COMPACT` with an empty delta list, and a second call
  in the same script wrote no snapshot; the sweep tells that commit from `ad`'s vector-writing
  `COMPACT` by the index manifest it kept. `PaimonSnapshotNode.manifestMergeInput` carries the
  input deferred — no file is opened, but an identifier per entry is not built for every
  snapshot at build time — and the snapshot panel's `Manifest Merge` and the table's
  `Maintenance` summary draw both plans
- **Paimon's expiry is planned the same way, from `ExpireSnapshotsImpl.expire()`, and checked
  against the one oracle a planner can have.** `model/PaimonExpiryPlan.kt` applies the six things
  that method reads: the newest `snapshot.num-retained.min` stay; everything below
  `latest - num-retained.max + 1` goes **whatever its age**; a consumer's `nextSnapshot` and all
  after it stay; at most `snapshot.expire.limit` go in one run; and between those bounds the walk
  stops at the **first** snapshot younger than the cutoff — age is consulted only there, which is
  why a bare call on a fresh table removes nothing and `retain_max` on the same table removes
  seconds-old commits. A removed snapshot a tag names lives on as the tag. The oracle is
  `docs/fixtures/paimon-px.sql`: one table written twice with identical statements, `px` left
  unexpired and `pxa` expired, so `PaimonExpiryFixtureTest` plans from `px` and requires the
  retained set to equal `pxa/snapshot` — and `px` carries the age rule's own oracle, an
  `expire_snapshots(retain_min = 1)` that removed nothing. The trap in that script: `pxa/bucket-0`
  still holds all six data files, because an expiry removes a file only once a later snapshot has
  stopped listing it, and a write-only table never stops. The inputs travel on
  `TableSummary.paimonExpiry` (`PaimonExpiryInput`: snapshot times, consumer bookmarks, tags, the
  latest schema's options) so the table panel plans without the model; its `Expiry` section is the
  Iceberg shape's twin — a bare call under the table's options beside `retain_min = 1, older_than
  = now`, which is as far as a call goes without `retain_max`, so what the second column still
  keeps is what no call can remove. `InspectorUnderTest` pins the clock to the last Paimon commit
  plus a second for the same reason it pins Iceberg's to the last metadata write
- **Which files a Paimon expiry frees is planned from `ExpireSnapshotsImpl.expireUntil`, and a
  tag is the reason a bucket stays full.** `model/PaimonExpiryFilePlan.kt` walks the removed
  range `[begin, end)` the way release-1.3.1 does, in four passes: data files from the **delta
  lists of `(begin, end]`** — `end`, the first retained snapshot, included, because a file its
  delta records as `DELETE` was live only in the one before, which expires; an `ADD` of the same
  file after the `DELETE` unmarks it, which is what keeps a compaction's upgraded file — unless
  the **nearest earlier tag** still holds the file in its own merged manifests; changelog files
  added by `[begin, end)`, which no tag reaches; manifest lists, manifests, index manifests, index
  files and statistics of `[begin, end)` that neither the tags in the range nor snapshot `end`
  name — a tag's changelog list is not in that set, which is the `tg` finding again; then the
  snapshot files. The oracle is `docs/fixtures/paimon-pe.sql`, the `sweep`/`swept` shape on
  Paimon: `pe` is the table before, `pea` the same table expired in place, and
  `PaimonExpiryFilePlanFixtureTest` requires the plan from `pe` to name exactly the files missing
  from `pea` — two data files (the compaction's five removals minus the three the tag on 3
  holds), five changelog files, five manifests, fifteen lists, six snapshot files. The
  `retain_max => 2` call was refused until `retain_min => 1` came down with it, which the script
  header records. `PaimonExpiryProtected` carries the files a tag kept, because "I expired
  everything and the bucket is still full" is the question; the table panel's `Expiry Files`
  section leads with that line, and `TableNode.paimonExpiryFiles` carries the model-built input
  for the reason `expiryFiles` does
- **Which partitions a Paimon partition expiry drops is planned from `PartitionExpire.doExpire`,
  and a `DATE` partition column is one it never drops by value.** `model/PaimonPartitionExpiryPlan.kt`
  reads release-1.3.1: a table has a `PartitionExpire` only with `partition.expiration-time` set
  and partition keys, a write checks it every `partition.expiration-check-interval` (1 h; the
  `expire_partitions` procedure sets 0), and the run folds the latest snapshot's partitions the
  way `readPartitionEntries` does — every entry of the base and delta manifests, a `DELETE`
  subtracting, a partition at zero files not listed (`paimonPartitionEntriesOf`, carried as
  `PaimonExpiryInput.partitions`). `values-time` (the default) reads a time off the values —
  `partition.timestamp-pattern` with `$field` filled in, else the first field alone — through
  `partition.timestamp-formatter` or the lenient default `yyyy-MM-dd[ HH:mm:ss[.n]]`
  (`paimonPartitionTime`), and drops the partition when `now - expiration-time` is after it; a
  value that does not parse, or a null, is warned about and kept. `update-time` drops a partition
  whose greatest `_CREATION_TIME` — over every entry, removals included, since
  `PartitionEntry.merge` takes the max whatever the kind — is before the cutoff. The expired
  partitions go sorted by their values as text, at most `partition.expiration-max-num` (100), as
  one `OVERWRITE` commit; the files stay on disk, still listed by the older snapshots, until a
  snapshot expiry reaches that commit's `DELETE` entries. **The value the extractor sees is the
  row getter's `toString`** (`paimonPartitionValueText`), which spells a `DATE` as its epoch day:
  run on a copy of `pt` with `expiration_time => '1 d'`, with and without `timestamp_pattern =>
  '$dt'`, Paimon warned `Can't extract datetime from partition dt:19788,region:eu` per entry and
  printed `No expired partitions.` both times — so a `DATE`-partitioned table expires only under
  `update-time`. `docs/fixtures/paimon-ppx.sql` is the oracle, the `pe`/`pea` shape: `ppx` before
  and `ppxa` after a bare call on a `(region, dt)` string-partitioned table with a 1-day
  expiration and `$dt` as the pattern — the two `eu` partitions dropped in value order, `2099-12-31`
  kept as after the cutoff, `n-a` kept with the warning, snapshot 3 an `OVERWRITE` of
  `deltaRecordCount -2`, and `update-time` on files written seconds earlier dropping nothing.
  `PaimonPartitionExpiryFixtureTest` holds the plan from `ppx` to exactly what `ppxa` no longer
  lists, the plan from `ppxa` to nothing, every fixture without the option to nothing, and the
  extractor's default formatters, the pattern, a null and the cap in isolation. The table panel's
  `Partition Expiry` section draws it on a partitioned table, and `Maintenance` carries an
  `expire_partitions` line
- **Which tags `expire_tags` removes is planned from `TagTimeExpire.expire`, and a tag records a
  create time only when created with a retention.** `model/PaimonTagExpiryPlan.kt`, at
  release-1.3.1: `TagManager.createOrReplaceTag` writes `Tag` JSON — the snapshot's fields plus
  `tagCreateTime` and `tagTimeRetained` — only with a `time_retained` (or the table's
  `tag.default-time-retained`), and the snapshot's JSON verbatim otherwise, so readers at 0.7 and
  below still open it; Jackson spells the create time as an array `[y, M, d, H, m, s, nanos]` and
  the duration as seconds (`86400.0`), which `PaimonSnapshot.tagCreateTime()` /
  `.tagTimeRetainedMs()` read (`ptt`'s `tag-short` is the oracle for both). A bare call removes a
  tag whose create time plus retention is before `LocalDateTime.now()` and never one recording
  neither; `older_than` removes any tag created before it, a tag recording no create time going
  by its file's modification time (`PaimonTagInput.fileModifiedMs`). The create time carries no
  zone, so the plan compares it in this machine's zone, as the procedure run here would, and the
  section says so. **What removing a tag frees is `TagManager.deleteTag`**
  (`PaimonExpiryFileInput.planTagDeletion`): the tag file alone while its snapshot is retained or
  another tag names the snapshot; otherwise its merged data files not in the skip set and its
  lists, manifests, index manifest and files and statistics the skip set does not name — the tag
  before it and the nearer of the earliest snapshot and the tag after it (`doClean`), which is
  the expiry-file plan's nearest-tag rule from the other side, and the two share
  `PaimonExpirySnapshotView.mergedFiles()` / `.metadataNames()`. `docs/fixtures/paimon-ptt.sql`
  is the oracle, the `pe`/`pea` shape: `short` (`'1 s'`), `long` (`'1 d'`) and `plain` (none) on
  snapshots 1..3, `ptt` before and `ptta` after a bare call that removed `short` alone; the header
  records two scratch runs — `older_than => '2099-01-01 00:00:00'` removed `long` and `plain`
  both, and on a copy of `tg` removed `first` and deleted the data file only it held, two of
  three parquet files left. `PaimonTagExpiryFixtureTest` holds the bare plan from `ptt` to `short`,
  the `older_than` plan to all three and to `short` alone at 0, every retained-snapshot tag's
  deletion to the tag file alone, and `tg`'s `first` to one data file no retained snapshot lists.
  The table panel's `Tag Expiry` section is also its list of tags, with both verdicts and what
  each removal frees; `Maintenance` carries an `expire_tags` line
- **A Paimon rollback deletes the snapshot files, the long-lived changelogs and the tags above
  the target, and nothing else.** `model/PaimonRollbackPlan.kt` reads `RollbackHelper.cleanLargerThan`
  at release-1.3.1: `snapshot/snapshot-<id>` above the target deleted highest first with `LATEST`
  moved to the target, `changelog/changelog-<id>` above it deleted, every tag whose snapshot is
  above it deleted — and the data files, manifests and manifest lists those commits wrote left on
  disk, named by nothing, for `remove_orphan_files`; where Iceberg's `rollback_to_snapshot` keeps
  the abandoned commit in `snapshots` for an expiry to remove, Paimon's forgets it at once
  (`rollbackTo(tagName)` writes the snapshot file back from a tag whose snapshot has expired).
  `PaimonExpiryInput.planRollback(id)` names what goes and `PaimonExpiryFileInput.rollbackLeftovers(id)`
  what stays — every file the snapshots above the target name, less every file the snapshots at
  or below it and the surviving tags name. `docs/fixtures/paimon-prb.sql` is the oracle, the
  `pe`/`pea` shape: four inserts, tags `two` and `three`, `prb` before and `prba` after
  `rollback(version => '2')` — snapshots 3 and 4 and `tag-three` gone, all four data files and
  twelve manifest files still there. `PaimonRollbackFixtureTest` holds the plan to what `prba`
  lost and **the leftovers to what the orphan check reports on `prba`**, two readings of one set
  (`UnreferencedFilesTest`'s no-orphan sweep leaves `prba` out for that reason), and every
  fixture's latest snapshot to a rollback that removes nothing. The Paimon snapshot panel's
  `Rollback` section draws it on `main`'s retained snapshots
- **`fast_forward` is one name for two operations, and both are planned.**
  `model/FastForwardPlan.kt`. Iceberg's `fast_forward(table, branch, to)`
  (`UpdateSnapshotReferencesOperation.replaceBranch` with `fastForward = true`, 1.8.1) moves one
  ref: the branch's tip must be an ancestor of `to`'s snapshot (`SnapshotUtil.isAncestorOf`) or
  the call fails with `Cannot fast-forward: <branch> is not an ancestor of <to>`; a name with no
  ref is created there; the same snapshot on both is nothing to do; a tag cannot be moved.
  Nothing is deleted and no snapshot is written, so two lines that have both committed since
  they forked cannot be fast-forwarded either way — `branched`'s every pair. Paimon's
  `sys.fast_forward(table, branch)` (`FileSystemBranchManager.fastForward`, release-1.3.1)
  **replaces main from the branch's earliest snapshot id on**: main's `snapshot/` files at or
  above that id, `schema/` files at or above that snapshot's schema id, every tag at or above the
  id and `LATEST` are deleted, and the branch's three directories are copied over main's — main's
  own commits from that id are dropped, not merged, and the files they wrote are left named by
  nothing, the rollback's leftovers (`PaimonFastForwardPlan.leftovers`, from the same
  `everyName` fold `rollbackLeftovers` uses; `identicalSnapshots` tells the snapshot a branch
  carries verbatim from its creation from a commit of main's that goes). `main` refuses by name
  and a branch with no snapshot refuses. `docs/fixtures/fast-forward.sql` records the runs:
  `sweepb`'s `dev` → `main` moved (`dev 8337608489946395297 1069833806646654058`), the other
  direction and every `branched` pair refused, and `brf` is `br` after `fast_forward('dev')` —
  main's snapshot 3 gone, its 2 overwritten by dev's, `SELECT *` reading k 1, 2, 3, 5.
  `FastForwardFixtureTest` holds both, and the leftovers to what the orphan check reports on
  `brf`, two readings of one set. The metadata panel's `Fast-Forward` draws every branch against
  every other ref where there is more than one; the Paimon table panel's draws each branch with
  what main loses and gains and the files left; both `Maintenance` summaries carry a
  `fast_forward` row
- **`purge_files` empties a Paimon table by design, and what it takes is planned from what
  each view holds live.** `model/PaimonPurgePlan.kt` reads `FileStoreTable.purgeFiles()`
  (release-1.3.1) in its order: every branch dropped, every tag and consumer deleted, the table
  truncated by one `OVERWRITE` commit (id latest + 1, `commit_identifier` `Long.MAX_VALUE` like
  every Spark batch commit) whose delta holds a `DELETE` entry per live file of the latest
  snapshot (`deltaRecordCount` minus its rows, total 0) and whose base list carries the latest
  snapshot's own manifests forward, `changelog/` deleted whole, every snapshot but the truncate
  expired at once (retain 1, zero age, no limit), then a local orphan clean at `now`. So the
  latest snapshot's base and delta manifests and its statistics stay (`PaimonPurgePlan.kept`),
  the truncate writes its snapshot file, two lists, one delete manifest and — where the latest
  has one — a new index manifest (`newFiles`), and everything else the metadata names goes.
  **Which data files that is takes one rule per view**: a retained snapshot, a tag and a branch
  snapshot each contribute the data files they hold *live* (`everyName(liveOnly = true)`, the
  base and delta replayed), because a `DELETE` entry names a file the expiry that read that
  delta already freed — `brp`'s own plan named its three long-gone files before the rule — and a
  tag-only snapshot contributes no changelog, since the expiry that left the tag deleted it
  (`withChangelog = false`, the `tg` finding). A long-lived changelog contributes every entry
  its remaining lists name. `docs/fixtures/paimon-purge.sql` records the runs on copies of `br`,
  `cs`, `cl`, `dv` and `pcl` — a consumer gone, statistics kept, a new empty index manifest,
  `changelog/` gone, the table writable after — and `brp` is `br` purged. `PaimonPurgeFixtureTest`
  holds the plan on `br` to exactly the 17 files `brp` lacks (four data files, eight lists, the
  branch's manifest, three snapshot files, the tag) and `brp` to the truncate's four new files
  beyond the three manifests kept, and sweeps every fixture both ways: every planned data or
  changelog file is on disk (`pru` / `prua` apart) and every data file on disk is planned (the
  orphan-by-design tables apart). The table panel's `Purge` section leads with the truncate it
  writes and what it keeps, names the snapshots, branches, tags and consumers, and lists every
  file with the step that takes it; `Maintenance` carries a `purge_files` row in the error colour
- **A Paimon file records the bucket count it was written under, and a write is refused while
  it differs from the table's — so the integrity check compares the two.** Every manifest entry
  carries `_TOTAL_BUCKETS`, and at release-1.3.1 `AbstractFileStoreWrite.scanExistingFileMetas`
  restores a bucket's files before writing and refuses when their count is not the `bucket`
  option in force ("Try to write table with a new bucket num 2, but the previous bucket num is
  1. Please switch to batch mode, and perform INSERT OVERWRITE to rescale current data layout
  first."), and `FileStoreCommitImpl` refuses one partition's entries under two counts unless
  the commit is an `OVERWRITE`. `SchemaManager` lets the option change — never from or to -1,
  never through a dynamic option — and nothing else checks it, so the table reads fine and every
  write fails until the rescale. `paimonBucketCountChecks` in `model/Integrity.kt` puts each
  live file's recorded count beside the option, per line's latest snapshot (`BUCKET_COUNT`,
  figure `bucket`, or `bucket of <partition>`); an entry recording no count or one at or below
  zero — unaware or dynamic bucketing — is not compared, the commit's own rule. The file panel's
  `Total Buckets` row says the same on the file. `pbk` is the fixture: three writes under
  `bucket = 1`, `ALTER TABLE … SET TBLPROPERTIES ('bucket' = '2')`, copied on disk before the
  `INSERT OVERWRITE … SELECT *` that rescales it (`pbka`) — the scratch `INSERT` in between was
  refused with the message above, and the overwrite spread the three rows over `bucket-0` and
  `bucket-1` under `_TOTAL_BUCKETS 2`, after which the insert went through.
  `PaimonBucketCountFixtureTest` holds `pbk`'s three files to `1` against `2` and `pbka`'s to
  agreement, and `IntegrityFixtureTest` holds `pbk` to exactly those three findings
- **A Paimon bucket is drawn as the LSM tree its writer restores, and the next flush's compaction
  is planned the way `UniversalCompaction.pick()` plans it.** `model/PaimonCompaction.kt`:
  `paimonBucketLsms` groups a snapshot's live files by partition and bucket into sorted runs —
  every level-0 file its own run, newest first by `maxSequenceNumber` with `Levels`' tie-breaks,
  each higher level one run — and `planCompaction` applies the four branches read at 1.3.1: under
  `num-sorted-run.compaction-trigger` nothing; at it, size amplification (the runs newer than the
  oldest against 200% of it, into the top level) else size ratio (the newest runs within 1% of
  each other, into the level below the first left out, never level 0); above it, the run count
  takes the newest regardless. A lookup, deletion-vector, `first-row` or `force-lookup` table
  wraps that in `ForceUpLevel0Compaction`, which is why `dv` and `lk` compact after every append;
  `write-only` turns it off. **The oracle is the writer itself**: `pc` is seven one-row inserts on
  every default, and Paimon compacted after the fifth — five near-identical level-0 files,
  400% against 200% — so `PaimonCompactionFixtureTest` holds the plan at each snapshot to whether
  the next commit is a `COMPACT`, and sweeps that over every primary-key fixture (the forced-up
  ones compact every time, `px` never, the rest never reach the trigger). `pil` is the
  size-ratio branch's oracle, twice: a thousand-row file and four one-row ones never reach
  200% of the oldest run, so at the fifth run the walk over the newest runs' sizes stops at the
  big file — and, the output level never being 0, taking the level-0 file in takes every run,
  into level 5 — and at the tenth, the big file now at level 5, the four small ones go into
  level 4 and it stays put. An append table has no
  tree and no writer-driven compaction — Spark writes never run `AppendCompactCoordinator` — so
  its side is what `sys.compact` would pack: the files under 7/10 of `target-file-size` per
  partition, a task at `compaction.min.file-num` of them, which `rt`'s explicit compaction at
  `min.file-num = 2` pins. The trees ride the same deferred replay as the live files, on
  `PaimonSnapshotNode.bucketLsms`, with the schema's options and key-ness beside them; the
  snapshot panel's `Compaction` section leads each bucket with the verdict and marks a bucket
  past `num-sorted-run.stop-trigger` in the error colour, because that is the one where the
  writer blocks
- **What `sys.compact` does to a primary-key bucket is not the writer's pick, and it is planned
  from the same tree.** `model/PaimonFullCompaction.kt` reads the procedure's default —
  `compact_strategy => 'full'` — at release-1.3.1: `compactAwareBucketTable` calls
  `write.compact(partition, bucket, fullCompaction = true)` per bucket, and
  `CompactStrategy.pickFullCompaction` takes every run into one unit at the top level unless the
  bucket is one run at the top already, when nothing happens but a rewrite in place of the files a
  deletion vector marks (or `compaction.force-rewrite-all-files`, or `record-level.expire-time`,
  which is named and not evaluated). `MergeTreeCompactTask` then cuts the unit into sections of
  intersecting key ranges (`paimonIntervalSections`, the `IntervalPartition` the raw-split rule
  already used, now shared) and walks them in key order: a section of several files joins the
  pending rewrite, a lone file under `compaction.file-size` (7/10 of `target-file-size`,
  89.6 MiB on the 128 MiB primary-key default) joins it too, and a lone file at or over it flushes
  the pending rewrite and is **upgraded** — renamed to the top level, a `DELETE` at its level and
  an `ADD` of the same name at the top, no rewrite — unless it holds `-D` rows, which the top
  level drops, when it is rewritten alone; a pending rewrite of exactly one lone file is an
  upgrade too. `PaimonBucketLsm.keyRanges` carries each file's decoded `_MIN_KEY` / `_MAX_KEY`
  for the sections. `PaimonFullCompactionFixtureTest` holds it to nine runs: `psl`'s lone file
  upgraded and `se`'s two overlapping files rewritten into one, from the corpus, and
  `docs/fixtures/paimon-compact.sql`'s seven — the procedure on copies of `dv`, `pc`, `lk`, `pu`,
  `sgd`, `fr` and `pt` with `$files` before and after — where `pc`'s three lone small files in
  three key ranges are rewritten *together* (the small-file rule, which a mutation to "every lone
  file is upgraded" fails on `dv`), `pt`'s three lone files are upgraded and its two pairs
  rewritten into one each, and `sgd`'s one top-level file writes no snapshot at all. The `-D`
  markers dropped are stated; the commit's `delta_record_count` is the merged output against the
  rows removed, which no manifest figure predicts. The Paimon snapshot panel's `Full Compaction`
  sits under `Compaction`, and `Maintenance` carries a `sys.compact` row beside the writer's
- **A read as of a time is resolved the way the engine resolves it, and the rolled-back table
  is where that differs from "the newest snapshot before T".** `model/TimeTravel.kt`: Iceberg's
  `SnapshotUtil.nullableSnapshotIdAsOfTime` (1.8.1) takes the **last `snapshot-log` entry at or
  before** the time, and a log entry is a moment `main` was pointed at a snapshot — so on
  `rolled` a time between the abandoned commit and the reset lands on the abandoned commit
  (`currentAncestor = false`, `leftBehindAt` the reset), and the reset's own moment lands on its
  target through the reset's entry (`viaReset`). An expiry drops the removed snapshots' log
  entries, so the earliest resolvable time moves forward (`expired`: the log's ids are exactly
  the retained ones) and Iceberg raises `Cannot find a snapshot older than …` before it. Paimon's
  `SnapshotManager.earlierOrEqualTimeMills` (1.3.1) binary-searches ids by `timeMillis` for the
  latest at or before, nothing when the earliest is later — read here as the latest id at or
  before over `PaimonExpiryInput.snapshotTimes`, the same answer while commit times rise with
  ids. `TimeTravelSection` sits beside the Iceberg log and on the Paimon table panel; its field
  is seeded with the expiry clock **exactly** (`formatAppTimestampExact`, milliseconds kept),
  because two commits a hundred milliseconds apart are one second on screen and the first
  capture resolved both seeds to the same wrong entry; `parseAppTimestamp` is the inverse and
  `FormatUtilsTest` round-trips it. `TimeTravelTest` pins all of the above
- **A rollback is read from the snapshot log, because it is written nowhere else.**
  `set_current_snapshot`, `rollback_to_snapshot` and `rollback_to_timestamp` write no snapshot:
  they move `main` and append a `snapshot-log` entry naming a snapshot the log already holds, and
  the commit they moved past stays in `snapshots` until an expiry removes it, on no ref and not an
  ancestor of the current snapshot. `model/SnapshotHistory.kt` reads the log in time order —
  an id's first entry is its commit, a later entry is a `RESET`, and the entries between the two
  are what it `leftBehind` — and `currentAncestorIds()` walks the parent chain from
  `current-snapshot-id`, which is the flag Iceberg's own `.history` table prints as
  `is_current_ancestor` and the oracle `RolledBackFixtureTest` holds it to (`true, true, false,
  true, true` down `rolled`'s log). The builder carries `SnapshotNode.leftBehindAt` from the
  newest metadata, so the abandoned commit's panel and IDE row say which reset stranded it; the
  metadata panel's log leads with the event and colours the reset row, since a column of "made
  current" with one "set back" in it has to be findable without reading every row. The abandoned
  commit gets a column of its own from `snapshotTracks` for free: it is a second child of the
  reset's target, and the trunk rule keeps `main` where it was
- **And the rollback itself is planned, with the expiry that follows it.** `model/IcebergRollbackPlan.kt`
  reads `SetSnapshotOperation` (1.8.1): `rollback_to_snapshot` only onto an ancestor of the
  current snapshot (`Cannot roll back to snapshot, not an ancestor of the current state`),
  `set_current_snapshot` onto any snapshot the table holds, `rollback_to_timestamp` onto the
  newest current ancestor whose timestamp is *strictly* before the time (`findLatestAncestorOlderThan`;
  the first commit's own moment is refused with `Cannot roll back, no valid snapshot older than`)
  — so every current ancestor has a window of times that land on it (`timestampWindow`,
  `rollbackTargetForTime`). The plan names what main moves past (`leftBehind`: the current
  ancestors the target's line does not reach, with the refs that still hold each) and builds
  the metadata the commit writes (`after`: main and `current-snapshot-id` moved, a `snapshot-log`
  entry added), which is what the expiry planners are then run on — the snapshot panel's
  `Rollback` section says what an `expire_snapshots(older_than = now)` after the rollback would
  remove and free, the reverted commits' files among it, since that is what a rollback costs on
  Iceberg and Paimon's costs at once. `sweep` and `rolled` each record a reset in their metadata
  log, and `IcebergRollbackFixtureTest` holds the plan from the version before to the version
  after and to the log reader's own `leftBehind`; `docs/fixtures/rollback.sql` records the
  refusals on `sweep`, `branched` and `rolled`, `set_current_snapshot` moving `branched`'s main
  onto `audit`'s tip, and the timestamp rule a millisecond after a commit and at its own moment
- **A null sequence number on an entry means "the manifest's", never "unknown".** Iceberg inherits
  it: an entry written by the commit that wrote its manifest stores nothing, because every entry
  that commit adds shares one number, and only an entry *carried forward* records one of its own.
  `effectiveSequenceNumber` in `IcebergSchema.kt` is the single reading of that rule, and
  `FileNode.sequenceNumber` / `.sequenceInherited` carry it to the panel — which said `N/A` for three
  of `mor`'s four files until it existed. The manifest's number reaches the node from the *builder*
  rather than being looked up from a parent, because one file can hang under several manifests and
  the panel would have to pick one. It is not only a display fact: which delete files a scan applies
  to a data file is decided by comparing these two numbers. **And a manifest with no number is a
  v1 manifest, whose entries are at 0** — the spec's own reading ("sequence numbers for all files
  must default to 0"; "use 0 when reading v1 manifest lists"; a v1 snapshot's is 0 too), so
  `effectiveSequenceNumber` returns a `Long`, never null, and `FileNode.sequenceDefaulted` says
  when the 0 is the reader's rather than the writer's. `v1` is the fixture: upgrading rewrites
  nothing, so its v1 manifests sit under v2 metadata, and a merge-on-read delete written after the
  upgrade reaches a v1-written file *by the sequence rule* (2 ≥ 0) rather than by the rule being
  skipped for a missing number — which gave the right answer for the wrong reason and no answer at
  all for an equality delete. The same default orders the siblings: a v1 manifest draws first, not
  last
- Spec constants live in `IcebergSchema.kt` (`ManifestContent`, `ManifestEntryStatus`,
  `DataFileContent`) and `PaimonSchema.kt` (`PaimonEntryKind`). Prefer them over 0/1/2 literals
- **An expired snapshot is a state, not a read error, and the rule needs both of its halves.**
  `expire_snapshots` deletes the dropped snapshots' manifest lists and rewrites `metadata.json`
  without them, but the older versions stay on disk (`write.metadata.previous-versions-max`, a
  hundred by default) and still list them — so every production table opens with snapshots whose
  manifest list is gone, and this drew a `SNAPSHOT READ ERROR` for each. `UnifiedSnapshot.expired`
  is true when the manifest list is missing **and** the *current* metadata — the highest version,
  by the same order `metadatas` is sorted in — no longer lists the snapshot. Both conditions,
  because a snapshot the current metadata lists with no manifest list behind it is a broken table,
  and `ExpiredSnapshotsFixtureTest` deletes the surviving list from a copy to keep that an error.
  An expired snapshot carries no manifests, so the builder gives it no `change`, no diff and no
  delete-reach: its summary is all the writer left of it, and the card and panel say so. The
  precedent is the version hint below — absence that the format defines is not a failure to read
- **A metadata file's codec is read off its name, the way Iceberg reads it.** Under
  `write.metadata.compression-codec = gzip` every `metadata.json` is gzip bytes and the name
  carries the codec *before* the suffix — `v3.gz.metadata.json`, a metastore's
  `00003-<uuid>.gz.metadata.json` (`TableMetadataParser.getFileExtension` at 1.8.1) — with the
  older `.metadata.json.gz` still accepted by `Codec.fromFileName`. `isMetadataFileName`,
  `isGzipMetadataFileName` and `metadataVersionFromFileName` in `model/IcebergPaths.kt` are
  the one reading of that naming, `IcebergReader.readMetadataText` decompresses by it, and the
  listing, the detector, the object-storage glob (`*.metadata.json*`) and the desktop
  fingerprint go through the same predicate. `gzmeta` is the fixture, and every version of it
  was a `read-metadata-json` error before — the table opened as nothing but errors. **A
  catalog table's version is in its name too**: `BaseMetastoreTableOperations` names a version
  `%05d-<uuid>.metadata.json` from `00000`, and `metadataVersionFromFileName` reads the number
  off that shape as well as off `v<N>`, so a Hive, Glue or REST table's cards say `METADATA
  147` and its versions order by number rather than only by `last-updated-ms`;
  `MetastoreMetadataNamingTest` copies `test` under those names, and `wmp` is the one table an
  engine wrote under them — three versions from `00000-<uuid>` and no `version-hint.text`,
  which a catalog keeps in its own store; `HadoopTables.load(<directory>)` matches `v<N>` alone
  and finds no version there, so `iceberg-scan-plans.scala` loads a table with no hint by the
  path of its newest metadata file, which `HadoopTables` and `spark.read.format("iceberg")`
  both take
- `versionHint` is nullable — `version-hint.text` exists only for HadoopCatalog/HadoopTables
  tables, so absence is normal and must not be reported as a read error
- **Nothing leaves the graph silently.** `GraphAggregation` draws the first
  `AggregationPolicy.pageSize` (24) siblings of a kind under a parent and folds the rest into one
  `GroupNode` that states the count and expands. `ManifestNode`/`PaimonManifestNode` still carry
  *every* entry in `entries`, and the inspector lists all of them. Expansion state is a
  `Set<String>` of group ids in `AppState.expandedGroupIds`, passed to `layoutGraph`; an id is
  `grp_<parentId>_<kind>_<pageIndex>`, so it survives the graph rebuild that expanding causes.
  Three rules the pass must keep, each with a test that fails without it: removal is by
  **reachability from the original graph's roots**, never by subtree, because one manifest is a
  child of every snapshot carrying it forward; every departed node is attributed to exactly one
  group, so `sum(group.hiddenNodeCount)` equals what actually went; and an `ErrorNode` is never
  grouped, with errors inside a collapsed subtree counted in `hiddenErrorCount` and shown in red
  on the card. A fourth follows from the first: **a group whose parent is not kept is not
  emitted** — it would reach ELK with no edge and land in the first column over the table root
  (`mor` at page size 3) — and its members are attributed to whichever group hid the parent.
  Never add a cap that isn't visible in the UI
- **Expanding is per group; the inverse is per parent.** Opening every page of a node leaves no
  `GroupNode` beside it, so the affordance that expanded is gone and the reader has nothing left to
  click — which is why `Back to one page` hangs off the *parent* in the inspector's header row
  rather than off a group, and why it is one control for all thirteen node branches rather than
  thirteen. `GraphAggregation.expandedGroupIdsUnder(parentId, expanded)` decides which ids belong
  to a parent by **generating** candidates for every `AggregationKind` and page and intersecting
  with the expanded set, never by parsing one: an id is `grp_<parentId>_<kind>_<page>` and a parent
  id contains underscores, so `man_3` and `man_3_manifest` cannot be told apart by splitting
- **A label column is a width; a value column is a share.** `DetailRow`'s key holds a vocabulary
  this repository chooses — `Sequence Number`, `Statistics`, `Added Snapshot` — so a label that
  does not fit is a defect every time, the same rule that makes `GroupCardWidthTest` legitimate
  where a general width sweep would not be. Its value holds a path or a bound the *table* decides,
  where ellipsis is the design. So `DetailTable` derives one width for every row from its own
  width, clamped to 84–190dp, and `DetailRow` takes `Modifier.width(it)` for the key and
  `weight(1f)` for the value. One number per table is what keeps the values on one x; a fraction
  cannot work at all, because the share that fits `Statistics` at the 200dp minimum is 600dp of
  label at 1400dp
- **`NodeTooltip` states its width and is rendered for every node kind.** It is `DetailTable`'s
  other caller, and it sized itself with `IntrinsicSize.Max` — which asks a layout for a width
  without measuring it, something a `BoxWithConstraints` cannot answer and throws on. Nothing had
  ever rendered the tooltip, so that crash would have shipped to the first hover. Keep it at a
  stated width: an intrinsic one is also decided by the longest unwrapped value in it, so a
  tooltip's shape changed with whichever path the table happened to hold
- **The inspector header is a `FlowRow`, and the render that proves it is the narrow one.** The
  title and the actions shared a `Row` until a third action arrived. A `Row` neither wraps nor
  clips, and it measures unweighted children before weighted ones — so at the 300dp the pane opens
  at (200dp minimum, `App.kt`), the buttons took the whole line, the title laid out one character
  per line under them, and the rightmost button painted past the panel edge unreachable. Every
  existing capture renders at 1400dp and looked correct throughout; `collapse-pages-narrow-1.png`
  renders at 300dp, which is the width the defect exists at. Any new header action goes in that
  `FlowRow`, and the title stays `maxLines`-capped
- **Paging can be switched off entirely, and that is a decision about one table.**
  `AppState.drawEverything` swaps the policy for `AggregationPolicy.NONE` — the same "draw every
  node" the layout tests have always used — because expanding group by group could never reach a
  parent that only appears *because* of an expansion. It is **not persisted**, unlike
  `graphPageSize`: a page size describes this reader's screen and holds for every table, while
  "draw all of it" was consented to against a node count the reader had in front of them, and
  re-applying that to the next table opened applies a consent never given for it. Opening another
  table and choosing a page size both turn it back off, and the menu item carries the count it is
  about to draw, because that figure is the whole of what is being agreed to
- **A menu's items are a composable; the menu is not capturable.** `GraphOptionsMenuItems` in
  `ui/GraphStatusBadge.kt` holds everything the badge offers — which page size carries the check,
  what the paging item says, which of the two are dead — and `DropdownMenu` holds only the popup
  around them. The split is what puts them in front of somebody: seeding `menuOpen` from a
  parameter was tried first and a `DropdownMenu` in an `ImageComposeScene` drew its items at one
  scene height and nothing at all at another, which is a capture worse than none. Rendering the
  items directly is the same idea as `sectionCollapse` and `startRequested` — a state a click
  produces is a state a render never reaches — applied to the content rather than the state. The
  menu's heading is laid out against `MENU_ITEM_PADDING + MENU_CHECK_SIZE + MENU_CHECK_GAP` so it
  starts where the choices start rather than where their check marks do
- **The page size is a setting, and two things travel with a change of it.** `AppState.graphPageSize`
  is persisted and feeds `AggregationPolicy`; `GraphStatusBadge` on the canvas both states the
  figures and offers the choices — six listed sizes and `Other…`, which opens a dialog for a typed
  one. `parsePageSize` is the one place a typed size is read, and it accepts the thousands
  separator the bounds line prints. The dialog's field is `PageSizeField`, a composable of its own
  for the same reason the menu's items are: a dialog is a window and a capture cannot open one. Changing it clears `expandedGroupIds` — a group id names a page
  *at a size*, so the same id means a different set of siblings at a different one. Every cached
  session stays: `TableSession.policy` records what the graph was drawn under, and a cache hit
  whose policy differs from the one in force is **redrawn from its retained table model** rather
  than restored, which is a layout and not a read. The same check is what pages a table again on
  return after it was drawn whole. That redraw merges no drags — node ids such as `table_root`
  and `snap_<id>` repeat across tables, and the drags on screen belong to the previous one
- **Which siblings get drawn and which sibling sits above which are one decision.**
  `SiblingOrder` is the single definition, read by `GraphLayoutService` for placement and by
  `GraphAggregation` for membership. The builder's emission order is not it: a manifest several
  snapshots carry forward is emitted once, under whichever snapshot first wrote it, so every
  later snapshot would page through another snapshot's order
- **Aggregation runs twice, and the second pass is for rows.** Rows are attached after the first
  pass so they are only read for the data files that survived it; they then go through the same
  pass rather than being the one kind exempt from the page size. The second pass can only touch
  rows — every other kind is already at or below the page size, and a `GroupNode` has no
  `aggregationKind()`, so it never becomes a member of anything
- **A table in object storage is opened by supplying the missing `FileSystemProvider`, not by
  threading a storage object through the model.** `java.nio.Path` already *is* this app's storage
  abstraction — the model resolves manifests against their list's directory, walks `metadata/`, asks
  whether a data file is there, all in `Files` and all correct for any filesystem. So `s3://`,
  `gs://`, `gcs://` and `r2://` get a provider (`ObjectFileSystem.kt`, registered through
  `META-INF/services`) and the model layer is untouched. The alternative — a storage interface —
  would have been a parameter on `UnifiedTableModel`, every `UnifiedSnapshot`, `UnifiedManifest`
  and `UnifiedDataFile`, and on the `DeferredRead` lambdas that read lazily from inside graph
  nodes, to say something only the location knows. **Write is a `ReadOnlyFileSystemException`, so
  "all data access is read-only" is a type here and not only a rule in this file.** `toFile()`
  throws for the same reason: returning a plausible `java.io.File` is exactly how a remote path
  silently becomes a read of a local path that is not there
- **HDFS is read over WebHDFS, behind the same calls, and with no Hadoop client.**
  `ObjectStorage`'s five primitives — list, glob, is-directory, read, find tables — sit behind a
  `RemoteBackend` chosen by scheme: `DuckDbStore` for the object stores, `WebHdfs` for
  `webhdfs://` and `swebhdfs://` (Hadoop's own names), and the caches and `ObjectFileSystem` above
  them are shared, so the model reads HDFS through `java.nio` exactly as it reads a bucket. The
  HDFS client is the namenode's RPC and tens of megabytes of `hadoop-client`; WebHDFS is HTTP and
  JSON the JDK already reads, on by default at 9870 (50070 on Hadoop 2). Four behaviours of it
  shape the code, each seen on `apache/hadoop:3.4.1`. **A listing carries lengths and times**
  (`LISTSTATUS`, one request per directory), so `Entry` has a size and a modification time on
  HDFS where DuckDB's glob gives neither, and a directory is a directory — the table root is
  one, unlike a bucket's. **An `OPEN` is a 307 to a datanode named by the hostname it registered
  with**, which often does not resolve outside the cluster; the redirect is followed by hand so
  the failure names the datanode. **A `LISTSTATUS` on a file answers the file itself** with an
  empty `pathSuffix`, which reads as nothing under it. **A refusal is a `RemoteException` whose
  class names the case** — `AccessControlException` (403, with the user and the inode), a
  standby, a missing path (404), and 401 for a cluster wanting Kerberos, which is not spoken —
  and `WebHdfs.failure` says each in terms of what to do; `WebHdfs.PermissionDenied` is its own
  type because the warehouse walk (`globTables`, a breadth-first walk put to
  `TableFormatDetector` at each directory, stopping at every table) passes over a directory the
  user may not list with a warning, where a refusal on the root is thrown — permissions on HDFS
  are per directory, and one private database would otherwise hide a whole warehouse. The user
  is simple authentication's `user.name`: from `WebHdfs.setUsers`, **scoped to a location and the
  nearest one holding a path deciding** — a user per namenode read two locations on one cluster
  as whichever was set last, where permissions are per directory — else what Hadoop's client
  sends, `HADOOP_USER_NAME` or the login name. A location's user reaches the location and what is
  under it and never the directory above, so `isDirectory` asks the path itself where its parent
  resolves to another user, and `glob` descends the literal segments before its first wildcard
  rather than matching each from its parent's listing — `icelens --hdfs-user hadoop` on a table
  inside a directory only `hadoop` may list was refused at that directory until both did. The refusal leads with the user and the remedy and
  puts the namenode's own sentence last, since a workspace row shows four lines and the inode's
  owner and mode are the part that may be cut. **DuckDB reads no `webhdfs://`**,
  so `SampleRowReader.resolveDataFile` hands every SQL reader a local copy (`WebHdfs.localCopyOf`),
  streamed once per session into a `LocalCopyCache` — the Avro transcode's cache, extracted —
  bounded at 2 GiB, keyed by the file's length and time, under the file's own name. **A table
  written on HDFS records `hdfs://namenode:8020/…` everywhere**, and nothing here opens that
  scheme, so `resolveRecordedOrRebuilt`'s `pathOf` fails inside its `runCatching` and every path
  resolves by the rebuild under the table root — `hdfsw` is that table, written by Spark into the
  lab, and it reads with the rows Spark read both from the copy and over WebHDFS, its positional
  delete still matched to its data file by the recorded `hdfs://` path
- **Every `read_parquet` passes `hive_partitioning = false`, and the sweep that found why is the
  statistics check.** Both formats lay files out under `name=value` directories and both write
  the partition columns into the file, so the path is a layout convention and the file is the
  truth. DuckDB reads such paths as Hive partitions by default — a column per segment, typed from
  the path text, overriding a file column of the same name — which is what had `parted`'s
  `amount` (a `DECIMAL(9,2)` in the file, `amount=98765.43` in the path) reading as text and
  `pt`'s `dt` (a `DATE` in the file, `dt=19787` under `partition.legacy-name`) as a `BIGINT`: a
  row lookup on either compared the wrong type and found nothing, and on DuckDB 1.4.4 the
  DATE-over-BIGINT collision was an `INTERNAL Error: Vector::Reference used on vector of
  different type` that **invalidated the connection for every query after it**. The first
  version of the statistics check coerced the two readings back; the sweep passing without the
  coercions once the flag was set is what says the flag is the whole fix. `parted` and `pt` pin
  it from both lookups
- **The bytes come from DuckDB, and that was measured against the alternative.** AWS's
  `aws-java-nio-spi-for-s3` was run against a MinIO container before this was written. Three things
  decided it: DuckDB is **already a dependency** where the SPI adds 48 jars and 34 MB to `core` for
  one scheme; DuckDB reads the **sample rows** too, so there is one credential configuration rather
  than two for `read_parquet`; and **the SPI's errors do not survive the boundary** —
  `Files.exists()` is specified to answer `false` rather than throw, so a 403 on a bucket came back
  *identical to a missing table*, the likeliest failure reported as the one thing it is not.
  `ObjectStorage.describe` tells a 403, a 404 and a refused connection apart and says what to do
  about each, because one generic message is how a reader re-clicks forever. The SPI also could not
  be configured per location: its `newFileSystem(URI, Map)` builds a CRT client that ignores the
  configuration's own region
- **Two caches stand between the graph build and the network, and without them this is unusable.**
  A graph is built for every artifact the metadata names and `Files.isRegularFile` runs once per
  data file — a thousand-file table would be a thousand round trips before anything is drawn. So
  `ObjectStorage` caches a **directory listing** per prefix and the **bytes** of the objects it
  reads. `list` globs the whole subtree and derives one level from it rather than globbing one
  level, because object storage has no directory entries and a one-level glob silently omits every
  subdirectory; that costs a subtree listing, so it belongs on `metadata/`, never on a warehouse
  root. A warehouse is scanned by `globTables` instead — two globs for the two path shapes the
  formats are detected by, rather than a request per level per table
- **The same caches make "has this changed" a question about memory, so change detection has to
  invalidate first.** `AppState.remoteTableFingerprint` calls `ObjectStorage.invalidate` on the
  table's `metadata/`, `snapshot/` and `schema/` prefixes before listing them, because a
  fingerprint served from a cached listing is frozen at whatever the first read produced — a
  remote table would never reload, however many commits it received, and an explicit reload would
  re-decode the metadata the table used to have. `invalidate` sweeps **both** maps under the
  prefix, since a stale listing and stale bytes fail differently: the first hides a new snapshot,
  the second re-reads the old one. `RemoteTableTest` writes a second object through DuckDB and
  asserts *both* directions — still stale before, current after — because only the pair says the
  invalidation is what did it
- **Locality decides the poll cadence, and that is a cost decision, not a tuning one.** A local
  check is a `stat` against a warm page cache; a remote one is a LIST against a store that bills
  per request. On `FILESYSTEM_POLL_INTERVAL_MS` (3s) that is 1,200 requests an hour per remote
  root for a table nobody is committing to. So remote work runs on `REMOTE_POLL_INTERVAL_MS`
  (30s): the open table's fingerprint, and the workspace sweep, which for a remote warehouse is
  two recursive globs over the whole thing rather than a directory walk. The mechanism is
  `scanWorkspace(items, includeRemote = false)`, which **omits** those roots rather than reporting
  them empty — the fold already reads a missing key as "not covered" and leaves the root alone,
  so the slower cadence needed no new state. The default stays `true`, because an explicit
  refresh must refresh the roots the reader pressed it for
- **A listing that could not be done is a third answer, and spelling it as the second is how a
  refusal disappears.** `globTables` used to wrap both globs in
  `runCatching { }.getOrDefault(emptyList())`, which could only absorb real failures — `glob`
  already answers an empty list for a prefix holding nothing — so a refused key produced exactly
  what an empty warehouse produces. It throws now, and `scanWorkspace` catches it into
  `WorkspaceScan.unreachable` rather than into either of the other two maps, so the existing
  "a root the sweep did not cover is left alone" rule keeps the tables the reader had. The message
  is the store's own, drawn under the root with the control that fixes it: **the secret is
  session-only by design, so a saved location with a typed key arrives unusable on every restart**,
  which makes this the ordinary state rather than an exceptional one. The same trap sits one level
  down and is why `remoteTableFormat` (`ui/WorkspaceUtils.kt`) and the CLI's `probeRemote` glob
  first — `TableFormatDetector` asks `Files.isDirectory` of each marker, which is specified to
  answer `false` rather than throw, so a throwing glob has to run first or a refused key and a
  dropped table are the same answer. **It does not ask the table root itself**: object storage has
  no directories, `ObjectStorage.isDirectory` looks one level down for an object, and a table root
  holds only prefixes — the check it used to open with answered UNKNOWN for every table in a
  bucket, which `readTableModel` opens as Iceberg, so a Paimon or Delta table there was read as the
  wrong format. `RemoteTableTest` holds `mor`, `dv` and `dplain` in the lab to their formats
- **Credentials are a `CREATE SECRET` statement, which makes them the app's one SQL trust
  boundary.** `CREATE SECRET` takes no bind parameters, so every value is inlined; quotes are
  doubled, and the one field that cannot be escaped at all — the secret's *name*, which is an
  identifier — is rejected rather than escaped unless it matches `[A-Za-z0-9_]{1,64}`.
  `ObjectStoreCredentials` overrides `toString` to redact, because a data class prints every field
  and the obvious way to write "DuckDB rejected the credentials named X" would otherwise carry the
  key into a log line. `useCredentialChain` exists because on a developer's machine or an instance
  with a role the key is already in the environment, and asking for a paste is asking a reader to
  copy a secret into one more place
- **The IDE plugin shares the engine and nothing above it.** `intellij/` depends on `:core`, never
  on `:desktop` — see the architecture note for the Skiko clash that decides it. The one piece of
  *drawing* knowledge that is shared is `GraphNode.displayLabel()`, which lives in core because
  what an artifact is **called** is a fact about the artifact: two shells with their own vocabulary
  for one set of things drift the first time a node type is added. `GraphTree.details` lists a
  fact a table *may* carry — a row id, a WAP id, a sort order — only on the tables that carry it,
  so a v2 table's strip is the strip it was; `GraphTreeTest` pins both directions. The table's
  row carries one maintenance line, `Expiry (older_than = now)`, because an expiry is planned
  from the metadata alone (`planExpiry` off `TableNode.maintenance`'s newest metadata; a bare
  call on Paimon) — the rest of the maintenance summary walks a closure and stays in the desktop
  shell, and `details(node, nowMs)` takes the clock so the test's answer is the panel's. The
  three ref moves the desktop plans from the metadata alone are rows too: `Fast-forward` on a
  metadata row (every branch against every other ref, listed only where there is a pair), and
  `Rollback` and `Cherry-pick` on an unexpired snapshot's row, planned against the newest
  metadata `GraphTree.Item` carries — `details(node, nowMs, newest)` — since the strip lists a
  node without the graph. The deferred `Missing files` row on a Paimon table ends with what
  `remove_unexisting_files` would do about them, planned over the same report. It is
  deliberately not what `GraphSearch.searchableText` answers — a label is one line chosen to fit a row, so a manifest
  reads by its add count and cannot be found by its path, which is right for a label and wrong for
  a search. **`GraphTree` is core's, and it is the vocabulary of the *narrow* shells** — the IDE
  strip and the command line both list a node rather than draw it, and they print the same rows
  because they call the same function; `model/GraphTree.kt` builds the tree with no toolkit in it
  (`GraphTree.Item`, a node with its children), `plugin/SwingTree.kt` wraps an item in the
  `DefaultMutableTreeNode` the IDE's `Tree` draws, and the CLI indents it. The desktop inspector
  deliberately does *not* use it: a panel per node kind with tallies and drill-downs is a
  different shape from a docked strip answering "what am I looking at", so a shorter list is
  the design rather than a subset. **A row that costs a read is not
  in `details`.** A file's history walks every retained snapshot's entries, so `GraphTree.details`
  stays eager and `GraphTree.deferredDetails` holds the `History` row; `IceLensPanel.showDetails`
  puts the eager rows up, draws that row as reading, and fills it from a `Task.Backgroundable`,
  keyed by a selection generation so a scan landing for the previous click is dropped rather
  than written under the wrong node. **A check that costs no read is one `Checks` row**
  (`GraphTree.CHECKS`): the metadata file's figures, a manifest's counts, length and partition
  ranges, a file's partition against its bounds, and their Paimon twins — every figure with
  both sides folded into `all 40 figures agree` or `2 of 40 DIFFER — last-column-id: 1 recorded,
  7 folded`, since the strip's reader wants the exception findable without the desktop, and a
  figure with one side only is counted apart rather than as agreement
- **The command line is the third shell, and it says nothing of its own.** `cli/` depends on
  `:core` only, like the plugin, and every command prints a core function: `summary` and `show`
  are `GraphTree.details` (with `deferredDetails` read rather than drawn pending, since a
  terminal has no placeholder to fill later), `tree` is `GraphTree.build` one line per item with
  the node id in brackets — the id `show` takes — `check` is `integrityReport` with the findings
  as a table and **as the exit code** (1 on a disagreement or a read error, which is what a
  cron job or a CI step branches on) — `check --files` is the desktop's second click under
  `Integrity` too, `sweepFileStats` over every live data file with no cap, since a terminal has
  no next page to click for, and `checkStatisticsFiles` over the statistics files, with a file
  that could not be read an exit 1 of its own, because from a cron job "not compared" is the
  finding (`orcfmt` is the table that says so; `FileStatsSweep.describe` names the count not
  read, on both shells) — `lookup` is `RowLookup`/`PaimonRowLookup` behind the same
  `evaluateScan(...).ruledOutFileKeys(...)` the desktop's row-lookup section reads, its filter
  argument the whole clause `parseScanFilter` takes (`"id = 4"`, `"id IN (1, 2)"`, `AND`/`OR`/
  `LIKE`; a parse failure points a caret at the offset), the current snapshot read to the end
  rather than a page a click, each hit printed with its fate — the same `RowFate` the panel
  colours — `plan` is `maintenanceSummary` at `--at` (epoch milliseconds or an ISO instant,
  now by default), with the two lines the desktop plans only behind a click run rather than
  left `not walked`: `remove_orphan_files` over `TableNode.unreferencedFiles`, on Paimon
  `remove_unexisting_files` over `missingFiles` and `planUnexistingFiles`, and on Delta
  `VACUUM` over `planVacuum`'s listing; `plan <table> <procedure>` is `maintenanceDetail` over
  one of those lines (`model/MaintenanceDetail.kt`) — the plan in full, as notes and tables of
  every snapshot, file, partition or tag it acts on, each verdict cell in the words the
  desktop's section prints, which is why `verdictText()` on the expiry verdicts and `label` on
  `OrphanFate`, `VacuumFate` and `LogCleanupFate` are core's now and the sections call them. The
  procedure is named by its `maintenanceKey` — lower case, `sys.` and a parenthesised clause
  dropped, both manifest merges `manifest_merge` — or as the summary spells it, and a name the
  table plans nothing under is a usage error listing the keys it does; the summary's last line
  lists them too. Every line has its tables — a sweep holds every fixture's lines to that — and
  where the desktop draws only groups (a rewrite's, a merge's bins, a Delta OPTIMIZE's bins) the
  detail lists the files or manifests in them too, since a terminal has no drill-down. Cells a
  section built inline moved to the plan types for this (`RewriteGroup.verdictText`,
  `DanglingDeletePlan.verdictText`, `ManifestRewriteKind.verdictText`, the merge bins',
  `PaimonFastForwardPlan`'s five cells, `DeltaOptimizeBin`'s). `--files` is the one read a
  detail starts, and only for `rewrite_position_delete_files`: the delete files rewrite-all
  would rewrite, opened through `PositionDeleteRewriteDrops` for which positions it keeps — the
  desktop's click under that section. `--zorder a,b` plans a Delta `OPTIMIZE ZORDER BY` those
  columns in place of the bare call, and `--where "p = 'x'"` over the partitions the clause
  matches — the desktop section's two fields, the clause read as Spark SQL, so an unquoted value
  is a usage error with the caret under it. `plan` exits 0 whatever
  it says, being a plan and not a check — and `export` is `GraphExport`'s SVG, JSON or CSV to
  standard output or `--out`. A local table path is made absolute before it is opened, as the
  desktop's workspace and the IDE's virtual files already are: `MissingFilesReport` normalises
  its paths and `PaimonLookupFile.localPath` is the path as given, so a relative root had
  `pru`'s two missing files match no live file and `remove_unexisting_files` plan nothing.
  `--json` on the first six is the same rows as an object, for a
  script. Three rules. **Standard output is the answer and nothing else**: the engine's logging
  goes to standard error at `WARN` (`cli/src/main/resources/logback-cli.xml` — named apart from
  the desktop's `logback.xml` because the two jars share the installed app's classpath, and
  `main` and the bundled launcher both select it by `-Dlogback.configurationFile`), so a pipe
  carries no log line. **Nothing is laid out that is only listed**: `GraphLayoutService.assembleGraph` is
  `layoutGraph` up to ELK — the build, the aggregation pass, the rows, the pass again — and
  `tree`, `show`, `summary` and the CSV take it and skip the second a layout of a few thousand
  nodes costs; only the SVG and the JSON export, which carry positions, are laid out. **The
  page size is the app's unless told otherwise** — `tree` folds past 24 siblings into a group row
  as the canvas does, `--all` draws every node, and `export` is of the whole table unless
  `--page-size N` folds it, since an export from a terminal is of the table and not of a page of
  it; `lookup` draws every node too, so its pruning sees every file rather than the page's;
  `show` searches the whole table so an id past the page is found, and reads rows only for a
  `row_…` id. Exit codes: 0, 1 findings, 2 the command line, 3 not a table or no such node.
  **A table in object storage takes the desktop form's fields as options** — `--endpoint`,
  `--no-ssl`, `--url-style`, `--region`, and `--credential-chain` or `--key-id` with
  `--secret-stdin` — built into one `ObjectStoreCredentials` by `ObjectStoreCredentials.forLocation`,
  the function `RemoteLocation.credentials` calls too, so the two shells scope a key to its bucket
  and name its secret alike. **The secret is never an argument**, where it would sit in the
  shell's history and every process listing: `--secret` is refused with that reason, and the
  secret is the first line of standard input (a session token the second), or a prompt with no
  echo on a terminal (`Console.readPassword`; `isTerminal` read reflectively, since from JDK 22 a
  console exists with the streams redirected). With no option the store is asked without a key,
  which opens a public bucket only; an option on a local table is a usage error. The table is
  probed with a glob before it is opened, so a refused key says `Access denied` rather than `not a
  table`, and a credential chain that finds nothing says where it looked
  (`DuckDb.rejectedMessage`) rather than DuckDB's `Secret Validation Failure`. `IceLensCliTest`
  holds `summary`, `check`, `tree` and `lookup` on the lab's `mor`, `dv` and `dplain` to their
  local output, a wrong key and a closed port to their messages with the secret in neither, and
  every refusal without a store. **A table on HDFS takes `--hdfs-user NAME`** and no other storage
  option, the object-storage ones refused there by name; without it the user is Hadoop's
  default. The same test holds `summary`, `check --files`, `tree` and `lookup` over WebHDFS to the
  local output, a refused user to `Permission denied` naming it, and a closed port
  **And the binary ships inside the installers**, as jpackage's second launcher
  (`desktop/launchers/icelens.properties`, `--add-launcher` on the app-image build alone, since
  the .dmg, .msi and .deb are packaged from that image): `Contents/MacOS/icelens` in the .app,
  `bin/icelens` under `/opt/iceberglens`, `icelens.exe` with a console beside the app's — a
  symlink onto the PATH is enough, and `cli/build/install/icelens` stays the developer's copy.
  A launcher rather than a script under `app/resources/`, which was tried first: the runtime
  Compose jlinks has no `bin/java` (jlink's `--strip-native-commands`), and jpackage copies a
  resource without its execute bit.
  `IceLensCliTest` runs every command over `mor`, `dv` and `pbk` and holds the output to the core
  function it prints — the rows to `GraphTree.details`, the tree line by line to `GraphTree.build`,
  `pbk`'s three bucket-count findings to `integrityReport`, `--files` on `mor`, `pstats` and
  `orcfmt` to the sweep and the statistics check it prints, `lookup` on `mor` (`id = 5` live)
  and `lk` (`v = 'b'` superseded) to `RowLookup`/`PaimonRowLookup`, `plan` on `mor`, `orph`,
  `pe` and `pru` to `maintenanceSummary` line for line — `orph`'s ten orphans and `pru`'s two
  entries, the procedures' own runs, and `pru` again from a relative path — `plan` with a
  procedure on `br`, `mor` and `orph` to `maintenanceDetail` note for note and cell for cell
  (`MaintenanceDetailTest` finds and plans every line of every fixture, every row as wide as its
  headers, and holds the plans to the runs the fixtures record: `sweep`'s expiry, `br`'s purge,
  `orph`'s orphans and `dvac`'s VACUUM, the files the second table lacks being the rows the plan
  says go; `dopt`'s OPTIMIZE to the files `dvac`'s removed; `pmm`'s `compact_manifest` to the
  manifest of ten `pmma`'s snapshot 13 lists; `br`'s fast-forward leftovers to `brf`'s orphans;
  `sweepb`'s `dev` → `main` moving and the reverse refused; `mor`'s dangling deletes all kept, as
  `rewrite-where.sql`'s run kept them, and `--files` keeping one position and dropping two files) —
  the CSV to
  `GraphExport.toCsv` — and every refusal to its exit code and message, a bad filter to the
  caret
- **The tree follows structural edges only.** An `affectsLayout = false` edge is an annotation —
  snapshot lineage, or a deletion vector pointing at the data file it covers — and both run between
  nodes at one depth, so following one would make every commit a child of the commit before it and
  hang the whole history under itself once per metadata version. `GraphTreeTest` checks the *depth*
  for exactly that: containment is at most six levels, and a lineage-following walk grows with the
  commit count instead. A node reached from several parents is expanded under each, which is not a
  bug — one manifest genuinely is a child of every snapshot carrying its files forward
- **The secret is the one thing about a remote location that is not persisted.** Everything else —
  URL, key id, region, endpoint, TLS, URL style — goes into `java.util.prefs`, which is a plist in
  the user's Library on macOS and an XML file under `~/.java` on Linux: plain text, world-readable,
  backed up and synced. A cloud key written there is a key handed to every process the reader runs.
  So `RemoteLocation` **has no field for a secret at all** — there is nothing to accidentally
  serialise — and the typed one lives in `AppState.remoteSecrets` for the session. The form says so
  under the field rather than leaving it to be discovered at the next launch, and the default is the
  ambient credential chain, which on a machine with the AWS CLI configured needs no paste at all.
  A key is scoped to its **bucket**, never to the store: a workspace holding two buckets in two
  accounts must not send one account's key to the other's endpoint. **An HDFS location carries a
  user and no key** (`RemoteLocation.hdfsUser`, the eighth persisted field; an entry of seven
  still loads): the form shows a user field in place of the credential block for a `webhdfs://`
  or `swebhdfs://` URL, names the default it falls back to, and `applyRemoteCredentials` hands
  such locations to `WebHdfs.setUsers` and **never to DuckDB** — the credential chain is their
  default, and a chain `CREATE SECRET` that finds no key fails the whole set, dropping every
  object-store key beside it. An `hdfs://` URL is refused with the WebHDFS address to use
  instead, since 8020 is the RPC port. The workspace row's fix control reads `User…` there, not
  `Credentials…`
- **A remote root is added by a second control, and the reading happens off the main thread.** The
  native chooser cannot browse a bucket — there is no directory to point at until credentials
  exist — so `Add remote storage…` is its own affordance rather than a mode of `Add to Workspace`,
  at secondary weight because a local warehouse is still the common case.
  `AppState.addRemoteWorkspaceRoot` is `suspend`: "is this a table" and "what is under it" are one
  filesystem call locally and network round trips here, so they run on `Dispatchers.IO` and only
  the *deciding* returns to the main thread, which is the one place `workspaceItems` may be
  written. **It probes first and lets that probe throw** — every other question it asks
  (`isDirectory`, `isTableLocation`) is written to answer `false` when it cannot tell, so a refused
  key would otherwise arrive as an empty warehouse with nothing to diagnose. A failed add also
  forgets the credentials it was given, or a mistyped key stays configured and shadows the correct
  one for the same bucket. **`canonicalWorkspacePath` must not send a remote URL through
  `File.canonicalPath`**: that resolves it against the working directory and stores
  `<cwd>/s3:/warehouse/db` in place of the location
- **A remote table's fingerprint is its file *names*.** An object listing through DuckDB carries no
  size and no modification time, so the local signature cannot be computed — but a commit to either
  format *adds a file* (`v<N>.metadata.json`, `snapshot-<N>`), so the set of names changes on
  exactly the events the poll is watching for
- **Every read opens through `StorageLocation.pathOf`, and nothing in core names `java.io.File`.**
  A `File` can only ever be a file on this machine's disk, so every reader that built one — the
  Avro reader, both JSON readers, the Puffin reader, the format detector — was a place a table in
  object storage could not reach. `Paths.get(URI)` dispatches to whichever `FileSystemProvider`
  claims the scheme, so the same call opens a local path today and a remote one as soon as a
  provider is installed, and no reader has to know which it got. The trap the type exists to close
  is that **`Path.of("s3://bucket/key")` does not fail**: it yields a *relative* path whose first
  segment is `s3:`, which then reports "not found" against the working directory — a wrong answer
  wearing a plausible message. `pathOf` throws `UnsupportedLocationException` naming the scheme
  instead. Avro needed one more piece: `DataFileReader` seeks, and Avro ships adapters for exactly
  a `java.io.File` and a `ByteArray`, so `AvroReader.ChannelInput` adapts its `SeekableInput` to
  the `SeekableByteChannel` that `Files.newByteChannel` returns for *any* filesystem. **And a
  node's `localPath` is that string** — `Path.toString()`, which prints a remote path as its
  URL — so a reader turning it back into a path with `Paths.get` walks into the same trap one
  step later; five vector readers had, and `ObjectFileSystemTest` now holds every file in core
  to `pathOf`
- `formatCount` / `formatCounted` / `formatBytes` / `formatBytesExact` live in core's
  `model/Figures.kt` — do not add private copies to a UI file or a shell. Byte units are binary and labelled as such (KiB, not KB)
- **A `GraphNode`'s declared width/height is what ELK reserves, and Compose clips nothing.** A
  card that draws more than its node declares loses the overflow under its own border with
  nothing failing — `SnapshotNode` declares 112dp instead of 84dp when it carries ref chips, and
  `GroupNode` sizes itself from the lines it will draw. Any card gaining content needs its node
  size revisited in the same change. **Card bodies go through `CardColumn`**, which provides
  `lineHeight = TextUnit.Unspecified`: Material3's body style carries `lineHeight = 24.sp` and a
  `Text` overriding only `fontSize` inherits it, so a 9sp label occupies 24dp and a five-line card
  wants 136dp whatever its font sizes say. That is what had the table card's snapshot count and
  current-version lines invisible on every table in the app for the whole life of the project. A
  raw `Column` in a card reintroduces it. **`CardHeightTest` is the assertion for all of this**:
  it draws each card inside `LocalCardHeightSlack` — 400dp beyond what the node declares — so
  `CardColumn` is measured unconstrained, and `LocalCardContentProbe` reports the height the
  content actually came to. Measuring the card at its own size cannot work, because that is the
  clamped number rather than a measurement of the clamp. The scene must be tall enough to hold
  every card at its slack height: a `Column` out of room measures what is left with a maximum of
  zero, and a probe reporting 0dp reads as a card that fits. It sweeps **every node of every
  fixture in both filter states**, not one instance per kind — a card's line count varies with what
  the artifact carries, so one sample measures whichever instance a fixture listed first — and a
  second pass draws them all again with the long names a real table has. `fileNameFromPath` throws
  the directories away, so the *last segment* is what has to be long; the first version of that
  constant measured a card as getting **shorter** under stress. Every `Text` a table's content can
  lengthen is now `maxLines`-capped, which is what makes the stressed measurement a bound rather
  than the tallest thing eight fixtures happen to contain, and the heights were tightened against
  it. The metadata card's file name was the one left uncapped, and macOS could not show it: a
  catalog's `00147-<uuid>.metadata.json` fills two lines there, and it took the suite run on Linux
  (`eclipse-temurin:17-jdk` with `libgl1` and DejaVu, the default sans-serif) to wrap it to a
  third — a height measured under one platform's font is a sample of that font. Kind coverage is checked against `GraphNode::class.sealedSubclasses`, so a node type added
  without a card fails here instead of needing a hand-maintained count, and the card a node gets is
  chosen by `GraphNodeCard` — one composable shared with the canvas, because a `when` written twice
  would let the sweep measure a card the app does not draw
- **Width is the same failure on the other axis, and only the group card can be swept for it.**
  A line too wide is ellipsised or wrapped inside the measurement, and ellipsis costs a card no
  height at all, so `CardHeightTest` cannot see it — `6 more metadata versi…` shipped and passed
  every check. `LocalCardWidthSlack` is the width twin of the height slack and is used by exactly
  one test, `GroupCardWidthTest`, because a general width sweep would be wrong: every other card
  prints something the **table** decides — a path, a file name, a branch — and a long one
  ellipsising is the design. A `GroupNode` prints a count and a noun from `AggregationKind`, a
  closed vocabulary this repository chooses, and a string we choose that does not fit the box we
  chose for it is a defect every time. The two slacks are never used together: with width slack a
  wrapping line stops wrapping, so a height sweep run with both measures a card the app never
  draws. The card's shape follows from the fix — **the noun is the eyebrow and the count is the
  value line**, the same shape as every other card here, because one sentence at 200dp truncated
  the half that says *what* was not drawn
- **Text sizes come from `TypeScale` in `ui/Typography.kt`, and nothing else names a number of
  `sp`.** Five steps at a ratio near 1.2 (10/12/14/17/21), replacing eight sizes from 8sp to 16sp
  chosen a call site at a time — consecutive steps 1.09x apart read as one flat size with noise on
  it rather than as a hierarchy. A step and a node's declared height are one decision: raising
  `TypeScale.small` by 6sp overflows the table and metadata cards, which is what `CardHeightTest`
  is there to catch
- **The graph model is in dp and the canvas surface is in device pixels; `zoom * density` is the
  only conversion.** ELK laid the graph out against card sizes the nodes declare in dp, and the
  cards are drawn with `Modifier.size(...dp)` — but the pointer, `BoxWithConstraints`'
  constraints, `graphicsLayer`'s translation and every `DrawScope` are pixels. Anything crossing
  goes through that one factor: node placement (`p.x.dp.roundToPx()`, because `Modifier.offset`'s
  lambda returns pixels), edge drawing (the whole `DrawScope` is scaled once), drag deltas,
  the marquee, culling, `clampOffset`, zoom-to-fit, scroll-into-view, the tooltip and the
  mini-map. Positioning in one space and sizing in the other draws every card over its neighbour
  at 200% and nothing at all at 100%, which is why `InspectorRenderTest` renders the same graph
  into a scene of twice the pixels at twice the density and asserts the drawing lands at exactly
  twice the coordinate. A new coordinate on this canvas needs its space named
- **A branch gets its own column, and a table without one is untouched.** ELK lays a layer out
  at a single x, which is right everywhere except the snapshot layer, where two commits being
  concurrent is what the reader came to see. `snapshotTracks` assigns a column the way
  `git log --graph` does — a commit takes the column its parent reserved for it, the first child
  continues in the parent's, every later child opens one and *holds* it until the walk arrives —
  and `spreadSnapshotBranches` runs last in `layoutNodes`, moving x only, pushing the layers to
  the right of the snapshots over by what the branch took. **The trunk is preferred at every
  fork, and that is not cosmetic**: `lineageChildren` ordered siblings by when they were written,
  so a branch that commits before the trunk's next commit was the "first child" and took the
  column its parent was drawn in — leaving the main line to change column halfway down and the
  root commit sitting under a feature branch's name. `branched3` is where that shows: `main`
  landed in column 3 and column 0 was labelled `staging`. `lineRanks` ranks every line — the
  `main` tip and its ancestors first, then each other branch's in the order the branches were
  made, a commit taking the lowest rank of any branch reaching it — and the sibling order puts
  the older line first, which is the only thing that separates two children of one commit when
  both are the tip of their own line. `main` is not a borrowed git convention here — Iceberg's
  spec requires the branch and ties `current-snapshot-id` to it. **Between two other branches
  the format records no such thing, and what it does keep is the metadata log**: a ref carries
  no time, but `CREATE BRANCH` writes a metadata version, so the lowest retained version whose
  `refs` lists the name (`SnapshotRefLabel.createdInVersion`, read off every version by the
  builder) says which branch is the older line — `nested` is the fixture, `b2` cut from `b1`'s
  first commit and committing before `b1` does again, where write order alone put `b1`'s fork
  commit under `b2`. Two branches the log cannot tell apart fall to name order. **And a column
  is never reused**: the depth-first walk would make that safe for overlap, but a column is
  named by the branch at its bottom, so it has to be one line — on `nested`, `b2`'s reservation
  was made after `main`'s last commit had freed column 0, and `main`'s three commits drew under
  `b2`. A graph with no branch drawn falls back to exactly the order it always had. It returns
  before touching a node when the highest column is 0, so a linear history draws exactly where
  it drew before. It also stands
  down entirely if the snapshots are not all at one x, since the shift is defined relative to
  that. `lineageChildren` is shared with `snapshotLineageOrder` because the two have to agree on
  which child is first: one walks it next, the other gives it the parent's column
- **A column is named by the branch at its bottom, and a tag never names one.** `snapshotColumns`
  in `service/SnapshotTracks.kt` groups the drawn snapshots by rounded x and takes the refs of the
  bottom-most commit in each — commits are drawn oldest-first downwards, so the bottom of a column
  is the tip of that line, and a branch ref on the tip is what a line of commits *is*. It filters
  to `isBranch`, which rejects a tag at both ends of the rule: partway up a column a tag marks a
  point in history rather than the line, and *on* the tip it names the column only by today's
  coincidence — `prod` pointing where `main` does printed `main  prod (tag)` over the column in
  the first render, a second name for a line that has one. Positions arrive through a `positionOf`
  lambda rather than being read from `layoutPositions`, the same rule as `model.stepFrom`: a
  reader who has dragged a snapshot labels the drawing they made. One column returns nothing, the
  same standing-down as `spreadSnapshotBranches`. The chip is drawn inside `GraphCanvas`'
  transformed `Box` so it pans and zooms with what it labels, and **its colours come from the
  theme, not from `RefBranchChip`** — those are fixed light-mode values chosen against a card, and
  this chip sits on `colors.surfaceVariant`, the canvas field itself, where a 20%-black pill under
  dark-grey text is a smudge on a dark canvas
- **Arrow-key navigation is defined against where the nodes are drawn**, not against a
  comparator. `model/GraphNavigation.kt` takes a `positionOf` lambda rather than reading
  `layoutPositions`, so the canvas passes its own `NodePositions` and a reader who has dragged a
  node navigates the drawing they made. Left and right follow the edges to the parent or child
  whose vertical centre is nearest; up and down move to the nearest node whose horizontal span
  **overlaps** yours, which is the column as the eye reads it and is what keeps a walk down the
  main line out of a branch column drawn at a similar height. Only structural edges are followed
  — an `isSibling` edge joins two nodes at one depth, and an `affectsLayout = false` edge is an
  annotation, so neither answers "what contains this"
- **Search is a second vocabulary per node kind, not the label the tree prints.** `GraphSearch` in
  `model/GraphSearch.kt` defines `searchableText` — every field a reader might plausibly have in
  hand for each kind: a path, a format, a content word (`data` / `position deletes`), a partition
  tuple, a commit `operation`, a branch name, an error message. The tree's `getNodeLabel` is one
  line chosen to fit a row, so a manifest reads `Manifest (12 adds)` and cannot be found by its
  path at all — right for a tree, where the label is what the reader is looking at; wrong for a
  search, where they are looking for something they cannot see. It is core because it is knowledge
  about the artifacts, not about a screen. **A `GroupNode` contributes nothing**, asserted as the
  property rather than by searching for the words it prints: those words match nothing in any
  fixture, so the obvious test passes before the rule exists. Matches come back **in drawn order**
  — column, then down the column, through a `positionOf` lambda so a reader who dragged a node
  steps through the drawing they made. **`GraphSearchResult.notDrawn` is why it is a type and not a
  `List<String>`**: aggregation folded those nodes out of the graph, so "no matches" is a claim
  about the whole table that is only true of the part drawn, and the bar says so on a second line
- **Four export formats, because they answer four questions.** SVG is the picture at any size and
  stays editable, PNG is the picture where only a raster will do, JSON is the graph as structure,
  and CSV is **the file inventory** — one row per data or delete file, which is the row-shaped thing
  in this domain and the one that goes into a spreadsheet. A CSV of every node would be a table
  whose columns are empty for most rows. Three of the four are `export/GraphExport.kt` in core,
  pure text and no toolkit; **PNG needs a renderer and so is the shell's**, and it renders through
  `GraphCanvas` rather than laying the cards out again, because a second drawing of the same graph
  drifts the first time a card changes. Two consequences of going through the canvas: `chromeVisible
  = false` drops the mini-map, which means nothing in a picture that has no viewport, and the scene
  must be sized from **where the cards are** plus `CANVAS_INITIAL_OFFSET` — `GraphModel.width` is
  neither the rightmost card's right edge nor where the canvas starts drawing, and sizing to it lost
  the whole file column off the first export taken, in a perfectly valid PNG. `MAX_PNG_SIDE` caps a
  side at 8,000px and scales down to fit, because a scene is one bitmap and a few thousand nodes at
  density 2 asks for tens of gigabytes. Colours come through a `colorOf` lambda from
  `getGraphNodeColor` — core has no palette — and the SVG always uses the **light** one, since an
  exported picture is read on a white page where the dark cards were never going to work
- **The find bar is drawn on the canvas, and stepping is just selecting.** `GraphSearchBar` is a
  `searchOverlay` slot on `GraphCanvas`, top-centre, for the same reason `GraphStatusBadge` sits
  bottom-left: a question about what this drawing contains belongs on the drawing. It is *not* in
  the toolbar, which is a fixed-height `Row` of icon groups — a 260dp field there would push the
  rightmost group past the edge at a narrow window, unreachable, with nothing looking wrong.
  `Ctrl/Cmd+F` opens it and a magnifier in the toolbar is its visible reveal, because a bar that
  exists only once you know the chord is a feature only its author has. **Stepping sets the
  selection and stops there**: the canvas already scrolls a single selected node into view, and on
  this surface the selection is the cursor, so a match reached by Enter lands in the inspector
  exactly as one reached by clicking would. The halo is **amber, and a sibling box drawn outside
  the card** — the accent already means selection here and the two are shown at once, and at the
  card's exact size the selection border paints over the halo, so the node the reader steps to is
  precisely the one that would lose it
- **`navKey` decides which keystrokes count; each surface decides what they mean.** `ui/KeyNav.kt`
  holds the one parser — bare arrows plus Enter and Space, modifiers deliberately left alone so
  Cmd+Left still means "back" and Alt+Arrow still moves by word in a field. The canvas maps the
  result to a `GraphDirection`; the tree and the workspace each have their own keymap over their
  own rows. Three copies of the modifier test is how they drift. The workspace has a second parser
  for *editing* the list, `workspaceEditKey`: Delete / Backspace bare asks to remove the root under
  the cursor (through the same dialog as the `×`), and `Alt + Up / Down` moves it — a chord,
  because the bare arrows are the cursor, and Alt is the one modifier a list may take since there
  is no text field inside it. A nested table row answers nothing to either, and a move under a
  search answers nothing, because the neighbour the reader sees is not the neighbour the list has
- **The dock is a state class and a composable, and `App()` holds neither's rules.** `DockState`
  in `ui/DockState.kt` owns where each tool window sits, which are hidden, the pane widths and
  splits, and a drag in flight — the anchors and sizes persist as they change, the hidden set and
  the drag do not — and every rule is a function on it: `visibleAt`, `buttonsAt`, `toggleAll`,
  `resizeLeftPane` (the centre keeps 260dp; the right pane's width is reserved only while it
  shows), `dropAnchorAt` (sides before bottom, so a corner is a side). `DockLayout` draws it:
  bars, the stacked side panes, the bottom pane or — when a bottom window is hidden — a 32dp
  strip, since that bar is the only way back to it. It measures its own `bounds`, so what a drop
  is judged against and where the drop targets are drawn are one rectangle. `App()` is never
  rendered in a test (it owns the preferences node and the coroutines), so `DockLayoutTest` is
  where the layout is seen at all, and its assertion is the row's arithmetic: the centre gets the
  width minus bars, panes and dividers, which a `Row` that neither wraps nor clips would get
  wrong silently. `Ctrl/Cmd + 1..9` toggles the tool window in that position of the bars
  (`DockState.windowAt`, the configured order — Workspace, Structure, Inspector), and a number
  past the last window falls through; the chord is in `App.kt`'s key handler beside the zoom
  chords, not in `navKey`, which deliberately leaves modifiers alone
- **Tab-reachability of the chrome is asserted, not assumed.** `KeyboardReachTest` drives
  `ImageComposeScene.sendKeyEvent` — the skiko `KeyEvent(key, type)` constructor, not the AWT
  wrapper, which the scene casts and throws on — through the tool-window bar and a pane's close
  button and reads the Tab order off the order the callbacks fire in. The inspector's copy buttons
  are the same `IconButton`, inferred rather than driven because their action is the system
  clipboard — what is asserted about them instead is that the ring they draw is *on screen*
- **Focus is drawn by `Modifier.focusRing`, one dp of `primary`, on every control in the window.**
  Material does draw a focus indication of its own, but it is a state layer in the *content*
  colour: on a `TextButton` that is the accent and reads well, and on an icon button tinted with a
  muted label colour it is a grey disc no different from hover. One vocabulary per window is worth
  more than either, so the ring goes on the icon-only controls — the tool-window bar, a pane's
  close, the inspector's copy buttons — and the Material text buttons keep their own. The workspace
  list keeps a private copy of the ring because its focus state also decides whether the row cursor
  is drawn, so it has to be hoisted there anyway. The **told-focus** form of `focusRing` exists for
  `IconButton`, which expands to the 48dp minimum interaction size *after* the modifier it was
  handed: a ring in that chain is measured at 48dp and paints outside the 28dp header or across the
  rows above and below, so the button keeps its click target and the ring is drawn on a box inside
  it from the button's own `interactionSource`.
- **`ImageComposeScene.render()` draws every animation at time zero, so a capture of anything
  animated has to pass a clock.** Its `nanoTime` parameter *defaults to the constant `0`* — a
  hundred no-argument renders are a hundred copies of the first instant, and nothing about the
  result looks wrong: the frame is valid, the layout is settled, and only the animated part is
  missing. What it cost here was a wrong conclusion recorded as a convention. `focus-bar-1.png` and
  `focus-pane-close-1.png` came back **byte-identical** and were read as proof that Material's
  default indication is for press and not for focus; what they actually showed was a state-layer
  fade that had not been given one millisecond to run. `FrameClock` in `InspectorRenderTest` is the
  fix — `frame()` advances 16ms and `settle()` runs the sixty frames a fade or a bring-into-view
  scroll needs — and `renderFocused` uses it. The scene also holds **several** focusables on
  purpose: an earlier version tabbed past the last one and wrapped to the first, producing two
  identical captures that read exactly like "focus draws nothing" a second time.
- **A ring below the fold is a ring nobody sees, and that is a third claim.** Tab arriving
  (`KeyboardReachTest`) and a ring being drawn (the chrome capture) leave open whether a panel
  several screens tall keeps the focused control in the viewport. It does — `Modifier.focusable`
  asks its scroll parent to bring it into view and `verticalScroll` honours it — and
  `a copy button draws focus, and the panel scrolls to keep it in view` says so by counting the
  ring's own ink at three tab depths, the last one well past what the viewport holds. It measures a
  column of the panel's own `DetailRow`s rather than the assembled panel, because the measure is a
  colour and `primary` is also the colour of the panel's header actions and links, whose count
  moves with the scroll being measured. The count is by **distance** from `primary`, not equality:
  a one-dp stroke is blended along both its edges, and an exact match came to zero on a capture
  that plainly showed the ring
- **The workspace poll reads the filesystem off the main thread, and folds the result in on it.**
  `scanWorkspace(items)` in `ui/WorkspaceUtils.kt` is a pure directory walk returning a
  `WorkspaceScan` keyed by path; `AppState.applyWorkspaceScan` writes the state. The split is not
  tidiness — the walk costs **90ms at a thousand tables and 226ms at the 10,000-directory cap**
  `scanForTables` stops at (warm cache, local disk), and `App.kt` runs it every
  `FILESYSTEM_POLL_INTERVAL_MS` (3s), so on the main thread that is several dropped frames every
  three seconds for as long as the window is open. Two rules make the asynchrony safe, each with a
  test: the roots are read on the main thread and **passed in** rather than read from the
  dispatcher, and the result is **folded over the list as it is when it lands**, not over the one
  the sweep started from — otherwise a root removed mid-sweep comes back. A path *missing* from the
  scan is a root the sweep never saw, which is not the same as a warehouse with no tables, so it is
  left untouched rather than emptied. `refreshWarehouseTables()` is the two composed, kept for
  callers where a frame is not at stake. **The two one-off scans are off the main thread too, and
  the state that took is `unsweptRoots`.** `addWorkspaceRoot` is `suspend` and walks the root on
  `Dispatchers.IO` before the item is appended; `loadPersistedState` walks nothing — a restored
  warehouse comes back with the empty table list it was saved with and its path in
  `AppState.unsweptRoots`, the panel draws `scanning…` under it (an empty list under a root would
  otherwise read as a warehouse with no tables), and the first poll's sweep fills it in. That
  first sweep is the **baseline**, not a wave of new tables: `applyWorkspaceScan` seeds every
  table it found as `EXISTING` for a root in `unsweptRoots` and only then takes the root out of
  the set, which is what the startup walk used to do synchronously. A sweep that did not cover
  the root — a remote one on the slow cadence — leaves it unswept, so `scanning…` stays until a
  sweep that did
- **Moving a cursor must cost what the reader expects it to cost.** The canvas and the structure
  tree make the *selection* the cursor, because selecting is free there. The workspace does not:
  opening a table reads its whole metadata tree, so `workspaceKeyAction` moves a separate
  `focusedPath` and only `Enter` produces `Open`. Holding Down through a forty-table warehouse
  must not load forty tables
- **The tree's arrow keys are a different keymap from the canvas's, deliberately.** A canvas is a
  picture and its rules are geometric; a tree is a list, and up on a list means the line above
  whatever its depth. `treeKeyAction` in `ui/NavigationTree.kt` states the file-browser keymap
  against the **flattened** rows, which is what keeps it short and what stops the keyboard
  disagreeing with the drawing: the first child of an open line is the next line, and the parent
  is the nearest line above with a smaller depth. The list is one focus target rather than one per
  row, because the selection is already the cursor
- **`GraphEdge.affectsLayout = false` records a relationship without letting it shape the
  graph**, and it is also what the canvas draws dashed. Snapshot lineage runs between nodes in
  the same layer; feeding it to ELK stretches the graph by the length of the commit history
  (measured: 2.10x width on six commits). Such edges are withheld from ELK and from layout
  post-processing, and still drawn, because the canvas routes from node positions rather than
  ELK sections. They are the one kind whose two ends can sit side by side, so drawn solid they
  are indistinguishable from the parent-child edges crossing the same gap — which is why a
  deletion vector's edge and a fork's only read as annotations once they are dashed
- **A published write-audit-publish commit is drawn with two dashed edges, because it has two
  origins.** A snapshot written under `spark.wap.id` is *staged*: in `snapshots` with `wap.id` in
  its summary, parent main's tip at the time, no ref — so it draws in a column of its own with no
  name over it, and its `Refs` row says why. `publish_changes` then writes a *new* snapshot on
  main whose parent is main's current tip and whose summary carries `source-snapshot-id` and
  `published-wap-id`; its files are the staged snapshot's, under a manifest of its own. The
  parent edge says where the commit sits on main and `e_source_*` says where its files came
  from — the relationship a reader of a WAP table came to see, and the one the lineage alone
  cannot say. `Snapshot.wapId` / `.publishedWapId` / `.sourceSnapshotId` read the summary keys
  (`IcebergSchema.kt`), the audit id is searchable from both ends, and `wap` is the fixture.
  `lineRanks` is what keeps the staged commit out of `main`'s column: it and main's next
  commit are both children of one snapshot, and the staged one was written first
- **What `cherrypick_snapshot` does with a snapshot is decided the way `CherryPickOperation`
  decides it, and a fast-forward is the parent alone.** `model/CherryPickPlan.kt`, at 1.8.1: an
  unknown id is refused; an `append` whose staged `wap.id` a current ancestor already staged or
  published is a duplicate (`WapUtil.validateWapPublish`); a snapshot whose parent **is** the
  current snapshot is **fast-forwarded** — main is pointed at it and no snapshot is written,
  whatever its operation; otherwise an `append` is **published** as a new commit on main carrying
  its added data files by reference, `source-snapshot-id` naming it and `published-wap-id` its
  wap id, refused when it is already an ancestor or some ancestor's `source-snapshot-id` already
  names it (`CherrypickAncestorCommitException`); an overwrite written by `replace-partitions`
  is published with its deletes provided its parent is a current ancestor; a delete, a plain
  overwrite or a replace is refused unless it fast-forwards. `docs/fixtures/cherrypick.sql`
  records the runs: `wap`'s staged snapshot a duplicate of the wap id its publish carried,
  `rolled`'s abandoned commit published as `8545125033544548937` and refused as already picked
  the second time, `branched`'s `v1` snapshot already an ancestor — and after
  `set_current_snapshot` to it both children fast-forward, the first pick moving main (five
  snapshots still) and turning the second into a publish — `mor`'s delete not pickable.
  `CherryPickFixtureTest` holds the plan to those runs, the already-picked case on a synthetic
  published snapshot, and every current ancestor across the corpus to a refusal; the snapshot
  panel's `Cherry-Pick` section draws the verdict under `Rollback`
- **What `rewrite_table_path` does with a copied table is planned from every version, and the
  list it writes carries what every retained snapshot reads.** `model/RewriteTablePathPlan.kt`
  reads `RewriteTablePathSparkAction` and `RewriteTablePathUtil` at 1.8.1: the procedure copies
  nothing into place — it rewrites the metadata into a staging directory with every path under
  `source_prefix` moved under `target_prefix` (the end version and its `metadata-log` back to the
  start version, exclusive, each of which must exist; the manifest list of every snapshot the end
  holds and the start does not; every manifest the end version's snapshots list, `all_manifests`,
  or with a start only those a delta snapshot added; a positional delete's `file_path` column)
  and writes a `file-list` CSV of `(from, to)`: the staged files from staging, and for the
  **live** entries of the rewritten manifests a data file and an equality delete as they are — a
  `DELETED` entry keeps its rewritten path and is not listed, so the list holds `mor`'s six data
  files where the current snapshot reads two. Refused in the action's order: equal prefixes, a
  version not in the log, partition statistics (`Partition statistics files are not supported
  yet.`), any path a rewritten file carries not under the source (`Path %s does not start with
  %s/` — `extdata`'s `write.data.path` under the table prefix, moved under the warehouse prefix
  instead), and a deletion vector (`Content offset is required for DV`), so a v3 table with a
  vector cannot be moved by it. Two things the runs settled: **a statistics file is listed from
  staging and never written there**, so a copy fails on that line, and every retained version is
  rewritten, an older one naming an expired snapshot's list included, while that list is not
  staged. `docs/fixtures/rewrite-table-path.sql` records twelve runs on copies of `mor`
  (whole, from `v4`, to `v3`), `eqdel`, `stats`, `pstats`, `extdata`, `v3` and `expired`; the
  file lists and staging listings of the seven that ran are under
  `core/src/test/resources/rewrite-table-path/`, and `RewriteTablePathFixtureTest` holds the
  plan to each pair for pair and to every refusal. `TableNode.rewriteTablePath` carries the
  versions with their lists and entries as a `DeferredRead`; the table panel's `Rewrite Table
  Path` is a form seeded with the recorded location and the directory the table was opened
  from — the two prefixes a reader of a copied table has in hand — and `Maintenance` carries a
  `rewrite_table_path` row under the same defaults where they differ
- **Four layouts, and only one of them gets the refinements.** `GraphLayoutAlgorithm` offers
  layered left-to-right (the default, and the right shape for a containment hierarchy drawn as
  depth), layered top-to-bottom for a tall window, `mrtree` for following one branch down to its
  files, and `force` for "what is clustered with what". **`refinesLayers` is true for exactly one
  entry**, and that is the load-bearing part: every post-processing pass is defined against the
  left-to-right shape — ordering runs *down a column*, alignment centres a parent *vertically*,
  `spreadSnapshotBranches` claims a *column*. Under a downward layout each is about the wrong axis;
  under a tree or a force layout there are no layers for them to be about. The other three are
  ELK's own output, which is an honest drawing where half-transposed passes would be a worse one.
  Transposing them properly is a later change and the flag is where it attaches. Each algorithm is
  **a separate ELK artifact registered through a metadata service and resolved by id at layout
  time**, so a missing provider compiles cleanly and fails in front of the reader —
  `GraphLayoutAlgorithmTest` lays a real table out under every entry for exactly that reason, and
  checks the direction took by asserting which axis a *layer* collapses onto
- **Overlap prevention runs per column, and a column is not always one kind.** A Paimon schema is
  a sibling of its snapshots, so ELK lays it out in the manifest lists' column; `preventOverlaps`
  takes the two kinds as one layer, or a schema card sits under a list's (`dv`, `ao`).
  `LayoutOverlapTest` checks both readings — per kind, which is where a group node goes wrong,
  and per drawn column across kinds on every checked-in table, which is what a reader sees
- **Layout post-processing runs ordering, then alignment, then ordering again.** Alignment moves
  a parent to its children's centre, which overrides the order the first pass set — so the
  vertical order of snapshots was decided by ELK's manifest placement until the second pass
  existed. Ordering is a constraint and alignment a preference; the constraint goes last. Any new
  post-processing step needs placing against that rule
- **`manifest_file.partitions` pairs with the partition spec positionally** — the summaries
  carry no field ids. A spec of a different length decodes to nothing rather than mislabelling
  fields, because a bound attributed to the wrong partition field reads as an answer
- **A count belongs to the section it counts, and an empty section is still drawn.**
  `CountedSection` in `ui/NodeDetails.kt` puts the size in the title — `Refs (5)`, `Statistics (0)`
  — which is what let the metadata panel's identity table lose nine rows that each restated a size
  the section right below them never printed. `sectionKey` already strips a ` (count)` suffix, so
  fold state survives the number moving. The empty case is drawn rather than skipped for the same
  reason the group cards state what is not drawn: a metadata file's panel is a list of what the
  format defines, "no statistics files" is an answer a reader comes for, and a section that is
  simply absent cannot be told from one this panel does not know how to render
- **A titled inspector section is a `Section`, and it owns the gap above itself.** `Section` in
  `ui/CommonComponents.kt` draws the caret, folds the body, and emits `content()` straight into
  the caller's layout rather than into a `Column` of its own — a wrapper would change what
  `fillMaxWidth` and `weight` inside a section resolve against, and a lambda written at the call
  site keeps the enclosing `ColumnScope` as its implicit receiver anyway. Its header sits in
  `DisableSelection` because the panel is a `SelectionContainer` and a drag across a title would
  otherwise start a text selection instead of reaching the toggle. **Do not write a `Spacer`
  before a `Section`**: separation is decided inside it, 16dp expanded and 8dp folded, because a
  folded panel that keeps an expanded panel's rhythm reads as headings floating a screen apart
  rather than as a list of what the node holds. Fold state is keyed on `sectionKey(title)` — the
  title minus its ` (count)` and ` — verdict` suffixes — so a section does not re-open when its
  count moves, and it is held by `NodeDetailsContent` for the panel rather than per node
- **An uncaught exception leaves a report, and the report is the whole artifact.** After a crash
  the window is gone or frozen, so what the reader pastes into an issue is all anyone will ever
  have — which is why `crashReport` in `ui/CrashReport.kt` is asserted rather than eyeballed. It
  leads with the **deepest** cause, because an exception that crosses a layer arrives wrapped and
  the wrapper's message says least; the stack comes from `printStackTrace` rather than a hand-rolled
  walk of `cause`, since that is what emits `Caused by:` and `Suppressed:` in the form every JVM
  reader knows. It is capped at `CRASH_REPORT_STACK_LINES` and says where it cut, because a
  `StackOverflowError` is both the likeliest source of a huge stack and the crash whose report most
  needs to survive a clipboard. The handler **does not exit** — a frozen window with a dialog on it
  can be copied from and a quit one cannot — and shows **one** dialog ever, because a failing
  composition re-throws every frame. The dialog is Swing: asking a broken Compose runtime to draw
  the report about its own failure is asking the wrong runtime. That the AWT event thread reaches
  the default handler at all is asserted in `CrashReportTest`, not assumed, since the JDK has not
  always routed it there
- **`WideTable` column order is load-bearing, and so are its widths.** The inspector panel is
  far narrower than the table, and the reader sees the leftmost columns and nothing else until
  they scroll — so the answer goes first and identifiers follow it. Pass `columnWidths`: one
  width for every column spends the panel on the narrow ones and truncates the wide ones. The
  scrollbar appears only when the content overflows, and it is the only signal that more columns
  exist — do not remove it. **The leading column is asserted to fit**: `LocalWideTableProbe`
  reports what each table laid out, and the narrow sweep requires every first column to fit the
  panel it was given, across the 28 tables the six panels draw. The panel's width is *measured*
  rather than budgeted, because the inspector's padding is decided in several places and a
  hard-coded allowance asserts against the test's own arithmetic. The scrollbar's own invariant is
  deliberately not asserted — `WideTable` shows it on `horizontalState.maxValue > 0`, which is
  Compose's `horizontalScroll` contract rather than anything this repository decides

## Known quirks

- Shared UI utilities (dark surface detection, selection highlight color) live in `ui/Theme.kt`
- Shared path utilities (`normalizeFilePath`, `metadataVersionFromFileName`) live in `model/IcebergPaths.kt`
- Node card text colors (`NodeCardTextPrimary`, `NodeCardTextSecondary`) are hardcoded light-mode colors, not theme-aware
- `GraphNode.x`/`y` are plain `var Double` used during layout only; UI reads from `GraphModel.positions` (Compose-observable `mutableStateMapOf`)
- `GraphModel.initialPositions` (immutable Map) is thread-safe for background layout; `positions` must only be written on the main thread
- `SampleRowReader` uses a `synchronized` lock for DuckDB connection safety across threads
- `sessionCache` is a 5-entry LRU (`Collections.synchronizedMap` over a `LinkedHashMap`
  with `removeEldestEntry`) — bounds memory across many table switches
- Dependencies are managed via Gradle version catalog (`gradle/libs.versions.toml`), and **every
  transitive version is locked** — `gradle.lockfile` per project, committed. The catalog pins what
  the build *asks* for; the lock pins what those asks drag in, which is most of the classpath:
  **272 modules on desktop and 78 on core**, versions decided by conflict resolution rather than by
  anything written down. Change a dependency and the build fails until the lock is regenerated with
  `./gradlew resolveAndLockAll --write-locks`; that task exists because Gradle only records a lock
  for a configuration it actually resolves, so locking from `build` writes a partial file and the
  next build fails on the first configuration it missed. Both halves of the enforcement were
  exercised rather than assumed: a *changed* version is pulled back by the `{strictly}` constraint
  the lock injects, and a *new* module fails with `Resolved '<module>' which is not part of the
  dependency lock state`. **Two families are left out of the lock** (`ignoredDependencies` in the
  root build): `desktop-jvm-<os>-<arch>` and `skiko-awt-runtime-<os>-<arch>`, which
  `compose.desktop.currentOs` resolves per machine — a lock written on a Mac listed the macOS pair,
  and CI on Linux and Windows failed on it from the day the lock went in. Their versions are their
  siblings' (`desktop-jvm`, `skiko-awt`), which stay locked. CI hands Gradle a JDK 21 for
  `:intellij` through `org.gradle.java.installations.fromEnv`; the Windows runner found none alone
- ProGuard is enabled for release builds with keep rules in `proguard-rules.pro`, and the
  rules turn shrinking, optimisation and obfuscation all off — so the pass rewrites every class
  and changes nothing else. Two things that rewrite broke, found the first time an installer
  was run rather than built: **ELK's jars are signed by Eclipse**, and a rewritten class no
  longer matches `META-INF/ECLIPSE_.SF`, so the JVM refused the first one loaded
  (`SecurityException: SHA-256 digest error for org/eclipse/elk/core/…`) — on the release
  app's first frame and on every command of the release `icelens`; `desktop/build.gradle.kts`
  drops the signature entries from what ProGuard wrote. And logback's SMTP, servlet and janino
  references are 148 warnings ProGuard stops on, `-dontwarn ch.qos.logback.**` now
- **The jlinked runtime holds the modules `nativeDistributions.modules(...)` lists and nothing
  else**, and a module it lacks is a `NoClassDefFoundError` on first use — inside the installed
  app, never in the suite, which runs on a full JDK. `./gradlew :desktop:suggestRuntimeModules`
  is jdeps over the jars and is where the list comes from; `java.naming` is what jdeps misses,
  logback's JNDI handler being reached by reflection, and without it every installer built
  since logging arrived failed on the first logger with `javax/naming/NamingException`. Any
  dependency change is a reason to run the task again, and to run the built `.app` once — and so
  is a new JDK module in the code: WebHdfs's `java.net.http` went in with no dependency change,
  and every command of the release `icelens` failed with `java/net/http/HttpClient` until the
  release image was run
- `version.properties` is generated into `build/generated/version/` and registered as a
  resource root (`writeVersion`, in `:cli` and `:desktop`), not written into
  `processResources`' output: Gradle treats a file there that no task declares as stale and
  removes it the next time the resources change, which a renamed `logback.xml` did
- **The Kotlin compile daemon gets 2 GB** (`kotlin.daemon.jvmargs` in `gradle.properties`). It
  otherwise inherits Gradle's 512 MB default, and a build recompiling `:core`'s tests and
  `:desktop` together died of `GC overhead limit exceeded` in the compiler
- Tests use JUnit 5 via `kotlin-test-junit5`; run with `./gradlew test`. **A `@Tag("bench")` class
  is excluded from `test` and run by `./gradlew :core:bench`** on its own JVM with a 4 GB heap.
  `ElkScalingBench` prints timings for up to 64k ELK nodes and catches `Throwable` per
  configuration, which on the worker's default 512 MB heap meant provoking `OutOfMemoryError` inside
  a JVM shared with every other class — an OOM lands on whichever thread allocates next, and when
  that was Gradle's the worker died with 21 classes never run. It did so twice in a row on code
  that had just passed, with one, three and eight configurations reporting OOM across three runs
  of the same bytes; on 4 GB it reports none, so the "which placement strategy overflows" figures
  it had been printing were figures about the heap it ran in

## Node ID conventions

### Iceberg (`IcebergGraphBuilder`)

- `table_root` — the single table root node
- `meta_<filename>` — metadata nodes (e.g., `meta_v1.metadata.json`)
- `snap_<snapshotId>` — snapshot nodes
- `man_<n>` — manifest nodes (incrementing counter, stable per manifest path)
- `file_<manId>_<simpleId>_<index>` — file nodes
- `row_<fId>_<index>` — row nodes
- `err_<seq>_<hash>_<hash>` — error nodes

Edge IDs: `e_table_*`, `e_snap_*`, `e_man_*`, `e_file_*`, `e_row_*`, `e_err_*`, plus three that
record a relationship without shaping the layout (`affectsLayout = false`): `e_lineage_*` between
snapshots, `e_source_*` from a staged write-audit-publish snapshot to the commit that published
it, and `e_dv_*` from a v3 deletion vector to the data file its `referenced_data_file` names. All
run between nodes of one layer, which is exactly why ELK must not see them.

### Paimon (`PaimonGraphBuilder`)

- `table_root` — the single table root node (shared with Iceberg)
- `pschema_<id>` — Paimon schema nodes
- `psnap_<id>` — Paimon snapshot nodes on main; `psnap_<branch>_<id>` on a branch, because ids are per branch
- `pml_<snapshotId>_<kind>` — manifest list nodes (kind = base/delta/changelog); `pml_<branch>_<snapshotId>_<kind>` on a branch
- `pman_<n>` — manifest nodes (incrementing counter)
- `pdf_<manId>_<simpleId>_<index>` — data file nodes
- `row_<fId>_<index>` — reuses existing RowNode

Edge IDs: `e_table_*`, `e_schema_*` (sibling), `e_ml_*`, `e_man_*`, `e_file_*`, `e_row_*`, `e_err_*`.

### Delta (`DeltaGraphBuilder`)

- `table_root` — the single table root node (shared)
- `dver_<version>` — a version: its commit file, or a checkpoint where the commit is gone
- `dfile_<version>_<n>` — a file action the commit wrote (add, remove or cdc); `n` counts across the table
- `dcp_<version>_<n>` — a checkpoint of that version
- `row_<fileId>_<index>` — reuses RowNode, under an add or a cdc file

Edge IDs: `e_table_*`, `e_file_*`, `e_cp_*`, `e_row_*`, `e_err_*`, and `e_lineage_*` between
consecutive versions (`affectsLayout = false`).

## Known issues and tech debt

1. **`App.kt` is ~600 lines** — business logic lives in `AppState.kt`, the toolbar in
   `Toolbar.kt` and the tool-window layout in `DockState.kt` / `DockLayout.kt`; what is left is
   the window, its key handling, the canvas block, the dialogs and the `LaunchedEffect`s.
2. **`@Suppress("DEPRECATION")` on avro4k** — `decodeFromGenericData` API may change

## Testing

```bash
./gradlew test                                # All tests
./gradlew :core:test --tests "*.PerformanceTest"   # Specific test class
./gradlew :core:test --tests "*.IcebergPathsTest"  # Specific test class
```

~1,580 tests across 221 files (1,277 in :core, 293 in :desktop, 1 in :intellij, 15 in :cli) covering full pipelines for the three formats (Avro fixtures
written at runtime via `avro4k`), error recovery, layout post-processing, AppState
lifecycle, snapshot filter behaviour for both formats, and `SampleRowReader` with real
Parquet files. Paimon end-to-end fixtures live in `core/src/test/resources/paimon-fixtures/`.

**The UI is verified by rendering it, not by screenshotting a window.** `InspectorRenderTest`
draws `NodeDetailsContent` and every graph card into an off-screen Compose scene and writes PNGs
to `desktop/build/reports/inspector/` — no window, no Screen Recording permission, which matters
because screen capture on this machine returns bare wallpaper for every application. Open those
files after any inspector *or card* change. A card losing a line to its declared height is
covered by `CardHeightTest` rather than by looking at `graph-cards-1.png` — the composition
succeeds and the PNG is valid either way, and a pixel probe looking for ink *below* the card
cannot see it, since the `Column` is measured against the fixed height and each `Text` clips
itself to what it was measured at. That probe was written and run against a deliberately reverted
fix; it reported nothing. What the PNGs are still the only check for is everything a number
cannot state: whether the lines that fit are the right lines, in the right order, at weights a
reader can rank. The scene is rendered twice before encoding: a control whose
visibility depends on state that layout writes (the `WideTable` scrollbar) is absent from the
first frame, so a single-frame capture shows a panel the running app never draws.

**A state a click produces is a state a render never reaches unless it is passed in.**
`NodeDetailsContent` takes `sectionCollapse` as a defaulted parameter so `table-node-folded-*.png`
can capture the panel with every section folded. That capture is what the folding is judged by —
whether the carets line up, whether the titles read as a list of what the node holds, and whether
the whole thing fits in a screen. It is also what showed that the identity table at the top of
every panel is not inside a `Section` and so does not fold, which no assertion was going to say —
and then what settled that the fix was not to fold it. The identity is what the reader selected
the node to see; what was wrong was that three of the table's eleven identity rows were
timestamps rendering local, UTC and epoch, nine lines and about 600dp of the ~1,300dp above the
section list, and none of them identity. They are a folded `Table Times` section now. **A
timestamp is not automatically a candidate**: a snapshot's `Timestamp` and a Paimon data file's
`Creation Time` are recorded, singular, and part of what identifies the artifact.

**A capture where every row says the same thing checks nothing.** `scan-pruning-table-*.png`
renders the filter over `parted` with a literal one day past the narrow manifest's range, so one
manifest is skipped and one is read — a verdict column can only be judged scannable against
another verdict. The same rule put the pruned manifest card next to the ordinary one in
`graph-cards-1.png`. And placement is checked by rendering the whole panel, not the section: the
scan-pruning form was first written after the history figures, which reads well as a list of
section names and put the panel's only control 6,000dp down the render.

`graph-canvas-partial-1.png`, `graph-canvas-whole-1.png` and `graph-canvas-branched-1.png` render
`GraphCanvas` itself, which is
where a control's *placement* on the surface can be checked rather than the control alone — and
where the `e_dv_*` edges are visible, which needs both of their ends drawn. They are rendered at
`Density(1f)` for framing: a scene is a fixed number of device pixels, so a higher density fits
less of the graph into the same file. Whether the drawing survives a scaled display is asserted
instead — `the canvas draws the same graph at every display scale` renders the same graph into a
scene of twice the pixels at twice the density and requires the ink to land at exactly twice the
coordinate, which is the check that would have caught the px/dp mismatch.
`LayoutOverlapTest` covers the half of that which is the layout's own: no two nodes of one layer
occupy the same rectangle, at five page sizes across five fixtures.

**Drawing the canvas is linear in the node count, and that is what is asserted.**
`CanvasRenderPerformanceTest` puts N file-node cards in the viewport — verified in the viewport,
since `GraphCanvas` culls and a benchmark whose nodes are off-screen measures drawing nothing — and
reports the first frame separately from the steady one, because the first pays composition and
layout for every node and later ones pay draw alone. Measured on this machine: about **6µs a node**
in steady state above 500 nodes, so roughly **2,600 nodes inside a 16ms frame**, while the first
frame costs about **0.23ms a node** (4,000 nodes ≈ 1s, the same order as ELK's layout at that size).
The assertion is the **ratio** — cost per node at 4,000 against 1,000 — not a duration: a wall-clock
bound says as much about how busy the machine is as about the code, and has to be set so loose it
catches nothing, while a superlinear ratio is exactly the regression that would matter. The clock is
the render thread's CPU time, because on a loaded machine wall time grows faster with frame length
than the work does. The 100-node
row costs 3x more per node than the 4,000-node row because the scene's fixed furniture (mini-map,
badge, background) is amortised across fewer cards; that is the confounder, and it is visible in the
table rather than hidden in the average.

**A sweep lists the fixtures from disk, never from a list it keeps.** `FixtureCatalog` (core's
tests) and `CardHeightTest`'s twin read `example/iceberg/default/*` and `example/paimon/db.db/*`,
because twenty tests carried their own copy of the fixture names and each had stopped at the
fixture that existed when it was written — the suite's strongest oracles were not running on the
six newest tables, and nothing failed. A test that means a *subset* keeps its own list and says
why (`PaimonCompactionFixtureTest` leaves `se` out, whose `COMPACT` is a `sys.compact` call;
`UnreferencedFilesTest` leaves `cl` and `tg` out, the two written with an orphan on purpose). The
sweeps decode every table, so `:core:test` runs on a 2 GB heap: the worker's 512 MB default died
the first time they did.

**The runtime-written Avro fixtures are not an oracle.** They are written with
`Avro.schema<T>()` — the schema derived from the very class under test — so writer and reader
schema are the same object, and a field typed against the wrong spec width passes all of them.
The checked-in `example/` tables are the only real oracles, and their expected values are taken
from Iceberg's own metadata tables (`.files`, `.manifests`, `.snapshots`), never from what this
code produces. Each has a regeneration script in `docs/fixtures/` whose header carries the
container invocation and the traps in it:

| Fixture | Test | Covers |
|---|---|---|
| `default/test` | `RealTableFixtureTest` | the minimal case, unpartitioned v2 |
| `default/parted` | `PartitionDecodingTest` | eight partition fields, all transform shapes |
| `default/mor` | `MergeOnReadFixtureTest` | positional deletes, a compaction, dangling deletes |
| `default/eqdel` | `EqualityDeleteFixtureTest` | both delete kinds in one table |
| `default/eqren` | `RowLookupFixtureTest`, `RowFateFixtureTest`, `IcebergScanPlanTest` | `eqdel` with the equality delete on `name`, then `RENAME COLUMN name TO label` and a row inserted after — the delete file holds `name`, the table calls it `label`, and Spark's read (`1 4 5 7 8`) is printed by the script |
| `default/v3` | `FormatV3FixtureTest` | format-version 3 with deletion vectors |
| `default/migrated` | `MigratedFixtureTest` | a plain-Spark Parquet file registered by `add_files` — no field ids, a `file:` URI outside the table, the name mapping the procedure set and a rename extended, and a `total-files-size` the procedure left short |
| `default/gzmeta` | `GzipMetadataFixtureTest` | `write.metadata.compression-codec = gzip` — every `metadata.json` gzip-compressed and named `v<N>.gz.metadata.json`, the codec read off the name |
| `default/migdeep` | `MigratedNestedFixtureTest` | `migrated` with a struct, a list of structs and a map — no field id at any level, the mapping's tree kept current by a rename and an add inside the struct and a rename inside the list's element; the plain files under `example/iceberg/deep-files/` |
| `default/defaults` | `ReadProjectionFixtureTest` | format-version 3 column defaults, written by Iceberg 1.10's `UpdateSchema` from spark-shell — `region` with `initial-default eu` and `write-default us` after an `updateColumnDefault`, `score` with `0`; a file written before both, and the writer's read of it printed in the script |
| `default/lineage` | `RowLineageFixtureTest` | format-version 3 row lineage, written by Iceberg 1.10 — `next-row-id`, a snapshot's and a manifest's `first-row-id`, files inheriting theirs in entry order, a rewritten file carrying `_row_id`, a deletion vector allocating nothing, and a compaction that keeps every id |
| `default/evolved` | `SchemaEvolutionFixtureTest` | three manifest schemas — `int`→`long`, `float`→`double`, a rename and a drop |
| `default/promoted` | `PromotedBoundsFixtureTest` | `evolved` then `rewrite_manifests` — one manifest under the current schema carrying four-byte bounds under `long`/`double` and a bound for a dropped field — then `rewrite_data_files`, which re-encodes |
| `default/respec` | `PartitionSpecEvolutionTest` | two partition specs — dropped, rebucketed, `days`→`months` |
| `default/branched` | `BranchedFixtureTest` | a fork, five refs, ten metadata versions |
| `default/stats` | `TableStatisticsTest` | a Puffin statistics file — four theta sketches, one per column |
| `default/metrics`, `metricsw` | `MetricsConfigTest` | `write.metadata.metrics.*` on every rule `MetricsConfig.from` applies — a `counts` default, `truncate(4)`, `full`, `none` per column, a dotted override inside a struct, a sort column promoted, a `none` changed to `counts` between two inserts; and `max-inferred-column-defaults = 3` on six columns, the first three recording bounds and the rest nothing |
| `default/rgs` | `FileLayoutCheckFixtureTest` | a 5,000-row file of thirteen Parquet row groups under `write.parquet.row-group-size-bytes = 8192`, each opening with a dictionary page, and a one-row file beside it — the one table whose `split_offsets` is more than `[4]`, checked against the footer's row-group starts |
| `default/ndv` | `ThetaSketchFixtureTest` | the four shapes a compact theta sketch is serialised in — 20,000 distinct ids past the 4,096 nominal entries (an estimate, `ndv 20158`), seven exact, a single value, an all-null column — each blob's `ndv` the oracle for the decoded estimate |
| `default/pstats` | `PartitionStatsFixtureTest` | a partition statistics file, written by Iceberg 1.10 — three partitions, one with a positional delete, checked against the writer's `.partitions` and this app's own live-file walk |
| `default/branched3` | `SnapshotTracksTest` | three branches forked at three points, plus a tag on the trunk's tip |
| `default/deep` | `DeepFixtureTest`, `IcebergScanPlanTest` | a struct, a list and a map, `addr.city` renamed to `addr.town` and `addr.country` added inside the struct after the first file — bounds and counts per leaf id, an empty list counted as one null element, and Iceberg's plan for filters on the leaves by path |
| `default/nested` | `SnapshotTracksTest` | a branch cut from another branch's first commit and committing before it does again, written by `docs/fixtures/nested.scala` — the id `AS OF VERSION` needs read back from `.refs`; the metadata log is what says `b1` is the older line |
| `default/wap` | `WapFixtureTest` | write-audit-publish — a staged snapshot on no ref, main moving past it, `publish_changes` cherry-picking it with `source-snapshot-id` and `published-wap-id` |
| `default/rolled` | `RolledBackFixtureTest` | main set back to an earlier snapshot by `set_current_snapshot` — a second `snapshot-log` entry for the target, the abandoned commit retained on no ref, the next commit forking from the target |
| `default/retained` | `RetainedFixtureTest` | refs with retention — a tag `RETAIN 90 DAYS`, a branch `RETAIN 30 DAYS WITH SNAPSHOT RETENTION 2 SNAPSHOTS` — and an `expire_snapshots` that kept what each ref's own settings say |
| `default/extdata` | `ExternalDataPathFixtureTest` | `write.data.path` outside the table — no `data/` under it, two files beside it under `example/iceberg/extdata-files/` |
| `default/hdfsw` | `HdfsWrittenFixtureTest`, `WebHdfsTableTest` | Spark writing straight into the HDFS lab — every recorded path `hdfs://icelens-hdfs:8020/…`, none opened as written, and a positional delete naming its data file by that path; Iceberg's own plan for it run where it was written (`hdfsw-scan-plans.scala`) |
| `default/variant` | `VariantFixtureTest` | a v3 `variant` column, written by Spark 4.0.2 with the 1.10.0 Spark 4.0 runtime — eighteen rows over every shape the encoding has, the column a Parquet group of `metadata` and `value` with the schema's id, counts and no bounds recorded for it, and DuckDB's JSON of every row held to the script's `to_json(v)` |
| `default/wmp` | `WriteMetadataPathFixtureTest` | `write.metadata.path` apart from the location, written by `JdbcCatalog` over SQLite — the metadata under `default/wmp/metadata/` named the metastore way from `00000-<uuid>`, no version hint, no `data/`; the two data files under `example/iceberg/wmp-data/data/`, the location |
| `default/sorted` | `SortedFixtureTest` | three sort orders, a commit under each, then a sort compaction — rows sorted inside every file, `sort_order_id 0` on every file |
| `default/expired` | `ExpiredSnapshotsFixtureTest` | snapshots dropped by `expire_snapshots` — the older metadata versions still list them, and they are drawn as expired, not as read errors |
| `default/maint` | `MaintenanceFixtureTest` | `rewrite_position_delete_files` dropping two dangling deletes, then `rewrite_manifests` — the commit whose summary counts manifests |
| `default/merged`, `mergedel`, `mergespec` | `ManifestMergeFixtureTest` | `commit.manifest.min-count-to-merge = 2` — every append merging the list into one manifest, a copy-on-write delete's filtered manifest alone in its bin, merging switched off; the delete side, where a second delete rewrote the first delete file; and a spec change merging the old spec's manifests under the default count |
| `default/fup` | `FlinkUpsertFixtureTest`, `IcebergDeletePairingPlanTest` | Flink 1.20's upsert sink on a v2 table — each commit's equality delete and data file at one sequence number, and a positional delete for a key upserted twice in one checkpoint; `(1, a2), (2, b2), (4, d)` read back |
| `default/fupp` | `FlinkUpsertPartitionedFixtureTest` | `fup` partitioned by `p`, with `p` in the key — commit 2's equality delete in `p=y` never weighed against the `p=x` files, and its delete in `p=x` for a new key dangling by its own bounds; `(1, x, a2), (2, y, b2), (4, x, d)` read back |
| `default/eqpart` | `EqualityPartitionFixtureTest` | two equality deletes on `id` alone written with `EqualityDeleteWriter` over three files that all hold ids 1..2 — one under the partitioned spec in `p=y`, keyed to that partition; one under the unpartitioned spec the table started with, global; `(1, x), (1, x)` read back |
| `default/sweep`, `swept`, `sweepb`, `sweptb` | `ExpiryFilePlanFixtureTest` | two tables copied on disk before `expire_snapshots` ran on the original — `swept` with one ref (incremental cleanup: a removed file and a rolled-back commit's file freed), `sweptb` with a branch (reachable: a manifest freed, no file) |
| `default/avrofmt` | `DataFileFormatFixtureTest` | `write.format.default = avro` — two Avro data files and an Avro positional delete, read through `read_avro` without positions; the writer records no column metrics, so the delete has no `file_path` bounds and Iceberg's plan attaches it to both files |
| `default/orcfmt` | `DataFileFormatFixtureTest` | the same table in ORC, which DuckDB cannot read — the fixture for what every reader says instead |
| `default/orph`, `orpha` | `OrphanRemovalPlanFixtureTest` | one table copied before `remove_orphan_files` ran on it — `previous-versions-max = 2`, an expiry with `cleanExpiredFiles(false)`, three strays; the ten files the procedure deleted from `orpha`, and the hidden `_stray` it kept |
| `paimon/db.db/test` | `RealTableFixtureTest`, `PaimonIndexManifestTest` | a real Flink/Paimon table, and its index manifest |
| `paimon/db.db/dv` | `PaimonIndexManifestTest` | a Spark-written primary-key table with a deletion vector, and the compaction trap that nearly produced none |
| `paimon/db.db/pt` | `PaimonPartitionFixtureTest`, `PaimonManifestTallyTest`, `PaimonFileBoundsFixtureTest`, `PaimonScanPruningTest`, `PaimonSplitPlanTest` | a partitioned table — `_PARTITION` decoded against the directory layout, both string encodings and a date, and one manifest whose recorded partition minimum is a partition none of its entries has |
| `paimon/db.db/ao` | `PaimonAppendOnlyFixtureTest` | an append-only table, no primary key, `bucket = -1` — no key range, everything in `bucket-0`, and a DELETE that rewrites a file as an `APPEND` with a negative delta |
| `paimon/db.db/br` | `PaimonBranchFixtureTest` | two branches — one created from a tag and committed to, one created empty; main and `dev` both hold a `snapshot-2`, and `bucket-0` holds a file only the branch names |
| `paimon/db.db/brf` | `FastForwardFixtureTest` | `br` after `sys.fast_forward(branch => 'dev')` — main's snapshot 3 gone and its 2 overwritten by the branch's, the tag rewritten from the branch's copy, and main's k = 4 and k = 6 files with their manifests and lists left named by nothing |
| `paimon/db.db/cs` | `PaimonConsumerFixtureTest` | a consumer standing on snapshot 2, and an `expire_snapshots(retain_max = 1)` that left snapshots 2 and 3 because of it |
| `paimon/db.db/fi` | `PaimonFileIndexFixtureTest`, `PaimonFileIndexPruningTest` | a bloom-filter file index both ways — a 599 KB `.index` beside the first data file, 117 bytes embedded in the second entry — on a primary-key table, whose merge read consults neither |
| `paimon/db.db/fa` | `PaimonFileIndexTest`, `PaimonFileIndexPruningTest` | the append twin — bloom filters on both columns, a 1,290-byte `.index` then an embedded one, and a 43-byte value for xxHash64's stripe; the table whose scan and read actually ask the index |
| `paimon/db.db/fb` | `PaimonFileIndexTest`, `PaimonFileIndexPruningTest` | a bitmap file index on two columns, one also under a bloom filter — one file with red, green and a null (embedded), one all red and one all null (`.index` files); the dictionary held to `FileIndexPredicate` over every file for `=`, `<>`, `IS NULL` and `IS NOT NULL` |
| `paimon/db.db/ft` | `PaimonFileIndexTest`, `PaimonFileIndexPruningTest` | an append table with a bloom filter on a `TIMESTAMP(6)`, a `TIMESTAMP(6) WITH LOCAL TIME ZONE` and a `DATE` column, embedded — the temporal hashes, held to the plan on three values a column and on two misses inside the bounds that only a microsecond hash answers |
| `paimon/db.db/frb` | `PaimonRangeBitmapIndexTest`, `PaimonFileIndexPruningTest` | a range bitmap (`range-bitmap`) on an INT, a STRING, a DECIMAL(10,2), a DATE, a TIMESTAMP(6), a DOUBLE and a BOOLEAN — a file of -5, 3, 10, null, 3 with its index embedded, a thousand-row file whose `n` and `s` dictionaries are cut into a hundred-odd chunks, an all-7 file and a three-row all-null file with `.index` files; every operator's rows held to `FileIndexPredicate`'s cardinality over every file, and the all-null file's `IS NULL` where Paimon answers two rows of three |
| `paimon/db.db/fbs` | `PaimonFileIndexTest`, `PaimonFileIndexPruningTest` | a bit-sliced index (`bsi`) on an INT, a DECIMAL(10,2), a DATE and a TIMESTAMP(6) — a file of -5, 3, 10 and null with its index embedded, a thousand-row file, an all-7 file and an all-null file with `.index` files; every comparison held to `FileIndexPredicate` over every file, `n BETWEEN 4 AND 6` skipped inside the bounds by the slices alone |
| `paimon/db.db/ep` | `PaimonExternalPathFixtureTest` | `data-file.external-paths` — no bucket under the table, both files at `example/paimon/ep-files/bucket-0/` beside it, `_EXTERNAL_PATH` recorded |
| `paimon/db.db/rt` | `PaimonRowTrackingFixtureTest` | `row-tracking.enabled` — two appends recording first ids 0 and 3, then a full compaction whose output records none and carries `_ROW_ID` per row |
| `paimon/db.db/psm`, `psk`, `psl` | `PaimonStatsModeTest` | `metadata.stats-mode` on every rule `StatsCollectorFactories` applies — a `counts` default with `truncate(4)`, `full` and `none` per column, the `none` turned to `counts` by a `SET TBLPROPERTIES` that writes a new schema; `metadata.stats-keep-first-n-columns = 2` on five columns; and `metadata.stats-mode.per.level = 0:none` on a file the full compaction upgraded to level 5 without rewriting, level 0's nothing at level 5 |
| `paimon/db.db/sm` | `PaimonStatsModeFixtureTest` | `fields.v.stats-mode = none` — `_VALUE_STATS` over two of three columns, named in `_VALUE_STATS_COLS`; the oracle for the subset decoding |
| `paimon/db.db/se` | `PaimonSchemaEvolutionFixtureTest` | `ADD COLUMN` between two writes, then a compaction — a schema-1 manifest listing a schema-0 file, whose stats decode only against its own schema |
| `paimon/db.db/pkr` | `PaimonRowLookupFixtureTest`, `PaimonMergedCountFixtureTest` | a primary key renamed between writes — `_KEY_k` in the first file, `_KEY_id` in the two after, key 1 written again after the rename; Paimon's read `1 A / 2 b / 3 c` is printed by the script |
| `paimon/db.db/pse` | `PaimonReadProjectionFixtureTest` | an append table evolved after its first file — `ADD COLUMN w`, `RENAME COLUMN v TO label`, `ALTER COLUMN w SET DEFAULT 7` — with Paimon's own read printed in the script: the old file's `v` as `label`, its `w` as null, and the default a later write stored for a row that omitted `w` |
| `paimon/db.db/pne` | `PaimonNestedEvolutionFixtureTest` | `pse` one level down — a struct and a list of structs, a rename and an add inside the struct and a rename inside the list's element between two writes; the nested type object every schema of such a table carries, and Paimon's read of the old file under the new names |
| `paimon/db.db/pid` | `PaimonIcebergExportFixtureTest`, `PaimonMergedCountFixtureTest` | `dv` under `deletion-vectors.bitmap64` with a format-version 3 export — the two vectors as Iceberg v3 deletion vectors pointing into Paimon's own index file, decoded by the Puffin reader; two vectors in one container, which is what the ledger, the pairing and the lookup key a vector by its referenced file for; and the 64-bit range length that is the whole blob |
| `paimon/db.db/pil` | `PaimonIcebergExportFixtureTest`, `PaimonCompactionFixtureTest` | `pic` compacted, without vectors — a thousand-row insert and eight one-row ones, the writer compacting by size ratio into level 5 at the fifth and into level 4 at the tenth; the export lists the level-5 file alone, and the script prints Paimon's 1,006 rows beside Iceberg's own read of the export, 1,004 with two updates unseen |
| `paimon/db.db/pih` | `PaimonIcebergExportFixtureTest`, `GraphTreeTest` | `pic` under `metadata.iceberg.storage = hadoop-catalog` — the export in catalog storage at `example/paimon/iceberg/db/pih/` beside the table, found by the callback's own rule; opened as an Iceberg table its data files resolve to the Paimon table's and its `Metadata Kept At` says the metadata is apart from its location |
| `paimon/db.db/pic` | `PaimonIcebergExportFixtureTest` | `metadata.iceberg.storage = table-location` — a primary-key table writing Iceberg metadata under its own `metadata/` on every commit, so the directory carries both formats' markers; two appends, neither compacted, and the export lists one of the two live files: snapshot 1 rebuilt it from the snapshot and snapshot 2 went through the level rule |
| `paimon/db.db/de` | `PaimonDataEvolutionFixtureTest`, `PaimonRowLookupFixtureTest`, `PaimonScanPruningTest` | `data-evolution.enabled` — a `MERGE INTO` writing a one-column patch file with `_WRITE_COLS` and the first row id of the file it patches, and a whole file for the row it inserted; the stitched read `(1, 11, 1)` the lookup is held to, and the file bounds pruning must not consult |
| `paimon/db.db/der` | `PaimonRowLookupFixtureTest`, `RowHistoryFixtureTest` | `de` with a column renamed on either side of the patch — `a` to `aa` before the `MERGE INTO`, `b` to `bb` after it, the last rename written under no snapshot; the stitch placed by field id, and the read of the latest snapshot under the latest schema file, to Paimon's `1 1 11 / 2 2 2` |
| `paimon/db.db/lk` | `PaimonRowKindTest` | `changelog-producer = lookup` — the `-U` / `+U` pair a re-inserted key produces, carried by the COMPACT snapshot the lookup ran in, and a `-D` with the value it removed |
| `paimon/db.db/ad` | `PaimonAppendDeletionVectorFixtureTest` | an append table with `deletion-vectors.enabled` — a DELETE that commits as a COMPACT adding only an index manifest, one vector per touched file, both files untouched |
| `paimon/db.db/px`, `pxa` | `PaimonExpiryFixtureTest` | one table written twice — six commits, a tag on 2, a consumer at 4; `px` as it is, `pxa` after `expire_snapshots(retain_max = 2, retain_min = 1)` — the survivors the plan for `px` is checked against |
| `paimon/db.db/pe`, `pea` | `PaimonExpiryFilePlanFixtureTest` | one table copied on disk before `expire_snapshots(retain_max => 2, retain_min => 1)` ran on the original — a changelog, a compaction, a tag on 3; the files the expiry freed, and the three the tag held |
| `paimon/db.db/brp` | `PaimonPurgeFixtureTest` | `br` after `sys.purge_files` — branches, tag, snapshots and every data file gone; one truncating `OVERWRITE` as snapshot 4 over main's three manifests carried forward, `deltaRecordCount` −5, total 0 |
| `paimon/db.db/prb`, `prba` | `PaimonRollbackFixtureTest` | a primary-key table with four inserts and tags on 2 and 3, copied on disk before `rollback(version => '2')` — snapshots 3 and 4 and the tag above the target gone, every data file and manifest still there, named by nothing |
| `paimon/db.db/ptt`, `ptta` | `PaimonTagExpiryFixtureTest` | a primary-key table with three tags — `time_retained => '1 s'`, `'1 d'`, and none — copied on disk before a bare `expire_tags` removed the first; the tag JSON's create-time array and seconds duration, and the file-modification rule for a tag recording neither |
| `paimon/db.db/ppx`, `ppxa` | `PaimonPartitionExpiryFixtureTest` | an append table partitioned by `(region, dt)`, both strings, with `partition.expiration-time = 1 d` and `partition.timestamp-pattern = $dt`, copied on disk before a bare `expire_partitions` ran on the original — two `eu` partitions dropped as one `OVERWRITE`, `2099-12-31` kept, `n-a` kept as unreadable, `update-time` dropping nothing |
| `paimon/db.db/pc` | `PaimonCompactionFixtureTest` | a primary-key table on every default, seven one-row inserts — the fifth flush is the one the writer compacted, by size amplification into level 5, and the COMPACT after it is the oracle |
| `paimon/db.db/cl` | `PaimonChangelogFixtureTest` | a changelog manifest list on every append, an `OVERWRITE`, and an `ANALYZE` commit with column statistics |
| `paimon/db.db/tg` | `PaimonTagFixtureTest` | a tag on a snapshot `expire_snapshots` has removed — a data file only the tag reaches, and the changelog the tag did not keep |
| `paimon/db.db/pu`, `ag`, `fr` | `PaimonMergeEngineFixtureTest` | one primary-key table per merge engine other than the default — `partial-update` folding two writes and removing a key on `-D` until its re-insert, `aggregation` summing, and `first-row`, whose DELETE Spark ran as a file rewrite to level 0 that a batch read of a first-row table never reads: Paimon's own reads printed one row where the statements describe two |
| `paimon/db.db/sgm` | `PaimonMergeEngineFixtureTest` | `partial-update` with a sequence group of two fields, `fields.g1,g2.sequence-group = a`, and `remove-record-on-sequence-group = g2` — an insert with a null in the tuple ordered below the row's, and Paimon's read at every snapshot |
| `paimon/db.db/sg`, `sgd` | `PaimonMergeEngineFixtureTest` | `partial-update` with two sequence groups — `sg` inserts only, a lower group value not overriding a higher; `sgd` with `remove-record-on-sequence-group = ga`, a DELETE writing a `-D` that removes the key and an insert bringing it back, Paimon's read at every snapshot |
| `paimon/db.db/pbc` | `PaimonChangelogFixtureTest` | a primary-key table under `changelog-producer = input` with a branch `dev` created from a tag and written to — main publishing `+I 1 a, +I 2 b` then `+I 2 x`, the branch its copied first commit then `+I 2 B, +I 3 c` and `-D 1 a`; Paimon's `paimon_incremental_query` over each line's `$audit_log` printed as the oracle |
| `paimon/db.db/pcl`, `pcn` | `PaimonChangelogLifecycleFixtureTest` | `changelog.num-retained.max` above `snapshot.num-retained.max`, every expiry run at commit — `snapshot/` holds 7 and 8, `changelog/` holds 5 and 6; `pcl` under `changelog-producer = input`, its changelog lists and files kept and its base and delta lists gone; `pcn` with no producer, where the delta list is the change stream and the base and delta lists and every `APPEND` file stay — the five files the compaction removed still on disk |
| `paimon/db.db/pmm`, `pmma` | `PaimonManifestMergeFixtureTest` | an append table under `manifest.merge-min-count = 5` — twelve commits with a DELETE that removes a whole file in the sixth, whose base lists grow to four and merge to one twice, the second merge folding that DELETE against the ADD it met; `pmma` the same table after `sys.compact_manifest` rewrote its four small manifests into one, and a second call wrote nothing |
| `paimon/db.db/po`, `poa` | `OrphanRemovalPlanFixtureTest` | one partitioned primary-key table copied before `sys.remove_orphan_files` ran on it — a rollback's leftovers and six strays, one per directory rule; the eleven files the procedure deleted from `poa`, and the three it never lists |
| `paimon/db.db/pbk`, `pbka` | `PaimonBucketCountFixtureTest` | a primary-key table whose `bucket` was raised from 1 to 2 after three writes, copied before the `INSERT OVERWRITE` that rescales it — three live files recording the old count, every write refused until the rescale; `pbka` after it, rescaled over two buckets and written to again |
| `paimon/db.db/pru`, `prua` | `PaimonUnexistingFilesFixtureTest` | a partitioned primary-key table with two live data files deleted from disk, copied before `sys.remove_unexisting_files` ran on it — the APPEND with a DELETE entry per file and `deltaRecordCount -2` it commits, the older snapshots it leaves broken, and the `fr` copies that pin the level-0 rule |
| `delta/dplain` | `DeltaLogFixtureTest`, `DeltaGraphFixtureTest` | delta-spark 3.2.1, unpartitioned, a classic checkpoint at 3 under `delta.checkpointInterval = 3`, then a copy-on-write `DELETE` and `UPDATE` — the replay to 5 starts from the checkpoint, and the checkpoint equals the replay of commits 0–3 |
| `delta/ddv` | `DeltaLogFixtureTest`, `DeltaGraphFixtureTest` | deletion vectors — two `DELETE`s put a vector on each file and then replace one, an `UPDATE` replaces the other and writes a new file; `count(*)` 1000 of 1004 written |
| `delta/dpart` | `DeltaLogFixtureTest`, `DeltaGraphFixtureTest`, `DeltaReadFixtureTest` | partitioned by a string and a date, a null partition, a checkpoint at 2 under `writeStatsAsStruct` |
| `delta/dcm`, `dcmid` | `DeltaPhase3FixtureTest`, `DeltaChangeFeedFixtureTest` | column mapping in `name` and in `id` mode, one script — a rename at the top level, inside a struct and of the partition column, a drop and an add between inserts |
| `delta/dcdf`, `dcdfdv` | `DeltaChangeFeedFixtureTest`, `DeltaPhase3FixtureTest` | `delta.enableChangeDataFeed` — an `UPDATE` and a `MERGE` read from their cdc files, a partition `DELETE` from its removes; the same under deletion vectors, where the `DELETE` writes no cdc file; `table_changes` printed as the oracle |
| `delta/dmp`, `dv2` | `DeltaPhase3FixtureTest` | a multi-part checkpoint (`checkpoint.partSize = 2`); V2 checkpoints with sidecars (`delta.checkpointPolicy = v2`) and the `v2Checkpoint` block of `_last_checkpoint` |
| `delta/dlc`, `dlcb` | `DeltaPhase3FixtureTest`, `DeltaLogCleanupPlanFixtureTest` | the log cleanup a checkpoint runs — commits 0–4 dated 2020, then two inserts: `dlc` keeps 5, 6 and the checkpoint at 6; `dlcb` is the copy before, the oracle for a cleanup plan |
| `delta/drs` | `DeltaPhase3FixtureTest` | `RESTORE TABLE … TO VERSION AS OF 2` after a `DELETE`, and its six metrics |
| `delta/duni` | `DeltaUniFormFixtureTest` | UniForm — name-mode column mapping and IcebergCompatV2, four commits converted to Iceberg metadata under `metadata/`, each version recording its `delta-version`; the script's rows as the oracle for both readers |
| `delta/drt` | `DeltaRowTrackingFixtureTest` | `delta.enableRowTracking` and in-commit timestamps — `baseRowId`, `defaultRowCommitVersion`, the `rowIdHighWaterMark` domain, an `UPDATE`'s materialized row-id column |
| `delta/dzo` | `DeltaOptimizeModesFixtureTest` | `OPTIMIZE ZORDER BY` four times on one partitioned table with a vector — every file of both partitions, the lone `p=y` file included; the same again; after an insert by another column; and under `optimize.maxFileSize = 300`, asking for five files and writing four |
| `delta/dcl` | `DeltaOptimizeModesFixtureTest` | liquid clustering — three unclustered files into a cube, a second run writing nothing, the small cube merged with a new file, then `ALTER TABLE CLUSTER BY (b)`: the new file alone into a cube by `b`, the cube by `a` left with its vector counted in `numDeletionVectorsRemoved`, and a last run writing nothing |
| `delta/dow` | `DeltaOptimizeWhereFixtureTest` | `OPTIMIZE … WHERE` on a table partitioned by a string and a date, a null partition and a vector in `p=y` — `p = 'x'` compacting two partitions and counting no vector, the same again and `p = 'q'` writing nothing, `d >= '2024-03-06'` against the date, `p <> 'x' ZORDER BY (a)` leaving the null partition out, and `NOT (p LIKE '%y') OR p IS NULL ZORDER BY (a, id)`; each commit's predicate as Catalyst's `toString` |
| `delta/dinl` | `DeltaInlineVectorFixtureTest` | inline deletion vectors, committed by `dinl.scala` through delta-spark's own classes after a `DELETE` wrote a vector file — the first file's vector written again inline, a new inline one marking three rows of the second — then a `DELETE` reading the inline vector and writing the union to a file; delta-spark's reads at version 4 and after as the oracle |
| `delta/dvac`, `dvaca`, `dopt` | `DeltaVacuumPlanFixtureTest`, `DeltaOptimizePlanFixtureTest` | five inserts and a whole-file `DELETE`; `dopt` copied before the `OPTIMIZE` that compacted four files into one, `dvaca` after a `VACUUM … RETAIN 0 HOURS` that deleted six, with its `VACUUM START` and `VACUUM END` commits |
| `paimon/db.db/pav`, `paz` | `DataFileFormatFixtureTest` | `file.format = avro` — `pav` under `file.compression = deflate`, merged, looked up and checked through `read_avro`; `paz` on the default zstd, which DuckDB's Avro reader refuses — its row cards read in process, its SQL readers through a copy under deflate, to the same answers |

**Remote reading is checked against the same fixture, read twice.** `docs/fixtures/minio-lab.sh up`
starts a loopback-only MinIO and uploads `example/iceberg/default/mor` to `s3://warehouse/db/mor`,
with `example/paimon/db.db/dv` and `example/delta/dplain` beside it; `RemoteTableTest` then opens
`mor` *and* the one on disk and requires the two models and the two graphs to agree, and each of
the three to be detected and read as its own format, and `IceLensCliTest` runs the command line
over all three against their local output. `docs/fixtures/hdfs-lab.sh up` is the HDFS twin — one
container running a namenode and a datanode, WebHDFS on `127.0.0.1:9870`, the same three tables
under `/warehouse/db`, a copy of `mor` under a `700` directory only `hadoop` reads, and `hdfsw` at
the path Spark wrote it to — and `WebHdfsTableTest` holds the same comparisons over WebHDFS, with
the counts, the lookup and the row cards read through local copies. That comparison is the whole point — a decoder fed truncated or misordered
bytes produces a model that is internally consistent and wrong, and every assertion written against
the remote side alone would pass. The tests skip rather than fail when the container is absent, so
a checkout without Docker stays green.

Two things about generating these are worth not rediscovering. **Spark writes one row per data
file** for small inserts under `local[2]`, and a `DELETE` matching every row of a file removes
the file outright instead of writing a positional delete — so a delete-file fixture must pin
`--master local[1]` or it silently covers nothing. And **Spark writes no equality deletes at
all**; `eqdel`'s is written by driving Iceberg's own `EqualityDeleteWriter` from `spark-shell`
(`docs/fixtures/eqdel-equality-deletes.scala`), which needs `MessageType` imported from
`org.apache.iceberg.shaded.…` because the runtime jar relocates Parquet and Spark's own copy is
also on the classpath. **Flink's upsert sink writes both kinds without help**, and
`docs/fixtures/flink-upsert.sql` runs it in one container — `flink:1.20-scala_2.12-java17` with
the released `iceberg-flink-runtime-1.20` 1.10.0 and Hadoop 3.3.6 jars from lakelab's cache
mounted into `lib/`, a local cluster started in the same shell, `sql-client.sh -f` with
`table.dml-sync` so each statement's job finishes before the next — which is what makes `fup`
the engine-written equality delete, and the one table with a delete beside its own data.

A third: **the image's Iceberg is 1.8.1, and a newer runtime can be dropped in.** `lineage` is
written by the 1.10.0 Spark 3.5 runtime jar (`~/code/spark-kit/lakelab/.cache/`), mounted with
`--jars` after the image's own `iceberg-spark-runtime-3.5_2.12-1.8.1.jar` and the three
`iceberg-*-bundle-1.8.1.jar` are `rm`ed inside the container — two Iceberg versions on one
classpath is not a configuration, it is whichever class loads first. That is what unblocks every
v3 feature 1.8.1 does not write: row lineage is in; `compute_partition_stats` and column defaults
are in on the same jar. **Variant needs the other Spark**: Spark 3.5 has no `VARIANT` type, so
`variant` runs on `apache/spark:4.0.2-scala2.13-java17-ubuntu` with the released
`iceberg-spark-runtime-4.0_2.13-1.10.0.jar` — no image to strip, a bare Spark with the one jar
on `--jars` and a `spark.conf` naming the hadoop catalog (`docs/fixtures/variant.sql`).

## Supported table formats

### Iceberg
- Detection: `metadata/` dir with `*.metadata.json` files
- Reader: `IcebergReader` (JSON metadata + Avro manifests via `AvroReader`)
- Model: `UnifiedTableModel` → `IcebergGraphBuilder` → `GraphLayoutService`

### Paimon
- Detection: `snapshot/` + `schema/` directories, asked **before** Iceberg's — a Paimon table can carry both markers
- Reader: `PaimonReader` (JSON snapshots/schemas + Avro manifest lists/manifests via `AvroReader`)
- Model: `PaimonUnifiedTableModel` → `PaimonGraphBuilder` → `GraphLayoutService`
- Key differences from Iceberg: manifest lists split into base (accumulated) and delta (new changes); LSM tree levels on data files; commitKind (APPEND/COMPACT/OVERWRITE/ANALYZE)
- Manifest entries carry `_KIND` (0=ADD, 1=DELETE log entry). Paimon does NOT have
  positional/equality delete files like Iceberg, so `posDeleteFileCount` and
  `eqDeleteFileCount` stay 0 by definition; removals surface as `deletedEntryCount`.
- A snapshot's **delta manifest list is applied over its base** — a `_KIND=1` entry removes a
  file the base still lists — so `current` stats replay add/remove rather than summing ADD
  entries. The changelog manifest list is excluded from `current`: it carries the change
  stream, not the table's contents.
- Paimon has no data/delete manifest split (every manifest carries both kinds of entry), so
  all manifests count as `dataManifestCount`.
- **A primary-key table's data file holds every write as a row, and `_VALUE_KIND` says which
  kind.** The Parquet file's columns are `_KEY_<col>` per key field, `_SEQUENCE_NUMBER`,
  `_VALUE_KIND` and then the value fields, so a `DELETE` is a `-D` row at level 0 with the key's
  last value still in it, removed only when a compaction merges it with the levels below. The codes
  are `PaimonRowKind` in `model/PaimonSchema.kt` — 0 `+I`, 1 `-U`, 2 `+U`, 3 `-D`, all four from
  the files' own bytes: `+I` and `-D` on `dv` and `cl`, the update pair on `lk`, whose `lookup`
  producer computes the change at commit time and writes it in the **COMPACT** snapshot that
  follows each APPEND, not in the APPEND itself — and a `RowNode.isRetraction` row is drawn as the
  Iceberg-vector-deleted row is: faded, struck, the kind in the title. The card lists keys
  beginning with `_` **last**, because the file's physical order puts the three system columns
  first and a card of four lines would otherwise show none of the row's own. A Paimon row goes
  through the same `unifiedRowOf` as an Iceberg row, so its position is `UnifiedRow.position` and
  not a `file_row_number` cell; and it is resolved against its file's vector the way an Iceberg
  row is, with `vectorsResolved = false` only where a vector exists and could not be read — the
  panel then prints the position and no `Deleted` row, rather than "not by a deletion vector" of
  a row no vector was checked for
- **A Paimon data file carries the vector its latest index manifest names for it, and the rows
  are marked from it.** `vectorRangesOf` in `model/PaimonRowLookup.kt` folds every snapshot's
  `_DELETIONS_VECTORS_RANGES` by file name, main's snapshots then each branch's, a later range
  replacing an earlier — a second delete on a file writes a new vector for it — into one
  `PaimonVectorRange` per file: the index file, offset, length and cardinality, from the manifest
  alone. `PaimonDataFileNode.vectorRange` is that, and `.deletionVector` is it decoded through
  `PaimonDeletionVectorReader` on first use, one `DeferredRead` shared between the node and its
  row factory so the index file is opened once for both the panel's `Deleted Rows` section and
  the row cards' strike. The section is `DeletionVectorBody`, the same composable the Iceberg
  file panel draws, with the index file's coordinates as its first row; the IDE strip prints the
  manifest's cardinality and the index file's name without decoding, since it is drawn on the
  EDT. `PaimonVectorRowsTest` holds `dv` and `ad` to their scripts — k 2 and 1001, id 2 and 6
  within the five rows drawn — and every row of `pc`, which has no index manifest, to resolved
  and live
- **A partitioned table's file path comes from the entry's `_PARTITION`, and that is a
  `BinaryRow` this decodes.** A manifest entry names its file by `_FILE_NAME` only; the file lives
  under `<key>=<value>/…/bucket-N/`, so until `model/PaimonBinaryRow.kt` existed every data file of
  a partitioned table resolved to `<table>/<file>`, read as missing, and the whole table read as
  orphans — on the table shape that is the ordinary one. The row is little-endian behind a 4-byte
  big-endian arity: a null-bit region whose first eight bits are the row kind, one 8-byte slot per
  field, then a variable-length tail; a string of seven bytes or fewer sits *inline* in its slot
  with the length in the last byte's low seven bits and that byte's top bit set, a longer one sits
  in the tail behind `(offset shl 32) or length`. **A `TIMESTAMP(p)` past precision 3 is not
  compact either** (`AbstractBinaryWriter.writeTimestamp`, `MemorySegmentUtils.readTimestampData`
  at 1.3.1): its slot is `(offset shl 32) or nanoOfMillisecond` and the tail holds the
  milliseconds as eight bytes — read as a variable-width field it decoded to nothing, so `ft`'s
  `TIMESTAMP(6)` and `WITH LOCAL TIME ZONE` bounds were `decoded = false` and a filter on either
  pruned on nothing; `PaimonFileBoundsFixtureTest` holds them to the script's microseconds
  (`10:00:00.123456` .. `00:00:00.000001`, the same instants at UTC) and every timestamp bound in
  the corpus to decoded, and `PaimonScanPruningTest` to a day before the range being a skip.
  The `pt` fixture carries both string encodings (`eu`,
  `north-america`) and a date, and **the directory layout is the oracle**: the partition decoded
  from each entry has to be the directory its file is in. It is decoded against the schema the
  manifest's `_SCHEMA_ID` names, the same rule as an Iceberg manifest and its spec. Two things
  about the path: under the default `partition.legacy-name = true` a `DATE` is written as its
  epoch day (`dt=19787`), so `PaimonPartitionValue` carries the decoded value *and* the path text;
  and the resolver returns the partition path whether or not the file is there, because a missing
  file should be reported where it was supposed to be. An entry whose partition cannot be decoded
  — a type this does not read, the wrong arity — resolves the old way and says so in the panel
- **A Paimon manifest list's figures are shown against the entries too, and its partition minimum
  is per column.** `paimonManifestTallies` in `model/PaimonManifestTally.kt` is `manifestTallies`
  for this format: the entry counts, the `_MIN_BUCKET`/`_MAX_BUCKET` and `_MIN_LEVEL`/`_MAX_LEVEL`
  ranges, and `_PARTITION_STATS` — a `SimpleStats` record of a per-field minimum `BinaryRow`, a
  per-field maximum and null counts, decoded by the same `decodePaimonPartition`. **Per field**,
  not the lowest entry: `pt`'s third commit holds `(2024-03-07, eu)` and `(2024-03-05,
  north-america)` in one manifest and Paimon recorded `(2024-03-05, eu)` as its minimum, a
  partition no entry has; a fold over entries as rows would disagree with a correct manifest list
  on exactly that manifest, and the fixture was regenerated to hold it because the first two
  commits could not tell the two readings apart. The ranges cover every entry, `_KIND` 1
  included — folding additions only puts `dv`'s lowest level at 5 where the list says 0 — which
  is a fact the fixtures settled and not one a document did. Both sides are text, because a range
  of dates is not a `Long`, and the panel draws them the way the Iceberg manifest's section does
- **A Paimon data file's own bounds are read, and they are three more `BinaryRow`s.** `_MIN_KEY`
  / `_MAX_KEY` are rows over the *trimmed* primary key — the primary keys that are not partition
  keys, in primary-key order — and `_VALUE_STATS` is a `SimpleStats` over every field of the schema
  in schema order (or the columns `_VALUE_STATS_COLS` names). `decodePaimonRow` reads any of them,
  and unlike the partition decoder it leaves a field of a type it does not read *undecoded* rather
  than failing the row, because a statistics row over a table with one `ARRAY` column still says
  something about every other column. The file panel shows the key range, the per-column bounds,
  `_DELETE_ROW_COUNT` and `_FILE_SOURCE`; the IDE tree the key range. `PaimonFileBoundsFixtureTest`
  reads every bound off the scripts that wrote the rows, and two of its facts are the kind a
  document does not settle: **a string bound is lexicographic over the whole value** (`v1..v999`
  over a thousand rows, `v1001..v2` over three), and **`_DELETE_ROW_COUNT` counts the `-D` rows
  inside a file**, not the rows a deletion vector marks — 3 on `dv`'s level-0 delete file, 0 on
  the two files its vector covers. **Those rows are decoded against the schema the file's own
  `_SCHEMA_ID` names, never the manifest's** — the same rule as an Iceberg manifest's own spec,
  and the two differ as soon as a manifest written under a new schema lists a file written under
  the old, which a compaction's delta manifest does because it records the files it removed. Read
  against the manifest's schema, a two-field stats row is three fields short of the arity check
  and decodes to nothing — silently, since `decodePaimonRow` answers null for a wrong arity. `se`
  is the fixture: `ADD COLUMN` between two writes, then `sys.compact`, and the removed schema-0
  file's `k 1..2, v a..b` are what the entry has to say
- **Scan pruning answers for Paimon through a bridge, not a second evaluator.**
  `model/PaimonPruningBridge.kt` puts what a Paimon manifest and file record into the vocabulary
  the pruning rules are written in: a manifest's per-column partition range becomes one identity
  `PartitionSummary` per key, a file's column bounds become `ColumnStats` with the file's row
  count as the value count (Paimon records no per-column value count, and every row holds one
  value per column, so the two are one figure), and `paimonTypeAsIceberg` decides which Iceberg
  type each Paimon type's literal is read in — the one place a literal can be read wrong, and a
  type it cannot compare is left out rather than mapped to something plausible. `evaluateScan` and
  `prunableColumns` then take both node kinds and `ScanPruningSection` lists rows by id and label,
  so the pruned fade on the canvas and the verdict tables need nothing format-specific.
  `PaimonScanPruningTest` reads its expectations off the `pt` script — `dt = 2024-03-07` skips two
  manifests, leaves five files unreached and one skipped by its own bound — and holds the direction
  that matters over every key the script wrote: no file holding a matching row is ever pruned
- **A primary-key table's file stage is not per file, and the oracle is Paimon's own plan.**
  `KeyValueFileStoreScan` at release-1.3.1 splits the filter: the top-level conjuncts naming
  trimmed primary keys only (`pickTransformFieldMapping(splitAnd(predicate))`) prune a file on its
  own against `_KEY_STATS` — a file whose key range excludes the key holds no record of it — while
  the whole filter is applied **per bucket**, over the files the key stage left
  (`filterWholeBucketByStats`): file by file where the bucket's files cannot overlap (all at one
  level above 0), and otherwise the bucket is read whole if any file may match and skipped whole
  if none may, because a key's latest record can sit in a file whose bounds do not match —
  `PrimaryKeyFileStoreTable.nonPartitionFilterConsumer` carries the case, file 1 inserting
  `value = 1` and file 2 updating it to `2`, where pruning `value = 1` per file returns a row the
  table does not have. `partial-update` and `aggregation` without deletion vectors are never
  pruned by value at all; a table whose batch reads skip level 0 (`first-row`, deletion vectors)
  never opens a level-0 file (`FileFate.NOT_READ`) and prunes the rest each on its own
  (`DataTableBatchScan`: `withLevelFilter(level > 0).enableValueFilter()`).
  `evaluatePaimonPrimaryKeyFiles` in the bridge runs that over the latest snapshot's **live**
  files, read off the table node's deferred `PaimonReadInput` — the graph also draws the entries
  a compaction removed and the removal records, and those get their own bounds' verdict with a
  note, since a scan never plans over them and their bounds must not decide a live file's bucket.
  A file its own bounds rule out but the bucket keeps is `WOULD_BE_READ` with
  `FilePruneResult.note` saying so, and the panel leads its reason cell with the note, or the row
  would contradict itself; `ScanPlan.primaryKeyRule` is the rule in a sentence above the file
  table. `_KEY_STATS` is decoded to `keyBounds` beside the value bounds for this, because under a
  `stats-mode = none` the key still has a bound there (`sm`). The oracle is
  `docs/fixtures/paimon-scan-plans.scala`, which runs `newReadBuilder().withFilter(…).newScan().plan()`
  over copies of `pc`, `lk`, `pu`, `ag`, `dv`, `sm` and `pt` and prints the files each plan opens:
  `PaimonPrimaryKeyScanPruningTest` holds twenty-three filters to those sets — `pc`'s `v = 'g'`
  opens all three live files though only a level-0 one can hold it, `v = 'z'` none, `k = 7 AND v
  = 'a'` none because the key stage leaves one file and it no longer overlaps; `lk`'s files at
  levels 3, 4 and 5 count as overlapping; `pu` opens every file on `a = 'zzz'` and two of four on
  `k = 1`; `dv` prunes `v = 'v2'` to one file with its level-0 file off the plan. Flipping the
  overlap rule to per-file pruning failed two of them
- **A Paimon snapshot's three record counts are checked against the manifests it names.**
  `paimonRecordTallies` in `model/PaimonReplay.kt` puts `totalRecordCount` beside the rows the
  replay ends holding, `deltaRecordCount` beside the delta list's entries summed the way the
  writer sums them — `ADD` rows minus `DELETE` rows by the entry, whether or not a removed file
  was there to remove, which is why the raw sum and not the replay's contribution is the counted
  side — and `changelogRecordCount` beside the changelog list's rows. `PaimonSnapshotNode`
  carries them as a `DeferredRead` threaded through the *same* deferred replay `liveFiles` uses,
  so a panel that compared and then tallied walked once. `PaimonRecordTalliesTest` checks 72
  recorded figures across seven tables and every branch; the corpus's one disagreement is the
  format's own — `tg`'s tag records a changelog count of 3 against a changelog list expiry
  deleted — and it is asserted as a NO beside its read error rather than filtered away
- **A snapshot's `indexManifest` is read, and it is the only place two things are recorded.**
  The field was parsed into `PaimonSnapshot` and dropped — the same shape of gap Iceberg's
  `statistics` had, and invisible for the same reason: nothing rendered it, so nothing noticed it
  was never opened. It lists one index file per partition and bucket, and `_INDEX_TYPE` decides what
  the row means. `HASH` is the primary-key index a bucket looks a key up in, so its size and row
  count *are* the cost of that lookup. `DELETION_VECTORS` is Paimon's answer to the problem Iceberg
  solves with a Puffin vector, and `_DELETIONS_VECTORS_RANGES` is the only place the format records
  which data file has deleted rows and how many — a container with a blob per file, the same shape
  as Puffin, which is why a vector's length is not the index file's size. The field names come from
  the fixture's own Avro header rather than from prose, and they are not descriptive: the range
  record's `f0`, `f1`, `f2` are the data file, the offset and the length. **Both branches have an
  oracle**: the Flink-written `test` table carries a `HASH` index, and `dv` — written by Spark from
  `docs/fixtures/paimon-dv.sql` — carries a `DELETION_VECTORS` index whose cardinalities were
  written into the script before it ran. Getting a vector out of Paimon at all took three container
  runs, and the mechanism is worth not rediscovering: a `DELETE` on a primary-key table writes `-D`
  rows to level 0 and forces a lookup compaction, and **a vector is written only when the L0 row
  shadows a key in a higher-level file the compaction leaves alone**. Four rows and two rows made
  three runs of one size, universal compaction's size-ratio rule merged all of them, and the result
  was a new file and no vector — a correct table that exercised nothing. A thousand rows and five
  hundred against three is what makes the compaction stop at L0. The snapshot's `totalRecordCount`
  still counts the marked rows, which is why the panel prints the live figure beside it. **An
  append table needs none of that**: with no merge engine, `ad`'s DELETE of one row in each of two
  files commits as a `COMPACT` whose delta list is empty and whose only change is the index
  manifest — a vector of cardinality 1 per file, both files still listed as written,
  `deltaRecordCount` 0 — where `ao`, without vectors, rewrote the file
- **An `ANALYZE` commit names a statistics file, and it is the only place the merged row count
  exists.** `PaimonSnapshot.statistics` was parsed and dropped like `indexManifest` before it;
  `model/PaimonSchema.kt` now reads the JSON under `statistics/` as `PaimonStatistics`, eagerly, one
  small file per such snapshot. `mergedRecordCount` is the row count *after* the merge engine — what
  a scan returns — where `totalRecordCount` sums file rows and so counts an updated key once per
  version and a `-D` row as a row; the panel leads with it and puts the file-row total beside it.
  `snapshotId` names the snapshot the figures were computed at, which is the one **before** the
  `ANALYZE` commit that carries them (`cl`'s statistics say 4 on snapshot 5). Column stats come only
  with `FOR ALL COLUMNS`, `min`/`max` are strings whatever the type, and a string column gets none.
  Three more findings from `cl`, each pinned in `PaimonChangelogFixtureTest`: a snapshot records the
  **byte size of each manifest list** (`baseManifestListSize` and siblings, checked against the
  files); the changelog list is excluded from `current` but **counted in `history`**, because the
  changelog files are reachable and retained until their snapshot expires, which is `history`'s
  stated definition; and **an overwrite writes a changelog file and does not commit it** — Paimon
  logs "Overwrite mode currently does not commit any changelog" and leaves the file in the bucket
  unlisted, so the table has four `changelog-` files on disk and three in any manifest
- **A Paimon table can carry an Iceberg export, and which of its files that export lists is
  decided by which path the commit callback took — not by the level rule alone.** Under
  `metadata.iceberg.storage = table-location` every commit also writes Iceberg metadata to
  `<table>/metadata/` (`IcebergCommitCallback` at 1.3.1), so the directory carries both formats'
  markers. **The table is the Paimon one**: `TableFormatDetector` asks Paimon first, because
  opened as Iceberg its own `snapshot/`, `schema/` and `manifest/` are orphans and its snapshots,
  levels and merge engine are invisible — and `paimonReferencedFiles` adds the export's files, or
  every one of them is a false orphan in the direction that gets a file deleted.
  `PaimonUnifiedTableModel.icebergExport` is the export read as a `UnifiedTableModel`, and
  `model/IcebergExport.kt` puts its current snapshot and live files against the table's own.
  `createMetadata` has two paths and they list different things: **incremental**
  (`createMetadataWithBase`, taken when the metadata for `snapshotId - 1` is there) runs the
  commit's delta entries through `shouldAddFileToIceberg` — every file on an append table, and on
  a primary-key table only a file at `num-levels - 1`, or at any level above 0 under deletion
  vectors, since an Iceberg reader merges nothing and a lower level's records may be shadowed —
  while **rebuild** (`createMetadataWithoutBase`, taken on the first snapshot, a format-version
  change, or a base the export's own expiry removed) reads the snapshot and lists every file of
  every **raw-convertible** split whatever its level. `pic` holds both: two appends into one
  bucket of an uncompacted primary-key table, and the export lists the first commit's level-0
  file (rebuilt, its split raw convertible) and not the second's (incremental, below level 5).
  So an Iceberg reader sees one of the table's two live files and neither half is a
  disagreement — `belowExportedLevel` and `exportedBelowLevel` name each with its rule, leaving
  `missingFromIceberg` and `extraInIceberg` for what no rule explains. **`pil` is `pic`
  compacted, and no vectors**: the writer's own compactions leave a 1,004-row file at level 5
  and a four-row file at level 4, the export lists the first and not the second, and the
  script's Iceberg read of the export prints 1,004 rows with the level-4 file's two new keys
  absent and its two updates unseen, where Paimon prints 1,006 — which the app's read of the
  export reproduces. It is the table that tells `level == num-levels - 1` from `level > 0`:
  on `pic`'s level-0 files the two rules agree, and the second passed every test but `pil`'s.
  The compaction's `DELETE` entries go through the incremental path too, so the level-0 file
  the rebuild listed at snapshot 1 is gone from the export once compacted away.
  `IcebergExportCheck.fileVerdicts` is the one reading the four sets are filters of — every
  live file with its level and the export's verdict on it (`ExportFileFate`: not exported
  against the rule, listed but not live, not exported by the level rule, exported by the
  rebuild path, exported), and every file the export lists that is not live — ordered with the
  disagreements first, so the section's file table lists them within `MAX_EXPORT_ROWS` however
  large the table; the verdict leads the row and is coloured only where it is not the ordinary
  case, error for a disagreement and amber for a rule's absence
  (`paimon-iceberg-export-compacted` is `pil`'s capture, a level-5 row against a level-4 one).
  The section rides
  `TableNode.icebergExport`, a `DeferredRead` behind a click for the reason
  `UnreferencedFilesSection` is: it reads another table's metadata tree — and the IDE strip
  fills an `Iceberg export` row from the same read, the way it fills `History`, both shells
  printing `IcebergExportCheck.describe` so the sentence cannot drift between them. **The same
  verdict is on the file's own panel**, since "does an Iceberg reader see this file's rows" is
  asked of a file: `PaimonDataFileNode.icebergExport` is the *same* `DeferredRead` instance the
  table node carries (the builder hoists it and hands it to every data file node but a
  changelog's), so whichever panel asks first reads the export once for all of them, and
  `PaimonFileExportSection` draws the verdict at once where the table panel has read it
  (`isRead`) and behind a click otherwise. `IcebergExportCheck.describeFile(name)` is the one
  sentence both shells print — the fate, the file's level against `levelRule`, the rebuild path
  named where it is what listed the file, `not compared` for a file neither live nor listed, and
  the export's own snapshot named where it is behind — and the IDE strip's `Iceberg export` row
  on a Paimon data file prints it under `History`. `paimon-file-node-export` is `pil`'s level-4
  file, the amber verdict
  **Where the export is follows the storage type** (`icebergExportPathOf`, read off
  `catalogTableMetadataPath` at 1.3.1): `table-location` writes under the table's own
  `metadata/`; `hadoop-catalog`, `hive-catalog` and `rest-catalog` infer *catalog storage*
  unless `metadata.iceberg.storage-location` says otherwise, which is
  `<warehouse>/iceberg/<db>/<table>` — the table's parent has to be `<db>.db`, and an Iceberg
  HadoopCatalog at `<warehouse>/iceberg` lists the export as `<db>.<table>`.
  `PaimonUnifiedTableModel.icebergExportPath` asks the table's own directory first, whatever
  the option says, since an option turned off leaves its metadata behind. `pih` is `pic`
  under `hadoop-catalog`, checked in as `db.db/pih` and `iceberg/db/pih` side by side the way
  they sat under `/wh`: the table carries no Iceberg marker, and the export is a directory a
  workspace scan lists as an Iceberg table of its own — whose data files resolve to the
  Paimon table's through `rebuildBesideTable`, since the two directories share their trailing
  `iceberg/db/pih` with the warehouse above. What tells that directory from an ordinary
  Iceberg table is that its metadata is not under its `location`:
  `TableSummary.metadataKeptApartAt` is the current snapshot's manifest-list path two levels
  up when it differs from the location (the same prefix the resolver takes the recorded
  table directory from), the table panel draws it as `Metadata Kept At` with a line under
  the identity, and the IDE strip lists it only where present — a `write.metadata.path`
  layout has the same shape. And the location re-rooted the same way, when it is a directory
  with `snapshot/` and `schema/`, is `TableSummary.locationIsPaimonTable`: the panel's
  `Export Of Paimon Table` row and the IDE's, which is what says whose export this is.
  **The table's deletion vectors go out as Iceberg v3 vectors under three options at once**
  — `deletion-vectors.enabled`, `deletion-vectors.bitmap64` and
  `metadata.iceberg.format-version = 3`, which is `needAddDvToIceberg` at 1.3.1 — and then
  every commit writing a vector index also writes a DELETES manifest
  (`createDvManifestFileMetas`): one `POSITION_DELETES` entry per vector, format `puffin`,
  whose `file_path` is Paimon's **own index file**, `referenced_data_file` the data file it
  marks, and `content_offset` / `content_size_in_bytes` the range the index manifest records.
  `pid` is `dv` under those options, and `PuffinReader.readDeletionVector` decodes its two
  entries off the index file — cardinality, positions and CRC — because a 64-bit vector's
  blob *is* Iceberg's layout and its recorded length is the whole blob. With the vectors as
  Iceberg's the level rule is `level > 0` (`aboveLevelZero`), and the check compares the
  vectors too (`icebergVectors` / `paimonVectors` as `ExportedVector`s, by data file: the
  container, offset, length and cardinality); a deletion-vector table exporting under v2 or
  32-bit vectors exports none, and the panel says an Iceberg reader sees the marked rows as
  live. Two things `pid` settled beyond the export. **A vector's identity is its container
  with the data file it references, and every fold and pairing keys it so**: a writer puts
  one blob per data file into a Puffin container, so two vectors share a `file_path`, and
  keyed by path alone the ledger counted the second as a duplicate, `deleteReach` paired it
  with nothing, and the lookup's and the live count's caches of decoded vectors served the
  first vector's positions for the second — `1001` read as live. `DataFile.ledgerKey()` is
  the one rule (`path#referenced` on a vector), `LiveFile.key`, `ChangedFile.key`,
  `DeleteReach.deleteKey` and `LookupDeleteFile.key` carry it, and every Iceberg fixture had
  hidden it by holding one vector per container. **And a Paimon index range's `length` means
  two things** (`DeletionVector.read` at 1.3.1): a 32-bit vector's is the size field's own
  value, magic and bitmap; a 64-bit vector's is the whole blob, size and CRC included —
  Iceberg's `content_size_in_bytes`, which is what lets the range be handed to an Iceberg
  reader as it is. `PaimonDeletionVectorReader.readRange` reads by the blob's own size field
  and holds the recorded length to its kind; read the 32-bit way it overran a 64-bit vector
  by eight bytes and the last one in the file off its end, so `pid`'s merged count failed
  before the fix
- **A tag is a snapshot file under `tag/`, read as one, and it is what keeps files on disk after
  the snapshot is gone.** `PaimonUnifiedTableModel.tags` reads `tag/tag-<name>` through the same
  reader and manifest cache as `snapshot/`; `tagOnlySnapshots` is the tagged snapshots `snapshot/`
  no longer holds, and the builder draws them — `PaimonSnapshotNode.retainedByTagOnly`, with the
  tag as a chip and the eyebrow saying `TAG ONLY`, because their files are the table's even though
  no id under `snapshot/` reaches them. History walks them too. `tg` is the fixture: `retain_max
  = 1` left snapshot 4, and snapshot 1's data file is on disk because `tag-first` names it — which
  is why the referenced set follows tags, or that file is a false orphan in the direction that
  gets a file deleted. **A tag retains data, not changelog**: expiry deleted the changelog manifest
  list the tag still names, and the tag reads with exactly that one read error, drawn under it.
- **A changelog can outlive its snapshot, and then `changelog/changelog-<id>` is a snapshot file
  of a third kind.** `CoreOptions.changelogLifecycleDecoupled` (release-1.3.1) is *derived*:
  `changelog.num-retained.max`, `.min` or `changelog.time-retained` above the snapshot setting,
  each defaulting to it (`paimonChangelogLifecycleDecoupled`). Then `ExpireSnapshotsImpl.expireUntil`
  keeps an expiring snapshot's changelog manifest list and changelog files, writes its JSON again
  under `changelog/` (`Changelog`, the same fields), and deletes its base and delta lists — unless
  the table produces no changelog, whose delta list *is* the change stream and stays with its
  `APPEND`-sourced files (`SnapshotDeletion`, `produceChangelog`); `ExpireChangelogImpl` retires
  the file under `changelog.num-retained.*`, **counting the live snapshots toward the maximum**:
  `pcl`, seven inserts under max 2 snapshots and max 4 changelogs, holds snapshots 7 and 8 and
  changelogs 5 and 6 — the floor is the latest snapshot id less the maximum plus one. So
  `PaimonUnifiedBranch.changelogs` reads the directory through `readPaimonSnapshot` with
  `longLivedChangelog = true`, which reads the base and delta lists, index manifest and statistics
  only where the expiry left them and names the rest in `retiredLists` rather than as errors — a
  tag's missing changelog list is an error and a changelog's missing base list is the rule. It is
  drawn as a `CHANGELOG ONLY` snapshot (`PaimonSnapshotNode.retainedByChangelogOnly`) with its
  changelog list and nothing to replay, tallied on its changelog records alone, counted in
  `history`, checked by the integrity report, and **its files are referenced** — before this every
  file `changelog/` kept was an orphan to the walk, in the direction that gets a file deleted.
  The expiry-file plan follows the same rules (`planExpiryFiles`: no changelog file or list freed
  when decoupled; base and delta lists and `APPEND` files kept too when nothing produces a
  changelog) and says so; the option it read before, `changelog.lifecycle-decoupled`, does not
  exist. **And `expire_changelogs` is planned** (`planChangelogExpiry`, from
  `ExpireChangelogImpl.expire()`): the snapshot expiry's walk over `changelog/` with its counts
  against the latest *snapshot* id — the floor `latestSnapshotId − changelog.num-retained.max + 1`
  below which everything goes whatever its age, the end the least of the `.min` bound, a
  consumer's next snapshot, `earliest + snapshot.expire.limit` and the latest changelog, the run
  stopping at the first changelog younger than `changelog.time-retained` — each `changelog.*`
  falling back to the snapshot setting as `ExpireConfig.build` does. It runs at commit time;
  Spark 3.5 has no procedure for it (`expire_snapshots`, `expire_tags`, `expire_partitions`
  only). The table panel's `Changelog Expiry` sits under `Expiry Files`, drawn only where the
  lifecycle is decoupled or `changelog/` holds something, with a maintenance line.
  `PaimonChangelogLifecycleFixtureTest` holds `pcl` to all of it — a bare call at the last
  commit's moment removes nothing more than the commit-time run did, `older_than = now` removes
  5 and never the latest — with what the past expiries left of changelog 5 as the oracle for
  what a decoupled expiry keeps, and the consumer, maximum and limit bounds planted. `pcn` is
  the no-producer twin, and holds the other branch: both lists present on each long-lived
  changelog, no retired list, three tallies, the five `APPEND` files the compaction at 6 removed
  all still on disk, and a plan expiring snapshot 7 that frees nothing but the snapshot file.
  A file's history counts such a changelog as a retained snapshot — `FileHistoryEntry.changelogOnly`,
  the panel's `(changelog only)` and the history line's "kept by long-lived changelog 5, for
  `expire_changelogs` to free" — only where its lists are whole: a changelog with a retired list
  holds the change stream alone and can say nothing about a data file, and counting it made
  `pcl`'s files "become live without an add" between changelog 6 and snapshot 7
- **A Paimon file written outside the table records where, and that is the one path with
  something to resolve.** The format records no path for a file in its own layout —
  `<table>/<partition>/bucket-N/<file>` is the rule — so `PaimonPathResolution.LAYOUT` says
  nothing and the panel draws no row for it. `data-file.external-paths` is the exception: the
  entry's `_EXTERNAL_PATH` is `file:/wh/ep-files/bucket-0/<file>` and the table directory holds no
  bucket at all (`ep`). The recorded path wins when the file is there (`EXTERNAL_RECORDED`);
  otherwise `rerootExternalPath` looks for the recorded path's tails under the local warehouse —
  the table's grandparent when its parent is a `.db` directory, since a Paimon snapshot records no
  table location to re-root against the way an Iceberg manifest's own path does — longest tail
  first and existence-gated, because it is a search (`EXTERNAL_REROOTED`); and a file at neither
  place is reported at the layout path it is not at (`EXTERNAL_MISSING`). A path the table recorded
  outside itself skips the traversal check, the same rule as Iceberg's `RECORDED`
- **A row-tracked file keeps its ids in one of two places, and a compaction moves them.** Under
  `row-tracking.enabled` a file a commit wrote records `_FIRST_ROW_ID` and its rows take
  consecutive ids in file order, and the snapshot records `nextRowId`; a compaction's output
  records **no** first id and carries every row's id in a `_ROW_ID` column of the file, beside a
  `_SEQUENCE_NUMBER` column holding the writing commit's sequence — the `rt` fixture's compaction
  also reordered the rows, which is why the id has to travel with the row. The Paimon builder
  derives `_ROW_ID` for the first shape (`first + file_row_number`) and reads it as a cell for the
  second, so a row card carries the id either way, and the file panel's `Row IDs` row says which
  shape it is — or that row tracking is off, which is what an `APPEND` file with no first id means.
  `nextRowId` is not checked as a tally: once a compaction's inputs leave the base, nothing listed
  accounts for the ids that were handed out, so the invariant `PaimonRowTrackingFixtureTest`
  sweeps is one-sided — no file claims an id at or past the next one, and the next never goes back
- **A data-evolution file holds only the columns a `MERGE INTO` set, and its statistics are over
  those.** With `data-evolution.enabled` on a row-tracked append table, `UPDATE SET t.b = s.b`
  writes the new `b` values to a file of their own with `_WRITE_COLS = [b]` and the **same
  `_FIRST_ROW_ID`** as the file holding the rows' other columns; a read stitches files sharing a
  first row id (`DataEvolutionSplitGenerator.split`), the higher `_MAX_SEQUENCE_NUMBER` winning a
  column. Two things follow that the `de` fixture pins. The patch file's `_VALUE_STATS` is a
  one-field row with `_VALUE_STATS_COLS` **null** — the writer's null means "every column the file
  writes", not "every column of the schema" — so the stats fields are `_VALUE_STATS_COLS`, else
  `_WRITE_COLS`, else the file's schema, in that order, and decoding against the schema had the
  file at no bounds. And the pairing is drawn: `PaimonGraphBuilder.addPatchEdges` emits
  `e_patch_<patch>_to_<whole>` between `ADD` entries of one partition, bucket and first row id,
  withheld from ELK like `e_dv_*` since both ends sit in one layer, and each file's panel names the
  other end — `Columns: b only — … stitched with <file>` and `Patched By: <file> (b)`. The
  snapshot's `totalRecordCount` still sums file rows, so `de` records 5 for a table of 3 rows —
  `LiveFile.partial` carries the flag out of the replay and the snapshot panel's record tallies
  lead with `the snapshot's 5 rows read as 3`, the same shape as the vector note; the table's
  figures carry it too, as `ContentStats.partialRecordCount`, folded by the replay beside the
  `recordCount` it qualifies rather than computed a second time, so `readRecordCount` is a getter —
  and `nextRowId` moves only by the not-matched row the merge inserted. **`_WRITE_COLS` being set
  is not what makes a file partial.** `rt`'s full compaction under `row-tracking.enabled` lists
  every column plus `_ROW_ID` and `_SEQUENCE_NUMBER` there, and the reading "non-null means
  partial" had the table's five rows as columns of rows other files hold — `readRecordCount` 0,
  the file panel calling it a patch, the IDE strip too, on a table with no data evolution at all.
  `PaimonDataFileMeta.isPartialUnder(schema)` is the one reading now — partial when a schema
  column is missing from the list, decided against the schema the file's own `_SCHEMA_ID` names
  where the entry is built (`PaimonUnifiedDataFile.partial`) and carried to the node — and every
  site that asked `writeCols != null` asks it instead. `PaimonRowTrackingFixtureTest` pins `rt`
  at five rows read
- **A data-evolution split is read stitched, and no file of such a table is pruned by its own
  bounds.** `PaimonReadInput.splits` groups the read files the way `DataEvolutionSplitGenerator.split`
  does — same partition, bucket and `_FIRST_ROW_ID`, freshest first by `_MAX_SEQUENCE_NUMBER`, a file
  recording no first id alone — and `PaimonRowLookup.readSplit` reads a split of two or more as one
  statement, the files joined on `file_row_number` (every file of a split holds the same rows in
  the same order; `DataEvolutionSplitRead` checks the row counts agree) with each column taken from
  the first file holding it and the filter run over the stitched row. **Each file of the split is
  its projection onto the read schema, and which file holds a column is decided by field id**:
  `_WRITE_COLS` names the columns as the file's own schema named them, so `PaimonLookupFile.holds`
  takes the id and looks the name up in the file's schema. `der` is `de` with `a` renamed to `aa`
  before the patch and `b` to `bb` after it — Paimon reads `1 1 11 / 2 2 2` — and the first
  version, which selected the schema's names from the files and matched `_WRITE_COLS` by name,
  answered a DuckDB error on the whole file for `aa` and would have read `bb` as null from a
  file whose `_WRITE_COLS` still says `b`. `der` settled a second thing: **a read of the latest
  snapshot goes through the latest schema file, whether or not a commit was written under it.**
  `FileStoreTableFactory.create` opens a table with `SchemaManager.latest()` (1.3.1) and only a
  time travel switches to the snapshot's own (`AbstractFileStoreTable.tryTimeTravel`), so
  `SELECT *` says `bb` though snapshot 2 was written under the schema that says `b`.
  `paimonReadInputOf` takes the schema to read under, `paimonRowLookupInput` and the builder
  pass each line's newest for its latest snapshot, and every older snapshot reads under its own,
  as does the row history, which is a time travel per step. So `id = 1` on `de` answers
  `(1, 11, 1)` at the file holding the row with `b from <patch>` as its note, and `b = 11` finds
  it though the file holding `id` records `b` in 1..2 — which is why **a split is read whole when
  the filter left any file of it**, the ruled-out file being the one with the row's other columns.
  The pruning side follows from the same fact: a file's bounds under data evolution describe
  values a patch may have replaced, so `evaluateScan` withholds the file stage on such a table
  (`paimonFileBoundsWithheld`, the reason on `ScanPlan.fileBoundsWithheld` and on every file's
  outcome) and the panel says so once above the file table, while the manifest stage — partition
  ranges, which no patch changes — still runs. Paimon 1.3.0 and later do the same
  (`DataEvolutionFileStoreScan.filterByStats` answers true, #6443, 2025-10-21); the 1.3-SNAPSHOT
  that wrote `de` did not, and a filtered read of the checked-in bytes on it returned `(1, 1, 1)`
  for `b = 1` and nothing for `b = 11` where `SELECT *` prints `(1, 11, 1)` — a wrong answer the
  panel now reads correctly. And a headline that counted only proved reads said *would read 0 of
  3* on that table: a file nothing could be evaluated against is opened all the same, so the
  section's headline counts `UNEVALUATED` with `WOULD_BE_READ` and names them on a line of their
  own, the way it already named the manifests
- **What a read of a Paimon snapshot returns is counted, because nothing records it.**
  `totalRecordCount` sums file rows — an updated key twice, a `-D` marker as a row — and an
  `ANALYZE` writes `mergedRecordCount` once, for the snapshot it ran on. `service/PaimonMergedCount.kt`
  answers for any snapshot from its `readInput` (`PaimonReadInput`, threaded through the node's
  deferred replay): on a primary-key table under `deduplicate`, per bucket, the merge a read runs
  as one DuckDB statement — `latestPerKeySql`, the same `UNION ALL` over the bucket's files the
  row lookup asks a key's state with, `arg_max` by `_SEQUENCE_NUMBER` — counting the keys and the
  keys whose latest record is a `-D` or `-U`; then, for a file with a vector, the latest records'
  positions in it streamed back and tested against the vector's bit set, which
  `PaimonDeletionVectorReader.readPositions` decodes whole so the count is exact past
  `MAX_POSITIONS`. A merge engine that combines versions is reported and not applied; an append
  table's count is the metadata's — file rows less vector cardinalities less patch-file rows — and
  needs no click. `PaimonMergedCountFixtureTest` holds **every Paimon fixture's latest snapshot** to
  the rows its script left (nineteen tables, `br`'s branch included) and `cl`'s analyzed snapshot to
  the `mergedRecordCount` Paimon wrote, which is the one engine-written figure of its kind. The
  snapshot panel's `Merged Rows` section sits under the recorded counts, behind a click on a
  primary-key table, capped at `MAX_BUCKETS` and said so
- **The merge engines are one rule each, and a batch read of two kinds of table never reads
  level 0.** `model/PaimonMergeRule.kt` reads the four merge functions at release-1.3.1 into
  `PaimonMergeRule` — what is kept (the latest record, the first, or all folded into one), which
  `_VALUE_KIND`s as a key's latest record remove it (`-D` and `-U` under `deduplicate`; `-D`
  under `partial-update` only with `remove-record-on-delete`, and under `aggregation` only with
  its own; none under `first-row`), whether retractions are ignored (`ignore-delete` and its
  per-engine spellings) or make the read fail (`first-row`, and `partial-update` with neither
  option and no sequence group). `latestPerKeySql` carries the rule's
  removing kinds as a window, so the count and the lookup see a key's last removing record and
  the records after it — a partial-update key removed by a `-D` and re-inserted is one row
  again. **A key with no insert record is not a row**, under every engine but `aggregation`:
  `deduplicate` and `first-row` return the record they kept and `partial-update` answers
  `DELETE` while `meetInsert` is false, so a key whose only records are retractions — ignored
  under `ignore-delete`, or retracting by group — is counted in `BucketCount.insertless` and
  taken off the merged figure (`PaimonMergeRule.keyNeedsInsert`). **Sequence groups are
  applied, and the one removal they allow is folded in this process.** `fields.<seq>.sequence-group`
  makes a retraction retract its group's columns and never the key — `sg`, three rows — unless
  `partial-update.remove-record-on-sequence-group` names the group's sequence field, when a
  `-D` at or above the row's value on it removes the key (`retractWithSequenceGroup`). That is a
  scan with state, not an aggregate: `add` clears `currentDeleteRow` on every record and a
  removal resets the row so the groups start over, so `service/PaimonSequenceGroups.fold` walks
  the key's records in sequence order and the count and the lookup ask it only for the keys
  holding a `-D` (`sequenceGroupRecords`, one CTE over the bucket), taking its last removal and
  the inserts after it in the shape the SQL gives every other engine. `sgd` is the oracle —
  Spark's DELETE takes the upsert path under that option and writes a `-D` carrying the row's
  current `ga`, at or above itself — and `PaimonMergeEngineFixtureTest` holds every snapshot's
  count to what Paimon printed (2, 2, 3, 2, 3, 3) and the removed key's three records at
  snapshot 5 to superseded, retraction, live. **A group versioned by several fields compares as
  a tuple** — field by field in the key's order, a null below every value, two nulls equal, which
  is the generated comparator's order (`ComparatorCodeGenerator`, `nullIsLast = false`) — and the
  option removes on a `-D` whichever of the group's fields it names, since
  `retractWithSequenceGroup` walks the group's fields and removes at the first named one. `sgm`
  is that oracle (`fields.g1,g2.sequence-group`, `g2` named): its counts by snapshot are 3, 3, 3,
  2, 1, 1, 2, and snapshot 4 is the one that carries the null order — a key's second insert holds
  `(1, NULL)` against the row's `(1, 1)`, and only with a null *below* 1 does the `-D` carrying
  `(1, 1)` land at or above it; read the other way the count is 3, which the suite saw when the
  comparison was flipped. **And `DataTableBatchScan` filters `level > 0` for a first-row table or a primary-key
  table with deletion vectors** (`batchScanSkipLevel0`): the writer's forced compaction is
  supposed to have moved every level-0 record up, so a batch read trusts that and never opens
  level 0. `fr` is where trusting it fails — Spark refuses an upsert delete on a first-row table
  and rewrites the file instead, with `writeOnly()`, to level 0, and Paimon's own read of the
  result returned one row where the files hold two; its first snapshot, one append at level 0,
  read as **no rows at all**. `PaimonReadInput.readFiles` applies the same filter, the count
  reports the skipped files and rows, and a looked-up record in one of them is `not read`.
  `PaimonMergeEngineFixtureTest` holds `pu`, `ag` and `fr` to what Paimon printed, snapshot by
  snapshot on `fr`. The file itself says so too: `PaimonDataFileNode.unreadByBatchRead` is set by
  the builder from the snapshot's own schema options, and the `LSM Level` row on the panel and the
  `Level` row in the IDE strip carry the note on a level-0 file of such a table — which on `dv` is
  every append's file *before* the forced compaction moves it up, so a reader looking at the first
  snapshot sees why a batch read of it returned nothing
- **And the Iceberg twin is per data file, over the delete files the scan pairs with it.**
  `total-records` and every `record_count` count rows as written, and a merge-on-read delete
  touches neither; subtracting the delete files' own `record_count` is wrong the moment one is
  dangling. `service/LiveRowCount.kt` takes the snapshot's `RowLookupInput`
  (`SnapshotNode.readInput`, threaded through the same deferred walk and pairing as `liveFiles`
  and `deleteReach`, built by `rowLookupInputOf`) and counts each data file by what reaches it:
  nothing → `record_count`, unopened; a vector alone → less its cardinality, decoded and unopened,
  since a vector's positions are distinct by construction; a positional or an equality delete →
  the file opened once, DuckDB streaming back the positions the positional deletes name for it
  (`file_path` as recorded) or an equality delete's rows match on its columns (`IS NOT DISTINCT
  FROM`, nulls matching nulls as Iceberg compares them), into one bit set with the vector's whole
  positions (`PuffinReader.readDeletionVectorPositions`) — a row two deletes remove is one row
  gone. The pairing carries the sequence rule, so a delete written before the file was is never
  applied to it. `LiveRowCountFixtureTest` holds every fixture with deletes to its script and
  walks `maint` commit by commit — `4, 8, 7, 6, 6, 5, 5, 7, 6, 6`, the two rewrites changing the
  files and not the answer — and requires a table with no delete files to open nothing. The
  snapshot panel's `Live Rows` sits under the totals, drawn at once where the manifest list names
  no delete manifest and behind a click where it does, capped at `MAX_FILES` opened
- **A file index lives in one of two places, and the one beside the data file is the table's.**
  Where a Paimon file index goes is its size against `file-index.in-manifest-threshold` (500
  bytes): larger is `<file>.index` beside the data file, named in the entry's `_EXTRA_FILES`;
  smaller travels in the entry as `_EMBEDDED_FILE_INDEX`. The `fi` fixture has both — a bloom
  filter over a million items is 599 KB and a file, over a hundred is 117 bytes and embedded —
  and the referenced-files walk names the extra files beside their data file, or a scan's index
  is reported as an orphan. The panel's `File Index` row says which, and "none" for a table with
  no `file-index.*` property — and what the index holds, read off its head
- **The file index is decoded, and the scan plan asks it — where Paimon's own read would.**
  `service/PaimonFileIndexReader.kt` reads the container `FileIndexFormat` writes at 1.3.1 (a
  magic, a version, a head naming each column's index types with body offsets measured from the
  container's start, then the bytes) from the `.index` file or the embedded bytes, into
  `PaimonFileIndex` (`model/PaimonFileIndex.kt`), decoded on first use as
  `PaimonDataFileNode.fileIndex`. Only `bloom-filter` is read: a 4-byte hash-function count and
  `BloomFilter64`'s bit set, probed Kirsch–Mitzenmacher-style over one 64-bit hash — and **the
  hash is `FastHash`'s, two functions by type**: xxHash64 with seed 0 over a string's bytes
  (`xxHash64`, written from the published algorithm and held to its vectors) and Thomas Wang's
  64-bit integer hash over anything numeric widened to a long, a date as its epoch day, a time
  as its milliseconds of the day, a float as its bits, and a timestamp of either kind as its
  microseconds since the epoch — its milliseconds at precision 3 and below, which no writer in
  the corpus reaches, so that half is the source's word only. `ft` holds the temporal hashes to
  the plan: three values a column may be held, and `ts = 2024-03-07 00:00:00` inside a file
  whose bound is `…00:00:00.000001` is skipped, which a hash over milliseconds would not see. A
  zone-less literal against a `WITH LOCAL TIME ZONE` column is read at UTC, the convention
  `compareValues` already applies to the bounds. `paimonFastHash` answers null for `BOOLEAN`,
  `DECIMAL` and the nested types, which the writer refuses to index. `applyPaimonFileIndex` (`model/PaimonFileIndexPruning.kt`)
  then marks every `=` the filter rules out as proved — `IN` is a disjunction of them by then —
  and re-folds the verdict; an index the writer left empty is a skip for any equality, as
  `EmptyFileIndexReader` reads it. **When it is asked is the finding, and it is not "always".**
  An append table's scan tests the embedded index as it plans (`AppendOnlyFileStoreScan.filterByStats`)
  and its read opens the `.index` file (`RawFileSplitRead.createFileReader` through
  `FileIndexEvaluator`), so a file the latter rules out is in the plan and yields no row — the
  index was read, the data was not, and the row says `skipped when read, not when planned`. A
  primary-key table's scan tests an embedded index only under deletion vectors
  (`KeyValueFileStore.newScan` passes `fileIndexReadEnabled && deletionVectorsEnabled`), and its
  read consults either index only on a split it reads raw: `paimonRawConvertible` follows
  `MergeTreeSplitGenerator.splitForBatch` — every file when all are above level 0 without `-D`
  rows under deletion vectors, `first-row` or one level; otherwise sections of intersecting key
  ranges (`IntervalPartition`) **packed into `source.split.target-size` splits at
  `source.split.open-file-cost` each**, a split raw only when it holds one file. Packed, not
  sectioned: `fi`'s two level-0 files share no key and still read as one merge split, because two
  small sections fit one 128 MiB split, so `v = 'dog'` reads both and their indexes are never
  opened — the file says `its file index is not consulted` — while `k = 4 AND v = 'dog'` leaves
  one alone, raw, and its embedded filter skips it when read. `fa` is the append twin, written
  for this: bloom filters on `k` and `v` at 1,000 items (a 1,290-byte `.index`) then 100
  (embedded), and a 43-byte value so xxHash64's 32-byte stripe is walked. The oracle is
  `paimon-scan-plans.scala` twice over — the plan's files, and `FileIndexPredicate` over each
  kept file's index with the split's `rawConvertible()` — and `PaimonFileIndexPruningTest` holds
  eleven filters to what a read reads rows from: the plan's files less those a raw read's index
  rules out. Two mutations were run and caught: swapping the hash halves in the probe (a present
  value read as absent), and deciding raw-ness per section rather than per split (`fi`'s files
  skipped where Paimon merges them). The section's headline counts index skips apart from bound
  skips, and states the rule once above the file table where a drawn file carries an index.
  **The `bitmap` index is read too, and it is a dictionary** (`model/PaimonBitmapIndex.kt`): one
  Roaring bitmap per distinct value and one for null, so `=` is answered exactly rather than as a
  possibility, and `<>`, `IS NULL` and `IS NOT NULL` are answered as `BitmapFileIndex.Reader`
  answers them — a `<>` is the value's rows flipped over the row count, empty only when every
  row holds the value, nulls counted among the rows. The v2 layout (the default) is a directory
  of blocks sorted by the type's comparator and read block by block, `BinaryString`'s unsigned
  byte order for a string; an offset below zero is one row, `-1 - row`, written in place of a
  bitmap. A column with several indexes is ruled out by any of them, which is
  `FileIndexPredicate` and-ing their results. `fb` is the fixture — red/green/null, all red, all
  null, one embedded and two `.index` files, `n` under both a bitmap and a bloom filter — and
  its oracle is `FileIndexPredicate` asked for *every* file (`indexAll` in the script), because
  the plan settles most negatives by the statistics first and only `c = 'orange'`, inside file
  1's bounds, is the dictionary's own skip. **Which is where the two formats' file stages were
  found to differ**: a column that is null in every row satisfies no comparison, and both
  `InclusiveMetricsEvaluator.containsNullsOnly` and Paimon's `NullFalseLeafBinaryFunction` skip
  the file for `=`, `<`, `<=`, `>`, `>=` and a prefix — now the shared stage's rule — while for
  `<>` Paimon skips it and Iceberg's `notEq` answers "might match" before it looks, so
  `paimonAllNullNegations` adds Paimon's reading to Paimon's files only, and the shared reason
  says which format does what. **The `bsi` index is read too, and it is the one that answers a
  range** (`model/PaimonBsiIndex.kt`): `BitSliceIndexBitmapFileIndex` at 1.3.1 maps every
  value to a `long` (an integer as itself, a decimal as its unscaled value, a date as its epoch
  day, a time as its milliseconds, a timestamp as `paimonTimestampLong` — the three indexes
  share that one mapping now) and writes two `BitSliceIndexRoaringBitmap`s, one over the
  non-negative values and one over the magnitudes of the negative ones, each a min, a max, an
  existence bitmap and one Roaring bitmap per bit of `value - min`; a comparison outside
  `[min, max]` is settled by the two figures, inside it by O'Neil's walk down the slices. So
  `<`, `<=`, `>`, `>=` are answered per row, `=` and `<>` too (`<>` over the non-null rows,
  where the bitmap index's counts nulls), and `n BETWEEN 4 AND 6` skips a file of -5, 3, 10.
  **Which needs the terms' rows folded across the filter**: `n >= 4` keeps one row and
  `n <= 6` two, neither ruling the file out, and the two are different rows — so
  `applyPaimonFileIndex` folds every term's rows the way `FileIndexPredicate.visit` folds its
  readers' results (`IndexRows`: `Remain`, `Skip` or `Rows`; an `And` meets, an `Or` unites, a
  term the bounds settled is a skip, one no index answered is every row), the bitmap index
  gives rows to the same fold (`PaimonBitmapIndex.rowsMatching`), and a file skipped only by
  the fold carries each term's count and a note saying no term did it alone. `fbs` is the
  fixture — `n INT`, `amt DECIMAL(10,2)`, `d DATE`, `ts TIMESTAMP(6)` under `bsi`; a file of
  -5, 3, 10 and null with its index embedded, a thousand-row file, an all-7 file and an
  all-null file with `.index` files — and `PaimonFileIndexTest` holds the decoder to
  `FileIndexPredicate` over every file for twenty-eight filters (`indexAll` in the script), the
  microsecond gap inside one file's `ts` bounds among them, which a millisecond mapping keeps.
  Flipping the O'Neil bit branch fails three tests. **The `range-bitmap` index is read too,
  and it is the one that orders any type** (`model/PaimonRangeBitmapIndex.kt`): release-1.3.0's
  fourth index (`RangeBitmapFileIndex`) is a dictionary of the column's distinct values in the
  type's order, each with a code by rank, and a bit-sliced index over the codes
  (`BitSliceIndexBitmap`: the existence bitmap and one Roaring bitmap per bit of the code, `gt`
  walked up from the code's lowest clear bit) — so a comparison is an order question put to the
  dictionary and answered per row by the slices, on a string, a float or a boolean the `bsi`
  refuses, and on a decimal (precision 18 or less, unscaled) or a timestamp (precision 6 or less,
  [paimonTimestampLong]) too; `KeyFactory` maps the rest as the bitmap index keys them, which is
  why [PaimonBitmapKeyType] serves both. The dictionary (`ChunkedDictionary`) is a run of
  chunks — the first key of each in a header, the rest in a keys region cut at `chunk-size`
  (16 KB by default; `0b` for a boolean, so every boolean key is a chunk) — searched by first key
  across the chunks and then within one, and a key with no entry comes back as
  `-(the code it would take) - 1`, which is what `>=` and `>` on a literal the column never held
  are answered from; a comparison outside `[min, max]` is settled by the two figures in the
  header before any of it. `frb` is the fixture — `n INT`, `s STRING`, `amt DECIMAL(10,2)`,
  `d DATE`, `ts TIMESTAMP(6)`, `x DOUBLE`, `b BOOLEAN` under `range-bitmap`, `n` cut into
  32-byte chunks and `s` into 64-byte ones so the thousand-row file's dictionaries run to 112
  and 125 chunks; a file of -5, 3, 10, null, 3 with its index embedded, the thousand-row file,
  an all-7 file and a three-row all-null file with `.index` files — and
  `PaimonRangeBitmapIndexTest` holds the decoder to `FileIndexPredicate`'s **rows** over every
  file for seventy filters (`indexRows` in the script prints the result bitmap's cardinality,
  which a dictionary search landing one code off moves where the verdict stands). Swapping
  `gt`'s and/or, starting its walk at bit 0, and an insertion code off by one each fail it. One
  thing the run settled that the source states without meaning to: at cardinality 0 — every
  value null — `RangeBitmap.isNull` answers `bitmapOf(0, rid - 1)`, the first and last row
  rather than the range, so Paimon counts two of the all-null file's three rows as null
  (1.3.0 through 1.4.1); this reads the three, and the test pins the difference. An index the
  writer left empty is read as `EmptyFileIndexReader` reads it now — a skip for `=`, `IN`, every
  comparison and `IS NOT NULL`, a maybe for `<>` and `IS NULL` — where it was a skip for `=` alone
- **A consumer is why an expiry stopped short, and it is one JSON file.** `consumer/consumer-<id>`
  holds `nextSnapshot`, the snapshot a streaming reader will consume next, and
  `expire_snapshots` keeps that snapshot and everything after it — the `cs` fixture asked for
  `retain_max = 1` on three commits and got two snapshots back. `PaimonUnifiedTableModel.consumers`
  reads them, `TableSummary.consumers` lists them (null on Iceberg, empty on a Paimon table with
  no `consumer/`) with whether `snapshot/` still holds the bookmarked snapshot — a reader that
  has fallen behind an expiry is the row that leads — and the referenced-files walk covers the
  whole table directory now that nothing under it is unread.
- **A branch is another line of commits over the same manifests and data, not a nested table.**
  `branch/branch-<name>/` holds its own `snapshot/`, `schema/` and `tag/` and **no `manifest/`**:
  the `br` fixture settled that a commit to a branch writes its manifests into the table's
  `manifest/` and its data file into the same bucket directory main writes to, and only the
  snapshot file lands under `branch/`. That is why `PaimonUnifiedBranch` is read by the same
  `readPaimonBranch` main is — metadata root and table root are one directory for main and two
  for a branch — through the one `PaimonManifestCache`, and why the referenced-files walk has to
  follow branches: before it did, the branch's data file was the table's one "orphan", in the
  direction that gets a file deleted. **Snapshot ids are per branch.** A branch created from a tag
  starts with that snapshot (and the tag) copied verbatim and numbers on from it, so main and
  `dev` both hold a `snapshot-2` that are different commits; the node ids carry the branch
  (`psnap_dev_2`, `pml_dev_2_delta`) and main's stay unqualified, and the copied snapshot hangs
  the *same* manifest node main's does because the cache keyed it by file name. A branch created
  empty has a `schema/` and no `snapshot/` at all, which is its normal state and not a read
  error. On the canvas each branch takes a column of its own through `paimonSnapshotTracks` —
  main in track 0, branches in name order — under the same `spreadSnapshotBranches` shift the
  Iceberg columns use, and `snapshotColumns` names the columns from `columnLabelsOf`: `main` for
  the table's own `snapshot/`, because Paimon records no refs and a directory is the only branch
  fact it has. `TableSummary.branches` is null on Iceberg (refs live on the metadata node) and an
  empty list on a Paimon table with no `branch/`, so the panel says "no branches" only where the
  format keeps them there. The change fingerprint stats every branch's three directories and
  `tag/`, or a branch commit — which touches nothing at the table root — never reloads the table.

### Delta Lake
- Detection: `_delta_log/` holding a commit (`<20 digits>.json`) or a checkpoint, asked **after
  Paimon and before Iceberg** — a UniForm table writes Iceberg metadata beside its log
  (`TableFormatDetector`, `ObjectStorage.globTables` and the desktop fingerprint agree on the order)
- Reader: `DeltaReader` (commit files as JSON lines; checkpoints and sidecars through DuckDB,
  `SELECT to_json(t) FROM read_parquet(?)`, so one decoder, `parseDeltaAction`, reads both)
- Model: `DeltaUnifiedTableModel` → `DeltaGraphBuilder` → `GraphLayoutService`; the spec is
  `PROTOCOL.md` at `branch-3.2` of delta-io/delta, and `docs/delta-design.md` maps its concepts onto
  this app's
- **A version is replayed, the Paimon shape, from the newest complete checkpoint at or below it.**
  `stateAt(version)` applies the protocol's reconciliation: the latest protocol and metadata, the
  latest `txn` per application and `domainMetadata` per domain, and of the file actions the newest
  reference to each **logical file** — `DeltaFileKey`, the path with the deletion vector's
  `uniqueId` — an `add` live, a `remove` a tombstone. A `DELETE` under vectors writes `remove(path,
  old vector)` and `add(path, new vector)`, so one path is two logical files in turn (`ddv`). A
  version whose commit is gone and that no checkpoint covers is `DeltaVersionUnavailable` — a state
  the log's retention defines, the expired-snapshot rule. `stateFromCommits` replays ignoring every
  checkpoint, which is what a checkpoint is checked against; `DeltaGraphFixtureTest` holds every
  fixture's checkpoints to it, and dropping the metadata action from a checkpoint's read fails it
- **A file action is drawn under the commit that wrote it and nowhere else.** The log records
  change, not state, so drawing each live file under every version holding it would draw the table
  once per commit; a version node carries its replayed state deferred, which the comparison, the
  panels and `liveFiles()` read. A `DeltaFileNode` says whether its logical file is live now and,
  when not, whether its path still is — re-added under another vector (`superseded`) — or removed
- **`operationMetrics` are held to the commit's actions by the rules delta-spark 3.2.1 was seen to
  follow, not a document** (`deltaCommitTallies`): a path removed and re-added under another vector
  is neither a removed nor an added file, except that an `UPDATE`'s `numRemovedFiles` counts every
  remove (`ddv` recorded 1 file and 0 bytes removed for a vector swap); the vector counts are adds
  and removes carrying one; `numDeletedRows` under vectors is the cardinality the vectors gained.
  **An `UPDATE`'s `numRemovedBytes` counts its change files too**: `UpdateCommand` splits its
  rewrite's actions into the adds and the rest, and an `AddCDCFile` lands in the rest — `dcdf`'s
  update records 1,663, the rewritten file's 660 and the cdc file's 1,003, and under vectors
  (`dcdfdv`) the cdc file's alone. `numFiles`, `numOutputRows` and `numOutputBytes` are the adds of
  a path the commit did not remove, so a `MERGE` that re-adds a file under a new vector records
  `numOutputRows` 2 where its adds hold 5 (`dcdfdv`). A `MERGE`'s `numTarget*` figures follow the
  same rules; a `RESTORE`'s `numRestoredFiles` / `restoredFilesSize` are its adds, its
  `numRemovedFiles` / `removedFilesSize` its removes, and `numOfFilesAfterRestore` /
  `tableSizeAfterRestore` the state after it (`drs`: 1, 657, 1, 657, 2, 1,314); an `OPTIMIZE`'s
  `minFileSize` / `maxFileSize` are over its adds, and **its `numDeletionVectorsRemoved` counts
  the vectors on every file it considered, not on the ones it removed** — the compaction
  candidates, bins of one included, or every live file under `ZORDER BY` and clustering, cubes
  left out included (`OptimizeTableCommand` takes it from `filesToProcess`) — so it is counted
  from the plan the commit ran (`planOptimizeBefore`), and only where that plan removes exactly
  the commit's files, since a session's options are not recorded: `dcl`'s v11 recorded 1 and
  removed no vector. `numDeletionVectorRowsRemoved` and `numDeletionVectorBytesRemoved` are
  computed by the run and never reach the commit (`DeltaOperations` keeps neither).
  Every fixture commit agrees; planting a byte count is named; reverting the `UPDATE` rule fails `ddv`
  and `dcdf`, counting every add as output fails `dcdfdv`
- **`_last_checkpoint` of a V2 checkpoint names the top-level file and its sidecars, and both are
  checked.** `sizeInBytes` is the top-level file *and* its sidecars together (`dv2`: 765 + 9,865 =
  10,630), and `v2Checkpoint` carries the file's path, size and modification time, its
  non-file actions (protocol, metadata, `checkpointMetadata`: 3) and each sidecar with its size;
  `lastCheckpointTallies` puts every one of them beside the files. A multi-part checkpoint (`dmp`,
  `checkpoint.partSize = 2`) is two Parquet parts read as one, and a V2 one (`dv2`,
  `delta.checkpointPolicy = v2`) a UUID-named JSON file whose adds are all in the sidecar under
  `_delta_log/_sidecars/`. **A checkpoint whose commits the log has cleaned up is not compared**:
  `dlc`'s cleanup after the checkpoint at 6 deleted commits 0–4 and the checkpoints at 2 and 4
  (their files were dated 2020, past `delta.logRetentionDuration`), so version 5 is
  `DeltaVersionUnavailable` — no checkpoint under it — and the checkpoint at 6 has no replay to
  stand against; `DeltaCheckpointCheck.fromCommits` is false and `DeltaGraphFixtureTest` requires
  it false exactly where a commit at or below the checkpoint is gone. `dlcb` is the table copied
  before the last two inserts, everything on disk
- **Column mapping needs nothing of its own**, because `deltaReadSchema` already places a field
  by physical name and id. In `name` mode a file's columns are `col-<uuid>`, a partition directory
  is named by the column's physical name, and `add.stats` and `partitionValues` are keyed by it;
  in `id` mode the Parquet field ids are the schema's `delta.columnMapping.id`. `dcm` and `dcmid`
  are one script in the two modes — `v` renamed to `label`, `addr.city` to `addr.town`, a column
  dropped, `w` added, the partition column `p` renamed to `part` — and `DeltaPhase3FixtureTest`
  holds the lookup on each renamed name and `w IS NULL` to the script's output in both
- **The change data feed is read the way `CDCReader.changesToDF` builds it at 3.2.1**
  (`model/DeltaChangeFeed.kt`, `service/DeltaChangeFeedTrace.kt`, `TableNode.deltaChangeFeed`
  where the current metadata enables it). A commit that wrote `cdc` actions is read from those
  files alone, each row with its own `_change_type`; any other commit from its file actions with
  `dataChange` — an added file's rows as `insert` and a removed file's as `delete`, each less the
  rows its own vector marks, and a path removed and added back under another vector as the rows the
  new vector marks and the old did not (`delete`), the reverse (`insert`). A `MERGE` recording no
  row inserted, updated or deleted is skipped. The range runs back from the newest version while
  the feed is on and the version can be rebuilt. Two things the runs settled: **with the feed on, a
  `DELETE` by a data column rewrites the file and writes a cdc file even when no row survives** —
  only a predicate on partition columns alone removes whole files without one, which is why
  `dcdf`'s delete is `WHERE p = 'y'` — and **a `DELETE` under vectors writes no cdc file**, its
  feed read from the vector (`dcdfdv`). The records are the lookup's `Changelog` type (renamed
  from `PaimonChangelog`, with `label` for the `_change_type` and `unit` for `version`), so the
  table panel's lookup draws a `Change Data Feed` stage where Paimon draws `Changelog`.
  `DeltaChangeFeedFixtureTest` holds `dcdf` and `dcdfdv` whole and filtered to `table_changes` as
  the scripts printed it
- **A row's history walks the versions the log can rebuild, under the newest schema.**
  `rowHistoryInputs()` is every version from the earliest `stateAt` answers, newest first, capped
  at `MAX_HISTORY_SNAPSHOTS`, each read with `readInputAt(v, newest)` — the question is asked in
  the current names, so a column renamed at version 2 (`dcm`'s `label`) is one column at every
  step. `RowHistoryInputs` carries its `unit` and `line` (`version`, `in the log`) for the panel.
  `ddv`'s 1001 is appeared at 2 and changed at 5, its 2 appeared at 1 and gone at 3
- **A `DELETE` whose predicate matches every row of a file leaves an empty Parquet file on disk**:
  delta-spark 3.2.1 rewrites the file all the same, writes a 376-byte file with no rows, and
  commits only the remove. `drs`, `dv2`, `dvac` and `dopt` hold one each, and
  `DeltaGraphFixtureTest.ENGINE_ORPHANS` names them — the orphan walk is right to report them, and
  `dvaca`'s `VACUUM` deleted it
- **A deletion vector's stored bytes are Iceberg's Puffin blob** — big-endian size, `D1 D3 39 64`,
  portable 64-bit Roaring, big-endian CRC-32 — read at `offset` (1 when absent, after the file's
  version byte) for `4 + sizeInBytes + 4` bytes by `PuffinReader.readDeletionVector`. A `u` vector
  is `deletion_vector_<uuid>.bin` under the table, the UUID Z85-encoded in the last 20 characters
  after an optional directory prefix; `p` is a path; `ddv` puts both of a `DELETE`'s vectors in one
  `.bin` at offsets 1 and 43. **`i` is inline**: the log's Z85 text holds the magic and bitmap
  alone, padded to four bytes, so `deltaInlineVectorBlob` cuts it to `sizeInBytes` and frames it
  as a stored vector is, the CRC computed — one decoder for both. The lookup's delete file carries
  the text (`LookupDeleteFile.inlineVector`) and `RowLookup.readVector` / `.readVectorPositions`
  are the one reading the lookup, the live count and the history share. delta-spark 3.2.1 writes
  no inline vector from SQL, so `dinl` commits two through its own classes (`dinl.scala`:
  `RoaringBitmapArray` in the portable format, `DeletionVectorDescriptor.inlineInLog`,
  `AddFile.removeRows`, a `Manual Update` commit), and its reads after them are the oracle;
  `DeltaInlineVectorFixtureTest` holds the lookup, the count, the history and the row cards to
  them. **`PROTOCOL.md`'s own inline example is not one**: its bytes are the Native layout written
  big-endian (`64 39 D3 D0`, a count, a size), and delta-spark's little-endian
  `RoaringBitmapArray.readFrom` refuses it — `Unexpected RoaringBitmapArray magic number
  -791463580`, run in `dinl-protocol-example.scala` — as the decoder here does
- **A Delta writer does not put a partition column into the file**, so a row card is given the
  partition values from the log beside the file's own columns (`dpart`); a null partition is JSON
  null in the log and prints `null`
- **A Delta version is read through the Iceberg read path, not a second one** (`model/DeltaRead.kt`).
  `readInputAt(version)` is a `RowLookupInput`: each live `add` a `LookupDataFile`, its vector a
  `DELETION_VECTOR` delete file paired with it alone (`DeleteReach.reaches` = its path), so
  `RowLookup`, `LiveRowCount` and the version panel's lookup run unchanged. The schema becomes an
  `IcebergSchemaModel` with a `NameMapping` (`deltaReadSchema`): ids from
  `delta.columnMapping.id` where written, assigned otherwise, and the mapping names each field by
  physical and display name. **A partition column is not in a Delta file**, so
  `LookupDataFile.constants` carries the `add`'s partition values and the projection reads a field
  the file lacks from there (`withConstants`) — a null value as no default at all, since `JsonNull`
  prints as the text `null` and `region IS NULL` then found nothing on `dpart` until it was
  fixed. `DeltaReadFixtureTest` holds `ddv`'s count at every version (`0, 1000, 1003, 1001, 1000,
  1000`, no data file opened) and its fates to the script, `dpart`'s partition filters, and
  `dplain` as of version 3
- **Pruning bridges `add.stats` into `ColumnStats`** (`deltaColumnStats`, carried on the
  `DeltaFileNode`): each leaf by the id `deltaReadSchema` gave it, stats walked by physical name,
  `numRecords` as the value count, a partition column exact — its value as both bounds, or every
  row null. The file stage runs over the live adds only, the current version's scan. Sound under
  `tightBounds = false`, whose bounds only widen. The test holds the lookup with pruning to the
  lookup without it on `dplain`, the direction that loses rows; a null partition's null count
  set to 0 fails `region IS NULL`
- **`VACUUM` is planned from the listing, the state and the retention, the way `VacuumCommand.gc`
  decides it at 3.2.1** (`model/DeltaVacuumPlan.kt`). The cutoff is `now - RETAIN`, else
  `now - delta.deletedFileRetentionDuration` (a week; `deltaIntervalMs` reads the property as
  `parseCalendarInterval` does, a month refused); a `RETAIN` below the table's is refused while
  `spark.databricks.delta.retentionDurationCheck.enabled` is on, and planned as if it were off.
  What keeps a file is the latest state: a live `add`, a tombstone the state still holds whose
  `deletionTimestamp` is not before the cutoff, and each one's directories and relative (`u`)
  vector. A `cdc` action is never in the state, so a change data file goes once it is old. The
  listing skips `DeltaTableUtils.isHiddenDirectory`'s names — `metadata`, and a name starting `_`
  or `.` other than `_delta_index`, `_change_data` and `<partition column>=` — and a directory is
  a candidate only when no old file lies under it, deleted non-recursively, so a partition
  directory emptied by one call goes on the next. **The hidden `.crc` beside a data file goes with
  it** on a local or HDFS table — Hadoop's checksum filesystem deletes it, which is why `dvaca`
  lost both although the listing never sees one. `DeltaVacuumPlanFixtureTest` holds the plan from
  `dvac` under `RETAIN 0` to exactly the six files `dvaca` lacks and to `VACUUM START`'s
  `numFilesToDelete 6` / `sizeOfDataToDelete 3661` and `VACUUM END`'s `numDeletedFiles` and
  `numVacuumedDirectories`, and no fixture's live file or vector to ever be planned; keeping every
  tombstone and dropping a live file's vector each fail it
- **`OPTIMIZE` is planned from the latest state** (`model/DeltaOptimizePlan.kt`,
  `OptimizeExecutor` at 3.2.1): a live file under `optimize.minFileSize` (1 GiB), or whose vector
  marks more than `optimize.maxDeletedRowsRatio` (5%) of its `numRecords`, or with a vector and no
  `numRecords`, is a candidate; candidates are grouped by partition values, sorted by size, and
  packed greedily into `optimize.maxFileSize` bins, and **only a bin of two or more is rewritten** —
  a lone small file stays, its vector with it. `dopt`'s plan is the four files `dvac`'s `OPTIMIZE`
  removed, with its `numRemovedFiles`, `numRemovedBytes` and `numAddedFiles`; the packing rules are
  pinned on built inputs. **`ZORDER BY` takes every live file**, one bin per partition, and
  rewrites every bin — a lone file too, so a second run rewrites all the first wrote — into
  `max(1, bytes / optimize.maxFileSize)` range partitions, one file each that holds a row: one
  under the default size, at most that many above it (`dzo`'s v10 under 300 bytes asked for three
  and two and wrote three and one). It is refused on a table with the `clustering` feature, on a
  partition column, on a column not in the data schema, and on columns outside the statistics
  schema (`deltaStatsColumnPaths`: the data schema without partition columns, narrowed to
  `delta.dataSkippingStatsColumns` or the first `delta.dataSkippingNumIndexedCols` leaves).
  **A clustered table's bare `OPTIMIZE` clusters** (`OptimizeTableStrategy.getMode`: the
  `clustering` feature and a column in the `delta.clustering` domain, whose physical name parts
  are resolved to logical names): the live files sorted by `ZCUBE_ID`, unclustered first; left
  out are another provider's files, a cube whose `ZCUBE_ZORDER_BY` is not the table's columns —
  so after `ALTER TABLE … CLUSTER BY` the old cubes stay — a cube of 100 GiB or more by logical
  size (the bytes scaled by the rows its vectors leave), and a lone remaining cube where no
  unclustered file is left; the rest are packed into new cubes of up to 150 GiB, every one
  rewritten, a lone file too, each output tagged with a new `ZCUBE_ID`, `ZCUBE_ZORDER_BY` and
  `clusteringProvider` `liquid`. A plain `INSERT` clusters nothing. The oracles are the logs:
  `DeltaOptimizeModesFixtureTest` plans every `OPTIMIZE` commit of `dzo` (four `ZORDER BY`) and
  `dcl` (three clustering runs) at the version before it and requires its removes, bytes, file
  count and vector count, and plans nothing where `dcl`'s two runs wrote no commit; turning off
  the columns rule or the lone-cube rule each fails a run. The desktop section plans the bare
  call and, under two fields, the call with a `WHERE`, a `ZORDER BY`, or both; `icelens plan
  <table> optimize --where "p = 'x'" --zorder a,b` is the same. **`WHERE` narrows every mode to
  the partitions it matches** before any rule runs (`txn.filterFiles(partitionPredicate)`), so a
  vector outside it is not counted either (`dow`'s v10 recorded 0 beside a vector in `p = 'y'`).
  It may name partition columns only, the resolver ignoring case — `Predicate references
  non-partition column 'a'. Only the partition columns may be referenced: [p, d]` — and a table
  with the `clustering` feature refuses any `WHERE` before its `ZORDER BY`. Each column is the
  partition value cast to its type, so the predicate is exact over a file's partition, not a
  bound: `deltaFilesMatching` evaluates it through `ScanFilter.holds`, which reads a comparison
  with a null as false only after `pushNegation` — the one order in which that equals SQL's
  three-valued answer, and `dow`'s `p <> 'x'` leaving its null partition out is the run that
  says so (plain negation fails three tests). A literal the type cannot read is Spark's cast to
  null, false both ways. The clause is read by `parseScanFilter(text, sparkLiterals = true)`: a
  typed `DATE '…'` is its text, and an unquoted value other than a number or a boolean is refused
  where it is typed, since Spark reads `x` as a column and `2024-03-05` as arithmetic. **A commit
  records the predicate as Catalyst's `toString`, not SQL** — `('p = x)`, `NOT ('p = x)`,
  `(NOT 'p LIKE %y OR isnull('p))`: a column is `'p`, a literal loses its quotes, `<>` is a `NOT`,
  and a `LIKE` or `IN` prints no parentheses of its own — so `parseCatalystPredicate` reads that
  back for `planOptimizeBefore`, and a text holding a value it cannot delimit (a space, a
  parenthesis, a comma) is not compared rather than guessed at. `DeltaOptimizeWhereFixtureTest`
  holds `dow`'s four commits and two empty runs to the plans
- **The log cleanup a checkpoint runs is planned from `MetadataCleanup.cleanUpExpiredLogs`**
  (`model/DeltaLogCleanupPlan.kt`): every commit and checkpoint file below the checkpoint
  `_last_checkpoint` names, modified at or before `now - delta.logRetentionDuration` (30 days)
  **truncated to UTC midnight**, under `delta.enableExpiredLogCleanup`. **Times are made increasing
  first** (`BufferingLogDeletionIterator`): a file not after the one before it at a higher version
  is read as a millisecond after it, and a run of such files goes or stays with its **last** — and
  a checkpoint and the commit of its version are never compared, so a run ends between them.
  A V2 table's run also deletes the unreferenced sidecars older than the cutoff and first writes a
  classic checkpoint for old readers. A file's modification time survives neither the copy into
  the repository nor a checkout, so the planner takes the times as a function:
  `DeltaLogCleanupPlanFixtureTest` gives `dlcb`'s versions 0–4 the time the script's `touch` set
  and holds the cleanup after the checkpoint at 6 to exactly the seven files `dlc` lacks, and pins
  the run rule, including the same-version break, on times it chooses. The panel and the summary
  plan the **next** checkpoint's run (`nextCheckpointVersion`, the next multiple of
  `delta.checkpointInterval`)
- The three ride `TableNode.maintenance` as `DeltaMaintenanceInput`, the model itself, and
  `maintenanceSummary` gives Delta its own three lines in place of the orphan one — `VACUUM` from
  a plan the caller ran (`vacuumPlan`), `not walked` until then. The table panel draws `Optimize`,
  `Log Cleanup` and `Vacuum` under `Maintenance`, the last behind a listing; the sections read the
  panel clock **once** (`LocalExpiryClock` answers the current time on every call, and a plan
  keyed on it would be planned again every frame)
- **Row tracking puts `_row_id` and `_row_commit_version` on every sampled row**
  (`model/DeltaRowTracking.kt`): the materialised column's value where the file holds one, else
  the add's `baseRowId` plus the row's position and its `defaultRowCommitVersion`. A rewrite gives
  the new file a fresh base and keeps each row's own id in the column named by
  `delta.rowTracking.materializedRowIdColumnName` — `drt`'s `UPDATE` put rows 0..2 in a file
  based at 5 — so reading the base alone would renumber every rewritten row. The materialised
  columns are dropped from the card, their value now under the name `_metadata.row_id` gives it.
  `rowIdHighWaterMark`, in the `delta.rowTracking` domain, is held per commit to the mark before
  it and the last id of each file the commit added (`deltaRowIdTallies`, beside the metric
  tallies): 2, 4, 7 on `drt`. `DeltaRowTrackingFixtureTest` holds every live row to Spark's
  printed row id and commit version, and plants a mark one short
- **UniForm is read as the Iceberg table it writes, and held to the log it was converted from**
  (`model/DeltaUniForm.kt`). delta-iceberg 3.2.1 converts each commit into Iceberg metadata under
  the table's `metadata/` — `<n>-<uuid>.metadata.json`, no version hint, format version 1, and the
  log's own Parquet files — and records the Delta version each metadata version converted as its
  `delta-version` **property**; no snapshot summary carries one. `DeltaUnifiedTableModel.icebergExport`
  is that directory read by the Iceberg reader, the orphan walk counts its files as referenced (every
  one was a false orphan before), `metadata` is a name VACUUM never lists, and `uniFormCheck` puts
  the newest metadata's `delta-version` beside the latest version (**behind** is the conversion's
  lag, said and not a finding) and its current snapshot's files beside the Delta state at that
  version (a file on one side only is a finding under `UNIFORM`). The table panel's `UniForm`
  section and the IDE's `Iceberg export` row carry it behind a read. `DeltaUniFormFixtureTest`
  holds `duni` to the script's rows through both readers — the Iceberg one placing the
  column-mapped files by field id — every metadata version to the files of its `delta-version`,
  and a copy with the newest metadata deleted (behind) and one with its `delta-version` moved
  (differs). Two things producing `duni` settled: **the converter commits through the Hive
  metastore under a lock**, and spark-sql's embedded Derby has no transaction tables until Hive's
  `TxnDbUtil.prepDb` creates them — the script runs it from a `spark-shell` first; and **the
  Iceberg shaded into delta-iceberg 3.2.1 predates the no-lock commit** (`iceberg-core-c1872d0`, no
  `NoLock`), so `iceberg.engine.hive.lock-enabled = false` changes nothing
- **In-commit timestamps are checked to rise** (`inCommitTimestampChecks`, under
  `COMMIT_SUMMARY` in the integrity report): from `delta.inCommitTimestampEnablementVersion`, or
  version 0 where the feature was on from the `CREATE`, each commit's `inCommitTimestamp` must be
  above the previous one's, since a time travel by timestamp searches the versions by it. 3.2.1
  spells both properties with `-preview` (`drt`), and both spellings are read
- Not yet read (the `TODO.md` Delta section): a vector in the Native layout, which delta-spark
  3.2.1 reads and writes for no vector

### Extending for new table formats
All format-specific models implement the `FormatTableModel` sealed interface.
The `sealed` keyword ensures the compiler flags every `when` that needs a new case.

1. Add enum value to `TableFormat` and detection to `TableFormatDetector`
2. Create `@Serializable` schema data classes (e.g., `DeltaSchema.kt`)
3. Create reader (reuse `AvroReader.readAvro<T>()` for Avro files)
4. Create unified model implementing `FormatTableModel` (`*UnifiedModel.kt`)
5. Create graph builder returning `GraphBuildResult` (`*GraphBuilder.kt`)
6. Add `when` case in `GraphLayoutService.layoutGraph()` (single dispatch point)
7. Add `when` case in `AppState.loadTableModel()` (single dispatch point)
8. Add `GraphNode` subtypes to `GraphTypes.kt`, and give each one an `AggregationKind` in
   `aggregationKind()` — a node type with no kind is never aggregated, which is right for errors
   and wrong for anything that fans out
9. Add node rendering to `NodeComponents.kt`, and a panel in the `*NodePanels.kt` file for its format, dispatched from `NodeDetailsContent`
10. Add post-processing comparators to `GraphLayoutService.enforceChronologicalVerticalOrder()`
11. Add alignment/overlap layers to `alignParentsWithChildren()` / `preventOverlaps()`
12. Add format badge to `Sidebar.kt`

Steps 1-7 are clean single-point changes. Steps 8-12 require adding `when` cases (compiler-enforced via sealed types).

## The app icon

`tools/icon/GenerateIcon.java` draws the mark and writes `desktop/src/main/resources/icon/`:
seven PNG sizes, plus `icon.icns` and `icon.ico`. Run it from the repo root
(`java tools/icon/GenerateIcon.java desktop/src/main/resources/icon`) after changing the drawing;
**the outputs are committed**, because a packaging step that draws its own icon is a step that can
fail on a machine nobody has tested it on. Both containers are written by hand rather than by
`iconutil` or an image library — each is a header plus one typed chunk per size, and `iconutil`
exists only on macOS, which would leave the Windows icon regenerable on a Mac and nowhere else.
`build.gradle.kts` points each platform at its own container; `Main.kt` sets the *running* window's
icon separately, because jpackage stamps the bundle and a `Window` with no icon falls back to the
toolkit's default duke. Every dimension in the drawing is a fraction of the canvas, so 16px and
1024px are the same drawing rather than two that resemble each other.

## Related documentation

- `docs/ARCHITECTURE.md` — layer diagram, data flow, threading model, extension points
- `TODO.md` — bugs, feature ideas, infrastructure tasks
- `CHANGELOG.md` — version history
- `REVIEW.md` — current code-review backlog with status per finding
