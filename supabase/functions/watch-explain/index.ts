// Ultra-low-latency SSE streaming explanation & Push-to-Talk follow-up endpoint for Live Watch Companion.
// Performs zero database queries on the hot path: receives the last 2-3 subtitle lines + known vs.
// unknown SRS word split directly from the tablet's memory and streams 2-3 concise Flash-Lite bullets.
import { corsHeaders, jsonResponse, requireAuthUser } from "../_shared/auth.ts";
import { callAiChatCompletions, DEFAULT_AI_MODEL, getAiApiKey } from "../_shared/ai.ts";
import { langInfo, uiLanguageName } from "../_shared/languages.ts";

export type WatchExplainLine = {
  text: string;
  is_target: boolean;
};

export type WatchExplainUnknownWord = {
  word: string;
  reading?: string;
  meaning?: string;
};

export type WatchExplainInput = {
  lines: WatchExplainLine[];
  knownWords: string[];
  unknownWords: WatchExplainUnknownWord[];
  question: string | null;
  animeTitle: string;
  episodeNumber: number | null;
  learningLanguage: string;
  uiLanguage: string;
  userLevel: string;
};

export function validateWatchExplainRequest(
  raw: unknown,
): { ok: true; data: WatchExplainInput } | { ok: false; error: string } {
  if (!raw || typeof raw !== "object") {
    return { ok: false, error: "JSON body required" };
  }
  const body = raw as Record<string, unknown>;
  if (!Array.isArray(body.lines) || body.lines.length === 0) {
    return { ok: false, error: "lines array required" };
  }
  if (body.lines.length > 5) {
    return { ok: false, error: "At most 5 context lines allowed" };
  }

  const lines: WatchExplainLine[] = [];
  for (const item of body.lines) {
    if (!item || typeof item !== "object") {
      return { ok: false, error: "Each line must be an object" };
    }
    const text = typeof (item as { text?: unknown }).text === "string"
      ? (item as { text: string }).text.trim()
      : "";
    if (!text) continue;
    if (text.length > 600) {
      return { ok: false, error: "Subtitle line exceeds 600 characters" };
    }
    lines.push({
      text,
      is_target: Boolean((item as { is_target?: unknown }).is_target),
    });
  }

  if (lines.length === 0) {
    return { ok: false, error: "At least one non-empty subtitle line required" };
  }
  if (!lines.some((l) => l.is_target)) {
    lines[lines.length - 1].is_target = true;
  }

  const knownWords: string[] = Array.isArray(body.known_words)
    ? body.known_words
        .filter((w): w is string => typeof w === "string" && w.trim().length > 0)
        .slice(0, 60)
        .map((w) => w.trim().slice(0, 60))
    : [];

  const unknownWords: WatchExplainUnknownWord[] = Array.isArray(body.unknown_words)
    ? body.unknown_words
        .filter((w): w is Record<string, unknown> => Boolean(w && typeof w === "object"))
        .slice(0, 30)
        .map((w) => ({
          word: typeof w.word === "string" ? w.word.trim().slice(0, 60) : "",
          reading: typeof w.reading === "string" ? w.reading.trim().slice(0, 60) : undefined,
          meaning: typeof w.meaning === "string" ? w.meaning.trim().slice(0, 120) : undefined,
        }))
        .filter((w) => w.word.length > 0)
    : [];

  const questionRaw = typeof body.question === "string" ? body.question.trim() : "";
  if (questionRaw.length > 600) {
    return { ok: false, error: "question exceeds 600 characters" };
  }

  const animeTitle =
    typeof body.anime_title === "string" && body.anime_title.trim()
      ? body.anime_title.trim().slice(0, 140)
      : "Anime";
  const episodeNumber =
    typeof body.episode_number === "number" && Number.isFinite(body.episode_number)
      ? Math.trunc(body.episode_number)
      : null;
  const learningLanguage =
    typeof body.learning_language === "string" && body.learning_language.trim()
      ? body.learning_language.trim().slice(0, 10)
      : "ja";
  const uiLanguage =
    typeof body.ui_language === "string" && body.ui_language.trim()
      ? body.ui_language.trim().slice(0, 10)
      : "en";
  const userLevel =
    typeof body.user_level === "string" && body.user_level.trim()
      ? body.user_level.trim().slice(0, 16)
      : "none";

  return {
    ok: true,
    data: {
      lines,
      knownWords,
      unknownWords,
      question: questionRaw || null,
      animeTitle,
      episodeNumber,
      learningLanguage,
      uiLanguage,
      userLevel,
    },
  };
}

export function buildWatchExplainMessages(
  input: WatchExplainInput,
): Array<{ role: "system" | "user"; content: string }> {
  const learning = langInfo(input.learningLanguage);
  const nativeLang = uiLanguageName(input.uiLanguage);
  const epLabel = input.episodeNumber !== null ? ` (Ep ${input.episodeNumber})` : "";

  const dialogueBlock = input.lines
    .map((line, idx) => `${line.is_target ? "▶ [TARGET]" : `  [prev ${idx + 1}]`} ${line.text}`)
    .join("\n");

  const knownLine =
    input.knownWords.length > 0
      ? `ALREADY KNOWN BY LEARNER (DO NOT define these): ${input.knownWords.join(", ")}`
      : "";
  const unknownLine =
    input.unknownWords.length > 0
      ? `NEW / FRAGILE WORDS: ${input.unknownWords
          .map((u) => {
            const r = u.reading && u.reading !== u.word ? `(${u.reading})` : "";
            const m = u.meaning ? ` = ${u.meaning}` : "";
            return `${u.word}${r}${m}`;
          })
          .join(", ")}`
      : "";

  const systemPrompt = `You are a lightning-fast live anime watch companion for a ${learning.name} learner (${learning.scale.toUpperCase()}: ${input.userLevel}).
Write in ${nativeLang}. Output ZERO greetings or filler — start straight on Bullet 1.
CRITICAL RULES:
- Maximum 2–3 short bullets total (under 75 words total) so the viewer can glance and resume watching immediately.
- NEVER waste words defining vocabulary listed under ALREADY KNOWN BY LEARNER.
- Focus strictly on what makes the ▶ [TARGET] line tricky in spoken anime: casual contractions (e.g. 〜ちゃう/〜じゃう, 〜とく, 〜てる, 〜っす, ん/の, 〜ねえ), slang/register, omitted subject/object inferred from preceding lines, or idiomatic glue.`;

  const userContent = input.question
    ? `Anime: ${input.animeTitle}${epLabel}
Dialogue context:
${dialogueBlock}
${knownLine}
${unknownLine}

Learner's question: "${input.question}"
Answer directly in 2–3 ultra-concise bullets (max 75 words).`
    : `Anime: ${input.animeTitle}${epLabel}
Dialogue context:
${dialogueBlock}
${knownLine}
${unknownLine}

Explain the ▶ [TARGET] line in 2–3 tight bullets:
- Bullet 1: Natural ${nativeLang} translation of ▶ [TARGET] (clarifying implied subject/target in brackets if omitted).
- Bullet 2 (and optional Bullet 3): Key contraction, slang, tone, or grammar glue that isn't obvious from individual words.`;

  return [
    { role: "system", content: systemPrompt },
    { role: "user", content: userContent },
  ];
}

export async function handleWatchExplain(req: Request): Promise<Response> {
  if (req.method === "OPTIONS") return new Response(null, { headers: corsHeaders });

  try {
    const auth = await requireAuthUser(req, { preferFastClaims: true });
    if (auth instanceof Response) return auth;

    const aiApiKey = getAiApiKey(req);
    const rawBody = await req.json();
    const parsed = validateWatchExplainRequest(rawBody);
    if (!parsed.ok) {
      return jsonResponse({ error: parsed.error }, 400);
    }

    const messages = buildWatchExplainMessages(parsed.data);

    const upstream = await callAiChatCompletions(
      {
        model: DEFAULT_AI_MODEL,
        messages,
        max_tokens: 260,
        temperature: 0.2,
        stream: true,
      },
      aiApiKey,
    );

    if (!upstream.ok) {
      if (upstream.status === 429) {
        return jsonResponse({ error: "Rate limit reached — wait a few seconds and try again." }, 429);
      }
      if (upstream.status === 402) {
        return jsonResponse({ error: "AI quota exhausted." }, 402);
      }
      const errText = await upstream.text();
      console.error("watch-explain upstream error:", upstream.status, errText);
      return jsonResponse({ error: "AI explanation temporarily unavailable." }, 500);
    }

    return new Response(upstream.body, {
      headers: {
        ...corsHeaders,
        "Content-Type": "text/event-stream; charset=utf-8",
        "Cache-Control": "no-cache, no-transform",
      },
    });
  } catch (e) {
    console.error("watch-explain error:", e);
    return jsonResponse({ error: e instanceof Error ? e.message : "Unknown error" }, 500);
  }
}

if (import.meta.main) {
  Deno.serve(handleWatchExplain);
}
