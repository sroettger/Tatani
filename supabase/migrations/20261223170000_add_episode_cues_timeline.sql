-- Add timed & pre-tokenized subtitle cue timeline to episode_vocab_cache for Live Watch Companion Mode.

ALTER TABLE public.episode_vocab_cache
  ADD COLUMN IF NOT EXISTS cues JSONB NOT NULL DEFAULT '[]'::jsonb;

GRANT USAGE ON SCHEMA public TO postgres, anon, authenticated, service_role;
GRANT SELECT ON TABLE public.episode_vocab_cache TO authenticated;
GRANT ALL ON TABLE public.episode_vocab_cache TO postgres, service_role;

NOTIFY pgrst, 'reload schema';
