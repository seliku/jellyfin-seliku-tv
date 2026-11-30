package org.jellyfin.androidtv.seliku

import java.text.Normalizer

/**
 * Ungefähre Suche (Tippfehler, Sprachsuche, fehlende Leerzeichen): vergleicht die Eingabe Wort für Wort mit den Titeln.
 * Jellyfin selbst findet nur Titel, die den Text genau enthalten.
 */
object Ungefaehr {
	private val ohneZeichen = Regex("[^\\p{L}\\p{N} ]")
	private val leer = Regex("\\s+")

	fun normal(s: String): String {
		val t = Normalizer.normalize(s.lowercase().replace("ß", "ss").replace("&", " und "), Normalizer.Form.NFD)
			.replace(Regex("\\p{M}+"), "")
		return t.replace(ohneZeichen, " ").replace(leer, " ").trim()
	}

	private fun abstand(a: String, b: String): Int {
		if (a == b) return 0
		if (a.isEmpty()) return b.length
		if (b.isEmpty()) return a.length
		var vorher = IntArray(b.length + 1) { it }
		var jetzt = IntArray(b.length + 1)
		for (i in 1..a.length) {
			jetzt[0] = i
			for (j in 1..b.length) {
				val k = if (a[i - 1] == b[j - 1]) 0 else 1
				jetzt[j] = minOf(vorher[j] + 1, jetzt[j - 1] + 1, vorher[j - 1] + k)
			}
			val t = vorher; vorher = jetzt; jetzt = t
		}
		return vorher[b.length]
	}

	/** Erlaubte Tippfehler je Wortlänge. */
	private fun erlaubt(laenge: Int) = when { laenge <= 3 -> 0; laenge <= 5 -> 1; laenge <= 8 -> 2; else -> 3 }

	/** Wie gut passt ein Suchwort zu einem Titelwort (0 = gar nicht, 1 = genau oder Anfang). */
	private fun wort(such: String, titel: String): Double {
		if (titel.startsWith(such)) return 1.0
		// Titelwort länger als das Suchwort: nur den Anfang vergleichen (Tippfehler beim Weitertippen)
		val stueck = if (titel.length > such.length + 1) titel.substring(0, such.length + 1) else titel
		val d = minOf(abstand(such, titel), abstand(such, stueck))
		// Kurze Wörter (3 Buchstaben) mit einem Fehler zählen nur halb («ded» → «dead»)
		if (such.length == 3 && d == 1) return 0.6
		if (d > erlaubt(such.length)) return 0.0
		return 1.0 - d.toDouble() / maxOf(such.length, 1) * 0.5
	}

	/** Punkte 0..1; ab 0,82 ist es ein Treffer. */
	fun punkte(eingabe: String, titel: String): Double {
		val q = normal(eingabe); val t = normal(titel)
		if (q.length < 3 || t.isEmpty()) return 0.0
		if (t.contains(q)) return 1.0
		// Ohne Leerzeichen vergleichen («spiderman» = «Spider-Man», «haus desgeldes»)
		val qz = q.replace(" ", ""); val tz = t.replace(" ", "")
		if (tz.contains(qz)) return 0.98
		val ganz = if (qz.length >= 4) {
			val d = minOf(abstand(qz, tz), abstand(qz, tz.take(qz.length)))
			if (d <= maxOf(erlaubt(qz.length) - 1, 1)) 1.0 - d.toDouble() / qz.length * 0.5 else 0.0
		} else 0.0
		val suchWoerter = q.split(' ').filter { it.length >= 2 }
		val titelWoerter = t.split(' ')
		if (suchWoerter.isEmpty()) return ganz
		val einzeln = suchWoerter.map { s -> titelWoerter.maxOf { wort(s, it) } }
		// Kurze Füllwörter (der, die, of …) dürfen fehlen, die anderen nicht
		val wichtig = suchWoerter.indices.filter { suchWoerter[it].length >= 4 }.ifEmpty { suchWoerter.indices.toList() }
		val klein = suchWoerter.indices.filter { it !in wichtig }.map { einzeln[it] }
		val woerter = if (wichtig.any { einzeln[it] == 0.0 }) 0.0
			else wichtig.map { einzeln[it] }.average() * (if (klein.isEmpty()) 1.0 else 0.7 + 0.3 * klein.average())
		return maxOf(ganz, woerter)
	}
}
