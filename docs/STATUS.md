# Stav projektu

**Verze 0.31.1 (kód 48), 24. 12. 2026.** Poslední APK je vždy v [GitHub Releases](https://github.com/Garon92/PulseLane/releases/latest) jako `PulseLane.apk`, odtud ji bere i garon.cz. Mapper `sung-phrases-v27`, analýza `onset-analysis-v31-singing`; hra je stejná jako vydání L (0.31.0-dev), změnilo se ID aplikace na `cz.garon.pulselane`. Co se v kterém vydání změnilo: `docs/CHANGELOG.md`.

## Co funguje (ověřeno testy a na tichém emulátoru)

- **Import ze souborů telefonu:** 15 písniček korpusu do čisté knihovny; mapy z PCM, které dekóduje Android, jsou stejné jako z počítače (60 z 60). Fronta až 20 skladeb, karta s kroky, knihovna se během importu nezamyká, oznámení.
- **Mapy:** Easy, Normal, Hard a Extreme, deterministicky ze stejného PCM; pět fází podle částí písničky; lehčí obtížnost je v těžší (99,1–99,9 %); žádná nota v tichu ani pod hranicí slyšitelnosti; dvěma palci hratelné; kontroly z připomínek majitele 13 z 13. Ve zpívaných místech noty sledují slabiky, které slyší malá síť v aplikaci (`docs/VOCALS.md`).
- **Knihovna** ukazuje hustotu not ve fázích pro vybranou obtížnost. Skladbu lze vybrat přejetím, klepnutím na vedlejší obal nebo lupou podle názvu či interpreta. Tři tečky i podržení obalu otevřou úpravy a smazání. Ikona reproduktoru vypne hudbu i ukázky v knihovně. V nastavení lze knihovnu zálohovat a obnovit.
- **Hra** rozlišuje klepnutí, držení a šipky barvou i tvarem. V pásu u bílé čáry rozhoduje čas podle AudioTrack, jinde musí být nota pod prstem nebo nejvýš 50 ms cesty od něj. Přísný režim je volitelný. Při zadrhnutí zvuku se hra pozastaví. Pauzu i návrat lze ovládat sluchátky.
- **Pauza a výsledky** se přizpůsobí otočení displeje. Z pauzy lze trénovat současnou fázi, z výsledků poslední neúspěšnou nebo tu s nejvíc chybami. Sledování a trénink neukládají rekordy. Zůstávají i rekordy ze starších map.
- **Kalibrace:** posun zvuku zvlášť pro reproduktor, kabel, USB a každé Bluetooth zařízení, společný posun dotyků z rady po hře (v nastavení vidět a jde vynulovat).
- **Vzhled a texty** na jednom místě (`AppLook`, `strings.xml`); hlavní obrazovky ověřené snímky celé obrazovky na výšku, naležato a s písmem 1,5× (emulátor).
- **Testy vydání L:** 426 kontrol jádra, 68 v labu a 189 ze sady `release` na Androidu. Dva síťové testy se v ní přeskakují; skutečné stažení z YouTube prošlo zvlášť. 15 testů hry a snímků prošlo až při opakování: tichý zvuk emulátoru vypadával a hra se tím sama pozastavila. Verzi 0.30.0 se při střídavém srovnání dělo totéž a v kódu hry se změnila jen podmínka, kterou se pokračuje po pauze. Nový test pauzy na konci selže na aplikaci bez opravy a s ní projde. Všech 60 map je na Androidu stejných jako na počítači.

## Co ověřené není

- **Na telefonu nic z 0.29.2 až 0.31.0 a nic poslechem.** Majitel hrál 0.29.1 na Samsungu S23 Ultra (24. 11.): včasná klepnutí hra často nebrala. Vydání J.2 na to odpovídá větší dotykovou plochou kolem noty; kam prsty opravdu dopadají, změřené není. Čitelnost a plynulost verze K při hraní na telefonu ještě čekají na ověření. Tlačítko sluchátek bylo vyzkoušeno jen přes mediální relaci emulátoru.
- Kalibrace se sluchátky přes Bluetooth a kabel (na emulátoru jen reproduktor).
- Hlídače hodin zvuku na emulátoru občas ukončí pokus, hlavně první hry po startu emulátoru nebo smazání dat a při velké zátěži počítače (kódy P5, V5); jestli se to stává na telefonu, není známo.
- Import odkazu z YouTube a hledání verze ze Spotify: síťové testy jsou volitelné a v bráně vydání neběží. Brána jen zkusí, jestli stahovač přečte YouTube (`scripts/check-youtube.sh`), a neúspěch napíše jako upozornění.
- Noty podle zpěvu mimo korpus: jak dobře síť slyší zpěv v jiných písničkách, je změřené jen křížově na patnácti (`docs/VOCALS.md`).

## Otevřené

- **Mapper:** cíle kapitol 4–7 LOOP.md jsou splněné, změněné nebo odložené se zapsaným důvodem (`docs/DECISIONS.md`). Vedoucí hlas (7.3) je hotový od vydání L; učitel dob (1.10) čeká na souhlas majitele s modelem.
- Snímky obrazovek bez emulátoru (9.2) potřebují knihovnu ke stažení. Co smazat v `.local/` (asi 8,5 GB): `.local/docs/LOCAL_CLEANUP.md`.
- **Čeká na rozhodnutí majitele:** posun dotyků z rady po hře platí pro všechny výstupy; jestli má být zvlášť pro každý, není rozhodnuto.
- Google Play, AAB a rozdělení na dvě verze jsou odložené, dokud majitel neřekne. Veřejná je APK na GitHubu a na garon.cz.
- Smyčka je ve stavu HOTOVO: další práce čeká na majitele (souhlas, telefon, plán pro zbylé nápady; shrnutí v `.local/docs/LOOP_STATE.md`).

## Kde co je

- Zadání: `docs/PRODUCT.md`; priority a postup smyčky: `.local/docs/LOOP.md`, její stav: `.local/docs/LOOP_STATE.md`.
- Rozhodnutí a změny požadavků: `docs/DECISIONS.md`; vydání: `docs/CHANGELOG.md`.
- Import z odkazu: `docs/LINK_IMPORT.md`; zdroje skladeb korpusu: `.local/docs/SONG_SOURCES.md`; podpis, záloha klíče a zveřejnění APK: `docs/SIGNING.md`.
- Historie do 0.19.1 a podklady předchozího agenta: `.local/docs/archive/`.
