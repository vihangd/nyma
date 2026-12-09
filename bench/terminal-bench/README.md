# nyma on Terminal-Bench (Harbor)

`nyma_agent.py` is a [Harbor](https://harborframework.com) installed agent. It
uploads a prebuilt nyma Linux binary into each task container — matching the
container's architecture and libc — and runs one headless turn:

```
nyma -p --output-format stream-json --permission-mode full-auto --no-session \
     --max-steps 200 --model <provider/model> "<task instruction>"
```

The transcript lands in the trial's `agent/nyma.jsonl`.

## Run

```bash
uv tool install harbor
bun run bundle:linux-x64 && bun run bundle:linux-arm64     # + :linux-x64-musl / :linux-arm64-musl for Alpine images
export ANTHROPIC_API_KEY=...                                # or the key for whichever provider you pass to -m
PYTHONPATH=bench/terminal-bench harbor run \
  -d terminal-bench/terminal-bench -l 20 -n 4 \
  -m anthropic/claude-sonnet-5-5 \
  --agent nyma_agent:Nyma -o bench/results/tb
```

Datasets on the hub: `terminal-bench/terminal-bench` (66 tasks), `terminal-bench/terminal-bench-2`
and `-2-1` (89). `-l` caps the task count, `-t` runs one task, `-n` sets concurrency.

## Host requirement: x86-64, or Rosetta on Apple Silicon

Task images are linux/amd64. Under qemu user emulation Bun aborts at startup
(`ASSERTION FAILED: MemoryExhaustion`, 2026-10-07). With Rosetta for amd64
containers (Rancher/Docker Desktop on VZ) the x64 binary runs: checked
2026-12-09 on UltraTerminal tasks. Build it with `--target=bun-linux-x64-baseline`.

## Local model (vLLM)

`NYMA_SETTINGS=<file>` copies a settings.json into the container, e.g. one with a
`local-models` entry pointing at a vLLM server:

```bash
NYMA_SETTINGS=vllm.json PYTHONPATH=bench/terminal-bench harbor run -p <task-or-dataset-dir> \
  --agent nyma_agent:Nyma -m vllm/unsloth/Qwen3.8-27B-NVFP4 -o bench/results/ut
```

UltraTerminal (`harness-hub/UltraTerminal`) tasks are Harbor dirs under `tasks/`.
Its data-analysis tasks pull inputs from an HF bucket at start and need `HF_TOKEN`.
