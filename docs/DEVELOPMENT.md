# Vývoj

- Zadání: [PRODUCT.md](PRODUCT.md)
- Ověřený stav a další kroky: [STATUS.md](STATUS.md)
- Vydání a jejich změny: [CHANGELOG.md](CHANGELOG.md)
- Rozhodnutí: [DECISIONS.md](DECISIONS.md)
- Možnosti importu z odkazu: [LINK_IMPORT.md](LINK_IMPORT.md)
- Podpis a zveřejnění APK: [SIGNING.md](SIGNING.md)

## Lokální prostředí

Apple Silicon macOS, JDK 21, Python 3. Gradle 8.13, AGP 8.13.2, Kotlin 2.2.10, Android SDK 36, tichý ARM emulátor API 35. Verze jsou záměrně připnuté; systémový Gradle se nepoužívá.

```sh
bash scripts/bootstrap.sh
source scripts/env.sh
python3 scripts/generate-fixtures.py
./gradlew :core:test :app:assembleDebug :app:lintDebug
```

Bootstrap přijme licence Android SDK a umístí SDK do `.tools/`, AVD/cache do `.local/`; nemění shell profil. Pokud chybí, nainstaluje přes Homebrew `lame`, který slouží jen k zakódování vlastních testovacích zvuků do CBR/VBR MP3. Aplikace ho nepotřebuje.

Brána vydání v emulátoru (sada `release` ze `scripts/android-suites.txt`; jiné sady, třídy nebo `all` stejně):

```sh
bash scripts/android-tests.sh --retry release
```

Emulátor nemá okno ani zvuk, má 2 CPU/2 GB RAM a sníženou prioritu; skript ho zapne s vlastním tokenem a po testech vypne. Výsledek každého testu přibude do `.local/lab/android-tests/results.tsv`; nebude se otevírat žádné okno a systémová hlasitost zůstane beze změny. Při ručním testování použij `bash scripts/emulator.sh stop`. Všechny kontroly vydání najednou dělá `bash scripts/release-check.sh` (`--help`).

Ladicí APK vzniká v `app/build/outputs/apk/debug/app-debug.apk`. Podepsanou soukromou APK vyrobí `bash scripts/package-private.sh`; klíč je v `.local/signing/`, mimo git, záloha podle `docs/SIGNING.md`. Každé vydání končí `bash scripts/publish.sh`, který poslední APK nahraje do GitHub Releases.

## Testovací hudba

`scripts/generate-fixtures.py` vytvoří vlastní známý rytmus s pěti změnami barvy zvuku, WAV a dvě MP3 (CBR/VBR). Nic nepřehrává. Časování, hranice a SHA-256 jsou v `.local/fixtures/reference.json`. Generované testovací soubory se kopírují do ignorovaných Android test assets.

Skutečné uživatelovy skladby patří při lokálním vývoji do `test-data/audio/` (ignorováno), později se importují přímo v telefonu. V repozitáři nejsou komerční nahrávky, MP3 ukázky, API tajemství ani APK; poslední APK je v GitHub Releases.

Lokální sada obsahuje 15 dodaných MP3 s názvy `Interpret - Skladba.mp3` a manifestem `test-data/audio/manifest.json` (názvy, délky, SHA-256 a referenční odkazy). Její skutečný import a generování čtyř obtížností lze zopakovat:

```sh
bash scripts/verify-corpus.sh
```

Skript kopíruje audio přímo do soukromého úložiště testovacího emulátoru, nikoli do APK. Ověří dekódování, uložené mapy, opakovatelnost generování a základní omezení not. Importované skladby ponechá v knihovně emulátoru pro další vývoj; po běhu emulátor vypne. Výsledky ukládá do `.local/logs/` (jinam s `--logs .local/<složka>`). S `--fresh-library` začne s prázdnou knihovnou emulátoru a s `--pcm .local/lab/corpus-pcm` vyveze kanonické PCM každé skladby z Androidu (`<skladba>.f32`) i otisky map, které z něj udělal ART. Test je volitelný a běžné ověření nevyžaduje tyto soukromé soubory. Technický průchod ještě nehodnotí hudební kvalitu map.

Pro samotné ladění generátoru bez emulátoru slouží nástroj `lab` (jen počítač, bez zvuku, výstup do `.local/lab/`):

```sh
bash scripts/lab.sh corpus <běh>       # analýzy a čtyři mapy všech skladeb z .local/corpus-host-wav/
bash scripts/lab.sh diff <běh-A> <běh-B>
bash scripts/lab.sh chart <soubor>     # jedna skladba z WAV, MP3 (přes LAME) nebo .f32
bash scripts/lab.sh diff <běh> .local/lab/baselines/v19-metrics.tsv   # metriky proti výchozímu bodu v19
bash scripts/lab.sh android <běh>      # mapy z PCM z Androidu (.local/lab/corpus-pcm/), kontrola JVM = ART
bash scripts/lab.sh report <běh> [--compare <běh-B>]   # stránka HTML na písničku do .local/lab/reports/
bash scripts/lab.sh trace <běh>        # proč generátor který nástup ponechal nebo vyřadil (trace-<obtížnost>.tsv)
bash scripts/lab.sh beats <běh>        # doby, první doby taktu a s --pcm části písničky (beats.tsv, beats-summary.txt)
```

Ověřuje generátor na skutečné hudbě, **nikoli Android dekodér či import do aplikace**. Dekodér počítače a Androidu se liší jen pod jedním krokem 16bitového zvuku, mapy se ale liší všechny, takže mapy, které hráč dostane, dává až `lab android`; determinismus se vztahuje ke stejnému kanonickému PCM. Pravidla platné mapy a připomínky majitele kontroluje `bash scripts/lab.sh checks <běh>`.

## Vývojový cyklus

1. Implementovat malý ověřitelný celek.
2. Spustit relevantní testy jádra nebo Android importu.
3. Pro UI použít tichý emulátor a snímky, nikdy hostitelské přehrávání.
4. Aktualizovat skutečný stav a commitnout ověřený checkpoint.
5. U vydání nahrát APK: `bash scripts/publish.sh`. Bez toho vydání není hotové.

Determinismus map platí pro stejné kanonické PCM, obtížnost, verzi generátoru a explicitní variantu. Jiný střih/remaster nebo jiný dekodér může vytvořit jiné PCM; uložená mapa se při každém hraní negeneruje znovu.
