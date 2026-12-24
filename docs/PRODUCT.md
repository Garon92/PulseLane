# PulseLane — pracovní zadání

Offline APK pro Android, inspirovaná hraním ve třech drahách. Poslední vydání je vždy veřejně ke stažení v GitHub Releases a z karty na garon.cz. Vlastní vizuální identita; pracovní název PulseLane. Hlavní telefon Samsung S23 Ultra, poslech nahlas přes reproduktor. Rozhraní se přizpůsobí poměru stran, rozlišení, výřezům a systémovým okrajům dalších současných Androidů. Minimální verze zatím Android 10 (API 29), sestavení/target API 36.

## Import a knihovna

- Uživatel vybere zvukové soubory systémovým výběrem přímo v mobilu, sdílí soubor do PulseLane nebo sdílí odkaz na jedno veřejné video YouTube. Stejný odkaz může vložit přes **＋ Hudba → Odkaz na YouTube**.
- Aplikace zkopíruje soubor do soukromé knihovny, dekóduje jej po blocích a při importu vytvoří analýzu a mapy; hraní pak nečeká na analýzu.
- Uloží název, interpreta, délku, otisk zvuku, verzi algoritmu, mapy čtyř obtížností a výsledky.
- Poškozený, prázdný či příliš dlouhý soubor skončí s jasnou chybou a bez poloviční položky. Dlouhý import má průběh a možnost zrušení.
- YouTube import používá vestavěný, verzovaný `yt-dlp` s Python/QuickJS runtime. Má průběh, zrušení a konečnou frontu; po stažení ověří audio a použije stejný lokální import. Internet potřebuje pouze získání skladby, hraní zůstává offline. Runtime se aktualizuje s APK. Žádný účet, cookies, vlastní server ani externí Seal.
- Spotify sdílení použije veřejný název/interpreta k nabídce verzí na YouTube; uživatel výslovně zvolí nahrávku. Spotify odkaz sám není audio. Chybějící metadata lze nahradit ručně. Přímé HTTPS audio je stále plánované; viz LINK_IMPORT.md. Samotný odkaz ani stažení bez dokončeného dekódování/mapování nejsou úspěšný import.
- Opakované sdílení má používat jednu kartu PulseLane v přehledu Android aplikací. Dokumentové příznaky odesílatele nesmějí vyrábět další úlohy. Sdílení bez nové úlohy se předá z cizí aplikace do vlastní; případná rozehraná hra se kvůli tomu nesmí ukončit.
- Import má jednotný tmavý vzhled knihovny. Jeden download může běžet současně s jednou analýzou předchozí skladby, s nejvýše jednou připravenou položkou. YouTube náhled je volitelný lokální obal; smazání skladby odstraní i jeho cache.
- Importovaná hudba zůstává v zařízení a není součástí git repozitáře. Lokální testovací sada používá vlastní syntetické skladby i 15 uživatelem dodaných MP3; skutečné referenční nahrávky eviduje místní soubor mimo git.
- Knihovna upřednostní obal souboru nebo stažený náhled. Bez něj podle otisku zvuku vybere jednu ze čtyř lokálních ilustrací. Reproduktor v záhlaví vypne hudbu i ukázky v knihovně a volba vydrží po restartu. Zvuk během hry zůstane stejný.
- Přejetí, šipky a klepnutí na sousední obal mění výběr. Lupa a u více skladeb i klepnutí na střední obal otevřou vyhledávání. Tři tečky nebo podržení obalu otevřou přejmenování a smazání. Pod názvem ukazuje proužek hustotu not ve stejně dlouhých úsecích právě vybrané mapy. Barvy označují fáze.
- Při hře je klepnutí tyrkysové s čárkou, držení oranžové s kroužkem a tažení růžové se šipkou. Bílé středy cílů určují okamžik zásahu. Dílky pod skóre ukazují postup k násobiči.

## Generátor

- Obtížnosti: **easy / normal / hard / extreme**.
- Od 0.17 odpovídá Easy původnímu Normal, Normal původnímu Hard a Hard původnímu Extreme. Nejnižší původní profil se ruší. Nové Extreme zvyšuje hustotu hudebně podložených pasáží a dvojhmatů; rychlost posunu má pro stejnou skladbu a variantu přesně shodnou s novým Hard. Opravy hudebního výběru platí pro všechny profily.
- Časování vychází z detekce zvukových nástupů, rytmu, lokální energie a změn frekvenčního obsahu. Odhad BPM může být nejistý nebo v polovičním/dvojnásobném tempu.
- Stejný kanonický zvuk + stejná obtížnost + verze algoritmu + explicitní varianta = stejná mapa, včetně drah a sekcí. Žádná náhodnost závislá na systémových hodinách.
- Opakovaná část písničky (refrén, sloka se stejnou značkou z analýzy) hraje stejné noty ve stejných drahách jako její první výskyt, aby byl motiv poznat: noty navíc vypadnou a chybějící se doplní, jen pokud tam zvuk má nástup a zůstane rozestup; úprava pro dva palce má přednost. Každý další výskyt přidá jeden krok stupňování a kroky se sčítají: dvojhmaty na první době taktu, šipka na poslední notě, předrážky před čtyřtaktovými frázemi, zrcadlené dráhy.
- Pět částí pro běžně dlouhou skladbu. Hranice vybírat poblíž očekávané hudební fráze podle změny spektra/energie; při nejistotě použít zdokumentovaný fallback. Neoznačovat heuristiku za spolehlivou detekci slok/refrénů.
- Hustotu not řídí intenzita hudby (události ve všech vrstvách a hlasitost, porovnané v rámci písničky); číslo fáze ji jen shora omezuje, takže začátek zůstává mírnější. Další sekce přidávají kombinace a typy not. Klidné outro zůstane klidné; náročnost se nezvyšuje umělými notami v tichu. Kde hudba hraje, nezůstane bez noty déle než 2 s, pokud v ní dvě nezávislé vrstvy (nástupy, basa, melodie) zní společně; posledních 20 s písničky se takhle nedoplňuje a před začátkem fráze zůstane nádech (aspoň doba, na Easy dvě).
- Hratelnost pro dva palce: nejvýše dva současné zásahy, minimální odstupy podle obtížnosti, žádné kolize držení a dalších not v jedné dráze.
- Finální hra: klepání, držení a postupně swipy. První ověření generátoru může být pouze pro klepání, tuto hranici vždy uvést.

## Hra a ověření

Hlavy současných not mají stejnou velikost napříč drahami i typy tap/hold/swipe. Husté okolí může zmenšit celou dvojici; její velikost se po zásahu partnera nemění. Délka drženého pásu dál odpovídá době držení.

Zvuková časová osa je autoritou pro animaci a hodnocení. Přesnost, combo, skóre, výsledky, pauza/restart a ruční synchronizace zvuku/obrazu. Nastavení kalibrace uložit lokálně.

Dotyk hned rozsvítí dráhu a jemně cvakne (vibraci řídí systémové nastavení odezvy dotyku, vlastní přepínač hra nemá). Hodnocení se ukáže nad svou dráhou jako průsvitný text, u dvojhmatu obě; minutá nota označí zásahovou čáru své dráhy.

Krátké zdržení kontroly zvukových hodin samo o sobě neprokazuje výpadek přehrávání. Během omezeného opětovného ověření se nesmí měnit skóre; pokračování vyžaduje čerstvou souvislou nativní časovou osu bez vyhladovění zvukové fronty. Po zpětném návratu v nové epoše nesmí hranice již vyhodnoceného času odmítat obnovené noty. Skutečně staré události z původní epochy zůstávají neplatné.

Pokračování po pauze nejprve viditelně vrátí noty nahoru, potom přehraje krátký rozběh. Nevyhodnocené noty včetně nejnižší a rozpracované šipky musí zůstat dostupné. Již započtené zásahy se znovu nebodují; držený pás lze znovu uchopit. Dotyková oblast kolem zásahové čáry musí zůstat pohodlná i při rychlém posunu. Klepe se na noty: v pásu u zásahové čáry rozhoduje jen čas, jinde musí být nota pod prstem nebo jí k němu smí chybět nejvýš 50 ms cesty (při nejvyšší rychlosti asi 9 mm, při nejnižší 3 mm) a klepnutí musí padnout do jejího časového okna. Klepnutí dál od každé noty je klepnutí do prázdné dráhy a trefou není. Šipky mají vlastní mírnější časování, stále vyžadují správný směr a dokončení tahu.

První herní milník je instalovatelná APK s importem, knihovnou, čtyřmi obtížnostmi, pěti sekcemi, kompletním dohráním, výsledky a kalibrací. Součástí důkazu budou testy jádra, skutečný import/dekódování a UI testy v tichém emulátoru. Prosté sestavení ani autoplay samy nedokazují kvalitu hry či hudebních map. Tento milník neukončuje aktivní goal: další iterace zlepšují především mapování, gameplay a UX podle `archive/GOAL.txt` a průběžného backlogu.

Hraní a retry jsou neomezené. Produkt neobsahuje měny, energii, placené výhody, reklamy, čekání ani povinný účet. Vývoj probíhá lokálně a tiše bez nutnosti pravidelného testování na uživatelově telefonu.
