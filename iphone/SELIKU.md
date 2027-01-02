# Seliku für iPhone

Fork von [Swiftfin](https://github.com/jellyfin/Swiftfin) (Mozilla Public License 2.0, siehe LICENSE.md),
Stand upstream `677a2cc1053d2349e1861e5ce6a35dd9073dc4bc` (31.12.2026). `Tools/Screenshots` ist nicht übernommen.

Seliku-Teile:
- `Shared/Seliku/` – Startseite wie auf Fernseher, Handy und Web (Weiterschauen je Serie, Deine Favoriten,
  Wahre Geschichten, Neu in …, Startseiten-Sammlungen). Schalter und Listen kommen aus dem Jellyfin-Konto
  (DisplayPreferences, Client «seliku»), gleiche Schlüssel wie in den anderen Seliku-Apps.
- Name «Seliku», Icon `AppIcon-seliku`, Akzent #F08A4B, dunkles Aussehen als Vorgabe, Bundle `ch.seliku.jellyfin.ios`.

Bauen: Xcode auf macOS. Das Team steht in `XcodeConfig/DevelopmentTeam.xcconfig` (nicht im Repo).
Keine Serveradresse im Code: die Adresse gibt man beim ersten Start ein.
