package dev.sillyplayer.media

// combined signal percentage; saved sliders remain independent and can each reach 300%
fun effectiveVolume(master: Float, song: Float): Float {
    val main = master.takeIf { it.isFinite() }?.coerceIn(0f, 300f) ?: 100f
    val modifier = song.takeIf { it.isFinite() }?.coerceIn(0f, 300f) ?: 100f
    return (main * modifier / 100f).coerceAtMost(300f)
}

fun songOutputGain(master: Float, song: Float): Float = effectiveVolume(master, song) / 100f

// exoplayer player.volume is linear amplitude while human hearing is logarithmic, so square the ramp so fades dont snap loud right away
fun perceptualFadeGain(progress: Float): Float {
    val p = progress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 1f
    return p * p
}

fun pitchEffectLabel(speed: Float): String = if (speed < 1f) "Daycore" else "Nightcore"

// drain the audio sink cleanly between tracks when fade transitions or per-song modifiers are active
fun shouldPauseAtMediaBoundary(
    owner: String,
    crossfadeMs: Int,
    currentSpeed: Float,
    currentNightcore: Boolean,
    currentVolume: Float,
    nextSpeed: Float,
    nextNightcore: Boolean,
    nextVolume: Float,
): Boolean =
    owner == "music" &&
        (crossfadeMs > 0 ||
            currentSpeed != nextSpeed ||
            currentNightcore != nextNightcore ||
            currentVolume != nextVolume)

fun shouldHoldTransitionFadeIn(
    crossfadeMs: Int,
    selectFade: Boolean,
    awaitingFadeInStart: Boolean,
    playWhenReady: Boolean,
    isAutoOrRepeat: Boolean,
): Boolean =
    crossfadeMs > 0 &&
        (selectFade || awaitingFadeInStart || (playWhenReady && isAutoOrRepeat))

const val ONLINE_SEEK_STEP_MS = 15_000L

fun onlineProviderLabel(provider: String): String =
    when (provider.lowercase()) {
        "youtube", "youtube-video" -> "YouTube"
        "soundcloud" -> "SoundCloud"
        "direct" -> "Direct Link"
        else -> "Browse"
    }

fun onlineTrackSubtitle(uploader: String, artist: String, provider: String): String {
    val creator =
        uploader.trim().ifBlank {
            artist.trim().takeUnless { it.equals("Unknown artist", ignoreCase = true) }.orEmpty()
        }
    val source = onlineProviderLabel(provider)
    return if (creator.isNotBlank()) "$creator · $source" else source
}

fun clampRelativeSeek(positionMs: Long, deltaMs: Long, durationMs: Long): Long {
    val target = positionMs + deltaMs
    return if (durationMs > 0L) target.coerceIn(0L, durationMs) else target.coerceAtLeast(0L)
}
