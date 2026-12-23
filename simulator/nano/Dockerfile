# A stand-in for Gemini Nano that any number of simulators share: Gemma 4 E2B, the open model Nano 4
# is built on, behind an OpenAI-compatible API. See README.md.
#
# The model is dropped after a minute without a prompt and loaded again by the next (about 5 GB, then
# 0.4 GB), so it can stay up where it is seldom used.
FROM ghcr.io/ggml-org/llama.cpp:server@sha256:f023d5250214d4f28efa3edba6d095d8fe60cd8717d18f195135bf51827c4170

# Made here: `ADD --chmod` would give a directory it makes the files' mode, which no user can enter.
RUN mkdir /models
# Named by their own SHA-256: Ollama's `gemma4:e2b`, and the draft model that comes with it, which
# guesses a few tokens ahead and about doubles the speed on a CPU without changing the answers.
ADD --chmod=0444 --checksum=sha256:6dd7ac24fe13a238898e16e253ebc7a72fa27fb83f2658c2f6c241df3af5937d \
  https://registry.ollama.ai/v2/library/gemma4/blobs/sha256:6dd7ac24fe13a238898e16e253ebc7a72fa27fb83f2658c2f6c241df3af5937d \
  /models/nano.gguf
ADD --chmod=0444 --checksum=sha256:dd57b3b7308f65058f87be2e546c0aed07c84731426980f5aff28160fe1df9fb \
  https://registry.ollama.ai/v2/library/gemma4/blobs/sha256:dd57b3b7308f65058f87be2e546c0aed07c84731426980f5aff28160fe1df9fb \
  /models/nano-draft.gguf

USER 10001:10001
EXPOSE 8080
# Each of two prompts at once has 6144 tokens: ML Kit's 4000 for the prompt, more by this model's
# count, and the answer. The API only: no chat page, and no `/slots`, which shows others' prompts.
ENTRYPOINT ["/app/llama-server", \
  "--host", "0.0.0.0", "--port", "8080", "--alias", "nano", \
  "--model", "/models/nano.gguf", \
  "--model-draft", "/models/nano-draft.gguf", "--spec-type", "draft-mtp", \
  "--jinja", "--reasoning", "off", \
  "--parallel", "2", "--ctx-size", "12288", "--cache-ram", "256", \
  "--no-ui", "--no-slots"]
# Add options after the image's name; these are the ones to change.
CMD ["--threads", "4", "--sleep-idle-seconds", "60"]
