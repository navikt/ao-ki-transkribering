// ---- Juridisk bekreftelse ----
const samtykkeHake = document.getElementById("samtykke-hake");
let _aktivTranskripsjonskilde = null;
let _feedbackBatchAudio = null;
const _feedbackUploads = new Map();
let _referatScenarier = [];
let _lydInngangBekreftet = false;
let _transkripsjonTilgjengelig = true;
let recordingArchive = null;
let diagnosticSampleRate = null;
const referatComparison = new SummaryComparison(
  document.getElementById("referat-diff"), document.getElementById("referat-diff-tekst"));
const liveReferatComparison = new SummaryComparison(
  document.getElementById("live-referat-diff"), document.getElementById("live-referat-diff-tekst"));
const sessionAccess = new SessionAccess({onChange: required => {
  document.getElementById("session-warning").hidden = !required;
  document.getElementById("session-login-link").href = sessionAccess.loginUrl;
  if (!required) {
    recordingArchive?.resumeAfterLogin();
    lastSystemstatus();
  }
}});
const appFetch = (...args) => sessionAccess.fetch(...args);

const meetingStorageKey = "transkriberit.meetingId";
let meetingId;
try { meetingId = sessionStorage.getItem(meetingStorageKey); } catch {}
function currentMeetingId() {
  if (!meetingId) {
    meetingId = crypto.randomUUID();
    try { sessionStorage.setItem(meetingStorageKey, meetingId); } catch {}
  }
  return meetingId;
}

function resetMeetingId() {
  meetingId = null;
  try { sessionStorage.removeItem(meetingStorageKey); } catch {}
}

function reportUsage(action) {
  appFetch("/diagnostics/usage", {
    method: "POST", headers: {"Content-Type": "application/json"},
    body: JSON.stringify({meeting_id: currentMeetingId(), action}), keepalive: true,
  }).catch(() => {});
}

document.addEventListener("click", event => {
  const button = event.target.closest?.("button[data-usage-action]");
  if (button && !button.disabled) reportUsage(button.dataset.usageAction);
}, true);

async function gjenopprettInnlogging(button) {
  if (button) button.disabled = true;
  const status = document.getElementById("session-recovery-status");
  status.textContent = "Sjekker innlogging …";
  const restored = await sessionAccess.recover();
  status.textContent = restored ? "Innlogging gjenopprettet" : "Innlogging mangler fortsatt. Bruk Logg inn igjen.";
  if (button) button.disabled = false;
}
document.addEventListener("visibilitychange", () => {
  if (document.visibilityState === "visible" && sessionAccess.required) sessionAccess.recover();
});

function settLydInngangAktivert(aktivert) {
  _lydInngangBekreftet = aktivert;
  const kanBrukeLyd = aktivert && _transkripsjonTilgjengelig;
  ["fil-input", "knapp-start", "sanntid-start-knapp"].forEach(id => {
    const el = document.getElementById(id);
    if (el) el.disabled = !kanBrukeLyd || (id === "sanntid-start-knapp" && recordingArchive !== null);
  });
}

function _settTranskripsjonTilgjengelig(tilgjengelig, melding) {
  _transkripsjonTilgjengelig = tilgjengelig;
  settLydInngangAktivert(_lydInngangBekreftet);
  ["fil-input", "knapp-start", "sanntid-start-knapp"].forEach(id => {
    const el = document.getElementById(id);
    if (el) el.title = tilgjengelig ? "" : (melding || "Transkripsjon er ikke tilgjengelig nå");
  });
}

if (samtykkeHake) {
  settLydInngangAktivert(samtykkeHake.checked);
  samtykkeHake.addEventListener("change", function () {
    settLydInngangAktivert(this.checked);
  });
}

function oppdaterMoteBekreftelse() {
  const veiledermote = _valgtReferatScenario() === "veiledermote" && document.getElementById("paragraf14-hake").checked;
  const gjennomgang = veiledermote
    ? "Gjennomgå transkripsjonen før bruk og fjern informasjon om kommunale tjenester (§15) før eventuell lagring i NAV-statlige systemer."
    : "Gjennomgå transkripsjonen og fjern opplysninger som ikke skal brukes eller lagres videre.";
  document.getElementById("paragraf15-advarsel").textContent = gjennomgang;
  document.getElementById("sanntid-gjennomgang").textContent = gjennomgang;
  document.getElementById("sanntid-gjennomgang").hidden = !veiledermote;
  settLydInngangAktivert(samtykkeHake.checked);
}

oppdaterMoteBekreftelse();

// ---- Seksjonsnavigasjon ----
function visSeksjon(navn) {
  document.querySelectorAll(".seksjon").forEach(s => s.classList.remove("aktiv"));
  document.getElementById("seksjon-" + navn).classList.add("aktiv");
}

// ---- MediaRecorder-opptak ----
let mediaRecorder = null;
let opptakChunks = [];
let timerIntervall = null;
let opptakSekunder = 0;

async function startOpptak() {
  try {
    const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
    opptakChunks = [];
    mediaRecorder = new MediaRecorder(stream);
    mediaRecorder.ondataavailable = e => { if (e.data.size > 0) opptakChunks.push(e.data); };
    mediaRecorder.onstop = () => {
      stream.getTracks().forEach(t => t.stop());
      const blob = new Blob(opptakChunks, { type: "audio/webm" });
      sendTilServer(blob, "opptak.webm");
    };
    mediaRecorder.start(1000);
  document.getElementById("lydkilde").disabled = true;

    document.getElementById("knapp-start").disabled = true;
    document.getElementById("knapp-stopp").disabled = false;
    document.getElementById("timer").style.display = "inline";
    opptakSekunder = 0;
    oppdaterTimer();
    timerIntervall = setInterval(() => { opptakSekunder++; oppdaterTimer(); }, 1000);
  } catch (err) {
    viseFeil("Mikrofontilgang nektet: " + err.message);
  }
}

function stoppOpptak() {
  document.getElementById("lydkilde").disabled = false;
  clearInterval(timerIntervall);
  document.getElementById("knapp-start").disabled = false;
  document.getElementById("knapp-stopp").disabled = true;
  document.getElementById("timer").style.display = "none";
  if (mediaRecorder && mediaRecorder.state !== "inactive") mediaRecorder.stop();
}

function oppdaterTimer() {
  const m = Math.floor(opptakSekunder / 60);
  const s = String(opptakSekunder % 60).padStart(2, "0");
  document.getElementById("timer-tekst").textContent = m + ":" + s;
}

// ---- Filopplasting ----
function lastOppFil() {
  const fil = document.getElementById("fil-input").files[0];
  if (!fil) return;
  sendTilServer(fil, fil.name);
}

// ---- Send til server ----
async function sendTilServer(blob, filnavn) {
  document.getElementById("feil-boks").style.display = "none";
  const fremdrift = document.getElementById("fremdrift");
  fremdrift.classList.add("synlig");
  settFremdriftTekst("Laster opp …");

  const skjema = new FormData();
  skjema.append("lydfil", blob, filnavn);
  const nTalere = document.getElementById("n-talere-velger")?.value ?? "2";
  skjema.append("n_talere", nTalere);
  const model = document.getElementById("transkripsjon-modell").value;
  if (model) skjema.append("modell", model);

  let jobbId;
  try {
    const res = await appFetch("/transkriber", { method: "POST", body: skjema });
    if (!res.ok) throw new Error("Opplasting feilet: " + res.status);
    const data = await res.json();
    jobbId = data.jobb_id;
    _feedbackUploads.set(jobbId, blob);
    if (_feedbackUploads.size > 10) _feedbackUploads.delete(_feedbackUploads.keys().next().value);
  } catch (err) {
    fremdrift.classList.remove("synlig");
    viseFeil(err.message);
    return;
  }

  settFremdriftTekst("Transkriberer …");
  pollStatus(jobbId, Date.now());
}

// ---- Polling ----
let _timerIntervall = null;

function _formaterTid(sekunder) {
  const s = Math.round(sekunder);
  if (s < 60) return `${s}s`;
  return `${Math.floor(s/60)}m ${s%60}s`;
}

async function pollStatus(jobbId, startMs) {
  const bar  = document.getElementById("fremdrift-bar");
  const fase = document.getElementById("fremdrift-fase");
  const tid  = document.getElementById("fremdrift-tid");

  // Oppdater timer hvert sekund
  if (_timerIntervall) clearInterval(_timerIntervall);
  _timerIntervall = setInterval(() => {
    const elapsed = (Date.now() - startMs) / 1000;
    const current = tid.dataset.estimert ? parseFloat(tid.dataset.estimert) : null;
    if (current) {
      const gjenstår = Math.max(0, current - elapsed);
      tid.textContent = `${_formaterTid(elapsed)} · ca. ${_formaterTid(gjenstår)} igjen`;
    } else {
      tid.textContent = _formaterTid(elapsed);
    }
  }, 1000);

  const FASE_TEKST = { konverterer: "Forbereder lyd", transkriberer: "Transkriberer", diariserer: "Identifiserer talere" };

  const intervall = setInterval(async () => {
    try {
      const res  = await appFetch("/status/" + jobbId);
      const data = await res.json();

      if (data.status === "ferdig") {
        clearInterval(intervall);
        clearInterval(_timerIntervall);
        hentResultat(jobbId);
        return;
      } else if (data.status === "feil") {
        clearInterval(intervall);
        clearInterval(_timerIntervall);
        document.getElementById("fremdrift").classList.remove("synlig");
        viseFeil(data.feilmelding || "Transkriberingen feilet. Prøv igjen.");
        return;
      }

      // Oppdater fase-tekst
      if (data.fase) fase.textContent = FASE_TEKST[data.fase] || data.fase;

      // Oppdater progress-bar
      if (data.fremdrift != null) {
        bar.classList.remove("ubestemt");
        bar.style.width = (data.fremdrift * 100).toFixed(1) + "%";
      }

      // Lagre estimert total for timeren
      if (data.estimert_total_s) tid.dataset.estimert = data.estimert_total_s;

    } catch { /* ignorer nettverksfeil under polling */ }
  }, 2000);
}

async function hentResultat(jobbId) {
  const res = await appFetch("/resultat/" + jobbId);
  const data = await res.json();
  document.getElementById("fremdrift").classList.remove("synlig");
  // Nullstill progress-elementer for neste kjøring
  const bar = document.getElementById("fremdrift-bar");
  bar.classList.add("ubestemt");
  bar.style.width = "0%";
  document.getElementById("fremdrift-fase").textContent = "";
  document.getElementById("fremdrift-tid").textContent = "";
  delete document.getElementById("fremdrift-tid").dataset.estimert;
  _feedbackBatchAudio = _feedbackUploads.get(jobbId) || null;
  _feedbackUploads.delete(jobbId);
  visResultat(data);
}

// ---- Vis resultat (batch) ----
let _sistResultat = null;  // cache for navnebytte

const TALER_FARGER = ["#3b82f6", "#22c55e", "#f97316", "#a855f7"];
const TALER_STANDARDNAVN = ["Taler 1", "Taler 2", "Taler 3", "Taler 4"];

function talerNavn(id) {
  if (id === "SPEAKER_UNKNOWN") return "Ukjent taler";
  const match = id && id.match(/SPEAKER_(\d+)/);
  if (match) {
    const n = parseInt(match[1]);
    // Prøv batch-prefix først, deretter legacy (sanntid bruker sanntid-prefix)
    const el = document.getElementById(`batch-taler-${n}-navn`)
            || document.getElementById(`sanntid-taler-${n}-navn`)
            || document.getElementById(`taler-${n}-navn`);
    return el ? (el.value || TALER_STANDARDNAVN[n] || `Taler ${n+1}`) : (TALER_STANDARDNAVN[n] || `Taler ${n+1}`);
  }
  return id;
}

function talerKlasse(id) {
  const match = id && id.match(/SPEAKER_(\d+)/);
  if (match) {
    const n = parseInt(match[1]);
    return n < 4 ? `taler-${n}` : "taler-ukjent";
  }
  return "taler-ukjent";
}

function settTalerRolle(n, rolle, radId) {
  const input = document.getElementById(`${radId}-taler-${n}-navn`);
  if (!input) return;
  input.value = rolle;
  oppdaterTalerNavn();
  // Oppdater aktiv chip
  const felt = input.closest(".taler-navn-felt");
  if (felt) felt.querySelectorAll(".rolle-chip").forEach(c =>
    c.classList.toggle("aktiv", c.dataset.rolle === rolle));
}

function _byggRolleChips(n, radId, valgt = _chipAktivRolle(n, radId)) {
  return ["Veileder", "Bruker", "Tolk"].map(rolle =>
    `<button class="rolle-chip${rolle === valgt ? ' aktiv' : ''}"
       data-rolle="${rolle}"
       onclick="settTalerRolle(${n}, '${rolle}', '${radId}')">${rolle}</button>`
  ).join("");
}

function _chipAktivRolle(n, radId) {
  const el = document.getElementById(`${radId}-taler-${n}-navn`);
  return el ? el.value : "";
}

function byggTalerNavnefelter(segmenter) {
  const unike = [...new Set((segmenter || []).map(s => s.taler).filter(Boolean))].sort();
  _byggTalerRad(unike, "taler-navn-rad", "batch");
}

function _byggTalerRad(unike, radElId, radId) {
  const rad = document.getElementById(radElId);
  if (!rad) return;
  const aktiv = rad.contains(document.activeElement) ? document.activeElement : null;
  const aktivId = aktiv?.id;
  const markør = aktiv ? [aktiv.selectionStart, aktiv.selectionEnd] : null;
  const lagredeNavn = {};
  rad.querySelectorAll("input").forEach(i => { lagredeNavn[i.id] = i.value; });
  rad.innerHTML = "";
  unike.forEach(id => {
    const match = id.match(/SPEAKER_(\d+)/);
    if (!match) return;
    const n = parseInt(match[1]);
    const navn = lagredeNavn[`${radId}-taler-${n}-navn`]
      ?? (TALER_STANDARDNAVN[n] || `Taler ${n+1}`);
    const farge = TALER_FARGER[n] || "#999";
    const felt = document.createElement("div");
    felt.className = "taler-navn-felt";
    felt.innerHTML = `
      <span class="taler-navn-farge" style="background:${farge}"></span>
      <label>Taler ${n+1}:</label>
      <input type="text" id="${radId}-taler-${n}-navn"
             value="${navn.replace(/&/g, "&amp;").replace(/"/g, "&quot;").replace(/</g, "&lt;")}"
             placeholder="Veileder, Bruker …"
             oninput="oppdaterTalerNavn()" />
      <div class="rolle-chips">${_byggRolleChips(n, radId, navn)}</div>
    `;
    rad.appendChild(felt);
  });
  const igjen = aktivId && document.getElementById(aktivId);
  if (igjen) {
    igjen.focus();
    igjen.setSelectionRange(markør[0], markør[1]);
  }
}

function visResultat(data) {
  _sistResultat = data;
  _aktivTranskripsjonskilde = "batch";
  const resultatSeksjon = document.getElementById("seksjon-resultat");
  resultatSeksjon.classList.add("aktiv");
  resultatSeksjon.classList.remove("resultat-tom");

  const advarsel = document.getElementById("resultat-advarsel");
  if (data.advarsler?.length) {
    advarsel.style.display = "block";
    advarsel.textContent = data.advarsler.join("\n");
  } else {
    advarsel.style.display = "none";
    advarsel.textContent = "";
  }

  // Bygg navnefelter dynamisk basert på talere i resultatet
  const harTaler = (data.segmenter || []).some(s => s.taler);
  if (harTaler) {
    byggTalerNavnefelter(data.segmenter);
  }

  visResultatMeta(data);

  // Bygg dialogvisning
  byggDialog(data.segmenter || [], data.tekst);

  // Populer segment-tabell (skjult som standard)
  const tbody = document.querySelector("#segment-tabell tbody");
  tbody.innerHTML = "";
  const fragment = document.createDocumentFragment();
  (data.segmenter || []).forEach(s => {
    const rad = document.createElement("tr");
    const startCell = rad.insertCell();
    const sluttCell = rad.insertCell();
    const talerCell = rad.insertCell();
    const tekstCell = rad.insertCell();
    startCell.textContent = formaterTid(s.start);
    sluttCell.textContent = formaterTid(s.slutt);
    if (s.taler) {
      talerCell.textContent = talerNavn(s.taler);
      talerCell.className = talerKlasse(s.taler);
      talerCell.style.fontWeight = "600";
    }
    tekstCell.textContent = s.tekst;
    fragment.appendChild(rad);
  });
  tbody.appendChild(fragment);

  // Oppdater rå tekst (for kopiering)
  document.getElementById("resultat-tekst").textContent = data.tekst;
}

function visResultatMeta(data) {
  const meta = document.getElementById("resultat-meta");
  const segmenter = data.segmenter || [];
  const talere = new Set(segmenter.map(s => s.taler).filter(Boolean));
  const ord = (data.tekst || "").trim().split(/\s+/).filter(Boolean).length;
  const sisteSlutt = segmenter.reduce((maks, s) => Math.max(maks, Number(s.slutt) || 0), 0);

  const deler = [
    `${ord} ord`,
    `${segmenter.length} segmenter`,
  ];
  if (talere.size) deler.push(`${talere.size} talere`);
  if (sisteSlutt) deler.push(`ca. ${formaterTid(sisteSlutt)}`);

  meta.innerHTML = "";
  const fragment = document.createDocumentFragment();
  for (const del of deler) {
    const span = document.createElement("span");
    span.textContent = del;
    fragment.appendChild(span);
  }
  meta.appendChild(fragment);
}

function erSetningsslutt(tekst) {
  const slutt = tekst.trim().replace(/["'\u00bb\u201d\u2019)\]]+$/u, "");
  // Common abbreviations and trailing ellipses do not finish a sentence.
  if (/(?:\.{2,}|\u2026)$|\b(?:bl\.a|f\.eks|dvs|jf|ca|kl|dr|prof|nr|pkt|mfl)\.$/iu.test(slutt)) return false;
  return /[.!?]$/.test(slutt);
}

function byggDialog(segmenter, fallbackTekst) {
  const container = document.getElementById("dialog-container");
  container.innerHTML = "";

  if (!segmenter.length) {
    container.textContent = fallbackTekst || "";
    return;
  }

  // Keep the first fragment's timestamp when a sentence spans model segments.
  const linjer = [];
  for (const seg of segmenter) {
    const tekst = (seg.tekst || "").trim();
    if (!tekst) continue;
    const taler = seg.taler || "SPEAKER_00";
    const siste = linjer.at(-1);
    if (siste && siste.taler === taler && !erSetningsslutt(siste.tekst)) {
      siste.tekst += " " + tekst;
      siste.slutt = seg.slutt;
    } else {
      linjer.push({ taler, tekst, start: seg.start, slutt: seg.slutt });
    }
  }

  const fragment = document.createDocumentFragment();
  for (const linje of linjer) {
    const div = document.createElement("div");
    div.className = "dialog-linje";
    div.dataset.taler = linje.taler;

    const brikke = document.createElement("div");
    brikke.className = `dialog-taler-brikke ${talerKlasse(linje.taler)}`;
    brikke.textContent = talerNavn(linje.taler);

    const høyre = document.createElement("div");
    const tekst = document.createElement("div");
    tekst.className = "dialog-tekst";
    tekst.textContent = linje.tekst;
    const tid = document.createElement("div");
    tid.className = "dialog-tid";
    tid.textContent = formaterTid(linje.start);
    høyre.appendChild(tekst);
    høyre.appendChild(tid);

    div.appendChild(brikke);
    div.appendChild(høyre);
    fragment.appendChild(div);
  }
  container.appendChild(fragment);
}

function oppdaterTalerNavn() {
  // Oppdater brikker i dialogvisning uten å gjenoppbygge
  document.querySelectorAll(".dialog-linje").forEach(div => {
    const brikke = div.querySelector(".dialog-taler-brikke");
    if (brikke) brikke.textContent = talerNavn(div.dataset.taler);
  });
  // Oppdater segment-tabell
  const tbody = document.querySelector("#segment-tabell tbody");
  Array.from(tbody.rows).forEach((rad, i) => {
    const seg = (_sistResultat?.segmenter || [])[i];
    if (seg?.taler) rad.cells[2].textContent = talerNavn(seg.taler);
  });
}

function kopierDialog(knapp) {
  const container = document.getElementById("dialog-container");
  const linjer = [];
  container.querySelectorAll(".dialog-linje").forEach(div => {
    const navn = talerNavn(div.dataset.taler);
    const tekst = div.querySelector(".dialog-tekst")?.textContent || "";
    const tid = div.querySelector(".dialog-tid")?.textContent || "";
    linjer.push(`[${tid}] ${navn}: ${tekst}`);
  });
  // Sjekk sanntid om batch-container er tom
  if (!linjer.length) {
    return kopierTilUtklippstavle(kopierSanntidTekstRaw(), knapp);
  }
  return kopierTilUtklippstavle(linjer.join("\n"), knapp);
}

function formaterTid(sek) {
  const m = Math.floor(sek / 60), s = Math.floor(sek % 60);
  return m + ":" + String(s).padStart(2, "0");
}

// ---- Hjelpefunksjoner ----
function toggleSegmenter() {
  const w = document.getElementById("segment-wrapper");
  const btn = document.querySelector(".detaljer-toggle");
  const synlig = w.style.display !== "none";
  w.style.display = synlig ? "none" : "block";
  btn.textContent = synlig ? "Vis tidsstempler" : "Skjul tidsstempler";
}

function nyttOpptak() {
  resetMeetingId();
  document.getElementById("fil-input").value = "";
  _aktivTranskripsjonskilde = null;
  const resultatSeksjon = document.getElementById("seksjon-resultat");
  resultatSeksjon.classList.add("aktiv", "resultat-tom");
  document.getElementById("dialog-container").innerHTML = "";
  document.getElementById("taler-navn-rad").innerHTML = "";
  document.getElementById("resultat-meta").innerHTML = "";
  document.getElementById("resultat-tekst").textContent = "";
  document.querySelector("#segment-tabell tbody").innerHTML = "";
  document.getElementById("referat-panel").style.display = "none";
  document.getElementById("referat-tekst").dataset.complete = "false";
  referatComparison.reset();
  _visReferatAdvarsler("referat-advarsler");
  visSeksjon("opptak");
  resultatSeksjon.classList.add("aktiv");
}

function settFremdriftTekst(tekst) {
  document.getElementById("fremdrift-tekst").textContent = tekst;
  document.getElementById("fremdrift-fase").textContent = "";
  document.getElementById("fremdrift-tid").textContent = "";
}

function viseFeil(melding) {
  const boks = document.getElementById("feil-boks");
  boks.textContent = "⚠️ " + melding;
  boks.style.display = "block";
}

// ---- Lydkilde ----
function byttLydkilde(fane) {
  if (sanntidAktivt || (mediaRecorder && mediaRecorder.state !== "inactive")) {
    document.getElementById("lydkilde").value = document.querySelector(".app-main-grid").dataset.lydkilde;
    return;
  }
  document.getElementById("lydkilde").value = fane;
  document.getElementById("panel-batch").style.display   = fane === "batch"   ? "block" : "none";
  document.getElementById("panel-sanntid").style.display = fane === "sanntid" ? "block" : "none";
  document.querySelector(".app-main-grid").dataset.lydkilde = fane;
  document.getElementById("sanntid-resultat").hidden = fane !== "sanntid";
  document.getElementById("seksjon-resultat").hidden = fane !== "batch";
  document.getElementById("live-referat-wrap").hidden = fane !== "sanntid";
}

// ============================================================
// SANNTIDSMODUS – AudioWorklet + PCM-streaming + server-side VAD
// ============================================================
let sanntidWs        = null;
let sanntidStream    = null;
let sanntidAktivt    = false;
let sanntidStoppgrunn = "";
let sanntidTimer     = null;
let sanntidSekunder  = 0;
let audioCtx         = null;
let workletNode      = null;
let pcmBuffer        = [];
let opptakLivssyklus = null;
let opptakStartet = 0;
const PCM_SEND_SAMPLES = 2560;
let mikrofonNivaEnergi = 0;
let mikrofonNivaAntall = 0;
let mikrofonNivaTopp = 0;
let mikrofonNivaVist = 0;

function visMikrofonNiva(niva, tilstand, tekst) {
  const meter = document.getElementById("mikrofonniva-meter");
  document.getElementById("mikrofonniva").dataset.tilstand = tilstand;
  document.getElementById("mikrofonniva-fyll").style.transform = `scaleX(${niva / 100})`;
  document.getElementById("mikrofonniva-status").textContent = tekst;
  meter.setAttribute("aria-valuenow", String(Math.round(niva)));
  meter.setAttribute("aria-valuetext", tekst);
}

function nullstillMikrofonNiva(aktiv = false) {
  mikrofonNivaEnergi = mikrofonNivaAntall = mikrofonNivaTopp = mikrofonNivaVist = 0;
  visMikrofonNiva(0, aktiv ? "venter" : "av", aktiv ? "Venter på lyd" : "Av");
}

function oppdaterMikrofonNiva(samples) {
  for (const sample of samples) {
    mikrofonNivaEnergi += sample * sample;
    mikrofonNivaTopp = Math.max(mikrofonNivaTopp, Math.abs(sample));
  }
  mikrofonNivaAntall += samples.length;
  if (mikrofonNivaAntall < 1600) return;
  const rms = Math.sqrt(mikrofonNivaEnergi / mikrofonNivaAntall);
  // Map -60..0 dBFS to the bar; decay gently so speech remains readable.
  const niva = Math.max(0, Math.min(100, (20 * Math.log10(Math.max(rms, 0.000001)) + 60) / 60 * 100));
  mikrofonNivaVist = niva === 0 ? 0 : Math.max(niva, mikrofonNivaVist * 0.7);
  const hoy = mikrofonNivaTopp >= 0.98;
  const tilstand = hoy ? "hoy" : rms < 0.001 ? "stille" : rms < 0.01 ? "svak" : "lyd";
  const tekst = { hoy: "For høyt nivå", stille: "Ingen lyd", svak: "Svakt signal", lyd: "Lyd inn" }[tilstand];
  visMikrofonNiva(mikrofonNivaVist, tilstand, tekst);
  mikrofonNivaEnergi = mikrofonNivaAntall = mikrofonNivaTopp = 0;
}

// ---- Valgfritt lydopptak for nedlasting ----
let recordingDownloadUrl = null;

function opptakTid(seconds) {
  const value = Math.max(0, Math.floor(Number(seconds) || 0));
  return `${Math.floor(value / 60)}:${String(value % 60).padStart(2, "0")}`;
}

// ---- Live rullerende referat ----
let _liveReferatAktivt       = true;   // auto-oppdatering på/av
let _liveReferatOppdaterer   = false;  // LLM-kall pågår
let _liveReferatOrdTalt      = 0;      // ord i transcript ved sist trigger
let _liveReferatTekst        = "";     // siste ferdigstilte utkast
let _liveReferatReader       = null;   // aktiv fetch-reader
const _LIVE_REFERAT_TERSKEL  = 200;    // ord før første oppdatering
const _LIVE_REFERAT_DELTA    = 150;    // min nye ord mellom oppdateringer
let _llmGatewayTilgjengelig  = true;

function _telSanntidOrd() {
  const boks = document.getElementById("sanntid-tekst");
  if (!boks) return 0;
  return boks.innerText.trim().split(/\s+/).filter(Boolean).length;
}

function _hentSanntidTranskripsjonTekst() {
  const boks = document.getElementById("sanntid-tekst");
  if (!boks) return "";
  const linjer = [];
  boks.querySelectorAll(".dialog-linje").forEach(div => {
    const navn = talerNavn(div.dataset.taler || "");
    const tekst = div.querySelector(".dialog-tekst")?.textContent?.trim() || "";
    if (tekst) linjer.push(`${navn}: ${tekst}`);
  });
  return linjer.join("\n");
}

function toggleLiveReferat() {
  const body = document.getElementById("live-referat-body");
  const chevron = document.getElementById("live-referat-chevron");
  const synlig = body.style.display !== "none";
  body.style.display = synlig ? "none" : "block";
  chevron.textContent = synlig ? "▼" : "▲";
}

function toggleLiveReferatAuto() {
  _liveReferatAktivt = !_liveReferatAktivt;
  const knapp = document.getElementById("live-referat-auto-knapp");
  knapp.textContent = _liveReferatAktivt ? "⏸ Pause auto" : "▶ Start auto";
}

function kopierLiveReferat(knapp) {
  return kopierTilUtklippstavle(_liveReferatTekst, knapp);
}

function oppdaterLiveReferatNaa() {
  const transkripsjon = _hentSanntidTranskripsjonTekst();
  if (!transkripsjon.trim()) return;
  _triggerLiveReferat(transkripsjon);
}

function _settLiveReferatStatus(tekst, oppdaterer) {
  document.getElementById("live-referat-status").textContent = tekst;
  const puls = document.getElementById("live-referat-puls");
  puls.style.display = oppdaterer ? "block" : "none";
}

function _erLlmUtilgjengeligMelding(melding) {
  return (melding || "").toLowerCase().includes("ikke tilgjengelig");
}

function _settLlmHandlingerTilgjengelig(tilgjengelig, melding) {
  _llmGatewayTilgjengelig = tilgjengelig;
  document.querySelectorAll(
    "button[onclick^='hentReferat'], button[onclick='hentSammendrag()'], button[onclick='oppdaterLiveReferatNaa()']"
  ).forEach(knapp => {
    knapp.disabled = !tilgjengelig;
    knapp.title = tilgjengelig ? "" : (melding || "AI-modellen er ikke tilgjengelig nå");
    knapp.classList.toggle("knapp-utilgjengelig", !tilgjengelig);
  });
  if (!tilgjengelig) _settLiveReferatStatus("AI utilgjengelig", false);
}

async function lastReferatScenarier() {
  const velger = document.getElementById("referat-scenario");
  if (!velger) return;
  try {
    const res = await appFetch("/llm/referat-scenarier");
    if (!res.ok) throw new Error("HTTP " + res.status);
    const data = await res.json();
    _referatScenarier = data.scenarier || [];
    if (!_referatScenarier.length) return;
    const valgt = velger.value;
    velger.innerHTML = "";
    const legacy = document.createElement("optgroup");
    legacy.label = "Tidligere maler";
    for (const scenario of [{ id: "sammendrag", tittel: "Sammendrag" }, ..._referatScenarier]) {
      const option = document.createElement("option");
      option.value = scenario.id;
      option.textContent = _referatScenarioTittel(scenario.id);
      option.title = scenario.beskrivelse || "";
      option.selected = scenario.id === valgt || (!valgt && scenario.standard);
      (scenario.prompt && scenario.current !== false ? velger : legacy).appendChild(option);
    }
    velger.appendChild(legacy);
    const varianter = _referatScenarier.find(scenario => scenario.id === "veiledermote")?.varianter;
    const variantVelger = document.getElementById("veileder-variant");
    if (varianter?.length && variantVelger) {
      const tidligereValg = variantVelger.value;
      const valgtVariant = varianter.some(variant => variant.id === tidligereValg)
        ? tidligereValg : varianter.find(variant => variant.standard)?.id;
      variantVelger.innerHTML = "";
      for (const variant of varianter) {
        const option = document.createElement("option");
        option.value = variant.id;
        option.textContent = variant.tittel;
        option.title = variant.beskrivelse;
        option.selected = variant.id === valgtVariant;
        variantVelger.appendChild(option);
      }
    }
    oppdaterReferatMal();
  } catch {
    /* Bruk statiske fallback-valg i HTML. */
  }
}

async function _triggerLiveReferat(transkripsjon) {
  if (!_llmGatewayTilgjengelig) return;
  const valg = _referatValg(false);
  if (!valg) return;
  if (_liveReferatOppdaterer) return; // allerede pågår
  _liveReferatOppdaterer = true;
  _oppdaterReferatValgLaas();
  _liveReferatOrdTalt = _telSanntidOrd();

  const wrap = document.getElementById("live-referat-wrap");
  const body = document.getElementById("live-referat-body");
  const tekstEl = document.getElementById("live-referat-tekst");
  wrap.style.display = "block";
  body.style.display = "block";
  document.getElementById("live-referat-chevron").textContent = "▲";
  _settLiveReferatStatus("oppdaterer …", true);

  if (!_liveReferatTekst) tekstEl.innerHTML = '<span class="live-referat-tom">Genererer …</span>';
  tekstEl.setAttribute("aria-busy", "true");
  tekstEl.classList.remove("llm-utilgjengelig");
  const controller = new AbortController();
  _liveReferatReader = {cancel: () => controller.abort()};
  try {
    const data = await _genererLlmJobb(
      valg.scenario === "sammendrag" ? "sammendrag" : "rullerende_referat",
      {transkripsjon, ...(valg.scenario === "sammendrag" ? {} : valg)},
      melding => _settLiveReferatStatus(melding, true), controller.signal,
    );
    _liveReferatTekst = data.tekst;
    liveReferatComparison.update(data.tekst);
    tekstEl.textContent = data.tekst;
    _visReferatAdvarsler("live-referat-advarsler", data.advarsler);
    document.getElementById("live-utkast-tittel").textContent = "Utkast: " + _referatValgTittel(valg);
    _settLiveReferatStatus("sist oppdatert " + new Date().toLocaleTimeString("nb-NO", {hour:"2-digit", minute:"2-digit"}), false);
    document.getElementById("live-referat-tid").textContent = "Modell: " + (data.modell || "")
      + (data.prompt ? " · " + data.prompt.title : "");
  } catch (e) {
    if (!controller.signal.aborted) {
      if (!_liveReferatTekst) tekstEl.textContent = "Kunne ikke oppdatere: " + e.message;
      _settLiveReferatStatus("Kunne ikke oppdatere: " + e.message, false);
    }
  } finally {
    tekstEl.setAttribute("aria-busy", "false");
    _liveReferatOppdaterer = false;
    _oppdaterReferatValgLaas();
    _liveReferatReader = null;
  }
}

function _sjekkLiveReferatTerskel() {
  if (!sanntidAktivt || !_liveReferatAktivt) return;
  const ord = _telSanntidOrd();
  const forsteGang = _liveReferatOrdTalt === 0 && ord >= _LIVE_REFERAT_TERSKEL;
  const oppdatering = _liveReferatOrdTalt > 0 && (ord - _liveReferatOrdTalt) >= _LIVE_REFERAT_DELTA;
  if ((forsteGang || oppdatering) && !_liveReferatOppdaterer) {
    _triggerLiveReferat(_hentSanntidTranskripsjonTekst());
  }
}

function oppdaterLyddiagnostikk() {
  const track = sanntidStream?.getAudioTracks?.()[0];
  if (!track) return;
  const settings = track.getSettings?.() || {};
  if (Number.isFinite(audioCtx?.sampleRate)) diagnosticSampleRate = audioCtx.sampleRate;
  const flag = value => value === true ? "På" : value === false ? "Av"
    : ["all", "remote-only"].includes(value) ? value : "Ikke rapportert";
  const number = value => Number.isFinite(value) ? value : "Ikke rapportert";
  // Explicit allowlist: deviceId/groupId and browser fingerprints never leave the track.
  const lines = [
    `Mikrofon: ${track.label || "Navn ikke tilgjengelig"}`,
    `Lydspor: ${track.readyState === "ended" ? "Avsluttet" : "Aktivt"}`,
    `Midlertidig dempet: ${flag(track.muted)}`,
    `Aktivert: ${flag(track.enabled)}`,
    `Samplingsfrekvens, inngang (Hz): ${number(settings.sampleRate)}`,
    `Samplingsfrekvens, behandling (Hz): ${number(diagnosticSampleRate)}`,
    `Kanaler: ${number(settings.channelCount)}`,
    `Ekkokansellering: ${flag(settings.echoCancellation)}`,
    `Støydemping: ${flag(settings.noiseSuppression)}`,
    `Automatisk nivåjustering: ${flag(settings.autoGainControl)}`,
  ];
  document.getElementById("mikrofon-diagnostikk-tekst").textContent = lines.join("\n");
  document.getElementById("mikrofon-diagnostikk").hidden = false;
}

async function startSanntid(restored = []) {
  if (recordingArchive) {
    settSanntidStatus("Last ned eller slett forrige opptak for du starter et nytt.");
    return;
  }
  try {
    if (!restored.length) sanntidStream = await navigator.mediaDevices.getUserMedia({ audio: true, sampleRate: 16000 });
  } catch (err) {
    document.getElementById("feil-boks").style.display = "block";
    document.getElementById("feil-boks").textContent = "⚠️ Mikrofontilgang nektet: " + err.message;
    return;
  }

  sanntidAktivt    = true;
  diagnosticSampleRate = null;
  document.getElementById("mikrofon-diagnostikk").hidden = true;
  document.getElementById("mikrofon-diagnostikk-tekst").textContent = "";
  oppdaterLyddiagnostikk();
  sanntidStoppgrunn = "";
  nullstillMikrofonNiva(true);
  document.getElementById("lydkilde").disabled = true;
  document.getElementById("transkripsjon-modell").disabled = true;
  sanntidSegmenter = [];
  sanntidSekunder  = 0;
  opptakStartet = Date.now();
  pcmBuffer        = [];
  document.getElementById("opptak-helse").hidden = true;
  document.getElementById("opptak-avbrudd").hidden = true;

  // Fjern eventuell tidligere nedlastingslenke
  const gammelLenke = document.getElementById("sanntid-nedlasting");
  if (gammelLenke) gammelLenke.remove();

  document.getElementById("sanntid-start-knapp").disabled = true;
  document.getElementById("sanntid-stopp-knapp").disabled = false;
  document.getElementById("sanntid-timer").style.display  = "inline";
  document.getElementById("sanntid-status").style.display = "flex";
  document.getElementById("modul-transkripsjon").style.display = "block";
  document.getElementById("sanntid-tomtilstand").hidden = true;
  document.getElementById("sanntid-tekst").style.display  = "block";
  document.getElementById("sanntid-knapper").style.display = "block";
  document.getElementById("sanntid-footer").style.display  = "block";
  settSanntidStatus("Kobler til …");

  sanntidTimer = setInterval(() => {
    oppdaterLyddiagnostikk();
    opptakLivssyklus?.check();
    sanntidSekunder = Math.floor((Date.now() - opptakStartet) / 1000);
    const m = Math.floor(sanntidSekunder / 60);
    const s = String(sanntidSekunder % 60).padStart(2, "0");
    document.getElementById("sanntid-timer-tekst").textContent = m + ":" + s;
  }, 1000);

  // Retryable HTTP chunks retain the audio independently of the connection.
  sanntidWs = new RecordingTransport({restored, request: appFetch,
    model: document.getElementById("transkripsjon-modell").value || null,
    speakers: Number(document.getElementById("n-talere-velger")?.value ?? 2)});
  if (sanntidWs.model) document.getElementById("transkripsjon-modell").value = sanntidWs.model;
  recordingArchive = sanntidWs;
  const socket = sanntidWs;
  visOpptakAvbrudd(socket.gaps || []);
  socket.onstate = message => settSanntidStatus(message);
  socket.oncoverage = (processed, captured) => {
    document.getElementById("sanntid-dekning").textContent =
      `${opptakTid(processed / 16000)} behandlet / ${opptakTid(captured / 16000)} tatt opp`;
  };
  socket.onfatal = message => {
    if (sanntidAktivt) stoppSanntid(message);
    else settSanntidStatus(message);
  };
  socket.onexpired = () => {
    if (recordingArchive === socket) {
      recordingArchive = null;
      if (recordingDownloadUrl) URL.revokeObjectURL(recordingDownloadUrl);
      recordingDownloadUrl = null;
      document.getElementById("sanntid-nedlasting")?.remove();
      settLydInngangAktivert(_lydInngangBekreftet);
    }
  };
  const connectedAt = Date.now();
  let lastMessageAt = null;
  let lastHeartbeatAt = null;
  let heartbeatCount = 0;
  sanntidWs.binaryType = "arraybuffer";

  sanntidWs.onopen = async () => {
    if (sanntidWs !== socket || !sanntidAktivt) return;
    settSanntidStatus("Tar opp …");
    try { await startAudioWorklet(); }
    catch {
      if (sanntidWs === socket && sanntidAktivt) stoppSanntid("Lydopptaket kunne ikke startes. Lagret lyd beholdes.");
    }

  };

  sanntidWs.onmessage = (evt) => {
    if (sanntidWs !== socket) return;
    lastMessageAt = Date.now();
    const data = JSON.parse(evt.data);
    if (data.type === "heartbeat") {
      lastHeartbeatAt = lastMessageAt;
      heartbeatCount++;
      if (Number.isSafeInteger(data.sequence) && socket.readyState === WebSocket.OPEN) {
        socket.send(JSON.stringify({ type: "heartbeat_ack", sequence: data.sequence }));
      }
      return;
    }
    if (data.type === "session") {
      socket.recordingId = data.recording_id;
      return;
    }
    if (data.type === "feil") {
      if (data.recoverable) settSanntidStatus(data.melding);
      else stoppSanntid("Feil: " + data.melding);
      return;
    }
    if (data.type === "segment" && data.tekst) {
      _aktivTranskripsjonskilde = "sanntid";
      // Audio chunk boundaries must not split an unfinished sentence.
      const boks = document.getElementById("sanntid-tekst");
      for (const seg of (data.segmenter || [{ tekst: data.tekst, taler: "SPEAKER_00" }])) {
        const innhold = (seg.tekst || "").trim();
        if (!innhold) continue;
        const taler = seg.taler || "SPEAKER_00";

        const siste = boks.lastElementChild;
        const sisteTekst = siste?.querySelector(".dialog-tekst");
        const overAvbrudd = (socket.gaps || []).some(gap =>
          gap.sample_offset / 16000 > Number(siste?.dataset.start) && gap.sample_offset / 16000 <= seg.start);
        if (sisteTekst && !overAvbrudd && siste.dataset.taler === taler && !erSetningsslutt(sisteTekst.textContent)) {
          sisteTekst.textContent += " " + innhold;
        } else {
          const div = document.createElement("div");
          div.className = "dialog-linje";
          div.dataset.taler = taler;
          div.dataset.start = seg.start;

          const brikke = document.createElement("div");
          brikke.className = `dialog-taler-brikke ${talerKlasse(taler)}`;
          brikke.textContent = talerNavn(taler);

          const høyre = document.createElement("div");
          const timestamp = document.createElement("time");
          timestamp.textContent = opptakTid(seg.start);
          timestamp.style.cssText = "display:block;font-size:.75rem;color:#555";
          høyre.appendChild(timestamp);
          const tekst = document.createElement("div");
          tekst.className = "dialog-tekst";
          tekst.textContent = innhold;
          høyre.appendChild(tekst);
          div.appendChild(brikke);
          div.appendChild(høyre);
          boks.appendChild(div);

          // Oppdater sanntid-rollerad med nye talere
          const unike = [...new Set(
            [...boks.querySelectorAll(".dialog-linje")].map(d => d.dataset.taler)
          )].sort();
          _byggTalerRad(unike, "sanntid-taler-rad", "sanntid");
        }
        boks.scrollTop = boks.scrollHeight;
      }
      settSanntidStatus("Tar opp …");
      _sjekkLiveReferatTerskel();
    }
  };

  sanntidWs.onerror = () => settSanntidStatus("WebSocket-feil", false);
  sanntidWs.onclose = (evt) => {
    if (sanntidWs !== socket) return;
    const avbrutt = sanntidAktivt;
    if (avbrutt && socket.recordingId) {
      const report = {
        recording_id: socket.recordingId,
        code: evt.code,
        elapsed_s: (Date.now() - connectedAt) / 1000,
        buffered_bytes: socket.bufferedAmount || 0,
        online: navigator.onLine !== false,
        visibility: document.visibilityState || "unknown",
        audio_state: audioCtx?.state || "unknown",
        was_clean: evt.wasClean === true,
        last_message_age_s: lastMessageAt === null ? null : Math.max(0, (Date.now() - lastMessageAt) / 1000),
        last_heartbeat_age_s: lastHeartbeatAt === null ? null : Math.max(0, (Date.now() - lastHeartbeatAt) / 1000),
        heartbeat_count: heartbeatCount,
      };
      // A separate HTTP request can report a failed WebSocket without audio or transcript data.
      console.warn("recording.browser_closed", report);
      appFetch("/diagnostics/recording-close", {
        method: "POST", headers: { "Content-Type": "application/json" },
        body: JSON.stringify(report), keepalive: true,
      }).catch(() => {});
    }
    sanntidWs = null;
    lastSystemstatus();
    if (avbrutt) settSanntidStatus("Prover igjen – lyden er lagret lokalt");
    else settSanntidStatus(sanntidStoppgrunn || "All lyd er behandlet", false);
  };
  if (restored.length) {
    sanntidAktivt = false;
    nullstillMikrofonNiva();
    document.getElementById("lydkilde").disabled = false;
    clearInterval(sanntidTimer);
    document.getElementById("sanntid-stopp-knapp").disabled = true;
    document.getElementById("sanntid-timer").style.display = "none";
    _tilbyNedlasting();
  }
}

async function startAudioWorklet() {
  // The browser converts the input track to this context's sample rate.
  audioCtx = new AudioContext({ sampleRate: 16000 });
  const context = audioCtx;
  const socket = sanntidWs;
  let lastGapKey = "";
  const captureMeetingId = currentMeetingId();
  opptakLivssyklus = new RecordingLifecycle({
    onstate: visOpptakHelse,
    ongaps: gaps => {
      const key = JSON.stringify(gaps.map(gap => ({...gap, duration_s: Math.floor(gap.duration_s)})));
      if (key === lastGapKey) return;
      lastGapKey = key;
      socket.setGaps(gaps);
      visOpptakAvbrudd(gaps);
    },
    report: report => {
      appFetch("/diagnostics/recording-capture", {
        method: "POST", headers: {"Content-Type": "application/json"},
        body: JSON.stringify({recording_id: socket.recordingId, meeting_id: captureMeetingId, ...report}), keepalive: true,
      }).catch(() => {});
    },
  });
  opptakLivssyklus.start(context, sanntidStream.getAudioTracks());
  // Resume before waiting for module loading, while the user gesture may still be available.
  opptakLivssyklus.resume();
  oppdaterLyddiagnostikk();

  await context.audioWorklet.addModule("/static/audio-processor.js");
  if (!sanntidAktivt || audioCtx !== context || sanntidWs !== socket) return;

  const kilde = audioCtx.createMediaStreamSource(sanntidStream);
  workletNode = new AudioWorkletNode(audioCtx, "audio-processor");

  workletNode.port.onmessage = (evt) => {
    if (!sanntidAktivt) return;
    const samples = evt.data;  // Float32Array
    opptakLivssyklus?.samples(samples.length);
    oppdaterMikrofonNiva(samples);
    for (let i = 0; i < samples.length; i++) pcmBuffer.push(samples[i]);

    // Send til server i batcher
    while (pcmBuffer.length >= PCM_SEND_SAMPLES) {
      const chunk = new Float32Array(pcmBuffer.splice(0, PCM_SEND_SAMPLES));
      if (sanntidWs && sanntidWs.readyState === WebSocket.OPEN) {
        sanntidWs.send(chunk.buffer);
      }
    }
  };

  kilde.connect(workletNode);
  workletNode.connect(audioCtx.destination);
}

function visOpptakHelse(state) {
  const box = document.getElementById("opptak-helse");
  box.hidden = !state.active;
  box.dataset.paused = String(state.paused);
  document.getElementById("opptak-helse-tekst").textContent = state.ended
    ? "Mikrofonen er frakoblet. Stopp og start et nytt opptak."
    : state.paused ? "Lydopptaket er avbrutt. Venter på lyd."
    : state.wake === "held" ? "Skjermen holdes våken under opptak."
    : "Skjermen kan gå i dvale. Hold siden synlig og enheten ulåst under opptak.";
  document.getElementById("opptak-fortsett").hidden = !state.active || !state.paused || state.ended;
}

function visOpptakAvbrudd(gaps) {
  const box = document.getElementById("opptak-avbrudd");
  box.hidden = !gaps.length;
  if (!gaps.length) return;
  const last = gaps.at(-1);
  box.textContent = `${gaps.length} mulige lydavbrudd. Siste ved ${opptakTid(last.elapsed_start_s)} (ca. ${Math.ceil(last.duration_s)} s). ` +
    "Lyd kan mangle. Tidsstempler og lydfil følger fanget lyd, ikke medgått møtetid.";
}

async function fortsettOpptak() {
  if (sanntidAktivt) await opptakLivssyklus?.resume(true);
}

function stoppSanntid(grunn = "") {
  if (grunn) sanntidStoppgrunn = grunn;
  sanntidAktivt = false;
  opptakLivssyklus?.stop();
  opptakLivssyklus = null;
  nullstillMikrofonNiva();
  document.getElementById("lydkilde").disabled = false;
  clearInterval(sanntidTimer);

  // Send eventuell rest-buffer
  if (pcmBuffer.length > 0 && sanntidWs && sanntidWs.readyState === WebSocket.OPEN) {
    const rest = new Float32Array(pcmBuffer.splice(0));
    sanntidWs.send(rest.buffer);
  }

  // Rydd opp AudioWorklet
  if (workletNode) { workletNode.disconnect(); workletNode = null; }
  if (audioCtx)    { audioCtx.close(); audioCtx = null; }

  if (sanntidStream) {
    sanntidStream.getTracks().forEach(t => t.stop());
    oppdaterLyddiagnostikk();
    sanntidStream = null;
  }

  // Be server om å flush VAD-buffer – behold WS åpen til server lukker
  if (sanntidWs && sanntidWs.readyState === WebSocket.OPEN) {
    sanntidWs.send(JSON.stringify({ type: "stopp" }));
    // Ikke null-still sanntidWs her – server kan sende siste segment(er) før den lukker
  }

  document.getElementById("sanntid-start-knapp").disabled = recordingArchive !== null;
  document.getElementById("sanntid-stopp-knapp").disabled = true;
  document.getElementById("sanntid-timer").style.display  = "none";
  settSanntidStatus(sanntidStoppgrunn || "Avslutter …");
  if (recordingArchive) _tilbyNedlasting();
}

function _tilbyNedlasting() {
  document.getElementById("sanntid-nedlasting")?.remove();
  const div  = document.createElement("div");
  div.id = "sanntid-nedlasting";
  div.style.cssText = "margin-top:.75rem; padding:.75rem 0; border-top:1px solid #ddd; font-size:.875rem; display:flex; flex-wrap:wrap; align-items:center; gap:.75rem;";
  div.innerHTML = `
    <button type="button" class="knapp knapp-sekundær" onclick="lastNedOpptak()">Last ned lyd</button>
    <button type="button" class="knapp knapp-sekundær" onclick="slettOpptak()">Slett lokal lyd</button>
    <button type="button" class="knapp knapp-sekundær" onclick="lastNedAvbruddslogg()" ${recordingArchive?.gaps?.length ? "" : "hidden"}>Last ned avbruddslogg</button>
    <span style="flex-basis:100%">Utløper etter 8 timer; opprydding ved neste besøk hvis siden er lukket. Nedlastede filer beholdes.</span>
  `;
  document.getElementById("opptak-handlinger").appendChild(div);
}

function lastNedAvbruddslogg() {
  if (!recordingArchive?.gaps?.length) return;
  const url = URL.createObjectURL(new Blob([JSON.stringify({
    timeline: "captured_audio", possible_gaps: recordingArchive.gaps,
  }, null, 2)], {type: "application/json"}));
  const link = document.createElement("a");
  link.href = url;
  link.download = "opptak-avbrudd.json";
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

async function lastNedOpptak() {
  if (!recordingArchive) return;
  try {
    const archive = recordingArchive;
    const blob = await archive.wav();
    if (recordingArchive !== archive) return;
    if (recordingDownloadUrl) URL.revokeObjectURL(recordingDownloadUrl);
    recordingDownloadUrl = URL.createObjectURL(blob);
    const link = document.createElement("a");
    link.href = recordingDownloadUrl;
    link.download = `opptak_${new Date().toISOString().slice(0, 10)}.wav`;
    link.click();
  } catch { settSanntidStatus("Kunne ikke laste ned lyden. Den lokale kopien er beholdt."); }
}

async function slettOpptak() {
  if (sanntidAktivt || !recordingArchive) return;
  if (!confirm("Slette lokal lyd og avbryte eventuell ventende behandling? Teksten beholdes.")) return;
  try {
    await recordingArchive.dispose();
    recordingArchive = null;
    sanntidWs = null;
    if (recordingDownloadUrl) URL.revokeObjectURL(recordingDownloadUrl);
    recordingDownloadUrl = null;
    document.getElementById("sanntid-nedlasting")?.remove();
    document.getElementById("opptak-avbrudd").hidden = true;
    settLydInngangAktivert(_lydInngangBekreftet);
    settSanntidStatus("Lokal lyd slettet");
  } catch { settSanntidStatus("Kunne ikke slette lokal lyd. Prov igjen."); }
}

async function gjenopprettLokalLyd() {
  if (recordingArchive || sanntidAktivt) return;
  const archive = new RecordingArchive();
  try {
    await archive.open();
    const rows = await archive.all();
    archive.db.close();
    if (!rows.length || recordingArchive || sanntidAktivt) return;
    const session = rows[0].session;
    const div = document.createElement("div");
    div.id = "sanntid-gjenopprett";
    const button = document.createElement("button");
    button.textContent = "Gjenopprett midlertidig opptak";
    button.onclick = async () => {
      div.remove();
      await startSanntid(rows.filter(row => row.session === session));
    };
    div.appendChild(button);
    document.getElementById("opptak-handlinger").appendChild(div);
  } catch { /* Recording startup reports storage failures before capturing audio. */ }
}

if (typeof indexedDB !== "undefined") gjenopprettLokalLyd();

function settSanntidStatus(tekst) {
  document.getElementById("sanntid-status-tekst").textContent = tekst;
  document.getElementById("sanntid-status").style.display = tekst === "Tar opp …" ? "none" : "flex";
  document.getElementById("sanntid-timer").title = "Opptak pågår";
}

function kopierSanntidTekstRaw() {
  const boks = document.getElementById("sanntid-tekst");
  const linjer = [];
  boks.querySelectorAll(".dialog-linje").forEach(div => {
    const navn = talerNavn(div.dataset.taler);
    const tekst = div.querySelector(".dialog-tekst")?.textContent || "";
    linjer.push(`${navn}: ${tekst}`);
  });
  return linjer.join("\n");
}

function kopierSanntidTekst(knapp) {
  return kopierTilUtklippstavle(kopierSanntidTekstRaw(), knapp);
}

function nullstillSanntid() {
  if (sanntidAktivt) return;
  if (recordingArchive) {
    settSanntidStatus("Slett lokal lyd før du nullstiller transkripsjonen.");
    return;
  }
  resetMeetingId();
  _aktivTranskripsjonskilde = null;
  document.getElementById("sanntid-tekst").innerHTML = "";
  document.getElementById("sanntid-taler-rad").innerHTML = "";
  document.getElementById("modul-transkripsjon").style.display = "none";
  document.getElementById("sanntid-knapper").style.display = "none";
  document.getElementById("sanntid-footer").style.display = "none";
  document.getElementById("sanntid-tomtilstand").hidden = false;
  // Skjul referat-panelet hvis det vises fra sanntid
  document.getElementById("referat-panel").style.display = "none";
  document.getElementById("referat-tekst").dataset.complete = "false";
  // Avbryt evt. pågående live-referat og nullstill tilstand
  referatComparison.reset();
  liveReferatComparison.reset();
  _visReferatAdvarsler("referat-advarsler");
  _visReferatAdvarsler("live-referat-advarsler");
  if (_liveReferatReader) { try { _liveReferatReader.cancel(); } catch {} }
  _liveReferatOppdaterer = false;
  _liveReferatOrdTalt    = 0;
  _liveReferatTekst      = "";
  _liveReferatAktivt     = true;
  document.getElementById("live-referat-wrap").style.display = "none";
  document.getElementById("live-referat-body").style.display = "none";
  document.getElementById("live-referat-tekst").innerHTML =
    '<span class="live-referat-tom">Utkast vises her etter ca. 2–3 minutters tale …</span>';
  document.getElementById("live-referat-status").textContent = "";
  document.getElementById("live-referat-puls").style.display = "none";
  document.getElementById("live-referat-auto-knapp").textContent = "⏸ Pause auto";
}

// ============================================================
// MØTEREFERAT OG SAMMENDRAG – AI-proxy
// ============================================================

function _hentTranskripsjonTekst(kilde) {
  if (kilde === "batch") {
    // Fra batch-resultat: bruk formatert dialog (taler: tekst)
    const container = document.getElementById("dialog-container");
    const linjer = [];
    container.querySelectorAll(".dialog-linje").forEach(div => {
      const navn = talerNavn(div.dataset.taler);
      const tekst = div.querySelector(".dialog-tekst")?.textContent || "";
      if (tekst.trim()) linjer.push(`${navn}: ${tekst.trim()}`);
    });
    return linjer.join("\n");
  } else {
    // Fra sanntid: samme som kopierSanntidTekstRaw
    return kopierSanntidTekstRaw();
  }
}

function _visReferatPanel(tittel) {
  const panel = document.getElementById("referat-panel");
  const boks = document.getElementById("referat-tekst");
  const harReferat = boks.dataset.complete === "true";
  panel.dataset.pendingTitle = tittel;
  panel.style.display = "block";
  panel.setAttribute("aria-busy", "true");
  if (!harReferat) document.getElementById("referat-panel-tittel").textContent = tittel;
  document.getElementById("referat-feil").hidden = true;
  document.getElementById("referat-laster").style.display = "flex";
  document.getElementById("referat-laster-tekst").textContent = "Kobler til …";
  document.getElementById("referat-progress-wrap").style.display = "none";
  document.getElementById("referat-progress-bar").style.width = "0%";
  if (!harReferat) {
    boks.style.display = "none";
    boks.textContent = "";
    document.getElementById("referat-footer").style.display = "none";
  }
  setTimeout(() => panel.scrollIntoView({ behavior: "smooth", block: "start" }), 50);
}

function oppdaterReferatEditor() {
  const tekst = document.getElementById("referat-redigert").value;
  document.getElementById("referat-redigert-kopier").disabled = !tekst.trim();
  document.getElementById("referat-editor-status").textContent = "";
}

async function kopierRedigertReferat(knapp) {
  const tekst = document.getElementById("referat-redigert").value;
  if (!tekst.trim()) return;
  const status = document.getElementById("referat-editor-status");
  const copied = await kopierTilUtklippstavle(tekst, knapp);
  status.textContent = copied ? "Kopiert" : "Kunne ikke kopiere. Marker teksten og kopier manuelt.";
}

let _referatProgressTimer = null;

function _startReferatProgress(estimertSek, modell) {
  document.getElementById("referat-progress-wrap").style.display = "block";
  const bar = document.getElementById("referat-progress-bar");
  const lasterTekst = document.getElementById("referat-laster-tekst");
  const start = Date.now();
  if (_referatProgressTimer) clearInterval(_referatProgressTimer);
  _referatProgressTimer = setInterval(() => {
    const elapsed = (Date.now() - start) / 1000;
    const pct = Math.min((elapsed / estimertSek) * 100, 95);
    bar.style.width = pct + "%";
    const gjenst = Math.max(0, Math.round(estimertSek - elapsed));
    lasterTekst.textContent = gjenst > 0
      ? `Genererer … (~${gjenst} sek igjen)`
      : "Fullfører …";
  }, 500);
}

function _stopReferatProgress() {
  if (_referatProgressTimer) { clearInterval(_referatProgressTimer); _referatProgressTimer = null; }
  document.getElementById("referat-progress-bar").style.width = "100%";
  setTimeout(() => { document.getElementById("referat-progress-wrap").style.display = "none"; }, 400);
}

function _visReferatStream(tekst) {
  const boks = document.getElementById("referat-tekst");
  if (boks.dataset.complete === "true") return;
  boks.classList.remove("llm-utilgjengelig");
  boks.style.color = "";
  boks.textContent = tekst;   // rå tekst under generering
  boks.style.display = "block";
}

function _visReferatAdvarsler(id, warnings = []) {
  const box = document.getElementById(id);
  const messages = Array.isArray(warnings) ? warnings.filter(value => typeof value === "string" && value.trim()) : [];
  box.textContent = messages.join("\n");
  box.hidden = messages.length === 0;
}

function _visReferatResultat(tekst, modell, warnings = [], prompt = null) {
  _stopReferatProgress();
  _visReferatAdvarsler("referat-advarsler", warnings);
  referatComparison.update(tekst);
  const panel = document.getElementById("referat-panel");
  panel.setAttribute("aria-busy", "false");
  if (panel.dataset.pendingTitle) document.getElementById("referat-panel-tittel").textContent = panel.dataset.pendingTitle;
  document.getElementById("referat-feil").hidden = true;
  document.getElementById("referat-laster").style.display = "none";
  const boks = document.getElementById("referat-tekst");
  boks.classList.remove("llm-utilgjengelig");
  boks.style.color = "";
  boks.innerHTML = tekst
    .replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;")
    .replace(/\*\*(.+?)\*\*/g, "<strong>$1</strong>")
    .replace(/^(#{1,3}) (.+)$/gm, (_, h, t) => `<strong>${t}</strong>`)
    .replace(/\n/g, "<br>");
  boks.style.display = "block";
  boks.dataset.complete = "true";
  const footer = document.getElementById("referat-footer");
  footer.style.display = "flex";
  document.getElementById("referat-modell-info").textContent = `Modell: ${modell}`
    + (prompt ? ` · ${prompt.title}` : "");
}

function _visReferatFeil(melding) {
  _stopReferatProgress();
  document.getElementById("referat-panel").setAttribute("aria-busy", "false");
  document.getElementById("referat-laster").style.display = "none";
  const boks = document.getElementById("referat-tekst");
  if (boks.dataset.complete === "true") {
    const feil = document.getElementById("referat-feil");
    feil.textContent = melding;
    feil.hidden = false;
    return;
  }
  boks.classList.remove("llm-utilgjengelig");
  boks.textContent = melding;
  boks.style.color = "#ba3a26";
  boks.style.display = "block";
}

function _visLlmUtilgjengelig(melding) {
  if (document.getElementById("referat-tekst").dataset.complete === "true") {
    _visReferatFeil(melding || "AI-modellen er ikke tilgjengelig nå. Prøv igjen senere.");
    return;
  }
  _stopReferatProgress();
  document.getElementById("referat-laster").style.display = "none";
  const boks = document.getElementById("referat-tekst");
  boks.classList.add("llm-utilgjengelig");
  boks.style.color = "";
  boks.textContent = melding || "AI-modellen er ikke tilgjengelig nå. Prøv igjen senere.";
  boks.style.display = "block";
}

function _valgtReferatScenario() {
  return document.getElementById("referat-scenario")?.value || "basis_0_4";
}

function oppdaterReferatMal() {
  document.getElementById("referat-egne-instruksjoner").hidden = _valgtReferatScenario() !== "egendefinert";
  document.getElementById("referat-avgrensning").hidden = _valgtReferatScenario() !== "veiledermote";
  document.getElementById("veileder-variant-valg").hidden = _valgtReferatScenario() !== "veiledermote";
  oppdaterMoteBekreftelse();
  document.getElementById("referat-mal-status").textContent = "";
  globalThis.meetingWorkspace?.syncPrompt();
}

function _referatValg(visFeil = true) {
  const scenario = _valgtReferatScenario();
  if (scenario === "veiledermote") return {
    scenario,
    veileder_variant: document.getElementById("veileder-variant").value || "oppfolging",
    begrenset_referat: document.getElementById("paragraf14-hake").checked,
  };
  if (scenario !== "egendefinert") {
    if (globalThis.meetingWorkspace && !meetingWorkspace.validate(visFeil)) return null;
    const overrides = globalThis.meetingWorkspace?.overrides();
    return { scenario, ...(overrides ? {overrides} : {}) };
  }
  const instruksjoner = document.getElementById("referat-instruksjoner").value.trim();
  if (!instruksjoner) {
    document.getElementById("referat-mal-status").textContent = "Skriv egne instruksjoner før du lager referatet.";
    return null;
  }
  document.getElementById("referat-mal-status").textContent = "";
  return { scenario, instruksjoner };
}

function _referatValgTittel(valg) {
  const tittel = valg.begrenset_referat ? "Begrenset §14a-referat" : _referatScenarioTittel(valg.scenario);
  if (valg.scenario !== "veiledermote") return tittel;
  const variant = valg.veileder_variant === "kartlegging" ? "Kartlegging" : "Oppfølging";
  return tittel + " – " + variant;
}

function _oppdaterReferatValgLaas() {
  const laast = _referatGenererer || _liveReferatOppdaterer;
  document.getElementById("referat-scenario").disabled = laast;
  document.getElementById("paragraf14-hake").disabled = laast;
  document.getElementById("veileder-variant").disabled = laast;
  const model = document.getElementById("referat-modell");
  model.disabled = laast || model.dataset.choices !== "multiple";
  globalThis.meetingWorkspace?.setBusy(laast);
}

function hentReferatFraArbeidsflate() {
  const kilde = document.querySelector(".app-main-grid").dataset.lydkilde || "batch";
  return _valgtReferatScenario() === "sammendrag" ? hentSammendrag(kilde) : hentReferat(kilde);
}

function _referatScenarioTittel(scenarioId) {
  const titler = {
    basis_0_4: "Basis 0.4",
    basis_0_3: "Basis 0.3",
    utfyllende_0_4: "Utfyllende 0.4",
    utfyllende_0_3: "Utfyllende 0.3",
    basis_0_2: "Basis 0.2",
    utfyllende_0_2: "Utfyllende 0.2",
    basis_0_1: "Basis 0.1",
    utfyllende_0_1: "Utfyllende 0.1",
    minimalt_sammendrag: "Minimalt sammendrag",
    utfyllende_sammendrag: "Utfyllende sammendrag",
    sammendrag: "Kort NAV-sammendrag",
    generelt_mote: "Generelt referat",
    veiledermote: "Veilederreferat",
    samarbeidsmote: "Samarbeidsreferat",
    egendefinert: "Egendefinert",
  };
  if (titler[scenarioId]) return titler[scenarioId];
  return _referatScenarier.find(scenario => scenario.id === scenarioId)?.tittel || "Møtereferat";
}

async function _genererLlmJobb(handling, payload, onProgress, signal) {
  const model = document.getElementById("referat-modell").value;
  payload = {...payload, ...(model ? {modell: model} : {})};
  globalThis.meetingWorkspace?.captureRequest(payload);
  const feedbackAudio = feedbackAudioSource(_aktivTranskripsjonskilde);
  const key = crypto.randomUUID();
  const submitUrl = `/llm/handlinger/${handling}/jobber/${key}`;
  const jobMeetingId = currentMeetingId();
  let accepted = false;
  while (true) {
    signal?.throwIfAborted();
    const controller = new AbortController();
    const abort = () => controller.abort();
    signal?.addEventListener("abort", abort, {once: true});
    const timeout = setTimeout(() => controller.abort(), 20000);
    let state;
    try {
      const res = await appFetch(accepted ? `/llm/jobber/${key}` : submitUrl, {
        ...(accepted ? {} : {method: "POST", headers: {"Content-Type": "application/json", "X-Meeting-ID": jobMeetingId}, body: JSON.stringify(payload)}),
        cache: "no-store", signal: controller.signal,
      });
      if (res.redirected || res.headers?.get("content-type")?.includes("text/html")) {
        state = {status: "feil", melding: "Innloggingen er utløpt. Logg inn på nytt."};
      } else if (res.status === 401) {
        onProgress("Innlogging kreves. Genereringen venter på ny innlogging …");
      } else if (res.status === 403) {
        state = {status: "feil", melding: "Innlogging kreves. Logg inn på nytt."};
      } else if (!res.ok && [429, 502, 503, 504].includes(res.status)) {
        onProgress("Venter på tilkobling. Genereringen fortsetter automatisk …");
      } else {
        state = await res.json();
        if (!res.ok) state = {status: "feil", melding: typeof state.detail === "string" ? state.detail : "Kunne ikke hente genereringen. Prøv igjen."};
        else accepted = true;
      }
    } catch {
      signal?.throwIfAborted();
      onProgress("Tilkoblingen ble avbrutt. Kobler til igjen …");
    } finally {
      clearTimeout(timeout);
      signal?.removeEventListener("abort", abort);
    }
    await sessionAccess.waitForAuthentication(signal);
    if (state?.status === "ferdig") {
      globalThis.sessionFeedback?.capture(key, payload, state, feedbackAudio);
      return state;
    }
    if (state?.status === "feil") throw new Error(state.melding);
    if (state?.melding) onProgress(state.melding);
    await new Promise(resolve => setTimeout(resolve, 1500));
  }
}

let _referatGenererer = false;

async function _streamReferat(endepunkt, tekst, tittel, ekstra = {}) {
  _referatGenererer = true;
  _oppdaterReferatValgLaas();
  try {
    const action = endepunkt === "/sammendrag/stream" ? "sammendrag" : "referat";
    const data = await _genererLlmJobb(action, {transkripsjon: tekst, ...ekstra}, melding => {
      if (_referatProgressTimer) clearInterval(_referatProgressTimer);
      _referatProgressTimer = null;
      document.getElementById("referat-progress-wrap").style.display = "none";
      document.getElementById("referat-laster-tekst").textContent = melding;
    });
    _visReferatResultat(data.tekst, data.modell, data.advarsler, data.prompt);
  } finally {
    _referatGenererer = false;
    _oppdaterReferatValgLaas();
  }
}

async function hentSammendrag(kilde = "sanntid") {
  if (_referatGenererer) return;
  const tekst = _hentTranskripsjonTekst(kilde);
  if (!tekst.trim()) { alert("Ingen transkripsjon å oppsummere ennå."); return; }
  _visReferatPanel("Sammendrag");
  document.getElementById("referat-panel").scrollIntoView({ behavior: "smooth", block: "start" });
  try {
    await _streamReferat("/sammendrag/stream", tekst, "📋 Løpende sammendrag");
  } catch (err) {
    _visReferatFeil(err.message);
  }
}

async function hentReferat(kilde) {
  if (_referatGenererer) return;
  const tekst = _hentTranskripsjonTekst(kilde);
  if (!tekst.trim()) { alert("Ingen transkripsjon å generere referat fra."); return; }
  const valg = _referatValg();
  if (!valg) return;
  const scenario = valg.scenario;
  const tittel = "📝 " + _referatValgTittel(valg);
  _visReferatPanel(tittel);
  document.getElementById("referat-panel").scrollIntoView({ behavior: "smooth", block: "start" });
  try {
    await _streamReferat("/referat/stream", tekst, tittel, valg);
  } catch (err) {
    _visReferatFeil(err.message);
  }
}

function kopierReferat(knapp) {
  const boks = document.getElementById("referat-tekst");
  // Hent ren tekst (uten HTML-tagger)
  return kopierTilUtklippstavle(boks.innerText || boks.textContent, knapp);
}

let handlingStatusTimer = null;
let kopieringSekvens = 0;
const knappFeedbackTimers = new WeakMap();
const kopiFeedbackTimers = new WeakMap();

document.addEventListener("click", event => {
  const knapp = event.target.closest?.("button");
  if (!knapp || knapp.disabled) return;
  clearTimeout(knappFeedbackTimers.get(knapp));
  knapp.dataset.interacted = "true";
  knappFeedbackTimers.set(knapp, setTimeout(() => { delete knapp.dataset.interacted; }, 700));
});

async function kopierTilUtklippstavle(tekst, knapp) {
  const sequence = ++kopieringSekvens;
  const status = document.getElementById("handling-status");
  clearTimeout(handlingStatusTimer);
  status.hidden = false;
  status.dataset.outcome = "pending";
  status.textContent = "Kopierer …";
  if (knapp) {
    clearTimeout(kopiFeedbackTimers.get(knapp));
    knapp.setAttribute("aria-busy", "true");
    delete knapp.dataset.feedback;
  }
  let copied = false;
  let message;
  try {
    if (!tekst?.trim()) {
      message = "Ingen tekst å kopiere.";
    } else {
      await navigator.clipboard.writeText(tekst);
      copied = true;
      message = "Kopiert til utklippstavlen";
    }
  } catch {
    message = "Kunne ikke kopiere. Marker teksten og kopier manuelt.";
  } finally {
    if (sequence === kopieringSekvens) {
      status.textContent = message;
      status.dataset.outcome = copied ? "success" : "error";
      handlingStatusTimer = setTimeout(() => { status.hidden = true; }, 5000);
    }
    if (knapp) {
      knapp.setAttribute("aria-busy", "false");
      knapp.dataset.feedback = copied ? "success" : "error";
      kopiFeedbackTimers.set(knapp, setTimeout(() => { delete knapp.dataset.feedback; }, 5000));
    }
  }
  return copied;
}

// ── Systemstatus (lastes ved sideoppstart) ───────────────────────────────────
function _statusChip(label, tekst, status) {
  const tryggTekst = String(tekst).replace(/[&<>"']/g, tegn => ({
    "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;",
  })[tegn]);
  return `<span class="status-chip status-chip--${status}"><b>${label}</b> ${tryggTekst}</span>`;
}

function _statusKlasse(status) {
  if (status === "ok") return "ok";
  if (status === "starting" || status === "degraded") return "venter";
  if (status === "missing_model" || status === "unauthorized" || status === "unavailable") return "feil";
  return "ukjent";
}

function _statusTekst(status) {
  return {
    ok: "klar",
    starting: "starter",
    degraded: "begrenset",
    missing_model: "modell mangler",
    unauthorized: "auth-feil",
    unavailable: "nede",
    unknown: "ukjent",
  }[status] || "ukjent";
}

function _oppdaterKapabilitetVarsel(status) {
  const el = document.getElementById("kapabilitet-varsel");
  if (!el) return;

  const meldinger = [];
  if (status.transcription?.status && !["ok", "starting"].includes(status.transcription.status)) {
    meldinger.push(status.transcription.message || "Transkripsjon er ikke tilgjengelig nå.");
  }
  if (status.llm?.status && status.llm.status !== "ok") {
    meldinger.push(status.llm.message || "Referat og sammendrag er ikke tilgjengelig nå.");
  }
  if (status.diarization?.status === "degraded") {
    meldinger.push(status.diarization.message || "Talerskille kan være begrenset.");
  }

  if (!meldinger.length) {
    el.style.display = "none";
    el.textContent = "";
    return;
  }

  el.textContent = meldinger.join(" ");
  el.classList.toggle(
    "kapabilitet-varsel--feil",
    status.transcription?.status === "unavailable"
      || status.llm?.status === "unavailable"
      || status.llm?.status === "unauthorized"
  );
  el.style.display = "block";
}

function _oppdaterModellvalg(id, state, locked) {
  const select = document.getElementById(id);
  const choices = state?.selectable_models;
  if (!select || !choices?.length) return;
  const selected = select.value || state.model;
  const labels = {"nordlyd-qwen06b-preview": "Nordlyd Qwen 0.6B (preview)", "nb-whisper-large": "NB-Whisper Large", "nb-whisper-small": "NB-Whisper Small",
    "borealis-12b": "Borealis 12B", "borealis-4b": "Borealis 4B"};
  select.innerHTML = "";
  for (const model of choices) {
    const option = document.createElement("option");
    option.value = model;
    option.textContent = labels[model] || model;
    option.disabled = state.backend !== "local" && Array.isArray(state.available_models)
      && !state.available_models.includes(model);
    select.appendChild(option);
  }
  select.value = choices.includes(selected) ? selected : state.model;
  select.dataset.choices = choices.length > 1 ? "multiple" : "single";
  select.disabled = locked || choices.length < 2;
  // Availability advertised by the gateway is not an inference health probe.
  if (select.value !== state.model && ["ok", "missing_model"].includes(state.status)) {
    state.status = state.available_models?.includes(select.value) ? "ok" : "missing_model";
    state.message = state.status === "ok" ? "" : "Valgt modell er ikke tilgjengelig";
  }
  state.model = select.value;
}

async function lastSystemstatus() {
  const el = document.getElementById("systeminfo-footer");
  try {
    const res = await appFetch("/system/status");
    if (res.status === 401) {
      if (el) el.innerHTML = _statusChip("Innlogging", "kreves", "feil");
      const compact = document.getElementById("workspace-service-status");
      if (compact) compact.textContent = "Systemstatus · innlogging kreves";
      return;
    }
    if (!res.ok) throw new Error("HTTP " + res.status);
    const status = await res.json();
    const compact = document.getElementById("workspace-service-status");
    if (compact) compact.textContent = [status.api, status.transcription, status.llm, status.diarization]
      .every(service => service?.status === "ok") ? "Systemstatus · tilgjengelig" : "Systemstatus · krever oppmerksomhet";
    _oppdaterModellvalg("transkripsjon-modell", status.transcription,
      sanntidAktivt || sanntidWs?.readyState === 1);
    _oppdaterModellvalg("referat-modell", status.llm, _referatGenererer || _liveReferatOppdaterer);

    _settTranskripsjonTilgjengelig(
      ["ok", "starting"].includes(status.transcription?.status),
      status.transcription?.message,
    );
    _settLlmHandlingerTilgjengelig(status.llm?.status === "ok", status.llm?.message);
    _oppdaterKapabilitetVarsel(status);

    if (el) {
      el.innerHTML = [
        _statusChip("API", _statusTekst(status.api?.status), _statusKlasse(status.api?.status)),
        _statusChip(
          "Transkripsjon",
          `${_statusTekst(status.transcription?.status)} · ${status.transcription?.model || "ukjent modell"}`,
          _statusKlasse(status.transcription?.status),
        ),
        _statusChip(
          "LLM",
          `${_statusTekst(status.llm?.status)} · ${status.llm?.model || "ukjent modell"}`,
          _statusKlasse(status.llm?.status),
        ),
        _statusChip("Talerskille", _statusTekst(status.diarization?.status), _statusKlasse(status.diarization?.status)),
      ].join("");
    }
  } catch {
    const compact = document.getElementById("workspace-service-status");
    if (compact) compact.textContent = "Systemstatus · kunne ikke sjekkes";
    _settTranskripsjonTilgjengelig(false, "App-status kunne ikke sjekkes");
    _settLlmHandlingerTilgjengelig(false, "App-status kunne ikke sjekkes");
    _oppdaterKapabilitetVarsel({
      transcription: { status: "unavailable", message: "App-status kunne ikke sjekkes." },
      llm: { status: "unavailable", message: "Referatstatus kunne ikke sjekkes." },
    });
    if (el) {
      el.innerHTML = [
        _statusChip("API", "ukjent", "ukjent"),
        _statusChip("Transkripsjon", "ukjent", "ukjent"),
        _statusChip("LLM", "ukjent", "ukjent"),
      ].join("");
    }
  }
}

function kortNavn(sti) {
  return sti.split("/").pop();
}

lastReferatScenarier();
lastSystemstatus();
setInterval(lastSystemstatus, 30000);
if (typeof MeetingWorkspace !== "undefined") globalThis.meetingWorkspace = new MeetingWorkspace();

if (typeof SessionFeedback !== "undefined") {
  globalThis.sessionFeedback = new SessionFeedback({
    root: document.getElementById("session-feedback"), request: appFetch,
    launcher: document.querySelector("[data-open-feedback]"), audio: feedbackAudioSource,
    currentTarget: () => _aktivTranskripsjonskilde || (recordingArchive && !recordingArchive.disposed ? "sanntid" : null),
    transcript: target => target === "batch" || target === "sanntid" ? _hentTranskripsjonTekst(target) : "",
  });
  globalThis.sessionFeedback.load();
}

function feedbackAudioSource(target) {
  if (target === "batch" && _feedbackBatchAudio) {
    const file = _feedbackBatchAudio;
    return {label: "Den opprinnelige lydfilen fra denne transkripsjonen deles i sin helhet.", read: async () => file};
  }
  if (target === "sanntid" && recordingArchive && !recordingArchive.disposed) {
    const archive = recordingArchive;
    return {label: "Opptaket hentes direkte fra nettleserlagringen. Du trenger ikke laste ned eller velge fil. Hele opptaket deles, også tale etter at referatet ble laget. Stopp opptaket før du sender.", read: async () => {
      if (archive.disposed || !archive.stopped) throw new Error("Opptaket er ikke tilgjengelig eller er fortsatt aktivt.");
      return archive.wav();
    }};
  }
  return null;
}
