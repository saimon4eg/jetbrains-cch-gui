<div align="center">

# CCH GUI（Claude · Codex · Hermes）

> **Fork** of [CC GUI](https://github.com/zhukunpenglinyutong/jetbrains-cc-gui) by [zhukunpenglinyutong](https://github.com/zhukunpenglinyutong) — with [Hermes Agent](https://github.com/nousresearch/hermes-agent) added as a third AI provider.

**English**

A JetBrains IDE plugin — unified GUI for **Claude Code**, **OpenAI Codex**, and **Hermes Agent** in one tool window.

---

</div>

## This is a fork

- **Upstream:** [CC GUI](https://github.com/zhukunpenglinyutong/jetbrains-cc-gui) — Claude + Codex dual-engine GUI
- **This fork adds:** [Hermes Agent](https://hermes-agent.nousresearch.com) as a third AI provider with full agent loop (tools, thinking, memory, skills)
- **Can be installed alongside** the original CC GUI — separate plugin ID (`com.github.idea-cch-gui`), separate config directory (`~/.cch-gui/`), separate tool window labeled "CCH GUI"

---

## How it differs from upstream

| | Original CC GUI | CCH GUI (this fork) |
|---|---|---|
| **Plugin ID** | `com.github.idea-claude-code-gui` | `com.github.idea-cch-gui` |
| **Package** | `com.github.claudecodegui` | `com.github.cchgui` |
| **Config** | `~/.codemoss/` | `~/.cch-gui/` |
| **Tool window** | "CC GUI" | "CCH GUI" |
| **Providers** | Claude Code, Codex | Claude Code, Codex, **Hermes Agent** |
| **Hermes transport** | — | Direct `hermes acp` ACP JSON-RPC (no Node.js) |

---

## Installation

Download the latest `.zip` from [Releases](https://github.com/saimon4eg/jetbrains-cch-gui/releases).  
Install: Settings → Plugins → ⚙️ → Install Plugin from Disk → select `idea-cch-gui-*.zip` → Restart IDE.

**Requirements for Hermes:**
- `hermes` CLI installed and in PATH (`pip install hermes-agent` or `brew install hermes`)
- `aiproxy` running on `127.0.0.1:8080` (or set `HERMES_BASE_URL`)

---

## Local Development

### Prerequisites
- JDK 17
- Node.js 20+
- IntelliJ IDEA (PyCharm or similar)
- `hermes` CLI [installed](https://hermes-agent.nousresearch.com/docs)

### Build

```bash
# Install webview dependencies
cd webview && npm install && cd ..

# Install ai-bridge dependencies (automatic via Gradle)
# Or manually: cd ai-bridge && npm install && cd ..

# Build plugin
./gradlew buildPlugin

# Zip is at: build/distributions/idea-cch-gui-*.zip
```

### Debug

```bash
./gradlew runIde
```

---

## License

MIT — same as upstream CC GUI.

---

## Upstream acknowledgements

This fork is based on [CC GUI](https://github.com/zhukunpenglinyutong/jetbrains-cc-gui) by [zhukunpenglinyutong](https://github.com/zhukunpenglinyutong) and [contributors](https://github.com/zhukunpenglinyutong/jetbrains-cc-gui/graphs/contributors).  
All original Claude Code and Codex functionality is their work.
