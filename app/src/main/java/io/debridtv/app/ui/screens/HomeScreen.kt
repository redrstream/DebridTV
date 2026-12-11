package io.debridtv.app.ui.screens

import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import io.debridtv.app.domain.MediaRepository
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.imageLoader
import coil.request.ImageRequest
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.animation.core.tween
import kotlinx.coroutines.withTimeoutOrNull
import io.debridtv.app.data.catalogs.StreamingCatalogService
import io.debridtv.app.data.catalogs.StreamingService
import io.debridtv.app.data.cinemeta.Meta
import io.debridtv.app.data.prefs.SimklStatus
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavHostController
import io.debridtv.app.data.alldebrid.MagnetInfo
import io.debridtv.app.di.ServiceLocator
import io.debridtv.app.ui.Routes
import io.debridtv.app.ui.components.CardItem
import io.debridtv.app.ui.components.MediaRow
import io.debridtv.app.ui.components.SectionHeader
import io.debridtv.app.ui.components.TvButton
import io.debridtv.app.ui.components.TvGhostButton
import io.debridtv.app.ui.components.TvOutlinedButton
import io.debridtv.app.ui.components.toCard
import io.debridtv.app.ui.player.PlayerActivity

// SimKL pull cadence. The PRIMARY, cheap trigger is app-resume (walking up to / waking
// the TV) — that's one call per arrival. BACKSTOP_MS is only a slow safety net for a TV
// left awake and parked on Home the whole time; at 5 min, 15 min of idle browsing is
// just ~3 calls. MIN_INTERVAL_MS is the wall-clock floor SimklClient honours so rapid
// nav in/out of Home can't spam. This keeps a few-TV household far under SimKL's
// ~1000 req/day client cap. Lower BACKSTOP_MS for snappier parked-TV refresh at more cost.
private const val FOREGROUND_PULL_BACKSTOP_MS = 5 * 60 * 1000L
private const val FOREGROUND_PULL_MIN_INTERVAL_MS = 20_000L

// Home posters are a touch smaller than elsewhere so a full row plus its header fits
// in the space below the hero panel (and more of each row is visible at once). Other
// screens (Search / Library) keep MediaRow's default 140×200.
private val HOME_CARD_W = 116.dp
private val HOME_CARD_H = 166.dp

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(nav: NavHostController) {
    val repo = ServiceLocator.mediaRepo
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val apiKey by ServiceLocator.settings.apiKey.collectAsState(initial = null)
    val preferSurround by ServiceLocator.settings.preferSurround.collectAsState(initial = true)
    val history by ServiceLocator.history.history.collectAsState(initial = emptyList())
    val simklStatus by ServiceLocator.settings.simklStatus.collectAsState(initial = SimklStatus())
    val simklConnected by ServiceLocator.settings.simklConnected.collectAsState(initial = false)
    var removeTarget by remember { mutableStateOf<CardItem?>(null) }
    var busy by remember { mutableStateOf(false) }

    var movies by remember { mutableStateOf<List<CardItem>>(emptyList()) }
    var series by remember { mutableStateOf<List<CardItem>>(emptyList()) }
    var rowsState by remember { mutableStateOf(HomeLoad.LOADING) }
    val retryFocus = remember { FocusRequester() }

    // The title shown in the hero panel — whichever poster currently holds focus.
    // Display-only; it never affects focus, so D-pad navigation is untouched.
    var featured by remember { mutableStateOf<CardItem?>(null) }
    var featuredMeta by remember { mutableStateOf<Meta?>(null) }
    // What the hero actually shows: a title + its metadata, swapped together only once
    // both are ready (see the LaunchedEffect on featured), so it never shows half-loaded.
    var hero by remember { mutableStateOf<HeroState?>(null) }
    // Cache metadata by title so re-focusing an already-seen poster is instant.
    val metaCache = remember { mutableStateMapOf<String, Meta>() }

    // Pull cross-device resume points from SimKL (if connected + enabled) so
    // Continue Watching reflects what you were watching on another TV. Best-effort
    // and off the UI thread; the history Flow above updates reactively as entries
    // are merged in.
    //
    // A TV is often left sitting on this screen while you watch in another room, so a
    // one-shot pull on first composition goes stale. Primary trigger: pull on every
    // app-resume (walking up / waking the TV from screensaver) — one cheap call per
    // arrival, which covers the normal room-to-room case. A slow backstop timer also
    // pulls while Home stays foregrounded so a TV parked awake still catches up. A
    // wall-clock floor in SimklClient dedupes the two and stops rapid re-entry spam.
    fun syncSimkl() {
        // Resume points (in-progress) + watched/finished state, so all three look the
        // same on every TV. Both are throttled and best-effort inside SimklClient.
        // (MainActivity also syncs on every app resume, whatever screen is showing.)
        ServiceLocator.simkl.syncNow(FOREGROUND_PULL_MIN_INTERVAL_MS)
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) syncSimkl()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(Unit) {
        while (true) {
            delay(FOREGROUND_PULL_BACKSTOP_MS)
            syncSimkl()
        }
    }

    // When the error appears, put focus on Retry so it's actionable with one press
    // (the nav bar above doesn't hand focus down to it otherwise).
    LaunchedEffect(rowsState) {
        if (rowsState == HomeLoad.ERROR) {
            delay(100)
            runCatching { retryFocus.requestFocus() }
        }
    }

    // Fetch the Popular rows. repo.popular() swallows network errors into an empty
    // list, so "both empty" is treated as a failure we can surface + retry.
    suspend fun fetchRows() {
        rowsState = HomeLoad.LOADING
        val m = repo.popular("movie").map { it.toCard("movie") }
        val s = repo.popular("series").map { it.toCard("series") }
        movies = m
        series = s
        rowsState = if (m.isEmpty() && s.isEmpty()) HomeLoad.ERROR else HomeLoad.READY
    }

    // Continue Watching entries played from the Library have no IMDb detail page;
    // resolve them by magnet id and jump straight back into playback.
    fun playDebrid(card: CardItem) {
        val magnetId = card.id.substringAfter(":").toLongOrNull() ?: return
        busy = true
        scope.launch {
            try {
                val start = ServiceLocator.history.get(card.id)?.positionMs ?: 0L
                val resolved = ServiceLocator.resolver
                    .resolveReadyMagnet(MagnetInfo(id = magnetId, filename = card.title))
                busy = false
                PlayerActivity.start(
                    context = context,
                    url = resolved.url,
                    title = card.title,
                    key = card.id,
                    type = "debrid",
                    poster = null,
                    startMs = start,
                    preferSurround = preferSurround
                )
            } catch (e: Exception) {
                busy = false
                Toast.makeText(context, e.message ?: "Failed to play", Toast.LENGTH_LONG).show()
            }
        }
    }

    // Cards for the on-demand rows (Top 10 + genres), keyed by row. Held HERE, not
    // inside each row: LazyColumn disposes rows that leave the screen, and focus search
    // (D-pad Down) composes the next off-screen row on the spot. If that row had to
    // start loading then, it had no cards to land on → Down did nothing, and the failed
    // search disposed it again, cancelling the fetch (stuck on a slow connection).
    // Loading in the screen's scope + keeping results here means a row that comes back
    // shows its cards immediately, and fetches are never cancelled mid-way.
    val rowData = remember { mutableStateMapOf<String, List<CardItem>>() }
    val rowStarted = remember { mutableSetOf<String>() }
    fun ensureLoaded(index: Int) {
        // This row plus the next two, so the one below is ready before you get there.
        for (i in index..minOf(index + 2, LAZY_ROWS.lastIndex)) {
            val def = LAZY_ROWS[i]
            if (!rowStarted.add(def.key)) continue
            scope.launch {
                var cards = emptyList<CardItem>()
                // A few tries so a network blip doesn't leave a permanently blank row.
                for (attempt in 0 until 3) {
                    cards = runCatching { def.load(repo) }.getOrDefault(emptyList())
                    if (cards.isNotEmpty()) break
                    delay(2000)
                }
                // Warm the posters a screen-width's worth deep into Coil's memory cache,
                // so when this row glides into view they're drawn instantly instead of
                // fading in mid-scroll (which made row changes look stuttery).
                cards.take(POSTER_PREFETCH).forEach { c ->
                    c.poster?.takeIf { it.isNotBlank() }?.let { url ->
                        context.imageLoader.enqueue(ImageRequest.Builder(context).data(url).build())
                    }
                }
                rowData[def.key] = cards
            }
        }
    }
    // Warm the first on-demand rows as soon as Home's top rows are in.
    LaunchedEffect(rowsState) { if (rowsState == HomeLoad.READY) ensureLoaded(0) }

    // Cold start: try a few times so a transient network blip doesn't leave the
    // home screen permanently blank. After that the user gets a Retry button.
    LaunchedEffect(Unit) {
        repeat(3) {
            fetchRows()
            if (rowsState == HomeLoad.READY) return@LaunchedEffect
            delay(1500)
        }
    }

    // Build the Continue Watching row.
    //  • Movies / Library (debrid) items map 1:1 from their entry, and only while
    //    genuinely in progress (not finished/marked, >2% watched).
    //  • Series COLLAPSE to one card per show: after you finish an episode the show
    //    should stay here so you can jump to the NEXT episode. We key the card off
    //    the show id and let DetailScreen's resume logic land on the right episode
    //    (it already rolls forward past a finished episode). A show stays here as
    //    long as it has any activity — an in-progress episode to resume, or a
    //    finished one to advance past. (A fully-finished series lingers until you
    //    long-press → Remove; detecting the finale would need a Cinemeta fetch.)
    val cwList = remember(history) {
        val out = mutableListOf<Triple<CardItem, Float, Long>>()
        history.filter { it.type != "series" }
            .filterNot { it.isWatched }
            .filter { it.progress > 0.02f }
            .forEach { e ->
                out += Triple(CardItem(e.key, e.type, e.title, e.poster), e.progress, e.updatedAt)
            }
        history.filter { it.type == "series" }
            .groupBy { it.key.substringBefore(":") }
            .forEach { (showId, entries) ->
                val latest = entries.maxByOrNull { it.updatedAt } ?: return@forEach
                val resumable = !latest.isWatched && latest.progress > 0.02f
                val showTitle = latest.title.substringBefore(" · ").ifBlank { latest.title }
                out += Triple(
                    CardItem(id = showId, type = "series", title = showTitle, poster = latest.poster),
                    if (resumable) latest.progress else 0f,
                    latest.updatedAt
                )
            }
        out.sortedByDescending { it.third }
    }
    val cwCards = cwList.map { it.first }
    val cwProgress = cwList.associate { (it.first.type + it.first.id) to it.second }

    // Populate the hero the moment Home paints (nothing is focused on cold start):
    // default to the first Continue Watching card, else the first Popular movie.
    LaunchedEffect(cwCards, movies) {
        if (featured == null) featured = cwCards.firstOrNull() ?: movies.firstOrNull()
    }

    // Fetch the focused title's metadata for the hero. Debounced (220ms) so fast
    // scrolling doesn't fire a request per poster; cached so a revisit is instant;
    // and strictly metadata — this NEVER scrapes streams (those still load only when
    // you open a title). Cinemeta /meta is disk-cached (~3h) on top of this.
    //
    // SMOOTHNESS: the hero never blanks. The previous title stays fully on screen until
    // the new one's metadata AND backdrop image are ready (image warmed into Coil's
    // memory cache), then [hero] swaps in one step and the panel crossfades. Before,
    // the panel was cleared while loading, so every Up/Down flashed the top half of the
    // screen empty and the art popped in late.
    LaunchedEffect(featured?.type, featured?.id) {
        val f = featured ?: return@LaunchedEffect
        val ck = f.type + f.id
        var m = metaCache[ck]
        if (m == null) {
            delay(220)          // moving focus again cancels + restarts this first
            m = runCatching { repo.meta(f.type, f.id) }.getOrNull()
            if (m != null) metaCache[ck] = m
        }
        m?.background?.takeIf { it.isNotBlank() }?.let { url ->
            withTimeoutOrNull(2500) {
                runCatching {
                    context.imageLoader.execute(ImageRequest.Builder(context).data(url).build())
                }
            }
        }
        featuredMeta = m
        hero = HeroState(f, m)
    }

    val onFeatured: (CardItem) -> Unit = { featured = it }

    Box(Modifier.fillMaxSize()) {
    // Backdrop art for the focused title, drawn behind the WHOLE screen (not just the
    // hero region) at its natural 16:9 shape anchored to the top, so the top of the
    // picture is always visible and it fades away gradually behind the rows instead of
    // being cropped to its middle and ending at a line.
    Crossfade<HeroState?>(
        targetState = hero,
        animationSpec = tween<Float>(HERO_FADE_MS),
        label = "heroArt"
    ) { h: HeroState? -> HeroBackdrop(meta = h?.meta) }
    Column(Modifier.fillMaxSize()) {
        // Featured/hero region: the top of Home, over the backdrop above, with the
        // focused title's details anchored to its bottom. Display-only (no
        // focusable controls) so it can't trap the D-pad. The notice overlays the art
        // instead of pushing anything down, so the layout is identical whether or not
        // it shows (it's usually absent once a key is saved).
        Box(Modifier.fillMaxWidth().weight(1.0f)) {
            Column(Modifier.fillMaxSize().padding(top = 20.dp)) {
                TopBar(nav, current = Routes.HOME)
                if (apiKey.isNullOrBlank()) {
                    Text(
                        "No AllDebrid API key yet — open Settings to add it before playing.",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)
                    )
                }
                // SimKL rejected the saved sign-in (401) — watch history has stopped
                // syncing until the account is reconnected. Overlays like the notice above.
                if (simklStatus.needsReconnect && simklConnected) {
                    Text(
                        "SimKL needs you to sign in again — watch history isn't syncing. " +
                            "Open Settings → SimKL sync → Disconnect, then Connect SimKL.",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)
                    )
                }
                Spacer(Modifier.weight(1f))
                Crossfade<HeroState?>(
                    targetState = hero,
                    animationSpec = tween<Float>(HERO_FADE_MS),
                    label = "heroText"
                ) { h: HeroState? -> HeroDetails(item = h?.item, meta = h?.meta) }
            }
        }

        // Row scrolling, Netflix-style: the focused row always settles at the SAME
        // height (FOCUSED_CARD_TOP below the list's top) and every Up/Down glides
        // exactly one row with an ease-out. Compose's default scrolls only "as little as
        // needed", so each move travelled a different distance and the row landed at the
        // bottom going down but at the top going up — that's what looked jumpy.
        // The pinned spec must only steer this vertical list, so each row puts the
        // normal spec back for its own horizontal LazyRow (rowSpec below).
        val defaultScrollSpec = LocalBringIntoViewSpec.current
        val pinPx = with(LocalDensity.current) { FOCUSED_CARD_TOP.toPx() }
        val pinnedScrollSpec = remember(pinPx) { PinnedRowScrollSpec(pinPx) }
        val rowSpec: @Composable (@Composable () -> Unit) -> Unit = { content ->
            CompositionLocalProvider(LocalBringIntoViewSpec provides defaultScrollSpec, content = content)
        }

        // Bottom padding so the last row can scroll clear of the screen edge and the
        // focused card in it has room to lift, instead of jamming against the bezel.
        CompositionLocalProvider(LocalBringIntoViewSpec provides pinnedScrollSpec) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1.1f),
            contentPadding = PaddingValues(bottom = 48.dp)
        ) {
            if (cwCards.isNotEmpty()) {
                item { rowSpec {
                    MediaRow(
                        title = "Continue Watching",
                        items = cwCards,
                        progressFor = { card -> cwProgress[card.type + card.id] ?: 0f },
                        onLongClick = { card -> removeTarget = card },
                        onItemFocused = onFeatured,
                        cardWidth = HOME_CARD_W,
                        posterHeight = HOME_CARD_H,
                        onClick = { card ->
                            when (card.type) {
                                // Series cards carry the bare show id; DetailScreen's
                                // resume logic drops us on the next episode to watch.
                                "debrid" -> playDebrid(card)
                                else -> nav.navigate(Routes.detail(card.type, card.id))
                            }
                        }
                    )
                } }
            }
            when (rowsState) {
                HomeLoad.LOADING -> item {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 48.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                        Text(
                            "Loading…",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 16.dp)
                        )
                    }
                }
                HomeLoad.ERROR -> item {
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = 40.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            "Couldn't load — check your connection.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        TvButton(
                            onClick = { scope.launch { fetchRows() } },
                            modifier = Modifier
                                .focusRequester(retryFocus)
                                .padding(top = 12.dp)
                        ) { Text("Retry") }
                    }
                }
                HomeLoad.READY -> {
                    item { rowSpec {
                        MediaRow("Popular Movies", movies, onItemFocused = onFeatured,
                            cardWidth = HOME_CARD_W, posterHeight = HOME_CARD_H) {
                            nav.navigate(Routes.detail(it.type, it.id))
                        }
                    } }
                    item { rowSpec {
                        MediaRow("Popular Series", series, onItemFocused = onFeatured,
                            cardWidth = HOME_CARD_W, posterHeight = HOME_CARD_H) {
                            nav.navigate(Routes.detail(it.type, it.id))
                        }
                    } }
                    // Top 10 rows (per streaming service) then genre rows. Loaded on
                    // demand — a row reaching the screen loads itself plus the next
                    // two — so the first paint stays fast but the row BELOW you is
                    // always ready before you press Down (see ensureLoaded).
                    itemsIndexed(LAZY_ROWS, key = { _, r -> r.key }) { i, r ->
                        LaunchedEffect(r.key) { ensureLoaded(i) }
                        rowSpec {
                            LazyCatalogRow(r.title, rowData[r.key], nav, onFeatured, ranked = r.ranked)
                        }
                    }
                }
            }
        }
        }

        removeTarget?.let { target ->
            AlertDialog(
                onDismissRequest = { removeTarget = null },
                title = { Text("Remove from Continue Watching?") },
                text = { Text(target.title) },
                confirmButton = {
                    TvButton(onClick = {
                        scope.launch {
                            // Series cards represent a whole show (bare id), so clear
                            // every episode entry; others remove their single entry.
                            if (target.type == "series") ServiceLocator.history.removeShow(target.id)
                            else ServiceLocator.history.remove(target.id)
                            // With SimKL on, carry the removal to the other TVs (moves the
                            // title to "dropped" + clears its resume points). No-op when
                            // SimKL is off/not connected, or for Library (non-IMDb) items.
                            ServiceLocator.simkl.fireDismiss(
                                bareId = target.id.substringBefore(":"),
                                isSeries = target.type == "series"
                            )
                        }
                        removeTarget = null
                    }) { Text("Remove") }
                },
                dismissButton = {
                    TvOutlinedButton(onClick = { removeTarget = null }) { Text("Cancel") }
                }
            )
        }
    }

        if (busy) {
            Box(
                Modifier.fillMaxSize().background(Color(0xCC000000)),
                contentAlignment = Alignment.Center
            ) { CircularProgressIndicator(color = MaterialTheme.colorScheme.primary) }
        }
    }
}

private enum class HomeLoad { LOADING, READY, ERROR }

/** The hero's content: a title and its metadata (null if it couldn't be fetched). */
private data class HeroState(val item: CardItem, val meta: Meta?) {
    val key: String get() = item.type + item.id
}

// Where the focused row's posters settle, measured from the top of the rows area: room
// for that row's title above it plus a sliver of the row before (same look as before,
// but now identical going up or down).
private val FOCUSED_CARD_TOP = 85.dp

// Posters per upcoming row to pre-load (about what fits on screen at once).
private const val POSTER_PREFETCH = 9

// One row-to-row glide: quick (v0.1.38 used 320 ms + a long-tail curve - user found it far\n// too slow). Starts moving instantly, short soft landing.
private const val ROW_SCROLL_MS = 180

/** Scrolls so the focused card's top always lands [pinPx] below the list's top. */
@OptIn(ExperimentalFoundationApi::class)
private class PinnedRowScrollSpec(private val pinPx: Float) : BringIntoViewSpec {
    @Suppress("OVERRIDE_DEPRECATION")
    override val scrollAnimationSpec: AnimationSpec<Float> =
        tween(ROW_SCROLL_MS, easing = CubicBezierEasing(0f, 0f, 0.2f, 1f))

    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float =
        offset - pinPx
}

// Hero crossfade length — long enough to read as a smooth dissolve, short enough not
// to lag behind quick D-pad moves.
private const val HERO_FADE_MS = 280

/**
 * Full-bleed backdrop art for the featured title, drawn behind the whole top region
 * (logo, nav, notice, and the details below). Scrims keep the overlaid controls and
 * text readable and dissolve the art into the page at top and bottom, so there's no
 * hard edge. No-op (transparent) until the focused title's [meta] with art loads.
 */
@Composable
private fun HeroBackdrop(meta: Meta?, modifier: Modifier = Modifier) {
    val bg = MaterialTheme.colorScheme.background
    val backdrop = meta?.background
    // Natural 16:9 at full width, top-anchored: the whole picture (top included) shows
    // instead of a centre slice, and its lower part sits behind the rows, fading out.
    Box(modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
        if (!backdrop.isNullOrBlank()) {
            AsyncImage(
                model = backdrop,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alignment = Alignment.TopCenter,
                modifier = Modifier.fillMaxSize()
            )
            // Left scrim so the details column reads over the art.
            Box(
                Modifier.fillMaxSize().background(
                    Brush.horizontalGradient(
                        0f to bg.copy(alpha = 0.92f),
                        0.35f to bg.copy(alpha = 0.68f),
                        0.72f to bg.copy(alpha = 0.12f),
                        1f to Color.Transparent
                    )
                )
            )
            // Light top scrim so the logo / nav read over the art, then a long, eased
            // fade (many stops ≈ a smooth S-curve) that starts just above the rows and
            // dissolves the art into the page — no visible edge anywhere.
            Box(
                Modifier.fillMaxSize().background(
                    Brush.verticalGradient(
                        0f to bg.copy(alpha = 0.70f),
                        0.14f to bg.copy(alpha = 0.22f),
                        0.30f to Color.Transparent,
                        0.40f to bg.copy(alpha = 0.04f),
                        0.50f to bg.copy(alpha = 0.18f),
                        0.60f to bg.copy(alpha = 0.40f),
                        0.70f to bg.copy(alpha = 0.64f),
                        0.80f to bg.copy(alpha = 0.84f),
                        0.90f to bg.copy(alpha = 0.96f),
                        1f to bg
                    )
                )
            )
        }
    }
}

/**
 * The featured title's text block — name, a details line (year · runtime · ★rating ·
 * genres) and a short synopsis — anchored to the bottom of the hero region over the
 * backdrop. The name shows immediately from the focused card; the rest fills in once
 * [meta] loads. Purely presentational (no focusable controls → never traps the D-pad).
 */
@Composable
private fun HeroDetails(item: CardItem?, meta: Meta?, modifier: Modifier = Modifier) {
    if (item == null) return
    Column(
        modifier
            .fillMaxWidth(0.62f)
            .padding(start = 40.dp, end = 24.dp, bottom = 18.dp)
    ) {
        Text(
            if ((meta?.type ?: item.type) == "series") "SERIES" else "FILM",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary
        )
        Text(
            meta?.name?.ifBlank { item.title } ?: item.title,
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp)
        )
        val sub = listOfNotNull(
            meta?.releaseInfo,
            meta?.runtime,
            meta?.imdbRating?.let { "★ $it" },
            meta?.genres?.take(3)?.joinToString(" · ")?.ifBlank { null }
        ).joinToString("   ·   ")
        if (sub.isNotBlank()) {
            Text(
                sub,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 10.dp)
            )
        }
        meta?.description?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 10.dp)
            )
        }
    }
}

@Composable
fun TopBar(nav: NavHostController, current: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (current != Routes.HOME) {
            TvGhostButton(onClick = { nav.popBackStack() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back",
                    modifier = Modifier.padding(end = 6.dp))
                Text("Back")
            }
        }
        Text(
            "DebridTV",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(end = 24.dp)
        )
        NavButton("Search", Icons.Filled.Search) {
            if (current != Routes.SEARCH) nav.navigate(Routes.SEARCH)
        }
        NavButton("Library", Icons.Filled.VideoLibrary) {
            if (current != Routes.LIBRARY) nav.navigate(Routes.LIBRARY)
        }
        NavButton("Settings", Icons.Filled.Settings) {
            if (current != Routes.SETTINGS) nav.navigate(Routes.SETTINGS)
        }
    }
}

@Composable
private fun NavButton(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
    TvGhostButton(onClick = onClick) {
        Icon(icon, contentDescription = null, modifier = Modifier.padding(end = 6.dp))
        Text(label)
    }
}

// Lazy genre rows shown under the Popular rows on Home. Each fetches from Cinemeta
// only when scrolled into view, and MediaRow renders nothing until data arrives —
// so they add no cost to the home screen's initial load.
private data class GenreRowDef(val title: String, val type: String, val genre: String)

private val GENRE_ROWS = listOf(
    GenreRowDef("Action Movies", "movie", "Action"),
    GenreRowDef("Comedy Movies", "movie", "Comedy"),
    GenreRowDef("Sci-Fi Movies", "movie", "Sci-Fi"),
    GenreRowDef("Drama Series", "series", "Drama"),
    GenreRowDef("Animation", "movie", "Animation")
)

// Netflix-style Top 10 rows: for each service, its top shows then its top movies.
private data class Top10RowDef(val service: StreamingService, val type: String) {
    val title get() = "Top 10 ${if (type == "series") "Shows" else "Movies"} on ${service.label}"
}

private val TOP10_ROWS = StreamingCatalogService.SERVICES.flatMap { s ->
    listOf(Top10RowDef(s, "series"), Top10RowDef(s, "movie"))
}

/** One on-demand Home row: Top 10 rows first, then the genre rows, in screen order. */
private class LazyRowDef(
    val key: String,
    val title: String,
    val ranked: Boolean,
    val load: suspend (MediaRepository) -> List<CardItem>
)

private val LAZY_ROWS: List<LazyRowDef> =
    TOP10_ROWS.map { r ->
        LazyRowDef("top10" + r.service.id + r.type, r.title, ranked = true) { repo ->
            repo.topOn(r.service.id, r.type).map { it.toCard(r.type) }
        }
    } + GENRE_ROWS.map { g ->
        LazyRowDef("genre" + g.type + g.genre, g.title, ranked = false) { repo ->
            repo.byGenre(g.type, g.genre).map { it.toCard(g.type) }
        }
    }

/** A Home row whose cards are loaded by HomeScreen; [items] null = still loading. */
@Composable
private fun LazyCatalogRow(
    title: String,
    items: List<CardItem>?,
    nav: NavHostController,
    onItemFocused: ((CardItem) -> Unit)? = null,
    ranked: Boolean = false
) {
    // While loading we must NOT render a zero-height row: reserve the row's height so
    // the layout stays stable and the row can be scrolled to.
    when (val loaded = items) {
        null -> {
            // Loading placeholder: shows the title immediately and reserves a
            // row's worth of height so the layout stays stable and the fetch
            // isn't cancelled by recycling. Cards pop in when they arrive.
            Column(Modifier.padding(vertical = 10.dp)) {
                SectionHeader(
                    title = title,
                    modifier = Modifier.padding(start = 24.dp, bottom = 6.dp)
                )
                Spacer(Modifier.fillMaxWidth().height(200.dp))
            }
        }
        else -> if (loaded.isNotEmpty()) {
            MediaRow(title, loaded, onItemFocused = onItemFocused,
                cardWidth = HOME_CARD_W, posterHeight = HOME_CARD_H, ranked = ranked) {
                nav.navigate(Routes.detail(it.type, it.id))
            }
        }
    }
}
