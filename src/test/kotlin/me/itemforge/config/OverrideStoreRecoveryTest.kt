package me.itemforge.config

import com.google.gson.JsonObject
import me.itemforge.config.migration.MigrationRunner
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Review finding #14: a readable but INVALID items.json used to start the store empty, and the
 * next save wrote "empty + one" over it — every other override gone, no copy kept.
 * These tests recreate that on real files.
 */
class OverrideStoreRecoveryTest {

    private val valid = """
        {"schema_version": 1, "overrides": {
          "Armor_Iron_Chest": {"MaxDurability": 150},
          "Weapon_Sword_Iron": {"MaxDurability": 900}
        }}
    """.trimIndent()

    /** A hand-edit typo: a missing comma between two entries. */
    private val typo = valid.replace("150},", "150}")

    private fun store(dir: Path, writer: DebouncedWriter) = ItemOverrideStore(
        filePath = dir.resolve("overrides").resolve("items.json"),
        debouncedWriter = writer,
        migrationRunner = MigrationRunner(emptyList()),
        backupManager = BackupManager(dir.resolve("backups"))
    )

    @Test
    fun `invalid primary loads the newest valid backup and is kept aside`() {
        val dir = Files.createTempDirectory("itemforge-recovery")
        val overrides = Files.createDirectories(dir.resolve("overrides"))
        val backups = Files.createDirectories(dir.resolve("backups"))
        backups.resolve("items.snapshot.2026-12-01_10-00-00.json").writeText(valid)
        overrides.resolve("items.json").writeText(typo)

        val writer = DebouncedWriter(AtomicFileWriter(), delayMs = 10_000)
        val store = store(dir, writer)

        assertEquals(2, store.load(), "both overrides come back from the backup")

        val aside = overrides.listDirectoryEntries("items.json.corrupt-*")
        assertEquals(1, aside.size, "the invalid file is copied aside")
        assertEquals(typo, aside.single().readText(), "byte for byte what the admin wrote")

        // The old failure: the next save serialised an empty map over the file.
        store.saveOverride("Food_Bread", JsonObject().apply { addProperty("MaxStack", 32) })
        writer.shutdown() // flushes the pending write
        val written = overrides.resolve("items.json").readText()
        assertTrue("Armor_Iron_Chest" in written && "Weapon_Sword_Iron" in written && "Food_Bread" in written,
            "the save keeps every recovered override")
    }

    @Test
    fun `invalid primary with no backup starts empty but the file is still kept aside`() {
        val dir = Files.createTempDirectory("itemforge-recovery")
        val overrides = Files.createDirectories(dir.resolve("overrides"))
        overrides.resolve("items.json").writeText(typo)

        val writer = DebouncedWriter(AtomicFileWriter(), delayMs = 10_000)
        val store = store(dir, writer)

        assertEquals(0, store.load())
        assertEquals(1, overrides.listDirectoryEntries("items.json.corrupt-*").size)
        writer.shutdown()
    }

    @Test
    fun `valid primary is used as is and nothing is copied aside`() {
        val dir = Files.createTempDirectory("itemforge-recovery")
        val overrides = Files.createDirectories(dir.resolve("overrides"))
        overrides.resolve("items.json").writeText(valid)

        val writer = DebouncedWriter(AtomicFileWriter(), delayMs = 10_000)
        assertEquals(2, store(dir, writer).load())
        assertTrue(overrides.listDirectoryEntries("items.json.corrupt-*").isEmpty())
        writer.shutdown()
    }

    @Test
    fun `flushes from two threads never interleave into a corrupt file`() {
        // Finding #15: flush() ran on the scheduler thread and on caller threads at once, both
        // writing the same .tmp. 200 concurrent schedule+flush pairs must leave a parseable file
        // holding one of the written contents, whole.
        val dir = Files.createTempDirectory("itemforge-flush")
        val file = dir.resolve("items.json")
        val writer = DebouncedWriter(AtomicFileWriter(), delayMs = 1)
        val big = (0 until 200).map { i -> "{\"n\":$i,\"pad\":\"${"x".repeat(20_000)}\"}" }
        val threads = (0 until 4).map { t ->
            Thread {
                for (i in t until big.size step 4) { writer.schedule(file, big[i]); writer.flush() }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        writer.shutdown()
        val text = file.readText()
        assertTrue(text in big, "the file is exactly one of the written documents")
    }

    /** Counts writes running at the same moment; the pause widens any overlap so it is always seen. */
    private class OverlapCountingWriter : AtomicFileWriter() {
        val inFlight = AtomicInteger()
        val mostAtOnce = AtomicInteger()
        val writes = AtomicInteger()
        override fun write(path: Path, content: String) {
            mostAtOnce.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
            try {
                Thread.sleep(3)
                super.write(path, content)
                writes.incrementAndGet()
            } finally {
                inFlight.decrementAndGet()
            }
        }
    }

    @Test
    fun `flush never runs two writes at once`() {
        // The test above passes even without the flush lock: two overlapping 20 KB writes rarely
        // corrupt a file. This one fails on the unlocked code every time (checked 2026-12-11 by
        // removing the lock), because it measures the overlap itself instead of its rare damage.
        val dir = Files.createTempDirectory("itemforge-flush-overlap")
        val file = dir.resolve("items.json")
        val counter = OverlapCountingWriter()
        val writer = DebouncedWriter(counter, delayMs = 1)
        val threads = (0 until 4).map { t ->
            Thread { repeat(15) { i -> writer.schedule(file, "{\"t\":$t,\"i\":$i}"); writer.flush() } }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        writer.shutdown()
        assertTrue(counter.writes.get() > 1, "the test really wrote several times")
        assertEquals(1, counter.mostAtOnce.get(), "at most one write runs at a time")
    }
}
