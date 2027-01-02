//
// Seliku – Ergänzungen zu Swiftfin (MPL-2.0).
// Startseite in der Reihenfolge der Seliku-Apps (handy/ui/StartSeite.kt):
// Weiterschauen, Favoriten, dann je Bibliothek gruppiert (Filme, Serien, Live-TV, Musik, Rest).
//

import Combine
import Defaults
import FactoryKit
import Foundation
import JellyfinAPI
import SwiftUI

/// Reihe mit fertig geladenen Titeln (ein Aufruf, keine weiteren Seiten).
struct SelikuListe: BaseItemKindLibrary {

    let hasNextPage = false
    let libraryItemTypes: [BaseItemKind]
    let parent: TitledLibraryParent
    let laden: @MainActor (UserSession) async throws -> [BaseItemDto]
    let nachNutzung: Bool

    init(
        titel: String,
        id: String,
        typen: [BaseItemKind] = [.movie, .series],
        nachNutzung: Bool = false,
        laden: @escaping @MainActor (UserSession) async throws -> [BaseItemDto]
    ) {
        self.parent = .init(title: titel, id: id)
        self.libraryItemTypes = typen
        self.nachNutzung = nachNutzung
        self.laden = laden
    }

    func shouldRefreshForUserDataChange(environment: Empty) -> Bool {
        nachNutzung
    }

    func retrievePage(environment: Empty, pageState: LibraryPageState) async throws -> [ItemPatch] {
        guard pageState.pageOffset == 0 else { return [] }
        let liste = try await laden(pageState.userSession)
        return try liste.patches()
    }
}

struct SelikuContentGroupProvider: ContentGroupProvider {

    @Injected(\.currentUserSession)
    var userSession: UserSession?

    let id: String = "seliku-content-group-provider"

    var displayText: Text {
        L10n.home
    }

    var refreshRequests: AnyPublisher<ContentGroupRefreshRequest, Never> {
        userSession?.userLibraryChanges
            .map { ContentGroupRefreshRequest() }
            .eraseToAnyPublisher() ?? Combine.Empty().eraseToAnyPublisher()
    }

    /// Platz wie am Fernseher: Filme 0, Serien 1, Live-TV 2, Musik/Bücher 3, Rest 4.
    private func gruppe(_ b: BaseItemDto, aufnahmen: Set<String>) -> Int {
        if let id = b.id, aufnahmen.contains(id) { return 2 }
        switch b.collectionType {
        case .movies: return 0
        case .tvshows: return 1
        case .livetv: return 2
        case .music, .books: return 3
        default: return 4
        }
    }

    func makeGroups(environment: Empty) async throws -> [any ContentGroup] {
        guard let userSession else { return [] }

        let einstellungen = await SelikuDaten.einstellungen(userSession)

        let parameters = Paths.GetUserViewsParameters(userID: userSession.user.id)
        let userViews = try await userSession.send(Paths.getUserViews(parameters: parameters))
        let ausgeblendet = Set(userSession.userData.configuration?.latestItemsExcludes ?? [])
        let bibliotheken = (userViews.value.items ?? [])
            .filter { !ausgeblendet.contains($0.id ?? "") }
            .filter { $0.collectionType != .livetv && $0.collectionType != .playlists }
        let aufnahmen = Set(
            ((try? await userSession.client.send(Paths.getRecordingFolders(userID: userSession.user.id)).value.items) ?? [])
                .compactMap(\.id)
        )
        let sammlungen = (try? await SelikuDaten.startseitenSammlungen(userSession)) ?? []

        // (Gruppe, Rang, Reihe) – sortiert wie StartReihe: erst Gruppe, dann Art
        var reihen: [(Int, Int, any ContentGroup)] = []

        reihen.append((-2, 0, PosterGroup(
            id: "seliku-weiterschauen",
            library: SelikuListe(titel: "Weiterschauen", id: "seliku-weiterschauen", typen: [.episode, .movie, .video], nachNutzung: true) {
                try await SelikuDaten.weiterschauen($0)
            },
            posterDisplayType: .landscape,
            posterSize: .medium,
            environment: .init(viewContext: .isInResume)
        )))

        if SelikuDaten.an("favoriten_reihe", einstellungen) {
            reihen.append((-1, 0, PosterGroup(
                id: "seliku-favoriten",
                library: SelikuListe(titel: "Deine Favoriten", id: "seliku-favoriten", nachNutzung: true) {
                    try await SelikuDaten.favoriten($0)
                }
            )))
        }

        if SelikuDaten.an("wahre_geschichten", einstellungen) {
            reihen.append((1, 3, PosterGroup(
                id: "seliku-wahre-geschichten",
                library: SelikuListe(titel: "Wahre Geschichten", id: "seliku-wahre-geschichten") {
                    try await SelikuDaten.wahreGeschichten($0)
                }
            )))
        }

        for b in bibliotheken {
            reihen.append((gruppe(b, aufnahmen: aufnahmen), 1, PosterGroup(
                library: LatestInLibrary(library: b),
                posterDisplayType: .portrait
            )))
        }

        for (titel, inhalt) in sammlungen {
            let filme = inhalt.filter { $0.type == .movie }.count
            reihen.append((filme * 2 >= inhalt.count ? 0 : 1, 2, PosterGroup(
                id: "seliku-sammlung-\(titel)",
                library: SelikuListe(titel: titel, id: "seliku-sammlung-\(titel)") { _ in inhalt },
                posterDisplayType: .landscape
            )))
        }

        return reihen
            .enumerated()
            .sorted { a, b in (a.element.0, a.element.1, a.offset) < (b.element.0, b.element.1, b.offset) }
            .map(\.element.2)
    }
}
