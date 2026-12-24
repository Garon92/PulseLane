# Noty podle zpěvu

Od mapperu v27 aplikace slyší, kde se zpívá a kde začínají slabiky, a noty podle toho vybírá. Majitel to schválil 21. 12. 2026. Tenhle dokument říká, jak to funguje a jak síť znovu vyrobit.

## V aplikaci

- `core/VocalNet.kt` je malá neuronová síť (asi 260 tisíc čísel, 1 MB v `core/src/main/resources/cz/garon/pulselane/core/vocal-net.bin`). Čte stejné kanonické PCM jako zbytek analýzy a každých 11,6 ms řekne, jak jistý je zpěv a jak jistý je začátek slabiky. Počítá čistým Kotlinem bez knihoven, v pevném pořadí a se `StrictMath`, takže počítač i telefon dají stejná čísla.
- `core/Singing.kt` z toho udělá zpívané úseky a slabiky (`AudioAnalysis.singing`, `syllables`). Úsek, kterým si síť není dost jistá, zahodí: klavír nebo syntezátor umí znít jako hlas.
- `SungRhythm` říká generátoru, co zpěv znamená pro notu v daném čase. Zvuk na slabice má větší váhu, zvuk uvnitř držené slabiky menší. Lehčí obtížnosti berou slabiky dřív než pouhé doby. Jistá slabika, na které nic jiného nezní, dostane vlastní místo pro notu. Opakovaná sloka nekopíruje rytmus přes jiný text.
- Písnička, ve které síť žádný zpěv neslyší, má stejné mapy jako v mapperu v26 (hlídá to `GoldenChartsTest`).

## Jak síť vznikla

Velký model na oddělení zpěvu (HTDemucs, licence MIT, 84 MB) běžel jen na Macu jako učitel: oddělil zpěv z patnácti písniček korpusu, `labels.py` v něm našel slabiky a malá síť se je učila poznat v celé nahrávce. V aplikaci ani v gitu není učitel, hudba ani značky, jen výsledná čísla sítě.

Všechno je v `.local/lab/vocals/` (mimo git):

1. `separate.py <píseň>…` oddělí zpěv (`teacher.py`, váhy v `teacher/`),
2. `labels.py <píseň>…` zapíše slabiky,
3. `SIZE=big student.py cv <skupina> 5 6000 big` naučí síť bez tří písniček a změří ji na nich; `SIZE=big student.py final <jméno> 6000` ji naučí na všech,
4. `export.py models/<jméno>.pt <vocal-net.bin>` zapíše váhy pro `core` a `probe.py` očekávaná čísla pro `VocalNetTest`,
5. `stretches.py`, `trust.py`, `tune.py` a `stray.py` měří falešný zpěv, spolehlivost slabik a noty; podle nich jsou nastavené konstanty v `Singing.kt`.

## Co je změřené

Mapy patnácti zkušebních písniček (písmena [A] až [O]), každá s křivkami sítě, která ji při učení neslyšela (22. 12. 2026). „Na slabice“ je podíl not ve zpěvu, které leží na slabice; „slabik s notou“ podíl slabik, na které nota je. Noty rozházené po zpěvu náhodně by na slabiku padly ze 47,5 %.

| | Na slabice v26 → v27 | Slabik s notou v26 → v27 |
|---|---|---|
| Easy | 68 → 77 % | 31 → 39 % |
| Normal | 67 → 74 % | 45 → 54 % |
| Hard | 66 → 71 % | 57 → 63 % |
| Extreme | 65 → 68 % | 68 → 74 % |

- Na písničkách, které konečná síť při učení slyšela (celý korpus), je to o něco lepší: Easy 81 %, Normal 76 %, Hard 73 %, Extreme 69 % not na slabice.
- Not na době nebo její polovině ubylo (Easy 94 → 89 %, Extreme 82 → 80 %): zpěv často nastupuje mimo dobu.
- Not přibylo: Easy o 9 %, Normal o 7 %, Hard a Extreme o 2 až 3 %. Nejvíc zhoustly na Easy písničky s hustým textem, které byly dřív řídké ([C] 1,4 → 1,9 noty za sekundu). Nejrušnější 4 sekundy na Easy mají dál nejvýš 3,25 noty za sekundu.
- Zvuk na slabice, kterou síť pozná s jistotou aspoň 0,65, na ní opravdu leží v 91 % případů; pod 0,20 ve 22 %.
- Začátky slabik síť na neznámých písničkách pozná s F1 0,50 až 0,80 podle skupiny (práh 0,5). Ze zpívaných písniček je na tom nejhůř [B] (0,42), nejlíp [C] (0,87).
- Správné odpovědi pocházejí z odděleného zpěvu a `labels.py`, ne od člověka, a konstanty v `Singing.kt` jsou nastavené na stejných patnácti písničkách. U jiné hudby to může vyjít hůř.
- Čistý zpěv bez doprovodu, rap a jiné jazyky než v korpusu zvlášť změřené nejsou.
- Analýza třiminutové skladby trvá na tichém emulátoru 2,0 až 2,8 s procesoru místo 0,9 až 1,6 s ve verzi 0.30.0 (střídavé měření [C] a [J], 22. 12. 2026). Na telefonu to změřené není.

`bash scripts/lab.sh curves` vypíše, co slyší síť v `core` (pro porovnání s učebním programem), a `lab android <běh> --curves <složka>` udělá mapy s křivkami sítí, které písničku při učení neslyšely. Jen takové měření je poctivé.
