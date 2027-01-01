package app.offlineresearch.setup

import app.offlineresearch.profiles.ModelProfile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlin.coroutines.cancellation.CancellationException

class FileImporterTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val content = ByteArray(3_000_000) { (it * 31).toByte() }
    private val known = KnownFile("trip.db", KnownFile.Kind.INDEX, content.size.toLong(), sha(content))
    private val model = KnownFile("m.gguf", KnownFile.Kind.MODEL, content.size.toLong(), sha(content))
    private lateinit var importer: FileImporter

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun dir(kind: KnownFile.Kind) = File(folder.root, kind.name.lowercase())
    private val target get() = File(dir(KnownFile.Kind.INDEX), "trip.db")
    private fun leftovers() = dir(KnownFile.Kind.INDEX).listFiles().orEmpty().filter { it.name != "trip.db" }

    @Before
    fun setUp() {
        importer = FileImporter(FileCatalog(listOf(known, model)), ::dir, freeBytes = { Long.MAX_VALUE })
    }

    private fun add(name: String, bytes: ByteArray, size: Long? = bytes.size.toLong()) =
        importer.import(name, size, { ByteArrayInputStream(bytes) })

    @Test
    fun aGoodFileIsCopiedToTheFolderForItsKind() {
        val seen = mutableListOf<Long>()
        val result = importer.import("trip.db", content.size.toLong(), { ByteArrayInputStream(content) }) { copied, _ -> seen += copied }
        assertEquals(ImportResult.Added("trip.db"), result)
        assertArrayEquals(content, target.readBytes())
        assertEquals(content.size.toLong(), seen.last())
        assertTrue(leftovers().isEmpty())
        assertEquals(ImportResult.Added("m.gguf"), add("m.gguf", content))
        assertTrue(File(dir(KnownFile.Kind.MODEL), "m.gguf").isFile)
    }

    @Test
    fun aBrowsersNumberedCopyIsRecognisedAndKeepsTheRealName() {
        assertEquals(ImportResult.Added("trip.db"), add("trip (1).db", content))
        assertTrue(target.isFile)
        assertEquals(ImportResult.AlreadyThere("trip.db"), add("trip(2).db", content))
    }

    @Test
    fun otherFilesAreRefusedUnread() {
        val result = importer.import("holiday.jpg", 10, { fail("must not be opened"); null })
        assertEquals(ImportResult.NotOurs("holiday.jpg"), result)
    }

    @Test
    fun anUnfinishedDownloadIsReportedWithItsSize() {
        val half = content.copyOf(1_500_000)
        assertEquals(ImportResult.WrongSize("trip.db", 1_500_000, 3_000_000), add("trip.db", half))
        // The same when the picker does not say how large the file is.
        assertEquals(ImportResult.WrongSize("trip.db", 1_500_000, 3_000_000), add("trip.db", half, size = null))
        assertFalse(target.exists())
        assertTrue(leftovers().isEmpty())
    }

    @Test
    fun aFileLongerThanItShouldBeIsRefused() {
        assertTrue(add("trip.db", content + 1, size = null) is ImportResult.WrongSize)
        assertFalse(target.exists())
    }

    @Test
    fun theRightSizeWithTheWrongContentIsDamagedAndNeverInstalled() {
        val altered = content.copyOf().also { it[2_000_000] = (it[2_000_000] + 1).toByte() }
        assertEquals(ImportResult.Damaged("trip.db"), add("trip.db", altered))
        assertFalse(target.exists())
        assertTrue(leftovers().isEmpty())
    }

    @Test
    fun aDamagedFileDoesNotReplaceOneThatIsThere() {
        dir(KnownFile.Kind.INDEX).mkdirs()
        target.writeText("older version")
        val altered = content.copyOf().also { it[0] = (it[0] + 1).toByte() }
        add("trip.db", altered)
        assertEquals("older version", target.readText())
        assertEquals(ImportResult.Added("trip.db"), add("trip.db", content))
        assertArrayEquals(content, target.readBytes())
    }

    @Test
    fun tooLittleSpaceIsSaidBeforeCopying() {
        val tight = FileImporter(FileCatalog(listOf(known)), ::dir, freeBytes = { 1_000_000 })
        val result = tight.import("trip.db", null, { fail("must not be opened"); null })
        assertEquals(ImportResult.NoSpace("trip.db", 3_000_000 + FileImporter.SPARE_BYTES, 1_000_000), result)
    }

    @Test
    fun aReadErrorLeavesNothingBehind() {
        val broken = object : InputStream() {
            private var left = 2
            override fun read(): Int = throw IOException("card removed")
            override fun read(b: ByteArray, off: Int, len: Int): Int = if (left-- > 0) len else throw IOException("card removed")
        }
        assertEquals(ImportResult.Failed("trip.db", "card removed"), importer.import("trip.db", null, { broken }))
        assertTrue(leftovers().isEmpty())
        assertFalse(target.exists())
    }

    @Test
    fun stoppingMidCopyLeavesNothingBehind() {
        try {
            importer.import("trip.db", null, { ByteArrayInputStream(content) }) { _, _ -> throw CancellationException("stop") }
            fail("the stop must reach the caller")
        } catch (e: CancellationException) {
            assertEquals("stop", e.message)
        }
        assertTrue(leftovers().isEmpty())
        assertFalse(target.exists())
    }
}

/** The bundled list against the other places that name the same files. */
class FileCatalogTest {

    private val catalog = FileCatalog.parse(File("src/main/assets/${FileCatalog.ASSET}").readText())

    @Test
    fun everyIndexFileHasTheSizeAndChecksumOfTheFetchScript() {
        val script = File("../scripts/fetch_index.sh").readText()
        val published = Regex("""(\w+\.db)\)\s+echo "(\d+) ([0-9a-f]{64})"""").findAll(script)
            .associate { it.groupValues[1] to (it.groupValues[2].toLong() to it.groupValues[3]) }
        assertEquals(7, published.size)
        val bundled = catalog.files.filter { it.kind == KnownFile.Kind.INDEX }.associate { it.name to (it.bytes to it.sha256) }
        assertEquals(published, bundled)
    }

    @Test
    fun everyModelOfTheProfilesInSettingsCanBeAdded() {
        for (name in listOf("low.json", "high.json", "fast.json")) {
            val profile = ModelProfile.parse(File("../profiles/$name").readText())
            for (file in listOfNotNull(profile.modelFile, profile.planner?.modelFile)) {
                assertEquals("$name: $file", KnownFile.Kind.MODEL, catalog.match(file)?.kind)
            }
        }
    }

    @Test
    fun checksumsAreWellFormedAndUnknownNamesAreNot() {
        for (file in catalog.files) assertTrue(file.name, Regex("[0-9a-f]{64}").matches(file.sha256) && file.bytes > 0)
        assertNull(catalog.match("wikipedia.db.crdownload"))
        assertEquals("wikivoyage.db", catalog.match("Wikivoyage (12).db")?.name)
    }
}
