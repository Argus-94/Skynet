# Verified model catalog (2026-12-28, Range-GET probes)

LIVE (HTTP 206, anonymous download works) — include in catalog:
1. Qwen2.5 0.5B Instruct (INT8) — https://huggingface.co/litert-community/Qwen2.5-0.5B-Instruct/resolve/main/Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task — 546660344 bytes (~547 MB)
2. Qwen2.5 1.5B Instruct (INT8, seq128) — https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_seq128_q8_ekv1280.task — 1567364648 bytes (~1567 MB)
   alt: .../Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task — 1597913616 bytes (also live)

DEAD for anonymous download (HTTP 401 on resolve, gated repos) — DO NOT include:
- litert-community/Gemma2-2B-IT (all files incl gemma2-2b-it-int8-web.task.bin, Gemma2-2B-IT_multi-prefill-seq_q8_ekv1280.task)
- litert-community/Gemma3-1B-IT (gemma3-1b-it-int4.task, -int4-web.task, multi/seq128 q8 variants — all 401)
- litert-community/Gemma3-4B-IT, litert-community/Qwen2.5-3B-Instruct (API 401), litert-community/Llama-3.2-1B/3B-Instruct (API 401), litert-community/Phi-2 (API 401), google/gemma-3-1b-it-litert (API 401), unsloth/*-litert (API 401), google/gemma-3-1b-it & google/gemma-2-2b-it (API 200 but no .task/.bin files), microsoft/phi-2 (no .task), litert-community/Phi-3-mini-4k-instruct (API 200, no .task/.bin files), litert-community/Gemma3-270M-IT (API 401)
- Note: HEAD on HF /resolve/main returns 401 even for live files sometimes; Range GET is the reliable probe. Qwen2.5-0.5B f32 variant also live: 1991044308 bytes (too big, skip).

Catalog decision: include the 2 live Qwen models above. Manual .task picker stays for Gemma/Phi/Llama users who bring their own file.
