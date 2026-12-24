# Import skladeb z odkazů

Implementace 20. listopadu 2026. Výsledky konkrétní APK jsou v `.local/docs/archive/STATUS-0.19.md` (do 0.19.1) a v `docs/CHANGELOG.md`; tento dokument sám nedokazuje funkčnost poskytovatele ani úspěšný Android běh.

Hratelný import je dokončený teprve po skutečném dekódování zvuku a uložení čtyř map. Odkaz, metadata ani pouhé stažení nejsou hratelná skladba.

## Schválený tok 0.19

Uživatel výslovně zvolil vestavěné jádro používané Sealem. Tím nahrazuje původní plán odděleného Sealu a starší omezení tohoto dokumentu pouze na YouTube reference.

1. V YouTube **Sdílet → PulseLane**, případně **＋ Hudba → Odkaz na YouTube**.
2. Lokální parser přijme jedno video a vytvoří kanonickou HTTPS URL. Sdílený text může obsahovat nadpis; více cílů se odmítá. Uživatelský text se nespouští jako shell příkaz.
3. Služba v popředí zařadí úlohu do fronty, ověří veřejné video a konečnou délku do 10 minut a stáhne zvuk do soukromé dočasné složky. Ze zvukových stop bere nejdřív AAC ve stereu, pak jakékoli stereo, teprve potom AAC a cokoli jiného, aby monofonní stopa nevyhrála jen kvůli kontejneru. Limit je 100 MiB; síťové čekání i celé stažení mají konečné lhůty.
4. `SongRepository` zkopíruje a skutečně dekóduje audio, vytvoří analýzu a všechny mapy. Až atomické uložení vytvoří položku knihovny. Opakovaný identický kanonický zvuk používá stávající položku.
5. Knihovna otevře dokončenou skladbu s výběrem obtížnosti a **Hrát**. Další hraní funguje offline.

Stažená písnička si pamatuje svůj kanonický odkaz. Když stejný odkaz přijde znovu (sdílením, vložením nebo výběrem verze), nic se nestahuje a knihovna otevře hotovou písničku s hláškou „Tahle skladba už v knihovně je“. Stejný zvuk z jiného videa pozná až otisk po stažení a zůstane jednou písničkou; její dokument se přitom nemění.

Když stažení selže, hláška podle chyby stahovače řekne příčinu a co zkusit: YouTube chce ověřit, že nejde o robota; video je omezené věkem, soukromé, jen pro členy či předplatitele, nedostupné v této zemi, zablokované kvůli autorským právům nebo odstraněné; jde o živé vysílání; YouTube odmítá další požadavky nebo stažení; v telefonu došlo místo; YouTube změnil stránku a pomůže až aktualizace aplikace; nebo nejde síť. Neznámá chyba dostane obecnou radu.

Služba pokračuje při přepnutí aplikace; průběh a zrušení nabízí v knihovně i v oznámení, pokud uživatel povolil oznámení Androidu. Fronta má nejvýše 20 položek. Zrušení zahrne aktivní práci i dosavadní čekající úlohy; nové sdílení po zrušení je nové zadání. Po ukončení procesu systémem se stahování samo neopakuje; při příštím startu aplikace oznámí přerušení a odstraní opuštěné staging složky. Dokončené skladby zůstanou.

## Jedna karta aplikace od 0.19.1

Knihovna ponechává `singleTop` a má `documentLaunchMode="never"`, takže požadavek odesílatele na nový dokument nevytváří další kartu PulseLane. Přijaté sdílení uvnitř cizí úlohy se předá do vlastní úlohy; kopíruje se celý Intent včetně ClipData a URI grantů. Nepoužívá se `singleTask` ani `CLEAR_TOP`, které by mohly ukončit GameActivity nad knihovnou. Vlastní samostatné starší duplikáty knihovny se uklidí; úlohy obsahující hru nebo cizí kořen se neodstraňují. Rozsah skutečného Android ověření patří do STATUS.

## Spotify a výběr verze

**Spotify → Sdílet → PulseLane**, případně **＋ Hudba → Skladba ze Spotify**, načte pouze veřejné HTML metadata skladby. Zkrácený odkaz smí přesměrovat jen mezi `spotify.link` a `open.spotify.com`; konečný cíl musí být jedna skladba. Žádný Spotify stream, preview, účet ani cookies se nepoužijí. Chybějící metadata mají ruční náhradu: uživatel doplní interpreta a název.

YouTube vyhledávání vrací nejvýše pět konečných videí do10min s názvem, kanálem a délkou. Každá verze ukáže malý náhled (320 × 180 z `i.ytimg.com`, stejné limity jako u obalu), který se načte až po zobrazení výsledků a s novým hledáním se zahodí. Nic se nestáhne ani nepřidá do knihovny, dokud uživatel výslovně nevybere nahrávku. Titulek není důkazem identity; originál/remix/live musí rozlišit uživatel. Vybrané video teprve projde úplným původním ověřením a importem. Veřejné stránky i vyhledávání mohou změnit formát nebo dostupnost; nejde o oficiální katalogovou integraci Spotify.

Když uživatel vybere verzi z vyhledávání podle názvu ze Spotify (pole hledání nezměnil), knihovna uloží název a interpreta ze Spotify místo titulku videa a karta písničky je ukáže tak, jak jsou. Po úpravě hledání může jít o jinou skladbu, proto se pak ponechá titulek videa.

## Souběh, obaly a úklid

Jeden pracovník připravuje další download, zatímco druhý dekóduje/analyzuje/mapuje předchozí skladbu. CPU fáze běží po jedné, FIFO pořadí zůstává. Připravená smí čekat nejvýše jedna skladba: maximálně dvě dočasná stažená audia po100MiB a jedna staging kopie při importu. Smíšená fronta nepřeskakuje lokální položky. Souběh nezaručuje rychlejší jediný import; skutečné naměřené intervaly a omezení benchmarku patří do STATUS.

Ověřená metadata se znovu používají při downloadu. Volitelný náhled smí pocházet pouze z HTTPS YouTube image hostu a z cesty stejného videoID. Síťový limit2MiB, časový limit10s, dekódované rozměry nejvýše4096px/16Mpix, normalizovanýJPEG nejvýše960px/512KiB. Obal z tagů vlastního souboru má stejné meze rozměrů a nejvýš 16 MiB dat; větší se přeskočí. Obal se publikuje atomicky se skladbou a funguje offline; chyba obrázku nezruší validní audio. Opakovaný zvuk může doplnit chybějící obal, ale nemění uložené audio, mapy ani rekordy.

Zrušení uzavře i přednačtený download; každý dočasný soubor vlastní konkrétní úloha. Smazání skladby odstraňuje audio, mapy, obal, související rekordy i diskovou/paměťovou cache náhledu. Pozdní čtenář nesmí cache znovu vytvořit pro již smazaný zdroj. Při dalším startu zůstává úklid opuštěných staging/download složek; runtime knihovny jsou sdílená součást aplikace, nikoli data smazané skladby.

## Vstupy a hranice

| Vstup | Chování |
| --- | --- |
| Systémový výběr audia | Lokální import, více souborů. |
| Sdílené audio `content://` | SEND/SEND_MULTIPLE, čtecí grant se předá službě. MIME ani přípona nedokazují dekódovatelnost. |
| YouTube watch, youtu.be, shorts, embed, live s video ID | Jedno veřejné konečné video. Časové/playlistové parametry se nepřenášejí; live adresa neznamená podporu živého streamu. |
| Playlist bez videa | Odmítnutí; žádné skryté hromadné stažení. |
| Spotify track / localized track / spotify:track / spotify.link | Veřejný název a interpret → nejvýše pět výsledků YouTube → výslovný výběr uživatele. Odkaz sám není audio ani položka knihovny. Bez Spotify API/SDK/přihlášení. |
| Jiný web, přímé HTTPS audio | Zatím odmítnutí. Budoucí zdroj vyžaduje vlastní ověření a limity. |

Stahování preferuje samostatné M4A, jinak podporovaný původní audio formát. Nevynucuje převod do MP3. Podporu AAC/Opus a dalších kontejnerů ověřují samostatné Android decoder/import/playback testy. Přihlášení, cookies, placená/soukromá videa, živé streamy a DRM nejsou součástí implementace. Nedostupnost nesmí vytvořit falešnou položku.

## Modul a poskytovatelé

Verze, hashe a licence jsou v `EMBEDDED_RUNTIME.md`. Program se spouští pevným launcherem se seznamem argumentů, nikoli shellem. Audio zůstává v zařízení. Modul je součástí APK; za běhu se nestahují aktualizace ani pluginy. Změna YouTube může vyžadovat nové APK.

Nejde o oficiální YouTube Data API ani licenci k celému katalogu. [Data API](https://developers.google.com/youtube/data/reference/rest/v3/videos) neposkytuje stažení audia a [pravidla API](https://developers.google.com/youtube/terms/developer-policies) omezují download/oddělení zvuku. Technická dostupnost externím jádrem sama nepředstavuje oprávnění k libovolné nahrávce.

Spotify SDK řídí aplikaci Spotify, nedodává PCM k mapování. Jeho [Developer Policy](https://developer.spotify.com/policy) omezuje hry, synchronizaci a analýzu; tato verze Spotify SDK ani API nepoužívá.

## Ověření

- Parser: domény, podvržená jména, credentials/porty, více odkazů, nejednoznačná ID; výstup nemá uživatelské přepínače.
- Android runtime: skutečně spustit Python, QuickJS a EJS, nestačí sestavení knihovny.
- Skutečný síťový download evidovat samostatně od offline testů. Neukládat podepsané stream URL ani cookies do reportů.
- Cold/warm sdílení, fronta, zrušení, opětovné sdílení a recreation nesmí ztrácet ani zdvojovat práci.
- AAC/M4A a Opus ověřit přes dekódování, známé časy, čtyři mapy a nativní přehrávání v tichém emulátoru.
- Stahovač stárne sám od sebe: YouTube mění ochranu během týdnů. `scripts/check-youtube.sh` za pár vteřin na počítači zjistí, jestli přibalená verze současnou ochranu ještě rozluští a jestli vyšla novější; `release-check.sh` výsledek vypíše při každém vydání.
- Selhání ani zrušení nesmějí poškodit existující knihovnu; protokoly přesně odlišují ověřené schopnosti od nepotvrzených.
