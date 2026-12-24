# Změny

Nejnovější vydání je nahoře. Písmena [A] až [O] jsou zkušební písničky, jejich názvy v repu nejsou. Každý zápis má nejvýš 15 řádků: co se změnilo, pro, proti, co zkusit na telefonu a co ověřené není. Historie verzí 0.1–0.19.1 je v `.local/docs/archive/STATUS-0.19.md` a `.local/docs/archive/DEVELOPMENT.md`.

## 0.31.1 (kód 48) — 24. 12. 2026

První vydání z jediného veřejného repa. Hra je stejná jako 0.31.0-dev, nic z ní nezmizelo.

- **Poslední APK je vždy na jednom místě:** [PulseLane.apk](https://github.com/Garon92/PulseLane/releases/latest/download/PulseLane.apk). Odtud ji bere i garon.cz.
- **Noty podle zpěvu** jsou zpátky. V první veřejné verzi 0.31.0 z téhož dne chyběly; kdo si ji stihl nainstalovat, ať písničky přidané v ní smaže a přidá znovu.
- **Nové ID aplikace** `cz.garon.pulselane`. Vedle starší verze s příponou „-dev“ se proto nainstaluje jako druhá appka. Písničky, noty a rekordy přeneseš takhle: ve staré appce v nastavení „Zálohovat knihovnu“, v nové „Obnovit ze zálohy“ a starou pak odinstaluj. Zálohu umí verze 0.29.0 a novější.
- **Neověřeno:** nic na skutečném telefonu ani poslechem. Na tichém emulátoru prošel import 15 písniček (mapy z Androidu = z počítače, 60 z 60) a zkoušky knihovny, sdílení a obrazovek (125 ze 131, 2 síťové se přeskakují; zbylé 4 spadly na zadrhnutém zvuku a časování při zátěži počítače 22–47). Sady zvuku a hry na téhle verzi neběžely, počítač byl vytížený. Kód aplikace je ale od 0.31.0-dev stejný až na název balíčku a komentáře a tam z nich prošlo 59 zkoušek ze 61.

## 0.31.0-dev (kód 47) — vydání L, 22. 12. 2026

Tři body, které vybral majitel: noty podle zpěvu, pauza těsně před koncem, import z YouTube.

- **Noty podle zpěvu:** aplikace slyší, kde se zpívá a kde začínají slabiky, a dává noty radši na ně než doprostřed drženého slova. Na Easy leží na slabice 77 % not ve zpěvu místo 68 %, na Normal 74 % místo 67 %. Písničky beze zpěvu se skoro nezměnily. Počítá to malá vlastní síť přímo v telefonu a nic neposílá ven (`docs/VOCALS.md`).
- **Pauza na posledním okamžiku hudby** už nenechá hru bez výsledků, poslední takty se přehrají znovu.
- **Import z YouTube:** nový stahovač, protože ten z října už na dnešní YouTube nestačil. U videí s prostorovým zvukem bere obyčejné stereo. Při každém vydání se teď ověří, že stahovač ještě funguje.
- **Mapy se změnily** (mapper `sung-phrases-v27`). Knihovna je po aktualizaci sama přepočítá a dosavadní rekordy zůstanou jako „rekord na předchozí mapě“.
- **Pro:** noty víc sedí na slova, hlavně na Easy a Normal. **Proti:** o něco míň not leží přesně na době (Easy 94 → 89 %), protože zpěv často nastupuje mimo ni. Easy a Normal jsou u písniček s hustým textem hustší ([C] na Easy asi o třetinu). Kde síť zpěv nepozná, může nota pořád padnout doprostřed slova. Rozbor skladby při importu trvá asi o sekundu déle (změřeno na emulátoru).
- **Na telefonu zkus** [C] a [G] na Easy nebo Normal, změnily se nejvíc. Pak pauzni těsně před koncem skladby a naimportuj něco z YouTube.
- **Neověřeno:** nic na telefonu ani poslechem. U jiných písniček než v korpusu může síť zpěv slyšet hůř.

## 0.30.0-dev (kód 46) — vydání K, 14. 12. 2026

- **Knihovna** má nové obaly a barevný přehled hustoty not. Změň obtížnost a hned uvidíš, kde přibude práce pro palce.
- **Ovládání** doplňuje ztišení ukázek, výběr klepnutím na sousední obal a tři tečky pro úpravu skladby. Lupa otevře seznam i s více než 80 skladbami. Klávesou Hledat vybereš první shodu.
- **Hra** má tmavé dráhy, tři odlišené druhy not, výraznou bílou čáru a dílky ukazující, kolik ještě chybí k násobiči. V pauze vidíš průběh fází, ve výsledcích barvy jednotlivých hodnocení.
- **Mapy, časování, přesnost a rekordy** zůstávají stejné. U skladeb bez obalu se čtyři ilustrace mohou opakovat.
- **Na telefonu zkus** v knihovně ztišit ukázky, pustit [L] na Hard a ve třetí fázi hru pozastavit. Po návratu zkus, jak snadno rozeznáš šipku od držení a jestli sedí zásah na bílé čáře. Na telefonu ani poslechem jsme tuto verzi neověřili.

## 0.29.5-dev (kód 45) — opravné vydání J.5

Dlouhá nota podle rozhodnutí majitele a deset oprav a vylepšení ovládání (30. 11.).

- **Dlouhá nota:** minutý začátek shodí sérii a násobič jen jednou; na konci noty už se neukáže „MISS“ nad prázdnou dráhou (pravidla skóre v6). Rekord podle starých pravidel platí, dokud ho nepřekonáš. Pauza těsně po konci dlouhé noty ji už nechce chytit znovu.
- **Sluchátka:** tlačítko přehrávání hru pozastaví a v pauze ji pustí dál, místo aby spustilo jinou hudbu. Po pauze se kalibrace bere podle výstupu, kam systém hudbu opravdu posílá (Android 13+). Tlačítka hlasitosti ovládají hudbu, i když zrovna nic nehraje.
- **Pauza:** v panelu je „Trénink fáze N“ té fáze, kde zrovna jsi. Pauza během načítání má funkční tlačítka. Pokračování v tichu po konci hudby jde hned, bez odpočtu.
- **Knihovna:** podržením obalu jde skladbu přejmenovat (název a interpret) nebo smazat. Knihovna pod hrou se po smazání skladby v jiném okně načte znovu. Obnova zálohy na jiném telefonu znovu změří zvuk skladeb.
- **Mapy beze změny** (mapper `mixed-support-v26`), rekordy zůstávají.
- **Pro:** férovější dlouhé noty, ovládání sluchátky, rychlejší trénink, čistší názvy skladeb.
- **Proti:** souhrn výsledků dál počítá u minuté dlouhé noty dvě chyby (začátek i konec, jako počítá oba konce u trefené). Pauza v posledních milisekundách hudby může dál nechat hru bez výsledků; je to vzácné a pauza z toho vede ven. Kam systém pošle tlačítko z Bluetooth sluchátek, ověřené není.
- **Zkusit na telefonu:** minout začátek dlouhé noty a hrát dál (série má pokračovat); tlačítko na sluchátkách během hry a v pauze; „Trénink fáze“ z pauzy; přejmenovat skladbu podržením obalu.
- **Neověřeno:** nic na telefonu. Na tichém emulátoru prošel import 15 písniček (mapy z Androidu = z počítače, 60 z 60, stejné jako v J.4) a sada vydání (183 testů, z toho 8 nových a 3 starší nově v sadě, 2 síťové se přeskakují); pauza s přehráním a záloha v nastavení napodruhé (zátěž počítače 2,3–7,7). Test zálohy čekal na souhrn obnovy krátce (obnovená skladba se teď nejdřív přeměří), po úpravě prošel napoprvé.

## 0.29.4-dev (kód 44) — opravné vydání J.4

Revize celé aplikace na pokyn majitele (30. 11.): deset nálezů, devět opravených, jeden čeká na rozhodnutí (viz Proti).

- **Zadrhnutí zvuku:** zadrhnutí v úvodním odpočtu a pak pauza v dalším odpočtu aplikaci shodily. Zadrhnutí ve chvíli, kdy se pauza teprve ukládala (třeba při odpojení sluchátek), pokus ukončilo (P6/P7); teď se hra jen pozastaví. Sledovací režim po zadrhnutí nabídne nové sledování od začátku, ne „Pokračovat“.
- **Trénink fáze** nabídnou i výsledky dohrané skladby s chybami („Trénink fáze 3 · nejvíc chyb“), protože přísný režim je od J.2 vypnutý. Po neúspěchu nabídne fázi minuté noty (dřív občas následující). V tréninku kroužek a pauza ukazují skutečnou fázi písničky („3 z 5“, ne „1 z 1“).
- **Posun dotyků:** tlačítko na výsledcích se jmenuje podle toho, co mění („Nastavit posun dotyků na 30 ms“); v nastavení je hodnota vidět a jde vynulovat.
- **Záloha:** obnova nepřidá znovu skladbu, kterou telefon už má (stejný zvuk, nově naimportovaný); nepovedená záloha smaže svůj nedokončený soubor a řekne, jestli se to povedlo.
- **Česky:** místo anglických hlášek (plné úložiště, soubor, který není zvuk, poškozená záloha) české; import píše „Připraveny 3 skladby“ a skladby, které už v knihovně byly, nepočítá jako nové; hledání najde skladbu i podle jména, které ukazuje obal.
- **„Další skladba“** během importu přepne na další skladbu (dřív se pokyn ztratil a provedl se při jiném návratu); rekord se obnoví u zahrané skladby.
- **Mapy beze změny** (mapper `mixed-support-v26`), rekordy zůstávají.
- **Pro:** zadrhnutí zvuku ztratí méně pokusů, trénink je vidět i bez přísného režimu, posun dotyků jde vrátit, obnova nedělá dvojníky.
- **Proti:** minutá dlouhá nota dál shodí sérii a násobič dvakrát (u hlavy i na konci) a na konci ukáže „MISS“ nad prázdnou dráhou: oprava mění pravidla skóre a skryla by dosavadní rekordy, čeká na rozhodnutí. Posun dotyků platí pro všechny výstupy, i když rada vznikla na jednom.
- **Zkusit na telefonu:** dohrát skladbu s pár chybami a zkusit „Trénink fáze“; během hry odpojit sluchátka a pokračovat; v nastavení podívat se na posun dotyků; obnovu ze zálohy po novém importu téže písničky.
- **Neověřeno:** nic na telefonu. Na tichém emulátoru prošel import 15 písniček (mapy z Androidu = z počítače, 60 z 60, stejné jako v J.3) a sada vydání (172 testů, z toho 12 nových, 2 síťové se přeskakují); testy pauzy s přehráním, panelu pauzy a tréninku fáze napodruhé, snímky obrazovek v bráně dvakrát ne (časování při zátěži počítače 11,5), po zklidnění napoprvé (zátěž počítače 8,5–13,6).

## 0.29.3-dev (kód 43) — opravné vydání J.3

Opravy čtyř nálezů druhé revize kódu (jiný agent, jen čtení); všechny čtyři se potvrdily.

- **Písnička se šipkou nedošla k výsledkům:** když systém vzal prst rozjeté šipce až po konci jejího časového okna (odmítnutá dlaň, systémové gesto), šipka zůstala navždy nevyhodnocená a hra po konci písničky stála. Teď taková šipka skončí jako minutá a písnička dojde k výsledkům.
- **Zadrhnutí zvuku při klepání ukončilo pokus:** obnovitelné zadrhnutí má hru jen pozastavit (od vydání G), ale klepnutí, které v tu chvíli čekalo na vyhodnocení nebo přišlo těsně po zadrhnutí, pokus ukončilo jako „Pokus přerušen“ (kód V4 nebo V5). Teď se takové klepnutí zahodí a hra se pozastaví s možností pokračovat.
- **Záloha mohla přijít o rekordy:** rekordy se kopírovaly až po písničkách. Převod map, který doběhl mezi tím, přesunul rekordy písničky do její složky, a záloha ji pak obsahovala bez rekordů i bez „rekordu na předchozí mapě“, přitom ohlásila úspěch. Rekordy se teď kopírují ve stejném zámku jako písničky.
- **Zbytky po nedokončené obnově:** obnova ze zálohy ukončená s aplikací nechávala v úložišti skryté složky velké jako písnička. Knihovna je při načtení uklidí.
- **Brána vydání:** spadlý nebo prázdný běh testů na emulátoru se počítal jako úspěch; teď je to selhání celé třídy testů. Syntetická sada zastaví vydání, když se její tabulka změní bez nové verze analýzy nebo mapperu.
- **Mapy beze změny** (mapper `mixed-support-v26`), rekordy zůstávají.
- **Pro:** hra se nezasekne po zrušeném dotyku šipky; obnovitelné zadrhnutí zvuku pokus neukončí ani při klepání; záloha drží písničky a rekordy pohromadě.
- **Proti:** dotyk, který čeká na hodiny zvuku déle než 250 ms (kód V3), pokus ukončí dál; práh pro „zhoršení“ syntetické sady při záměrné změně mapperu není, posuzuje se ručně.
- **Zkusit na telefonu:** dohrát písničku se šipkami na Hard nebo Extreme (i když se při šipce dotkne displeje dlaň); pauzu a návrat; zálohu do Stažených a obnovu po smazání jedné písničky.
- **Neověřeno:** nic na telefonu. Na tichém emulátoru prošel import 15 písniček (mapy z Androidu = z počítače, 60 z 60, stejné jako v J.2) a sada vydání (160 testů, z toho 3 nové, 2 síťové se přeskakují); testy pauzy s přehráním a snímků obrazovek napodruhé. Každý ze tří nových testů bez své opravy selže; test k zadrhnutí zvuku tím chybu předvedl na emulátoru.

## 0.29.2-dev (kód 42) — opravné vydání J.2

První zpráva majitele z telefonu (S23 Ultra, 24. 11.): klepnutí, která pocitově seděla, hra často nevzala, hlavně v rychlosti.

- **Dotyk kolem noty:** mimo pás u světelné čáry hra dřív brala jen dlaždici přímo pod prstem, s rezervou půl milimetru při každé rychlosti. Dlaždice je na S23 Ultra vysoká 24 mm; při nejvyšší rychlosti pod prstem proletí za 140 ms, na Easy za víc než 400 ms. Teď klepnutí vezme i dlaždice, které k prstu chybí nejvýš 50 ms cesty: při nejvyšší rychlosti asi 9 mm, na Easy 3 mm.
- **Příklad (Extreme, poslední fáze, palec 10 mm pod čarou):** dřív se počítalo klepnutí od 10 ms před notou do 120 ms po ní, teď od 60 ms před do 160 ms po. V pásu do 6 mm od čáry platí dál celých ±160 ms.
- **Prázdná dráha trefou není:** klepnutí dál od každé dlaždice je dál „MIMO“. Dlaždice pod prstem má přednost před dlaždicí vedle prstu a klepnutí vedle dlaždice mimo její časové okno ji nesebere.
- **Poloha not pro dotyk** se bere z okamžiku dotyku, ne z posledního vykresleného snímku (při nejvyšší rychlosti dělá 20 ms skoro 4 mm).
- **Přísný režim je ve výchozím stavu vypnutý:** minutá nota ani klepnutí do prázdné dráhy pokus neukončí, dokud to nezapneš v nastavení. Kdo přepínač už použil, tomu zůstává jeho volba.
- **Mapy beze změny** (mapper `mixed-support-v26`), rekordy zůstávají a po aktualizaci se nic nepřepočítává.
- **Pro:** podle modelu (palec dopadá 5 mm pod čáru s rozptylem 4 mm, klepnutí o 30 ms dřív s rozptylem 30 ms) se na Extreme v poslední fázi počítalo 73 % klepnutí, teď 95 %; s palcem přesně na čáře 95 % a teď 99 %.
- **Proti:** klepnutí hluboko pod dlaždici se dál počítá jen opožděné: přesně včasné klepnutí platí při nejvyšší rychlosti asi do 22 mm pod čarou (dřív do 13 mm), na Easy do 16 mm; kdo má palce níž, musí mířit výš. Pás u čáry dál bere podle času, i když tam dlaždice ještě nedorazila.
- **Zkusit na telefonu:** Hard nebo Extreme, písnička s rychlou poslední fází: klepat jako dosud a sledovat, kolik zbylo „MIMO“; schválně klepnout do dráhy daleko od dlaždice (má být „MIMO“); nechat minout notu (pokus má pokračovat).
- **Neověřeno:** nic na telefonu; kam prsty opravdu dopadají, změřené není, čísla jsou z pravidel hry přepočtených na rozměry S23 Ultra. Na tichém emulátoru prošel import 15 písniček (mapy z Androidu = z počítače, 60 z 60, stejné jako v J.1) a sada vydání (157 testů, z toho 4 nové, 2 síťové se přeskakují); testy kalibrace, pauzy s přehráním a tréninku fáze napodruhé (zátěž počítače 5,5–7,2). Každý ze tří testů nového pravidla dotyku bez své části pravidla selže.

## 0.29.1-dev (kód 41) — opravné vydání J.1

Opravy z revize kódu změněného od 0.19.1. Z deseti nálezů je osm opravených, jeden byl planý poplach a jeden zůstává, jak je (viz Proti).

- **Písnička nedošla k výsledkům:** když posun zvuku výstupu a posun dotyku dohromady přesáhly asi 260 ms (třeba sluchátka přes Bluetooth s 230 ms a rada po hře +40 ms), hodiny po konci písničky doběhly dřív, než mohl pokus skončit, a hra zůstala stát bez výsledků. Dojezd se teď řídí největším nastaveným posunem; do 250 ms je půl sekundy jako dřív.
- **Hra mohla po pokusu zamrznout:** převod map na pozadí čeká, až hra zmizí z obrazovky, a držel přitom zámek, o který se dělilo víc skladeb. Když ho potřebovala i hraná skladba, neuložil se výsledek a Zpět na výsledcích nereagovalo. Každá skladba má teď vlastní zámek a hra ho k ukládání nepotřebuje.
- **Hudba zůstala ztlumená:** když ji ztišil krátký zvuk jiné aplikace a hra se mezitím pozastavila, hrála dál na čtvrtinu hlasitosti. Ztlumení teď končí i pauzou.
- **Posun dotyku a výběr noty:** nota u světelné čáry se k dotyku vybírá podle stejného času, podle kterého se hodnotí. Dřív mohlo včasné klepnutí s nenulovým posunem dotyku skončit jako „mimo“ a v rychlé dvojici vzít druhou notu místo první.
- **Import z odkazu:** když se známá skladba smaže dřív, než na její odkaz ve frontě dojde řada, import to řekne; dřív ohlásil, že skladba v knihovně je.
- **Záloha:** obnova odmítne soubor s položkou větší, než může být soubor této aplikace (manifest 64 kB, rekord 256 kB, soubor skladby 100 MB).
- **Drobnosti:** po sledování mapy se nenavrhuje kalibrace; tři texty jsou v `strings.xml`.
- **Mapy beze změny** (mapper `mixed-support-v26`), rekordy zůstávají a po aktualizaci se nic nepřepočítává.
- **Pro:** hra se nezasekne na konci písničky ani po pokusu; přijatá rada ke kalibraci už nezužuje okno pro trefu.
- **Proti:** import a převod map dál čekají po celou dobu, co je hra na obrazovce, i na výsledcích a v pauze. Pustit je tam by zatížilo telefon při návratu z pauzy (hudba se rozjede za 120 ms) a při ukázce na výsledcích; čekání končí nejpozději zhasnutím displeje.
- **Zkusit na telefonu:** se sluchátky přes Bluetooth nastavit velký posun zvuku, přijmout radu po hře a dohrát písničku do výsledků; nechat během hry přijít oznámení, pozastavit, pokračovat a poslechnout hlasitost; po přijaté radě zahrát rychlé dvojice na Extreme.
- **Neověřeno:** nic na telefonu ani poslechem. Na tichém emulátoru prošel import 15 písniček (mapy z Androidu = z počítače, 60 z 60, stejné jako ve vydání J) a sada vydání (153 testů, z toho 10 nových, 2 síťové se přeskakují). Test kalibrace v bráně při zátěži počítače 6,6–8,3 dvakrát neprošel a prošel až samostatně při 4,6; testy pauzy s přehráním a oznamovací lišty napodruhé. Každý z osmi testů k opravám bez své opravy selže.

## 0.29.0-dev (kód 40) — vydání J

- **Trénink fáze:** když pokus skončí neúspěchem, výsledky nabídnou „Trénink fáze N“. Hraje se jen ta fáze se třemi sekundami hudby na rozjezd, minutí trénink neukončí a nic se neukládá.
- **Hledání v knihovně:** lupa vedle šipek pod obaly otevře seznam skladeb; psaním se zužuje podle názvu nebo interpreta, háčky a čárky psát nemusíš, klepnutí skladbu vybere.
- **Záloha knihovny:** v nastavení „Zálohovat knihovnu“ uloží písničky, mapy a rekordy do jednoho souboru (třeba do Stažených nebo na Disk), „Obnovit ze zálohy“ z něj doplní, co chybí, a nic nepřepíše.
- **Mapy beze změny** (mapper `mixed-support-v26`), rekordy zůstávají.
- **Pro:** písničky a rekordy přežijí výměnu telefonu nebo přeinstalaci; místo neúspěchu jde procvičit bez hraní celé písničky.
- **Proti:** záloha s mnoha písničkami je velký soubor (zvuk se ukládá celý); „pokračovat bez rekordu“ po neúspěchu není (DECISIONS).
- **Zkusit na telefonu:** zálohu do Stažených a obnovu po smazání jedné písničky; trénink fáze po neúspěchu na Extreme; hledání bez diakritiky.
- **Neověřeno:** nic na telefonu ani poslechem, systémový výběr souboru pro zálohu jen na telefonu. Na tichém emulátoru prošel import 15 písniček (mapy z Androidu = z počítače, 60 z 60) a celá sada vydání; testy pauzy s přehráním, průběhu hry, hry během importu a snímků obrazovky napodruhé (zátěž počítače 5–8).

## 0.28.0-dev (kód 39) — vydání I

- **Sledovací režim:** v knihovně vedle „Hrát“ je tlačítko s okem. Hra pak vybranou mapu zahraje sama dvěma palci, každou notu přesně v čase, takže mapu jde posoudit bez hraní. Nic se neukládá a výsledky to napíšou; tvoje dotyky během sledování nic nedělají, pauza vede na nové sledování od začátku.
- **Otočení obrazovky:** výsledky a panel pauzy se po otočení telefonu nebo změně velikosti okna postaví pro nový tvar. Dřív zůstalo staré rozvržení (na výsledcích malý disk a stísněná tlačítka). Řádek rekordu a nejdelší pokus zůstanou, body se znovu nepočítají.
- **Mapy beze změny** (mapper `mixed-support-v26`), rekordy zůstávají.
- **Pro:** mapy jde posuzovat sledováním; všech 60 map korpusu odehrají podle pravidel hry dva palce celé, každý bod PERFECT+.
- **Proti:** sledování nejde přetočit ani po pauze pokračovat, jen začít znovu.
- **Zkusit na telefonu:** oko u [J] na Extreme a [F] na Hard (sedí noty na hudbu?), otočit telefon během hry a pak na výsledcích.
- **Neověřeno:** nic na telefonu ani poslechem. Na tichém emulátoru prošel import 15 písniček (mapy z Androidu = z počítače, 60 z 60) a sada vydání; test snímků obrazovky ale v bráně při zátěži počítače 6–6,7 dvakrát neprošel (zadrhnutý zvuk, jednou minutý ťuk) a prošel až samostatně při 4,2–5,4, testy pauzy s přehráním a kalibrace napodruhé.

## 0.27.0-dev (kód 38) — vydání H

- **Nové mapy Extreme** (mapper `mixed-support-v26`, analýza beze změny). Po aktualizaci se mapy jednou připraví znovu; starý rekord zůstane jako „Rekord na předchozí mapě“, i u Easy, Normal a Hard, které mají stejné noty jako 0.26.0.
- **Extreme hraje víc tam, kde hudba víc nabízí:** v hlasitějších frázích bere basu i melodii zároveň (o 0,9 % not víc v 10 z 15 písniček).
- **Kalibrace podle výstupu:** posuvník v nastavení si posun pamatuje zvlášť pro reproduktor, sluchátka s kabelem, USB a každé Bluetooth zařízení; „Nastavit kalibraci“ po hře mění společný posun dotyku. Noty se kreslí jen s posunem zvuku, hodnotí s oběma.
- **Jednotný vzhled:** barvy, velikosti písma a texty jsou na jednom místě; na pohled se nic nemění.
- **Pro:** úseky přes 8 s, kde Hard a Extreme hrají stejně, 9,0 → 7,4 % času.
- **Proti:** na Extreme se 232 not přesunulo na jinou dráhu a [F] má 74 nových not; rekordy všech obtížností začínají znovu.
- **Zkusit na telefonu:** kalibraci se sluchátky přes Bluetooth a pak s reproduktorem (každý výstup si má nechat svůj posun), [F] a [O] na Extreme.
- **Neověřeno:** nic na telefonu ani poslechem; kalibrace jen s reproduktorem emulátoru, Bluetooth a kabel ne. Na tichém emulátoru prošel import 15 písniček (mapy z Androidu = z počítače, 60 z 60) a sada vydání; testy pauzy s převíjením při velké zátěži počítače občas pokus ukončí (kód P5), každý prošel aspoň jednou. Hlavní čísla nezávisle přeměřena.

## 0.26.0-dev (kód 37) — vydání G

- **Nové mapy** (mapper `tempo-figures-v25`, analýza `onset-analysis-v30-hits-under-tones`). Po aktualizaci se každá písnička jednou připraví znovu ze zvuku; starý rekord zůstane jako „Rekord na předchozí mapě“.
- **Stálejší noty:** každý nástup se datuje stejně (dřív dvojím způsobem podle toho, jestli ho potvrdil úder nástroje). Vratkých nástupů, které drobný posun zvuku přesune, je 12 % místo 18 % a časy not map se po takovém posunu shodují z 0,77–0,79 místo 0,62–0,66.
- **Přesnější načasování:** dlouhý měkký náběh (smyčce, dechy) se datuje dřív, hlavní nástupy jsou proti ručně označeným v mediánu +3,8 ms pozdě místo +6,4 ms; úder virblu pod znějícím tónem se už nepřesune na začátek tónu.
- **Figury podle tempa:** běh půldob je rytmická figura v každém tempu, Hard a Extreme berou basu a melodii hustěji, takže hrají méně často stejně jako lehčí obtížnost.
- **Zadrhnutí zvuku** (podtečení, skok hodin přehrávání) už pokus neukončí: hra se zastaví jako při pauze („Zvuk se zadrhl. Pokus pokračuje po odpočtu.“) a po „Pokračovat“ ho dohraje.
- **Pro:** úseky přes 8 s, kde sousední obtížnosti hrají stejně, 9,6 / 9,2 / 10,3 → 7,9 / 8,3 / 9,0 % času; šipky častěji na době (Extreme 40 → 53 %); o 1–5 % víc not.
- **Proti:** mapy se změnily víc než obvykle, na stejném místě a dráze zůstala asi polovina not; opakované motivy drží stejné dráhy o 0,5–2 body méně; po dvojhmatu častěji rychle přijde další nota; na Hard o 0,9 s víc slyšitelných míst bez not.
- **Zkusit na telefonu:** [B] na Normal (o 17 % víc not, nejhustší Normal), [A] na Hard (skoro dvakrát víc držení), a jestli se objeví „Zvuk se zadrhl“ a pokus pak opravdu pokračuje.
- **Neověřeno:** nic na telefonu ani poslechem. Na tichém emulátoru prošel import 15 písniček (mapy z Androidu = z počítače, 60 z 60) a sada vydání; testy pauzy ale při vytíženém počítači občas pokus ukončí, protože pauza nebo dotyk nedostane čas zvuku včas (kódy P5 a V5, stejně jako u F), takže každý prošel aspoň jednou, ne v každém běhu. Hlavní čísla nezávisle přeměřena.

## 0.25.0-dev (kód 36) — vydání F

- **Nové mapy** (mapper `fill-span-v24`, analýza `onset-analysis-v26-track-level`). Po aktualizaci se každá písnička jednou připraví znovu ze zvuku; starý rekord zůstane jako „Rekord na předchozí mapě“.
- **Hlasitost souboru nerozhoduje:** tišeji nahraná písnička dostane stejné noty jako hlasitá (shoda map při poloviční a čtvrtinové hlasitosti 1,00, dřív 0,95–0,98).
- **Výplň jen uvnitř hudby:** basa a melodie doplňují noty jen mezi prvním a posledním hlavním úderem písničky, ne do předehry a doznívání.
- **Přesnější doplněné noty:** noty přidané do děr a pauz se taky dorovnají k době (mimo dobu o 1–25 ms zbývá nejvýš 0,6 % not, dřív až 2 %).
- **Import:** výběr verze ukáže u každého videa náhled, kanál a délku; stejný odkaz se podruhé nestahuje, rovnou se otevře písnička z knihovny; stahování dává přednost stereu; obal uložený v souboru má stejný limit velikosti jako stažený.
- **Pro:** nejdelší místo bez not uvnitř písničky 4,3 → 3,8 s; na Hard a Extreme o 4–5 s méně slyšitelných děr; po dlouhé pauze přijde nota na dobu (Normal až Extreme vždy, dřív 60–67 %).
- **Proti:** nejvíc se změnily dvě nejtišeji nahrané písničky, [F] (na Extreme +9 % not) a [G]; Easy a Normal hrají o něco častěji stejně (úseky přes 8 s 8,5 → 9,6 % času); Normal o něco méně houstne s postupem písničky.
- **Zkusit na telefonu:** [F] na Hard a Extreme, [G] na Easy a Extreme, sdílení stejného odkazu podruhé (otevře se hotová písnička), výběr verze přes Spotify (náhledy a kanály).
- **Neověřeno:** nic na telefonu ani poslechem. Na tichém emulátoru prošel import 15 písniček (mapy z Androidu = z počítače, 60 z 60) a sada vydání; počítač byl vytížený jinou aplikací, takže část testů prošla až při opakování a test pauzy a hudby v menu až při srovnání s vydáním E. Hlavní čísla nezávisle přeměřena.

## 0.24.0-dev (kód 35) — vydání E

- **Nové mapy** (mapper `metric-levels-v23`). Po aktualizaci se každá písnička jednou připraví znovu ze zvuku; starý rekord zůstane jako „Rekord na předchozí mapě“.
- **Obtížnosti jako vrstvy hudby:** každá těžší obtížnost hraje všechny noty lehčí a přidá svoje (dřív 1–5 % not lehčí v těžší chybělo). Noty se nevybírají losem, ale podle místa v taktu: Easy hlavně doby, Normal i osminy a opakované synkopy, Hard i šestnáctiny, Extreme navíc ozdoby a předrážky tam, kde hudba sílí.
- **Hard a Extreme se víc liší:** úseky přes 8 s, kde hrají úplně stejně, klesly z 22 na 10 % hracího času.
- **Mírnější hustý začátek:** každá fáze má cílovou hustotu podle vzorové hry; hustý úvod dostane strop, řídká písnička zůstane řídká.
- **Stabilnější mapy:** drobný šum nebo změna hlasitosti už skoro nemění, které noty padnou.
- **Import:** písnička vybraná přes Spotify se v knihovně jmenuje podle Spotify; nepovedené stažení z YouTube řekne příčinu (ověření robota, věk, soukromé video, jiná země…) a co zkusit.
- **Pro:** obtížnosti na sebe navazují a Extreme má víc ozdob (+4 % not).
- **Proti:** Easy má o 3 % not méně a o 1,4 s víc míst bez not; Normal a Hard jsou si v klidných pasážích podobnější (stejné úseky 7,5 → 11,5 %); Extreme má o 16 % méně šipek.
- **Zkusit na telefonu:** [J] na Hard a pak na Extreme (ozdoby navíc), [N] na Easy (mírnější úvod), sdílení písničky ze Spotify (název v knihovně), stažení videa s omezeným přístupem (srozumitelná hláška).
- **Neověřeno:** nic na telefonu ani poslechem; mapy podle zpěvu čekají na rozhodnutí o modelu (Blokátory v `.local/docs/LOOP_STATE.md`). Na tichém emulátoru prošel import 15 písniček (mapy z Androidu = z počítače, 60 z 60) a sada vydání; test pauzy prošel až napodruhé, protože hlídač hodin na emulátoru pokus občas přeruší. Hlavní čísla nezávisle přeměřena.

## 0.23.0-dev (kód 34) — vydání D

- **Nové mapy** (mapper `music-lanes-v22`). Po aktualizaci se každá písnička jednou připraví znovu ze zvuku; starý rekord zůstane jako „Rekord na předchozí mapě“.
- **Gesta podle hudby:** držení jen na skutečně drženém tónu a tak dlouho, jak zní (až 3,6 s); šipka na konci fráze, glissanda nebo osamoceného akcentu, nahoru při stoupající melodii, jinak dolů (vodorovné zmizely); dvojhmat na nejsilnějším akcentu na době, nejraději kde zní basa s výškami.
- **Dráhy podle hudby:** kopák na jedné straně, virbl na druhé (po čtyřech taktech se prohodí), hi-haty středem, melodie se posouvá s výškou tónu. Jeden plánovač hlídá palce, vyváženost drah, refrény a držení. Drobná změna zvuku už dráhy nepřehází (stejné 95–100 % místo třetiny).
- **Obrazovky:** barvy až pod stavový řádek, kreslené ikony, smazání dlouhým podržením obalu, nastavení ve stylu importu, sousední obaly v karuselu a švih přes víc písniček, tlačítka aspoň 48 dp, horní lišta hry s kroužkem fáze a záře série.
- **Import:** oznámení už neukončí rozehranou hru, název s tečkou (Mr.Brightside) neblokuje sdílený odkaz, tlačítko Vložit ze schránky.
- **Pro:** gesta a dráhy dávají hudební smysl a dají se naučit; rychlé noty v téže dráze skoro zmizely (Extreme 11,8 → 0,6 %).
- **Proti:** na Hard a Extreme o 6–7 % méně not a asi o polovinu méně dvojhmatů a držení; na Easy o 2 s víc míst bez not.
- **Zkusit na telefonu:** [L] na Hard (držení na dlouhých tónech, dvojhmaty v refrénu), [J] na Extreme (kopák a virbl po stranách), švih karuselem, smazání zkušební písničky podržením, oznámení importu během hry, kalibrace po pár hrách.
- **Neověřeno:** nic na telefonu ani poslechem, ani 120 Hz a prahy švihu. Na tichém emulátoru prošel import 15 písniček (mapy z Androidu = z počítače, 60 z 60) a sada vydání; test pauzy napodruhé kvůli hlídači hodin, který na emulátoru přerušuje pokus i při menší zátěži. Hlavní čísla nezávisle přeměřena.

## 0.22.0-dev (kód 33) — vydání C

- **Nové mapy** (mapper `part-stages-v21`). Po aktualizaci se každá písnička jednou připraví znovu ze zvuku; starý rekord zůstane jako „Rekord na předchozí mapě“.
- **Fáze podle stavby písničky:** analýza najde první dobu taktu a části písničky (sloka, refrén…). Pět fází začíná na hranicích částí, vždy na první době taktu (dřív zhruba třetina hranic, teď všechny).
- **Refrén poznáš:** opakovaná část hraje stejné noty ve stejných drahách jako poprvé a každé další opakování přidá jeden krok (dvojhmaty na první době, šipka na konci fráze, předrážky, zrcadlené dráhy).
- **Hustota podle hudby:** not přibývá tam, kde hudba hraje víc, ne podle toho, jak daleko v písničce jsi; začátek zůstává mírnější.
- **Pauzy a díry:** pauzy patří na konce frází a po dlouhé pauze přijde silná nota na době. Slyšitelné úseky bez not Easy / Normal / Hard / Extreme 104 / 43 / 27 / 26 → 42 / 19 / 17 / 17 s; klidný konec písničky zůstává klidný.
- **Hra:** dotyk hned rozsvítí dráhu a jemně cvakne (vibraci řídí systémové nastavení), hodnocení je nad drahou jako průhledný text, u dvojhmatu obě, a minutá nota označí zásahovou čáru.
- **Knihovna a výsledky:** hvězdy a medaile u každé obtížnosti na kartě písničky; po neúspěchu kam ses dostal a nejdál zatím, po dohrání kolik chybí do další hvězdy a „Další skladba“. Import ukazuje kroky a jde zrušit, během něj jde listovat i hrát.
- **Pro:** refrény se dají naučit, mapa víc sleduje hudbu a méně míst hraje bez not.
- **Proti:** mapy jsou zase jiné, not o 1–4 % víc; Easy a Normal mají o něco víc stejných úseků ≥ 8 s (8,5 → 11,4 %); na Extreme zůstává 16,7 s děr (cíl 15,5 s).
- **Zkusit na telefonu:** [L] na Normal (refrén podruhé stejně, potom bohatší), [A] na Easy (pauzy na koncích frází), cokoli na Extreme s dvojhmaty (obě hodnocení, síla cvaknutí, čitelnost). Během importu písničky si zahrát jinou.
- **Neověřeno:** nic na telefonu ani poslechem. Na tichém emulátoru prošel import všech 15 písniček, mapy z Androidu jsou stejné jako z počítače (60 z 60), sada vydání (test pauzy napodruhé kvůli hlídači hodin) a fáze 2, 3 a 8; hlavní čísla nezávisle přeměřena.

## 0.21.0-dev (kód 32) — vydání B

- **Nové mapy** (mapper `content-seeds-v20`). Po aktualizaci se každá písnička jednou připraví znovu ze zvuku; starý rekord zůstane jako „Rekord na předchozí mapě“.
- **Přesnější časy not:** proti ručním anotacím zpoždění +9,7 → +6,4 ms, po malém posunu zvuku shoda nástupů 0,58 → 0,74. Noty do 25 ms od dílku jisté doby leží přesně na něm (na Extreme 30 % časů not, v průměru posun o 7 ms) a off-beaty tam, kde je písnička skutečně hraje.
- **Tempo a doby:** doby se sledují celou písničkou. [J] má 103 místo 206 BPM, [H] 68,5; jistou dobu má 15 z 15 písniček (dřív 10). Držení končí na dobách písničky místo na rastru 120 BPM.
- **Méně prázdných míst:** slyšitelné úseky bez not Easy / Normal / Hard / Extreme 123 / 67 / 39 / 39 → 108 / 44 / 26 / 26 s, not o 0,2–0,9 % víc.
- **Drobné vady:** tremolo a vibrato ±30 centů na drženém tónu už nedělají noty, nedosažitelná nota už neshodí celou písničku, návrh kalibrace počítá jen z her na nových mapách.
- **Pro:** rytmus by měl sedět přesněji a víc na doby; na Normal až Extreme je slyšitelných míst bez not o třetinu méně, na Easy o osminu.
- **Proti:** mapy jsou skoro celé jiné (stejné časy not jen 13–23 %), takže zažité písničky se hrají jinak; o něco víc úseků ≥ 8 s se stejnými notami na Normal a Hard (8,5 → 9,8 %).
- **Zkusit na telefonu:** po pár hrách přijmout návrh kalibrace na výsledcích (noty jsou asi o 6–10 ms dřív). [J] na Normal (tempo 103), [A] na Extreme (off-beaty na dobách), [F] na Easy celý. Uprostřed jednou pauza; kdyby se objevil „Pokus přerušen“, poslat diagnostiku a kód.
- **Nesplněné cíle fáze 4:** anotovaná sada 64,7 % (cíl 68), zpoždění +6,4 ms (cíl ±3), shoda po posunu 0,74 (cíl 0,85), vratké nástupy 18 % (cíl 10).
- **Neověřeno:** nic na telefonu ani poslechem. Na tichém emulátoru prošel import všech 15 písniček, mapy z Androidu jsou stejné jako z počítače (60 z 60), sada vydání (test pauzy až napočtvrté kvůli hlídači hodin) a fáze 2 a 3; hlavní čísla nezávisle přeměřena.

## 0.20.0-dev (kód 31) — vydání A

- **Mapy se nemění** (`expressive-tiers-v19`), rekordy zůstanou. Knihovna se po spuštění ukáže hned a písničky, které je potřeba převést, se připraví na pozadí („Připravuji skladbu ke hraní…“). Poškozená mapa se vyrobí znovu ze zvuku místo toho, aby písnička zmizela. Při příští změně mapperu se mapy přepočítají z uložené analýzy bez dekódování a starý rekord zůstane jako „Rekord na předchozí mapě“.
- **Hra:** celá obrazovka s pevnými drahami, gesto Zpět u okrajů drah vypnuté, orientace zamčená od odpočtu po výsledky. Dotyk mimo dráhy a třetí prst se nepočítají, dotyk těsně u hranice drah vezme hratelnou notu a dotyk zrušený systémem nic nezkazí.
- **Zvuk:** větší zásobník (asi 500 ms) a čtení dopředu. Krátký zvuk jiné aplikace hudbu jen ztlumí a nově připojená sluchátka nebo Bluetooth hru pozastaví.
- **Nové:** přerušený pokus ukáže kód (např. Z1, P5) a čísla zvuku a tlačítko „Poslat diagnostiku“. Výsledky po aspoň 24 klepnutích navrhnou kalibraci („Hraješ průměrně o N ms později“) a odkaz „Tohle místo nesedí“ zapíše místo v mapě a další klepnutí poznámky pošle.
- **Pro:** méně nečekaných konců pokusu kvůli dotykům a systémovým gestům, rychlejší start knihovny a kalibrace bez hádání.
- **Proti:** návrat po přetočení může být na Androidu 11 a starším o něco delší. Na emulátoru při velké zátěži počítače občas přeruší pokus hlídač hodin (Z1, P5), na telefonu to ověřené není.
- **Zkusit na telefonu:** [J] na Extreme a [F] na Normal celé; uprostřed jednou pauza, „Tohle místo nesedí“ a pokračovat; během hry připojit a odpojit sluchátka; na výsledcích přijmout návrh kalibrace. Kdyby se objevil „Pokus přerušen“, poslat diagnostiku a napsat kód.
- **Neověřeno:** nic neběželo na telefonu ani s poslechem. Ověřeno jen na tichém emulátoru: sada vydání 32 testů, fáze 2 a 3 41 testů, 15 písniček korpusu importovaných na Androidu a mapy z jejich PCM shodné na počítači i v telefonu.

## 0.19.1-dev (kód 30) — výchozí stav

- Poslední sestavení po předchozím agentovi (Codex), `PulseLane-0.19.1-dev.apk`, v gitu tag `v0.19.1-dev-30`.
- Mapper `expressive-tiers-v19`, analýza `onset-analysis-v8-bass-continuity`.
- Od tohohle bodu se počítají další vydání A až E podle `.local/docs/LOOP.md`.
