package org.jellyfin.androidtv.seliku

import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.artistsApi
import org.jellyfin.sdk.api.client.extensions.genresApi
import org.jellyfin.sdk.api.client.extensions.displayPreferencesApi
import org.jellyfin.sdk.api.client.extensions.instantMixApi
import org.jellyfin.sdk.api.client.extensions.playlistsApi
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.liveTvApi
import org.jellyfin.sdk.api.client.extensions.playStateApi
import org.jellyfin.sdk.api.client.extensions.tvShowsApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.api.client.extensions.userViewsApi
import org.jellyfin.sdk.api.client.extensions.userApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemDtoQueryResult
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.ItemFilter
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.MediaType
import org.jellyfin.sdk.model.api.SortOrder
import java.util.UUID
import org.jellyfin.androidtv.R

/** Farben der Seliku-Oberfläche: eigene Gestaltung, warm – dunkles Braunschwarz, Akzent Bernstein bis Koralle. */
object Farben {
	val Hintergrund = Color(0xFF14100E)
	val HintergrundOben = Color(0xFF2A1C15)
	val Flaeche = Color(0xFF221A16)
	val FlaecheHell = Color(0xFF342821)
	val Akzent = Color(0xFFF08A4B)
	val AkzentDunkel = Color(0xFFA9552C)
	val Text = Color(0xFFF7F2EE)
	val TextLeise = Color(0xFFB8AAA0)
	val Schatten = Color(0xCC14100E)
}

/** Sortierungen der Bibliotheksansicht. */
enum class Sortierung(@androidx.annotation.StringRes val titel: Int, val nach: List<ItemSortBy>, val reihenfolge: SortOrder) {
	NEU(R.string.seliku_sort_recently_added, listOf(ItemSortBy.DATE_CREATED, ItemSortBy.SORT_NAME), SortOrder.DESCENDING),
	NAME(R.string.seliku_sort_name, listOf(ItemSortBy.SORT_NAME), SortOrder.ASCENDING),
	JAHR(R.string.seliku_sort_year, listOf(ItemSortBy.PRODUCTION_YEAR, ItemSortBy.SORT_NAME), SortOrder.DESCENDING),
	BEWERTUNG(R.string.seliku_sort_rating, listOf(ItemSortBy.COMMUNITY_RATING, ItemSortBy.SORT_NAME), SortOrder.DESCENDING),
	ZULETZT(R.string.seliku_sort_last_watched, listOf(ItemSortBy.DATE_PLAYED, ItemSortBy.SORT_NAME), SortOrder.DESCENDING),
}

/** Alle Serverabfragen der Seliku-Oberfläche an einer Stelle. */
class SelikuDaten(private val api: ApiClient) {
	companion object {
		// Bibliotheken-Zwischenspeicher, gemeinsam für alle Instanzen (SelikuDaten ist eine Koin-factory)
		private val bibliothekenSperre = kotlinx.coroutines.sync.Mutex()
		@Volatile private var bibliothekenZwischen: Zwischen? = null
		/** Haupt-Interpret -> alle zusammengefassten Interpreten (inkl. sich selbst). */
		val verwandte = java.util.concurrent.ConcurrentHashMap<UUID, List<UUID>>()

		fun basisName(name: String): String =
			name.split(Regex("\\s+(feat\\.?|ft\\.?|featuring|&|and|with|x|und|vs\\.?)\\s+", RegexOption.IGNORE_CASE)).first().trim()
	}

	private val felder = setOf(
		ItemFields.OVERVIEW,
		ItemFields.PRIMARY_IMAGE_ASPECT_RATIO,
		ItemFields.GENRES,
		ItemFields.CHILD_COUNT,
		ItemFields.DATE_CREATED,
		ItemFields.MEDIA_SOURCE_COUNT,
		ItemFields.TAGLINES,
		ItemFields.PROVIDER_IDS,
	)

	private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }

	/**
	 * Sichtbare Bibliotheken (ohne die in den Benutzereinstellungen ausgeblendeten). Beim Start fragen mehrere Teile
	 * gleichzeitig danach: eine Minute lang (und solange die Anfrage läuft) gilt dieselbe Antwort, je Server und Anmeldung.
	 */
	suspend fun bibliotheken(): List<BaseItemDto> = bibliothekenSperre.withLock {
		val wer = "${api.baseUrl}|${api.accessToken}"
		bibliothekenZwischen?.takeIf { it.wer == wer && System.currentTimeMillis() - it.zeit < 60_000L }?.let { return@withLock it.liste }
		val liste = io {
			kotlinx.coroutines.coroutineScope {
				val aus = async { versteckteBibliotheken() }
				val alle = async { alleBibliotheken() }
				alle.await().filter { it.id !in aus.await() }
			}
		}
		bibliothekenZwischen = Zwischen(wer, System.currentTimeMillis(), liste)
		liste
	}

	private class Zwischen(val wer: String, val zeit: Long, val liste: List<BaseItemDto>)

	/** Kennung von Server und Anmeldung (ohne das Token selbst), z. B. für den Schnellstart. */
	fun wer(): String = "${api.baseUrl}|${api.accessToken?.hashCode()}"


	/** Bibliotheken, in denen Jellyfin Live-TV-Aufnahmen ablegt (leer ohne Live-TV). */
	suspend fun aufnahmeOrdner(): Set<UUID> = io { api.liveTvApi.getRecordingFolders().content.items.map { it.id }.toSet() }

	suspend fun alleBibliotheken(): List<BaseItemDto> = io { api.userViewsApi.getUserViews().content.items }

	suspend fun versteckteBibliotheken(): Set<UUID> = io {
		api.userApi.getCurrentUser().content.configuration?.myMediaExcludes?.toSet().orEmpty()
	}

	/** Ausblenden gilt für Leiste/«Meine Medien» und für die «Neu in …»-Reihen. */
	suspend fun versteckteSetzen(ids: Set<UUID>) = io {
		bibliothekenZwischen = null
		val ich = api.userApi.getCurrentUser().content
		val cfg = ich.configuration ?: return@io
		api.userApi.updateUserConfiguration(ich.id, cfg.copy(myMediaExcludes = ids.toList(), latestItemsExcludes = ids.toList()))
	}

	suspend fun benutzer() = io { api.userApi.getCurrentUser().content }

	/** Inhalt eines Ordners: Unterordner zuerst, dann Dateien nach Name. */
	suspend fun ordnerInhalt(id: UUID): List<BaseItemDto> = io {
		api.itemsApi.getItems(
			parentId = id,
			sortBy = listOf(ItemSortBy.IS_FOLDER, ItemSortBy.SORT_NAME),
			sortOrder = listOf(SortOrder.DESCENDING, SortOrder.ASCENDING),
			fields = felder,
			enableUserData = true,
		).content.items
	}

	/** Startseiten-Sammlungen (Tag «seliku-startseite», z. B. «bald gelöscht» aus Maintainerr) mit Löschdatum je Titel. */
	suspend fun startseitenSammlungen(): List<Triple<String, List<BaseItemDto>, Map<UUID, String>>> = io {
		api.itemsApi.getItems(
			includeItemTypes = setOf(BaseItemKind.BOX_SET),
			recursive = true,
			tags = setOf("seliku-startseite"),
			fields = setOf(ItemFields.OVERVIEW),
		).content.items.map { s ->
			val daten = s.overview.orEmpty().lines().mapNotNull { z ->
				val t = z.trim().split(" ")
				runCatching { UUID.fromString(t[0].replace(Regex("^(\\w{8})(\\w{4})(\\w{4})(\\w{4})(\\w{12})$"), "$1-$2-$3-$4-$5")) to t[1] }.getOrNull() // Maintainerr schreibt die ID ohne Bindestriche
			}.toMap()
			val inhalt = api.itemsApi.getItems(parentId = s.id, fields = felder, enableUserData = true).content.items
			Triple(s.name.orEmpty(), inhalt, daten)
		}.filter { it.second.isNotEmpty() }
	}

	// «Aus Weiterschauen entfernen» (nur diese persönliche Liste – andere Reihen bleiben dynamisch, S 04.11.):
	// Jellyfin kann «Als Nächstes»-Folgen nicht ausblenden. Deshalb eine eigene Liste
	// (Serie bzw. Film), gespeichert in den Anzeige-Einstellungen des Kontos – gilt auf allen Geräten.
	// Spielt man später wieder etwas davon ab, verschwindet der Eintrag von selbst (Abspielen → wiederAufnehmen).
	private val ausblendId = "seliku-weiterschauen"
	private val ausblendClient = "seliku"

	private suspend fun ausgeblendet(): Set<String> = runCatching {
		api.displayPreferencesApi.getDisplayPreferences(displayPreferencesId = ausblendId, client = ausblendClient).content
			.customPrefs["ausgeblendet"].orEmpty().split(",").filter { it.isNotBlank() }.toSet()
	}.getOrDefault(emptySet())

	private suspend fun ausgeblendetSetzen(ids: Set<String>) {
		val alt = api.displayPreferencesApi.getDisplayPreferences(displayPreferencesId = ausblendId, client = ausblendClient).content
		api.displayPreferencesApi.updateDisplayPreferences(displayPreferencesId = ausblendId, client = ausblendClient,
			data = alt.copy(customPrefs = alt.customPrefs + ("ausgeblendet" to ids.joinToString(","))))
	}

	private fun BaseItemDto.ausblendSchluessel() = (seriesId ?: id).toString()

	private suspend fun ohneAusgeblendete(liste: List<BaseItemDto>): List<BaseItemDto> {
		val weg = ausgeblendet(); return if (weg.isEmpty()) liste else liste.filter { it.ausblendSchluessel() !in weg }
	}

	/** Aus «Weiterschauen» entfernen: ganze Serie bzw. den Film ausblenden und angefangenen Fortschritt zurücksetzen. */
	suspend fun ausWeiterschauen(item: BaseItemDto) = io {
		ausgeblendetSetzen(ausgeblendet() + item.ausblendSchluessel())
		if ((item.userData?.playbackPositionTicks ?: 0L) > 0L)
			api.itemsApi.updateItemUserData(itemId = item.id, data = org.jellyfin.sdk.model.api.UpdateUserItemDataDto(playbackPositionTicks = 0))
	}

	/** Wieder aufnehmen, sobald man etwas aus der Serie bzw. den Film abspielt. */
	suspend fun wiederAufnehmen(item: BaseItemDto) = io {
		val weg = ausgeblendet(); val k = item.ausblendSchluessel()
		if (k in weg) ausgeblendetSetzen(weg - k)
	}

	suspend fun item(id: UUID): BaseItemDto = io { api.userLibraryApi.getItem(itemId = id).content }

	/**
	 * «Weiterschauen» wie bei Plex (S 24.11.): je Serie genau ein Eintrag, Filme einzeln, zuletzt Geschautes zuerst.
	 * Massgebend ist je Serie die zuletzt geschaute Folge (angefangen oder fertig, nur kurz gestartete zählen nicht):
	 * ist sie angefangen, genau die; ist sie fertig, die nächste ungesehene danach. Alte, liegengebliebene Positionen
	 * früherer Folgen (z. B. aus Plex übernommen) spielen keine Rolle mehr. Mit [bib] nur diese Bibliothek, gleiche
	 * Reihenfolge wie auf der Startseite. Am Schluss Angefangenes ohne Datum (aus Plex übernommen, also alt).
	 */
	suspend fun weiterschauen(bib: BaseItemDto? = null): List<BaseItemDto> = io { kotlinx.coroutines.coroutineScope {
		val weg = async { ausgeblendet() }
		// Zuletzt geschaute Folgen, neueste zuerst (Jellyfin setzt das Datum beim Start der Wiedergabe)
		val folgenA = async { api.itemsApi.getItems(
			parentId = bib?.id,
			recursive = true,
			includeItemTypes = setOf(BaseItemKind.EPISODE),
			sortBy = listOf(ItemSortBy.DATE_PLAYED),
			sortOrder = listOf(SortOrder.DESCENDING),
			fields = felder,
			enableUserData = true,
			limit = 300,
		).content.items }
		val angefangenA = async { api.itemsApi.getResumeItems(
			parentId = bib?.id,
			limit = 60,
			mediaTypes = setOf(MediaType.VIDEO),
			fields = felder,
			enableUserData = true,
		).content.items }
		val naechsteA = async { api.tvShowsApi.getNextUp(
			parentId = bib?.id,
			limit = 100,
			fields = felder,
			enableUserData = true,
			enableResumable = false,
		).content.items }
		val grenze = java.time.LocalDateTime.now().minusDays(30)
		val naechste = naechsteA.await().filter { it.seriesId != null }.associateBy { it.seriesId!! }
		fun BaseItemDto.nr() = (parentIndexNumber ?: 0) * 100_000 + (indexNumber ?: 0)
		// Je Serie die zuletzt geschaute Folge; nur kurz gestartete (weder fertig noch Position) zählen nicht
		val letzte = folgenA.await()
			.filter { f -> f.seriesId != null && f.userData?.lastPlayedDate != null &&
				(f.userData?.played == true || (f.userData?.playbackPositionTicks ?: 0L) > 0L) }
			.distinctBy { it.seriesId }.take(40)
		val serien = letzte.map { f -> async {
			val wann = f.userData!!.lastPlayedDate!!
			val eintrag = if (f.userData?.played != true) f else {
				// Jellyfins «Als Nächstes» stimmt, wenn es hinter der zuletzt geschauten Folge liegt; sonst selbst suchen
				val n = naechste[f.seriesId!!]
				if (n != null && f.parentIndexNumber != 0 && n.nr() > f.nr()) n
				else if (n != null || wann > grenze) runCatching { folgeNachZuletztGeschauter(f.seriesId!!) }.getOrNull()
				else null
			}
			eintrag?.let { it to wann }
		} }.mapNotNull { it.await() }
		val bekannt = letzte.mapNotNull { it.seriesId }.toSet()
		val angefangen = angefangenA.await()
		val filme = angefangen.filter { it.seriesId == null }
		val datiert = (serien + filme.mapNotNull { m -> m.userData?.lastPlayedDate?.let { m to it } })
			.sortedByDescending { it.second }.map { it.first }
		// Ohne Datum bzw. ausserhalb der letzten Folgen: Jellyfins «Als Nächstes» (nach zuletzt geschaut), dann Altes
		val rest = naechste.values.filter { it.seriesId !in bekannt } +
			angefangen.filter { it.seriesId != null && it.seriesId !in bekannt } +
			filme.filter { it.userData?.lastPlayedDate == null }
		val ausgeblendet = weg.await()
		(datiert + rest).distinctBy { it.seriesId ?: it.id }.filter { it.ausblendSchluessel() !in ausgeblendet }.take(40)
	} }

	/** «Wahre Geschichten»: Filme und Serien mit den TMDb-Schlagwörtern für wahre Begebenheiten und Biografien. */
	suspend fun wahreGeschichten(): List<BaseItemDto> = io {
		api.itemsApi.getItems(
			recursive = true,
			includeItemTypes = setOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
			tags = listOf("based on true story", "inspired by true events", "based on memoir or autobiography", "biography", "biographical drama", "biographical comedy", "true crime"),
			sortBy = listOf(ItemSortBy.RANDOM),
			fields = felder,
			enableUserData = true,
			limit = 40,
		).content.items
	}

	/** Eigene Wertung (1–5 Sterne, bei Jellyfin 2–10 je Benutzer gespeichert); 0 = keine. */
	suspend fun wertung(id: UUID, sterne: Int) = io {
		api.itemsApi.updateItemUserData(itemId = id, data = org.jellyfin.sdk.model.api.UpdateUserItemDataDto(rating = sterne * 2.0))
	}

	suspend fun neuIn(bibliothek: BaseItemDto): List<BaseItemDto> = io {
		api.userLibraryApi.getLatestMedia(
			parentId = bibliothek.id,
			limit = 24,
			fields = felder,
			enableUserData = true,
			groupItems = true,
		).content
	}

	suspend fun inhalt(
		bibliothek: BaseItemDto,
		typen: Set<BaseItemKind>,
		sortierung: Sortierung,
		nurUngesehen: Boolean,
		start: Int,
		anzahl: Int,
		genre: String? = null,
		nurFavoriten: Boolean = false,
	): BaseItemDtoQueryResult = io {
		api.itemsApi.getItems(
			parentId = bibliothek.id,
			includeItemTypes = typen,
			recursive = true,
			sortBy = sortierung.nach,
			sortOrder = listOf(sortierung.reihenfolge),
			filters = setOfNotNull(ItemFilter.IS_UNPLAYED.takeIf { nurUngesehen }, ItemFilter.IS_FAVORITE.takeIf { nurFavoriten }),
			genres = setOfNotNull(genre),
			fields = felder,
			enableUserData = true,
			startIndex = start,
			limit = anzahl,
		).content
	}

	/** Genres einer Bibliothek, nach Name. */
	suspend fun genres(bibliothek: BaseItemDto, typen: Set<BaseItemKind>): List<String> = io {
		api.genresApi.getGenres(parentId = bibliothek.id, includeItemTypes = typen, sortBy = listOf(ItemSortBy.SORT_NAME)).content.items.mapNotNull { it.name }
	}

	// --- Startseiten der Bibliotheken ---

	/** «Weiterschauen» einer Bibliothek: dieselbe Logik und Reihenfolge wie auf der Startseite (S 24.11.). */
	suspend fun weiterschauenIn(bib: BaseItemDto): List<BaseItemDto> = weiterschauen(bib)

	private suspend fun liste(
		bib: BaseItemDto, typen: Set<BaseItemKind>, sortBy: List<ItemSortBy>, absteigend: Boolean,
		filter: Set<ItemFilter> = emptySet(), genre: String? = null, anzahl: Int = 24,
	) = api.itemsApi.getItems(
		parentId = bib.id, includeItemTypes = typen, recursive = true, sortBy = sortBy,
		sortOrder = listOf(if (absteigend) SortOrder.DESCENDING else SortOrder.ASCENDING),
		filters = filter, genres = setOfNotNull(genre), fields = felder, enableUserData = true, limit = anzahl,
	).content.items

	suspend fun topUngesehen(bib: BaseItemDto, typen: Set<BaseItemKind>) = io {
		liste(bib, typen, listOf(ItemSortBy.COMMUNITY_RATING), true, setOf(ItemFilter.IS_UNPLAYED))
	}

	suspend fun wiederentdecken(bib: BaseItemDto, typen: Set<BaseItemKind>) = io {
		liste(bib, typen, listOf(ItemSortBy.RANDOM), true)
	}

	suspend fun genreReihe(bib: BaseItemDto, typen: Set<BaseItemKind>, genre: String) = io {
		liste(bib, typen, listOf(ItemSortBy.RANDOM), true, genre = genre)
	}

	/** Zuletzt gesehen; bei Serien über die Folgen, je Serie einmal. */
	suspend fun zuletztGesehen(bib: BaseItemDto, serien: Boolean) = io {
		if (serien) liste(bib, setOf(BaseItemKind.EPISODE), listOf(ItemSortBy.DATE_PLAYED), true, setOf(ItemFilter.IS_PLAYED), anzahl = 60)
			.distinctBy { it.seriesId }.take(24)
		else liste(bib, setOf(BaseItemKind.MOVIE), listOf(ItemSortBy.DATE_PLAYED), true, setOf(ItemFilter.IS_PLAYED))
	}

	/** «Weil du X geschaut hast»: Ähnliches zum zuletzt Gesehenen der Bibliothek. Liefert den Namen von X (die Überschrift setzt der Aufrufer). */
	suspend fun weilDuGeschaut(bib: BaseItemDto, serien: Boolean): Pair<String, List<BaseItemDto>>? = io {
		val zuletzt = zuletztGesehen(bib, serien).firstOrNull() ?: return@io null
		val basis = if (serien) zuletzt.seriesId ?: return@io null else zuletzt.id
		val name = if (serien) zuletzt.seriesName.orEmpty() else zuletzt.name.orEmpty()
		val treffer = api.libraryApi.getSimilarItems(itemId = basis, limit = 20, fields = felder).content.items
		if (treffer.isEmpty()) null else name to treffer
	}

	// --- Empfehlungen für den grossen Banner ---

	/** Lieblings-Genres des Benutzers aus dem zuletzt Gesehenen (Filme und Folgen), häufigste zuerst. */
	suspend fun lieblingsGenres(): List<String> = io {
		val gesehen = api.itemsApi.getItems(
			includeItemTypes = setOf(BaseItemKind.MOVIE, BaseItemKind.EPISODE), recursive = true,
			filters = setOf(ItemFilter.IS_PLAYED), sortBy = listOf(ItemSortBy.DATE_PLAYED), sortOrder = listOf(SortOrder.DESCENDING),
			fields = setOf(ItemFields.GENRES), limit = 150,
		).content.items
		// Folgen tragen oft keine Genres – dann die der Serie
		val serienGenres = serienGenres(gesehen.mapNotNull { it.seriesId }.distinct().take(30))
		genreVerlauf(gesehen, serienGenres).entries.sortedByDescending { it.value }.map { it.key }
	}

	private fun genreVerlauf(gesehen: List<BaseItemDto>, serienGenres: List<String>): Map<String, Int> =
		(gesehen.flatMap { it.genres.orEmpty() } + serienGenres).groupingBy { it }.eachCount()

	/** Anteil jedes Genres am Sehverlauf (0..1). */
	/**
	 * Vom Server vorgerechneter Banner (Skript seliku-banner auf dem Jellyfin-Server, alle 30 Minuten; liegt im Konto
	 * unter DisplayPreferences «seliku-banner»). Null, wenn es ihn nicht gibt oder er älter als 2 Stunden ist.
	 */
	suspend fun serverBanner(bib: BaseItemDto? = null): List<BaseItemDto>? = io {
		runCatching {
			val p = api.displayPreferencesApi.getDisplayPreferences(displayPreferencesId = "seliku-banner", client = ausblendClient).content.customPrefs
			val zeit = p["zeit"]?.toLongOrNull() ?: return@runCatching null
			if (System.currentTimeMillis() - zeit > 2 * 60 * 60 * 1000L) return@runCatching null
			val schluessel = bib?.let { "bib-" + it.id.toString().replace("-", "") } ?: "start"
			val ids = p[schluessel].orEmpty().split(",").filter { it.length == 32 }.mapNotNull { s ->
				runCatching { UUID.fromString("${s.substring(0, 8)}-${s.substring(8, 12)}-${s.substring(12, 16)}-${s.substring(16, 20)}-${s.substring(20)}") }.getOrNull()
			}
			if (ids.isEmpty()) return@runCatching null
			val geholt = api.itemsApi.getItems(ids = ids, fields = felder + ItemFields.GENRES, enableUserData = true).content.items
			ids.mapNotNull { id -> geholt.firstOrNull { it.id == id } }.filter { it.userData?.played != true }
		}.onFailure { timber.log.Timber.w(it, "Server-Banner") }.getOrNull()
	}

	/** Vom Server vorgerechnete Startreihen (seliku-banner): «Weil du X geschaut hast» ([weilSeed] = X) und «Top 10 bei uns». */
	data class StartEmpfehlungen(val weilSeed: BaseItemDto?, val weil: List<BaseItemDto>, val top10: List<BaseItemDto>)

	suspend fun startEmpfehlungen(): StartEmpfehlungen? = io {
		runCatching {
			val p = api.displayPreferencesApi.getDisplayPreferences(displayPreferencesId = "seliku-banner", client = ausblendClient).content.customPrefs
			val zeit = p["zeit"]?.toLongOrNull() ?: return@runCatching null
			if (System.currentTimeMillis() - zeit > 6 * 60 * 60 * 1000L) return@runCatching null
			fun ids(k: String) = p[k].orEmpty().split(",").filter { it.length == 32 }.mapNotNull { s ->
				runCatching { UUID.fromString("${s.substring(0, 8)}-${s.substring(8, 12)}-${s.substring(12, 16)}-${s.substring(16, 20)}-${s.substring(20)}") }.getOrNull()
			}
			val seed = ids("weil_seed").firstOrNull(); val weil = ids("weil"); val top = ids("top10")
			val alle = (listOfNotNull(seed) + weil + top).distinct()
			if (alle.isEmpty()) return@runCatching null
			val geholt = api.itemsApi.getItems(ids = alle, fields = felder, enableUserData = true).content.items.associateBy { it.id }
			StartEmpfehlungen(seed?.let { geholt[it] }, weil.mapNotNull { geholt[it] }.filter { it.userData?.played != true }, top.mapNotNull { geholt[it] })
		}.onFailure { timber.log.Timber.w(it, "Start-Empfehlungen") }.getOrNull()
	}

	/** Genres mehrerer Serien in einer Abfrage (früher eine Abfrage je Serie – auf dem Chromecast sekundenlang). */
	private suspend fun serienGenres(ids: List<UUID>): List<String> = if (ids.isEmpty()) emptyList() else runCatching {
		api.itemsApi.getItems(ids = ids, fields = setOf(ItemFields.GENRES), enableImages = false, enableUserData = false).content.items.flatMap { it.genres.orEmpty() }
	}.getOrDefault(emptyList())

	private suspend fun genreAnteile(): Map<String, Double> {
		val gesehen = api.itemsApi.getItems(
			includeItemTypes = setOf(BaseItemKind.MOVIE, BaseItemKind.EPISODE), recursive = true,
			filters = setOf(ItemFilter.IS_PLAYED), sortBy = listOf(ItemSortBy.DATE_PLAYED), sortOrder = listOf(SortOrder.DESCENDING),
			fields = setOf(ItemFields.GENRES), limit = 300,
		).content.items
		val serienGenres = serienGenres(gesehen.mapNotNull { it.seriesId }.distinct().take(40))
		val zaehler = genreVerlauf(gesehen, serienGenres)
		val summe = zaehler.values.sum().toDouble().coerceAtLeast(1.0)
		return zaehler.mapValues { it.value / summe }
	}

	/**
	 * Banner-Empfehlungen: noch nicht gesehene Filme/Serien mit Hintergrundbild, bevorzugt in den Lieblings-Genres
	 * des Benutzers und gut bewertet; sonst zufällig Ungesehenes. [bib] schränkt auf eine Bibliothek ein.
	 */
	/**
	 * Banner-Empfehlungen: noch nicht Gesehenes mit Hintergrundbild, bewertet nach dem eigenen Sehverlauf.
	 * Jedes Genre zählt mit seinem Anteil am Verlauf; Genres, die man kaum schaut, ziehen ab. «Spezial-Genres»
	 * (Animation, Horror, Kinder, Doku …) fliegen ganz raus, wenn sie im Verlauf praktisch nicht vorkommen.
	 * Kein Auffüllen mit Zufälligem mehr (brachte Horror und Trickfilme, die nie jemand schaut). [bib] schränkt ein.
	 */
	suspend fun bannerEmpfehlungen(bib: BaseItemDto? = null, anzahl: Int = 6, ausser: Set<String> = emptySet()): List<BaseItemDto> = io {
		val typen = bib?.let { typenFuer(it) } ?: setOf(BaseItemKind.MOVIE, BaseItemKind.SERIES)
		// Alles, was voneinander unabhängig ist, gleichzeitig holen (nacheinander dauerte es auf dem Chromecast bis 30 s)
		kotlinx.coroutines.coroutineScope {
		val anteileA = async { runCatching { genreAnteile() }.getOrDefault(emptyMap()) }
		suspend fun abfrage(sortierung: ItemSortBy, grenze: Int) = api.itemsApi.getItems(
			parentId = bib?.id, includeItemTypes = typen, recursive = true,
			filters = setOf(ItemFilter.IS_UNPLAYED), imageTypes = setOf(org.jellyfin.sdk.model.api.ImageType.BACKDROP),
			sortBy = listOf(sortierung), sortOrder = listOf(SortOrder.DESCENDING),
			fields = felder + ItemFields.GENRES, enableUserData = true, limit = grenze,
		).content.items
		// Breiter als nur die Bestbewerteten: dazu Neues und Zufälliges (S 08.11.: «zeigt seit 4 Tagen dasselbe»)
		val basisA = listOf(ItemSortBy.COMMUNITY_RATING to 300, ItemSortBy.DATE_CREATED to 80, ItemSortBy.RANDOM to 80).map { (s, g) -> async { abfrage(s, g) } }
		// Geschmack: Favoriten und 4–5 Sterne gefallen, «gefällt mir nicht» und 1–2 Sterne nicht
		val ichA = async { runCatching { benutzer().id }.getOrNull() }
		val bewertetA = async { runCatching {
			api.itemsApi.getItems(includeItemTypes = setOf(BaseItemKind.MOVIE, BaseItemKind.SERIES), recursive = true,
				sortBy = listOf(ItemSortBy.DATE_PLAYED, ItemSortBy.RANDOM), sortOrder = listOf(SortOrder.DESCENDING), enableUserData = true, limit = 400).content.items
		}.getOrDefault(emptyList()) }
		val favoritenA = async { runCatching {
			api.itemsApi.getItems(includeItemTypes = setOf(BaseItemKind.MOVIE, BaseItemKind.SERIES), recursive = true,
				filters = setOf(ItemFilter.IS_FAVORITE), enableUserData = true, limit = 100).content.items
		}.getOrDefault(emptyList()) }
		val nichtA = async { magNicht() }
		val bewertet = bewertetA.await(); val favoriten = favoritenA.await(); val ich = ichA.await()
		val gemocht = (favoriten + bewertet.filter { (it.userData?.rating ?: 0.0) >= 8.0 }).distinctBy { it.id }
		val nichtIds = nichtA.await() + bewertet.filter { (it.userData?.rating ?: 0.0) in 1.0..4.0 }.map { it.id.toString() }
		fun aehnlich(ids: List<UUID>, je: Int) = ids.map { id -> async {
			runCatching { api.libraryApi.getSimilarItems(itemId = id, userId = ich, limit = je, fields = felder + ItemFields.GENRES).content.items }.getOrDefault(emptyList())
		} }
		val gemochtA = aehnlich(gemocht.shuffled().take(6).map { it.id }, 15)
		val nichtAehnlichA = aehnlich(nichtIds.mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }.shuffled().take(4), 10)
		val aehnlichGemocht = gemochtA.flatMap { it.await() }
		val aehnlichGemochtIds = aehnlichGemocht.map { it.id }.toSet()
		val aehnlichNichtIds = nichtAehnlichA.flatMap { it.await() }.map { it.id }.toSet() - aehnlichGemochtIds
		val basis = basisA.flatMap { it.await() }
		val anteile = anteileA.await()
		// Ähnliches nur auf der Startseite dazunehmen: in einer Bibliothek könnte es aus einer anderen stammen
		val dazu = if (bib == null) aehnlichGemocht.filter { it.type in typen && it.userData?.played != true && !it.backdropImageTags.isNullOrEmpty() } else emptyList()
		val kandidaten = (basis + dazu).distinctBy { it.id }
			.filter { it.id.toString() !in nichtIds && it.id !in aehnlichNichtIds }
		val vor30Tagen = java.time.LocalDateTime.now().minusDays(30)
		val spezial = listOf("animation", "anime", "horror", "kinder", "familie", "family", "dokumentar", "documentary", "dokumentation", "reality", "musik", "music")
		fun anteil(g: String) = anteile[g] ?: 0.0
		val gewertet = kandidaten.mapNotNull { k ->
			val g = k.genres.orEmpty()
			val bonus = (if (k.id in aehnlichGemochtIds) 0.25 else 0.0) + (if ((k.dateCreated ?: java.time.LocalDateTime.MIN) > vor30Tagen) 0.05 else 0.0)
			if (anteile.isEmpty()) return@mapNotNull k to bonus + (k.communityRating ?: 6f) / 100.0
			if (g.isEmpty()) return@mapNotNull if (bonus > 0.2) k to bonus else null
			// Spezial-Genre, das man so gut wie nie schaut → weg (ausser es ähnelt etwas, das gefällt)
			if (bonus < 0.2 && g.any { x -> spezial.any { x.lowercase().contains(it) } && anteil(x) < 0.03 }) return@mapNotNull null
			val treffer = g.sumOf { anteil(it) }
			val fremd = g.count { anteil(it) < 0.02 }
			val wert = treffer - 0.08 * fremd + (k.communityRating ?: 6f) / 100.0 + bonus
			if (treffer <= 0.0 && bonus < 0.2) null else k to wert
		}.sortedByDescending { it.second }.map { it.first }
		// Kürzlich im Banner Gezeigtes ein paar Tage auslassen – solange genug anderes da ist
		val frisch = gewertet.filter { it.id.toString() !in ausser }.let { if (it.size >= anzahl) it else gewertet }
		// Aus den besten vierzig zufällig wählen, damit der Banner nicht jeden Tag gleich ist
		frisch.take(40).shuffled().take(anzahl)
		}
	}

	/** Filme und Serien, die gefallen: Favoriten und 4–5 Sterne. */
	suspend fun gemochteTitel(): List<BaseItemDto> = io {
		val favoriten = api.itemsApi.getItems(includeItemTypes = setOf(BaseItemKind.MOVIE, BaseItemKind.SERIES), recursive = true,
			filters = setOf(ItemFilter.IS_FAVORITE), fields = felder, enableUserData = true, limit = 100).content.items
		val bewertet = api.itemsApi.getItems(includeItemTypes = setOf(BaseItemKind.MOVIE, BaseItemKind.SERIES), recursive = true,
			sortBy = listOf(ItemSortBy.DATE_PLAYED), sortOrder = listOf(SortOrder.DESCENDING), fields = felder, enableUserData = true, limit = 400)
			.content.items.filter { (it.userData?.rating ?: 0.0) >= 8.0 }
		val daumen = mag().mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }
		(favoriten + bewertet + (if (daumen.isEmpty()) emptyList() else titelZu(daumen))).distinctBy { it.id }
	}

	// --- Mein Verlauf ---

	/** Alles Gesehene und Angefangene (Filme, Folgen, Videos), zuletzt Geschautes zuerst. */
	suspend fun verlauf(anzahl: Int = 250): List<BaseItemDto> = io {
		val gesehen = api.itemsApi.getItems(
			recursive = true, includeItemTypes = setOf(BaseItemKind.MOVIE, BaseItemKind.EPISODE, BaseItemKind.VIDEO),
			filters = setOf(ItemFilter.IS_PLAYED), sortBy = listOf(ItemSortBy.DATE_PLAYED), sortOrder = listOf(SortOrder.DESCENDING),
			fields = felder, enableUserData = true, limit = anzahl,
		).content.items
		val angefangen = api.itemsApi.getResumeItems(limit = 60, mediaTypes = setOf(MediaType.VIDEO), fields = felder, enableUserData = true).content.items
		(gesehen + angefangen).filter { it.userData?.lastPlayedDate != null }.distinctBy { it.id }
			.sortedByDescending { it.userData!!.lastPlayedDate!! }
	}

	/** Titel (Filme/Serien) samt Benutzerdaten, z. B. für Favorit und Sterne im Verlauf. */
	suspend fun titelZu(ids: List<UUID>): List<BaseItemDto> = io {
		ids.chunked(80).flatMap { teil -> api.itemsApi.getItems(ids = teil, fields = felder, enableUserData = true).content.items }
	}

	private val geschmackId = "seliku-geschmack"

	/** «Gefällt mir nicht» (nicht mehr empfehlen): pro Benutzer auf dem Server, Kennungen wie UUID.toString(). */
	suspend fun magNicht(): Set<String> = io {
		runCatching {
			api.displayPreferencesApi.getDisplayPreferences(displayPreferencesId = geschmackId, client = ausblendClient).content
				.customPrefs["mag_nicht"].orEmpty().split(",").filter { it.isNotBlank() }.toSet()
		}.getOrDefault(emptySet())
	}

	suspend fun magNichtSetzen(id: UUID, ja: Boolean) = io {
		val alt = api.displayPreferencesApi.getDisplayPreferences(displayPreferencesId = geschmackId, client = ausblendClient).content
		val liste = alt.customPrefs["mag_nicht"].orEmpty().split(",").filter { it.isNotBlank() }.toSet()
		val neu = if (ja) liste + id.toString() else liste - id.toString()
		api.displayPreferencesApi.updateDisplayPreferences(displayPreferencesId = geschmackId, client = ausblendClient,
			data = alt.copy(customPrefs = alt.customPrefs + ("mag_nicht" to neu.joinToString(","))))
	}

	/** «Gefällt mir» (Daumen hoch): pro Benutzer auf dem Server, wie [magNicht]. Unabhängig von «Meine Liste» (Herz). */
	suspend fun mag(): Set<String> = io {
		runCatching {
			api.displayPreferencesApi.getDisplayPreferences(displayPreferencesId = geschmackId, client = ausblendClient).content
				.customPrefs["mag"].orEmpty().split(",").filter { it.isNotBlank() }.toSet()
		}.getOrDefault(emptySet())
	}

	/** Daumen setzen: [wert] 1 = gefällt, -1 = gefällt nicht (nicht mehr empfehlen), 0 = keins von beiden. */
	suspend fun geschmackSetzen(id: UUID, wert: Int) = io {
		val alt = api.displayPreferencesApi.getDisplayPreferences(displayPreferencesId = geschmackId, client = ausblendClient).content
		fun ohne(k: String) = alt.customPrefs[k].orEmpty().split(",").filter { it.isNotBlank() }.toSet() - id.toString()
		val mag = ohne("mag").let { if (wert > 0) it + id.toString() else it }
		val nicht = ohne("mag_nicht").let { if (wert < 0) it + id.toString() else it }
		api.displayPreferencesApi.updateDisplayPreferences(displayPreferencesId = geschmackId, client = ausblendClient,
			data = alt.copy(customPrefs = alt.customPrefs + ("mag" to mag.joinToString(",")) + ("mag_nicht" to nicht.joinToString(","))))
	}

	/** Für «Nicht mehr empfehlen» auf «Mein Seliku»: 1–2 Sterne (und früher gesetzte Daumen runter). */
	suspend fun nichtGemocht(): List<BaseItemDto> = io {
		val alt = magNicht().mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }
		val bewertet = api.itemsApi.getItems(includeItemTypes = setOf(BaseItemKind.MOVIE, BaseItemKind.SERIES), recursive = true,
			sortBy = listOf(ItemSortBy.DATE_PLAYED), sortOrder = listOf(SortOrder.DESCENDING), fields = felder, enableUserData = true, limit = 400)
			.content.items.filter { (it.userData?.rating ?: 0.0) in 1.0..4.0 }
		(bewertet + (if (alt.isEmpty()) emptyList() else titelZu(alt))).distinctBy { it.id }
	}

	/** Für «Gefällt mir» auf «Mein Seliku»: 4–5 Sterne (und früher gesetzte Daumen hoch), ohne «Meine Liste». */
	suspend fun gefallen(): List<BaseItemDto> = io {
		val daumen = mag().mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }
		val bewertet = api.itemsApi.getItems(includeItemTypes = setOf(BaseItemKind.MOVIE, BaseItemKind.SERIES), recursive = true,
			sortBy = listOf(ItemSortBy.DATE_PLAYED), sortOrder = listOf(SortOrder.DESCENDING), fields = felder, enableUserData = true, limit = 400)
			.content.items.filter { (it.userData?.rating ?: 0.0) >= 8.0 }
		((if (daumen.isEmpty()) emptyList() else titelZu(daumen)) + bewertet).distinctBy { it.id }
	}

	// --- Musik ---

	/** Eigene Playlists; Playlist-Dateien aus den Medienordnern (z. B. .m3u in Album-Ordnern) bleiben aussen vor. */
	suspend fun playlists(): List<BaseItemDto> = io {
		api.itemsApi.getItems(includeItemTypes = setOf(BaseItemKind.PLAYLIST), recursive = true, sortBy = listOf(ItemSortBy.SORT_NAME),
			fields = felder + ItemFields.PATH, enableUserData = true).content.items.filter { it.path?.startsWith("/mnt/") != true }
	}

	/** Musik-Favoriten: Alben und Interpreten der Bibliothek, dazu die eigenen Playlists mit Herz. */
	suspend fun musikFavoriten(bib: BaseItemDto): List<BaseItemDto> = io {
		val alben = api.itemsApi.getItems(parentId = bib.id, recursive = true, includeItemTypes = setOf(BaseItemKind.MUSIC_ALBUM, BaseItemKind.MUSIC_ARTIST),
			filters = setOf(ItemFilter.IS_FAVORITE), sortBy = listOf(ItemSortBy.SORT_NAME), fields = felder, enableUserData = true).content.items
		val listen = api.itemsApi.getItems(includeItemTypes = setOf(BaseItemKind.PLAYLIST), recursive = true, filters = setOf(ItemFilter.IS_FAVORITE),
			sortBy = listOf(ItemSortBy.SORT_NAME), fields = felder + ItemFields.PATH, enableUserData = true).content.items.filter { it.path?.startsWith("/mnt/") != true }
		listen + alben
	}

	/** Favoriten unter den automatischen Mixen (Schlüssel), im Konto gespeichert wie die Radio-Favoriten. */
	suspend fun mixFavoriten(): Set<String> = io {
		runCatching {
			api.displayPreferencesApi.getDisplayPreferences(displayPreferencesId = "seliku-musik", client = "seliku").content
				.customPrefs["mixfavoriten"].orEmpty().split("\n").filter { it.isNotBlank() }.toSet()
		}.getOrDefault(emptySet())
	}

	suspend fun mixFavoritenSetzen(schluessel: Set<String>) = io {
		val alt = api.displayPreferencesApi.getDisplayPreferences(displayPreferencesId = "seliku-musik", client = "seliku").content
		api.displayPreferencesApi.updateDisplayPreferences(displayPreferencesId = "seliku-musik", client = "seliku",
			data = alt.copy(customPrefs = alt.customPrefs + ("mixfavoriten" to schluessel.joinToString("\n"))))
	}

	suspend fun playlistTitel(id: UUID): List<BaseItemDto> = io {
		api.playlistsApi.getPlaylistItems(playlistId = id, fields = felder, enableUserData = true).content.items
	}

	suspend fun genreMix(name: String): List<BaseItemDto> = io {
		api.instantMixApi.getInstantMixFromMusicGenreByName(name = name, limit = 100, fields = felder).content.items
	}

	suspend fun musikTitel(bib: BaseItemDto, sortBy: ItemSortBy, absteigend: Boolean, filter: Set<ItemFilter> = emptySet(), anzahl: Int = 100) = io {
		liste(bib, setOf(BaseItemKind.AUDIO), listOf(sortBy), absteigend, filter, anzahl = anzahl)
	}

	/** Eigene Favoriten (Filme und Serien), nach Name. */
	suspend fun favoriten(): List<BaseItemDto> = io {
		api.itemsApi.getItems(
			recursive = true,
			includeItemTypes = setOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
			filters = setOf(ItemFilter.IS_FAVORITE),
			sortBy = listOf(ItemSortBy.SORT_NAME),
			fields = felder,
			enableUserData = true,
			limit = 60,
		).content.items
	}

	suspend fun favorit(id: UUID, ja: Boolean) = io {
		if (ja) api.userLibraryApi.markFavoriteItem(itemId = id) else api.userLibraryApi.unmarkFavoriteItem(itemId = id)
	}

	suspend fun staffeln(serie: UUID): List<BaseItemDto> = io {
		api.tvShowsApi.getSeasons(seriesId = serie, fields = felder, enableUserData = true).content.items
	}

	suspend fun folgen(serie: UUID, staffel: UUID): List<BaseItemDto> = io {
		api.tvShowsApi.getEpisodes(seriesId = serie, seasonId = staffel, fields = felder, enableUserData = true).content.items
	}

	suspend fun naechsteFolge(serie: UUID): BaseItemDto? = io {
		api.tvShowsApi.getNextUp(seriesId = serie, limit = 1, fields = felder, enableUserData = true).content.items.firstOrNull()
			?: folgeNachZuletztGeschauter(serie)
	}

	/**
	 * Jellyfin nimmt für «Als Nächstes» die höchste gesehene Folgennummer: Ist die letzte Folge der Serie gesehen
	 * (quer geschaut, aus Plex übernommen), kommt nichts – Hubert und Staller, Gipfeltreffen (S 08.11.). Dann zählt die
	 * zuletzt geschaute Folge: ist sie angefangen, die; sonst die nächste ungesehene danach. Nie geschaut: die erste ungesehene.
	 */
	private suspend fun folgeNachZuletztGeschauter(serie: UUID): BaseItemDto? {
		val alle = api.tvShowsApi.getEpisodes(seriesId = serie, isMissing = false, fields = felder, enableUserData = true).content.items
		val folgen = alle.filter { it.parentIndexNumber != 0 }.ifEmpty { alle }
		val zuletzt = folgen.filter { it.userData?.lastPlayedDate != null }.maxByOrNull { it.userData!!.lastPlayedDate!! }
			?: return folgen.firstOrNull { it.userData?.played != true }
		if (zuletzt.userData?.played != true) return zuletzt
		val nr = folgen.indexOf(zuletzt)
		return (folgen.drop(nr + 1) + folgen.take(nr)).firstOrNull { it.userData?.played != true }
	}

	suspend fun aehnlich(id: UUID): List<BaseItemDto> = io {
		api.libraryApi.getSimilarItems(itemId = id, limit = 16, fields = felder).content.items
	}

	/**
	 * Interpreten ohne Gastauftritte: «Kygo feat. Conrad» oder «Kygo & Zak Abel» erscheinen unter «Kygo», wenn es den gibt.
	 * Die zusammengefassten Kennungen merkt sich [verwandte] für die Interpretenseite.
	 */
	suspend fun interpreten(bibliothek: BaseItemDto): List<BaseItemDto> {
		val alle = alleInterpreten(bibliothek)
		val namen = alle.associateBy { it.name.orEmpty().lowercase() }
		val gruppen = alle.groupBy { basisName(it.name.orEmpty()).lowercase().let { b -> if (b in namen) b else it.name.orEmpty().lowercase() } }
		return gruppen.map { (basis, mitglieder) ->
			val kopf = namen[basis] ?: mitglieder.first()
			verwandte[kopf.id] = mitglieder.map { it.id }
			kopf
		}.sortedBy { it.sortName ?: it.name }
	}

	private suspend fun alleInterpreten(bibliothek: BaseItemDto): List<BaseItemDto> = io {
		api.artistsApi.getAlbumArtists(
			parentId = bibliothek.id,
			sortBy = listOf(ItemSortBy.SORT_NAME),
			sortOrder = listOf(SortOrder.ASCENDING),
			fields = felder,
			enableUserData = true,
		).content.items
	}

	suspend fun alben(bibliothek: BaseItemDto?, interpret: UUID?): List<BaseItemDto> = io {
		api.itemsApi.getItems(
			parentId = bibliothek?.id,
			albumArtistIds = interpret?.let { verwandte[it] ?: listOf(it) }?.toSet() ?: emptySet(),
			includeItemTypes = setOf(BaseItemKind.MUSIC_ALBUM),
			recursive = true,
			sortBy = if (interpret != null) listOf(ItemSortBy.PRODUCTION_YEAR, ItemSortBy.SORT_NAME) else listOf(ItemSortBy.SORT_NAME),
			sortOrder = listOf(if (interpret != null) SortOrder.DESCENDING else SortOrder.ASCENDING),
			fields = felder,
			enableUserData = true,
		).content.items
	}

	suspend fun titel(album: UUID): List<BaseItemDto> = io {
		api.itemsApi.getItems(
			parentId = album,
			includeItemTypes = setOf(BaseItemKind.AUDIO),
			recursive = true,
			sortBy = listOf(ItemSortBy.PARENT_INDEX_NUMBER, ItemSortBy.INDEX_NUMBER, ItemSortBy.SORT_NAME),
			fields = felder,
			enableUserData = true,
		).content.items
	}

	/** Titel eines Interpreten: als Mitwirkender oder als Album-Interpret (Gastauftritte zählen mit). */
	suspend fun titelVon(interpret: UUID, beliebteste: Boolean): List<BaseItemDto> = io {
		val ids = (verwandte[interpret] ?: listOf(interpret)).toSet()
		suspend fun abfrage(alsAlbumInterpret: Boolean) = api.itemsApi.getItems(
			artistIds = if (alsAlbumInterpret) emptySet() else ids,
			albumArtistIds = if (alsAlbumInterpret) ids else emptySet(),
			includeItemTypes = setOf(BaseItemKind.AUDIO),
			recursive = true,
			sortBy = if (beliebteste) listOf(ItemSortBy.PLAY_COUNT, ItemSortBy.COMMUNITY_RATING) else listOf(ItemSortBy.ALBUM, ItemSortBy.PARENT_INDEX_NUMBER, ItemSortBy.INDEX_NUMBER),
			sortOrder = listOf(if (beliebteste) SortOrder.DESCENDING else SortOrder.ASCENDING),
			limit = if (beliebteste) 10 else 500,
			fields = felder,
			enableUserData = true,
		).content.items
		(abfrage(false) + abfrage(true)).distinctBy { it.id }.let { if (beliebteste) it.take(10) else it }
	}

	// Film- und Serientitel für die ungefähre Suche (nur Name, Art, Jahr), 30 Minuten gemerkt
	@Volatile private var namen: Pair<Long, List<BaseItemDto>>? = null
	private suspend fun namenListe(): List<BaseItemDto> {
		namen?.let { (zeit, liste) -> if (System.currentTimeMillis() - zeit < 30 * 60_000L) return liste }
		val liste = api.itemsApi.getItems(
			recursive = true,
			includeItemTypes = setOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
			fields = setOf(ItemFields.ORIGINAL_TITLE),
			enableImages = false,
			enableUserData = false,
		).content.items
		namen = System.currentTimeMillis() to liste
		return liste
	}

	/**
	 * Suche: zuerst Jellyfin (Titel enthält den Text), dann – wenn [ungefaehr] – Titel mit Tippfehlern, ohne Leerzeichen
	 * oder falsch gehört von der Sprachsuche (siehe [Ungefaehr]).
	 */
	suspend fun suche(text: String, ungefaehr: Boolean = false): List<BaseItemDto> = io {
		val genau = sucheGenau(text)
		if (!ungefaehr || Ungefaehr.normal(text).length < 3) return@io genau
		val schon = genau.map { it.id }.toSet()
		val dazu = runCatching { namenListe() }.getOrDefault(emptyList())
			.asSequence()
			.filter { it.id !in schon }
			.map { it to maxOf(Ungefaehr.punkte(text, it.name.orEmpty()), Ungefaehr.punkte(text, it.originalTitle.orEmpty())) }
			.filter { it.second >= 0.82 }
			.sortedByDescending { it.second }
			.take(30).map { it.first.id }.toList()
		if (dazu.isEmpty()) return@io genau
		val voll = api.itemsApi.getItems(ids = dazu, fields = felder, enableUserData = true).content.items
		genau + dazu.mapNotNull { id -> voll.firstOrNull { it.id == id } }
	}

	private suspend fun sucheGenau(text: String): List<BaseItemDto> = io {
		api.itemsApi.getItems(
			searchTerm = text,
			recursive = true,
			includeItemTypes = setOf(
				BaseItemKind.MOVIE, BaseItemKind.SERIES, BaseItemKind.EPISODE, BaseItemKind.MUSIC_ARTIST,
				BaseItemKind.MUSIC_ALBUM, BaseItemKind.AUDIO, BaseItemKind.TV_CHANNEL,
			),
			limit = 80,
			fields = felder,
			enableUserData = true,
		).content.items
	}

	suspend fun sender(): List<BaseItemDto> = io {
		api.liveTvApi.getLiveTvChannels(
			addCurrentProgram = true,
			enableUserData = true,
			sortBy = listOf(ItemSortBy.SORT_NAME),
			sortOrder = SortOrder.ASCENDING,
		).content.items.sortedBy { (it.channelNumber ?: it.number)?.toDoubleOrNull() ?: Double.MAX_VALUE }
	}

	/** Nächste Sendung je Sender (die erste, die nach jetzt beginnt) – für «Danach» in der Senderliste. */
	suspend fun naechsteSendungen(sender: List<BaseItemDto>): Map<UUID, BaseItemDto> = io {
		if (sender.isEmpty()) emptyMap()
		else {
			val jetzt = java.time.LocalDateTime.now()
			api.liveTvApi.getLiveTvPrograms(
				channelIds = sender.map { it.id },
				enableImages = false,
				sortBy = setOf(ItemSortBy.START_DATE),
				minStartDate = jetzt,
				maxStartDate = jetzt.plusHours(8),
			).content.items.filter { it.channelId != null }.groupBy { it.channelId!! }.mapValues { it.value.minBy { p -> p.startDate ?: jetzt } }
		}
	}

	/**
	 * Namen der Senderblöcke, im Konto gespeichert (Anzeige-Einstellung «seliku-livetv», Wert «gruppen»):
	 * eine Zeile je Block, «Startnummer=Name», z. B. «1=Deutsch», «100=Shqip», «200=Ελληνικά».
	 */
	suspend fun senderGruppenNamen(): Map<Int, String> = io {
		runCatching {
			api.displayPreferencesApi.getDisplayPreferences(displayPreferencesId = "seliku-livetv", client = "seliku").content
				.customPrefs["gruppen"].orEmpty().lines().mapNotNull { z ->
					val (nr, name) = z.split("=", limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
					nr.trim().toIntOrNull()?.let { senderBlock(it.toString()) to name.trim() }
				}.toMap()
		}.getOrDefault(emptyMap())
	}

	suspend fun gesehen(id: UUID, ja: Boolean) = io {
		if (ja) api.playStateApi.markPlayedItem(itemId = id) else api.playStateApi.markUnplayedItem(itemId = id)
	}
}
