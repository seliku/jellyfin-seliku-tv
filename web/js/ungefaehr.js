// Ungefähre Suche (wie in der TV- und Handy-App): findet Titel trotz Tippfehlern, fehlender Leerzeichen
// oder falsch verstandener Spracheingabe. Jellyfin selbst findet nur Titel, die den Text genau enthalten.
export function normal(s) {
	return (s || '').toLowerCase().replace(/ß/g, 'ss').replace(/&/g, ' und ').normalize('NFD').replace(/\p{M}+/gu, '')
		.replace(/[^\p{L}\p{N} ]/gu, ' ').replace(/\s+/g, ' ').trim();
}
function abstand(a, b) {
	if (a === b) return 0; if (!a.length) return b.length; if (!b.length) return a.length;
	let vorher = Array.from({ length: b.length + 1 }, (_, i) => i);
	for (let i = 1; i <= a.length; i++) {
		const jetzt = [i];
		for (let j = 1; j <= b.length; j++) jetzt[j] = Math.min(vorher[j] + 1, jetzt[j - 1] + 1, vorher[j - 1] + (a[i - 1] === b[j - 1] ? 0 : 1));
		vorher = jetzt;
	}
	return vorher[b.length];
}
const erlaubt = (l) => l <= 3 ? 0 : l <= 5 ? 1 : l <= 8 ? 2 : 3;
function wort(such, titel) {
	if (titel.startsWith(such)) return 1;
	const stueck = titel.length > such.length + 1 ? titel.slice(0, such.length + 1) : titel;
	const d = Math.min(abstand(such, titel), abstand(such, stueck));
	if (such.length === 3 && d === 1) return 0.6;
	if (d > erlaubt(such.length)) return 0;
	return 1 - d / Math.max(such.length, 1) * 0.5;
}
/** Punkte 0..1; ab 0,82 ist es ein Treffer. */
export function punkte(eingabe, titel) {
	const q = normal(eingabe), t = normal(titel);
	if (q.length < 3 || !t) return 0;
	if (t.includes(q)) return 1;
	const qz = q.replace(/ /g, ''), tz = t.replace(/ /g, '');
	if (tz.includes(qz)) return 0.98;
	let ganz = 0;
	if (qz.length >= 4) { const d = Math.min(abstand(qz, tz), abstand(qz, tz.slice(0, qz.length))); if (d <= Math.max(erlaubt(qz.length) - 1, 1)) ganz = 1 - d / qz.length * 0.5; }
	const sw = q.split(' ').filter(w => w.length >= 2), tw = t.split(' ');
	if (!sw.length) return ganz;
	const einzeln = sw.map(s => Math.max(...tw.map(x => wort(s, x))));
	let wichtig = sw.map((s, i) => i).filter(i => sw[i].length >= 4); if (!wichtig.length) wichtig = sw.map((s, i) => i);
	const klein = sw.map((s, i) => i).filter(i => !wichtig.includes(i)).map(i => einzeln[i]);
	const mittel = (l) => l.reduce((a, b) => a + b, 0) / l.length;
	const woerter = wichtig.some(i => einzeln[i] === 0) ? 0 : mittel(wichtig.map(i => einzeln[i])) * (klein.length ? 0.7 + 0.3 * mittel(klein) : 1);
	return Math.max(ganz, woerter);
}
