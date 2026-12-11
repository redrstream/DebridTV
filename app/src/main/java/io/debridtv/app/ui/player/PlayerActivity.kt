package io.debridtv.app.ui.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.SingleSampleMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerView
import io.debridtv.app.R
import io.debridtv.app.data.prefs.HistoryEntry
import io.debridtv.app.data.scraper.SourceRequest
import io.debridtv.app.di.ServiceLocator
import io.debridtv.app.domain.StreamSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@OptIn(markerClass = [UnstableApi::class])
class PlayerActivity : ComponentActivity() {

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var statusText: TextView
    private lateinit var errorPanel: LinearLayout
    private lateinit var errorText: TextView
    private lateinit var errorBackBtn: Button
    private lateinit var upNextPanel: LinearLayout
    private lateinit var upNextText: TextView
    private lateinit var upNextPlay: Button
    private lateinit var upNextCancel: Button
    private val handler = Handler(Looper.getMainLooper())

    private var url: String = ""
    private lateinit var title: String
    private lateinit var key: String
    private lateinit var type: String
    private var poster: String? = null
    private var startMs: Long = 0
    private var preferSurround: Boolean = true
    private var subtitleUrls: List<String> = emptyList()
    private var subtitleLangs: List<String> = emptyList()
    private var dataSourceFactory: DefaultDataSource.Factory? = null

    // Ranked candidate sources for the current title, so a dead/broken source can
    // fall back to the next one without kicking the user back to the source list.
    private var srcHashes: List<String> = emptyList()
    private var srcNames: List<String> = emptyList()
    private var srcFileIdx: List<Int> = emptyList()
    private var epSeason: Int = -1
    private var epEpisode: Int = -1
    private var currentIndex: Int = 0
    private val triedIndices = mutableSetOf<Int>()
    private var fallbackJob: Job? = null

    // Prefer re-unlocking the source the user actually picked over switching to a different
    // one. A re-unlock is idempotent (no new AllDebrid download), whereas falling back spawns
    // a competing magnet, so a couple of quick same-source retries is the cheaper, better
    // first move for a transient blip — e.g. an AllDebrid link handed back a beat before its
    // CDN edge is warm. This used to be cranked to 10×5s (~50s) chasing what looked like a
    // "source needs to settle" problem; the real cause of that load-stop-loop turned out to
    // be a fatal subtitle load error (see buildMediaSource), so the long grace was tuned for
    // a bug that no longer exists. A short budget covers the genuine cold-edge case; anything
    // still failing after that is a dead source, so move on rather than making the user wait.
    private var currentRetries = 0
    private val maxSourceRetries = 3
    private val retryDelayMs = 3_000L
    private val retrySource = Runnable { reprepareCurrent() }
    private var retryJob: Job? = null

    // Series binge state: the episodes queued after the current one, plus what we
    // need to scrape + resolve them when the current episode finishes.
    private var imdbId: String = ""
    private var showTitle: String = ""
    private var year: Int = -1
    private val nextSeasons = ArrayList<Int>()
    private val nextEpisodes = ArrayList<Int>()
    private val nextLabels = ArrayList<String>()
    private var advanceJob: Job? = null
    private var advancing = false
    private val autoAdvance = Runnable { playNextEpisode() }
    // "Up next" is offered once per episode, in the last minute of playback (or at
    // the true end as a fallback), then auto-advances after this countdown unless
    // the user picks Play now / Cancel first.
    private var upNextShown = false
    private val upNextLeadMs = 60_000L
    private val upNextAutoAdvanceMs = 20_000L

    // SimKL: scrobble "start" once per loaded episode/movie (reset when we
    // advance to the next episode). Push is best-effort and never blocks playback.
    private var scrobbledStart = false
    // True once this item's "finished" STOP has gone to SimKL, so it's sent exactly
    // once per episode (from whichever path hits first: 90% mark, Up-next offer, true
    // end, or leaving) and no later PAUSE can turn it back into "in progress".
    private var scrobbledStop = false
    // Position of the last PAUSE we sent, so leaving the player right after pausing
    // doesn't send the same spot twice.
    private var lastPauseSentMs = -1L

    // Sticky "this title is finished" flag for the currently-loaded item. Set the
    // moment we reach the end / offer the next episode, so completion is recorded
    // deterministically instead of being inferred from position-vs-duration (which
    // misses when credits run long). Kept on every subsequent saveProgress so a
    // later 10s tick can't downgrade it; reset when a new episode loads.
    private var currentWatched = false

    private val saveTick = object : Runnable {
        override fun run() {
            maybeMarkWatched()
            saveProgress()
            maybeOfferUpNext()
            handler.postDelayed(this, 10_000)
        }
    }

    // Stall watchdog: sample playback position every 10s. If the content advances
    // too little across a ~30s window (rebuffer loop or dead stall — which never
    // raise a PlaybackException), the source can't keep up, so switch to another.
    private val posHistory = ArrayDeque<Long>()
    private val stallCheck = object : Runnable {
        override fun run() {
            checkStall()
            handler.postDelayed(this, 10_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        playerView = findViewById(R.id.player_view)
        statusText = findViewById(R.id.status_text)
        errorPanel = findViewById(R.id.error_panel)
        errorText = findViewById(R.id.error_text)
        errorBackBtn = findViewById(R.id.error_back_btn)
        errorBackBtn.setOnClickListener { finish() }
        upNextPanel = findViewById(R.id.upnext_panel)
        upNextText = findViewById(R.id.upnext_text)
        upNextPlay = findViewById(R.id.upnext_play)
        upNextCancel = findViewById(R.id.upnext_cancel)
        upNextPlay.setOnClickListener { playNextEpisode() }
        upNextCancel.setOnClickListener {
            handler.removeCallbacks(autoAdvance)
            upNextPanel.visibility = View.GONE
        }
        playerView.setShowSubtitleButton(true)
        // The progress bar's Left/Right scrub defaults to 1/20th of the runtime per press
        // (~6 min on a 2h film) — far too coarse. Fixed small steps instead.
        playerView.findViewById<DefaultTimeBar>(androidx.media3.ui.R.id.exo_progress)
            ?.setKeyTimeIncrement(SCRUB_STEP_MS)

        url = intent.getStringExtra(EXTRA_URL).orEmpty()
        title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        key = intent.getStringExtra(EXTRA_KEY).orEmpty()
        type = intent.getStringExtra(EXTRA_TYPE).orEmpty()
        poster = intent.getStringExtra(EXTRA_POSTER)
        startMs = intent.getLongExtra(EXTRA_START_MS, 0)
        preferSurround = intent.getBooleanExtra(EXTRA_SURROUND, true)
        subtitleUrls = intent.getStringArrayListExtra(EXTRA_SUB_URLS) ?: emptyList()
        subtitleLangs = intent.getStringArrayListExtra(EXTRA_SUB_LANGS) ?: emptyList()
        srcHashes = intent.getStringArrayListExtra(EXTRA_SRC_HASHES) ?: emptyList()
        srcNames = intent.getStringArrayListExtra(EXTRA_SRC_NAMES) ?: emptyList()
        srcFileIdx = intent.getIntegerArrayListExtra(EXTRA_SRC_FILEIDX) ?: emptyList()
        epSeason = intent.getIntExtra(EXTRA_EP_SEASON, -1)
        epEpisode = intent.getIntExtra(EXTRA_EP_EPISODE, -1)
        currentIndex = intent.getIntExtra(EXTRA_SRC_INDEX, 0)
        imdbId = intent.getStringExtra(EXTRA_IMDB_ID).orEmpty()
        showTitle = intent.getStringExtra(EXTRA_SHOW_TITLE).orEmpty()
        year = intent.getIntExtra(EXTRA_YEAR, -1)
        intent.getIntegerArrayListExtra(EXTRA_NEXT_SEASONS)?.let { nextSeasons.addAll(it) }
        intent.getIntegerArrayListExtra(EXTRA_NEXT_EPISODES)?.let { nextEpisodes.addAll(it) }
        intent.getStringArrayListExtra(EXTRA_NEXT_LABELS)?.let { nextLabels.addAll(it) }

        if (url.isBlank()) {
            Toast.makeText(this, "No stream URL", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onStart() {
        super.onStart()
        initPlayer()
    }

    // True between an OK press we turned into play/pause and its key-up, so the release
    // can't land on the just-shown controller's focused button.
    private var swallowCenterUp = false

    /**
     * OK/centre with the controls hidden pauses (or resumes) straight away and brings up
     * the controls, like other streaming apps — instead of the first press only showing
     * the controls. With the controls already up, OK works on the focused button as usual.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val isCenter = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            event.keyCode == KeyEvent.KEYCODE_ENTER ||
            event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
        if (isCenter) {
            if (event.action == KeyEvent.ACTION_UP && swallowCenterUp) {
                swallowCenterUp = false
                return true
            }
            val p = player
            val panelUp = errorPanel.visibility == View.VISIBLE || upNextPanel.visibility == View.VISIBLE
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
                p != null && !panelUp && !playerView.isControllerFullyVisible &&
                p.playbackState != Player.STATE_IDLE && p.playbackState != Player.STATE_ENDED
            ) {
                if (p.playWhenReady) p.pause() else p.play()
                playerView.showController()
                swallowCenterUp = true
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onStop() {
        // Catch the "watched most of it then left" case before we save/scrobble.
        maybeMarkWatched()
        saveProgress()
        // Leaving the player (e.g. walking to another room) records where we are on
        // SimKL so another TV can pick it up. Past the watched threshold we send STOP
        // (which SimKL records as watched); otherwise PAUSE, which keeps the resume
        // spot. Fired before releasePlayer while the position is still readable; it
        // runs on an app-scope coroutine so it survives this Activity being torn down.
        scrobbleExit()
        releasePlayer()
        super.onStop()
    }

    private fun initPlayer() {
        if (player != null) return

        val trackSelector = DefaultTrackSelector(this).apply {
            parameters = buildUponParameters()
                // Allow surround/Atmos tracks even if the TV can't decode them,
                // so the bitstream can pass through to an AVR/soundbar.
                .setConstrainAudioChannelCountToDeviceCapabilities(!preferSurround)
                .build()
        }

        // AllDebrid serves HTTPS direct links that often redirect to a CDN host.
        // Allow cross-protocol redirects and give the connection more than the
        // tight 8s default so a warming CDN edge isn't dropped prematurely. The
        // stream stays HTTPS — usesCleartextTraffic=false still blocks any http leg.
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(15_000)
        val dsFactory = DefaultDataSource.Factory(this, httpFactory)
        dataSourceFactory = dsFactory
        val mediaSourceFactory = DefaultMediaSourceFactory(dsFactory)

        // Decoder fallback: if a specialised decoder can't handle a stream (e.g. a
        // Dolby Vision Profile 7 remux, which Android TVs like the Hisense U78QG
        // don't support), fall back to a plain HEVC decoder and play the HDR10
        // base layer instead of failing outright.
        val renderersFactory = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)

        // Keep the START fast (5s, only a touch above the 2.5s default) — the resolver's
        // servable-probe already guarantees the link is streaming before we hit play, so the
        // initial buffer doesn't need to carry the safety burden. Put a modest cushion on the
        // RESUME-after-a-stall path (7s) — enough to absorb a real hiccup without over-buffering,
        // now that the load-stop-loop's actual cause (fatal subtitles) is fixed rather than
        // papered over with a fat 15s rebuffer.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
                DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                5_000,
                7_000
            )
            .build()

        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            // Rewind / fast-forward buttons and remote media keys: even 10s steps both ways
            // (defaults are 5s back / 15s forward).
            .setSeekBackIncrementMs(SKIP_STEP_MS)
            .setSeekForwardIncrementMs(SKIP_STEP_MS)
            .build()
        player = exo
        playerView.player = exo

        exo.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                // Codec/format errors are inherent to the file — retrying won't help, so
                // switch sources immediately. Everything else (IO, parsing, a source still
                // settling / a warming CDN edge) gets the patient in-place retry first.
                if (!isTransient(error)) {
                    val next = nextUntriedIndex()
                    if (next != null) fallbackTo(next, "Switching (${error.errorCodeName})…") else showError(error)
                    return
                }
                if (retryCurrent()) return
                val next = nextUntriedIndex()
                if (next != null) fallbackTo(next, "Switching (${error.errorCodeName})…") else showError(error)
            }

            override fun onPlaybackStateChanged(state: Int) {
                // Playback actually started — reset the retry budget so a later hiccup
                // deeper into the stream gets its own fresh set of retries.
                if (state == Player.STATE_READY) {
                    currentRetries = 0
                    // Playback is live — tell SimKL we've started watching this item.
                    scrobbleStart()
                }
                if (!advancing) {
                    statusText.visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                    if (state == Player.STATE_BUFFERING) statusText.text = "Buffering…"
                }
                if (state == Player.STATE_ENDED) {
                    markCurrentWatched()
                    offerNextEpisode()
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (reason != Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) return
                if (!playWhenReady) {
                    // User hit pause: record the spot right away, locally AND on SimKL.
                    // People often pause and then just turn the TV off, so waiting for
                    // the player to close (or the 10s tick) can lose the position.
                    saveProgress()
                    scrobblePause()
                    // Resuming is a new viewing session on SimKL's side.
                    scrobbledStart = false
                } else if (player?.playbackState == Player.STATE_READY) {
                    scrobbleStart()
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                // A manual seek isn't a stall — don't let it skew the progress window.
                if (reason == Player.DISCONTINUITY_REASON_SEEK) posHistory.clear()
            }
        })

        exo.setMediaSource(buildMediaSource())
        exo.prepare()
        if (startMs > 5_000) exo.seekTo(startMs)
        exo.playWhenReady = true
        handler.postDelayed(saveTick, 10_000)
        handler.postDelayed(stallCheck, 10_000)
    }

    /**
     * Give the CURRENT (user-picked) source another in-place re-unlock instead of jumping to
     * a different source. Shared by BOTH switch-away mechanisms — a hard error ("bad source",
     * onPlayerError) and the stall watchdog ("too slow", checkStall) — so neither can abandon
     * the pick prematurely, which would only spawn a competing AllDebrid download. Returns
     * false when the retry budget is spent and the caller should fall back to another source.
     */
    private fun retryCurrent(): Boolean {
        if (currentRetries >= maxSourceRetries) return false
        currentRetries++
        statusText.visibility = View.VISIBLE
        statusText.text = "Buffering…"
        handler.removeCallbacks(retrySource)
        handler.postDelayed(retrySource, retryDelayMs)
        return true
    }

    /**
     * Retry the current source after a transient error. Crucially this RE-RESOLVES the
     * source (a fresh AllDebrid unlock → a new CDN link) rather than re-preparing the same
     * URL: AllDebrid hands back a link before its edge is warm, and that specific link can
     * keep failing while a freshly-minted one routes to a warm edge. This mirrors what a
     * manual "back → Play again" does (which is why that reliably works). If re-resolving
     * throws, we fall back on the same URL we already have so a resolver blip isn't fatal.
     */
    private fun reprepareCurrent() {
        val p = player ?: return
        val resumeAt = (p.currentPosition).takeIf { it > 5_000 } ?: startMs
        statusText.visibility = View.VISIBLE
        statusText.text = "Reconnecting…"
        retryJob?.cancel()
        retryJob = lifecycleScope.launch {
            try {
                if (srcHashes.isNotEmpty() && currentIndex in srcHashes.indices) {
                    val src = StreamSource(
                        infoHash = srcHashes[currentIndex],
                        fileIdx = srcFileIdx.getOrNull(currentIndex)?.takeIf { it >= 0 },
                        filename = srcNames.getOrNull(currentIndex) ?: srcHashes[currentIndex],
                        quality = "", sizeText = null, seeders = null, provider = null, rawTitle = ""
                    )
                    val hint = if (epSeason >= 0 && epEpisode >= 0) epSeason to epEpisode else null
                    url = ServiceLocator.resolver.resolve(src, hint).url
                }
            } catch (_: Exception) {
                // Keep the existing url and re-prepare it anyway — better than aborting the retry.
            }
            val pl = player ?: return@launch
            statusText.text = "Buffering…"
            pl.setMediaSource(buildMediaSource())
            pl.prepare()
            if (resumeAt > 5_000) pl.seekTo(resumeAt)
            pl.playWhenReady = true
        }
    }

    /** Whether an error is worth retrying on the same source (transient) vs. moving on. */
    private fun isTransient(error: PlaybackException): Boolean {
        val name = error.errorCodeName
        // A codec/format problem is inherent to the file — retrying won't help, switch sources.
        return !(name.contains("DECOD", ignoreCase = true) || name.contains("FORMAT", ignoreCase = true))
    }

    /** Switch away from a source that's playing but can't sustain real-time playback. */
    private fun checkStall() {
        val p = player ?: return
        if (!p.playWhenReady || advancing ||
            errorPanel.visibility == View.VISIBLE || upNextPanel.visibility == View.VISIBLE
        ) {
            posHistory.clear()
            return
        }
        posHistory.addLast(p.currentPosition)
        while (posHistory.size > 4) posHistory.removeFirst()
        if (posHistory.size == 4) {
            val progressed = posHistory.last() - posHistory.first()  // content gained over ~30s wall
            if (progressed < 12_000) {  // under ~12s of video in 30s — can't keep up
                posHistory.clear()
                // "Too slow" is usually a freshly-completed source still settling on the CDN,
                // not a genuinely bad one — so re-unlock the SAME source (a fresh link may hit
                // a warmer edge) rather than switching, which would spawn a competing download.
                // Only once the shared patience budget is spent do we try a different source.
                if (retryCurrent()) return
                val next = nextUntriedIndex()
                if (next != null) {
                    fallbackTo(next, "Source too slow — switching…")
                } else {
                    // Nothing faster to try; keep buffering rather than kill playback.
                    Toast.makeText(
                        this,
                        "This source is slow and there are no faster ones to try.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    /** Next candidate we haven't attempted yet (marks the current one as tried). */
    private fun nextUntriedIndex(): Int? {
        if (srcHashes.isEmpty()) return null
        triedIndices.add(currentIndex)
        return srcHashes.indices.firstOrNull { it !in triedIndices }
    }

    /**
     * Resolve and switch to another source in place — no trip back to the source list.
     * Keeps subtitles and playback position; if this one also can't resolve, rolls on
     * to the next, and only surfaces the error panel once every source is exhausted.
     */
    private fun fallbackTo(index: Int, statusMsg: String = "Source failed — trying another…") {
        currentIndex = index
        triedIndices.add(index)
        currentRetries = 0
        handler.removeCallbacks(retrySource)
        retryJob?.cancel()
        posHistory.clear()
        val resumeAt = (player?.currentPosition ?: 0L).takeIf { it > 5_000 } ?: startMs
        errorPanel.visibility = View.GONE
        statusText.visibility = View.VISIBLE
        statusText.text = statusMsg
        fallbackJob?.cancel()
        fallbackJob = lifecycleScope.launch {
            try {
                val src = StreamSource(
                    infoHash = srcHashes[index],
                    fileIdx = srcFileIdx.getOrNull(index)?.takeIf { it >= 0 },
                    filename = srcNames.getOrNull(index) ?: srcHashes[index],
                    quality = "", sizeText = null, seeders = null, provider = null, rawTitle = ""
                )
                val hint = if (epSeason >= 0 && epEpisode >= 0) epSeason to epEpisode else null
                val resolved = ServiceLocator.resolver.resolve(src, hint)
                val p = player ?: return@launch
                url = resolved.url
                statusText.visibility = View.GONE
                p.setMediaSource(buildMediaSource())
                p.prepare()
                if (resumeAt > 5_000) p.seekTo(resumeAt)
                p.playWhenReady = true
            } catch (e: Exception) {
                val next = nextUntriedIndex()
                if (next != null) {
                    fallbackTo(next)
                } else {
                    statusText.visibility = View.GONE
                    playerView.hideController()
                    playerView.useController = false
                    errorText.text = "Couldn't find a working source for this. Try again later."
                    errorPanel.visibility = View.VISIBLE
                    errorBackBtn.requestFocus()
                }
            }
        }
    }

    /** Episode finished: show an "Up next" prompt that auto-advances after a few seconds. */
    /**
     * Show the "Up next" panel once we're within the last minute of the episode.
     * Runs off the 10s save tick, so it fires at the first tick with under a minute
     * left. The true-end [Player.STATE_ENDED] path is a fallback for short clips or a
     * duration we didn't know in time.
     */
    private fun maybeOfferUpNext() {
        if (upNextShown || advancing) return
        if (nextSeasons.isEmpty() || nextLabels.isEmpty()) return
        val p = player ?: return
        val dur = p.duration
        if (dur <= 0) return
        val remaining = dur - p.currentPosition
        if (remaining in 0..upNextLeadMs) offerNextEpisode()
    }

    private fun offerNextEpisode() {
        if (upNextShown || nextSeasons.isEmpty() || nextLabels.isEmpty()) return
        upNextShown = true
        // We're in the last minute — the episode is effectively done. Record it as
        // watched now so it registers even if the user leaves before the true end.
        markCurrentWatched()
        upNextText.text = "Up next: ${nextLabels.first()}"
        upNextPanel.visibility = View.VISIBLE
        upNextPlay.requestFocus()
        handler.removeCallbacks(autoAdvance)
        handler.postDelayed(autoAdvance, upNextAutoAdvanceMs)
    }

    /** Scrape + resolve the next queued episode and swap it into the current player. */
    private fun playNextEpisode() {
        handler.removeCallbacks(autoAdvance)
        if (nextSeasons.isEmpty()) return
        // Close out the episode we're leaving BEFORE swapping, while its position is
        // still readable: save it and tell SimKL it's finished (or where it stopped).
        // Auto-advance switches in the last minute, so the old episode never reaches
        // STATE_ENDED — without this a binge only ever reported its last episode, and
        // the other TVs never saw the earlier ones as watched.
        maybeMarkWatched()
        saveProgress()
        scrobbleExit()
        val season = nextSeasons.removeAt(0)
        val episode = nextEpisodes.removeAt(0)
        val label = if (nextLabels.isNotEmpty()) nextLabels.removeAt(0) else "S${season}E${episode}"

        advancing = true
        currentRetries = 0
        upNextShown = false  // the new episode gets its own "Up next" offer
        handler.removeCallbacks(retrySource)
        retryJob?.cancel()
        posHistory.clear()
        upNextPanel.visibility = View.GONE
        errorPanel.visibility = View.GONE
        statusText.visibility = View.VISIBLE
        statusText.text = "Loading $label…"
        advanceJob?.cancel()
        advanceJob = lifecycleScope.launch {
            try {
                val request = SourceRequest(
                    type = "series",
                    imdbId = imdbId,
                    season = season,
                    episode = episode,
                    title = showTitle,
                    year = year.takeIf { it > 0 }
                )
                val found = ServiceLocator.mediaRepo.sources(request)
                if (found.isEmpty()) throw IllegalStateException("No sources for $label")

                // Re-arm the fallback list for the new episode.
                srcHashes = found.map { it.infoHash }
                srcNames = found.map { it.filename }
                srcFileIdx = found.map { it.fileIdx ?: -1 }
                currentIndex = 0
                triedIndices.clear()
                epSeason = season
                epEpisode = episode
                startMs = 0  // new episode starts from the beginning

                val resolved = ServiceLocator.resolver.resolve(found.first(), season to episode)
                val cid = "$imdbId:$season:$episode"
                val subs = ServiceLocator.mediaRepo.subtitles("series", cid)

                val p = player ?: return@launch
                url = resolved.url
                key = cid
                title = "$showTitle · $label"
                subtitleUrls = subs.map { it.url }
                subtitleLangs = subs.map { it.lang }
                advancing = false
                // New episode: let it scrobble its own "start" to SimKL, and start
                // fresh on the finished flag (this one hasn't been watched yet).
                scrobbledStart = false
                scrobbledStop = false
                lastPauseSentMs = -1L
                currentWatched = false
                statusText.visibility = View.GONE
                p.setMediaSource(buildMediaSource())
                p.prepare()
                p.playWhenReady = true
            } catch (e: Exception) {
                advancing = false
                statusText.visibility = View.GONE
                playerView.hideController()
                playerView.useController = false
                errorText.text = "Couldn't load the next episode. Back to sources to pick one."
                errorPanel.visibility = View.VISIBLE
                errorBackBtn.requestFocus()
            }
        }
    }

    /**
     * A stream failed mid-playback (dead AllDebrid link, source not really cached,
     * unsupported codec…). Replace the black screen with a plain-language message and
     * a focused button back to the source list so another can be picked.
     */
    private fun showError(error: PlaybackException) {
        statusText.visibility = View.GONE
        playerView.hideController()
        playerView.useController = false
        errorText.text = friendlyError(error)
        errorPanel.visibility = View.VISIBLE
        errorBackBtn.requestFocus()
    }

    private fun friendlyError(error: PlaybackException): String {
        val name = error.errorCodeName
        return when {
            name.contains("DECOD", ignoreCase = true) || name.contains("FORMAT", ignoreCase = true) ->
                "This file's format can't be played on this device. Try another source."
            name.contains("IO", ignoreCase = true) || name.contains("SOURCE", ignoreCase = true) ->
                "Couldn't load this source — it may be offline or still caching on AllDebrid. Try another source."
            else -> "This source didn't play. Try another source."
        }
    }

    /**
     * Build the media source for the current [url] plus any sideloaded subtitles.
     *
     * CRUCIAL: each subtitle is merged as its own SingleSampleMediaSource with
     * treatLoadErrorsAsEndOfStream(true), so a bad/expired/rate-limited subtitle URL can
     * NEVER take playback down with it. Attaching subtitles via MediaItem.SubtitleConfiguration
     * (the previous approach) made a subtitle load error fatal — which is exactly why the SAME
     * source played fine from the Library (no subtitles attached) but load-stop-looped from the
     * Detail Play button (subtitles attached): the sub failed, the player errored, we re-resolved
     * the same source with the same broken sub, and looped forever.
     */
    private fun buildMediaSource(): MediaSource {
        val ds = dataSourceFactory ?: DefaultDataSource.Factory(this, DefaultHttpDataSource.Factory())
        val videoSource = DefaultMediaSourceFactory(ds)
            .createMediaSource(MediaItem.fromUri(url))
        val subSources = subtitleUrls.mapIndexedNotNull { i, u ->
            if (u.isBlank()) return@mapIndexedNotNull null
            val mime = if (u.endsWith(".vtt", ignoreCase = true))
                MimeTypes.TEXT_VTT else MimeTypes.APPLICATION_SUBRIP
            val cfg = MediaItem.SubtitleConfiguration.Builder(Uri.parse(u))
                .setMimeType(mime)
                .setLanguage(subtitleLangs.getOrNull(i) ?: "und")
                .build()
            SingleSampleMediaSource.Factory(ds)
                .setTreatLoadErrorsAsEndOfStream(true)
                .createMediaSource(cfg, C.TIME_UNSET)
        }
        return if (subSources.isEmpty()) videoSource
        else MergingMediaSource(videoSource, *subSources.toTypedArray())
    }

    private fun saveProgress() {
        val p = player ?: return
        val pos = p.currentPosition
        val dur = if (p.duration > 0) p.duration else 0L
        if (pos <= 0 || key.isBlank()) return
        val entry = HistoryEntry(
            key = key,
            type = type,
            title = title,
            poster = poster,
            positionMs = pos,
            durationMs = dur,
            updatedAt = System.currentTimeMillis(),
            watched = currentWatched
        )
        lifecycleScope.launch { ServiceLocator.history.upsert(entry) }
    }

    /** Mark the currently-loaded item finished and persist it right away. Idempotent. */
    private fun markCurrentWatched() {
        currentWatched = true
        saveProgress()
        // Tell SimKL now (once), rather than only when the player closes — so a TV in
        // another room sees it as watched even mid-binge. Guarded inside scrobbleStop.
        scrobbleStop()
    }

    /**
     * Count the item as watched once you're into the credits, not only at the true end —
     * people routinely stop before them. Watched when EITHER there are WATCHED_REMAINING_MS
     * (5 min) or less left, OR you're past WATCHED_THRESHOLD_PCT. The 5-minute rule only
     * applies to items longer than MIN_DURATION_FOR_REMAINING_RULE_MS, so a short clip isn't
     * marked done at the halfway point. Checked on the 10s tick, so crossing the line marks
     * it even if you back out right after.
     */
    private fun maybeMarkWatched() {
        if (currentWatched) return
        val p = player ?: return
        val dur = p.duration
        val nearEnd = dur >= MIN_DURATION_FOR_REMAINING_RULE_MS &&
            dur - p.currentPosition <= WATCHED_REMAINING_MS
        if (nearEnd || currentProgressPct() >= WATCHED_THRESHOLD_PCT) markCurrentWatched()
    }

    // ---- SimKL scrobble (cross-device sync) --------------------------------

    /** A history-entry snapshot of the current playback position, or null when
     *  there's nothing worth reporting (no player / no key). */
    private fun currentEntry(): HistoryEntry? {
        val p = player ?: return null
        if (key.isBlank()) return null
        val dur = if (p.duration > 0) p.duration else 0L
        return HistoryEntry(
            key = key,
            type = type,
            title = title,
            poster = poster,
            positionMs = p.currentPosition,
            durationMs = dur,
            updatedAt = System.currentTimeMillis()
        )
    }

    private fun currentProgressPct(): Double {
        val p = player ?: return 0.0
        val dur = p.duration
        return if (dur > 0) (p.currentPosition.toDouble() / dur * 100.0) else 0.0
    }

    private fun scrobbleStart() {
        if (scrobbledStart || scrobbledStop) return
        val entry = currentEntry() ?: return
        scrobbledStart = true
        lastPauseSentMs = -1L
        ServiceLocator.simkl.fireStart(entry, currentProgressPct())
    }

    private fun scrobblePause() {
        // Already reported as watched — a pause must not drag it back to "in progress".
        if (scrobbledStop) return
        val entry = currentEntry() ?: return
        // Same spot as the pause we just sent (e.g. paused, then backed out) — skip.
        if (lastPauseSentMs >= 0 && kotlin.math.abs(entry.positionMs - lastPauseSentMs) < 2_000) return
        lastPauseSentMs = entry.positionMs
        ServiceLocator.simkl.firePause(entry, currentProgressPct())
    }

    private fun scrobbleStop() {
        if (scrobbledStop) return
        val entry = currentEntry() ?: return
        scrobbledStop = true
        // SimKL counts a STOP as watched only at >=80%; we only reach here past our own
        // 90% / last-minute / end thresholds, but floor it to be safe.
        ServiceLocator.simkl.fireStop(entry, maxOf(currentProgressPct(), 95.0))
    }

    /** On leaving the player: STOP once watched (SimKL records it as watched and drops
     *  it from the resume list), otherwise PAUSE to keep the cross-device resume spot. */
    private fun scrobbleExit() {
        if (currentWatched) scrobbleStop() else scrobblePause()
    }

    private fun releasePlayer() {
        handler.removeCallbacks(saveTick)
        handler.removeCallbacks(autoAdvance)
        handler.removeCallbacks(stallCheck)
        handler.removeCallbacks(retrySource)
        retryJob?.cancel()
        fallbackJob?.cancel()
        advanceJob?.cancel()
        player?.release()
        player = null
        playerView.player = null
    }

    companion object {
        // One Left/Right press on the progress bar (hold to keep scrubbing).
        private const val SCRUB_STEP_MS = 10_000L
        // Rewind / fast-forward buttons and remote media keys.
        private const val SKIP_STEP_MS = 10_000L

        // Percent watched at which an item counts as "watched" (locally + a SimKL STOP,
        // which SimKL treats as watched at >=80%). Matches how streaming apps stop short
        // of the credits; raise toward 100 to require finishing, lower to mark sooner.
        private const val WATCHED_THRESHOLD_PCT = 90.0
        // ...or with this much (or less) left — credits. Matches HistoryEntry.isFinished.
        private const val WATCHED_REMAINING_MS = 5 * 60 * 1000L
        // The 5-minute rule only kicks in for items at least this long (so a 10-min
        // short isn't "watched" at its halfway point).
        private const val MIN_DURATION_FOR_REMAINING_RULE_MS = 15 * 60 * 1000L

        private const val EXTRA_URL = "url"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_KEY = "key"
        private const val EXTRA_TYPE = "type"
        private const val EXTRA_POSTER = "poster"
        private const val EXTRA_START_MS = "start_ms"
        private const val EXTRA_SURROUND = "surround"
        private const val EXTRA_SUB_URLS = "sub_urls"
        private const val EXTRA_SUB_LANGS = "sub_langs"
        private const val EXTRA_SRC_HASHES = "src_hashes"
        private const val EXTRA_SRC_NAMES = "src_names"
        private const val EXTRA_SRC_FILEIDX = "src_fileidx"
        private const val EXTRA_SRC_INDEX = "src_index"
        private const val EXTRA_EP_SEASON = "ep_season"
        private const val EXTRA_EP_EPISODE = "ep_episode"
        private const val EXTRA_IMDB_ID = "imdb_id"
        private const val EXTRA_SHOW_TITLE = "show_title"
        private const val EXTRA_YEAR = "year"
        private const val EXTRA_NEXT_SEASONS = "next_seasons"
        private const val EXTRA_NEXT_EPISODES = "next_episodes"
        private const val EXTRA_NEXT_LABELS = "next_labels"

        fun start(
            context: Context,
            url: String,
            title: String,
            key: String,
            type: String,
            poster: String?,
            startMs: Long,
            preferSurround: Boolean = true,
            subtitleUrls: List<String> = emptyList(),
            subtitleLangs: List<String> = emptyList(),
            sourceHashes: List<String> = emptyList(),
            sourceNames: List<String> = emptyList(),
            sourceFileIdx: List<Int> = emptyList(),
            sourceIndex: Int = 0,
            epSeason: Int = -1,
            epEpisode: Int = -1,
            imdbId: String = "",
            showTitle: String = "",
            year: Int = -1,
            nextSeasons: List<Int> = emptyList(),
            nextEpisodes: List<Int> = emptyList(),
            nextLabels: List<String> = emptyList()
        ) {
            val i = Intent(context, PlayerActivity::class.java).apply {
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_KEY, key)
                putExtra(EXTRA_TYPE, type)
                putExtra(EXTRA_POSTER, poster)
                putExtra(EXTRA_START_MS, startMs)
                putExtra(EXTRA_SURROUND, preferSurround)
                putStringArrayListExtra(EXTRA_SUB_URLS, ArrayList(subtitleUrls))
                putStringArrayListExtra(EXTRA_SUB_LANGS, ArrayList(subtitleLangs))
                putStringArrayListExtra(EXTRA_SRC_HASHES, ArrayList(sourceHashes))
                putStringArrayListExtra(EXTRA_SRC_NAMES, ArrayList(sourceNames))
                putIntegerArrayListExtra(EXTRA_SRC_FILEIDX, ArrayList(sourceFileIdx))
                putExtra(EXTRA_SRC_INDEX, sourceIndex)
                putExtra(EXTRA_EP_SEASON, epSeason)
                putExtra(EXTRA_EP_EPISODE, epEpisode)
                putExtra(EXTRA_IMDB_ID, imdbId)
                putExtra(EXTRA_SHOW_TITLE, showTitle)
                putExtra(EXTRA_YEAR, year)
                putIntegerArrayListExtra(EXTRA_NEXT_SEASONS, ArrayList(nextSeasons))
                putIntegerArrayListExtra(EXTRA_NEXT_EPISODES, ArrayList(nextEpisodes))
                putStringArrayListExtra(EXTRA_NEXT_LABELS, ArrayList(nextLabels))
            }
            context.startActivity(i)
        }
    }
}
