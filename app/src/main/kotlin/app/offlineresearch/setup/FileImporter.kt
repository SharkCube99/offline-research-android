package app.offlineresearch.setup

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/** A model or library file the app can use, as published. */
@Serializable
data class KnownFile(val name: String, val kind: Kind, val bytes: Long, val sha256: String) {
    @Serializable
    enum class Kind {
        @SerialName("model") MODEL,
        @SerialName("index") INDEX,
    }
}

/** The bundled list of files the app knows (assets/files.json). */
class FileCatalog(val files: List<KnownFile>) {

    /**
     * The known file a download is, judged by its name. Browsers number repeated
     * downloads, so "wikivoyage (1).db" is wikivoyage.db; its content is checked
     * later, so a wrong guess cannot be added.
     */
    fun match(displayName: String): KnownFile? {
        val name = COPY_NUMBER.replace(displayName.trim(), "")
        return files.firstOrNull { it.name.equals(name, ignoreCase = true) }
    }

    companion object {
        const val ASSET = "files.json"
        private val COPY_NUMBER = Regex("""\s*\(\d+\)(?=\.[A-Za-z]+$)""")

        fun parse(text: String): FileCatalog = FileCatalog(Json.decodeFromString<List<KnownFile>>(text))
    }
}

/** What became of one picked file. */
sealed interface ImportResult {
    data class Added(val name: String) : ImportResult
    data class AlreadyThere(val name: String) : ImportResult
    data class NotOurs(val name: String) : ImportResult

    /** Shorter or longer than published: almost always a download that has not finished. */
    data class WrongSize(val name: String, val have: Long, val want: Long) : ImportResult

    /** The right size but the wrong content. */
    data class Damaged(val name: String) : ImportResult
    data class NoSpace(val name: String, val need: Long, val free: Long) : ImportResult
    data class Failed(val name: String, val reason: String) : ImportResult
}

/**
 * Copies files the user picked into the app's own folders. The browser did the
 * downloading; the app has no network permission and only reads what it is
 * handed. A file takes its final name only after its SHA-256 matches, so a cut
 * or altered download can never be loaded.
 */
class FileImporter(
    private val catalog: FileCatalog,
    private val targetDir: (KnownFile.Kind) -> File,
    private val freeBytes: (File) -> Long = File::getUsableSpace,
) {
    /**
     * [size] is what the file picker reports, or null if it does not say.
     * [progress] gets the bytes copied so far and the total. It may throw to
     * stop the copy; the partial copy is then removed.
     */
    fun import(displayName: String, size: Long?, open: () -> InputStream?, progress: (Long, Long) -> Unit = { _, _ -> }): ImportResult {
        val known = catalog.match(displayName) ?: return ImportResult.NotOurs(displayName)
        if (size != null && size != known.bytes) return ImportResult.WrongSize(known.name, size, known.bytes)
        val dir = targetDir(known.kind)
        val target = File(dir, known.name)
        if (target.isFile && target.length() == known.bytes) return ImportResult.AlreadyThere(known.name)

        val partial = File(dir, known.name + PARTIAL)
        try {
            if (!dir.isDirectory && !dir.mkdirs()) return ImportResult.Failed(known.name, "could not create ${dir.path}")
            partial.delete()
            val free = freeBytes(dir)
            if (free < known.bytes + SPARE_BYTES) return ImportResult.NoSpace(known.name, known.bytes + SPARE_BYTES, free)

            val digest = MessageDigest.getInstance("SHA-256")
            var copied = 0L
            val input = open() ?: return ImportResult.Failed(known.name, "the file could not be opened")
            input.use {
                partial.outputStream().use { output ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        copied += read
                        if (copied > known.bytes) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        progress(copied, known.bytes)
                    }
                    output.fd.sync()
                }
            }
            if (copied != known.bytes) return ImportResult.WrongSize(known.name, copied, known.bytes)
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (actual != known.sha256) return ImportResult.Damaged(known.name)
            if (!partial.renameTo(target)) return ImportResult.Failed(known.name, "could not save it")
            return ImportResult.Added(known.name)
        } catch (e: IOException) {
            return ImportResult.Failed(known.name, e.message ?: "reading or writing failed")
        } catch (e: SecurityException) {
            return ImportResult.Failed(known.name, "the phone did not allow reading it")
        } finally {
            partial.delete()
        }
    }

    companion object {
        /** Not ".db" or ".gguf", so a partial copy is never taken for a finished file. */
        const val PARTIAL = ".part"

        /** Room left over after a copy, for the phone itself. */
        const val SPARE_BYTES = 200_000_000L
        private const val BUFFER_BYTES = 1 shl 20
    }
}
