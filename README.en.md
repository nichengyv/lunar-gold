# Lunar Gold (金月)

A free, open-source local AI coding agent for Windows, with approval-gated commands and per-turn revert.

> 中文版：[README.md](README.md)

Lunar Gold runs as a desktop AI agent on Windows. It reads and writes files in your project workspace, runs commands and verification, and extends its capabilities through MCP tools and LSP diagnostics. Command execution is guarded by approvals and policy checks, and file changes support diff review and per-turn revert. No account is required on desktop; bring your own model key. The project is currently focused on the Windows desktop edition.

## Screenshots

| Conversation and task flow | Per-file workbench review | Model settings |
|---|---|---|
| ![Conversation and task flow](docs/images/chat-overview.png) | ![Per-file workbench review](docs/images/workbench-review.png) | ![Model settings](docs/images/settings-models.png) |

## What's New in v0.2.0

- **Per-file workbench review and revert** — The workbench lists changed files for the current turn, with per-file diff review, single-file revert, and per-turn revert.
- **Three-tier shell safety policy and streamlined approval cards** — Commands are pre-checked against allow / ask / deny rules, and approval cards explain risk and impact in plain language instead of engineering jargon.
- **Custom model IDs for third-party gateways** — When adding an OpenAI-compatible gateway, you can enter custom model IDs that are saved alongside the API key.
- **Read-only workspace Git support** — The title bar shows a read-only Git branch badge, and the agent can call the read-only `git_status` / `git_diff` / `git_log` tools to inspect repository state without changing your Git history.

## Core Features

- **Local-first** — Ships a local SQLite database (managed by Flyway) and a private Java runtime, with no external database process. Projects, conversations, run history, change snapshots and model keys stay on your machine; there is no telemetry or crash upload.
- **Controllable and reversible** — Command execution is governed by approvals and risk rules, with clear boundaries for file deletion and writes. Changed content is stored locally as content-addressed snapshots for diff review and per-turn revert, and works alongside your own Git workflow.
- **Coding and verification loop** — A ReAct agent loop can read files in parallel, search code, run commands, maintain a plan, and re-run verification via `.lunargold/verify.json` or an auto-detected command after edits. Failures feed back into the next round, with loop protection and context management built in.
- **Multi-provider (BYOK)** — Built-in presets for DeepSeek, OpenAI, Zhipu GLM, Moonshot, SiliconFlow, Ollama and others, plus any OpenAI-compatible endpoint. API keys are encrypted locally and sent only to the corresponding provider.
  - A custom Base URL must include its version path prefix, such as `https://api.deepseek.com/v1` or `/api/paas/v4` for Zhipu. Different providers use different prefixes; the app does not append `/v1` automatically.
- **Extensibility and diagnostics** — Connect MCP server tools; LSP diagnostics probe local language servers first and fall back to search, Java AST and lightweight code indexing when unavailable.
- **Desktop experience** — Electron 43 desktop shell with a Vue 3/TypeScript UI; a local backend starts automatically. Optional built-in web tools include web search, weather and web page fetch.

## Evaluation and Engineering Data

The numbers below come from real runs and tests on 2026-12-28 and reflect the current version and the specified model:

| Check | Result |
|---|---|
| Full `coding-bench` live run | **11/11 PASS**; Python/JavaScript/Java across 5 categories; prompt 461,135 / total 478,995 tokens; **cacheHitRate 79.41%**; average 4.82 rounds |
| Repeated prompt-overhead A/B | 3 runs × 7 tasks for old vs optimized code: **21/21 PASS on both arms**; first-round fixed prompt **-1,018 tokens (-11.85%)**; prompt tokens/round **-9.27%** |
| Backend tests | `mvn test`: **1,373** tests passed, 0 failures (14 skipped) |
| Frontend unit tests | Vitest: **253** tests passed |
| Frontend E2E / visual regression | Playwright: **73** tests passed |

- `coding-bench` lives in [`eval/coding-bench/`](eval/coding-bench/): 11 isolated fixture tasks, each with an independent verification command, protected files and expected changes, supporting a zero-model-cost offline `gate` check and baseline comparison against live runs.
- The repository also includes long-session live-model evaluation, offline evaluation gates and a Playwright frontend E2E suite; see [docs/TESTING.md](docs/TESTING.md) for layers, run commands and known limitations.

## Quick Start

Download `LunarGold-Setup-x.y.z.exe` and `SHA256SUMS.txt` from the [GitHub Releases](https://github.com/nichengyv/lunar-gold/releases) page. Requirements: Windows 10/11 x64.

### 1. Verify the download

```powershell
Get-FileHash .\LunarGold-Setup-x.y.z.exe -Algorithm SHA256
```

The printed hash must match the value in `SHA256SUMS.txt` and in the release notes. If it does not match, delete the file and download it again.

### 2. Run the installer

The installer is per-user by default (no administrator rights needed) and lets you choose the installation directory.

**Installers are currently unsigned.** Windows SmartScreen may show "Unknown publisher" (`未知发布者`); choose "More info → Run anyway" only after verifying the SHA-256 above. We applied to the [SignPath Foundation](https://signpath.org/foundation) free open-source signing program and were declined for now (the program requires a higher level of public visibility); we will reapply as the project grows.

### 3. First launch and model configuration

The first start creates the local SQLite database automatically. No account is required. The app checks GitHub Releases for updates about 8 seconds after startup and asks before downloading anything.

Local data locations:

- Application data: `%USERPROFILE%\.lunargold\desktop` (override with the `DESKTOP_DATA_DIR` environment variable), containing the SQLite database, encryption key, `local-token`, logs and diagnostic reports.
- Updater log: `%USERPROFILE%\.lunargold\updater.log`.
- Change snapshots: `%APPDATA%\lunargold\blobs` (override with the `agent.blob.dir` configuration property), used for diff and per-turn revert.
- Chat attachments (if any): `uploads/chat-attachments` under the installation directory.

Add a model provider and API key in Settings to get started. For a custom OpenAI-compatible endpoint, include the version path prefix in the Base URL, for example `https://example.com/v1`.

### Uninstall and Full Cleanup

Uninstalling via Windows Settings → Apps removes program files, the private runtime and chat attachments in the installation directory. The following local data is preserved:

- `%USERPROFILE%\.lunargold` (database, encryption key, `local-token`, logs, diagnostics, upgrade backups)
- `%APPDATA%\lunargold` (file change snapshots)

To remove every local trace, delete both directories manually after uninstalling.

## Privacy and network use

The desktop edition has no telemetry, analytics or crash uploads. Network access happens only when:

- checking for updates against GitHub Releases;
- calling the model provider you configured (API keys are encrypted locally and sent only to that provider);
- you invoke a built-in web tool (web search, weather, page fetch);
- you add MCP servers that connect out.

Local diagnostic reports stay on disk; exporting a bundle asks for a save location and uploads nothing. Details: [PRIVACY.md](PRIVACY.md) ([English](PRIVACY.en.md)).

## Architecture Overview

```mermaid
flowchart LR
  UI["Desktop UI<br/>Electron + Vue 3 + TypeScript"] -->|"HTTP / SSE"| API["Local backend<br/>Spring Boot + Java 21"]
  API --> LOOP["ReAct agent<br/>tools / approvals / context"]
  LOOP --> TOOLS["Built-in tools<br/>files / search / commands / plan / verify"]
  LOOP --> EXT["MCP tools / LSP diagnostics"]
  LOOP --> LLM["Model provider<br/>OpenAI-compatible / BYOK"]
  API --> DB[("SQLite + Flyway")]
  TOOLS --> WS["Your project workspace"]
```

- Desktop: Electron 43, electron-builder (NSIS), electron-updater.
- Frontend: Vue 3, TypeScript, Vite 6; Vitest unit tests and Playwright E2E.
- Backend: Spring Boot 4.1.2, Java 21, Spring AI, SQLite JDBC + Flyway; includes ReAct orchestration, approval gate, command sandbox, context pipeline, automatic verification, MCP bridge and LSP fallback chain.
- Storage: single-file local SQLite database plus content-addressed file snapshots; desktop runtime needs no separate database service.

## Building and Testing from Source

Requirements: Windows x64, JDK 21, Maven, Node.js 22.

```powershell
powershell -ExecutionPolicy Bypass -File scripts/build-desktop-installer.ps1
```

The script builds the frontend, runs the backend test suite, trims a private JRE, packs the Electron shell and produces the NSIS installer under `release/installer/`. At the end it restores the integrity level of `release/` to Medium — the command sandbox marks the workspace as Low, and otherwise the installer cannot write to any Medium-integrity directory (see `docs/troubleshooting/windows-nsis.md` §2.4). **Always package with this script rather than running `npm run dist` directly.** The private JRE is built by `scripts/build-desktop-runtime.ps1`; the database is a local SQLite file and needs no separate database process.

```powershell
# Full backend test suite
mvn test

# Frontend unit tests
cd frontend; npm test

# coding-bench offline gate (zero model cost)
python eval/coding-bench/run_bench.py gate
```

Live model evaluation requires the local backend to be running with a configured key; see [docs/TESTING.md](docs/TESTING.md) for entry points and usage.

To regenerate the compliance artifacts after changing dependencies (Java SBOM, frontend/desktop/runtime SBOMs and the third-party license bundle):

```powershell
powershell -ExecutionPolicy Bypass -File scripts/build-compliance.ps1
```

(CycloneDX includes the resolved test-scope graph, so a few test-only artifacts appear in `SBOM.json`; they are not shipped in the installer.)

## Troubleshooting

If the app fails to start or the window shows a diagnostic card:

1. **Export the diagnostic bundle** from the card (or reproduce the failure and export from the next card). The ZIP contains a whitelisted `report.json` plus redacted log tails only.
2. Check the logs directly:
   - Backend: `%USERPROFILE%\.lunargold\desktop\sidecar.log`
   - Updater: `%USERPROFILE%\.lunargold\updater.log`
   - Diagnostics: `%USERPROFILE%\.lunargold\desktop\diagnostics\reports\`
3. Common cases:
   - **"Unknown publisher" / SmartScreen** — expected for the current unsigned builds; verify the SHA-256 and allow the run.
   - **Window closes immediately or stays on the loading page** — the backend failed to start; read the tail of `sidecar.log` and use the card's "Retry" action.
   - **Port unavailable** — the app picks a new local port on retry; make sure security software is not blocking `127.0.0.1`.
   - **Database initialization failed** — check free disk space and write permissions on the data directory, then retry.
   - **Installer blocked by antivirus** — verify the hash first, then restore from quarantine or add an exclusion for the installer.
   - **Reset the app** — quit it, then delete `%USERPROFILE%\.lunargold`, `%APPDATA%\lunargold`, and `uploads` in the installation directory (if chat attachments should be removed too).

## Documentation and Compliance

Documentation:

- [Testing overview](docs/TESTING.md)
- [Windows packaging troubleshooting](docs/troubleshooting/windows-nsis.md)

Compliance:

- [LICENSE](LICENSE) — Apache-2.0
- [PRIVACY.md](PRIVACY.md) — privacy policy, network boundaries and data retention ([English](PRIVACY.en.md))
- [TERMS.md](TERMS.md) — terms of service ([English](TERMS.en.md))
- [NOTICE](NOTICE) — third-party components and licenses ([English](NOTICE.en))
- [SBOM.json](SBOM.json) — CycloneDX software bill of materials (243 Java backend components)
- The installed `resources/legal` directory and every Release also include `SBOM.frontend.json` (frontend production dependencies), `SBOM.desktop.json` (desktop shell production dependencies), `SBOM.runtime.json` (the Electron and trimmed JRE runtimes actually shipped) and `THIRD-PARTY-LICENSES.txt` (full third-party license and copyright texts).

Every GitHub Release publishes the installer, `latest.yml`, a blockmap for differential updates, `SHA256SUMS.txt` and the compliance files above.

## License

[Apache-2.0](LICENSE) — Copyright 2026 杨俊懿 (Junyi Yang)
