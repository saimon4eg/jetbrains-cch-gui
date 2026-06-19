#!/usr/bin/env python3
"""
Sync CCH GUI models from authoritative sources.

Sources:
  models.json           — Claude & Codex models (committed, static)
  ~/.hermes/config.yaml — Hermes models (user's actual config)

Generates:
  webview/src/components/ChatInputBox/types.ts — HERMES_MODELS from config.yaml

Usage:
  python3 sync_models.py               # print summary
  python3 sync_models.py --write       # update types.ts with HERMES_MODELS
  python3 sync_models.py --check       # compare with config, report diffs
"""

import json
import sys
import os
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
MODELS_JSON = SCRIPT_DIR / "models.json"
TYPES_TS = SCRIPT_DIR / "webview" / "src" / "components" / "ChatInputBox" / "types.ts"

# Model config keys that are NOT model names
CONFIG_KEYS = {"context_length", "discover_models", "default_model", "transport",
               "api", "api_key", "name"}


def load_models_json():
    with open(MODELS_JSON) as f:
        return json.load(f)


def load_hermes_config_models() -> list[dict]:
    """Extract model names from ~/.hermes/config.yaml providers.models section."""
    config_path = Path.home() / ".hermes" / "config.yaml"
    if not config_path.exists():
        return []

    model_ids = set()
    try:
        with open(config_path) as f:
            for line in f:
                # Model lines: "      model-name:" (6-space indent under models:)
                if line.startswith("      ") and ":" in line and not line.strip().endswith(":"):
                    continue  # key: value — skip (context_length, etc.)
                if line.startswith("      ") and line.strip().endswith(":"):
                    model_id = line.strip().rstrip(":")
                    if model_id not in CONFIG_KEYS and not model_id.startswith("$"):
                        model_ids.add(model_id)
    except Exception as e:
        print(f"ERROR reading config: {e}", file=sys.stderr)
        return []

    models = [{"id": mid} for mid in sorted(model_ids)]
    return models


def model_label(model_id: str) -> str:
    """Generate a human-readable label from model ID."""
    import re
    # Remove copilot- prefix
    name = model_id.replace("copilot-", "")
    # Split on hyphens, convert version-like segments with dots,
    # other segments with spaces
    parts = name.split("-")
    result_parts = []
    i = 0
    while i < len(parts):
        p = parts[i]
        pl = p.lower()
        # Check if this and next part form a version (e.g. "4" + "5" → "4.5")
        if i + 1 < len(parts) and p.isdigit() and parts[i+1].replace(".","").isdigit():
            result_parts.append(f"{p}.{parts[i+1]}")
            i += 2
            continue
        # Capitalize per known words
        if pl == "deepseek":
            result_parts.append("DeepSeek")
        elif pl == "v4":
            result_parts.append("V4")
        elif pl == "gpt":
            result_parts.append("GPT")
        elif pl in ("4o", "4o-mini"):
            result_parts.append(pl)
        elif pl == "haiku":
            result_parts.append("Haiku")
        elif pl == "sonnet":
            result_parts.append("Sonnet")
        elif pl == "opus":
            result_parts.append("Opus")
        elif pl == "claude":
            result_parts.append("Claude")
        elif pl == "flash":
            result_parts.append("Flash")
        elif pl == "pro":
            result_parts.append("Pro")
        elif pl == "codex":
            result_parts.append("Codex")
        elif pl == "mini":
            result_parts.append("Mini")
        elif pl == "max":
            result_parts.append("Max")
        elif pl == "spark":
            result_parts.append("Spark")
        else:
            result_parts.append(p.capitalize())
        i += 1
    label = " ".join(result_parts)
    # Add proxy indicator for copilot- prefixed models
    if model_id.startswith("copilot-"):
        label = f"{label} (proxy)"
    return label


def main():
    check = "--check" in sys.argv
    write = "--write" in sys.argv

    mj = load_models_json()
    hermes_models = load_hermes_config_models()

    if check:
        existing_ids = set()
        if TYPES_TS.exists():
            ts = TYPES_TS.read_text()
            if "HERMES_MODELS" in ts:
                start = ts.index("HERMES_MODELS: ModelInfo[] = [")
                block = ts[start:]
                end_idx = block.index("];")
                block = block[:end_idx]
                for line in block.split("\n"):
                    line = line.strip()
                    if line.startswith("id: '") and line.endswith("'"):
                        existing_ids.add(line[5:-1])
        config_ids = {m["id"] for m in hermes_models}
        if config_ids == existing_ids:
            print("OK types.ts == config.yaml")
        else:
            if config_ids - existing_ids:
                print(f"MISSING: {config_ids - existing_ids}")
            if existing_ids - config_ids:
                print(f"EXTRA: {existing_ids - config_ids}")

    if write:
        lines = []
        lines.append("/**")
        lines.append(" * Hermes model list — auto-generated by sync_models.py from ~/.hermes/config.yaml.")
        lines.append(" * DO NOT EDIT. Run: python3 sync_models.py --write")
        lines.append(" */")
        lines.append("export const HERMES_MODELS: ModelInfo[] = [")
        for m in hermes_models:
            label = model_label(m["id"])
            lines.append("  {")
            lines.append(f"    id: '{m['id']}',")
            lines.append(f"    label: '{label}',")
            lines.append("  },")
        lines.append("];")
        lines.append("// END_HERMES_MODELS")
        lines.append("")  # blank line after the block

        content = TYPES_TS.read_text()
        marker = "/**\n * Hermes model list — auto-generated"
        end_marker = "// END_HERMES_MODELS"
        if marker in content and end_marker in content:
            start = content.index(marker)
            end = content.index(end_marker) + len(end_marker) + 1  # +1 for \n
            new_block = "\n".join(lines) + "\n"
            content = content[:start] + new_block + content[end:]
        elif "HERMES_MODELS" in content:
            # Old hardcoded block — replace
            start = content.index("/**\n * Hermes model list")
            end = content.index("];\n", start) + 3
            new_block = "\n".join(lines)
            content = content[:start] + new_block + content[end:]
        else:
            # Insert after CODEX_MODELS
            mark = "export const CODEX_MODELS"
            idx = content.index(mark)
            cod_end = content.index("];\n", idx) + 3
            new_block = "\n\n" + "\n".join(lines) + "\n"
            content = content[:cod_end] + new_block + content[cod_end:]

        TYPES_TS.write_text(content)
        print(f"OK wrote {len(hermes_models)} Hermes models from config.yaml")

    if not check and not write:
        print(f"Claude: {len(mj['claude'])} (models.json)")
        print(f"Codex:  {len(mj['codex'])} (models.json)")
        print(f"Hermes: {len(hermes_models)} (~/.hermes/config.yaml)")
        print("Options: --check  --write")


if __name__ == "__main__":
    main()
