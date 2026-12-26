package com.blocker.app.updater

import android.util.Log
import com.blocker.app.BuildConfig
import com.blocker.app.data.BlockerPreferences
import com.blocker.app.data.RemoteConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

sealed class RemoteConfigSyncResult {
    data class Updated(val config: RemoteConfig) : RemoteConfigSyncResult()
    data object UpToDate : RemoteConfigSyncResult()
    data object MissingToken : RemoteConfigSyncResult()
    data class Error(val message: String) : RemoteConfigSyncResult()
}

/**
 * Fetches `blocker_remote_config.json` from `Papa-Ndiasse/Blocker` (branch `main`) via the
 * GitHub Contents API with ETag (`If-None-Match`) caching (~500 bytes on change, 0 bytes body on 304).
 *
 * Allows updating rules, unblocking quarantined apps/sites, adding immune/blocked apps or domains,
 * and toggling features remotely from GitHub WITHOUT recompiling the APK.
 */
class GitHubRemoteConfigFetcher(
    private val preferences: BlockerPreferences,
    private val onConfigApplied: (() -> Unit)? = null
) {
    suspend fun fetchAndApply(forceFresh: Boolean = false): RemoteConfigSyncResult = withContext(Dispatchers.IO) {
        val token = resolveAuthToken()
        val apiUrl = "https://api.github.com/repos/${BuildConfig.GITHUB_REPO}/contents/$REMOTE_CONFIG_PATH?ref=main"
        val cachedEtag = if (forceFresh) "" else preferences.getRemoteConfigEtag()

        val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 12_000
            setRequestProperty("Accept", "application/vnd.github.raw+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", "Blocker-Android/${BuildConfig.VERSION_NAME}")
            if (token.isNotEmpty()) {
                setRequestProperty("Authorization", "Bearer $token")
            }
            if (cachedEtag.isNotEmpty()) {
                setRequestProperty("If-None-Match", cachedEtag)
            }
        }

        return@withContext try {
            val nowMs = System.currentTimeMillis()
            when (val code = conn.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> {
                    preferences.recordRemoteConfigNotModified(nowMs)
                    RemoteConfigSyncResult.UpToDate
                }
                in 200..299 -> {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val parsed = RemoteConfig.parseJson(body)
                        ?: return@withContext RemoteConfigSyncResult.Error("Format JSON invalide dans $REMOTE_CONFIG_PATH")
                    val newEtag = conn.getHeaderField("ETag")
                    preferences.saveRemoteConfig(parsed, newEtag, nowMs)
                    runCatching { onConfigApplied?.invoke() }
                    Log.i(TAG, "Applied remote config from GitHub (updatedAt=${parsed.updatedAt})")
                    RemoteConfigSyncResult.Updated(parsed)
                }
                HttpURLConnection.HTTP_UNAUTHORIZED, HttpURLConnection.HTTP_NOT_FOUND -> {
                    if (token.isEmpty()) {
                        RemoteConfigSyncResult.MissingToken
                    } else {
                        RemoteConfigSyncResult.Error("Accès refusé (HTTP $code) — vérifiez le droit Contents: Read-only du token")
                    }
                }
                else -> {
                    RemoteConfigSyncResult.Error("Erreur GitHub HTTP $code")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Remote config sync failed: ${e.message}")
            RemoteConfigSyncResult.Error(e.message ?: e.javaClass.simpleName)
        } finally {
            conn.disconnect()
        }
    }

    private fun resolveAuthToken(): String {
        val saved = preferences.githubUpdateToken.value.trim()
        if (saved.isNotEmpty()) return saved
        return BuildConfig.GITHUB_UPDATE_TOKEN.trim()
    }

    companion object {
        private const val TAG = "BlockerRemoteConfig"
        const val REMOTE_CONFIG_PATH = "blocker_remote_config.json"
    }
}
