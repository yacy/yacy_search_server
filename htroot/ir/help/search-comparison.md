# Originalsuche und IR-Suche vergleichen

Der Vergleich öffnet `/yacysearch.html` und `/ir/yacysearch.html` auf demselben YaCy-Peer in Chromium. Für jede der 30 Anfragen ist festgelegt, welche Frage ein Treffer beantworten soll. So lässt sich etwa „Merkur“ gezielt als Suche nach dem Planeten bewerten. Der Benchmark erfasst Texttreffer und bei den fünf Bildanfragen die URLs der Originalbilder.

## Einen ersten Vergleich ausführen

Im Repository-Stamm mit Node.js und einem für Node erreichbaren Playwright ausführen. Für die Aufzeichnung braucht Playwright Chromium. Mit `--browser /pfad/zu/chrome` lässt sich ein vorhandener Browser auswählen. Bewertung und Bericht brauchen nur Node.js. Die Ausgabedateien können in einem beliebigen privaten Arbeitsverzeichnis liegen.

```sh
tool=source/net/yacy/ir/benchmark/compare.cjs
node "$tool" cases
node "$tool" capture vergleich.json --peer http://localhost:8090/ --case rare-forelle --rounds 2 --label mein-index
node "$tool" judge vergleich.json urteile.json
node "$tool" report vergleich.json urteile.json
```

Ohne `--case` laufen alle 30 Anfragen. Mehrere `--case` wählen eine Teilmenge. Standard sind lokale Suche, eine Runde und acht Sekunden pro Seite. Zwei vollständige Runden benötigen bei diesem Zeitfenster rund 16 Minuten. Wer Playwright separat installieren möchte, kann es in einem eigenen Werkzeugverzeichnis einrichten.

```sh
tools_dir=$(mktemp -d)
npm install --prefix "$tools_dir" playwright
export NODE_PATH="$tools_dir/node_modules"
"$tools_dir/node_modules/.bin/playwright" install chromium
```

## Unter gleichen Bedingungen messen

Beide Seiten bekommen dieselbe Anfrage, Suchdomäne, Reichweite und Seitengröße. Jeder Seitenaufruf öffnet einen frischen Browserkontext bei 1280 × 900 Pixeln. Innerhalb eines Vergleichspaars laufen die Suchen nacheinander. Welche Suche zuerst läuft, wechselt zwischen den Anfragen und zwischen den Runden. Die Suchcaches auf dem Peer bleiben dabei aktiv. Für einen Versuch mit kalten Caches den isolierten Testpeer vor dem Versuch mit dem gewünschten Indexstand starten. Für eine unmittelbare Wiederholung eine einzelne Anfrage und `--rounds 2` verwenden.

Für vergleichbare Reihen eingefrorenen Index, gleiche YaCy-Einstellungen und denselben Build verwenden. Auf dem Testpeer laufende Crawls und Importvorgänge abschließen und für Peer-Vergleiche `remotesearch.result.store=false` setzen. Der Browser bestätigt IR-Meldungen über angezeigte URLs innerhalb des Tests. Das verhindert, dass die Messung über diesen Weg Nachlade-Crawls einreiht. Mit `--label` Build, Indexstand und gegebenenfalls die verwendete Peer-Antwort vermerken. Die Aufzeichnung enthält Browser-Version, Zeitfenster, Reihenfolge, Prüfwert des Anfragesatzes und sämtliche jemals auf der ersten Seite erfassten URLs. Ein bestehender Aufzeichnungspfad ist vor Überschreiben geschützt.

### Reproduzierbare Peer-Antwort

Für die Anfrage `nav-yacy` enthält `source/net/yacy/ir/benchmark/nav-yacy.rwi` eine feste native YaCy-Antwort mit einem Wortverweis auf `https://yacy.net/`. Damit lässt sich derselbe entfernte Treffer durch beide echten Suchpfade verfolgen.

1. Einen isolierten anfragenden Peer mit festem Index und genau einem für DHT-Suchen geeigneten Test-Zielpeer verwenden. Die URL der Fixture sollte im lokalen Index fehlen und von den Suchfiltern akzeptiert werden. Auf dem anfragenden Testpeer `debug.search.remote.solr.off=true` für die klassische Suche setzen, um den Beitrag des DHT zu messen.
2. Auf dem **dedizierten Zielpeer** eine Kopie von `nav-yacy.rwi` als `yacy/search.html` unter dessen konfiguriertem `htDocsPath` bereitstellen. Der Standardpfad ist `DATA/HTDOCS/yacy/search.html`. Mit `locale.language=default` nutzt YaCy diese lokale Vorlagenüberschreibung. Sie liefert während des Versuchs bei jeder Suchanfrage dieselbe Antwort. Dieser Zielpeer ist ausschließlich für diesen Einzelfall vorgesehen.
3. Auf dem anfragenden Peer den Vergleich starten und in der Ausgabe Peer-Beiträge sowie die erwartete URL prüfen.

```sh
node "$tool" capture dht.json --case nav-yacy --scope global --rounds 2 --label fixed-nav-yacy-v1
node "$tool" judge dht.json urteile.json
node "$tool" report dht.json urteile.json
```

Für weitere feste Fälle kann der dedizierte Zielpeer die zum jeweiligen Fall aufgezeichnete native Antwort liefern. Die Vorlage nach dem Versuch wieder entfernen. Bei einem regulären `--scope global` im öffentlichen Netz hängen Peerauswahl, Treffer und Laufzeit vom Netz zum Messzeitpunkt ab. Die gespeicherte Aufzeichnung lässt sich beliebig oft offline auswerten. Ein Wechsel der angeforderten globalen Suche auf lokale Suche wird als Fehler ausgewiesen.

## Die drei Messwerte lesen

- **Zeit bis zum ersten hilfreichen Treffer.** Gemessen wird ab Beginn der Navigation. Der Beobachter erfasst in Abständen von mindestens 50 ms die erste gerenderte Ergebnisseite, einschließlich der Positionen unterhalb des sichtbaren Ausschnitts. Die Bildmessung erfasst den Eintrag mit seiner Original-URL. Ladezeit und Bildqualität der Pixel sind eigene Größen. Ein Treffer behält seinen ersten Zeitpunkt auch dann, wenn er vor Ende des Zeitfensters aus den ersten zehn fällt.
- **Hilfreiche Treffer unter den ersten zehn.** Bewertet wird die letzte im Zeitfenster beobachtete Reihenfolge. Derselbe Treffer zählt je Seite einmal. Der Bericht weist hilfreiche, noch unbewertete und insgesamt gelieferte Positionen aus. Für den Mittelwert zählen nur beidseitig vollständig bewertete Endlisten. Freie Plätze tragen null hilfreiche Treffer bei.
- **Hilfreiche Treffer, die nur eine Seite zeigt.** Der Bericht listet die URLs auf, die am Ende im jeweiligen Top-10-Fenster exklusiv waren. Damit lassen sich konkret die Dokumente prüfen, die im anderen Ranking fehlen oder weiter unten stehen.

Die Bewertung fasst alle beobachteten URLs je Anfrage zusammen und zeigt sie nach URL sortiert, ohne Rang oder Herkunft. Mit `y` oder `n` wird jedes Urteil sofort gespeichert. Enter lässt ein Urteil offen, `q` beendet die Sitzung. Ein späterer Aufruf setzt sie fort. Dieselbe Urteilsdatei lässt sich für weitere Aufzeichnungen mit denselben Anfragen und Suchabsichten verwenden.

Eine unbekannte frühere URL macht die erste bekannte hilfreiche Zeit zur Obergrenze. Ein Fehler einer Seite schließt das Paar von den gemeinsamen Kennzahlen aus. Der Median berücksichtigt Paare mit beidseitig bestimmbarer erster hilfreicher Zeit und nennt deren Anzahl. Erfolgreiche Anfragen ohne hilfreichen Treffer bleiben im Einzelbericht sichtbar.
