package com.obsidian.drivesync.sync

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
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
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class LocalFolderException(message: String) : Exception(message)

data class SyncProgress(val done: Int = 0, val total: Int = 0, val label: String = "")

data class SyncSummary(
    val downloaded: Int, val updated: Int, val uploaded: Int,
    val removedLocal: Int, val removedRemote: Int, val conflicts: Int,
    val failed: Int, val skipped: Int, val bytes: Long, val errors: List<String>,
) {
    fun text(): String {
        val parts = buildList {
            add("↓ ${downloaded + updated}"); add("↑ $uploaded")
            if (removedLocal + removedRemote > 0) add("${removedLocal + removedRemote} deleted (to trash)")
            if (conflicts > 0) add("$conflicts conflicts (newest won)")
            if (failed > 0) add("$failed failed")
            if (skipped > 0) add("$skipped unsupported skipped")
        }
        return parts.joinToString(" · ")
    }
}

/** Paths that are never synced. Keep in sync with laptop-sync/vault-sync.sh's filter. */
object SyncFilter {
    const val TRASH_DIR = ".sync-trash"
    fun excluded(rel: String): Boolean {
        val parts = rel.split('/')
        if (parts.any { it == TRASH_DIR || it == ".trash" }) return true
        val name = parts.last()
        if (name == ".DS_Store" || name == "Thumbs.db" || name.endsWith(".tmp") || name.endsWith(".crdownload")) return true
        if (rel.startsWith(".obsidian/workspace") && rel.endsWith(".json")) return true
        if (rel == ".obsidian/cache" || rel.startsWith(".obsidian/cache/")) return true
        return false
    }
}

private class Export(val mime: String, val ext: String)

private class Remote(val file: DriveFile, val dirParts: List<String>, val localName: String, val export: Export?) {
    val relPath = (dirParts + localName).joinToString("/")
    val version = file.md5Checksum?.let { "md5:$it" } ?: "mt:${file.modifiedTime}"
    /** Google Docs/Sheets are exported as .docx/.xlsx and can't be uploaded back. */
    val readOnly get() = export != null
    val modified: Long get() = runCatching { Instant.parse(file.modifiedTime!!).toEpochMilli() }.getOrDefault(0L)
}

private class Scan(val files: List<Remote>, val dirs: HashMap<String, String>, val skipped: Int)

private class Local(val relPath: String, val uri: Uri, val size: Long, val mtime: Long) {
    val dirParts get() = relPath.split('/').dropLast(1)
    val name get() = relPath.substringAfterLast('/')
}

private sealed interface Op {
    class Download(val r: Remote, val l: Local?, val b: SyncedFile?, val backupLocal: Boolean) : Op
    class Upload(val l: Local, val r: Remote?, val b: SyncedFile?) : Op
    class TrashLocal(val l: Local, val b: SyncedFile) : Op
    class TrashRemote(val r: Remote, val b: SyncedFile) : Op
    class Adopt(val r: Remote, val l: Local) : Op
    class Untrack(val b: SyncedFile) : Op
}

/**
 * Two-way sync between a Drive folder and a local SAF folder.
 * Each file is compared against what we recorded at the last sync (the "base"):
 *  - changed only on Drive  -> download;  changed only here -> upload;  both -> the newest wins (loser kept)
 *  - deleted on one side and untouched on the other -> deleted on the other side, but moved to trash first
 * Local trash: <device folder>/.sync-trash/<date>/… (30 days). Drive trash: Drive's own bin (30 days).
 */
class SyncEngine(
    private val ctx: Context,
    private val drive: DriveClient,
    private val dao: SyncedFileDao,
    private val root: DocumentFile,
) {
    private val dirCache = HashMap<String, DocumentFile>()
    private val childCache = HashMap<String, HashMap<String, DocumentFile>>()
    private val writeLock = Mutex()
    private val driveDirLock = Mutex()
    private lateinit var driveDirs: HashMap<String, String>

    suspend fun run(
        rootId: String,
        syncDeletes: Boolean,
        onProgress: suspend (SyncProgress) -> Unit,
    ): SyncSummary = runLock.withLock {
        val errors = Collections.synchronizedList(ArrayList<String>())
        onProgress(SyncProgress(label = "Scanning…"))
        val scan = scan(rootId)
        driveDirs = scan.dirs
        val local = withContext(Dispatchers.IO) { scanLocal() }
        val trackedAll = dao.all()
        // One row per path; anything extra is a stale leftover.
        val tracked = HashMap<String, SyncedFile>()
        for (t in trackedAll) if (tracked.putIfAbsent(t.relPath, t) != null) dao.delete(t.driveId)
        val remote = scan.files.filter { !SyncFilter.excluded(it.relPath) }.associateBy { it.relPath }

        // ---- decide ---------------------------------------------------------------------------
        val ops = ArrayList<Op>()
        var conflicts = 0
        for (p in (remote.keys + local.keys + tracked.keys).toSortedSet()) {
            val r = remote[p]; val l = local[p]; val b = tracked[p]
            if (b == null) {
                when {
                    r != null && l == null -> ops += Op.Download(r, null, null, false)
                    r == null && l != null -> ops += Op.Upload(l, null, null)
                    r != null && l != null ->
                        if (sameContent(r, l)) ops += Op.Adopt(r, l)
                        else { conflicts++; ops += newestWins(r, l, null) }
                }
                continue
            }
            val remoteChanged = r != null && (r.file.id != b.driveId || r.version != b.version)
            val localChanged = l != null && (l.size != b.size || (b.localMtime > 0 && l.mtime != b.localMtime))
            when {
                r != null && l != null -> when {
                    remoteChanged && localChanged -> { conflicts++; ops += newestWins(r, l, b) }
                    remoteChanged -> ops += Op.Download(r, l, b, false)
                    localChanged -> if (!r.readOnly) ops += Op.Upload(l, r, b)
                }
                r != null -> // deleted on this device
                    ops += if (remoteChanged || r.readOnly || !syncDeletes) Op.Download(r, null, b, false) else Op.TrashRemote(r, b)
                l != null -> // deleted on Drive (or by the laptop)
                    ops += if (localChanged || !syncDeletes) Op.Upload(l, null, b) else Op.TrashLocal(l, b)
                else -> ops += Op.Untrack(b)
            }
        }

        // ---- deletion safety ------------------------------------------------------------------
        val deletions = ops.count { it is Op.TrashLocal || it is Op.TrashRemote }
        val allOps: List<Op> = when {
            deletions == 0 -> ops
            scan.files.isEmpty() && tracked.isNotEmpty() -> {
                errors += "Drive folder looks empty but ${tracked.size} files are tracked – skipped all deletions."
                ops.filter { it !is Op.TrashLocal && it !is Op.TrashRemote }
            }
            local.isEmpty() && tracked.isNotEmpty() -> {
                errors += "Device folder looks empty but ${tracked.size} files are tracked – skipped all deletions."
                ops.filter { it !is Op.TrashLocal && it !is Op.TrashRemote }
            }
            tracked.size >= 10 && deletions > tracked.size / 2 -> {
                errors += "$deletions of ${tracked.size} files would be deleted – that looks wrong, so all deletions were skipped."
                ops.filter { it !is Op.TrashLocal && it !is Op.TrashRemote }
            }
            else -> ops
        }

        // ---- directories ----------------------------------------------------------------------
        allOps.forEach {
            when (it) {
                is Op.Download -> ensureDir(it.r.dirParts)
                else -> {}
            }
        }

        // ---- transfers ------------------------------------------------------------------------
        val transfers = allOps.filter { it is Op.Download || it is Op.Upload }
        val downloaded = AtomicInteger(); val updated = AtomicInteger(); val uploaded = AtomicInteger()
        val done = AtomicInteger(); val bytes = AtomicLong()
        val gate = Semaphore(3)
        onProgress(SyncProgress(0, transfers.size, "Syncing…"))
        coroutineScope {
            transfers.map { op ->
                async(Dispatchers.IO) {
                    gate.withPermit {
                        val label = if (op is Op.Download) op.r.localName else (op as Op.Upload).l.name
                        try {
                            when (op) {
                                is Op.Download -> { bytes.addAndGet(download(op)); if (op.b == null && op.l == null) downloaded.incrementAndGet() else updated.incrementAndGet() }
                                is Op.Upload -> { bytes.addAndGet(upload(op)); uploaded.incrementAndGet() }
                                else -> {}
                            }
                        } catch (e: CancellationException) { throw e
                        } catch (e: AuthRequiredException) { throw e
                        } catch (e: LocalFolderException) { throw e
                        } catch (e: Exception) {
                            errors += "$label: ${e.message ?: e.javaClass.simpleName}"
                        }
                        onProgress(SyncProgress(done.incrementAndGet(), transfers.size, label))
                    }
                }
            }.awaitAll()
        }

        // ---- bookkeeping + deletions ----------------------------------------------------------
        var removedLocal = 0; var removedRemote = 0
        for (op in allOps) {
            try {
                when (op) {
                    is Op.Adopt -> dao.upsert(SyncedFile(op.r.file.id, op.r.relPath, op.l.uri.toString(), op.r.version, op.l.size, op.l.mtime))
                    is Op.Untrack -> dao.delete(op.b.driveId)
                    is Op.TrashLocal -> { copyToTrash(op.l); if (deleteLocal(op.l.uri)) { removedLocal++; dao.delete(op.b.driveId) } }
                    is Op.TrashRemote -> { drive.trash(op.r.file.id); removedRemote++; dao.delete(op.b.driveId) }
                    else -> {}
                }
            } catch (e: CancellationException) { throw e
            } catch (e: AuthRequiredException) { throw e
            } catch (e: Exception) {
                errors += "${(op as? Op.TrashLocal)?.l?.relPath ?: (op as? Op.TrashRemote)?.r?.relPath ?: "item"}: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        runCatching { cleanOldTrash() }

        SyncSummary(downloaded.get(), updated.get(), uploaded.get(), removedLocal, removedRemote, conflicts,
            errors.size, scan.skipped, bytes.get(), errors.toList())
    }

    /** Both sides changed: the newer wins; the loser's content is kept (local trash / Drive revision history). */
    private fun newestWins(r: Remote, l: Local, b: SyncedFile?): Op =
        if (r.readOnly || r.modified > l.mtime) Op.Download(r, l, b, backupLocal = true)
        else Op.Upload(l, r, b)

    private fun sameContent(r: Remote, l: Local): Boolean {
        val md5 = r.file.md5Checksum ?: return false
        r.file.size?.toLongOrNull()?.let { if (it != l.size) return false }
        return runCatching { md5Of(l.uri).equals(md5, ignoreCase = true) }.getOrDefault(false)
    }

    private fun md5Of(uri: Uri): String {
        val md = MessageDigest.getInstance("MD5")
        ctx.contentResolver.openInputStream(uri)!!.use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) { val n = ins.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    // ---- Drive scan -------------------------------------------------------------------------

    private suspend fun scan(rootId: String): Scan {
        val files = ArrayList<Remote>()
        val dirs = HashMap<String, String>()
        dirs[""] = rootId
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
                    skipped++; continue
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
                    dirs[p.joinToString("/").lowercase()] = f.id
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

    private fun sanitize(name: String): String {
        val s = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().trimEnd('.')
        return s.ifEmpty { "_" }
    }

    // ---- Local scan (one query per folder) -----------------------------------------------------

    private fun scanLocal(): Map<String, Local> {
        val authority = root.uri.authority ?: throw LocalFolderException("Unsupported device folder")
        val treeUri = DocumentsContract.buildTreeDocumentUri(authority, DocumentsContract.getTreeDocumentId(root.uri))
        val out = HashMap<String, Local>()
        val stack = ArrayDeque<Pair<String, List<String>>>()
        stack.add(DocumentsContract.getTreeDocumentId(root.uri) to emptyList())
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        while (stack.isNotEmpty()) {
            val (docId, parts) = stack.removeLast()
            val subdirs = ArrayList<Pair<String, List<String>>>()
            ctx.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId), cols, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0); val name = c.getString(1) ?: continue
                    val rel = (parts + name).joinToString("/")
                    if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (!SyncFilter.excluded("$rel/x")) subdirs += id to (parts + name)
                    } else if (!SyncFilter.excluded(rel)) {
                        out[rel] = Local(rel, DocumentsContract.buildDocumentUriUsingTree(treeUri, id),
                            if (c.isNull(3)) 0L else c.getLong(3), if (c.isNull(4)) 0L else c.getLong(4))
                    }
                }
            } ?: throw LocalFolderException("Cannot read the device folder. Choose it again.")
            stack.addAll(subdirs)
        }
        return out
    }

    // ---- Transfers -----------------------------------------------------------------------------

    /** @return bytes written */
    private suspend fun download(op: Op.Download): Long {
        val r = op.r
        val tmp = File.createTempFile("drivesync_", ".part", ctx.cacheDir)
        try {
            val md5 = drive.download(r.file.id, r.export?.mime, tmp)
            val expected = r.file.md5Checksum
            if (expected != null && !md5.equals(expected, ignoreCase = true)) throw IOException("checksum mismatch after download")
            if (op.backupLocal && op.l != null) writeLock.withLock { copyToTrash(op.l) }
            val (uri, size, mtime) = writeLock.withLock { store(r, op.l, tmp) }
            dao.upsert(SyncedFile(r.file.id, r.relPath, uri.toString(), r.version, size, mtime))
            if (op.b != null && op.b.driveId != r.file.id) dao.delete(op.b.driveId)
            return tmp.length()
        } finally { tmp.delete() }
    }

    private suspend fun upload(op: Op.Upload): Long {
        val l = op.l
        val tmp = File.createTempFile("driveup_", ".part", ctx.cacheDir)
        try {
            ctx.contentResolver.openInputStream(l.uri)!!.use { ins -> tmp.outputStream().use { ins.copyTo(it, 64 * 1024) } }
            val parent = if (op.r == null) driveDirFor(l.dirParts) else null
            val ext = l.name.substringAfterLast('.', "").lowercase()
            val mime = if (ext == "md") "text/markdown"
                else MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
            val res = drive.upload(parent, op.r?.file?.id, l.name, mime, l.mtime, tmp)
            dao.upsert(SyncedFile(res.id, l.relPath, l.uri.toString(),
                res.md5Checksum?.let { "md5:$it" } ?: "mt:${res.modifiedTime}", tmp.length(), l.mtime))
            if (op.b != null && op.b.driveId != res.id) dao.delete(op.b.driveId)
            return tmp.length()
        } finally { tmp.delete() }
    }

    private suspend fun driveDirFor(parts: List<String>): String = driveDirLock.withLock {
        var parent = driveDirs[""]!!
        val key = StringBuilder()
        for (p in parts) {
            if (key.isNotEmpty()) key.append('/'); key.append(p.lowercase())
            parent = driveDirs.getOrPut(key.toString()) { drive.createFolder(parent, p) }
        }
        parent
    }

    private data class Stored(val uri: Uri, val size: Long, val mtime: Long)
    private operator fun Stored.component1() = uri
    private operator fun Stored.component2() = size
    private operator fun Stored.component3() = mtime

    private fun store(r: Remote, existing: Local?, tmp: File): Stored {
        val dir = ensureDir(r.dirParts)
        val kids = childrenOf(r.dirParts.joinToString("/"), dir)
        val key = r.localName.lowercase()
        val target: Uri = existing?.uri
            ?: kids[key]?.takeIf { it.isFile }?.uri
            ?: dir.createFile("application/octet-stream", r.localName)?.also { kids[key] = it }?.uri
            ?: throw IOException("cannot create file in device folder")
        val out = ctx.contentResolver.openOutputStream(target, "wt") ?: throw IOException("cannot open file for writing")
        out.use { o -> tmp.inputStream().use { it.copyTo(o, 64 * 1024) } }
        val doc = DocumentFile.fromSingleUri(ctx, target)
        return Stored(target, doc?.length() ?: tmp.length(), doc?.lastModified() ?: System.currentTimeMillis())
    }

    // ---- Local trash ---------------------------------------------------------------------------

    private fun copyToTrash(l: Local) {
        val day = LocalDate.now().toString()
        val dir = ensureDir(listOf(SyncFilter.TRASH_DIR, day) + l.dirParts)
        var name = l.name
        val kids = childrenOf((listOf(SyncFilter.TRASH_DIR, day) + l.dirParts).joinToString("/"), dir)
        if (kids.containsKey(name.lowercase())) {
            val dot = name.lastIndexOf('.').takeIf { it > 0 }
            val stamp = " (${System.currentTimeMillis() % 100000})"
            name = if (dot != null) name.substring(0, dot) + stamp + name.substring(dot) else name + stamp
        }
        val target = dir.createFile("application/octet-stream", name) ?: throw IOException("cannot create trash file")
        kids[name.lowercase()] = target
        ctx.contentResolver.openInputStream(l.uri)!!.use { ins ->
            ctx.contentResolver.openOutputStream(target.uri, "wt")!!.use { ins.copyTo(it, 64 * 1024) }
        }
    }

    private fun cleanOldTrash() {
        val trash = root.findFile(SyncFilter.TRASH_DIR) ?: return
        val cutoff = LocalDate.now().minusDays(TRASH_DAYS)
        trash.listFiles().forEach { d ->
            val date = runCatching { LocalDate.parse(d.name!!) }.getOrNull() ?: return@forEach
            if (date.isBefore(cutoff)) d.delete()
        }
    }

    // ---- Local helpers -------------------------------------------------------------------------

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
            HashMap<String, DocumentFile>().also { m -> dir.listFiles().forEach { f -> f.name?.let { m[it.lowercase()] = f } } }
        }

    private fun deleteLocal(uri: Uri) =
        runCatching { DocumentFile.fromSingleUri(ctx, uri)?.delete() == true }.getOrDefault(false)

    companion object {
        private const val TRASH_DAYS = 30L
        /** Process-wide: a manual sync and the periodic sync must never run at the same time. */
        private val runLock = Mutex()
    }
}
