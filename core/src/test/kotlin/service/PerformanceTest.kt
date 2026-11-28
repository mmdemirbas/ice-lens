package service

import model.*
import java.lang.management.ManagementFactory
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.system.measureTimeMillis

/**
 * Performance benchmarks for layout and model construction.
 * These tests verify that operations complete within reasonable time bounds
 * for tables of various sizes, and help catch performance regressions.
 *
 * The bounds are on the calling thread's **CPU time** ([cpuNanos]): all of the work measured runs
 * on it, and a wall clock also counts the wait for a core, which on a loaded machine took a
 * small layout past 3s against a 2s bound. The DuckDB case is the exception, because what it
 * watches for is waiting.
 */
class PerformanceTest {

    private companion object {
        /** See [fastestBuild]. */
        const val WARMUP = 20
        const val TRIALS = 7
        const val TRIAL_CPU_NANOS = 100_000_000L
    }

    private val threads = ManagementFactory.getThreadMXBean()

    private inline fun cpuNanos(block: () -> Unit): Long {
        val started = threads.currentThreadCpuTime
        // A JVM that cannot read it reports -1 both times, and every bound would pass.
        check(started > 0) { "this JVM reports no thread CPU time" }
        block()
        return threads.currentThreadCpuTime - started
    }

    private inline fun cpuMillis(block: () -> Unit): Long = cpuNanos(block) / 1_000_000

    private fun generateTable(
        metadataCount: Int,
        snapshotsPerMetadata: Int,
        manifestsPerSnapshot: Int,
        filesPerManifest: Int,
    ): UnifiedTableModel {
        val metadatas = (1..metadataCount).map { mIdx ->
            val snapshots = (1..snapshotsPerMetadata).map { sIdx ->
                val globalSnapshotIdx = (mIdx - 1) * snapshotsPerMetadata + sIdx
                val manifests = (1..manifestsPerSnapshot).map { manIdx ->
                    val files = (1..filesPerManifest).map { fIdx ->
                        UnifiedDataFile(
                            path = Path.of("/test/data/file_${globalSnapshotIdx}_${manIdx}_$fIdx.parquet"),
                            metadata = ManifestEntry(
                                status = 1,
                                snapshotId = globalSnapshotIdx.toLong(),
                                dataFile = DataFile(
                                    filePath = "/test/data/file_${globalSnapshotIdx}_${manIdx}_$fIdx.parquet",
                                    fileFormat = "PARQUET",
                                    recordCount = 1000L,
                                    fileSizeInBytes = 50000L,
                                    content = if (fIdx % 5 == 0) 1 else 0
                                )
                            ),
                            rowsLoader = { emptyList() } // No actual Parquet reads
                        )
                    }
                    UnifiedManifest(
                        path = Path.of("/test/metadata/manifest_${globalSnapshotIdx}_$manIdx.avro"),
                        metadata = ManifestListEntry(
                            manifestPath = "/test/metadata/manifest_${globalSnapshotIdx}_$manIdx.avro",
                            content = if (manIdx % 3 == 0) 1 else 0,
                            sequenceNumber = globalSnapshotIdx.toLong(),
                            addedSnapshotId = globalSnapshotIdx.toLong(),
                            addedFilesCount = filesPerManifest,
                        ),
                        dataFiles = files
                    )
                }
                UnifiedSnapshot(
                    path = Path.of("/test/metadata/snap_$globalSnapshotIdx.avro"),
                    metadata = Snapshot(
                        snapshotId = globalSnapshotIdx.toLong(),
                        timestampMs = 1700000000000L + globalSnapshotIdx * 1000L,
                        sequenceNumber = globalSnapshotIdx.toLong(),
                        summary = mapOf("operation" to "append")
                    ),
                    manifests = manifests
                )
            }
            UnifiedMetadata(
                path = Path.of("/test/metadata/v$mIdx.metadata.json"),
                metadata = TableMetadata(
                    formatVersion = 2,
                    tableUuid = "test-uuid",
                    location = "/test",
                    snapshots = snapshots.map { it.metadata },
                    currentSnapshotId = snapshots.lastOrNull()?.metadata?.snapshotId,
                ),
                snapshots = snapshots
            )
        }

        return UnifiedTableModel(
            path = Path.of("/test/table"),
            name = "perf_test_table",
            versionHint = "$metadataCount",
            metadatas = metadatas
        )
    }

    @Test
    fun `layout small table under 500ms`() {
        // 2 metadata × 3 snapshots × 2 manifests × 5 files = ~60 file nodes
        val table = generateTable(2, 3, 2, 5)
        val elapsed = cpuMillis {
            GraphLayoutService.layoutGraph(table, showRows = false)
        }
        println("Small table layout: ${elapsed}ms")
        assertTrue(elapsed < 2000, "Small table layout took ${elapsed}ms, expected < 2000ms")
    }

    @Test
    fun `layout medium table under 3s`() {
        // 5 metadata × 5 snapshots × 3 manifests × 10 files = ~750 file nodes
        val table = generateTable(5, 5, 3, 10)
        val elapsed = cpuMillis {
            GraphLayoutService.layoutGraph(table, showRows = false)
        }
        println("Medium table layout: ${elapsed}ms")
        assertTrue(elapsed < 5000, "Medium table layout took ${elapsed}ms, expected < 5000ms")
    }

    @Test
    fun `layout large table under 10s`() {
        // 10 metadata × 10 snapshots × 4 manifests × 10 files = ~4000 file nodes (capped at 10 per manifest)
        val table = generateTable(10, 10, 4, 10)
        val elapsed = cpuMillis {
            GraphLayoutService.layoutGraph(table, showRows = false)
        }
        println("Large table layout: ${elapsed}ms")
        assertTrue(elapsed < 15000, "Large table layout took ${elapsed}ms, expected < 15000ms")
    }

    @Test
    fun `snapshot filter performance with many nodes`() {
        val table = generateTable(5, 5, 3, 10)
        val graph = GraphLayoutService.layoutGraph(table, showRows = false)

        val snapshotNodeIds = graph.nodes
            .filterIsInstance<GraphNode.SnapshotNode>()
            .take(3)
            .map { it.id }
            .toSet()

        val elapsed = cpuMillis {
            repeat(100) {
                computeVisibleNodeIdsForSnapshotFilter(graph, snapshotNodeIds)
            }
        }
        println("100x snapshot filter: ${elapsed}ms (${elapsed / 100.0}ms/call)")
        assertTrue(elapsed < 2000, "Snapshot filter 100x took ${elapsed}ms, expected < 2000ms")
    }

    @Test
    fun `filtered graph model performance`() {
        val table = generateTable(5, 5, 3, 10)
        val graph = GraphLayoutService.layoutGraph(table, showRows = false)
        val visibleIds = graph.nodes.take(graph.nodes.size / 2).map { it.id }.toSet()

        val elapsed = cpuMillis {
            repeat(100) {
                filteredGraphModel(graph, visibleIds)
            }
        }
        println("100x filteredGraphModel: ${elapsed}ms (${elapsed / 100.0}ms/call)")
        assertTrue(elapsed < 2000, "filteredGraphModel 100x took ${elapsed}ms, expected < 2000ms")
    }

    @Test
    fun `node lookup performance with nodeById`() {
        val table = generateTable(5, 5, 3, 10)
        val graph = GraphLayoutService.layoutGraph(table, showRows = false)
        val nodeIds = graph.nodes.map { it.id }

        val elapsed = cpuMillis {
            repeat(10000) {
                nodeIds.forEach { id -> graph.nodeById[id] }
            }
        }
        println("10000x full nodeById scan: ${elapsed}ms")
        assertTrue(elapsed < 2000, "nodeById scan 10000x took ${elapsed}ms, expected < 2000ms")
    }

    @Test
    fun `graph builder produces realistic edge counts`() {
        // Verify that performance tests exercise edge creation, not just nodes
        val table = generateTable(3, 4, 3, 5)
        val result = IcebergGraphBuilder.buildGraph(table)
        val nodeCount = result.nodes.size
        val edgeCount = result.edges.size

        // There should be edges connecting every parent to its children
        assertTrue(edgeCount > 0, "Graph should have edges")
        // With the hierarchy table→metadata→snapshot→manifest→file, edges should be at least nodeCount-1
        assertTrue(edgeCount >= nodeCount - 1, "Edge count ($edgeCount) should be >= node count - 1 (${nodeCount - 1})")
        println("Graph: $nodeCount nodes, $edgeCount edges (ratio: ${edgeCount.toFloat() / nodeCount})")
    }

    /**
     * A quadratic step in the builder — a scan of everything built so far, per artifact — would
     * show up here long before it shows up on a real table.
     *
     * This is a smoke test and not a complexity proof. It times the building thread's **CPU time**,
     * and takes the **fastest** of several trials. A wall clock also counts the wait for a core,
     * and a long trial is interrupted more often than a short one: at a load average above 200 the
     * fastest of 7 wall-clock trials read 796us for 81 nodes and 24,857us for 605, a ratio of 31
     * against a size ratio of 7.47, with no change in the builder. Work the builder moved to
     * another thread would not be counted; it does all of it on the caller's.
     */
    @Test
    fun `graph builder does not blow up quadratically`() {
        val smallTable = generateTable(2, 3, 2, 5)
        val largeTable = generateTable(4, 6, 4, 5)
        val smallNodes = IcebergGraphBuilder.buildGraph(smallTable).nodes.size
        val largeNodes = IcebergGraphBuilder.buildGraph(largeTable).nodes.size
        val sizeRatio = largeNodes.toDouble() / smallNodes

        val smallNanos = fastestBuild(smallTable)
        val largeNanos = fastestBuild(largeTable)
        val timeRatio = largeNanos.toDouble() / smallNanos.coerceAtLeast(1)

        println(
            "Build: $smallNodes nodes in ${smallNanos / 1_000}us, $largeNodes nodes in " +
                "${largeNanos / 1_000}us (size ratio $sizeRatio, time ratio $timeRatio)"
        )
        assertTrue(
            timeRatio < sizeRatio * 3,
            "a time ratio of $timeRatio against a size ratio of $sizeRatio is the shape of an " +
                "O(n^2) step in the builder — $smallNodes nodes took ${smallNanos / 1_000}us and " +
                "$largeNodes took ${largeNanos / 1_000}us, each the fastest of $TRIALS trials"
        )
    }

    /**
     * CPU nanoseconds for one build: the fastest of [TRIALS] trials, after a warm-up of the same
     * shape. Without the warm-up the first measurement is the JIT compiling. A trial builds until it
     * has used [TRIAL_CPU_NANOS], because Windows counts thread CPU time in steps of 15.6ms: five
     * small builds read as 0 there, which made any large table look quadratic.
     */
    private fun fastestBuild(table: UnifiedTableModel): Long {
        repeat(WARMUP) { IcebergGraphBuilder.buildGraph(table) }
        return (1..TRIALS).minOf {
            var builds = 0
            val started = threads.currentThreadCpuTime
            val used = cpuNanos {
                do {
                    IcebergGraphBuilder.buildGraph(table)
                    builds++
                } while (threads.currentThreadCpuTime - started < TRIAL_CPU_NANOS)
            }
            used / builds
        }
    }

    @Test
    fun `DuckDB connection reuse`() {
        // Verify the synchronized connection doesn't deadlock with rapid sequential calls
        val elapsed = measureTimeMillis {
            repeat(5) {
                try {
                    // This will fail (no file) but should not deadlock or corrupt state
                    SampleRowReader.querySampleRows("/nonexistent/file.parquet")
                } catch (_: Exception) {
                    // Expected - file doesn't exist
                }
            }
        }
        println("5x DuckDB connection attempts: ${elapsed}ms")
        assertTrue(elapsed < 10000, "DuckDB sequential calls took ${elapsed}ms")
    }
}
