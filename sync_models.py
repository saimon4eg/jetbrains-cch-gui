#!/usr/bin/env python3
"""
Populate CCH GUI models database from models.json and Hermes config.

Reads:
  models.json          — Claude, Codex, and Hermes model definitions
  ~/.hermes/config.yaml — Hermes provider configuration (autoritative source)

Generates:
  - TypeScript `HERMES_MODELS` constant for webview/src/components/ChatInputBox/types.ts
  - Logs model counts per provider

Usage: python3 sync_models.py [--check] [--write]
  --check   Compare models.json with Hermes config, report differences
  --write   Update TypeScript source file with models from models.json
"""

import json
import sys
import os
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
MODELS_JSON = SCRIPT_DIR / "models.json"
TYPES_TS = SCRIPT_DIR / "webview" / "src" / "components" / "ChatInputBox" / "types.ts"

# ---------------------- CLI ----------------------

def main():
    check_mode = "--check" in sys.argv
    write_mode = "--write" in sys.argv

    if not MODELS_JSON.exists():
        print(f"ERROR: {MODELS_JSON} not found. Create it first.", file=sys.stderr)
        sys.exit(1)

    models = json.loads(MODELS_JSON.read_text())

    if check_mode:
        check_models(models)
    if write_mode:
        write_models(models)
    if not check_mode and not write_mode:
        print_summary(models)


# ---------------------- Check ----------------------

def check_models(models: dict):
    """Compare models.json with actual Hermes config."""
    hermes_config_models = load_hermes_models()
    json_hermes = {m["id"] for m in models.get("hermes", [])}

    missing_in_json = hermes_config_models - json_hermes
    missing_in_config = json_hermes - hermes_config_models

    if missing_in_json:
        print(f"MISSING in models.json: {missing_in_json}")
    if missing_in_config:
        print(f"NOT in Hermes config: {missing_in_config}")
    if not missing_in_json and not missing_in_config:
        print("✓ models.json matches Hermes config")


# ---------------------- Write ----------------------

def write_models(models: dict):
    """Update types.ts with HERMES_MODELS constant."""
    if not TYPES_TS.exists():
        print(f"ERROR: {TYPES_TS} not found", file=sys.stderr)
        sys.exit(1)

    ts_content = TYPES_TS.read_text()
    hermes_entries = models.get("hermes", [])
    items = []
    for m in hermes_entries:
        items.append(f"""  {{
    id: '{m['id']}',
    label: '{m['label']}',
    description: '{m['label']} · context: {m['context']}',
  }}""")

    separator = ",\n"
    new_block = f"""/**
 * Hermes model list (populated from models.json via sync_models.py)
 */
export const HERMES_MODELS: ModelInfo[] = [
{separator.join(items)}
];"""

    # Replace existing HERMES_MODELS block if present
    marker = "/**\n * Hermes model list"
    if marker in ts_content:
        # Find start and end
        start = ts_content.index(marker)
        rest = ts_content[start:]
        end_idx = rest.index("];") + 2
        ts_content = ts_content[:start] + new_block + ts_content[start + end_idx:]
    else:
        # Insert after CODEX_MODELS
        marker2 = "export const CODEX_MODELS"
        idx = ts_content.index(marker2)
        end_idx = ts_content.index("];", idx) + 2
        ts_content = ts_content[:end_idx + 1] + "\n" + new_block + "\n" + ts_content[end_idx + 1:]

    TYPES_TS.write_text(ts_content)
    print(f"✓ Wrote {len(hermes_entries)} Hermes models to {TYPES_TS}")


# ---------------------- Hermes config parser ----------------------

def load_hermes_models() -> set[str]:
    """Extract model names from ~/.hermes/config.yaml."""
    config_path = Path.home() / ".hermes" / "config.yaml"
    if not config_path.exists():
        return set()

    models = set()
    with open(config_path) as f:
        in_provider = False
        in_models = False
        for line in f:
            if line.startswith("providers:"):
                in_provider = True
                continue
            if in_provider and not line.startswith(" ") and line.strip():
                in_provider = False
                in_models = False
            if in_provider and line.startswith("  "):
                if line.strip().endswith(":"):
                    in_models = line.strip().rstrip(":") == "models"
                elif in_models and ":" in line:
                    model_name = line.strip().split(":")[0].strip()
                    models.add(model_name)
    return models


# ---------------------- Summary ----------------------

def print_summary(models: dict):
    """Print model summary per provider."""
    hermes_config_models = load_hermes_models()
    json_hermes = set(m["id"] for m in models.get("hermes", []))
    default = models.get("default", "")

    print(f"Hermes config models: {len(hermes_config_models)}")
    print(f"models.json models:  {len(json_hermes)}")
    print(f"Default: {default}")
    print()
    print("Use --check to verify, --write to update TypeScript")
