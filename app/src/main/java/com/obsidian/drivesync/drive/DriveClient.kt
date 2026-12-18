package com.obsidian.drivesync.drive

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

@Serializable
data class DriveFile(
    val id: String,
    val name: String,
    val mimeType: String,
    val md5Checksum: String? = null,
    val modifiedTime: String? = null,
    val size: String? = null,
)

@Serializable
private data class FileMeta(
    val name: String? = null, val parents: List<String>? = null, val mimeType: String? = null,
    val modifiedTime: String? = null, val trashed: Boolean? = null,
)

@Serializable
private data class FileList(val files: List<DriveFile> = emptyList(), val nextPageToken: String? = null)

class DriveException(val code: Int, message: String) : IOException(message)

private sealed class Outcome<out T> {
    class Ok<T>(val value: T) : Outcome<T>()
    class Fail(val code: Int, val retryAfterSec: Long?, val body: String) : Outcome<Nothing>()
}

/** Minimal, dependency-light Drive v3 client with token refresh, retry and backoff. */
class DriveClient(private val tokens: TokenProvider) {

    interface TokenProvider {
        suspend fun token(): String
        suspend fun invalidate(token: String)
    }

    suspend fun listChildren(folderId: String) = list("'$folderId' in parents and trashed=false")

    suspend fun listFolders(parentId: String) =
        list("'$parentId' in parents and mimeType='$FOLDER' and trashed=false")
            .sortedBy { it.name.lowercase() }

    suspend fun listSharedFolders() =
        list("sharedWithMe=true and mimeType='$FOLDER' and trashed=false")
            .sortedBy { it.name.lowercase() }

    private suspend fun list(query: String): List<DriveFile> {
        val out = ArrayList<DriveFile>()
        var page: String? = null
        do {
            val url = BASE.toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("fields", "nextPageToken,files(id,name,mimeType,md5Checksum,modifiedTime,size)")
                .addQueryParameter("pageSize", "1000")
                .addQueryParameter("supportsAllDrives", "true")
                .addQueryParameter("includeItemsFromAllDrives", "true")
                .apply { page?.let { addQueryParameter("pageToken", it) } }
                .build()
            val res = execute({ get(url, it) }) { json.decodeFromString<FileList>(it.body!!.string()) }
            out += res.files
            page = res.nextPageToken
        } while (page != null)
        return out
    }

    /**
     * Downloads (or exports, for Google-native files) into [dest], truncating it first on every attempt.
     * @return lowercase hex MD5 of the bytes written.
     */
    suspend fun download(fileId: String, exportMime: String?, dest: File): String {
        val url: HttpUrl = if (exportMime != null) {
            "$BASE/$fileId/export".toHttpUrl().newBuilder().addQueryParameter("mimeType", exportMime).build()
        } else {
            "$BASE/$fileId".toHttpUrl().newBuilder()
                .addQueryParameter("alt", "media")
                .addQueryParameter("supportsAllDrives", "true").build()
        }
        return execute({ get(url, it) }) { resp ->
            val md = MessageDigest.getInstance("MD5")
            DigestOutputStream(FileOutputStream(dest, false), md).use { out ->
                resp.body!!.byteStream().copyTo(out, 64 * 1024)
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }
    }

    private fun jsonBody(m: FileMeta) = json.encodeToString(FileMeta.serializer(), m)
        .toRequestBody("application/json; charset=utf-8".toMediaType())

    private fun auth(b: Request.Builder, token: String) = b.header("Authorization", "Bearer $token")

    suspend fun createFolder(parentId: String, name: String): String =
        execute({ t ->
            auth(Request.Builder().url("$BASE?supportsAllDrives=true&fields=$FIELDS_ONE"), t)
                .post(jsonBody(FileMeta(name = name, parents = listOf(parentId), mimeType = FOLDER))).build()
        }) { json.decodeFromString<DriveFile>(it.body!!.string()).id }

    /**
     * Creates ([fileId] == null, inside [parentId]) or replaces the content of a file, keeping the
     * local modified time so Drive and other devices agree on "newest".
     */
    suspend fun upload(parentId: String?, fileId: String?, name: String, mime: String, mtimeMs: Long, src: File): DriveFile {
        val create = fileId == null
        val start = (if (create) UPLOAD else "$UPLOAD/$fileId") + "?uploadType=resumable&supportsAllDrives=true&fields=$FIELDS_ONE"
        val meta = FileMeta(
            name = if (create) name else null,
            parents = if (create) listOf(parentId!!) else null,
            modifiedTime = Instant.ofEpochMilli(mtimeMs).toString(),
        )
        val session = execute({ t ->
            auth(Request.Builder().url(start), t)
                .header("X-Upload-Content-Type", mime)
                .header("X-Upload-Content-Length", src.length().toString())
                .method(if (create) "POST" else "PATCH", jsonBody(meta)).build()
        }) { it.header("Location") ?: throw IOException("Drive did not return an upload session") }
        return execute({ t ->
            auth(Request.Builder().url(session), t).put(src.asRequestBody(mime.toMediaType())).build()
        }) { json.decodeFromString<DriveFile>(it.body!!.string()) }
    }

    /** Moves a file to the Drive trash (recoverable for 30 days). */
    suspend fun trash(fileId: String) {
        execute({ t ->
            auth(Request.Builder().url("$BASE/$fileId?supportsAllDrives=true&fields=id"), t)
                .patch(jsonBody(FileMeta(trashed = true))).build()
        }) { it.body?.close() }
    }

    private fun get(url: HttpUrl, token: String) =
        Request.Builder().url(url).header("Authorization", "Bearer $token").build()

    private suspend fun <T> execute(build: (String) -> Request, handle: (Response) -> T): T =
        withContext(Dispatchers.IO) { executeLoop(build, handle) }

    private suspend fun <T> executeLoop(build: (String) -> Request, handle: (Response) -> T): T {
        var token = tokens.token()
        var refreshed = false
        var attempt = 0
        while (true) {
            coroutineContext.ensureActive()
            val outcome: Outcome<T> = try {
                http.newCall(build(token)).execute().use { r ->
                    if (r.isSuccessful) Outcome.Ok(handle(r))
                    else Outcome.Fail(r.code, r.header("Retry-After")?.toLongOrNull(), r.body?.string()?.take(400).orEmpty())
                }
            } catch (e: IOException) {
                if (++attempt >= MAX_ATTEMPTS) throw e
                delay(backoffMs(attempt))
                continue
            }
            when (outcome) {
                is Outcome.Ok -> return outcome.value
                is Outcome.Fail -> when {
                    outcome.code == 401 && !refreshed -> {
                        refreshed = true
                        tokens.invalidate(token)
                        token = tokens.token()
                    }
                    isRetryable(outcome) && ++attempt < MAX_ATTEMPTS ->
                        delay(outcome.retryAfterSec?.times(1000) ?: backoffMs(attempt))
                    else -> throw DriveException(outcome.code, describe(outcome))
                }
            }
        }
    }

    private fun isRetryable(f: Outcome.Fail) =
        f.code in setOf(429, 500, 502, 503, 504) || (f.code == 403 && f.body.contains("ateLimit", true))

    private fun backoffMs(attempt: Int) = minOf(1000L shl attempt, 30_000L)

    private fun describe(f: Outcome.Fail) = when (f.code) {
        401 -> "Google rejected the access token. Reconnect your account."
        403 -> "Access denied by Drive (${f.body.substringAfter("\"message\": \"", "").substringBefore('"').ifBlank { "forbidden" }})"
        404 -> "Not found in Drive (deleted, or you no longer have access)"
        else -> "Drive error ${f.code}"
    }

    companion object {
        const val FOLDER = "application/vnd.google-apps.folder"
        private const val BASE = "https://www.googleapis.com/drive/v3/files"
        private const val UPLOAD = "https://www.googleapis.com/upload/drive/v3/files"
        private const val FIELDS_ONE = "id,name,mimeType,md5Checksum,modifiedTime,size"
        private const val MAX_ATTEMPTS = 5
        private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
        private val http: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}
