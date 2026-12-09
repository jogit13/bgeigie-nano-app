# bGeigie Live – Android-App für den Safecast bGeigie Nano

Verbindet sich per Bluetooth LE mit dem BLEBee-Modul im bGeigie Nano, zeigt die Messwerte live,
zeichnet Messungen auf und exportiert sie als Safecast-LOG-Datei.

## Installieren
Unter **Releases** die neueste `bgeigie-nano-<nr>.apk` am Handy herunterladen und öffnen
(einmalig „Installation aus unbekannten Quellen“ für den Browser bzw. Dateimanager erlauben).
Neue Versionen lassen sich direkt über die alte installieren, die Aufzeichnungen bleiben erhalten.

## Funktionen
- Automatische Suche und Verbindung, gespeichertes Gerät, automatische Wiederverbindung
- Läuft als Vordergrund-Dienst: Aufzeichnung auch bei ausgeschaltetem Bildschirm
- µSv/h (CPM / 334, LND 7317), CPM, Impulse, GPS-Status
- CPM-Verlauf der letzten Stunde
- OpenStreetMap-Karte mit farbigen Messpunkten
- Export der Originalzeilen als `.LOG` (Speichern oder Teilen) für den Upload auf api.safecast.org
- Alarm (Schwelle in µSv/h, Ton, Vibration) und Warnungen (kein GPS-Fix, Verbindung verloren, Nano-Akku niedrig)
- Aufzeichnung per Knopf in der Benachrichtigung oder automatisch beim Verbinden
- Aufzeichnungen mit Statistik, Diagramm und Karte; Export als LOG, GPX, KML
- Direkter Upload zu Safecast mit eigenem API-Key
- Design hell/dunkel/System, Sprache Deutsch/Englisch, Umrechnungsfaktor einstellbar
- Punktmessung von Objekten: geführte Stufen (Hintergrund, offen, Papier, Abschirmung), Alpha/Beta/Gamma in Netto-CPM mit Unsicherheit, Foto, Position, CSV-Export (kein Safecast-Upload)
- Handy-Position als Ersatz, wenn der Nano keinen GPS-Fix hat (nur App-intern, LOG-Dateien bleiben unverändert)
- Mit Firmware 1.4.5+1 (Repo bgeigie-firmware-update): Akkustand, Gesamtdosis und Firmware-Version des Nano
- Demo-Modus ohne Gerät

## Bluetooth
| | UUID |
|---|---|
| Service | `ef080d8c-c3be-41ff-bd3f-05a5f4795d7f` |
| Daten Nano → Handy (Notify) | `a1e8f5b1-696b-4e4c-87c6-69dfe0b0093b` |
| Daten Handy → Nano (Write) | `1494440e-9a58-4cc0-81e4-ddea7f74f623` |

Der BLEBee (Firmware 2.0.1) schickt jede `$BNRDD`-Zeile in Stücken von 5–6 Bytes; die App setzt sie
anhand von CR/LF wieder zusammen und prüft die NMEA-Prüfsumme.

## Bauen
GitHub Actions baut bei jedem Push auf `main` die APK und veröffentlicht sie als Release.
Lokal: `gradle assembleDebug` (Gradle 8.9, JDK 17, Android SDK 34).
