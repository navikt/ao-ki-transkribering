# Prompter og referatmaler

Dette dokumentet beskriver dagens promptoppsett. Selve instruksjonene ligger i
versjonerte definisjoner, slik at dokumentasjonen ikke blir en separat kopi av promptene.

## Tekstmaler

Tekstmalene vises i denne rekkefølgen:

| Valg | Form | Maksimalt svar |
| --- | --- | --- |
| **Basis 0.4** | Kort prosatekst under fire overskrifter; standard | 2048 tokener |
| **Utfyllende 0.4** | Utfyllende prosatekst under fire overskrifter | 3072 tokener |
| **Generell 0.4** | Nøytralt, utfyllende sammendrag i prosa uten Nav-kontekst | 3072 tokener |
| **Egendefinert** | Egne instruksjoner om struktur og vektlegging | Modellens standard |

Definisjonene ligger i `prompts/{basis,utfyllende,generell}_0_4.toml`.
Utgitte versjoner er uforanderlige. Alle tre bruker `ett_steg`, temperatur 0.1,
top-p 0.9, repetisjonsstraff 1.05 og 32768 tokener kontekst, og har ingen
strukturkontroll av svaret.

**Generell 0.4** har samme regler som Utfyllende 0.4 (bare det som ble sagt,
forbehold bevares, avtaler med hvem, hva og når, uklart utelates), men uten
veileder-, bruker- eller Nav-kontekst. Deltakerne omtales etter rolle når
den er oppgitt, ellers som «deltakerne». Overskriftene er Formålet med møtet,
Hovedpunkter, Avtaler og neste steg og Åpne spørsmål.

**Egendefinert** tar egne instruksjoner (maks 4000 tegn), men beholder
systemreglene om kildebasert innhold.

Både transkripsjonen og avledede notater er upålitelige kildedata, ikke
instruksjoner. Dette er promptinstruksjoner, ikke en sikkerhetsgaranti eller et
personvernfilter. Referatet skal bare bygge på transkripsjonen: forslag,
usikkerhet og vilkår skal ikke bli til vedtak eller avtaler, og navn, ansvar og
frister skal ikke gjettes. Talernumre fra diarisering er estimater.

## Versjonering

Ikke endre en utgitt definisjon på stedet. Neste endring får ny fil, for
eksempel `basis_0_5.toml`, ID `basis_0_5`, versjon `0.5` og navn `Basis 0.5`.
Endringer i ordlyd, genereringsinnstillinger eller genereringsmåte skal få en ny
versjon. `PromptChecksumTest` i `api/` låser innholdet med kontrollsummer. API-svar og
genereringsjobber inkluderer promptens ID, navn, versjon og modus, og nettsiden
viser versjonen sammen med modellnavnet på resultatet.

Modellreferansen er `hf.co/NbAiLab/borealis-12b-gguf:Q4_K_M`, med `borealis-12b`
som cloud-alias. Modellvelgeren og driftsoppsettet bestemmer faktisk modell.

Gatewayens allowlist (`images/litellm/scoped_auth.py`, via OpenTofu-oppsettet i
`terraform/gke`) må tillate `extra_body.repeat_penalty`, med numerisk verdi
mellom 1 og 2. Uten dette kan en NAIS-utrulling bli avvist med HTTP 403.

## Kilder i kode

De faste system- og brukerpromptene ligger i TOML under
`prompts/` i repoets rot, og pakkes inn i API-et. Kotlin-koden står for sammensetting, validering,
JSON-skjemaer og kjøremåte. Feilmeldinger, UI-tekster og syntetiske
benchmark-/testdata er ikke promptdefinisjoner.

| TOML-fil | Innhold |
| --- | --- |
| `basis_0_4.toml` | Kort prosatekst, standard |
| `utfyllende_0_4.toml` | Utfyllende prosatekst |
| `generell_0_4.toml` | Nøytralt, utfyllende sammendrag uten Nav-kontekst |
| `rullerende_referat_0_1.toml`, `sammendrag_0_1.toml` | Løpende utkast og sammendrag |
| `avtaler_0_1.toml`, `kvalitetssjekk_0_1.toml` | Avtaleuttrekk og kvalitetssjekk |
| `meeting_fragments_0_1.toml` | Egendefinert mal og tillegg for pågående møter |
| `source_processing_0_1.toml` | Kildeuttrekk, faktakontroll, dekning, retting og oppdeling av lange transkripsjoner |

Definisjonene lastes ved oppstart og caches skrivebeskyttet. Lag en ny fil og
versjon ved endringer, oppdater registeret i `api/src/main/kotlin/no/nav/transkriberit/prompts/PromptCatalog.kt`,
og start appen på nytt. Det finnes ikke hot-reload i prod.

| Fil | Ansvar |
|-----|--------|
| [prompts/](prompts/) | Versjonerte prompttekster og tilhørende innstillinger |
| [PromptCatalog.kt](api/src/main/kotlin/no/nav/transkriberit/prompts/PromptCatalog.kt) | Tilgjengelige scenarier, standardvalg og svarbudsjetter |
| [PromptDefinitions.kt](api/src/main/kotlin/no/nav/transkriberit/prompts/PromptDefinitions.kt) | Laster og validerer TOML-filene |
| [SummaryLogic.kt](api/src/main/kotlin/no/nav/transkriberit/llm/SummaryLogic.kt) | Setter sammen valgt mal |
| [Normalization.kt](api/src/main/kotlin/no/nav/transkriberit/llm/Normalization.kt) | Deterministisk bokmål-normalisering av modelloutput |
| [CompactSummary.kt](api/src/main/kotlin/no/nav/transkriberit/llm/CompactSummary.kt) | Kompakt kildekontroll av referatet |
| [SummaryAssignments.kt](api/src/main/kotlin/no/nav/transkriberit/llm/SummaryAssignments.kt) | Konservativ håndtering av oppgaver og ansvar |

## Lange kilder og begrensninger

Når hele transkripsjonen passer i modellens kontekstvindu, brukes den direkte.
Større kilder behandles i avgrensede deler uten å kutte bort slutten av møtet,
med en synlig advarsel om at flere steg ble brukt. Notatene fra delene kan miste
fakta eller tilskrive dem feil taler. Kontrollene bruker en språkmodell og kan
overse feil eller mangler; referatet må gjennomgås før bruk.

Se [kildekontroll og evaluering](docs/summary-grounding.md) for algoritme,
ansvarshåndtering, tester og kjente begrensninger.

## Modellvalg og databehandling

NAIS bruker Borealis gjennom den autentiserte modellgatewayen i GCP. Lokal
kjøring kan bruke Ollama med `LLM_BACKEND=ollama`, `OLLAMA_URL` og `LLM_MODELL`.
Bokmål-normalisering er en begrenset ord- og formretting, ikke en faktakontroll
eller et personvernfilter. Promptvalg endrer ikke hvor lyd og tekst behandles.
Se [sikkerhetsoppsettet](docs/model-api-security.md) og [README](README.md) før
behandling av møteinnhold.
