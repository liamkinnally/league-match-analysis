import "server-only";
import { createHmac } from "node:crypto";
import { isIP } from "node:net";
import { isSamplePreview } from "./preview-mode";

const providerAdmissionHeader = "X-League-Provider-Admission";

function serviceToken(): string | undefined {
  const token = process.env.BACKEND_SERVICE_TOKEN;
  const required = process.env.BACKEND_AUTH_REQUIRED === "true" || process.env.VERCEL === "1";
  if (!token) {
    if (required) throw new Error("BACKEND_SERVICE_TOKEN_NOT_CONFIGURED");
    return undefined;
  }
  if (token.length < 32 || !/^[\x21-\x7e]+$/.test(token)) {
    throw new Error("BACKEND_SERVICE_TOKEN_INVALID");
  }
  return token;
}

function backendUrl(path: string): URL {
  if (!path.startsWith("/") || path.startsWith("//") || path.includes("\\")
      || /[\u0000-\u001f\u007f]/.test(path) || /(^|\/)\.\.?($|[/?#])/.test(path)) {
    throw new Error("BACKEND_PATH_INVALID");
  }
  const configured = process.env.BACKEND_URL;
  if (!configured) throw new Error("BACKEND_URL_NOT_CONFIGURED");
  const origin = new URL(configured);
  if (!/^https?:$/.test(origin.protocol) || origin.username || origin.password
      || (process.env.VERCEL === "1" && origin.protocol !== "https:")) {
    throw new Error("BACKEND_URL_INVALID");
  }
  const resolved = new URL(path, origin.origin);
  if (resolved.origin !== origin.origin) throw new Error("BACKEND_PATH_INVALID");
  return resolved;
}

function providerAdmission(request: Request, token: string): string {
  const forwarded = request.headers.get("x-vercel-forwarded-for");
  if (process.env.VERCEL === "1"
      && (!forwarded || forwarded.trim() !== forwarded || forwarded.includes(",") || isIP(forwarded) === 0)) {
    throw new Error("PROVIDER_CALLER_UNAVAILABLE");
  }
  // Vercel owns x-vercel-forwarded-for. Private local runtimes share a deliberately
  // conservative identity because they have no trusted public client boundary.
  const caller = process.env.VERCEL === "1" ? forwarded!.toLowerCase() : "private-runtime";
  const id = createHmac("sha256", token).update(`league-analysis-caller:v1:${caller}`).digest("hex");
  const signature = createHmac("sha256", token)
    .update(`league-analysis-provider-admission:v1:${id}`).digest("hex");
  return `v1.${id}.${signature}`;
}

async function fetchBackend(path: string, init: RequestInit, token: string | undefined,
                            admission: string | undefined): Promise<Response> {
  if (isSamplePreview()) throw new Error("BACKEND_DISABLED_IN_SAMPLE_PREVIEW");
  const url = backendUrl(path);
  const headers = new Headers(init.headers);
  headers.delete("Authorization");
  headers.delete(providerAdmissionHeader);
  if (token) headers.set("Authorization", `Bearer ${token}`);
  if (admission) headers.set(providerAdmissionHeader, admission);
  const request = new Request(url, { ...init, headers, redirect: "manual" });
  return fetch(request);
}

export async function backendFetch(path: string, init: RequestInit = {}): Promise<Response> {
  if (isSamplePreview()) throw new Error("BACKEND_DISABLED_IN_SAMPLE_PREVIEW");
  return fetchBackend(path, init, serviceToken(), undefined);
}

/** Attach caller admission only after deriving it from trusted server-side request metadata. */
export async function providerWorkFetch(
  callerRequest: Request,
  path: string,
  init: RequestInit = {},
): Promise<Response> {
  if (isSamplePreview()) throw new Error("BACKEND_DISABLED_IN_SAMPLE_PREVIEW");
  const token = serviceToken();
  if (!token) return fetchBackend(path, init, undefined, undefined);
  const admission = providerAdmission(callerRequest, token);
  return fetchBackend(path, init, token, admission);
}
