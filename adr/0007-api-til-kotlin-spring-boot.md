# ADR 0007: API-et flyttes fra Python/FastAPI til Kotlin/Spring Boot

**Dato:** 2026-12-17
**Status:** Foreslått

## Beslutning

Vi skriver API-et om fra Python/FastAPI (`frontend/` og `shared/`) til
Kotlin/Spring Boot i `api/`. Vi flytter én rutegruppe om gangen. Hver gruppe
skal oppføre seg likt i begge implementasjonene, målt med de samme
kontrakttestene. Kotlin-API-et deployes først når alle rutene `web/` bruker er
flyttet. Python-API-et slettes når nettleserens proxy i `web/` peker på
Kotlin-API-et.

Vi flytter bare rutene `web/` kaller. Disse rutene flyttes ikke, og forsvinner
når Python-API-et slettes:

- WebSocket-et `/api/ws/sanntid`. `web/` laster opp opptak i biter.
- De fire SSE-rutene som slutter på `/stream`. `web/` bruker LLM-jobber.
- De synkrone `POST /api/referat`, `POST /api/sammendrag` og
  `POST /api/llm/handlinger/{handling_id}`.
- `GET /api/llm/status` og `GET /api/system/info`. `web/` bruker
  `GET /api/system/status`.

ML-workeren i `worker/` og modell-API-et fortsetter i Python. Endringen gjelder
bare API-laget mellom nettleseren og modellene.

## Kontekst

API-et tar imot opptak fra nettleseren, sender lyd til transkripsjon og
transkripsjoner til språkmodellen, og gir svarene tilbake. Det lagrer ikke
transkripsjoner eller lyd ut over jobbene som pågår.

Nav har mest kompetanse og flest felles biblioteker, maler og
plattformeksempler for Kotlin på JVM. Et Kotlin-API blir enklere å forvalte
for andre team og passer bedre med Nav-mønstrene for Nais, Texas og
observabilitet.

Forarbeidet er gjort i Python-koden:

- Kontrakten ligger i `contract/openapi.json` og `contract/PROTOCOLS.md`. Etter at
  Python-API-et er slettet, vedlikeholder vi begge for hånd.
- Kontrakttestene i `tests/contract/` spiller av kallene nettleseren gjør, og kan
  kjøres mot en annen implementasjon med `CONTRACT_BASE_URL`.
- Gyldne tester i `tests/golden/` låser sammendragslogikken.
- Promptene ligger i `prompts/*.toml`, så begge språkene leser de samme filene.
- LangGraph og lokal transkripsjon er fjernet, så det er mindre å flytte.

## Hva som ikke endres

- **Autentisering.** Entra ID-tokenet valideres fortsatt gjennom Texas
  (`NAIS_TOKEN_INTROSPECTION_ENDPOINT`). På Nais kan ikke autentisering slås av.
  Eier-ID-en for jobber beregnes på samme måte, slik at eierskap følger med over.
- **Lagring.** Kotlin-API-et lagrer ikke mer enn Python-API-et gjør i dag.
  Vi innfører ingen database og ingen ny varig lagring av lyd, transkripsjoner
  eller sammendrag.
- **Modell-API.** Kallene går til det samme OpenAI-kompatible modell-API-et som
  i [ADR 0004](0004-openai-kompatibelt-modell-api.md), med samme API-nøkkel og
  samme IAM-token mot Cloud Run.
- **Promptene.** De samme TOML-filene pakkes inn i jar-filen ved bygg. Kotlin
  validerer dem med de samme reglene som Python.
- **Feilmeldinger og svar.** Statuskoder, feltnavn og norske feilmeldinger er
  de samme, slik at grensesnittet i `web/` ikke må endres.

## Sporing i Langfuse

Langfuse har ingen egen integrasjon for Spring. Vi sender spor med
OpenTelemetry-SDK-en for Java til Langfuse sitt OTLP-endpoint
(`/api/public/otel/v1/traces`).

- Vi bruker en egen tracer-provider for Langfuse, ikke det globale
  OpenTelemetry-oppsettet. Andre biblioteker kan dermed ikke sende spor dit.
- Vi sender bare attributter som står på en eksplisitt liste: varigheter,
  modellnavn, promptversjon, utfall og tokenbruk når modell-API-et rapporterer
  den.
- Lyd, transkripsjoner, prompttekst og genererte sammendrag sendes ikke, som
  beskrevet i [Langfuse-dokumentasjonen](../docs/langfuse.md).
- Vi bruker ikke Spring AI sin logging av prompter og svar.

## Fremgangsmåte

1. Grunnmuren i `api/`: helsesjekker, `/api/config`, autentisering og
   feilformat. Ferdig.
2. Systemstatus og promptkatalogen. Ferdig.
3. Batchtranskripsjon og jobblageret. Ferdig.
4. LLM-jobber. Ferdig.
5. Sammendragsmotoren, kontrollert mot `tests/golden/`. Ferdig.
6. Opptak lastet opp i biter. Ferdig.
7. Tilbakemeldinger, diagnostikk og passordbeskyttelsen. Ferdig.
8. Sporing i Langfuse og Nais-manifest for dev. Ferdig.
9. Deploy til dev, røyktest og nettlesertester. Ferdig.
10. Deploy til prod, flytting av proxyen i `web/` og sletting av `frontend/`.
    Ferdig.

I dev og prod kjører Kotlin-API-et som en egen app, `ao-ki-transkribering-api`
(`.nais/api-dev.yaml` og `.nais/api-prod.yaml`).
`BACKEND_URL` og `BACKEND_TOKEN_TARGET` i `.nais/web-*.yaml` bestemmer hvilket
API `web/` bruker. Python-API-et ble slettet da Kotlin-API-et var prøvd i prod.
Rollback er nå å reversere commiten og deploye på nytt. Vi tester innlogget bruk i
prod, fordi nav.no-kontoer ikke finnes i Entra-tenanten til dev.

Kotlin-API-et har sin egen tilbakemeldingsbucket, fordi en bucket hører til én
Nais-app. Før appen kan kalle modell-API-et, må service accounten dens legges
til i `nais_invoker_service_accounts` i `terraform/gke/security.tf`. Navnet på
service accounten kjenner vi først etter første deploy.

`api/contract-tests.txt` lister kontrakttestene Kotlin-API-et må bestå.
`scripts/contract-kotlin.sh` bygger jar-filen, starter den mot et falskt
modell-API og kjører disse testene. CI kjører det samme.

## Alternativer

| Alternativ | Fordel | Ulempe |
|---|---|---|
| Kotlin/Spring Boot, flyttet rute for rute (valgt) | Følger Nav-mønstrene, og hvert steg kan prøves mot kontrakten | To API-er å vedlikeholde mens flyttingen pågår |
| Beholde Python/FastAPI | Ingen omskriving | Færre i Nav kan forvalte koden, og vi får mindre bruk av felles JVM-biblioteker |
| Skrive alt om på én gang | Kortere periode med to API-er | Én stor overgang som er vanskelig å teste og rulle tilbake |
| Kotlin med Ktor | Mindre rammeverk | Færre ferdige løsninger for actuator, metrikker og testing enn Spring Boot |

## Konsekvenser

- Mens flyttingen pågikk, fantes forretningslogikken to steder. En endring i en
  rute som allerede var flyttet, måtte gjøres i begge, ellers feilet
  kontrakttestene.
- Imaget for Kotlin-API-et bygges fra rotmappen i repoet
  (`docker build -f api/Dockerfile .`), fordi promptene ligger utenfor `api/`.
- Skriptene som evaluerte sammendrag mot modellen, brukte Python-koden og er slettet.
  De gyldne testene finnes fortsatt, men de måler ikke kvaliteten.
- Sammendragene skal ikke endre seg. De gyldne testene må bestå før
  sammendragsmotoren tas i bruk.

## Informasjonssikkerhet og personvern

Teamet sertifiserer ikke selv etter ISO 27001. Navs styringssystem for
informasjonssikkerhet bygger på ISO 27001 og 27002, og vi følger det gjennom
Navs egne prosesser: ROS-analyse, PVK/DPIA, Etterlevelse og
sikkerhetsplaybooken på sikkerhet.nav.no.

Denne ADR-en endrer ikke dataflyten, behandlingsgrunnlaget eller hvem som har
tilgang. Den bytter likevel ut kjøretidsmiljø, avhengigheter og
sporingsoppsett. ROS-analysen fra [ADR 0001](0001-infrastruktur-og-databehandling.md)
og [ADR 0002](0002-gcp-mvp-etableringsplan.md) skal oppdateres før
Kotlin-API-et tar imot trafikk i produksjon.

## Aksjonspunkter

- [ ] Teamet oppdaterer ROS-analysen med nytt kjøretidsmiljø, nye avhengigheter og sporingsoppsettet.
- [ ] Teamet bekrefter at PVK/DPIA ikke må endres, siden dataflyten er uendret.
- [x] Langfuse-eksporten i Kotlin får en test som viser at bare attributtene på listen sendes.
- [ ] Teamet setter opp Dependabot (finnes ikke i repoet i dag), også for Gradle-prosjektet i `api/`.
