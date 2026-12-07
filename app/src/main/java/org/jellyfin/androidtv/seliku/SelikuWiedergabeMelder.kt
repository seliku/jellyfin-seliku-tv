package org.jellyfin.androidtv.seliku

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.jellyfin.androidtv.R
import timber.log.Timber
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Seliku: meldet im Heimnetz, ob der Fernseher gerade Ton/Film abspielt – egal welche App (Jellyfin, YouTube, …).
 * Kleiner HTTP-Dienst auf Port [PORT]: «GET /» → «ON» oder «OFF», «GET /json» → {"wiedergabe":true}.
 * Damit kann die Hausautomation z. B. das Küchenradio ausschalten, ohne adb. Abschaltbar (Einstellung «wiedergabe_melden»).
 */
class SelikuWiedergabeMelder : Service() {
	companion object {
		const val PORT = 8765
		private const val KANAL = "seliku_wiedergabe_melden"
		private const val NOTIZ_ID = 8765

		@JvmStatic
		fun starten(c: Context) {
			val i = Intent(c, SelikuWiedergabeMelder::class.java)
			try {
				if (SelikuEinstellungen.wiedergabeMelden(c)) ContextCompat.startForegroundService(c, i) else c.stopService(i)
			} catch (e: Exception) {
				Timber.w(e, "Wiedergabe-Melder nicht gestartet")
			}
		}

		fun spielt(c: Context) = (c.getSystemService(Context.AUDIO_SERVICE) as AudioManager).isMusicActive
	}

	/** Nach dem Einschalten des Fernsehers gleich wieder melden. */
	class BeimStart : BroadcastReceiver() {
		override fun onReceive(context: Context, intent: Intent) = starten(context)
	}

	@Volatile private var server: ServerSocket? = null

	override fun onBind(intent: Intent?): IBinder? = null

	override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
		vordergrund()
		if (server == null) thread(name = "seliku-melder", isDaemon = true) { lauschen() }
		return START_STICKY
	}

	private fun vordergrund() {
		val nm = getSystemService(NotificationManager::class.java)
		if (Build.VERSION.SDK_INT >= 26)
			nm.createNotificationChannel(NotificationChannel(KANAL, getString(R.string.seliku_set_playback_report), NotificationManager.IMPORTANCE_MIN))
		val notiz = NotificationCompat.Builder(this, KANAL)
			.setSmallIcon(android.R.drawable.ic_media_play)
			.setContentTitle(getString(R.string.seliku_set_playback_report))
			.setPriority(NotificationCompat.PRIORITY_MIN)
			.setOngoing(true)
			.build()
		val typ = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
		ServiceCompat.startForeground(this, NOTIZ_ID, notiz, typ)
	}

	private fun lauschen() {
		try {
			val s = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(PORT)) }
			server = s
			while (!s.isClosed) {
				val k = try { s.accept() } catch (e: Exception) { break }
				thread(isDaemon = true) { antworten(k) }
			}
		} catch (e: Exception) {
			Timber.w(e, "Wiedergabe-Melder: Port $PORT")
		} finally {
			server = null
		}
	}

	private fun antworten(k: Socket) = try {
		k.use {
			it.soTimeout = 3000
			val zeile = it.getInputStream().bufferedReader().readLine().orEmpty()
			val pfad = zeile.split(" ").getOrElse(1) { "/" }
			val an = spielt(this)
			val (typ, text) = if (pfad.startsWith("/json")) "application/json" to "{\"wiedergabe\":$an}" else "text/plain" to (if (an) "ON" else "OFF")
			val daten = text.toByteArray()
			it.getOutputStream().apply {
				write("HTTP/1.0 200 OK\r\nContent-Type: $typ\r\nContent-Length: ${daten.size}\r\nConnection: close\r\n\r\n".toByteArray())
				write(daten)
				flush()
			}
		}
	} catch (e: Exception) {
		Timber.d(e, "Wiedergabe-Melder: Anfrage")
	}

	override fun onDestroy() {
		try { server?.close() } catch (_: Exception) {}
		server = null
		super.onDestroy()
	}
}
