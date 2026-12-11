package com.obsidian.drivesync.sync

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.obsidian.drivesync.data.SyncedFile
import com.obsidian.drivesync.data.SyncedFileDao
import com.obsidian.drivesync.drive.AuthRequiredException
import com.obsidian.drivesync.drive.DriveClient
import com.obsidian.drivesync.drive.DriveFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class LocalFolderException(message: String) : Exception(message)

data class SyncProgress(val done: Int = 0, val total: Int = 0, val label: String = "")

data class SyncSummary(
    val added: Int, val updated: Int, val removed: Int,
    val failed: Int, val skipped: Int, val bytes: Long, val errors: List<String>,
) {
    fun text(): String {
        val parts = buildList {
            add("$added new"); add("$updated updated"); add("$removed removed")
            if (failed > 0) add("$failed failed")
            if (skipped > 0) add("$skipped unsupported skipped")
        }
        return parts.joinToString(" · ")
    }
}

private class Export(val mime: String, val ext: String)

private class Remote(
    val file: DriveFile,
    val dirParts: List<String>,
    val localName: String,
    val export: Export?,
) {
    val relPath = (dirParts + localName).joinToString("/")
    val version = file.md5Checksum?.let { "md5:$it" } ?: "mt:${file.modifiedTime}"
}

private class Scan(val files: List<Remote>, val dirs: List<List<String>>, val skipped: Int)

/** One-way mirror: Google Drive folder -> local SAF folder. Create one instance per run. */
class SyncEngine(
    private val ctx: Context,
    private val drive: DriveClient,
    private val dao: SyncedFileDao,
    private val root: DocumentFile,
) {
    private val dirCache = HashMap<String, DocumentFile>()
    private val childCache = HashMap<String, HashMap<String, DocumentFile>>()
    private val writeLock = Mutex()

    suspend fun run(
        rootId: String,
        deleteRemoved: Boolean,
        onProgress: suspend (SyncProgress) -> Unit,
    ): SyncSummary = runLock.withLock {
        onProgress(SyncProgress(label = "Scanning Drive…"))
        val scan = scan(rootId)
        val index = dao.all().associateBy { it.driveId }

        // Pre-create the directory tree (sequential: SAF is not happy with racing mkdirs).
        (scan.dirs + scan.files.map { it.dirParts }).distinct().forEach { ensureDir(it) }

        val todo = scan.files.filter { r ->
            val idx = index[r.file.id]
            idx == null || idx.version != r.version || idx.relPath != r.relPath || !exists(idx.localUri)
        }

        val added = AtomicInteger(); val updated = AtomicInteger(); val done = AtomicInteger()
        val bytes = AtomicLong()
        val errors = Collections.synchronizedList(ArrayList<String>())
        val gate = Semaphore(3)

        onProgress(SyncProgress(0, todo.size, "Downloading…"))
        coroutineScope {
            todo.map { r ->
                async(Dispatchers.IO) {
                    gate.withPermit {
                        val idx = index[r.file.id]
                        try {
                            bytes.addAndGet(syncOne(r, idx))
                            if (idx == null) added.incrementAndGet() else updated.incrementAndGet()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: AuthRequiredException) {
                            throw e
                        } catch (e: LocalFolderException) {
                            throw e
                        } catch (e: Exception) {
                            errors += "${r.relPath}: ${e.message ?: e.javaClass.simpleName}"
                        }
                        onProgress(SyncProgress(done.incrementAndGet(), todo.size, r.localName))
                    }
                }
            }.awaitAll()
        }

        // Deletions / un-tracking. Guarded so a bad listing can never wipe the local folder.
        val remoteIds = scan.files.mapTo(HashSet()) { it.file.id }
        val gone = index.values.filter { it.driveId !in remoteIds }
        var removed = 0
        val looksBroken = scan.files.isEmpty() && index.isNotEmpty()
        if (looksBroken) {
            errors += "Drive folder looks empty but ${index.size} files are tracked – skipped deletions as a safety measure."
        } else {
            for (g in gone) {
                if (deleteRemoved && deleteLocal(g.localUri)) removed++
                dao.delete(g.driveId)
            }
        }

        SyncSummary(added.get(), updated.get(), removed, errors.size, scan.skipped, bytes.get(), errors.toList())
    }

    // ---- Drive scan -------------------------------------------------------------------------

    private suspend fun scan(rootId: String): Scan {
        val files = ArrayList<Remote>()
        val dirs = ArrayList<List<String>>()
        var skipped = 0
        val queue = ArrayDeque<Pair<String, List<String>>>()
        queue.add(rootId to emptyList())
        while (queue.isNotEmpty()) {
            val (id, parts) = queue.removeFirst()
            val used = HashSet<String>()
            val children = drive.listChildren(id).sortedWith(compareBy({ it.name }, { it.id }))
            for (f in children) {
                val isFolder = f.mimeType == DriveClient.FOLDER
                val export = exportFor(f.mimeType)
                if (!isFolder && export == null && f.mimeType.startsWith("application/vnd.google-apps.")) {
                    skipped++; continue // forms, shortcuts, maps, sites… have no downloadable bytes
                }
                var name = sanitize(f.name) + (export?.ext ?: "")
                if (!used.add(name.lowercase())) {
                    val dot = name.lastIndexOf('.').takeIf { it > 0 && !isFolder }
                    val suffix = " (${f.id.take(6)})"
                    name = if (dot != null) name.substring(0, dot) + suffix + name.substring(dot) else name + suffix
                    used.add(name.lowercase())
                }
                if (isFolder) {
                    val p = parts + name
                    dirs += p
                    queue.add(f.id to p)
                } else {
                    files += Remote(f, parts, name, export)
                }
            }
        }
        return Scan(files, dirs, skipped)
    }

    private fun exportFor(mime: String): Export? = when (mime) {
        "application/vnd.google-apps.document" ->
            Export("application/vnd.openxmlformats-officedocument.wordprocessingml.document", ".docx")
        "application/vnd.google-apps.spreadsheet" ->
            Export("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", ".xlsx")
        "application/vnd.google-apps.presentation" ->
            Export("application/vnd.openxmlformats-officedocument.presentationml.presentation", ".pptx")
        "application/vnd.google-apps.drawing" -> Export("image/png", ".png")
        else -> null
    }

    /** Characters Android's storage providers reject or silently rewrite (which would break name lookups). */
    private fun sanitize(name: String): String {
        val s = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().trimEnd('.')
        return s.ifEmpty { "_" }
    }

    // ---- Per-file work ----------------------------------------------------------------------

    /** @return bytes written */
    private suspend fun syncOne(r: Remote, idx: SyncedFile?): Long {
        val tmp = File.createTempFile("drivesync_", ".part", ctx.cacheDir)
        try {
            val md5 = drive.download(r.file.id, r.export?.mime, tmp)
            val expected = r.file.md5Checksum
            if (expected != null && !md5.equals(expected, ignoreCase = true)) {
                throw IOException("checksum mismatch after download")
            }
            val uri = writeLock.withLock { store(r, idx, tmp) }
            dao.upsert(SyncedFile(r.file.id, r.relPath, uri.toString(), r.version, tmp.length()))
            if (idx != null && idx.localUri != uri.toString()) deleteLocal(idx.localUri) // moved/renamed on Drive
            return tmp.length()
        } finally {
            tmp.delete()
        }
    }

    private fun store(r: Remote, idx: SyncedFile?, tmp: File): Uri {
        val dir = ensureDir(r.dirParts)
        val kids = childrenOf(r.dirParts.joinToString("/"), dir)
        val key = r.localName.lowercase()
        val reuse = idx?.takeIf { it.relPath == r.relPath }?.let {
            DocumentFile.fromSingleUri(ctx, Uri.parse(it.localUri))?.takeIf { d -> d.exists() }
        }
        val target = reuse
            ?: kids[key]?.takeIf { it.isFile }
            ?: dir.createFile("application/octet-stream", r.localName)?.also { kids[key] = it }
            ?: throw IOException("cannot create file in device folder")
        val out = ctx.contentResolver.openOutputStream(target.uri, "wt")
            ?: throw IOException("cannot open file for writing")
        out.use { o -> tmp.inputStream().use { it.copyTo(o, 64 * 1024) } }
        return target.uri
    }

    private fun ensureDir(parts: List<String>): DocumentFile {
        var cur = root
        val key = StringBuilder()
        for (p in parts) {
            val parentKey = key.toString().trimStart('/')
            key.append('/').append(p)
            val k = key.toString()
            cur = dirCache.getOrPut(k) {
                childrenOf(parentKey, cur)[p.lowercase()]?.takeIf { it.isDirectory }
                    ?: cur.createDirectory(p)
                    ?: throw LocalFolderException("Cannot create folder “$p” in the device folder")
            }
        }
        return cur
    }

    private fun childrenOf(key: String, dir: DocumentFile): HashMap<String, DocumentFile> =
        childCache.getOrPut(key) {
            HashMap<String, DocumentFile>().also { m ->
                dir.listFiles().forEach { f -> f.name?.let { m[it.lowercase()] = f } }
            }
        }

    private fun exists(uri: String) =
        runCatching { DocumentFile.fromSingleUri(ctx, Uri.parse(uri))?.exists() == true }.getOrDefault(false)

    private fun deleteLocal(uri: String) =
        runCatching { DocumentFile.fromSingleUri(ctx, Uri.parse(uri))?.delete() == true }.getOrDefault(false)

    companion object {
        /** Process-wide: a manual sync and the periodic sync must never run at the same time. */
        private val runLock = Mutex()
    }
}
