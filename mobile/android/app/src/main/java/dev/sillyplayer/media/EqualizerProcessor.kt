package dev.sillyplayer.media

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import dev.sillyplayer.data.DeviceEqProfile
import dev.sillyplayer.data.Preferences
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.*

data class EqSettings(
    val enabled: Boolean = false,
    val gains: List<Float> = List(10) { 0f },
    val preampDb: Float = 0f,
    val autoPreamp: Boolean = true,
    val bassDb: Float = 0f,
    val trebleDb: Float = 0f,
    val balance: Float = 0f,
    val mono: Boolean = false,
    val crossfeed: Boolean = false,
)

fun Preferences.toEqSettings() = EqSettings(eqEnabled, eq, eqPreamp, eqAutoPreamp, eqBass, eqTreble, stereoBalance, monoAudio, crossfeed)
fun EqSettings.toDeviceProfile(preset: String) = DeviceEqProfile(enabled, preset, gains, autoPreamp, preampDb, bassDb, trebleDb, balance, mono, crossfeed)
fun DeviceEqProfile.toEqSettings() = EqSettings(enabled, gains, preampDb, autoPreamp, bassDb, trebleDb, balance, mono, crossfeed)
fun Preferences.withEqSettings(d: EqSettings, preset: String, updatedAt: Long = eqStateUpdatedAt) = copy(
    eq = dev.sillyplayer.data.normalizeEqGains(d.gains), eqEnabled = d.enabled, eqPreset = preset,
    eqAutoPreamp = d.autoPreamp, eqPreamp = d.preampDb, eqBass = d.bassDb, eqTreble = d.trebleDb,
    stereoBalance = d.balance, monoAudio = d.mono, crossfeed = d.crossfeed, eqStateUpdatedAt = updatedAt,
)

private class CompiledDsp(
    val activeSlots: IntArray = IntArray(0),
    val b0: DoubleArray = DoubleArray(0),
    val b1: DoubleArray = DoubleArray(0),
    val b2: DoubleArray = DoubleArray(0),
    val a1: DoubleArray = DoubleArray(0),
    val a2: DoubleArray = DoubleArray(0),
    val targetPreamp: Double = 1.0,
    val leftGain: Double = 1.0,
    val rightGain: Double = 1.0,
    val mono: Boolean = false,
    val crossfeed: Boolean = false,
    val bs2bAlpha: Double = 0.0,
    val needsProcessing: Boolean = false,
)

class EqualizerProcessor : BaseAudioProcessor() {
    val settings = AtomicReference(EqSettings())
    @Volatile var signalGain: Float = 1f
    private val slotsPerChannel = 12 // 0-9 peaking bands, 10 low-shelf bass, 11 high-shelf treble
    private var channels = 2
    private var rate = 48000
    private var delay = DoubleArray(2 * slotsPerChannel * 2)
    private var bs2bLpL = 0.0
    private var bs2bLpR = 0.0
    private var currentPreamp = 1.0
    private var compiled = CompiledDsp()
    private var previous: EqSettings? = null
    private var wasBypassed = true
    private var scratchShorts = ShortArray(0)
    private var scratchSamples = DoubleArray(0)

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        channels = inputAudioFormat.channelCount
        rate = inputAudioFormat.sampleRate.coerceAtLeast(8000)
        delay = DoubleArray(channels * slotsPerChannel * 2)
        bs2bLpL = 0.0; bs2bLpR = 0.0
        wasBypassed = true
        val cur = settings.get()
        compiled = compile(cur)
        currentPreamp = compiled.targetPreamp
        previous = cur
        return inputAudioFormat
    }

    // swap immutable biquad coefficients without resetting delay lines so live slider drags never click
    private fun compile(value: EqSettings): CompiledDsp {
        val freqs = doubleArrayOf(31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0)
        val slots = IntArray(slotsPerChannel)
        val b0 = DoubleArray(slotsPerChannel); val b1 = DoubleArray(slotsPerChannel); val b2 = DoubleArray(slotsPerChannel)
        val a1 = DoubleArray(slotsPerChannel); val a2 = DoubleArray(slotsPerChannel)
        var count = 0
        var peakBoost = 0.0
        fun clampDb(v: Float) = (if (v.isFinite()) v else 0f).coerceIn(-12f, 12f).toDouble()

        if (value.enabled) {
            for (i in 0 until 10) {
                val gain = clampDb(value.gains.getOrElse(i) { 0f })
                val f = freqs[i]
                if (abs(gain) < 0.05 || f >= rate * 0.48) continue
                peakBoost = max(peakBoost, gain)
                val a = 10.0.pow(gain / 40.0); val w = 2.0 * PI * f / rate; val alpha = sin(w) / 2.0; val d = 1.0 + alpha / a
                if (!d.isFinite() || abs(d) < 1e-12) continue
                val cosW = -2.0 * cos(w) / d
                slots[count] = i; b0[count] = (1.0 + alpha * a) / d; b1[count] = cosW; b2[count] = (1.0 - alpha * a) / d
                a1[count] = cosW; a2[count] = (1.0 - alpha / a) / d; count++
            }
        }
        fun addShelf(slot: Int, freq: Double, rawDb: Float, high: Boolean) {
            val db = clampDb(rawDb)
            if (abs(db) < 0.05 || freq >= rate * 0.45) return
            peakBoost += max(0.0, db)
            val a = 10.0.pow(db / 40.0); val w = 2.0 * PI * freq / rate; val cosW = cos(w); val s = if (high) -1.0 else 1.0
            val tsa = sqrt(2.0 * a) * sin(w); val a0 = (a + 1.0) + s * (a - 1.0) * cosW + tsa
            if (!a0.isFinite() || abs(a0) <= 1e-12) return
            slots[count] = slot
            b0[count] = a * ((a + 1.0) - s * (a - 1.0) * cosW + tsa) / a0
            b1[count] = 2.0 * s * a * ((a - 1.0) - s * (a + 1.0) * cosW) / a0
            b2[count] = a * ((a + 1.0) - s * (a - 1.0) * cosW - tsa) / a0
            a1[count] = -2.0 * s * ((a - 1.0) + s * (a + 1.0) * cosW) / a0
            a2[count] = ((a + 1.0) + s * (a - 1.0) * cosW - tsa) / a0
            count++
        }
        addShelf(10, 80.0, value.bassDb, high = false)
        addShelf(11, 10000.0, value.trebleDb, high = true)

        val totalPreampDb = (clampDb(value.preampDb) - if (value.autoPreamp && peakBoost > 0.05) peakBoost else 0.0).coerceIn(-24.0, 12.0)
        val bal = (if (value.balance.isFinite()) value.balance else 0f).coerceIn(-1f, 1f).toDouble()
        val crossfeed = value.crossfeed && !value.mono && channels == 2
        return CompiledDsp(
            slots.copyOf(count), b0.copyOf(count), b1.copyOf(count), b2.copyOf(count), a1.copyOf(count), a2.copyOf(count),
            targetPreamp = 10.0.pow(totalPreampDb / 20.0).coerceIn(0.0625, 4.0),
            leftGain = if (bal > 0.0) 1.0 - bal else 1.0,
            rightGain = if (bal < 0.0) 1.0 + bal else 1.0,
            mono = value.mono,
            crossfeed = crossfeed,
            bs2bAlpha = exp(-2.0 * PI * 700.0 / rate).coerceIn(0.0, 0.9999),
            needsProcessing = count > 0 || abs(totalPreampDb) >= 0.05 || abs(bal) >= 0.005 || value.mono || crossfeed,
        )
    }

    private fun flushDenormal(z: Double) = if (!z.isFinite() || abs(z) < 1e-15) 0.0 else z
    // soft-knee saturation keeps boosted EQ/preamp peaks musical instead of harsh digital clipping
    private fun softLimit(x: Double): Double {
        if (!x.isFinite()) return 0.0
        val ax = abs(x)
        if (ax <= 0.95) return x
        val limited = 0.95 + 0.05 * tanh((ax - 0.95) / 0.05)
        return if (x >= 0.0) limited else -limited
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        // media3 polls with EMPTY_BUFFER before PCM arrives and while draining
        // BaseAudioProcessor shares that buffer so bail out before touching it
        if (!inputBuffer.hasRemaining()) return
        val latest = settings.get()
        if (latest !== previous && latest != previous) { compiled = compile(latest); previous = latest }
        val dsp = compiled
        val remainingBytes = inputBuffer.remaining()
        val output = replaceOutputBuffer(remainingBytes).order(ByteOrder.nativeOrder())
        val gain = signalGain.takeIf { it.isFinite() }?.coerceIn(1f, 3f) ?: 1f
        if (!dsp.needsProcessing) {
            // clear filter state once when entering bypass so re-enabling later never replays old tails
            if (!wasBypassed) {
                delay.fill(0.0); bs2bLpL = 0.0; bs2bLpR = 0.0
                wasBypassed = true
            }
            if (gain == 1f) {
                currentPreamp = dsp.targetPreamp
                output.put(inputBuffer); output.flip(); return
            }
        } else {
            wasBypassed = false
        }
        val sampleCount = remainingBytes / 2
        if (sampleCount == 0) { output.flip(); return }
        if (scratchShorts.size < sampleCount) scratchShorts = ShortArray(sampleCount)
        val shorts = scratchShorts
        inputBuffer.order(ByteOrder.nativeOrder()).asShortBuffer().get(shorts, 0, sampleCount)
        inputBuffer.position(inputBuffer.position() + sampleCount * 2)

        if (!dsp.needsProcessing) {
            for (i in 0 until sampleCount) shorts[i] = (shorts[i].toFloat() * gain).roundToInt().coerceIn(-32768, 32767).toShort()
        } else {
            if (scratchSamples.size < sampleCount) scratchSamples = DoubleArray(sampleCount)
            val samples = scratchSamples
            val ch = channels.coerceAtLeast(1)
            val frames = sampleCount / ch
            val targetP = dsp.targetPreamp
            var curP = currentPreamp
            val rampFrames = min(frames, 128)
            val rampStep = if (rampFrames > 0 && abs(targetP - curP) > 1e-6) (targetP - curP) / rampFrames else 0.0
            // ramp preamp smoothly across frames so dragging sliders live never pops
            if (rampStep == 0.0) {
                val scaleIn = targetP / 32768.0
                for (i in 0 until sampleCount) samples[i] = shorts[i].toDouble() * scaleIn
            } else {
                var idx = 0
                for (f in 0 until frames) {
                    curP = if (f < rampFrames) curP + rampStep else targetP
                    val scaleIn = curP / 32768.0
                    for (c in 0 until ch) { samples[idx] = shorts[idx].toDouble() * scaleIn; idx++ }
                }
                while (idx < sampleCount) { samples[idx] = shorts[idx].toDouble() * (targetP / 32768.0); idx++ }
            }
            currentPreamp = targetP

            val bands = dsp.activeSlots; val d = delay
            // band-outer loop keeps biquad coefficients and delay states in registers across the whole buffer
            if (ch == 2) {
                val evenCount = sampleCount and 1.inv()
                for (bi in bands.indices) {
                    val slot = bands[bi]; val cb0 = dsp.b0[bi]; val cb1 = dsp.b1[bi]; val cb2 = dsp.b2[bi]; val ca1 = dsp.a1[bi]; val ca2 = dsp.a2[bi]
                    val kL = slot * 2; val kR = (slotsPerChannel + slot) * 2
                    var z1L = d[kL]; var z2L = d[kL + 1]; var z1R = d[kR]; var z2R = d[kR + 1]
                    var i = 0
                    while (i < evenCount) {
                        val sL = samples[i]; val rL = cb0 * sL + z1L; z1L = cb1 * sL - ca1 * rL + z2L; z2L = cb2 * sL - ca2 * rL; samples[i] = rL
                        val sR = samples[i + 1]; val rR = cb0 * sR + z1R; z1R = cb1 * sR - ca1 * rR + z2R; z2R = cb2 * sR - ca2 * rR; samples[i + 1] = rR
                        i += 2
                    }
                    d[kL] = flushDenormal(z1L); d[kL + 1] = flushDenormal(z2L); d[kR] = flushDenormal(z1R); d[kR + 1] = flushDenormal(z2R)
                }
                // BS2B headphone crossfeed (700 Hz 1st-order low-pass blend, unconditionally stable)
                if (dsp.crossfeed) {
                    val x = dsp.bs2bAlpha; val omx = 1.0 - x; val feed = 0.32; val norm = 1.0 / (1.0 + feed)
                    var lpL = bs2bLpL; var lpR = bs2bLpR; var i = 0
                    while (i < evenCount) {
                        val l = samples[i]; val r = samples[i + 1]
                        lpL = omx * l + x * lpL; lpR = omx * r + x * lpR
                        samples[i] = (l + feed * lpR) * norm; samples[i + 1] = (r + feed * lpL) * norm
                        i += 2
                    }
                    bs2bLpL = flushDenormal(lpL); bs2bLpR = flushDenormal(lpR)
                }
                if (dsp.mono) {
                    var i = 0
                    while (i < evenCount) { val m = (samples[i] + samples[i + 1]) * 0.5; samples[i] = m; samples[i + 1] = m; i += 2 }
                }
                if (dsp.leftGain != 1.0 || dsp.rightGain != 1.0) {
                    var i = 0
                    while (i < evenCount) { samples[i] *= dsp.leftGain; samples[i + 1] *= dsp.rightGain; i += 2 }
                }
            } else {
                for (bi in bands.indices) {
                    val slot = bands[bi]; val cb0 = dsp.b0[bi]; val cb1 = dsp.b1[bi]; val cb2 = dsp.b2[bi]; val ca1 = dsp.a1[bi]; val ca2 = dsp.a2[bi]
                    for (c in 0 until ch) {
                        val k = (c * slotsPerChannel + slot) * 2
                        var z1 = d[k]; var z2 = d[k + 1]; var i = c
                        while (i < sampleCount) {
                            val s = samples[i]; val r = cb0 * s + z1; z1 = cb1 * s - ca1 * r + z2; z2 = cb2 * s - ca2 * r; samples[i] = r; i += ch
                        }
                        d[k] = flushDenormal(z1); d[k + 1] = flushDenormal(z2)
                    }
                }
                if (dsp.mono && ch > 1) {
                    var idx = 0
                    while (idx + ch <= sampleCount) {
                        var sum = 0.0; for (c in 0 until ch) sum += samples[idx + c]
                        val avg = sum / ch; for (c in 0 until ch) samples[idx + c] = avg
                        idx += ch
                    }
                }
            }
            val gainD = gain.toDouble()
            for (i in 0 until sampleCount) shorts[i] = (softLimit(samples[i] * gainD) * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()
        }
        output.asShortBuffer().put(shorts, 0, sampleCount)
        output.position(output.position() + sampleCount * 2)
        output.flip()
    }

    override fun onFlush() {
        delay.fill(0.0); bs2bLpL = 0.0; bs2bLpR = 0.0; wasBypassed = true; currentPreamp = compiled.targetPreamp
    }
}
