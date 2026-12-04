import { proxyToBackend } from "@/lib/server/proxy";

export const dynamic = "force-dynamic";

// The backend's password-gate login form.
export const GET = proxyToBackend;
export const POST = proxyToBackend;
