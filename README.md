# PulseLane

Rytmická hra pro Android na tvoje vlastní písničky. Telefon si skladbu poslechne a sám z ní složí noty pro tři dráhy ve čtyřech obtížnostech.

**[⬇ Stáhnout PulseLane.apk](https://github.com/Garon92/PulseLane-app/releases/latest/download/PulseLane.apk)** · zdarma · 64bitový telefon s Androidem 10 a novějším

<img src="obrazky/knihovna.jpg" width="250" alt="Knihovna s vybranou písničkou a čtyřmi obtížnostmi"> <img src="obrazky/hra.jpg" width="250" alt="Hra: noty přijíždějí po třech drahách k bílé čáře">

## Jak na to

1. Otevři odkaz v telefonu, soubor stáhni a klepni na něj. Android se zeptá, jestli smí instalovat z prohlížeče.
2. V appce klepni na **Přidat hudbu** a vyber písničku z telefonu, nebo vlož odkaz.
3. Za chvilku je připravená a hraje se i bez internetu.

## Dobré vědět

- **Soukromí:** žádný účet, reklamy ani měření. Písničky, noty a rekordy zůstávají v telefonu. K internetu appka sáhne, jen když přidáváš skladbu z odkazu.
- **Autorská práva:** z odkazu přidávej jen hudbu, kterou smíš stahovat.
- **Stav:** vývoj pokračuje. Zatím je vyzkoušená hlavně v emulátoru, na různých telefonech se může chovat jinak.
- **Záloha:** v nastavení jde celá knihovna uložit do jednoho souboru a na jiném telefonu obnovit.

## Sestavení

JDK 21 a Android SDK 36:

```sh
./gradlew :core:test :app:assembleDebug
```

- `core`: rozbor zvuku a skládání not, čistý Kotlin s testy
- `app`: samotná appka

Poznámky v kódu typu „Task 8.10“ odkazují na interní úkoly, které tu nejsou.

## Licence

[GPL-3.0](LICENSE), protože appka obsahuje knihovnu [youtubedl-android](https://github.com/yausername/youtubedl-android). Dál v ní jsou [yt-dlp](https://github.com/yt-dlp/yt-dlp) (Unlicense), Python (PSF), QuickJS (MIT) a knihovny Kotlin, AndroidX, Jackson a Apache Commons (Apache 2.0). Texty licencí jsou v [app/src/main/assets/runtime/licenses](app/src/main/assets/runtime/licenses).
