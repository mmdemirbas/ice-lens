package model

import com.sun.management.UnixOperatingSystemMXBean
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Opening a table must close what it opened.
 *
 * `Files.list` returns a stream that holds a directory handle until it is closed; turning it into a
 * sequence and a list does not close it. The desktop app opens tables for as long as it runs, and
 * the macOS CI runner ran out of handles part-way through the suite ("Too many open files").
 */
class DirectoryHandleTest {

    // `brp` has snapshot, schema, branch, tag and consumer or changelog directories.
    @Test
    fun `reading a Paimon table leaves no handle open`() = holdsNothing { FixtureCatalog.paimonModel("brp") }

    @Test
    fun `reading an Iceberg table leaves no handle open`() = holdsNothing { FixtureCatalog.icebergModel("mor") }

    @Test
    fun `reading a Delta table leaves no handle open`() = holdsNothing { FixtureCatalog.deltaModel("dvac") }

    private fun holdsNothing(open: () -> Unit) {
        // Only a Unix JVM reports the count; elsewhere there is nothing to read.
        val os = ManagementFactory.getOperatingSystemMXBean() as? UnixOperatingSystemMXBean ?: return
        open() // what a first read opens once and keeps
        val before = os.openFileDescriptorCount
        repeat(OPENS) { open() }
        val grown = os.openFileDescriptorCount - before
        // Room for whatever else the JVM opens meanwhile; a leak is at least one per open.
        assertTrue(grown < OPENS / 2, "$grown more descriptors open after reading the table $OPENS times")
    }

    private companion object {
        const val OPENS = 100
    }
}
