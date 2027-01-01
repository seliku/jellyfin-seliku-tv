package org.jellyfin.androidtv.seliku

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.ui.base.Text
import org.json.JSONObject
import org.koin.compose.koinInject
import timber.log.Timber

/**
 * Bereich «Spiele»: Der Spielerechner (Sunshine) bietet Spiele an, der Vermittler auf dem Jellyfin-Server liefert die
 * Liste (Weg /spiele, gefiltert nach Altersgrenze). «Spielen» übergibt Rechner und Spiel an Moonlight, das dann
 * direkt ins Spiel streamt. Moonlight bleibt eine eigene App.
 */
data class Spiel(
	val id: String, val name: String, val app: String, val plattform: String,
	val poster: String?, val hero: String?, val jahr: Int?, val pegi: Int?, val zuletzt: Long, val text: String,
)

data class SpieleStand(val rechner: String, val uuid: String, val zustand: String, val spieler: String?, val spiele: List<Spiel>)

object SpieleVerbindung {
	/** Null: kein Spielerechner (oder der Bereich ist abgeschaltet). */
	val stand = androidx.compose.runtime.mutableStateOf<SpieleStand?>(null)

	fun lesen(text: String): SpieleStand? {
		val o = JSONObject(text)
		val a = o.optJSONArray("spiele") ?: return null
		fun JSONObject.s(k: String) = optString(k).takeIf { has(k) && !isNull(k) && it.isNotBlank() }
		val spiele = List(a.length()) { a.getJSONObject(it) }.mapNotNull { s ->
			val app = s.s("app") ?: return@mapNotNull null
			Spiel(s.s("id") ?: app, s.s("name") ?: app, app, s.s("plattform") ?: "Andere", s.s("poster"), s.s("hero"),
				s.optInt("jahr", 0).takeIf { it > 0 }, s.optInt("pegi", -1).takeIf { it >= 0 }, s.optLong("zuletzt", 0), s.s("text").orEmpty())
		}
		if (spiele.isEmpty()) return null
		return SpieleStand(o.optString("rechner"), o.optString("uuid"), o.optString("zustand", "unbekannt"), o.s("spieler"), spiele)
	}

	/** Moonlight-Pakete: Play-Store-Fassung, dann die ohne Google-Dienste. */
	private val MOONLIGHT = listOf("com.limelight", "com.limelight.root", "com.limelight.unofficial")
	fun moonlight(c: Context): String? = MOONLIGHT.firstOrNull { runCatching { c.packageManager.getPackageInfo(it, 0) }.isSuccess }

	/**
	 * Startet [spiel] über Moonlights Verknüpfungs-Einstieg (ShortcutTrampoline): Rechner per UUID oder Name, Spiel per
	 * Sunshine-App-Name. Moonlight weckt und verbindet selbst; Zurück aus dem Spiel führt wieder hierher.
	 */
	fun starten(c: Context, stand: SpieleStand, spiel: Spiel): Boolean {
		val paket = moonlight(c) ?: return false
		val i = Intent().setClassName(paket, "com.limelight.ShortcutTrampoline")
			.putExtra("AppName", spiel.app)
			.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
		if (stand.uuid.isNotBlank()) i.putExtra("UUID", stand.uuid)
		if (stand.rechner.isNotBlank()) i.putExtra("Name", stand.rechner)
		return runCatching { c.startActivity(i) }.onFailure { Timber.w(it, "Moonlight starten") }.isSuccess
	}

	fun playStore(c: Context) {
		val markt = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("market://details?id=com.limelight")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
		runCatching { c.startActivity(markt) }.onFailure {
			runCatching { c.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://play.google.com/store/apps/details?id=com.limelight")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
		}
	}
}

/** Reihen der Spiele-Seite: zuletzt Gespieltes, dann je Plattform (Steam zuerst, dann nach Anzahl). */
private fun spieleReihen(c: Context, stand: SpieleStand): List<Pair<String, List<Spiel>>> = buildList {
	val zuletzt = stand.spiele.filter { it.zuletzt > 0 }.sortedByDescending { it.zuletzt }.take(12)
	if (zuletzt.isNotEmpty()) add(c.getString(R.string.seliku_games_continue) to zuletzt)
	stand.spiele.groupBy { it.plattform }.entries
		.sortedWith(compareBy<Map.Entry<String, List<Spiel>>> { if (it.key == "Steam") 0 else 1 }.thenByDescending { it.value.size })
		.forEach { (p, l) -> add(p to l.sortedBy { it.name.lowercase() }) }
}

private fun Spiel.zeile(): String = listOfNotNull(plattform, jahr?.toString(), pegi?.let { "PEGI $it" }).joinToString(" · ")

@Composable
private fun SpielKachel(s: Spiel, vm: SelikuViewModel, seite: Seite, reihe: String, onFokus: () -> Unit) {
	Column(Modifier.width(120.dp)) {
		Waehlbar(onClick = { vm.zu(Seite.Spiel(s.id)) }, merken = vm to (seite.schluessel to "$reihe|${s.id}"), onFokus = onFokus) {
			Box(Modifier.fillMaxWidth().height(180.dp)) { Bild(s.poster, Modifier.fillMaxSize(), ersatz = initialen(s.name)) }
		}
		Spacer(Modifier.height(6.dp))
		Text(s.name, style = Schrift.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
		Text(s.plattform, style = Schrift.Klein, maxLines = 1)
	}
}

/** Kurz: ob der Rechner frei ist. «unbekannt» zeigt nichts (Moonlight weckt und verbindet selbst). */
@Composable
private fun zustandText(st: SpieleStand): String? = when (st.zustand) {
	"besetzt" -> st.spieler?.let { stringResource(R.string.seliku_games_busy_by, it) } ?: stringResource(R.string.seliku_games_busy)
	"aus" -> stringResource(R.string.seliku_games_sleeping)
	"frei" -> stringResource(R.string.seliku_games_free)
	else -> null
}

@Composable
fun SpieleSeite(vm: SelikuViewModel) {
	val context = LocalContext.current
	val daten = koinInject<SeerrDaten>()
	val seite = Seite.Spiele
	var stand by remember { mutableStateOf(SpieleVerbindung.stand.value) }
	var hero by remember { mutableStateOf<String?>(null) }
	// Beim Betreten auffrischen (Zustand frei/besetzt, neue Spiele)
	LaunchedEffect(Unit) { daten.spiele()?.let { stand = it; SpieleVerbindung.stand.value = it } }
	Box(Modifier.fillMaxSize()) {
		Kulisse(hero)
		val st = stand
		if (st == null) { Hinweis(stringResource(R.string.seliku_games_none)); return@Box }
		val reihen = remember(st) { spieleReihen(context, st) }
		SenkrechtRollen {
			LazyColumn(state = vm.liste(seite), contentPadding = PaddingValues(top = 28.dp, bottom = 48.dp), modifier = Modifier.fillMaxSize()) {
				item {
					Column(Modifier.padding(start = 48.dp, bottom = 16.dp)) {
						Text(stringResource(R.string.seliku_games), style = Schrift.Titel)
						zustandText(st)?.let { Text(it, style = Schrift.Leise) }
					}
				}
				items(reihen, key = { it.first }) { (titel, liste) ->
					Column(Modifier.fillMaxWidth().padding(bottom = 18.dp)) {
						Text(titel, style = Schrift.Reihe, modifier = Modifier.padding(start = 48.dp, bottom = 8.dp))
						val zustand = remember(titel) { vm.listen.getOrPut("${seite.schluessel}|$titel") { androidx.compose.foundation.lazy.LazyListState() } }
						SeitlichRollen {
							LazyRow(state = zustand, contentPadding = PaddingValues(horizontal = 48.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
								items(liste, key = { titel + it.id }) { s -> SpielKachel(s, vm, seite, titel) { hero = s.hero ?: s.poster } }
							}
						}
					}
				}
			}
		}
	}
}

@Composable
fun SpielSeite(vm: SelikuViewModel, seite: Seite.Spiel) {
	val context = LocalContext.current
	val daten = koinInject<SeerrDaten>()
	var stand by remember { mutableStateOf(SpieleVerbindung.stand.value) }
	var meldung by remember { mutableStateOf<String?>(null) }
	var ohneMoonlight by remember { mutableStateOf(false) }
	LaunchedEffect(Unit) { daten.spiele()?.let { stand = it; SpieleVerbindung.stand.value = it } }
	val st = stand
	val s = st?.spiele?.firstOrNull { it.id == seite.id }
	if (st == null || s == null) { NichtMehrDa(vm); return }
	val knopf = remember { FocusRequester() }
	LaunchedEffect(s.id) { runCatching { knopf.requestFocus() } }
	Box(Modifier.fillMaxSize()) {
		Kulisse(s.hero ?: s.poster)
		Row(Modifier.fillMaxSize().padding(start = 48.dp, top = 60.dp, end = 60.dp), horizontalArrangement = Arrangement.spacedBy(36.dp)) {
			Bild(s.poster, Modifier.width(220.dp).height(330.dp).background(Farben.Flaeche, RoundedCornerShape(8.dp)), ersatz = initialen(s.name))
			Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
				Text(s.name, style = Schrift.Titel, maxLines = 2, overflow = TextOverflow.Ellipsis)
				Text(s.zeile(), style = Schrift.Normal.copy(color = Farben.Akzent, fontWeight = FontWeight.Bold))
				if (s.text.isNotBlank()) Beschreibung(s.text, s.name, 5)
				zustandText(st)?.let { Text(it, style = Schrift.Leise) }
				Spacer(Modifier.height(8.dp))
				Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
					Knopf(stringResource(R.string.seliku_games_play), symbol = "▶", hervorgehoben = true, modifier = Modifier.focusRequester(knopf), onClick = {
						when {
							st.zustand == "besetzt" -> meldung = st.spieler?.let { context.getString(R.string.seliku_games_busy_by, it) } ?: context.getString(R.string.seliku_games_busy)
							SpieleVerbindung.moonlight(context) == null -> { ohneMoonlight = true; meldung = context.getString(R.string.seliku_games_need_moonlight) }
							!SpieleVerbindung.starten(context, st, s) -> meldung = context.getString(R.string.seliku_games_start_failed)
							else -> meldung = null
						}
					})
					if (ohneMoonlight) Knopf(stringResource(R.string.seliku_games_install_moonlight), onClick = { SpieleVerbindung.playStore(context) })
				}
				meldung?.let {
					Box(Modifier.padding(top = 6.dp).background(Color(0xE0221A16), RoundedCornerShape(10.dp)).padding(horizontal = 14.dp, vertical = 8.dp)) {
						Text(it, style = Schrift.Normal)
					}
				}
			}
		}
	}
}
