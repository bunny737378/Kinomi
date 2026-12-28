package wot.kairo.player.engine

import android.content.Context
import android.media.AudioAttributes as AndroidAudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.audiofx.LoudnessEnhancer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.SingleSampleMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.metadata.id3.ChapterFrame
import wot.kairo.player.model.PlaybackSource
import wot.kairo.player.model.PlayerBackendMode
import wot.kairo.player.model.PlayerChapterEntry
import wot.kairo.player.model.PlayerResizeMode
import wot.kairo.player.model.PlayerSkipSegment
import wot.kairo.player.model.PlayerSubtitleCue
import wot.kairo.player.model.PlayerSubtitleSource
import wot.kairo.player.model.PlayerTrackOption
import wot.kairo.player.model.PlayerUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

@OptIn(UnstableApi::class)
class XtreamPlayerEngine(
    context: Context,
    private val okHttpClient: OkHttpClient
) {
    companion object {
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    }

    private val appContext = context.applicationContext
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var tickerJob: Job? = null
    private var cueParseJob: Job? = null
    private var bufferingDebounceJob: Job? = null

    var onProgressUpdate: ((sourceId: String, positionMs: Long, durationMs: Long) -> Unit)? = null

    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private var resumeOnFocusGain = false
    private var isDucked = false

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                if (isDucked) {
                    isDucked = false
                    exoPlayer.volume = 1f
                }
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false
                    playIfPrepared()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasAudioFocus = false
                resumeOnFocusGain = false
                pause(fromFocusLoss = true)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                hasAudioFocus = false
                if (_uiState.value.isPlaying) {
                    resumeOnFocusGain = true
                    pause(fromFocusLoss = true)
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                isDucked = true
                exoPlayer.volume = 0.28f
            }
        }
    }

    private val mediaSession: MediaSession = MediaSession(appContext, "KinomiPlayerSession").apply {
        setCallback(object : MediaSession.Callback() {
            override fun onPlay() = startPlayback()
            override fun onPause() = pause()
            override fun onSeekTo(pos: Long) = seekTo(pos)
            override fun onFastForward() = seekBy(10_000L)
            override fun onRewind() = seekBy(-10_000L)
        })
        isActive = false
    }

    private val dynamicHeadersRef = AtomicReference<Map<String, String>>(emptyMap())
    // Dedicated cache-less client so HLS playlists and byte-range requests never collide with OkHttp disk cache
    private val playbackHttpClient: OkHttpClient = okHttpClient.newBuilder()
        .cache(null)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    private val okHttpDataSourceFactory = OkHttpDataSource.Factory(playbackHttpClient).apply {
        setUserAgent(DEFAULT_USER_AGENT)
    }

    private val dynamicHttpFactory = DataSource.Factory {
        val ds = okHttpDataSourceFactory.createDataSource()
        ds.clearAllRequestProperties()
        val headers = dynamicHeadersRef.get()
        var hasUserAgent = false
        var hasAcceptEncoding = false
        var hasAccept = false
        headers.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank()) {
                if (k.equals("user-agent", ignoreCase = true)) hasUserAgent = true
                if (k.equals("accept-encoding", ignoreCase = true)) hasAcceptEncoding = true
                if (k.equals("accept", ignoreCase = true)) hasAccept = true
                ds.setRequestProperty(k, v)
            }
        }
        if (!hasUserAgent) {
            ds.setRequestProperty("User-Agent", DEFAULT_USER_AGENT)
        }
        if (!hasAcceptEncoding) {
            ds.setRequestProperty("Accept-Encoding", "identity")
        }
        if (!hasAccept) {
            ds.setRequestProperty("Accept", "*/*")
        }
        ds
    }

    private val mediaDataSourceFactory = DefaultDataSource.Factory(appContext, dynamicHttpFactory)
    private val defaultMediaSourceFactory: DefaultMediaSourceFactory
    private val hlsMediaSourceFactory: HlsMediaSource.Factory = HlsMediaSource.Factory(mediaDataSourceFactory)
        .setAllowChunklessPreparation(false)

    private val trackSelector = DefaultTrackSelector(appContext).apply {
        setParameters(
            buildUponParameters()
                .setAllowVideoMixedMimeTypeAdaptiveness(true)
                .setAllowAudioMixedMimeTypeAdaptiveness(true)
                .setSelectUndeterminedTextLanguage(true)
        )
    }

    val exoPlayer: ExoPlayer

    private val _uiState = MutableStateFlow(PlayerUiState())
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

    private var currentTracksSnapshot: Tracks = Tracks.EMPTY
    private var loadedSourceId: String? = null
    private var retriedWithoutSubsSourceId: String? = null
    private var attachedSubUrls: Set<String> = emptySet()
    private var userDisabledSubtitlesForSource: Boolean = false
    private var autoSelectedVideoSourceId: String? = null
    private var autoSelectedAudioSourceId: String? = null
    private var autoSelectedSubSourceId: String? = null
    private var parsedCueUrl: String? = null
    private var pendingInitialResumeMs: Long = 0L

    private var prefQualityHeight: Int? = null
    private var prefAudioLang: String? = null
    private var prefSecondaryAudioLang: String? = null
    private var prefSubLang: String? = null

    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var loudnessSessionId: Int = C.AUDIO_SESSION_ID_UNSET

    init {
        val renderersFactory = DefaultRenderersFactory(appContext)
        val extractorsFactory = DefaultExtractorsFactory().apply {
            setConstantBitrateSeekingEnabled(true)
            setConstantBitrateSeekingAlwaysEnabled(true)
        }
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 55_000, 1_500, 3_000)
            .build()

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        defaultMediaSourceFactory = DefaultMediaSourceFactory(mediaDataSourceFactory, extractorsFactory)
        exoPlayer = ExoPlayer.Builder(appContext, renderersFactory)
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(defaultMediaSourceFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, false)
            .setHandleAudioBecomingNoisy(true)
            .build()

        exoPlayer.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                syncMedia3Snapshot(playbackState)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _uiState.update { it.copy(isPlaying = isPlaying) }
                if (isPlaying || !exoPlayer.playWhenReady) {
                    updateDebouncedBuffering(false, immediate = true)
                }
                syncMedia3Snapshot(exoPlayer.playbackState)
                syncMediaSessionState()
            }

            override fun onTracksChanged(tracks: Tracks) {
                currentTracksSnapshot = tracks
                parseMedia3Tracks(tracks)
            }

            override fun onCues(cueGroup: CueGroup) {
                val text = cueGroup.cues
                    .mapNotNull { it.text?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
                    .joinToString("\n")
                _uiState.update { cur ->
                    val updatedCues = if (text.isNotBlank() && parsedCueUrl == null) {
                        val now = cur.currentPositionMs
                        if (cur.subtitleCues.lastOrNull()?.text == text) cur.subtitleCues
                        else (cur.subtitleCues + PlayerSubtitleCue(now, now + 3500L, text)).takeLast(200)
                    } else cur.subtitleCues
                    cur.copy(activeMedia3Cues = text, subtitleCues = updatedCues)
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                _uiState.update {
                    it.copy(videoWidth = videoSize.width, videoHeight = videoSize.height)
                }
            }

            override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                _uiState.update { it.copy(playbackSpeed = playbackParameters.speed) }
            }

            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                applyLoudnessBoost()
            }

            override fun onMetadata(metadata: Metadata) {
                val dur = exoPlayer.duration.takeIf { it > 0L && it != C.TIME_UNSET } ?: 0L
                val found = mutableListOf<PlayerChapterEntry>()
                for (i in 0 until metadata.length()) {
                    val entry = metadata.get(i)
                    if (entry is ChapterFrame) {
                        val subTitle = (0 until entry.subFrameCount).firstNotNullOfOrNull { idx ->
                            entry.getSubFrame(idx)?.toString()?.takeIf { it.isNotBlank() }
                        } ?: entry.chapterId
                        found.add(
                            PlayerChapterEntry(
                                title = subTitle.ifBlank { "Chapter ${found.size + 1}" },
                                startMs = entry.startTimeMs.toLong().coerceAtLeast(0L),
                                endMs = entry.endTimeMs.toLong().coerceAtLeast(entry.startTimeMs.toLong())
                            )
                        )
                    }
                }
                if (found.isNotEmpty()) {
                    val sorted = found.sortedBy { it.startMs }.mapIndexed { idx, ch ->
                        if (ch.endMs <= ch.startMs) {
                            val nextStart = found.getOrNull(idx + 1)?.startMs ?: dur
                            ch.copy(endMs = nextStart.coerceAtLeast(ch.startMs))
                        } else ch
                    }
                    _uiState.update { it.copy(chapters = sorted) }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val active = _uiState.value.activeSource
                // MergingMediaSource kills video playback if any external subtitle returns 403/timeout/invalid text.
                // Retry once without external subtitles before failing the server.
                if (active != null &&
                    active.externalSubtitles.isNotEmpty() &&
                    retriedWithoutSubsSourceId != active.id
                ) {
                    retriedWithoutSubsSourceId = active.id
                    val stripped = active.copy(externalSubtitles = emptyList())
                    attachedSubUrls = emptySet()
                    val resumePos = exoPlayer.currentPosition.takeIf { it > 0L } ?: pendingInitialResumeMs
                    val shouldPlay = exoPlayer.playWhenReady || active.isLocalFile || active.autoPlay
                    _uiState.update {
                        it.copy(
                            activeSource = stripped,
                            isBuffering = true,
                            bufferingMessage = "Retrying stream without external subtitles...",
                            errorMessage = null
                        )
                    }
                    val retrySource = buildMediaSourceForSource(stripped)
                    exoPlayer.playWhenReady = shouldPlay
                    if (resumePos > 0L) {
                        exoPlayer.setMediaSource(retrySource, resumePos)
                    } else {
                        exoPlayer.setMediaSource(retrySource)
                    }
                    exoPlayer.prepare()
                    return
                }
                val msg = buildFriendlyPlaybackError(error)
                _uiState.update {
                    it.copy(isBuffering = false, isPlaying = false, errorMessage = msg)
                }
            }
        })

        startPositionTicker()
    }

    fun loadAndPrebuffer(source: PlaybackSource) {
        val cleanUrl = source.streamUrl.trim()
        val isSameSource = loadedSourceId == source.id
        if (isSameSource) {
            updateExternalSubtitles(source.externalSubtitles)
            return
        }

        loadedSourceId = source.id
        retriedWithoutSubsSourceId = null
        userDisabledSubtitlesForSource = false
        autoSelectedVideoSourceId = null
        autoSelectedAudioSourceId = null
        autoSelectedSubSourceId = null
        parsedCueUrl = null
        pendingInitialResumeMs = source.initialResumeMs.coerceAtLeast(0L)
        cueParseJob?.cancel()
        bufferingDebounceJob?.cancel()

        val unsupportedMessage = validatePlayableUrl(cleanUrl, source.typeBadge)
        if (unsupportedMessage != null) {
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
            attachedSubUrls = emptySet()
            _uiState.update {
                it.copy(
                    activeSource = source,
                    backendMode = PlayerBackendMode.MEDIA3_EXO,
                    isPrepared = false,
                    isPlaying = false,
                    isBuffering = false,
                    bufferingMessage = null,
                    hasUserStarted = false,
                    hasEnded = false,
                    currentPositionMs = 0L,
                    durationMs = 0L,
                    bufferedPositionMs = 0L,
                    videoTracks = emptyList(),
                    selectedVideoTrackId = null,
                    audioTracks = emptyList(),
                    selectedAudioTrackId = null,
                    subtitleTracks = emptyList(),
                    selectedSubtitleTrackId = null,
                    subtitleDelayMs = 0L,
                    subtitleCues = emptyList(),
                    activeMedia3Cues = "",
                    activeFfmpegSubText = "",
                    chapters = emptyList(),
                    skipSegments = emptyList(),
                    errorMessage = unsupportedMessage
                )
            }
            return
        }

        dynamicHeadersRef.set(source.headers)
        val mergedSubs = source.externalSubtitles
            .filter { isLikelyValidSubtitleSource(it) }
            .distinctBy { it.url.trim() }
        attachedSubUrls = mergedSubs.map { it.url.trim() }.toSet()
        val preparedSource = source.copy(externalSubtitles = mergedSubs)
        val autoplay = source.isLocalFile || source.autoPlay

        val mediaSource = buildMediaSourceForSource(preparedSource)
        if (autoplay) {
            requestAudioFocus()
        }

        exoPlayer.playWhenReady = autoplay
        exoPlayer.setPlaybackSpeed(_uiState.value.playbackSpeed)
        exoPlayer.setMediaSource(mediaSource)
        exoPlayer.prepare()

        _uiState.update {
            it.copy(
                activeSource = preparedSource,
                backendMode = PlayerBackendMode.MEDIA3_EXO,
                isPrepared = false,
                isPlaying = false,
                isBuffering = true,
                bufferingMessage = null,
                hasUserStarted = autoplay,
                hasEnded = false,
                currentPositionMs = pendingInitialResumeMs,
                durationMs = 0L,
                bufferedPositionMs = 0L,
                videoTracks = emptyList(),
                selectedVideoTrackId = null,
                audioTracks = emptyList(),
                selectedAudioTrackId = null,
                subtitleTracks = emptyList(),
                selectedSubtitleTrackId = null,
                subtitleDelayMs = 0L,
                subtitleCues = emptyList(),
                activeMedia3Cues = "",
                activeFfmpegSubText = "",
                chapters = emptyList(),
                skipSegments = emptyList(),
                errorMessage = null
            )
        }
        syncMediaSessionMetadata(preparedSource)
        syncMediaSessionState()
        refreshCueTimelineForSelectedSubtitle()
    }

    fun setStatusMessage(msg: String?) {
        _uiState.update { it.copy(bufferingMessage = msg) }
    }

    fun updateExternalSubtitles(subtitles: List<PlayerSubtitleSource>, forceSelectNew: Boolean = false) {
        val source = _uiState.value.activeSource ?: return
        if (!forceSelectNew && retriedWithoutSubsSourceId == source.id) return
        val filteredIncoming = subtitles.filter { isLikelyValidSubtitleSource(it) }
        val combined = (source.externalSubtitles + filteredIncoming)
            .filter { isLikelyValidSubtitleSource(it) }
            .distinctBy { it.url.trim() }
        val newUrls = combined.map { it.url.trim() }.toSet()
        if (newUrls == attachedSubUrls && !forceSelectNew) return

        attachedSubUrls = newUrls
        val updatedSource = source.copy(externalSubtitles = combined)
        _uiState.update { it.copy(activeSource = updatedSource) }

        // Only rebuild/re-prepare when the user explicitly imports a subtitle file.
        // Background subtitle discoveries must never interrupt active buffering or playback.
        if (!forceSelectNew) return

        val resumePos = exoPlayer.currentPosition.coerceAtLeast(0L)
        val shouldPlay = exoPlayer.playWhenReady
        val mediaSource = buildMediaSourceForSource(updatedSource)
        exoPlayer.setMediaSource(mediaSource, resumePos)
        exoPlayer.playWhenReady = shouldPlay
        exoPlayer.prepare()
    }

    fun importExternalSubtitle(uri: Uri, onComplete: ((Boolean, String) -> Unit)? = null) {
        engineScope.launch(Dispatchers.IO) {
            val rawName = queryDisplayName(uri) ?: uri.lastPathSegment ?: "Imported Subtitle"
            val ext = rawName.substringAfterLast('.', "").lowercase(Locale.ENGLISH).let {
                when (it) {
                    "vtt", "ass", "ssa", "ttml", "srt" -> it
                    else -> "srt"
                }
            }
            val rawBytes = runCatching {
                appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }.getOrNull()
            if (rawBytes == null || rawBytes.isEmpty()) {
                withContext(Dispatchers.Main.immediate) {
                    onComplete?.invoke(false, "Unable to read subtitle file.")
                }
                return@launch
            }
            val text = rawBytes.toString(Charsets.UTF_8)
            if (isHtmlPayload(text)) {
                withContext(Dispatchers.Main.immediate) {
                    onComplete?.invoke(false, "Invalid subtitle file.")
                }
                return@launch
            }
            val subDir = File(appContext.cacheDir, "player_imported_subs").apply { mkdirs() }
            val safeFile = File(subDir, "sub_${System.currentTimeMillis()}.$ext")
            safeFile.writeBytes(rawBytes)

            val parsedCues = parseAnySubtitleCues(text)
            val mime = when (ext) {
                "vtt" -> MimeTypes.TEXT_VTT
                "ass", "ssa" -> MimeTypes.TEXT_SSA
                "ttml" -> MimeTypes.APPLICATION_TTML
                else -> MimeTypes.APPLICATION_SUBRIP
            }
            val label = rawName.substringBeforeLast('.').ifBlank { "Imported Subtitle" }
            val importedSource = PlayerSubtitleSource(
                id = "imported_${System.currentTimeMillis()}",
                label = "$label (Imported)",
                language = "und",
                url = Uri.fromFile(safeFile).toString(),
                mimeType = mime
            )
            withContext(Dispatchers.Main.immediate) {
                userDisabledSubtitlesForSource = false
                autoSelectedSubSourceId = null
                parsedCueUrl = importedSource.url
                if (parsedCues.isNotEmpty()) {
                    _uiState.update { it.copy(subtitleCues = parsedCues) }
                }
                updateExternalSubtitles(listOf(importedSource), forceSelectNew = true)
                onComplete?.invoke(true, label)
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }

    fun startPlayback() {
        val current = _uiState.value
        if (current.errorMessage != null) {
            retry()
            return
        }
        requestAudioFocus()
        _uiState.update { it.copy(hasUserStarted = true, hasEnded = false) }
        if (exoPlayer.playbackState == Player.STATE_IDLE && current.activeSource != null) {
            exoPlayer.prepare()
        }
        exoPlayer.playWhenReady = true
        exoPlayer.play()
        syncMediaSessionState()
    }

    fun togglePlayPause() {
        val st = _uiState.value
        if (!st.hasUserStarted) {
            startPlayback()
            return
        }
        if (exoPlayer.playbackState == Player.STATE_ENDED) {
            requestAudioFocus()
            exoPlayer.seekTo(0L)
            exoPlayer.playWhenReady = true
            exoPlayer.play()
            syncMediaSessionState()
            return
        }
        if (exoPlayer.isPlaying) {
            pause()
        } else {
            requestAudioFocus()
            exoPlayer.playWhenReady = true
            exoPlayer.play()
            syncMediaSessionState()
        }
    }

    fun pause(fromFocusLoss: Boolean = false) {
        if (!fromFocusLoss) {
            resumeOnFocusGain = false
            abandonAudioFocus()
        }
        updateDebouncedBuffering(false, immediate = true)
        exoPlayer.pause()
        syncMediaSessionState()
    }

    fun playIfPrepared() {
        val st = _uiState.value
        if (!st.hasUserStarted) return
        requestAudioFocus()
        exoPlayer.playWhenReady = true
        exoPlayer.play()
        syncMediaSessionState()
    }

    fun retry() {
        val src = _uiState.value.activeSource ?: return
        loadedSourceId = null
        loadAndPrebuffer(src)
        requestAudioFocus()
        _uiState.update { it.copy(hasUserStarted = true) }
        exoPlayer.playWhenReady = true
        exoPlayer.play()
        syncMediaSessionState()
    }

    fun seekTo(positionMs: Long) {
        val duration = exoPlayer.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
        val target = positionMs.coerceIn(0L, duration)
        exoPlayer.seekTo(target)
        _uiState.update { it.copy(currentPositionMs = target, hasEnded = false) }
        syncMediaSessionState()
    }

    fun seekBy(deltaMs: Long) {
        seekTo(exoPlayer.currentPosition + deltaMs)
    }

    fun updateSkipSegments(segments: List<PlayerSkipSegment>) {
        _uiState.update { it.copy(skipSegments = segments.sortedBy { s -> s.startMs }) }
    }

    fun selectChapter(chapter: PlayerChapterEntry) {
        seekTo(chapter.startMs)
    }

    fun updatePreferences(
        preferredQualityHeight: Int? = null,
        preferredAudioLang: String? = null,
        secondaryAudioLang: String? = null,
        preferredSubLang: String? = null
    ) {
        prefQualityHeight = preferredQualityHeight?.takeIf { it > 0 }
        prefAudioLang = preferredAudioLang?.trim()?.takeIf { it.isNotBlank() }
        prefSecondaryAudioLang = secondaryAudioLang?.trim()?.takeIf { it.isNotBlank() }
        prefSubLang = preferredSubLang?.trim()?.takeIf { it.isNotBlank() }
        autoSelectedVideoSourceId = null
        autoSelectedAudioSourceId = null
        autoSelectedSubSourceId = null
        val st = _uiState.value
        if (st.activeSource != null && st.isPrepared) {
            applyPreferredTracksLocked(
                videoTracks = st.videoTracks,
                audioTracks = st.audioTracks,
                subTracks = st.subtitleTracks,
                allowSubDisable = !userDisabledSubtitlesForSource
            )
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        val safeSpeed = speed.coerceIn(0.25f, 3.0f)
        exoPlayer.setPlaybackSpeed(safeSpeed)
        _uiState.update { it.copy(playbackSpeed = safeSpeed) }
        syncMediaSessionState()
    }

    fun setSubtitleDelayMs(delayMs: Long) {
        val clamped = delayMs.coerceIn(-120_000L, 120_000L)
        _uiState.update { it.copy(subtitleDelayMs = clamped) }
    }

    fun shiftSubtitleDelay(deltaMs: Long) {
        setSubtitleDelayMs(_uiState.value.subtitleDelayMs + deltaMs)
    }

    fun setResizeMode(mode: PlayerResizeMode) {
        _uiState.update { it.copy(resizeMode = mode) }
    }

    fun cycleResizeMode(): PlayerResizeMode {
        val next = _uiState.value.resizeMode.next()
        setResizeMode(next)
        return next
    }

    fun setAudioBoost(fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        _uiState.update { it.copy(audioBoostFraction = clamped) }
        applyLoudnessBoost()
    }

    private fun applyLoudnessBoost() {
        val boost = _uiState.value.audioBoostFraction.coerceIn(0f, 1f)
        val sessionId = runCatching { exoPlayer.audioSessionId }.getOrDefault(C.AUDIO_SESSION_ID_UNSET)
        if (sessionId == C.AUDIO_SESSION_ID_UNSET || sessionId <= 0) return
        runCatching {
            if (loudnessEnhancer == null || loudnessSessionId != sessionId) {
                runCatching { loudnessEnhancer?.release() }
                loudnessEnhancer = LoudnessEnhancer(sessionId)
                loudnessSessionId = sessionId
            }
            loudnessEnhancer?.apply {
                setTargetGain((boost * 1500f).toInt())
                enabled = boost > 0.01f
            }
        }
    }

    private fun pickDefaultSubtitleTrack(tracks: List<PlayerTrackOption>): PlayerTrackOption? {
        val pref = prefSubLang?.lowercase(Locale.ENGLISH)?.trim()
        if (pref == "off" || pref == "none" || pref == "disabled") {
            return null
        }
        val supported = tracks.filter { it.isSupported }.ifEmpty { tracks }
        if (!pref.isNullOrBlank()) {
            supported.firstOrNull { matchesLanguageCode(it, pref) }?.let { return it }
        }
        return supported.firstOrNull { matchesLanguageCode(it, "en") } ?: supported.firstOrNull()
    }

    private fun applyPreferredTracksLocked(
        videoTracks: List<PlayerTrackOption>,
        audioTracks: List<PlayerTrackOption>,
        subTracks: List<PlayerTrackOption>,
        allowSubDisable: Boolean
    ) {
        val sourceId = loadedSourceId ?: return

        if (videoTracks.isNotEmpty() && autoSelectedVideoSourceId != sourceId) {
            autoSelectedVideoSourceId = sourceId
            val targetH = prefQualityHeight
            if (targetH != null) {
                val best = videoTracks.minByOrNull { opt ->
                    val h = opt.sortRank / 10_000
                    kotlin.math.abs(h - targetH)
                }
                if (best != null && best.id != _uiState.value.selectedVideoTrackId) {
                    selectVideoTrack(best.id)
                }
            }
        }

        if (audioTracks.isNotEmpty() && autoSelectedAudioSourceId != sourceId) {
            autoSelectedAudioSourceId = sourceId
            val preferred = prefAudioLang?.let { lang ->
                audioTracks.firstOrNull { it.isSupported && matchesLanguageCode(it, lang) }
            } ?: prefSecondaryAudioLang?.let { lang ->
                audioTracks.firstOrNull { it.isSupported && matchesLanguageCode(it, lang) }
            }
            if (preferred != null && preferred.id != _uiState.value.selectedAudioTrackId) {
                selectAudioTrack(preferred.id)
            }
        }

        if (allowSubDisable && subTracks.isNotEmpty() && autoSelectedSubSourceId != sourceId) {
            autoSelectedSubSourceId = sourceId
            val pref = prefSubLang?.lowercase(Locale.ENGLISH)?.trim()
            if (pref == "off" || pref == "none" || pref == "disabled") {
                if (_uiState.value.subtitlesEnabled || _uiState.value.selectedSubtitleTrackId != null) {
                    selectSubtitleTrack(null)
                }
            } else {
                val preferredSub = pickDefaultSubtitleTrack(subTracks)
                if (preferredSub != null && preferredSub.id != _uiState.value.selectedSubtitleTrackId) {
                    selectSubtitleTrack(preferredSub.id)
                }
            }
        }
    }

    private fun matchesLanguageCode(track: PlayerTrackOption, code: String): Boolean {
        val norm = code.lowercase(Locale.ENGLISH).trim()
        if (norm.isBlank()) return false
        val tLang = track.language?.lowercase(Locale.ENGLISH).orEmpty()
        val tLabel = track.label.lowercase(Locale.ENGLISH)
        val aliases = when (norm) {
            "en", "eng", "english" -> setOf("en", "eng", "english")
            "ja", "jpn", "japanese" -> setOf("ja", "jpn", "japanese", "jp")
            "hi", "hin", "hindi" -> setOf("hi", "hin", "hindi")
            "es", "spa", "spanish" -> setOf("es", "spa", "spanish")
            "fr", "fra", "fre", "french" -> setOf("fr", "fra", "fre", "french")
            "de", "deu", "ger", "german" -> setOf("de", "deu", "ger", "german")
            "ko", "kor", "korean" -> setOf("ko", "kor", "korean")
            "zh", "zho", "chi", "chinese" -> setOf("zh", "zho", "chi", "chinese")
            "ar", "ara", "arabic" -> setOf("ar", "ara", "arabic")
            "pt", "por", "portuguese" -> setOf("pt", "por", "portuguese")
            "ru", "rus", "russian" -> setOf("ru", "rus", "russian")
            "it", "ita", "italian" -> setOf("it", "ita", "italian")
            else -> setOf(norm)
        }
        return aliases.any { a ->
            tLang == a || tLang.startsWith("$a-") || tLang.startsWith("${a}_") || tLabel.contains(a)
        }
    }

    fun selectVideoTrack(trackId: String?) {
        val builder = exoPlayer.trackSelectionParameters.buildUpon()
        if (trackId == null) {
            builder.clearOverridesOfType(C.TRACK_TYPE_VIDEO)
        } else {
            val option = _uiState.value.videoTracks.firstOrNull { it.id == trackId } ?: return
            val group = currentTracksSnapshot.groups.getOrNull(option.groupIndex) ?: return
            builder.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, listOf(option.trackIndex)))
        }
        exoPlayer.trackSelectionParameters = builder.build()
        _uiState.update { st ->
            st.copy(
                selectedVideoTrackId = trackId,
                videoTracks = st.videoTracks.map { it.copy(isSelected = it.id == trackId) }
            )
        }
    }

    fun selectAudioTrack(trackId: String) {
        val option = _uiState.value.audioTracks.firstOrNull { it.id == trackId } ?: return
        val group = currentTracksSnapshot.groups.getOrNull(option.groupIndex) ?: return
        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, listOf(option.trackIndex)))
            .build()
        _uiState.update { st ->
            st.copy(
                selectedAudioTrackId = trackId,
                audioTracks = st.audioTracks.map { it.copy(isSelected = it.id == trackId) }
            )
        }
    }

    fun selectSubtitleTrack(trackId: String?) {
        userDisabledSubtitlesForSource = (trackId == null)
        val builder = exoPlayer.trackSelectionParameters.buildUpon()
        if (trackId == null) {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            builder.clearOverridesOfType(C.TRACK_TYPE_TEXT)
            exoPlayer.trackSelectionParameters = builder.build()
            _uiState.update { st ->
                st.copy(
                    subtitlesEnabled = false,
                    selectedSubtitleTrackId = null,
                    activeMedia3Cues = "",
                    subtitleTracks = st.subtitleTracks.map { it.copy(isSelected = false) }
                )
            }
            return
        }

        val option = _uiState.value.subtitleTracks.firstOrNull { it.id == trackId } ?: return
        val group = currentTracksSnapshot.groups.getOrNull(option.groupIndex) ?: return
        builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
        builder.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, listOf(option.trackIndex)))
        exoPlayer.trackSelectionParameters = builder.build()
        _uiState.update { st ->
            st.copy(
                subtitlesEnabled = true,
                selectedSubtitleTrackId = trackId,
                subtitleTracks = st.subtitleTracks.map { it.copy(isSelected = it.id == trackId) }
            )
        }
        refreshCueTimelineForSelectedSubtitle()
    }

    fun toggleSubtitles() {
        val st = _uiState.value
        if (st.subtitlesEnabled) {
            selectSubtitleTrack(null)
        } else {
            val targetId = st.selectedSubtitleTrackId
                ?: st.subtitleTracks.firstOrNull { it.isSupported }?.id
            if (targetId != null) {
                selectSubtitleTrack(targetId)
            } else {
                exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .build()
                _uiState.update { it.copy(subtitlesEnabled = true) }
            }
        }
    }

    private fun refreshCueTimelineForSelectedSubtitle() {
        val st = _uiState.value
        val source = st.activeSource ?: return
        val extSubs = source.externalSubtitles
        if (extSubs.isEmpty()) return

        val selected = st.subtitleTracks.firstOrNull { it.id == st.selectedSubtitleTrackId }
        val matchedExt = extSubs.firstOrNull { ext ->
            selected != null && (
                selected.label.equals(ext.label, ignoreCase = true) ||
                    (!selected.language.isNullOrBlank() && selected.language.equals(ext.language, ignoreCase = true))
                )
        } ?: extSubs.firstOrNull() ?: return

        if (matchedExt.url == parsedCueUrl) return
        cueParseJob?.cancel()
        cueParseJob = engineScope.launch(Dispatchers.IO) {
            val rawText = loadSubtitleRawText(matchedExt) ?: return@launch
            val cues = parseAnySubtitleCues(rawText)
            if (cues.isNotEmpty()) {
                parsedCueUrl = matchedExt.url
                withContext(Dispatchers.Main.immediate) {
                    _uiState.update { it.copy(subtitleCues = cues) }
                }
            }
        }
    }

    private fun isLikelyValidSubtitleSource(sub: PlayerSubtitleSource): Boolean {
        val u = sub.url.trim()
        if (u.isBlank()) return false
        val scheme = runCatching { Uri.parse(u).scheme?.lowercase(Locale.ENGLISH) }.getOrNull() ?: return false
        if (scheme !in setOf("http", "https", "file", "content")) return false
        val lower = u.lowercase(Locale.ENGLISH)
        return !(lower.endsWith(".jpg") || lower.endsWith(".png") || lower.endsWith(".webp") || lower.endsWith(".mp4"))
    }

    private fun isHtmlPayload(raw: String): Boolean {
        val trimmed = raw.trimStart().take(320).lowercase(Locale.ENGLISH)
        return trimmed.startsWith("<!doctype html") ||
            trimmed.startsWith("<html") ||
            trimmed.contains("<head>") ||
            (trimmed.contains("<title>") && trimmed.contains("404"))
    }

    private fun loadSubtitleRawText(sub: PlayerSubtitleSource): String? {
        val u = sub.url.trim()
        val raw = runCatching {
            when {
                u.startsWith("file:", ignoreCase = true) -> {
                    val path = Uri.parse(u).path ?: return null
                    File(path).takeIf { it.exists() }?.readText()
                }
                u.startsWith("content:", ignoreCase = true) -> {
                    appContext.contentResolver.openInputStream(Uri.parse(u))?.bufferedReader()?.use { it.readText() }
                }
                u.startsWith("http", ignoreCase = true) -> {
                    val reqBuilder = Request.Builder().url(u)
                    sub.headers.forEach { (k, v) ->
                        if (k.isNotBlank() && v.isNotBlank()) reqBuilder.header(k, v)
                    }
                    okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        val ctype = resp.header("Content-Type").orEmpty().lowercase(Locale.ENGLISH)
                        if (resp.isSuccessful && !ctype.contains("text/html")) resp.body?.string() else null
                    }
                }
                else -> null
            }
        }.getOrNull() ?: return null
        if (isHtmlPayload(raw)) return null
        return raw
    }

    private fun parseAnySubtitleCues(raw: String): List<PlayerSubtitleCue> {
        val clean = raw.removePrefix("\uFEFF")
        return if (clean.contains("[Events]") && clean.contains("Dialogue:", ignoreCase = true)) {
            parseAssSsaCues(clean).ifEmpty { parseSrtOrVttCues(clean) }
        } else {
            parseSrtOrVttCues(clean)
        }
    }

    private fun parseAssSsaCues(raw: String): List<PlayerSubtitleCue> {
        val result = ArrayList<PlayerSubtitleCue>(256)
        var startIdx = 1
        var endIdx = 2
        var textIdx = 9
        raw.lines().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.startsWith("Format:", ignoreCase = true)) {
                val cols = trimmed.substringAfter(':').split(',').map { it.trim().lowercase(Locale.ENGLISH) }
                cols.indexOf("start").takeIf { it >= 0 }?.let { startIdx = it }
                cols.indexOf("end").takeIf { it >= 0 }?.let { endIdx = it }
                cols.indexOf("text").takeIf { it >= 0 }?.let { textIdx = it }
            } else if (trimmed.startsWith("Dialogue:", ignoreCase = true)) {
                val body = trimmed.substringAfter(':')
                val parts = body.split(',', limit = textIdx + 1)
                if (parts.size > textIdx) {
                    val startMs = parseAssTimestampMs(parts[startIdx].trim())
                    val endMs = parseAssTimestampMs(parts[endIdx].trim())
                    val text = parts[textIdx]
                        .replace(Regex("""\{[^}]*\}"""), "")
                        .replace("\\N", "\n")
                        .replace("\\n", "\n")
                        .trim()
                    if (startMs >= 0L && endMs >= startMs && text.isNotEmpty()) {
                        result.add(PlayerSubtitleCue(startMs = startMs, endMs = endMs, text = text))
                    }
                }
            }
        }
        return result
    }

    private fun parseAssTimestampMs(ts: String): Long {
        val parts = ts.split(':')
        if (parts.size != 3) return -1L
        val h = parts[0].toLongOrNull() ?: return -1L
        val m = parts[1].toLongOrNull() ?: return -1L
        val secParts = parts[2].split('.')
        val s = secParts.getOrNull(0)?.toLongOrNull() ?: return -1L
        val cs = secParts.getOrNull(1)?.padEnd(2, '0')?.take(2)?.toLongOrNull() ?: 0L
        return (h * 3600L + m * 60L + s) * 1000L + cs * 10L
    }

    private fun parseSrtOrVttCues(raw: String): List<PlayerSubtitleCue> {
        val result = ArrayList<PlayerSubtitleCue>(256)
        val blocks = raw.replace("\r\n", "\n").replace("\r", "\n").split(Regex("\n\\s*\n"))
        val timeRegex = Regex(
            """(\d{1,2}:)?(\d{2}):(\d{2})[.,](\d{3})\s*-->\s*(\d{1,2}:)?(\d{2}):(\d{2})[.,](\d{3})"""
        )
        for (block in blocks) {
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue
            val timeIdx = lines.indexOfFirst { timeRegex.containsMatchIn(it) }
            if (timeIdx < 0) continue
            val match = timeRegex.find(lines[timeIdx]) ?: continue
            val startMs = parseTimestampMs(
                match.groupValues[1],
                match.groupValues[2],
                match.groupValues[3],
                match.groupValues[4]
            )
            val endMs = parseTimestampMs(
                match.groupValues[5],
                match.groupValues[6],
                match.groupValues[7],
                match.groupValues[8]
            )
            val cueText = lines.drop(timeIdx + 1)
                .joinToString("\n")
                .replace(Regex("<[^>]+>"), "")
                .trim()
            if (cueText.isNotEmpty() && endMs >= startMs) {
                result.add(PlayerSubtitleCue(startMs = startMs, endMs = endMs, text = cueText))
            }
        }
        return result
    }

    private fun parseTimestampMs(hPart: String, mPart: String, sPart: String, msPart: String): Long {
        val h = hPart.trimEnd(':').toLongOrNull() ?: 0L
        val m = mPart.toLongOrNull() ?: 0L
        val s = sPart.toLongOrNull() ?: 0L
        val ms = msPart.toLongOrNull() ?: 0L
        return ((h * 3600L + m * 60L + s) * 1000L) + ms
    }

    fun stopImmediatelyForSwitch() {
        loadedSourceId = null
        attachedSubUrls = emptySet()
        userDisabledSubtitlesForSource = false
        autoSelectedVideoSourceId = null
        autoSelectedAudioSourceId = null
        autoSelectedSubSourceId = null
        parsedCueUrl = null
        pendingInitialResumeMs = 0L
        cueParseJob?.cancel()
        bufferingDebounceJob?.cancel()
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        _uiState.update { st ->
            PlayerUiState(
                playbackSpeed = st.playbackSpeed,
                resizeMode = st.resizeMode,
                audioBoostFraction = st.audioBoostFraction,
                isBuffering = true,
                bufferingMessage = st.bufferingMessage
            )
        }
        syncMediaSessionState()
    }

    fun clear() {
        loadedSourceId = null
        attachedSubUrls = emptySet()
        userDisabledSubtitlesForSource = false
        autoSelectedVideoSourceId = null
        autoSelectedAudioSourceId = null
        autoSelectedSubSourceId = null
        parsedCueUrl = null
        pendingInitialResumeMs = 0L
        cueParseJob?.cancel()
        bufferingDebounceJob?.cancel()
        abandonAudioFocus()
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        _uiState.value = PlayerUiState()
        applyLoudnessBoost()
        mediaSession.isActive = false
    }

    fun clearPlayerCaches() {
        clear()
        runCatching {
            appContext.cacheDir.listFiles()?.forEach { f ->
                val name = f.name.lowercase()
                if (name.contains("exo") || name.contains("media3") ||
                    name.contains("player_tmp") || name.contains("player_imported_subs")
                ) {
                    f.deleteRecursively()
                }
            }
        }
    }

    fun release() {
        tickerJob?.cancel()
        cueParseJob?.cancel()
        bufferingDebounceJob?.cancel()
        abandonAudioFocus()
        engineScope.cancel()
        runCatching { loudnessEnhancer?.release() }
        loudnessEnhancer = null
        loudnessSessionId = C.AUDIO_SESSION_ID_UNSET
        runCatching {
            mediaSession.isActive = false
            mediaSession.release()
        }
        exoPlayer.release()
    }

    private fun updateDebouncedBuffering(buffering: Boolean, immediate: Boolean) {
        if (!buffering || immediate) {
            bufferingDebounceJob?.cancel()
            bufferingDebounceJob = null
            if (_uiState.value.isBuffering != buffering) {
                _uiState.update { it.copy(isBuffering = buffering) }
            }
            return
        }
        if (_uiState.value.isBuffering || bufferingDebounceJob?.isActive == true) return
        bufferingDebounceJob = engineScope.launch {
            delay(180L)
            val st = _uiState.value
            if (st.errorMessage == null && (st.isPlaying || !st.isPrepared)) {
                _uiState.update { it.copy(isBuffering = true) }
            }
        }
    }

    private fun requestAudioFocus() {
        if (hasAudioFocus) return
        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attrs = AndroidAudioAttributes.Builder()
                .setUsage(AndroidAudioAttributes.USAGE_MEDIA)
                .setContentType(AndroidAudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
            val req = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(audioFocusListener)
                .build()
                .also { audioFocusRequest = it }
            audioManager.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                audioFocusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            )
        }
        hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonAudioFocus() {
        hasAudioFocus = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
        } else {
            @Suppress("DEPRECATION")
            runCatching { audioManager.abandonAudioFocus(audioFocusListener) }
        }
    }

    private fun syncMediaSessionMetadata(source: PlaybackSource) {
        runCatching {
            val meta = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, source.title)
                .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, source.episodeLabel)
                .build()
            mediaSession.setMetadata(meta)
        }
    }

    private fun syncMediaSessionState() {
        val st = _uiState.value
        val active = st.activeSource != null && st.errorMessage == null && (st.isPlaying || st.hasUserStarted)
        runCatching {
            mediaSession.isActive = active
            val pbState = when {
                st.errorMessage != null -> PlaybackState.STATE_ERROR
                st.isBuffering && st.isPlaying -> PlaybackState.STATE_BUFFERING
                st.isPlaying -> PlaybackState.STATE_PLAYING
                st.isPrepared -> PlaybackState.STATE_PAUSED
                else -> PlaybackState.STATE_STOPPED
            }
            mediaSession.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(
                        PlaybackState.ACTION_PLAY or
                            PlaybackState.ACTION_PAUSE or
                            PlaybackState.ACTION_PLAY_PAUSE or
                            PlaybackState.ACTION_SEEK_TO or
                            PlaybackState.ACTION_FAST_FORWARD or
                            PlaybackState.ACTION_REWIND
                    )
                    .setState(pbState, st.currentPositionMs, if (st.isPlaying) st.playbackSpeed else 0f)
                    .build()
            )
        }
    }

    private fun startPositionTicker() {
        tickerJob?.cancel()
        tickerJob = engineScope.launch {
            var tickCount = 0
            while (isActive) {
                val dur = exoPlayer.duration.takeIf { it > 0L && it != C.TIME_UNSET } ?: 0L
                val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
                val buf = exoPlayer.bufferedPosition.coerceAtLeast(0L)
                _uiState.update {
                    if (it.currentPositionMs != pos || it.durationMs != dur || it.bufferedPositionMs != buf) {
                        it.copy(currentPositionMs = pos, durationMs = dur, bufferedPositionMs = buf)
                    } else it
                }
                tickCount++
                if (tickCount % 8 == 0) {
                    val st = _uiState.value
                    val srcId = st.activeSource?.id
                    if (!srcId.isNullOrBlank() && st.isPrepared && st.durationMs > 5_000L && st.currentPositionMs > 0L) {
                        onProgressUpdate?.invoke(srcId, st.currentPositionMs, st.durationMs)
                    }
                }
                delay(250L)
            }
        }
    }

    private fun syncMedia3Snapshot(playbackState: Int) {
        val dur = exoPlayer.duration.takeIf { it > 0L && it != C.TIME_UNSET } ?: _uiState.value.durationMs
        if (playbackState == Player.STATE_READY && pendingInitialResumeMs > 2_000L && dur > pendingInitialResumeMs + 3_000L) {
            val target = pendingInitialResumeMs
            pendingInitialResumeMs = 0L
            exoPlayer.seekTo(target)
        } else if (playbackState == Player.STATE_READY) {
            pendingInitialResumeMs = 0L
        }
        val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
        val buf = exoPlayer.bufferedPosition.coerceAtLeast(0L)
        val ready = playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED
        val ended = playbackState == Player.STATE_ENDED
        val rawBuffering = playbackState == Player.STATE_BUFFERING &&
            (exoPlayer.playWhenReady || !_uiState.value.isPrepared) &&
            _uiState.value.errorMessage == null
        if (rawBuffering) {
            updateDebouncedBuffering(true, immediate = !_uiState.value.isPrepared)
        } else {
            updateDebouncedBuffering(false, immediate = true)
        }
        _uiState.update {
            it.copy(
                isPrepared = ready || it.isPrepared,
                isPlaying = exoPlayer.isPlaying,
                hasEnded = ended,
                bufferingMessage = if (ready && !rawBuffering) null else it.bufferingMessage,
                durationMs = dur,
                currentPositionMs = pos,
                bufferedPositionMs = buf
            )
        }
    }

    private fun parseMedia3Tracks(tracks: Tracks) {
        val videoList = mutableListOf<PlayerTrackOption>()
        val audioList = mutableListOf<PlayerTrackOption>()
        val subList = mutableListOf<PlayerTrackOption>()

        val hasVideoOverride = exoPlayer.trackSelectionParameters.overrides.keys.any { it.type == C.TRACK_TYPE_VIDEO }
        val textDisabled = exoPlayer.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)

        tracks.groups.forEachIndexed { groupIdx, group ->
            when (group.type) {
                C.TRACK_TYPE_VIDEO -> {
                    for (tIdx in 0 until group.length) {
                        if (!group.isTrackSupported(tIdx)) continue
                        val fmt = group.getTrackFormat(tIdx)
                        if (fmt.height <= 0 && fmt.width <= 0) continue
                        val qualityStr = when {
                            fmt.height >= 2160 -> "4K (${fmt.height}p)"
                            fmt.height > 0 -> "${fmt.height}p"
                            else -> "${fmt.width}w"
                        }
                        val bitrateStr = fmt.bitrate.takeIf { it > 0 }?.let { bps ->
                            String.format(Locale.US, "%.1f Mbps", bps / 1_000_000f)
                        }
                        val id = "v_${groupIdx}_${tIdx}_${fmt.id.orEmpty()}"
                        val isSelected = hasVideoOverride && group.isTrackSelected(tIdx)
                        videoList.add(
                            PlayerTrackOption(
                                groupIndex = groupIdx,
                                trackIndex = tIdx,
                                id = id,
                                label = qualityStr,
                                detail = bitrateStr,
                                sortRank = fmt.height * 10_000 + (fmt.bitrate / 1000).coerceAtLeast(0),
                                isSelected = isSelected,
                                isSupported = true
                            )
                        )
                    }
                }

                C.TRACK_TYPE_AUDIO -> {
                    for (tIdx in 0 until group.length) {
                        val fmt = group.getTrackFormat(tIdx)
                        val langName = formatTrackLanguage(fmt.language)
                        val rawLabel = fmt.label?.takeIf { it.isNotBlank() }
                        val title = when {
                            rawLabel != null && langName != null && !rawLabel.equals(langName, ignoreCase = true) ->
                                "$langName • $rawLabel"
                            rawLabel != null -> rawLabel
                            langName != null -> langName
                            else -> "Track ${audioList.size + 1}"
                        }
                        val channels = fmt.channelCount.takeIf { it > 0 }?.let { ch ->
                            when (ch) {
                                1 -> "Mono"
                                2 -> "Stereo"
                                6 -> "5.1"
                                8 -> "7.1"
                                else -> "${ch}ch"
                            }
                        }
                        val id = "a_${groupIdx}_${tIdx}_${fmt.id.orEmpty()}"
                        audioList.add(
                            PlayerTrackOption(
                                groupIndex = groupIdx,
                                trackIndex = tIdx,
                                id = id,
                                label = title,
                                language = fmt.language,
                                detail = channels,
                                sortRank = tIdx,
                                isSelected = group.isTrackSelected(tIdx),
                                isSupported = group.isTrackSupported(tIdx)
                            )
                        )
                    }
                }

                C.TRACK_TYPE_TEXT -> {
                    for (tIdx in 0 until group.length) {
                        val fmt = group.getTrackFormat(tIdx)
                        val langName = formatTrackLanguage(fmt.language)
                        val rawLabel = fmt.label?.takeIf { it.isNotBlank() }
                        val title = when {
                            rawLabel != null && !rawLabel.equals("und", ignoreCase = true) -> rawLabel
                            langName != null -> langName
                            else -> "Subtitle ${subList.size + 1}"
                        }
                        val id = "s_${groupIdx}_${tIdx}_${fmt.id.orEmpty()}"
                        val isSelected = !textDisabled && group.isTrackSelected(tIdx)
                        subList.add(
                            PlayerTrackOption(
                                groupIndex = groupIdx,
                                trackIndex = tIdx,
                                id = id,
                                label = title,
                                language = fmt.language,
                                detail = fmt.sampleMimeType?.substringAfter('/')?.uppercase(),
                                sortRank = tIdx,
                                isSelected = isSelected,
                                isSupported = group.isTrackSupported(tIdx)
                            )
                        )
                    }
                }
            }
        }

        val distinctVideo = videoList
            .sortedByDescending { it.sortRank }
            .distinctBy { "${it.label}_${it.detail}" }

        val selectedVideoId = if (hasVideoOverride) distinctVideo.firstOrNull { it.isSelected }?.id else null
        val selectedAudioId = audioList.firstOrNull { it.isSelected }?.id
        val selectedSubId = if (!textDisabled) subList.firstOrNull { it.isSelected }?.id else null

        _uiState.update {
            it.copy(
                videoTracks = distinctVideo,
                selectedVideoTrackId = selectedVideoId,
                audioTracks = audioList,
                selectedAudioTrackId = selectedAudioId,
                subtitleTracks = subList,
                selectedSubtitleTrackId = selectedSubId,
                subtitlesEnabled = !textDisabled
            )
        }

        applyPreferredTracksLocked(
            videoTracks = distinctVideo,
            audioTracks = audioList,
            subTracks = subList,
            allowSubDisable = !textDisabled && !userDisabledSubtitlesForSource
        )
    }

    private fun buildMediaSourceForSource(source: PlaybackSource): MediaSource {
        val normalizedMime = normalizeMediaMimeType(source.mimeType, source.streamUrl, source.typeBadge)
        if (normalizedMime == MimeTypes.APPLICATION_M3U8) {
            val videoOnlyItem = MediaItem.Builder()
                .setMediaId(source.id)
                .setUri(source.streamUrl.trim())
                .setMimeType(MimeTypes.APPLICATION_M3U8)
                .build()
            val hlsSource = hlsMediaSourceFactory.createMediaSource(videoOnlyItem)
            val subConfigs = buildSubtitleConfigurations(source)
            if (subConfigs.isEmpty()) return hlsSource
            val subFactory = SingleSampleMediaSource.Factory(mediaDataSourceFactory)
            val sources = ArrayList<MediaSource>(subConfigs.size + 1)
            sources.add(hlsSource)
            subConfigs.forEach { cfg ->
                sources.add(subFactory.createMediaSource(cfg, C.TIME_UNSET))
            }
            return MergingMediaSource(*sources.toTypedArray())
        }
        return defaultMediaSourceFactory.createMediaSource(buildMediaItem(source))
    }

    private fun buildSubtitleConfigurations(source: PlaybackSource): List<MediaItem.SubtitleConfiguration> {
        return source.externalSubtitles.mapNotNull { sub ->
            val subUrl = sub.url.trim()
            if (subUrl.isBlank()) return@mapNotNull null
            val subMime = normalizeSubtitleMimeType(sub.mimeType, subUrl)
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(subUrl))
                .setId(sub.id)
                .setMimeType(subMime)
                .setLanguage(sub.language.takeIf { it.isNotBlank() })
                .setLabel(sub.label.takeIf { it.isNotBlank() } ?: sub.language)
                .setSelectionFlags(0)
                .build()
        }
    }

    private fun buildMediaItem(source: PlaybackSource): MediaItem {
        val builder = MediaItem.Builder()
            .setMediaId(source.id)
            .setUri(source.streamUrl.trim())

        normalizeMediaMimeType(source.mimeType, source.streamUrl, source.typeBadge)?.let { mime ->
            builder.setMimeType(mime)
        }

        val subConfigs = source.externalSubtitles.mapNotNull { sub ->
            val subUrl = sub.url.trim()
            if (subUrl.isBlank()) return@mapNotNull null
            val subMime = normalizeSubtitleMimeType(sub.mimeType, subUrl)
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(subUrl))
                .setId(sub.id)
                .setMimeType(subMime)
                .setLanguage(sub.language.takeIf { it.isNotBlank() })
                .setLabel(sub.label.takeIf { it.isNotBlank() } ?: sub.language)
                .setSelectionFlags(0)
                .build()
        }

        if (subConfigs.isNotEmpty()) {
            builder.setSubtitleConfigurations(subConfigs)
        }

        return builder.build()
    }

    private fun normalizeMediaMimeType(explicit: String?, url: String, typeBadge: String): String? {
        val lower = url.substringBefore('?').substringBefore('#').lowercase(Locale.ENGLISH)
        return when {
            explicit.equals("application/x-mpegURL", ignoreCase = true) ||
                typeBadge.equals("HLS", ignoreCase = true) ||
                url.contains(".m3u8", ignoreCase = true) ||
                lower.endsWith("/master.txt") ||
                lower.contains("deeznuts.txt") -> MimeTypes.APPLICATION_M3U8
            explicit.equals("application/dash+xml", ignoreCase = true) ||
                typeBadge.equals("DASH", ignoreCase = true) ||
                url.contains(".mpd", ignoreCase = true) -> MimeTypes.APPLICATION_MPD
            explicit.equals("video/x-matroska", ignoreCase = true) ||
                typeBadge.equals("MKV", ignoreCase = true) ||
                lower.endsWith(".mkv") -> MimeTypes.VIDEO_MATROSKA
            explicit.equals("video/webm", ignoreCase = true) ||
                lower.endsWith(".webm") -> MimeTypes.VIDEO_WEBM
            explicit.equals("video/mp4", ignoreCase = true) ||
                typeBadge.equals("MP4", ignoreCase = true) ||
                lower.endsWith(".mp4") ||
                lower.endsWith(".m4v") -> MimeTypes.VIDEO_MP4
            else -> explicit
        }
    }

    private fun normalizeSubtitleMimeType(explicit: String?, url: String): String {
        val lower = url.substringBefore('?').substringBefore('#').lowercase(Locale.ENGLISH)
        return when {
            explicit == MimeTypes.TEXT_VTT ||
                lower.endsWith(".vtt") ||
                lower.endsWith("/asset.txt") -> MimeTypes.TEXT_VTT
            explicit == MimeTypes.TEXT_SSA || lower.endsWith(".ass") || lower.endsWith(".ssa") -> MimeTypes.TEXT_SSA
            explicit == MimeTypes.APPLICATION_TTML || lower.endsWith(".ttml") || lower.endsWith(".dfxp") ->
                MimeTypes.APPLICATION_TTML
            else -> MimeTypes.APPLICATION_SUBRIP
        }
    }

    private fun validatePlayableUrl(url: String, typeBadge: String): String? {
        if (url.isBlank()) return "Empty stream URL."
        if (url.startsWith("magnet:", ignoreCase = true) || typeBadge.equals("TORRENT", ignoreCase = true)) {
            return "Torrent links are not supported. Pick an HLS, DASH, MP4, or MKV server below."
        }
        if (typeBadge.equals("WEB", ignoreCase = true)) {
            return "This entry is an external webpage link. Pick a direct HLS, DASH, MP4, or MKV server below."
        }
        val scheme = runCatching { Uri.parse(url).scheme?.lowercase(Locale.ENGLISH) }.getOrNull()
        if (scheme != "http" && scheme != "https" && scheme != "content" && scheme != "file") {
            return "Unsupported stream scheme ($scheme). Pick another server below."
        }
        return null
    }

    private fun buildFriendlyPlaybackError(error: PlaybackException): String {
        val causeMsg = error.cause?.message?.takeIf { it.isNotBlank() }
            ?: error.cause?.localizedMessage?.takeIf { it.isNotBlank() }
        val codeTag = error.errorCodeName
        return when (error.errorCode) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                "Network timeout ($codeTag). Tap Retry or pick another server."
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
                "Server rejected playback (${causeMsg ?: codeTag}). Try another server."
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ->
                "Stream format unsupported (${causeMsg ?: codeTag}). Try another server."
            else -> listOfNotNull(causeMsg ?: error.localizedMessage, codeTag)
                .distinct()
                .joinToString(" • ")
                .ifBlank { "Playback failed. Try another server or tap Retry." }
        }
    }

    private fun formatTrackLanguage(raw: String?): String? {
        val code = raw?.trim()?.takeIf { it.isNotBlank() && !it.equals("und", ignoreCase = true) } ?: return null
        val display = Locale.forLanguageTag(code).getDisplayLanguage(Locale.ENGLISH)
        return display.takeIf { it.isNotBlank() && !it.equals(code, ignoreCase = true) }
            ?: code.uppercase(Locale.ENGLISH)
    }
}
