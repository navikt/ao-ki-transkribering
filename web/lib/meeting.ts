const STORAGE_KEY = "transkriberit.meetingId";

let meetingId: string | null = null;
let loaded = false;

function load() {
  if (loaded || typeof window === "undefined") return;
  loaded = true;
  try { meetingId = sessionStorage.getItem(STORAGE_KEY); } catch { /* storage may be blocked */ }
}

export function currentMeetingId(): string {
  load();
  if (!meetingId) {
    meetingId = crypto.randomUUID();
    try { sessionStorage.setItem(STORAGE_KEY, meetingId); } catch { /* storage may be blocked */ }
  }
  return meetingId;
}

export function resetMeetingId() {
  load();
  meetingId = null;
  try { sessionStorage.removeItem(STORAGE_KEY); } catch { /* storage may be blocked */ }
}
