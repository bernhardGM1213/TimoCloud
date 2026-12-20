# GrafGames-Änderungen in diesem Fork

Eigene Änderungen für das GrafGames-Netzwerk (Repo TEAMHATA/GrafGames.Core, Betrieb in Docker).
Sie liegen auf `master` (Stand: Original 6.7.11 + die Commits unten; entwickelt im Branch `grafgames`, am 2026-12-20 gemergt).

## Änderungen gegenüber dem Original (Stand 6.7.11)

1. **Stabile Ports** (`base/managers/BaseInstanceManager`): Eine Instanz (z. B. `Proxy-1`) bekommt beim Neustart den
   Port wieder, den sie zuletzt hatte, wenn er frei ist. Sonst wie bisher der nächste freie (fortlaufend).
   Hintergrund: Mit fortlaufenden Ports bekam jeder neu gestartete Proxy einen neuen Port, der SRV-Eintrag wurde
   gelöscht und neu angelegt, und Resolver/Clients hatten noch den alten Port im Cache.
2. **`internalAddress`** pro Base in `bases.json` (`core/objects/Base`, `core/objects/Server`):
   Adresse, über die Proxys die Server einer Base erreichen.
   `PUBLIC` (Standard, altes Verhalten) = publicAddress, `SOCKET` = Adresse, von der sich die Base mit dem Core
   verbunden hat, sonst eine IP/ein Hostname. Die publicAddress bleibt für DNS und Proxys.
   Gedacht für Server in einem privaten Netz (Docker), deren Ports nicht öffentlich sind.
3. **Cloudflare-Abgleich** (`core/managers/CloudFlareManager`, `core/cloudflare/*`):
   - passende vorhandene Einträge (A `<BaseId>.base.<domain>`, SRV `_minecraft._tcp.<hostname>` mit gleichem Port/Ziel)
     werden übernommen statt gelöscht und neu angelegt; eine geänderte Base-IP wird per PUT aktualisiert,
   - nicht mehr benötigte Einträge (Proxy weg, Reste vor dem Core-Start) werden erst nach 5 Minuten gelöscht,
   - Requests passend zum aktuellen API: SRV nur mit `data` (priority/weight/port/target), A mit `proxied: false`;
     Antworten ohne `zone_id`/`zone_name` werden mit der angefragten Zone ergänzt.
   Zugang weiterhin per `X-Auth-Email`/`X-Auth-Key` (Global API Key). Ein API-Token (Bearer) wäre besser – offen.

## Bauen

```sh
docker run --rm -v "$PWD":/src -v tc-m2:/root/.m2 -w /src maven:3-eclipse-temurin-8 mvn -B -DskipTests clean install
# Ergebnis: TimoCloud-Universal/target/TimoCloud.jar
```
Das Jar kommt in GrafGames.Core nach `result/tccore/TimoCloud.jar` und `result/tcbase/TimoCloud.jar`.

## Original nachziehen

`master` enthält jetzt eigene Commits, also per Merge statt Vorspulen. `gh repo sync` scheitert ohne
`workflow`-Scope (Original enthält GitHub-Actions-Dateien), deshalb per git und SSH:
```sh
git remote add upstream https://github.com/TimoCloud/TimoCloud.git   # einmalig
git fetch upstream && git switch master && git merge upstream/master && git push origin master
```
