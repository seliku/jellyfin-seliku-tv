package org.jellyfin.androidtv.seliku

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.data.repository.ItemRepository
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.tvShowsApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import timber.log.Timber
import java.time.LocalDateTime
import java.util.UUID

/**
 * Was gerade (oder zuletzt) läuft, damit «Weiterschauen» beim Zurückkommen sofort stimmt – ohne auf den Server zu warten.
 * Der Player meldet hier jeden Fortschritt. Ab der Gesehen-Grenze holt der Stand im Hintergrund schon die nächste Folge.
 * Die Startseite zeigt die Reihe mit diesem Stand ([anpassen]); hat der Server das Ende verbucht, lädt sie still neu.
 */
object WiedergabeStand {
	/** Jellyfin-Vorgaben: ab 90 % gilt ein Titel als gesehen, unter 5 % merkt er sich keine Position. */
	private const val GESEHEN_AB = 0.90
	private const val ANGEFANGEN_AB = 0.05

	private class Stand(val item: BaseItemDto, val pos: Long, @Volatile var naechste: BaseItemDto?, @Volatile var bestaetigt: Boolean = false)

	/** Steigt bei jeder Änderung (die Startseite zeichnet die Reihe neu). */
	var version by mutableIntStateOf(0)
		private set
	/** Steigt, wenn der Server das Ende einer Wiedergabe verbucht hat (die Startseite lädt dann im Hintergrund neu). */
	var serverStand by mutableIntStateOf(0)
		private set

	@Volatile private var stand: Stand? = null
	@Volatile private var holt: UUID? = null
	private val bereich = CoroutineScope(SupervisorJob() + Dispatchers.IO)
	private val api: ApiClient by org.koin.java.KoinJavaComponent.inject(ApiClient::class.java)

	private suspend fun hauptsache(block: () -> Unit) = withContext(Dispatchers.Main) { block() }

	fun fortschritt(item: BaseItemDto, posTicks: Long) = setzen(item, posTicks)

	fun gestoppt(item: BaseItemDto, posTicks: Long?) {
		setzen(item, posTicks ?: stand?.takeIf { it.item.id == item.id }?.pos ?: return)
	}

	/** Der Server hat das Ende verbucht: ab jetzt stimmen seine Daten. */
	fun serverHatEnde(item: BaseItemDto) = bereich.launch {
		stand?.takeIf { it.item.id == item.id }?.bestaetigt = true
		hauptsache { serverStand++ }
	}

	/** Nach dem Neuladen vom Server: der eigene Stand wird nicht mehr gebraucht (nur, wenn der Server das Ende schon hatte). */
	fun vergessenWennBestaetigt() { if (stand?.bestaetigt == true) stand = null }

	private fun setzen(item: BaseItemDto, pos: Long) {
		if (item.type != BaseItemKind.EPISODE && item.type != BaseItemKind.MOVIE) return
		val alt = stand
		val s = Stand(item, pos, if (alt?.item?.id == item.id) alt.naechste else null)
		stand = s
		bereich.launch { hauptsache { version++ } }
		val laenge = item.runTimeTicks ?: 0L
		val serie = item.seriesId
		if (item.type == BaseItemKind.EPISODE && serie != null && laenge > 0 && pos >= laenge * GESEHEN_AB && s.naechste == null && holt != item.id) {
			holt = item.id
			bereich.launch {
				val n = runCatching {
					api.tvShowsApi.getEpisodes(seriesId = serie, startItemId = item.id, limit = 2, isMissing = false,
						fields = ItemRepository.itemFields, enableUserData = true).content.items.getOrNull(1)
				}.onFailure { Timber.w(it, "Nächste Folge vorladen") }.getOrNull()
				if (n == null) holt = null
				stand?.takeIf { it.item.id == item.id }?.let { it.naechste = n; hauptsache { version++ } }
			}
		}
	}

	/** «Weiterschauen» mit dem eigenen Stand: gesehen → nächste Folge vorne; abgebrochen → Titel mit neuem Fortschritt vorne. */
	fun anpassen(liste: List<BaseItemDto>, passt: (BaseItemDto) -> Boolean = { true }): List<BaseItemDto> {
		@Suppress("UNUSED_VARIABLE") val v = version
		val s = stand ?: return liste
		val i = s.item
		// Bibliotheks-Seiten: nur, was in diese Bibliothek gehört (Folgen nicht unter Filme)
		if (!passt(i)) return liste
		val laenge = i.runTimeTicks ?: 0L
		if (laenge <= 0) return liste
		val anteil = s.pos.toDouble() / laenge
		// Kaum angeschaut: ein Film bleibt, wie er war; eine Folge (z. B. die automatisch gestartete nächste) kommt nach vorne
		if (anteil < ANGEFANGEN_AB && i.type != BaseItemKind.EPISODE) return liste
		val gleich = { x: BaseItemDto -> x.id == i.id || (i.seriesId != null && x.seriesId == i.seriesId) }
		val vorne = if (anteil >= GESEHEN_AB) s.naechste
			else if (anteil < ANGEFANGEN_AB) liste.firstOrNull { it.id == i.id } ?: i
			else (liste.firstOrNull { it.id == i.id } ?: i).let { x ->
				x.copy(userData = x.userData?.copy(playbackPositionTicks = s.pos, playedPercentage = anteil * 100, lastPlayedDate = LocalDateTime.now()))
			}
		return listOfNotNull(vorne) + liste.filterNot(gleich)
	}
}
