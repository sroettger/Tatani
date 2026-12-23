// Direct Google Gemini OpenAI-compatible Chat Completions client.
// Defaults to Google AI Studio's official OpenAI-compatible endpoint using GEMINI_API_KEY,
// with optional AI_BASE_URL / AI_API_KEY / AI_MODEL overrides for any OpenAI-compatible provider.

const DEFAULT_AI_URL = "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions";
const GEMINI_MODELS_CATALOG_URL = "https://generativelanguage.googleapis.com/v1beta/models?pageSize=100";
export const DEFAULT_AI_MODEL = "gemini-3.5-flash-lite";
export const GEMINI_FALLBACK_MODELS = [
  "gemini-3.5-flash-lite",
  "gemini-3.1-flash-lite",
  "gemini-3.8-flash",
] as const;

const DEPRECATED_GEMINI_MODELS = new Set([
  "gemini-2.5-flash",
  "gemini-2.5-flash-lite",
  "gemini-2.5-pro",
  "gemini-3-flash-preview",
  "gemini-2.0-flash",
  "gemini-2.0-flash-lite",
]);

function isRetiredLegacyGeminiId(id: string): boolean {
  const lower = id.toLowerCase();
  if (DEPRECATED_GEMINI_MODELS.has(lower)) return true;
  return lower.startsWith("gemini-1.") || lower.startsWith("gemini-2.0") || lower.startsWith("gemini-2.5");
}

export function getAiApiKey(req?: Request): string {
  const userKey = req?.headers.get("x-gemini-api-key")?.trim();
  if (userKey) return userKey;
  const key = Deno.env.get("GEMINI_API_KEY")?.trim() || Deno.env.get("AI_API_KEY")?.trim();
  if (!key) {
    throw new Error("GEMINI_API_KEY is not configured in Supabase Edge Function secrets");
  }
  return key;
}

export function resolveAiModel(requested?: string): string {
  const override = Deno.env.get("AI_MODEL")?.trim();
  if (override) return override;
  if (!requested) return DEFAULT_AI_MODEL;
  const stripped = requested.replace(/^google\//i, "").replace(/^models\//i, "").trim();
  if (!stripped || isRetiredLegacyGeminiId(stripped)) return DEFAULT_AI_MODEL;
  return stripped;
}

export function extractAiErrorDetail(rawBody: string, status: number): string {
  const trimmed = rawBody.trim();
  if (!trimmed) return `HTTP ${status}`;
  try {
    const parsed = JSON.parse(trimmed) as {
      error?: { message?: string; status?: string } | string;
      message?: string;
    };
    if (typeof parsed.error === "string") return `${status}: ${parsed.error}`.slice(0, 220);
    if (parsed.error && typeof parsed.error === "object" && parsed.error.message) {
      return `${status}: ${parsed.error.message}`.slice(0, 220);
    }
    if (typeof parsed.message === "string") return `${status}: ${parsed.message}`.slice(0, 220);
  } catch {
    // Non-JSON upstream error
  }
  return `${status}: ${trimmed.slice(0, 200)}`;
}

/**
 * Strip `additionalProperties` recursively from tool parameter schemas so Google's
 * Gemini FunctionDeclaration validator never rejects strict OpenAI JSON schemas.
 */
export function sanitizeToolsForGemini(val: unknown): unknown {
  if (Array.isArray(val)) return val.map(sanitizeToolsForGemini);
  if (val && typeof val === "object") {
    const out: Record<string, unknown> = {};
    for (const [k, v] of Object.entries(val as Record<string, unknown>)) {
      if (k === "additionalProperties") continue;
      out[k] = sanitizeToolsForGemini(v);
    }
    return out;
  }
  return val;
}

function isPermanentAuthFailure(status: number, bodyText: string): boolean {
  if (status === 401) return true;
  if (status === 400 || status === 403) {
    const lower = bodyText.toLowerCase();
    return lower.includes("api_key_invalid") || lower.includes("api key not valid");
  }
  return false;
}

function rankGeminiChatModel(id: string): number {
  const lower = id.toLowerCase();
  const verMatch = lower.match(/^gemini-(\d+)(?:\.(\d+))?/);
  const major = verMatch ? Number(verMatch[1]) : 0;
  const minor = verMatch && verMatch[2] ? Number(verMatch[2]) : 0;
  const genScore = major * 100 + minor * 10;
  const tierScore = lower.includes("flash-lite")
    ? 45
    : lower.includes("flash")
    ? 40
    : lower.includes("pro")
    ? 15
    : 10;
  return genScore + tierScore;
}

async function discoverLiveGeminiModel(
  apiKey: string,
  excludedIds: Set<string>,
  fetchImpl: typeof fetch,
): Promise<string | null> {
  try {
    const resp = await fetchImpl(GEMINI_MODELS_CATALOG_URL, {
      method: "GET",
      headers: { "x-goog-api-key": apiKey },
    });
    if (!resp.ok) return null;
    const data = (await resp.json()) as {
      models?: Array<{ name?: string; supportedGenerationMethods?: string[] }>;
    };
    const excludedSubstrings = [
      "embedding",
      "imagen",
      "veo",
      "-tts",
      "aqa",
      "robotics",
      "computer-use",
      "image",
      "live",
      "transcribe",
      "decision",
    ];
    const candidates: string[] = [];
    for (const m of data.models ?? []) {
      const id = (m.name ?? "").replace(/^models\//, "").trim();
      const lower = id.toLowerCase();
      if (!lower.startsWith("gemini-") || excludedIds.has(id) || isRetiredLegacyGeminiId(lower)) continue;
      if (excludedSubstrings.some((tok) => lower.includes(tok))) continue;
      const methods = m.supportedGenerationMethods ?? [];
      if (methods.length > 0 && !methods.includes("generateContent")) continue;
      candidates.push(id);
    }
    candidates.sort((a, b) => rankGeminiChatModel(b) - rankGeminiChatModel(a));
    return candidates[0] ?? null;
  } catch {
    return null;
  }
}

let cachedWorkingGeminiModel: string | null = null;

export async function callAiChatCompletions(
  payload: Record<string, unknown>,
  explicitApiKey?: string,
  fetchImpl: typeof fetch = fetch,
): Promise<Response> {
  const apiKey = explicitApiKey || getAiApiKey();
  const endpoint = Deno.env.get("AI_BASE_URL")?.trim() || DEFAULT_AI_URL;
  const primaryModel = resolveAiModel(typeof payload.model === "string" ? payload.model : undefined);
  const isGeminiEndpoint = endpoint.includes("generativelanguage.googleapis.com");
  const hasExplicitModelEnv = Boolean(Deno.env.get("AI_MODEL")?.trim());
  const useWarmModelCache = fetchImpl === fetch && isGeminiEndpoint && !hasExplicitModelEnv;

  const sanitizedTools =
    isGeminiEndpoint && payload.tools ? sanitizeToolsForGemini(payload.tools) : payload.tools;

  const candidateModels =
    isGeminiEndpoint && !hasExplicitModelEnv
      ? Array.from(
          new Set([
            ...(useWarmModelCache && cachedWorkingGeminiModel ? [cachedWorkingGeminiModel] : []),
            primaryModel,
            ...GEMINI_FALLBACK_MODELS,
          ]),
        )
      : [primaryModel];

  let lastResponse: Response | null = null;
  let sawNotFound = false;
  for (let i = 0; i < candidateModels.length; i++) {
    const model = candidateModels[i];
    const body: Record<string, unknown> = {
      ...payload,
      model,
    };
    if (sanitizedTools !== undefined) {
      body.tools = sanitizedTools;
    }

    const resp = await fetchImpl(endpoint, {
      method: "POST",
      headers: {
        Authorization: `Bearer ${apiKey}`,
        "Content-Type": "application/json",
      },
      body: JSON.stringify(body),
    });

    if (resp.ok) {
      if (useWarmModelCache) {
        cachedWorkingGeminiModel = model;
      }
      return resp;
    }

    const errText = await resp.text();
    if (resp.status === 404) sawNotFound = true;
    if (isPermanentAuthFailure(resp.status, errText)) {
      return new Response(errText, {
        status: resp.status,
        statusText: resp.statusText,
        headers: resp.headers,
      });
    }

    if (
      i < candidateModels.length - 1 &&
      (resp.status === 429 ||
        resp.status === 404 ||
        resp.status === 403 ||
        resp.status === 400 ||
        resp.status >= 500)
    ) {
      console.warn(
        `Gemini model '${model}' returned ${resp.status} (${extractAiErrorDetail(errText, resp.status)}); falling back to '${candidateModels[i + 1]}'`,
      );
      lastResponse = new Response(errText, {
        status: resp.status,
        statusText: resp.statusText,
        headers: resp.headers,
      });
      continue;
    }

    lastResponse = new Response(errText, {
      status: resp.status,
      statusText: resp.statusText,
      headers: resp.headers,
    });
    break;
  }

  // Dynamic self-healing fallback: if hardcoded models were retired (404), query live /v1beta/models catalog once
  if (sawNotFound && isGeminiEndpoint && !hasExplicitModelEnv) {
    const discovered = await discoverLiveGeminiModel(apiKey, new Set(candidateModels), fetchImpl);
    if (discovered) {
      const retryBody: Record<string, unknown> = { ...payload, model: discovered };
      if (sanitizedTools !== undefined) retryBody.tools = sanitizedTools;
      const retryResp = await fetchImpl(endpoint, {
        method: "POST",
        headers: {
          Authorization: `Bearer ${apiKey}`,
          "Content-Type": "application/json",
        },
        body: JSON.stringify(retryBody),
      });
      if (retryResp.ok && useWarmModelCache) {
        cachedWorkingGeminiModel = discovered;
      }
      return retryResp;
    }
  }

  return lastResponse as Response;
}

export type ValidatedChatMessage = {
  role: "user" | "assistant";
  content: string;
};

export function validateClientMessages(
  raw: unknown,
  options?: { allowEmpty?: boolean; maxMessages?: number; maxCharsPerMessage?: number },
): { ok: true; messages: ValidatedChatMessage[] } | { ok: false; error: string } {
  const maxMessages = options?.maxMessages ?? 40;
  const maxChars = options?.maxCharsPerMessage ?? 4_000;

  if (!Array.isArray(raw)) {
    return { ok: false, error: "messages must be an array" };
  }
  if (!options?.allowEmpty && raw.length === 0) {
    return { ok: false, error: "messages required" };
  }
  if (raw.length > maxMessages) {
    return { ok: false, error: `Too many messages (max ${maxMessages})` };
  }

  const out: ValidatedChatMessage[] = [];
  for (const item of raw) {
    if (!item || typeof item !== "object") {
      return { ok: false, error: "Each message must be an object" };
    }
    const { role, content } = item as { role?: unknown; content?: unknown };
    if (role !== "user" && role !== "assistant") {
      return { ok: false, error: "Message role must be 'user' or 'assistant'" };
    }
    if (typeof content !== "string") {
      return { ok: false, error: "Message content must be a string" };
    }
    if (content.length > maxChars) {
      return { ok: false, error: `Message exceeds max length of ${maxChars} characters` };
    }
    out.push({ role, content });
  }

  return { ok: true, messages: out };
}
