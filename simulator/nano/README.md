# A shared stand-in for Gemini Nano

An app that uses ML Kit's on-device model gets one in the simulator
([`docs/SIMULATOR.md`](../../docs/SIMULATOR.md#on-device-model-gemini-nano)), and something has to say
its words. This image is that something for as many simulators as you like: Gemma 4 E2B, the open
model Gemini Nano 4 is built on, served by [llama.cpp](https://github.com/ggml-org/llama.cpp) with an
OpenAI-compatible API.

```sh
docker build -t nano simulator/nano            # downloads the model, 3.6 GB
docker run -d --name nano -p 127.0.0.1:11434:8080 --memory 5g --memory-swap 5g nano
```

- **One simulator, or several on one machine:** name it in each one's `--state`:

  ```yaml
  genai: {endpoint: "http://localhost:11434/v1", model: nano}
  ```

- **`simulator-service`:** `SIM_GENAI_URL=http://nano:8080/v1`. Its sessions need no network for it
  ([`docs/SIMULATOR_SERVICE.md`](../../docs/SIMULATOR_SERVICE.md#the-on-device-model-sessions-share-built)).

**It holds memory only while it is used.** A minute after its last prompt it drops the model, and the
next prompt loads it again, in 2 to 5 seconds. Awake it needs 5 GB, asleep 0.4 GB. Give it another
time after the image's name, with the threads: `nano --threads 4 --sleep-idle-seconds 600`.

**How fast:** on a 4-core Xeon E3-1275 v6 with nothing else running it reads about 210 tokens a second
and writes 26, so a prompt of 1,484 tokens and an answer of 100 take about 11 seconds. Use as many
threads as the machine has cores: 8 threads on those 4 cores wrote 6 tokens a second. Two prompts are
answered at once, each more slowly; more wait.

**How close:** the same family and size as Gemini Nano 4, not the same model. Nano has its own
tuning, safety filters and accelerator, so test what an app does with an answer here, and the answers'
quality on a phone.

It has no sign-in. Anyone who can reach its port can use it, so publish it on `127.0.0.1` as above, or
only to the containers that need it.

The model is Gemma 4, under the [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0).
