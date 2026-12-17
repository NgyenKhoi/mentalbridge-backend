# Voice agent: reading map

The [voice-agent README](../../ai-voice-agent/README.md) documents local pilot setup, build and verification, media limits, and privacy evidence. Read its configuration section before running a pilot; keep provider secrets in ignored local configuration.

For a failed voice turn, separate admission, session establishment, media transport, transcription, response, and playback. The [Journal/AI README](../../journal-ai-service/README.md) documents the companion and voice lifecycle that coordinates those steps. Record bounded timings and error categories without capturing private speech content.

Use the existing QA material under [`ai-voice-agent/qa`](../../ai-voice-agent/qa/README.md) when collecting repeatable evidence.
