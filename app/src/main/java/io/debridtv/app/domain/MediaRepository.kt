package io.debridtv.app.domain

import io.debridtv.app.data.catalogs.StreamingCatalogApi
import io.debridtv.app.data.cinemeta.CinemetaApi
import io.debridtv.app.data.cinemeta.Meta
import io.debridtv.app.data.scraper.SourceProvider
import io.debridtv.app.data.scraper.SourceRequest
import io.debridtv.app.data.subtitles.OpenSubtitlesApi
import io.debridtv.app.data.subtitles.SubtitleTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/** Facade over metadata (Cinemeta) and source scraping (pluggable providers). */
class MediaRepository(
    private val cinemeta: CinemetaApi,
    private val providers: List<SourceProvider>,
    private val openSubtitles: OpenSubtitlesApi,
    private val streaming: StreamingCatalogApi
) {
    suspend fun popular(type: String): List<Meta> = withContext(Dispatchers.IO) {
        runCatching { cinemeta.popular(type).metas }.getOrDefault(emptyList())
    }

    /** Top [limit] trending titles on a streaming service (e.g. "nfx" = Netflix).
     *  IMDb-keyed only (so they open in Detail). Empty on any failure. */
    suspend fun topOn(service: String, type: String, limit: Int = 10): List<Meta> =
        withContext(Dispatchers.IO) {
            runCatching { streaming.catalog(type, service).metas }
                .getOrDefault(emptyList())
                .filter { it.id.startsWith("tt") }
                .distinctBy { it.id }
                .take(limit)
        }

    /**
     * Live check of every torrent source + the two catalogs, for the Settings status
     * panel. Each source is asked for a well-known movie AND a well-known episode (some
     * only do one kind), all in parallel. Uncached, so it reflects right now.
     */
    suspend fun checkHealth(): List<ServiceHealth> = coroutineScope {
        val movie = SourceRequest(type = "movie", imdbId = "tt0111161",
            title = "The Shawshank Redemption", year = 1994)
        // Severance S2E10: on every source incl. EZTV (which lacks e.g. Breaking Bad).
        val episode = SourceRequest(type = "series", imdbId = "tt11280740",
            season = 2, episode = 10, title = "Severance")

        val sourceChecks = providers.map { p ->
            async(Dispatchers.IO) {
                val start = System.currentTimeMillis()
                val m = async { runCatching { p.fetch(movie) } }
                val e = async { runCatching { p.fetch(episode) } }
                val results = listOf(m.await(), e.await())
                val ms = System.currentTimeMillis() - start
                val count = results.sumOf { it.getOrNull()?.size ?: 0 }
                val error = results.firstNotNullOfOrNull { it.exceptionOrNull() }
                ServiceHealth(
                    name = p.name,
                    kind = "Source",
                    state = when {
                        count > 0 -> HealthState.WORKING
                        error != null -> HealthState.DOWN
                        else -> HealthState.EMPTY
                    },
                    detail = when {
                        count > 0 -> "$count results · ${ms} ms"
                        error != null -> friendlyNetError(error)
                        else -> "Responded but returned nothing"
                    }
                )
            }
        }
        val catalogChecks = listOf(
            "Cinemeta (titles & posters)" to suspend { cinemeta.popularLive("movie").metas.size },
            "Streaming Top 10" to suspend { streaming.catalogLive("series", "nfx").metas.size }
        ).map { (name, call) ->
            async(Dispatchers.IO) {
                val start = System.currentTimeMillis()
                val r = runCatching { call() }
                val ms = System.currentTimeMillis() - start
                val n = r.getOrNull() ?: 0
                ServiceHealth(
                    name = name,
                    kind = "Catalog",
                    state = when {
                        n > 0 -> HealthState.WORKING
                        r.isFailure -> HealthState.DOWN
                        else -> HealthState.EMPTY
                    },
                    detail = r.exceptionOrNull()?.let { friendlyNetError(it) }
                        ?: if (n > 0) "$n titles · ${ms} ms" else "Responded but returned nothing"
                )
            }
        }
        (sourceChecks + catalogChecks).awaitAll()
    }

    /** Popular titles of a given genre (e.g. "Action"). Empty on any failure. */
    suspend fun byGenre(type: String, genre: String): List<Meta> = withContext(Dispatchers.IO) {
        runCatching { cinemeta.byGenre(type, genre).metas }.getOrDefault(emptyList())
    }

    /**
     * Searches movies + series in parallel. Throws only when BOTH calls fail
     * (i.e. a real network error) so the UI can tell "no matches" apart from
     * "couldn't reach the server"; a partial failure still returns what it got.
     */
    suspend fun search(query: String): List<Meta> = coroutineScope {
        val movies = async(Dispatchers.IO) { runCatching { cinemeta.search("movie", query).metas } }
        val series = async(Dispatchers.IO) { runCatching { cinemeta.search("series", query).metas } }
        val m = movies.await()
        val s = series.await()
        if (m.isFailure && s.isFailure) {
            throw m.exceptionOrNull() ?: s.exceptionOrNull() ?: IllegalStateException("Search failed")
        }
        m.getOrDefault(emptyList()) + s.getOrDefault(emptyList())
    }

    suspend fun meta(type: String, id: String): Meta? = withContext(Dispatchers.IO) {
        runCatching { cinemeta.meta(type, id).meta }.getOrNull()
    }

    /**
     * Runs every provider concurrently, merges the results, de-dupes by
     * infoHash (keeping the best-seeded copy) and ranks by quality then seeders.
     * A provider that throws contributes nothing rather than failing the whole
     * search.
     */
    suspend fun sources(request: SourceRequest): List<StreamSource> = coroutineScope {
        val perProvider = providers.map { provider ->
            async(Dispatchers.IO) {
                runCatching { provider.fetch(request) }.getOrDefault(emptyList())
            }
        }.awaitAll()

        perProvider.flatten()
            .filter { it.infoHash.length == 40 || it.infoHash.length == 32 }
            .groupBy { it.infoHash }
            .map { (_, group) -> group.maxByOrNull { it.seeders ?: 0 } ?: group.first() }
            .sortedWith(
                compareByDescending<StreamSource> { it.qualityRank }
                    .thenByDescending { it.seeders ?: 0 }
            )
            .take(MAX_SOURCES)
    }

    /** Subtitle tracks for a movie/episode (id = "tt123" or "tt123:1:2"). */
    suspend fun subtitles(type: String, id: String): List<SubtitleTrack> =
        withContext(Dispatchers.IO) {
            runCatching { openSubtitles.get(type, id).subtitles }
                .getOrDefault(emptyList())
                .filter { it.url.isNotBlank() }
                .take(MAX_SUBTITLES)
        }

    private companion object {
        const val MAX_SOURCES = 100
        const val MAX_SUBTITLES = 40
    }
}

enum class HealthState { WORKING, EMPTY, DOWN }

/** One line of the Settings → Sources status panel. */
data class ServiceHealth(val name: String, val kind: String, val state: HealthState, val detail: String)

/** Plain-language reason a service couldn't be reached. */
private fun friendlyNetError(t: Throwable): String = when (t) {
    is java.net.UnknownHostException -> "Server not found (site may be offline or moved)"
    is java.net.SocketTimeoutException -> "Timed out"
    is java.net.ConnectException -> "Connection refused"
    is javax.net.ssl.SSLException -> "Secure connection failed"
    is retrofit2.HttpException -> "Server error (HTTP ${t.code()})"
    is kotlinx.serialization.SerializationException -> "Unexpected response format"
    else -> t.message?.take(80) ?: t::class.java.simpleName
}
