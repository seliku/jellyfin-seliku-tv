//
// Seliku – Ergänzungen zu Swiftfin (MPL-2.0).
// Logik übernommen aus der Seliku-Handy-App (handy/daten/Daten.kt), damit alle Seliku-Apps dasselbe zeigen.
//

import Foundation
import JellyfinAPI

/// Serverabfragen der Seliku-Startseite. Speicher im Jellyfin-Konto (DisplayPreferences, Client «seliku»)
/// sind dieselben wie auf Fernseher, Handy und Web.
@MainActor
enum SelikuDaten {

    static let client = "seliku"

    static let felder: [ItemFields] = PosterSubtitleField.itemFields + [
        .overview, .primaryImageAspectRatio, .genres, .childCount, .dateCreated, .mediaSourceCount, .providerIDs,
    ]

    // MARK: Kennungen

    /// Jellyfin liefert IDs ohne Bindestriche, die Android-Apps speichern sie mit. Verglichen wird ohne.
    static func schluessel(_ id: String?) -> String {
        (id ?? "").replacingOccurrences(of: "-", with: "").lowercased()
    }

    /// Mit Bindestrichen, wie Kotlins UUID.toString() (so stehen sie in den gemeinsamen Speichern).
    static func mitStrichen(_ id: String) -> String {
        let s = schluessel(id)
        guard s.count == 32 else { return id }
        let z = Array(s)
        return [0 ..< 8, 8 ..< 12, 12 ..< 16, 16 ..< 20, 20 ..< 32].map { String(z[$0]) }.joined(separator: "-")
    }

    // MARK: Gemeinsame Speicher

    static func speicher(_ s: UserSession, _ id: String) async -> DisplayPreferencesDto? {
        try? await s.client.send(Paths.getDisplayPreferences(displayPreferencesID: id, userID: s.user.id, client: client)).value
    }

    static func speichern(_ s: UserSession, _ id: String, _ dto: DisplayPreferencesDto) async throws {
        _ = try await s.client.send(Paths.updateDisplayPreferences(displayPreferencesID: id, userID: s.user.id, client: client, dto))
    }

    // MARK: Einstellungen (gleiche Schlüssel wie am Fernseher, «seliku-einstellungen»)

    private static var einstellungenStand: (wer: String, zeit: Date, werte: [String: String])?

    static func einstellungen(_ s: UserSession) async -> [String: String] {
        if let e = einstellungenStand, e.wer == s.user.id, Date.now.timeIntervalSince(e.zeit) < 300 { return e.werte }
        let werte = await speicher(s, "seliku-einstellungen")?.customPrefs ?? [:]
        einstellungenStand = (s.user.id, .now, werte)
        return werte
    }

    static func an(_ schluessel: String, _ werte: [String: String], vorgabe: Bool = true) -> Bool {
        werte[schluessel].flatMap { Bool($0) } ?? vorgabe
    }

    // MARK: Weiterschauen

    /// «Aus Weiterschauen entfernen»-Liste (Serie bzw. Film), gilt auf allen Geräten.
    static func ausgeblendet(_ s: UserSession) async -> Set<String> {
        let roh = await speicher(s, "seliku-weiterschauen")?.customPrefs?["ausgeblendet"] ?? ""
        return Set(roh.split(separator: ",").map { schluessel(String($0)) }.filter { !$0.isEmpty })
    }

    static func ausblendSchluessel(_ i: BaseItemDto) -> String {
        schluessel(i.seriesID ?? i.id)
    }

    /// Aus «Weiterschauen» entfernen: Serie bzw. Film ausblenden, angefangene Position zurücksetzen.
    static func ausWeiterschauen(_ s: UserSession, _ item: BaseItemDto) async throws {
        var dto = await speicher(s, "seliku-weiterschauen") ?? DisplayPreferencesDto(client: client, customPrefs: [:], id: "seliku-weiterschauen")
        var liste = (dto.customPrefs?["ausgeblendet"] ?? "").split(separator: ",").map(String.init).filter { !$0.isEmpty }
        let k = mitStrichen(item.seriesID ?? item.id ?? "")
        if !liste.contains(where: { schluessel($0) == schluessel(k) }) { liste.append(k) }
        var prefs = dto.customPrefs ?? [:]
        prefs["ausgeblendet"] = liste.joined(separator: ",")
        dto.customPrefs = prefs
        try await speichern(s, "seliku-weiterschauen", dto)
        if let id = item.id, (item.userData?.playbackPositionTicks ?? 0) > 0 {
            _ = try await s.client.send(Paths.updateItemUserData(itemID: id, userID: s.user.id, UpdateUserItemDataDto(playbackPositionTicks: 0)))
        }
    }

    private static func nr(_ f: BaseItemDto) -> Int {
        (f.parentIndexNumber ?? 0) * 100_000 + (f.indexNumber ?? 0)
    }

    private static func gezaehlt(_ f: BaseItemDto) -> Bool {
        f.userData?.isPlayed == true || (f.userData?.playbackPositionTicks ?? 0) > 0
    }

    /// Alle Folgen ohne Specials (ausser es gibt nur Specials).
    private static func alleFolgen(_ s: UserSession, serie: String) async throws -> [BaseItemDto] {
        var p = Paths.GetEpisodesParameters()
        p.userID = s.user.id
        p.isMissing = false
        p.fields = felder
        p.enableUserData = true
        let alle = try await s.client.send(Paths.getEpisodes(seriesID: serie, parameters: p)).value.items ?? []
        let ohne = alle.filter { $0.parentIndexNumber != 0 }
        return ohne.isEmpty ? alle : ohne
    }

    /// Zuletzt geschaute Folge: angefangen → die; fertig → nächste ungesehene danach; nie geschaut → erste ungesehene.
    private static func folgeNachZuletztGeschauter(_ s: UserSession, serie: String) async throws -> BaseItemDto? {
        let folgen = try await alleFolgen(s, serie: serie)
        guard let zuletzt = folgen.filter({ $0.userData?.lastPlayedDate != nil })
            .max(by: { $0.userData!.lastPlayedDate! < $1.userData!.lastPlayedDate! })
        else { return folgen.first { $0.userData?.isPlayed != true } }
        if zuletzt.userData?.isPlayed != true { return zuletzt }
        let i = folgen.firstIndex { $0.id == zuletzt.id } ?? 0
        return (Array(folgen[(i + 1)...]) + Array(folgen[..<i])).first { $0.userData?.isPlayed != true }
    }

    /// «Weiterschauen» wie bei Plex: je Serie genau ein Eintrag, Filme einzeln, zuletzt Geschautes zuerst.
    /// Massgebend ist je Serie die zuletzt geschaute Folge (siehe Daten.kt → weiterschauen).
    static func weiterschauen(_ s: UserSession, parentID: String? = nil) async throws -> [BaseItemDto] {
        async let weg = ausgeblendet(s)

        var pf = Paths.GetItemsParameters()
        pf.userID = s.user.id
        pf.parentID = parentID
        pf.isRecursive = true
        pf.includeItemTypes = [.episode]
        pf.sortBy = [.datePlayed]
        pf.sortOrder = [.descending]
        pf.fields = felder
        pf.enableUserData = true
        pf.limit = 300
        async let folgenA = s.client.send(Paths.getItems(parameters: pf))

        var pr = Paths.GetResumeItemsParameters()
        pr.userID = s.user.id
        pr.parentID = parentID
        pr.limit = 60
        pr.mediaTypes = [.video]
        pr.fields = felder
        pr.enableUserData = true
        async let angefangenA = s.client.send(Paths.getResumeItems(parameters: pr))

        var pn = Paths.GetNextUpParameters()
        pn.userID = s.user.id
        pn.parentID = parentID
        pn.limit = 100
        pn.fields = felder
        pn.enableUserData = true
        pn.enableResumable = false
        async let naechsteA = s.client.send(Paths.getNextUp(parameters: pn))

        let grenze = Date.now.addingTimeInterval(-30 * 24 * 3600)
        var naechste: [String: BaseItemDto] = [:]
        for n in try await naechsteA.value.items ?? [] {
            if let sid = n.seriesID, naechste[sid] == nil { naechste[sid] = n }
        }

        var gesehen = Set<String>()
        let letzte = try await (folgenA.value.items ?? [])
            .filter { $0.seriesID != nil && $0.userData?.lastPlayedDate != nil && gezaehlt($0) }
            .filter { gesehen.insert($0.seriesID!).inserted }
            .prefix(40)

        var serien: [(BaseItemDto, Date)] = []
        try await withThrowingTaskGroup(of: (BaseItemDto, Date)?.self) { gruppe in
            for f in letzte {
                gruppe.addTask { @MainActor in
                    let wann = f.userData!.lastPlayedDate!
                    if f.userData?.isPlayed != true { return (f, wann) }
                    let n = naechste[f.seriesID!]
                    if let n, f.parentIndexNumber != 0, nr(n) > nr(f) { return (n, wann) }
                    if n != nil || wann > grenze,
                       let e = try? await folgeNachZuletztGeschauter(s, serie: f.seriesID!) { return (e, wann) }
                    return nil
                }
            }
            for try await e in gruppe { if let e { serien.append(e) } }
        }

        let bekannt = Set(letzte.compactMap(\.seriesID))
        let angefangen = try await angefangenA.value.items ?? []
        let filme = angefangen.filter { $0.seriesID == nil }
        let datiert = (serien + filme.compactMap { m in m.userData?.lastPlayedDate.map { (m, $0) } })
            .sorted { $0.1 > $1.1 }.map(\.0)
        let rest = naechste.values.filter { !bekannt.contains($0.seriesID ?? "") }
            + angefangen.filter { $0.seriesID != nil && !bekannt.contains($0.seriesID!) }
            + filme.filter { $0.userData?.lastPlayedDate == nil }

        let aus = await weg
        var doppelt = Set<String>()
        return (datiert + rest)
            .filter { doppelt.insert(ausblendSchluessel($0)).inserted }
            .filter { !aus.contains(ausblendSchluessel($0)) }
            .prefix(40).map { $0 }
    }

    // MARK: Weitere Reihen

    private static func items(_ s: UserSession, _ anpassen: (inout Paths.GetItemsParameters) -> Void) async throws -> [BaseItemDto] {
        var p = Paths.GetItemsParameters()
        p.userID = s.user.id
        p.isRecursive = true
        p.fields = felder
        p.enableUserData = true
        anpassen(&p)
        return try await s.client.send(Paths.getItems(parameters: p)).value.items ?? []
    }

    /// Eigene Favoriten (Filme und Serien), nach Name.
    static func favoriten(_ s: UserSession) async throws -> [BaseItemDto] {
        try await items(s) {
            $0.includeItemTypes = [.movie, .series]
            $0.filters = [.isFavorite]
            $0.sortBy = [.sortName]
            $0.limit = 60
        }
    }

    /// «Wahre Geschichten»: TMDb-Schlagwörter für wahre Begebenheiten und Biografien.
    static func wahreGeschichten(_ s: UserSession) async throws -> [BaseItemDto] {
        try await items(s) {
            $0.includeItemTypes = [.movie, .series]
            $0.tags = [
                "based on true story", "inspired by true events", "based on memoir or autobiography",
                "biography", "biographical drama", "biographical comedy", "true crime",
            ]
            $0.sortBy = [.random]
            $0.limit = 40
        }
    }

    /// Startseiten-Sammlungen (Tag «seliku-startseite», z. B. «bald gelöscht» aus Maintainerr).
    static func startseitenSammlungen(_ s: UserSession) async throws -> [(titel: String, items: [BaseItemDto])] {
        let sammlungen = try await items(s) {
            $0.includeItemTypes = [.boxSet]
            $0.tags = ["seliku-startseite"]
        }
        var ergebnis: [(titel: String, items: [BaseItemDto])] = []
        for sm in sammlungen {
            guard let id = sm.id else { continue }
            let inhalt = try await items(s) {
                $0.parentID = id
                $0.isRecursive = false
            }
            if !inhalt.isEmpty { ergebnis.append((sm.name ?? "", inhalt)) }
        }
        return ergebnis
    }
}
