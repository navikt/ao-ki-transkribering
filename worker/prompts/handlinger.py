from dataclasses import dataclass
from worker.prompts.versions import (
    BASIS_0_4, CURRENT_PROMPTS, PromptVersion, load_definition,
)

from worker.prompts.motereferat import (
    BRUKER_RULLERENDE,
    BRUKER_SAMMENDRAG,
    SYSTEM_GENERELT_MOTE,
    SYSTEM_RULLERENDE,
    SYSTEM_SAMMENDRAG,
)


@dataclass(frozen=True)
class LlmHandling:
    id: str
    tittel: str
    beskrivelse: str
    system_prompt: str
    bruker_prompt_template: str
    normaliser_input: bool = True
    normaliser_output: bool = True

    def bygg_bruker_prompt(self, transkripsjon: str) -> str:
        return self.bruker_prompt_template.format(transkripsjon=transkripsjon)


@dataclass(frozen=True)
class ReferatScenario:
    id: str
    tittel: str
    beskrivelse: str
    system_prompt: str
    bruker_prompt_template: str
    max_tokens: int | None = None
    profile: PromptVersion | None = None

    def bygg_bruker_prompt(self, transkripsjon: str) -> str:
        return self.bruker_prompt_template.format(transkripsjon=transkripsjon)


STANDARD_REFERAT_SCENARIO = BASIS_0_4.id
REFERAT_SCENARIER: dict[str, ReferatScenario] = {
    **{profile.id: ReferatScenario(
        id=profile.id, tittel=profile.title,
        beskrivelse={"basis": "Kort prosa med kulepunkter for avtaler.",
                     "utfyllende": "Utfyllende prosa med kulepunkter for avtaler.",
                     "generell": "Nøytralt, utfyllende sammendrag i prosa uten Nav-kontekst."}[profile.id.split("_")[0]],
        system_prompt=profile.system_prompt, bruker_prompt_template=profile.user_prompt,
        max_tokens=profile.max_tokens, profile=profile,
    ) for profile in CURRENT_PROMPTS},
    "egendefinert": ReferatScenario(
        id="egendefinert",
        tittel="Egendefinert",
        beskrivelse="Egne instruksjoner for struktur og vektlegging av referatet.",
        system_prompt=SYSTEM_GENERELT_MOTE,
        bruker_prompt_template="{transkripsjon}",
    ),
}


SYSTEM_AVTALER = load_definition("avtaler_0_1")["system_prompt"]

BRUKER_AVTALER = load_definition("avtaler_0_1")["user_prompt"]

SYSTEM_SJEKK = load_definition("kvalitetssjekk_0_1")["system_prompt"]

BRUKER_SJEKK = load_definition("kvalitetssjekk_0_1")["user_prompt"]


LLM_HANDLINGER: dict[str, LlmHandling] = {
    "sammendrag": LlmHandling(
        id="sammendrag",
        tittel="Løpende sammendrag",
        beskrivelse="Kort oversikt over hva som er snakket om hittil.",
        system_prompt=SYSTEM_SAMMENDRAG,
        bruker_prompt_template=BRUKER_SAMMENDRAG,
    ),
    "referat": LlmHandling(
        id="referat",
        tittel="Møtereferat",
        beskrivelse="Fullt samtalereferat basert på transkripsjonen.",
        system_prompt=BASIS_0_4.system_prompt,
        bruker_prompt_template=BASIS_0_4.user_prompt,
    ),
    "rullerende_referat": LlmHandling(
        id="rullerende_referat",
        tittel="Rullerende referatutkast",
        beskrivelse="Foreløpig referatutkast for pågående møte.",
        system_prompt=SYSTEM_RULLERENDE,
        bruker_prompt_template=BRUKER_RULLERENDE,
    ),
    "avtaler": LlmHandling(
        id="avtaler",
        tittel="Avtaler og neste steg",
        beskrivelse="Trekker ut konkrete avtaler, frister og ansvar.",
        system_prompt=SYSTEM_AVTALER,
        bruker_prompt_template=BRUKER_AVTALER,
    ),
    "kvalitetssjekk": LlmHandling(
        id="kvalitetssjekk",
        tittel="Kvalitetssjekk",
        beskrivelse="Finner tekst som bør vurderes ekstra før lagring.",
        system_prompt=SYSTEM_SJEKK,
        bruker_prompt_template=BRUKER_SJEKK,
    ),
}


def hent_handling(handling_id: str) -> LlmHandling | None:
    return LLM_HANDLINGER.get(handling_id)


def list_handlinger() -> list[dict[str, str]]:
    return [
        {"id": handling.id, "tittel": handling.tittel, "beskrivelse": handling.beskrivelse}
        for handling in LLM_HANDLINGER.values()
    ]


def hent_referat_scenario(scenario_id: str | None) -> ReferatScenario | None:
    return REFERAT_SCENARIER.get(scenario_id or STANDARD_REFERAT_SCENARIO)


def list_referat_scenarier() -> list[dict]:
    return [
        {
            "id": scenario.id,
            "tittel": scenario.tittel,
            "beskrivelse": scenario.beskrivelse,
            "standard": scenario.id == STANDARD_REFERAT_SCENARIO,
            "current": scenario.id in {profile.id for profile in CURRENT_PROMPTS},
            **({"prompt": scenario.profile.metadata()} if scenario.profile else {}),
        }
        for scenario in REFERAT_SCENARIER.values()
    ]
