# ADR 0006: Teknologiendringer og driftserfaringer høsten 2026

**Dato:** 2026-12-04
**Status:** Foreslått etterdokumentasjon. Tidspunkter og begrunnelser for utprøvingene må bekreftes av prosjektet.

## Kontekst

Prototypen har endret seg siden infrastrukturen og modellkapasiteten ble beskrevet i
[ADR 0001](0001-infrastruktur-og-databehandling.md),
[ADR 0004](0004-openai-kompatibelt-modell-api.md) og
[ADR 0005](0005-model-capacity-and-cost.md). Rapporten om utprøvingene trenger et
skille mellom oppsettet som veilederne brukte, senere kodeendringer og målte
driftsresultater.

Prosjektet bekreftet 4. desember 2026 at de første utprøvingene brukte Whisper,
mens de siste brukte Nordlyd. Dette fastslår rekkefølgen, men ikke datoen for
modellbyttet eller hvilke modellversjoner som inngikk i hver utprøving.

Dette dokumentet beskriver endringer i ettertid. Det godkjenner ikke nye
dataflyter, endringer i tilgangsstyring eller produksjonssetting av pågående arbeid.

## Dokumentert utvikling

Datoene nedenfor gjelder dokumenter og kodeendringer. De er ikke datoer for
veilederutprøvinger eller bekreftede produksjonssettinger.

| Dato | Endring | Grunnlag |
|---|---|---|
| 2026-09-21 | OpenAI-kompatibelt modell-API med selvdriftede modeller | [ADR 0004](0004-openai-kompatibelt-modell-api.md) |
| 2026-10-14 | NB-Whisper Large med faster-whisper/CTranslate2 FP16 og Borealis med Q8_0/llama.cpp | [ADR 0005](0005-model-capacity-and-cost.md) |
| 2026-10-19 | Opptak med gjenopprettbare HTTP-opplastinger og lokal IndexedDB-lagring | [Commit bb998e2](https://github.com/navikt/ao-ki-transkribering/commit/bb998e21be3c964396b2cdc530ec793df052f09d), [driftsbeskrivelse](../docs/operations.md) |
| 2026-10-20–21 | Kildebaserte sammendrag og deretter en mer kompakt kontroll av hele møtet | [Dokumentasjon av kildekontroll](../docs/summary-grounding.md) |
| 2026-11-26 | Nordlyd Qwen 0.6B lagt til som valgfri preview, uten å endre standardmodellen | [Commit 475e50c](https://github.com/navikt/ao-ki-transkribering/commit/475e50c993ead627409bdedbc29c122537ec3368) |
| 2026-11-27 | Egen runtime for Nordlyd sammen med eksisterende taletjeneste, for å skille ulike Transformers-avhengigheter | [Commit b3d14f7](https://github.com/navikt/ao-ki-transkribering/commit/b3d14f73ecac5bfa77953db4b654bd875e10e9b8), [Nordlyd-notat](../docs/research/nordlyd-asr-qwen06b-2026-11-23.md) |
| 2026-12-02 | Statiske grensesnittfiler flyttet til `ui/`, og nettleserens API-ruter samlet under `/api` | Kodehistorikken for `ui/` og API-rutene |

Arbeidskopien inneholder også en pågående React-/TypeScript-/Next.js-port i
`web/`. Denne er ikke grunnlag for å si at det nye grensesnittet var deployet
eller brukt i utprøvingene. Den holdes utenfor den historiske tekniske baselinen
i denne ADR-en.

## Beslutning og avveininger

Den dokumenterte retningen er å videreutvikle den eksisterende applikasjonen
og modell-API-et, med flere modellvalg og mer kontroll rundt opptak og
sammendrag. Modellservingen fra ADR 0005 beskrives ikke på nytt som en ny
beslutning her.

### Transkripsjonsmodell

Nordlyd erstattet Whisper i de siste utprøvingene. Produksjonsmanifestet i
arbeidskopien angir `nordlyd-qwen06b-preview` som transkripsjonsmodell.
Et manifest beskriver ønsket konfigurasjon, ikke hvilken versjon som faktisk
kjørte under en bestemt utprøving.

Samtidig angir GKE-manifestet fortsatt `faster-whisper` og `nb-whisper-large`
som standard i taletjenesten. Det er derfor nødvendig å skille mellom modeller
som tjenesten tilbyr, applikasjonens modellvalg og modellen som faktisk ble
brukt i en utprøving. Se [talemanifestet](../k8s/vllm-whisper.yaml) og
[applikasjonsmanifestet](../.nais/api-prod.yaml).

Nordlyd-adapteren håndterer ordjustering, mens en separat modell håndterer
talermerking. En endring av transkripsjonsmodell er dermed ikke i seg selv
dokumentasjon på bedre skille mellom talere.

Kapasitetstallene for Whisper i ADR 0005 gjelder det daværende syntetiske
testoppsettet. De skal ikke omtales som målte Nordlyd-resultater eller som en
sammenligning av modellkvalitet. Begrunnelsen for modellbyttet og veiledernes
erfaringer må knyttes til daterte utprøvinger før dokumentet godkjennes.

### Opptak og gjenoppretting

Den dokumenterte nettleserveien bruker autentiserte HTTP-opplastinger med
15 sekunder lange lydbiter og ett sekund overlapp. Lydbitene lagres i IndexedDB
før opplasting, og samme bit kan forsøkes på nytt. Den eldre WebSocket-ruten
finnes fortsatt.

Dette gir en eksplisitt vei for nytt opplastingsforsøk uten å være avhengig av
én vedvarende WebSocket-forbindelse. Avveiningen er lokal lagring og mer
tilstandshåndtering i nettleseren. Dokumentasjonen angir en åttetimersgrense
for lokale opptak, men nedlastede filer omfattes ikke av denne oppryddingen.
Dette er beskrevet i [driftsdokumentasjonen](../docs/operations.md).

### Sammendrag og orkestrering

Sammendrag kontrolleres mot det opprinnelige møteinnholdet. En kompakt kontroll
av hele møtet ble innført for å redusere ventetid, med mindre uttømmende
kontroll som avveining. Modellens egen kontroll er ikke en uavhengig
kvalitetsvurdering. Veilederen må fortsatt kontrollere og rette forslaget.
Se [begrensningene ved kildekontrollen](../docs/summary-grounding.md).

Den dokumenterte implementasjonen bruker en LangGraph-workflow i samme applikasjonsprosess:
`prepare -> generate -> finish`. Den eksisterende motoren håndterer fortsatt
modellkall, kildekontroll og begrenset reparasjon. Dokumentasjonen beskriver
denne migreringen som en endring i orkestrering, ikke som dokumentasjon på bedre
sammendragskvalitet. Det er ingen separat graph-server eller varig graph-lagring.
Se [Langfuse- og workflow-dokumentasjonen](../docs/langfuse.md#summary-workflow).

Langfuse samler avgrensede driftsmetadata om sammendragsjobber og modellkall,
inkludert varigheter og modellnavn. Tokenbruk registreres bare når
modelltilbyderen rapporterer den. Lyd, transkripsjoner, prompttekst og genererte
sammendrag skal ikke eksporteres dit. Dette gjør Langfuse egnet til
driftssammenligninger, men ikke til vurdering av innholdskvalitet.

### Alternativer

Tabellen sammenstiller den implementerte retningen med å beholde den tidligere
baselinen. Den er ikke en påstand om at alternativene ble sammenlignet i én
samlet test eller beslutningsprosess.

| Alternativ | Fordel | Ulempe |
|---|---|---|
| Videreutvikle samme API og applikasjonsprosess, som i den dokumenterte implementasjonen | Gjenbruker eksisterende tjenestegrenser og åpner for å prøve Nordlyd uten å binde API-et til én modell | Flere runtime- og bibliotekavhengigheter, og behov for å dokumentere hvilke kombinasjoner som faktisk er prøvd |
| Beholde den tidligere Whisper-baserte implementasjonen uten de senere endringene | Færre nye komponenter og et eldre, dokumentert syntetisk sammenligningsgrunnlag | Tar ikke inn de senere modellutprøvingene eller forbedringene i gjenoppretting og sammendragsflyt |

## Observerte driftstall

Tallene nedenfor ble hentet 4. desember 2026 fra produksjonsmiljøets Mimir- og
Loki-data. Ingen lyd, transkripsjoner, sammendrag eller personidentifikatorer ble
hentet. Dagene er avgrenset ved midnatt UTC, ikke norsk lokaltid.

Loki-tabellen teller observerte hendelser, ikke unike møter, veiledere eller
ferdigstilte referater. Produksjonsmiljøet kan også inneholde utviklerstyrte og
syntetiske forsøk. Uttrekket identifiserer ikke hvilke hendelser som tilhører
veilederutprøvingene. Tabellen viser døgn med registrerte hendelser i uttrekket
for 24. november til og med 2. desember.

| Dato (UTC) | Fullførte sammendragsjobber | Feilede sammendragsjobber | Behandlede lydbiter | Feilede lydbiter |
|---|---:|---:|---:|---:|
| 2026-11-25 | 44 | 9 | 360 | 0 |
| 2026-11-26 | 20 | 10 | 147 | 0 |
| 2026-11-27 | 1 | 0 | 175 | 933 |
| 2026-11-30 | 13 | 0 | 418 | 0 |
| 2026-12-01 | 94 | 0 | 503 | 0 |
| 2026-12-02 | 1 | 0 | 2 | 0 |

Null betyr at søket ikke fant den aktuelle feilhendelsen i de tilgjengelige
loggene. Det er ikke en garanti for at hele brukerforløpet var feilfritt.
Mimir registrerte også rundt 933 `recording_chunk`-utfall i kategorien `auth`
27. november. Dette støtter at feilene den dagen var tilgangsrelaterte, men
fastslår ikke årsaken eller antall berørte opptak.
Den separate feilhendelsen `llm.job_task_failed` ble også søkt etter i samme
periode, uten treff.

Mimir gir følgende omtrentlige behandlingstider fra histogrammene:

| Dato (UTC) | Sammendragsjobb p50 | Sammendragsjobb p95 | Lydbit p50 | Lydbit p95 |
|---|---:|---:|---:|---:|
| 2026-11-25 | 12,5 s | 28,6 s | 1,4 s | 2,0 s |
| 2026-11-26 | 37,1 s | 97,9 s | 1,4 s | 3,1 s |
| 2026-11-30 | 26,3 s | 55,5 s | 2,4 s | 4,8 s |
| 2026-12-01 | 24,9 s | 55,5 s | 3,1 s | 4,8 s |

p50 er medianen, og p95 er tiden som om lag 95 prosent av de målte operasjonene
ligger under. Verdiene er interpolerte histogramanslag, ikke kvantiler beregnet
fra hver enkelt varighet. Histogrammene skiller ikke mellom vellykkede og
feilede operasjoner. Køventing for sammendrag måles separat og er ikke inkludert.
Behandlingstid for lydbiter er heller ikke samlet ventetid i nettleseren.

Histogrammenes økning dekker ikke nødvendigvis alle hendelsene i loggene.
Måleserier opprettes ved bruk, og omstarter og skrapeintervaller påvirker
dekningen. Eksempelvis fant Loki 94 fullførte sammendragsjobber 1. desember,
mens den tilsvarende Mimir-telleren ga en estimert økning på omtrent 92.
Derfor brukes logghendelser til hendelsestall og histogrammer til omtrentlige
varigheter. De to kildene skal ikke presenteres som én identisk populasjon.

Operasjonsmetrikkene har ikke modellnavn som etikett. Tallene dokumenterer
derfor ikke en ytelsesforskjell mellom Whisper og Nordlyd, og de sier ikke noe om
transkripsjons- eller sammendragskvalitet.

### Etterprøvbare spørringer

Datakilder er `mimir.nav.cloud.nais.io` og `loki.nav.cloud.nais.io`, med
`X-Scope-OrgID: tenant`. Produksjonsfilteret er `k8s_cluster_name="prod"`.

Hendelsestallene kommer fra denne LogQL-spørringen, evaluert ved midnatt UTC
fra `2026-11-25T00:00:00Z` til `2026-12-03T00:00:00Z`, med ett døgn som steg.
Hver verdi beskriver det foregående døgnet:

```logql
sum by (event) (
  count_over_time(
    {k8s_cluster_name="prod",
     service_name="ao-ki-transkribering",
     service_namespace="ao-ki-taskforce"}
    |~ "llm.job_completed|llm.job_failed|recording.chunk_processed|recording.chunk_failed"
    | json
    | event=~"llm.job_completed|llm.job_failed|recording.chunk_processed|recording.chunk_failed"
    | __error__=""
    [24h]
  )
)
```

Varighetene kommer fra følgende PromQL-spørring med henholdsvis `0.5` og `0.95`
som kvantil, samme døgnavgrensning og ett døgn som steg:

```promql
histogram_quantile(
  0.95,
  sum by (operation, le) (
    increase(
      transkriberit_operation_duration_seconds_bucket{
        k8s_cluster_name="prod",
        namespace="ao-ki-taskforce",
        app="ao-ki-transkribering",
        operation=~"summary_job|recording_chunk|speech_request"
      }[24h]
    )
  )
)
```

Utfallskategorier kan kontrolleres med:

```promql
sum by (operation, outcome) (
  increase(
    transkriberit_operations_total{
      k8s_cluster_name="prod",
      namespace="ao-ki-taskforce",
      app="ao-ki-transkribering"
    }[24h]
  )
)
```

Historisk datatilgjengelighet og senere sletting kan påvirke om spørringene
kan gjenskapes. Definisjoner og begrensninger er beskrevet i
[driftsmålingene](../docs/monitoring.md) og [metrikkinstrumenteringen](../api/src/main/kotlin/no/nav/transkriberit/metrics/Metrics.kt).

## Kostnader og manglende datatilgang

Prisberegningene i ADR 0005 er fortsatt anslag basert på listepriser, ikke målte
utgifter. Driftsmålingene over gjør det ikke mulig å beregne en faktisk
GPU-regning eller kostnad per møte.

Faktiske GCP-utgifter er fortsatt ikke verifisert. Fakturering er aktivert for
`ao-ki-taskforce-prod-2472`, men BigQuery-opplistingen viste ingen synlige
datasett i prosjektet. En eventuell fakturaeksport kan ligge i et annet prosjekt.
Be faktureringsansvarlig om et uttrekk med periode, valuta, rabatter og krediteringer.
Langfuse-kostnader kan ikke brukes som faktura for selvdriftede GPU-er.

## Supplerende produksjonskontroller 4. desember

- **Modellvalg:** Den kjørende FastAPI-deployen brukte image fra commit
  [7798181](https://github.com/navikt/ao-ki-transkribering/actions/runs/46958110275),
  med `nordlyd-qwen06b-preview` for transkripsjon og `borealis-12b` for
  sammendrag. GKE-tjenesten `vllm-whisper` brukte image-taggen
  `speech-cohost:20261128-la` og hadde fortsatt `faster-whisper` og
  `nb-whisper-large` som primærinnstillinger. Dette beskriver deployene på
  kontrolltidspunktet, uten å knytte dem til en bestemt veilederutprøving.
- **Langfuse:** Det innloggede produksjonsprosjektet Transkriberit pilot viste
  228 `summary`-observasjoner i 30-dagersvisningen. Den nyeste synlige
  sammendragsobservasjonen var 2. desember og brukte Basis 0.4, med et
  tilhørende Borealis 12B-kall. Dette er observasjoner, ikke unike møter.
  Modellfordelte tall for den avtalte rapportperioden, kvantiler og tokenbruk
  er fortsatt ikke verifisert. Direkte API-lesing gjennom ingressen ga
  HTTP 401, og kontrollkontoen hadde ikke tilgang til pod-tilkobling.
- **GPU-utnyttelse:** Cloud Monitoring viste to GPU-serier i `ao-ki-gpu`.
  For 23. november kl. 00 til 3. desember kl. 00 UTC hadde hver serie 240
  timesverdier. Gjennomsnittet av timesverdiene var henholdsvis **0,25 %**
  og **0,32 %**, med høyeste timesgjennomsnitt **16,08 %** og **33,95 %**.
  Spørringen brukte `kubernetes.io/node/accelerator/duty_cycle`,
  `alignmentPeriod=3600s` og `ALIGN_MEAN`. Timeverdiene kan skjule korte
  belastningstopper og kan ikke fordeles på modeller eller møter.


## Vurderinger og åpne forhold

| Perspektiv | Grunnlag og begrensning |
|---|---|
| Arkitektur | Den dokumenterte LangGraph-migreringen beholder kjøringen i samme prosess og gjenbruker sammendragsmotoren. Den innfører likevel nye bibliotekavhengigheter. |
| Sikkerhet og personvern | Uttrekket bruker bare aggregerte driftsmetadata. Dokumentet endrer ikke tilgang eller behandlingsgrunnlag. Langfuse-dokumentasjonen presiserer at bucket-livssyklus ikke sletter spor i ClickHouse/Postgres, og at automatisk sletting ikke er satt opp. |
| Plattform | Mimir og Loki gir driftsdata fra produksjonsmiljøet. Tilgjengelig scrape-target er ikke bevis på at modellene virker. GPU-utnyttelse er kontrollert på nodenivå. Faktiske utgifter gjenstår. |
| Endringssikkerhet | Modellbyttet og kodeendringene må knyttes til faktiske deployversjoner. En eventuell rollback må bruke et tidligere verifisert par av modellserver og applikasjonskonfigurasjon, ikke bare endre modellnavnet. |
| Brukeropplevelse | Det dokumenterte målet er at veilederen skal kunne følge transkripsjonen og kontrollere sammendragsforslaget. Denne gjennomgangen har ikke prøvd grensesnittet eller vurdert representative møter. Driftsmålingene dokumenterer ikke brukervennlighet eller innholdskvalitet. |

Grunnlaget er repo-filene, aggregerte målinger og produksjonskontrollene over.
Faktureringsdata og daterte veilederprotokoller gjenstår. Vurderingen har åpne forhold og er ikke en godkjenning for pilot.

```text
Inspected: Repo, kodehistorikk, deploykonfigurasjon, Langfuse-visning og aggregerte driftsdata.
Not inspected: Modellfordelte Langfuse-data og faktiske GCP-utgifter, veilederprotokoller (ikke funnet), rendret grensesnitt (utenfor dokumentgjennomgangen).
Findings: 0 blocking, 4 concerns: utprøvingshistorikk og begrunnelse, deploybekreftelse, registrerte feil, uverifisert fakturering.
Verdict: CONCERNS
```

## Aksjonspunkter før godkjenning

- [ ] Prosjektet bekrefter datoer, modellrevisjoner og deployversjoner for hver utprøving.
- [ ] Prosjektet dokumenterer hvorfor Nordlyd ble valgt, og skiller veilederobservasjoner fra syntetiske tester.
- [x] Dokumenter modellinnstillingene i de kjørende deployene ved kontrolltidspunktet.
- [ ] Driftsansvarlig avklarer nødvendig lesetilgang til Langfuse og GCP uten å kopiere nøkler til dokumentasjon eller kommandoargumenter.
- [ ] Driftsansvarlig henter faktiske prosjektkostnader for en avtalt periode og skiller dem fra listeprisberegningen i ADR 0005.
- [ ] Teamet avklarer de registrerte jobbfeilene og tilgangsfeilene før tallene brukes som grunnlag for pilotkapasitet eller stabilitetskrav.
- [ ] Teamet bekrefter ansvar for modelloppdateringer, overvåking og sletting, og prøver en rollback med det valgte modelloppsettet.
