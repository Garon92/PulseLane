# Podpis, APK checkpointy a zveřejnění

Spouštěj z kořene projektu:

```sh
bash scripts/package-private.sh
```

Skript načte `scripts/env.sh`, idempotentně ověří nebo založí soukromou podpisovou identitu a v jediném běhu připnutého Gradle wrapperu spustí `:core:test :app:assembleRelease :app:assembleDebug :app:assembleDebugAndroidTest :app:lintRelease`. Používá nižší prioritu, nejvýše dva workery a vypnuté paralelní sestavování projektů. Nemá `--skip-build`, nespouští emulátor, nepřehrává zvuk ani nic nenahrává. Podrobnosti běhu jsou v novém `.local/logs/package-private-*.log`.

Trvalý klíč, přístupové údaje a veřejný otisk certifikátu uchovává `.local/signing/`. Tato ignorovaná složka patří pouze vlastníkovi. Klíč ani hesla nevkládej do Gitu, logů nebo APK. Pro budoucí aktualizace aplikace zachovej stejnou identitu; její bezpečnou soukromou zálohu ulož mimo Git. Skript existující klíč nenahrazuje. `identity.json` obsahuje veřejný SHA-256 otisk certifikátu; balicí skript nečte heslový soubor ani klíč.

Před sestavením, po něm a po ověření výstupů se porovnají SHA-256 a metadata zdrojových souborů `app`, `core`, Gradlu a použitých balicích skriptů. Zahrnuté jsou i nové nebo ignorované vstupy v modulech, například assets; vyloučené jsou generované složky `build`. Při souběžné změně vstupů nebo Git HEAD se checkpoint nevytvoří. Kontrola zachycuje sledované vstupy v těchto okamžicích; není důkazem hermetického sestavení všech externích závislostí. Dva běhy balicího skriptu brání spustit současně lokální zámek.

Výslednou APK ověří `apksigner` z build-tools **35.0.0**, včetně shody s uloženým certifikátem. Verze a soubor APK pocházejí z release `output-metadata.json`. Balíček vyžaduje úspěšné XML výsledky testů jádra a release lint bez chyb. Gradle může využít platné nezměněné výstupy předchozího sestavení; příslušné úlohy se přesto vždy vyžádají.

Úspěšný běh vytvoří novou složku `.local/checkpoints/<čas>-v<verze>-<versionCode>-<hash>/` obsahující:

- `pulselane.apk` se soukromým podpisem;
- `manifest.json` s verzí, SHA-256 APK i vstupních souborů, Git commitem a dirty stavem, počty testů/lint nálezů a hashi důkazů;
- `build.log`, `signature.txt`, `output-metadata.json`, `lint-release.xml` a XML testů jádra;
- `android-instrumentation/` s debug aplikací, instrumentační testovací APK a jejich metadata/signature reporty. Tuto dvojici lze později ověřit v tichém projektovém emulátoru bez nového sestavení.

**Pro první uživatelskou instalaci je určená hlavní `pulselane.apk`: release se soukromým trvalým certifikátem.** Debug APK v `android-instrumentation/` je určena k vývojovým testům a má vývojový podpis. Android nedovolí aktualizovat již nainstalovanou aplikaci APK se stejným package ID, ale jiným certifikátem. Samotné zvýšení čísla verze tento rozdíl neřeší. Debug a soukromou release proto nezaměňuj při výběru uživatelské APK; manifest zaznamenává skutečné otisky podpisů obou variant.

Pole `verification.android_test_assembly` má stav `ASSEMBLED_ONLY`, SHA-256 debug i testovací APK a `instrumentation_executed: false`. Ověřuje se sestavení obou balíčků a jejich společný podpis, nikoli běh testů na Androidu. Debug důkazy jsou oddělené od hlavní APK ověřené proti `.local/signing/identity.json`.

Existující checkpoint se nepřepisuje. Soubory jsou po dokončení pouze pro čtení; `manifest.json` se publikuje jako poslední. Složka bez manifestu není dokončený checkpoint. Log a manifest neobsahují podpisová hesla ani klíč. Artefakty i podpisová identita jsou lokální a ignorované Gitem; ven jde jen hotová APK, a to skriptem níž.

Manifest vždy uvádí **Android runtime: NEOVĚŘENÝ**. Úspěšné sestavení, JVM testy a lint neprokazují hraní na Androidu, plynulost ani synchronizaci reproduktoru a dotyků. Takové ověření má vlastní důkazy a tento balicí běh je nepředstírá.

## Zveřejnění

Poslední APK musí být vždy na GitHubu, vydání bez ní není hotové:

```sh
bash scripts/publish.sh
```

Pouští se z čisté větve `main`, když má `docs/CHANGELOG.md` zápis `## <verze>` a existuje checkpoint téhle verze. Skript ověří, že se zdroje aplikace od sestavení APK nezměnily (licence GPL-3.0 chce ke stažené APK právě její zdroje), pustí `scripts/check-public.py`, odešle `main`, založí vydání `v<verze>` s APK pojmenovanou `PulseLane.apk` a stáhne ji zpátky přes veřejný odkaz. Na `https://github.com/Garon92/PulseLane/releases/latest/download/PulseLane.apk` míří README i garon.cz, proto se jméno repa ani souboru nemění a každé vydání má vyšší `versionCode`.
