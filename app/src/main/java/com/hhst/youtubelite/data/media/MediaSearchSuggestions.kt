package com.hhst.youtubelite.data.media

import com.liskovsoft.youtubeapi.videoinfo.V2.SearchHistory
import com.liskovsoft.youtubeapi.videoinfo.V2.SearchHistoryStore
import com.liskovsoft.youtubeapi.videoinfo.V2.loadSearchSuggestions
import com.hhst.youtubelite.core.PreferenceStore
import com.liskovsoft.youtubeapi.videoinfo.V2.RequestContext
import kotlinx.coroutines.CancellationException
import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray

class PreferenceSearchHistoryStore(private val kv: PreferenceStore) : SearchHistoryStore {
    private fun key(account: String) = "search_history:$account"
    @Synchronized override fun read(account: String): List<String> =
        kv.readString(key(account))?.split('\n')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
    @Synchronized override fun write(account: String, entries: List<String>) {
        if (entries.isEmpty()) kv.remove(key(account))
        else kv.putString(key(account), entries.joinToString("\n"))
    }
}

/** One rendered search-panel row set: locally-stored history matches first, then server suggestions. */
data class SearchRowSet(val history: List<String>, val suggestions: List<String>)

internal fun mergeSearchRows(history: List<String>, remote: List<String>, query: String, cap: Int = 10): SearchRowSet {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return SearchRowSet(history.take(cap), emptyList())
    val matching = history.filter { it.startsWith(trimmed, ignoreCase = true) }.distinct().take(3)
    val rest = remote.filter { candidate -> matching.none { it.equals(candidate, true) } }
        .distinct().take((cap - matching.size).coerceAtLeast(0))
    return SearchRowSet(matching, rest)
}

/** Best-effort server suggestions; failures degrade to an empty remote list — the panel never errors over them. */
class MediaSearchSuggestions(private val client: MediaClient, kv: PreferenceStore,
    private val privateBrowsing: () -> Boolean = { false },
    private val identity: () -> RequestContext = MediaSession::snapshot) {
    private val history = SearchHistory(PreferenceSearchHistoryStore(kv))

    /** Local rows are ready while the debounced remote request is still pending. */
    fun localRows(query: String): SearchRowSet {
        val captured = identity()
        val rows = mergeSearchRows(history.read(captured), emptyList(), query)
        return if (isCurrent(captured)) rows else SearchRowSet(emptyList(), emptyList())
    }

    suspend fun rows(query: String): SearchRowSet {
        val captured = identity()
        val local = history.read(captured)
        val trimmed = query.trim()
        val remote = if (trimmed.isEmpty()) emptyList() else {
            val fromCore = try {
                client.read { context, http ->
                    if (context.generation != captured.generation || context.accountId != captured.accountId ||
                        context.onBehalfOfUser != captured.onBehalfOfUser || context.signedIn != captured.signedIn)
                        throw CancellationException("Session changed")
                    loadSearchSuggestions(trimmed, context, http).value.orEmpty()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Log.w("SearchSuggest", "Core suggestions failed: ${e.javaClass.simpleName}: ${e.message}")
                emptyList()
            }
            if (fromCore.isNotEmpty()) fromCore else fetchPublicSuggestions(trimmed)
        }
        if (!isCurrent(captured)) throw CancellationException("Session changed")
        return mergeSearchRows(local, remote, trimmed)
    }

    private fun isCurrent(captured: RequestContext): Boolean {
        val current = identity()
        return current.generation == captured.generation && current.accountId == captured.accountId &&
            current.onBehalfOfUser == captured.onBehalfOfUser && current.signedIn == captured.signedIn
    }

    fun record(query: String) {
        // Read the live switch at the write boundary; existing history remains usable.
        if (query.isBlank() || privateBrowsing()) return
        history.record(query, identity())
    }

    private suspend fun fetchPublicSuggestions(query: String): List<String> = withContext(Dispatchers.IO) {
        val locale = Locale.getDefault()
        val hl = locale.language.takeIf { it.isNotBlank() } ?: "en"
        val gl = locale.country.takeIf { it.length == 2 } ?: ""
        val encoded = URLEncoder.encode(query, "UTF-8")
        val glParam = if (gl.isNotEmpty()) "&gl=$gl" else ""
        val endpoint = "https://suggestqueries.google.com/complete/search?client=firefox&ds=yt&hl=$hl$glParam&q=$encoded"
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 3500
                readTimeout = 3500
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode !in 200..299) {
                Log.w("SearchSuggest", "Public suggestions HTTP ${conn.responseCode}")
                return@withContext emptyList()
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val arr = JSONArray(body).optJSONArray(1) ?: return@withContext emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val item = arr.optString(i).trim()
                    if (item.isNotEmpty()) add(item)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w("SearchSuggest", "Public suggestions failed: ${e.javaClass.simpleName}: ${e.message}")
            emptyList()
        } finally {
            conn?.disconnect()
        }
    }

    fun remove(entry: String) {
        history.remove(entry, identity())
    }
}
