package io.debridtv.app.data.catalogs

import io.debridtv.app.data.cinemeta.CatalogResponse
import io.debridtv.app.data.net.Net
import retrofit2.http.GET
import retrofit2.http.Headers
import retrofit2.http.Path

/**
 * "Streaming Catalogs" — the public, keyless Stremio add-on that lists what's
 * trending on each streaming service. Returns Cinemeta-shaped metas keyed by IMDb id
 * (tt…), so cards open straight into the normal Detail/sources flow.
 * Service ids: nfx Netflix, amp Prime Video, dnp Disney+, atp Apple TV+, hbm HBO Max.
 * If this add-on ever moves, only BASE below needs to change.
 */
interface StreamingCatalogApi {
    @GET("catalog/{type}/{service}.json")
    suspend fun catalog(
        @Path("type") type: String,
        @Path("service") service: String
    ): CatalogResponse

    /** Same as [catalog] but skips the disk cache — for the Settings live status check. */
    @Headers("Cache-Control: no-cache")
    @GET("catalog/{type}/{service}.json")
    suspend fun catalogLive(
        @Path("type") type: String,
        @Path("service") service: String
    ): CatalogResponse
}

/** A streaming service we show Top 10 rows for, in Home order. */
data class StreamingService(val id: String, val label: String)

object StreamingCatalogService {
    const val HOST = "7a82163c306e-stremio-netflix-catalog-addon.baby-beamup.club"
    private const val BASE = "https://$HOST/"

    val SERVICES = listOf(
        StreamingService("nfx", "Netflix"),
        StreamingService("amp", "Prime Video"),
        StreamingService("dnp", "Disney+"),
        StreamingService("atp", "Apple TV+"),
        StreamingService("hbm", "HBO Max")
    )

    // Disk-cached like Cinemeta (see Net.maxAgeSeconds) so Home doesn't refetch on every visit.
    val api: StreamingCatalogApi by lazy {
        Net.retrofitCached(BASE).create(StreamingCatalogApi::class.java)
    }
}
