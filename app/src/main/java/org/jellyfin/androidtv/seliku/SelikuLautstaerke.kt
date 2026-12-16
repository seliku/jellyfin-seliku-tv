package org.jellyfin.androidtv.seliku

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow

/**
 * Seliku: «Lautstärke angleichen». Gleicht laute und leise Folgen/Filme (und Stellen darin) beim Abspielen an,
 * wie «Auto Volume» am Fernseher. Dafür muss die App den Ton selbst rechnen: bei eingeschaltetem Schalter geht kein
 * AC3/DTS mehr unverändert an Soundbar/Verstärker (Passthrough), sondern fertiger PCM-Ton (über ARC meist Stereo).
 * Abschaltbar, Standard aus (Einstellung «lautstaerke_angleichen»).
 */
@OptIn(UnstableApi::class)
object SelikuLautstaerke {
	@JvmStatic
	fun aktiv(c: Context) = SelikuEinstellungen.lautstaerkeAngleichen(c)

	/** Renderer, deren Ton durch den [Ausgleicher] geht und nie als Passthrough an die Soundbar. */
	@JvmStatic
	fun renderersFactory(c: Context): DefaultRenderersFactory = object : DefaultRenderersFactory(c) {
		@Suppress("DEPRECATION")
		override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
			DefaultAudioSink.Builder(context)
				.setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES) // nur PCM: Ton wird in der App gerechnet
				.setAudioProcessors(arrayOf<AudioProcessor>(Ausgleicher()))
				.setEnableFloatOutput(enableFloatOutput)
				.setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
				.build()
	}

	/**
	 * Langsame Lautstärke-Regelung (Pegel über ~3 s, Ziel [ZIEL_DB]) plus schneller Begrenzer gegen Übersteuern.
	 * Stille wird nicht hochgezogen. Die Verstärkung bleibt über Spulen/Folgen erhalten, damit es nicht pumpt.
	 */
	class Ausgleicher : BaseAudioProcessor() {
		private companion object {
			const val ZIEL_DB = -23.0      // mittlerer Pegel (RMS, dBFS)
			const val MAX_HOCH = 12.0      // höchstens so viel lauter …
			const val MAX_RUNTER = -12.0   // … bzw. leiser (dB)
			const val STILLE_DB = -55.0    // darunter: Verstärkung halten
			const val HOCH_PRO_S = 2.0     // dB/s lauter werden (am Anfang schneller)
			const val RUNTER_PRO_S = 15.0  // dB/s leiser werden (laute Stellen schnell abfangen)
			const val GRENZE = 0.89        // Begrenzer (≈ −1 dBFS)
			const val BLOCK = 64
		}

		private var rate = 48_000
		private var kanaele = 2
		private var float = false
		private var pegel = 0.0            // geglättetes Mittel der Quadrate
		private var gainDb = 0.0
		private var begrenzer = 1.0
		private var aPegel = 0.0
		private var aLos = 0.0
		private var aSchnell = 0.0
		private var frames = 0L
		private var imBlock = 0

		override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
			if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT)
				throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
			rate = inputAudioFormat.sampleRate
			kanaele = inputAudioFormat.channelCount
			float = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
			aPegel = 1 - exp(-1.0 / (rate * 3.0))
			aLos = 1 - exp(-1.0 / (rate * 0.15))
			aSchnell = 1 - exp(-1.0 / (rate * 0.4))
			android.util.Log.i("SelikuLautstaerke", "an: $rate Hz, $kanaele Kanäle, " + (if (float) "float" else "16 bit"))
			return inputAudioFormat
		}

		override fun queueInput(inputBuffer: ByteBuffer) {
			val ein = inputBuffer.order(ByteOrder.nativeOrder())
			val bytes = if (float) 4 else 2
			val n = ein.remaining() / (bytes * kanaele)
			val aus = replaceOutputBuffer(n * bytes * kanaele)
			val x = DoubleArray(kanaele)
			var g = 10.0.pow(gainDb / 20)
			repeat(n) {
				var quadrat = 0.0
				var spitze = 0.0
				for (k in 0 until kanaele) {
					val v = if (float) ein.getFloat().toDouble() else ein.getShort() / 32768.0
					x[k] = v
					quadrat += v * v
					spitze = maxOf(spitze, abs(v))
				}
				// am Anfang schneller messen, damit nicht erst zu laut/leise geregelt wird
				pegel += (quadrat / kanaele - pegel) * (if (frames < rate * 4L) aSchnell else aPegel)
				if (++imBlock >= BLOCK) {
					imBlock = 0
					val l = 10 * log10(pegel + 1e-12)
					if (l > STILLE_DB) {
						val soll = (ZIEL_DB - l).coerceIn(MAX_RUNTER, MAX_HOCH)
						val dt = BLOCK.toDouble() / rate
						val hoch = if (frames < rate * 4L) HOCH_PRO_S * 4 else HOCH_PRO_S
						gainDb += (soll - gainDb).coerceIn(-RUNTER_PRO_S * dt, hoch * dt)
					}
					g = 10.0.pow(gainDb / 20)
				}
				// Begrenzer: sofort zu, langsam wieder auf
				val s = spitze * g
				begrenzer = if (s * begrenzer > GRENZE) GRENZE / s else begrenzer + (1 - begrenzer) * aLos
				val f = g * begrenzer
				for (k in 0 until kanaele) {
					val v = (x[k] * f).coerceIn(-1.0, 1.0)
					if (float) aus.putFloat(v.toFloat()) else aus.putShort((v * 32767).toInt().toShort())
				}
				frames++
			}
			aus.flip()
		}

		override fun onReset() {
			pegel = 0.0; gainDb = 0.0; begrenzer = 1.0; frames = 0; imBlock = 0
		}
	}
}
