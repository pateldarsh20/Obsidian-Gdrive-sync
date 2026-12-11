package com.obsidian.drivesync.drive

import android.content.Context
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/** Thrown when Google needs the user to (re)grant access interactively. */
class AuthRequiredException(message: String = "Google access needs to be re-authorized. Open the app and tap Connect.") :
    Exception(message)

class AuthManager(private val context: Context) {
    private val client get() = Identity.getAuthorizationClient(context)

    private val request = AuthorizationRequest.builder()
        .setRequestedScopes(listOf(Scope(DRIVE_READONLY)))
        .build()

    suspend fun authorize(): AuthorizationResult = client.authorize(request).await()

    /** Used by background work: never shows UI, throws if consent is missing. */
    val tokenProvider = object : DriveClient.TokenProvider {
        override suspend fun token(): String {
            val r = authorize()
            if (r.hasResolution()) throw AuthRequiredException()
            return r.accessToken ?: throw AuthRequiredException()
        }

        override suspend fun invalidate(token: String) {
            withContext(Dispatchers.IO) { runCatching { GoogleAuthUtil.clearToken(context, token) } }
        }
    }

    companion object {
        const val DRIVE_READONLY = "https://www.googleapis.com/auth/drive.readonly"
    }
}
