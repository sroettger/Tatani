import { assert, assertEquals } from "https://deno.land/std@0.224.0/assert/mod.ts";
import { parseTimedSubtitleCues } from "./subtitles.ts";
import {
  alignJapaneseCuesWithTokenizer,
  type JapaneseTokenizer,
  type Token,
} from "./tokenize-jp.ts";
import { alignLatinCues } from "./tokenize-latin.ts";
import {
  buildWatchExplainMessages,
  validateWatchExplainRequest,
} from "../watch-explain/index.ts";

Deno.test("parseTimedSubtitleCues parses SRT timestamps, strips HTML/ruby/SFX, and merges simultaneous lines", () => {
  const srt = `1
00:00:02,150 --> 00:00:04,800
<ruby>覚悟<rt>かくご</rt></ruby>はできているか？

2
00:00:05,000 --> 00:00:06,200
（拍手）

3
00:00:07,100 --> 00:00:09,500
もう諦めない！

4
00:00:07,220 --> 00:00:09,800
行くぞ！
`;

  const cues = parseTimedSubtitleCues(srt);
  assertEquals(cues.length, 2);
  assertEquals(cues[0], {
    start_ms: 2150,
    end_ms: 4800,
    text: "覚悟はできているか？",
  });
  // Simultaneous lines within 200ms merged cleanly with \n and extended end_ms
  assertEquals(cues[1], {
    start_ms: 7100,
    end_ms: 9800,
    text: "もう諦めない！\n行くぞ！",
  });
});

Deno.test("parseTimedSubtitleCues parses ASS/SSA centiseconds, deduplicates multi-layer shadows, and drops karaoke/drawings", () => {
  const ass = `[Script Info]
Title: Episode 1

[Events]
Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
Dialogue: 0,0:01:12.34,0:01:15.50,OP_Romaji,,0,0,0,,kimi no na wa
Dialogue: 0,0:01:20.05,0:01:22.90,Default,,0,0,0,,{\\an8}{\\pos(320,50)}約束を\\N守るよ
Dialogue: 1,0:01:20.05,0:01:22.90,Default,,0,0,0,,{\\blur3}約束を\\N守るよ
Dialogue: 0,0:01:25.00,0:01:26.00,Signs,,0,0,0,,{\\p1}m 0 0 l 100 0 100 100{\\p0}
`;

  const cues = parseTimedSubtitleCues(ass);
  assertEquals(cues.length, 1);
  assertEquals(cues[0], {
    start_ms: 80050,
    end_ms: 82900,
    text: "約束を 守るよ",
  });
});

Deno.test("alignJapaneseCuesWithTokenizer maps exact UTF-16 spans, conjugated furigana, and canonical dictionary words while filtering names", () => {
  const line = "アーニャは約束を守った";
  const tokens: Token[] = [
    { surface_form: "アーニャ", basic_form: "アーニャ", reading: "アーニャ", pos: "名詞", pos_detail_1: "固有名詞", pos_detail_2: "人名" },
    { surface_form: "は", basic_form: "は", pos: "助詞" },
    { surface_form: "約束", basic_form: "約束", reading: "ヤクソク", pos: "名詞", pos_detail_1: "一般" },
    { surface_form: "を", basic_form: "を", pos: "助詞" },
    { surface_form: "守っ", basic_form: "守る", reading: "マモッ", pos: "動詞", pos_detail_1: "自立" },
    { surface_form: "た", basic_form: "た", pos: "助動詞" },
  ];

  const mockTokenizer: JapaneseTokenizer = {
    tokenize: () => tokens,
  };

  const aligned = alignJapaneseCuesWithTokenizer(
    mockTokenizer,
    [{ start_ms: 1000, end_ms: 3200, text: line }],
    { translationsByText: new Map([[line, "Anya kept her promise."]]) },
  );

  assertEquals(aligned.length, 1);
  assertEquals(aligned[0].en, "Anya kept her promise.");
  assertEquals(aligned[0].k.length, 2);

  const [span1, span2] = aligned[0].k;
  assertEquals(line.slice(span1.o, span1.o + span1.l), "約束");
  assertEquals(span1.w, "約束");
  assertEquals(span1.r, "やくそく");

  assertEquals(line.slice(span2.o, span2.o + span2.l), "守っ");
  assertEquals(span2.w, "守る");
  assertEquals(span2.r, "まもっ");
});

Deno.test("alignLatinCues aligns Spanish content words and drops stopwords and proper names", () => {
  const cues = [
    { start_ms: 1000, end_ms: 3000, text: "Anya hizo una promesa secreta" },
    { start_ms: 3500, end_ms: 5500, text: "La promesa de Anya es importante" },
  ];
  const aligned = alignLatinCues(cues, "es");
  assertEquals(aligned.length, 2);
  const firstWords = aligned[0].k.map((s) => ({
    surface: cues[0].text.slice(s.o, s.o + s.l),
    canonical: s.w,
  }));
  assert(firstWords.some((w) => w.canonical === "promesa" && w.surface === "promesa"));
  assert(firstWords.some((w) => w.canonical === "secreta"));
  assert(!firstWords.some((w) => w.canonical.toLowerCase() === "anya"));
});

Deno.test("watch-explain validates input and constructs known-vs-unknown aware prompt", () => {
  const bad = validateWatchExplainRequest({ lines: [] });
  assertEquals(bad.ok, false);

  const good = validateWatchExplainRequest({
    lines: [
      { text: "もう逃げないのか？", is_target: false },
      { text: "ああ、覚悟しちゃったからね", is_target: true },
    ],
    known_words: ["逃げる"],
    unknown_words: [{ word: "覚悟", reading: "かくご", meaning: "resolve" }],
    anime_title: "Frieren",
    episode_number: 4,
    learning_language: "ja",
    ui_language: "en",
    user_level: "N3",
  });
  assert(good.ok);
  assertEquals(good.data.lines.length, 2);
  assertEquals(good.data.lines[1].is_target, true);

  const messages = buildWatchExplainMessages(good.data);
  assertEquals(messages.length, 2);
  assert(messages[1].content.includes("ALREADY KNOWN BY LEARNER (DO NOT define these): 逃げる"));
  assert(messages[1].content.includes("覚悟(かくご) = resolve"));
  assert(messages[1].content.includes("▶ [TARGET] ああ、覚悟しちゃったからね"));
});
