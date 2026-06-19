#!/usr/bin/env python3
"""
Sync CC GUI / CCH GUI models to the installed plugin's JCEF LevelDB.

Reads:
  models.json           — Claude & Codex models (matches CC GUI patch)
  ~/.hermes/config.yaml — Hermes models (user's actual aiproxy config)

Writes to LevelDB (JCEF localStorage) — NO rebuild needed:
  claude-custom-models        — Claude Code GUI model list
  codex-custom-models         — Codex GUI model list
  hermes-custom-models        — Hermes (CCH GUI) model list
  ccgui-model-capabilities-v1 — capabilities payload
  model-selection-state       — fix stale model references

Usage:
  python3 sync_models.py            # dry — shows what would change
  python3 sync_models.py --write    # write to LevelDB
  python3 sync_models.py --force    # write even if IDE is running (dangerous)
"""

from __future__ import annotations

import argparse
import json
import glob
import os
import sys
from pathlib import Path
from typing import Any, Optional

import plyvel

SCRIPT_DIR = Path(__file__).resolve().parent
MODELS_JSON = SCRIPT_DIR / "models.json"

# LevelDB paths: ~/.cache/JetBrains/*/jcef_cache/Default/Local Storage/leveldb
JCEF_BASE = os.path.expanduser("~/.cache/JetBrains")

# localStorage keys (same as CC GUI patch)
KEY_CLAUDE_CUSTOM = b"_file://\x00\x01claude-custom-models"
KEY_CODEX_CUSTOM  = b"_file://\x00\x01codex-custom-models"
KEY_HERMES_CUSTOM = b"_file://\x00\x01hermes-custom-models"
KEY_CAPABILITIES  = b"_file://\x00\x01ccgui-model-capabilities-v1"
KEY_MODEL_STATE   = b"_file://\x00\x01model-selection-state"

# Chromium LevelDB value prefix for UTF-16→ASCII localStorage
VALUE_PREFIX = b"\x01"

NON_MODEL_KEYS = {
    "context_length", "discover_models", "default_model", "transport",
    "api", "api_key", "name",
}


# ── Model sources ──────────────────────────────────────────────────────────


def load_json_models() -> dict:
    if not MODELS_JSON.exists():
        template = SCRIPT_DIR / "models.json.template"
        if template.exists():
            print(f"models.json not found, using models.json.template")
            with open(template) as f:
                return json.load(f)
        print(f"ERROR: neither {MODELS_JSON} nor {template} found")
        sys.exit(1)
    with open(MODELS_JSON) as f:
        return json.load(f)


def load_hermes_models() -> list[dict]:
    """Extract model IDs from ~/.hermes/config.yaml providers.models."""
    config_path = Path.home() / ".hermes" / "config.yaml"
    if not config_path.exists():
        return []
    model_ids = set()
    for line in config_path.read_text().splitlines():
        if line.startswith("      ") and line.strip().endswith(":"):
            mid = line.strip().rstrip(":")
            if mid not in NON_MODEL_KEYS and not mid.startswith("$"):
                model_ids.add(mid)
    return [{"id": mid, "label": model_label(mid)} for mid in sorted(model_ids)]


def model_label(model_id: str) -> str:
    """Human-readable label from model ID."""
    name = model_id.removeprefix("copilot-").replace("-", " ").replace(".", " ")
    words = name.split()
    out = []
    i = 0
    while i < len(words):
        w = words[i]
        wl = w.lower()
        if i + 1 < len(words) and w.isdigit() and words[i + 1].replace(".", "").isdigit():
            out.append(f"{w}.{words[i + 1]}")
            i += 2
            continue
        out.append(_capitalize_word(wl, w))
        i += 1
    label = " ".join(out)
    if model_id.startswith("copilot-"):
        label = f"{label} (proxy)"
    return label


def _capitalize_word(wl: str, orig: str) -> str:
    """Capitalize known model name words."""
    MAP = {
        "deepseek": "DeepSeek", "v4": "V4", "gpt": "GPT",
        "haiku": "Haiku", "sonnet": "Sonnet", "opus": "Opus",
        "claude": "Claude", "flash": "Flash", "pro": "Pro",
        "codex": "Codex", "mini": "Mini", "max": "Max", "spark": "Spark",
    }
    if wl in ("4o", "4o-mini"):
        return wl
    return MAP.get(wl, orig.capitalize())


# ── Payload builders ───────────────────────────────────────────────────────

def build_custom_models(models: list[dict], provider: str) -> list[dict]:
    """Build the custom-models payload for a provider."""
    result = []
    for m in models:
        label = m.get("label", m["id"])
        desc = m.get("description", "")
        result.append({
            "id": m["id"],
            "label": label,
            "description": desc,
        } if desc else {
            "id": m["id"],
            "label": label,
        })
    return result


def build_capabilities(models: list[dict], bucket: str) -> dict:
    """Build ccgui-model-capabilities-v1 entry for a bucket."""
    result = {}
    for m in models:
        result[m["id"]] = {
            "context_window": m.get("context_window"),
            "supports_1m": m.get("supports_1m", False),
            "reasoning_levels": m.get("reasoning_levels", []),
            "actual_model": m["id"],
        }
    return result


# ── LevelDB helpers ────────────────────────────────────────────────────────


def find_leveldb_paths() -> list[Path]:
    pattern = os.path.join(JCEF_BASE, "*", "jcef_cache", "Default", "Local Storage", "leveldb")
    return sorted(Path(p) for p in glob.glob(pattern))


def is_locked(db_path: Path) -> bool:
    try:
        db = plyvel.DB(str(db_path), create_if_missing=False)
        db.close()
        return False
    except plyvel.IOError:
        return True


def read_ls(db_path: Path, key: bytes) -> Optional[Any]:
    db = plyvel.DB(str(db_path), create_if_missing=False)
    try:
        raw = db.get(key)
        if not raw:
            return None
        payload = raw[1:] if raw.startswith(VALUE_PREFIX) else raw
        return json.loads(payload.decode("utf-8"))
    except Exception:
        return None
    finally:
        db.close()


def write_ls(db_path: Path, key: bytes, payload: Any, dry_run: bool = False) -> int:
    if dry_run:
        size = len(payload) if isinstance(payload, list) else 1
        print(f"  [DRY-RUN] {key.decode()[10:]}: {size} item(s)")
        return size
    encoded = VALUE_PREFIX + json.dumps(payload, ensure_ascii=True).encode("utf-8")
    db = plyvel.DB(str(db_path), create_if_missing=False)
    try:
        db.put(key, encoded)
    finally:
        db.close()
    return len(payload) if isinstance(payload, list) else 1


def fix_model_state(db_path: Path, valid_claude: list[str], valid_codex: list[str],
                    valid_hermes: list[str], dry_run: bool = False):
    """Ensure model-selection-state doesn't reference stale models."""
    state = read_ls(db_path, KEY_MODEL_STATE)
    if not isinstance(state, dict):
        return
    changed = False

    for field, name, valid_ids in [
        ("claudeModel", "claudeModel", valid_claude),
        ("codexModel", "codexModel", valid_codex),
        ("hermesModel", "hermesModel", valid_hermes),
    ]:
        current = state.get(field)
        if valid_ids and (not isinstance(current, str) or current not in valid_ids):
            prev = current if isinstance(current, str) else "<missing>"
            state[field] = valid_ids[0]
            changed = True
            print(f"  {field}: {prev} → {valid_ids[0]}")

    if changed:
        write_ls(db_path, KEY_MODEL_STATE, state, dry_run=dry_run)
    print("  model-selection-state: ok" if not changed else "")


# ── Main ───────────────────────────────────────────────────────────────────


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Sync CC GUI / CCH GUI models to installed plugin LevelDB"
    )
    parser.add_argument("--write", action="store_true", help="Write to LevelDB")
    parser.add_argument("--force", action="store_true", help="Skip IDE lock check")
    parser.add_argument("--dry-run", action="store_true", help="Show what would change")
    args = parser.parse_args()

    dry_run = args.dry_run or not args.write

    if dry_run and not args.write:
        print("DRY RUN — use --write to apply changes\n")

    # 1. Load models
    if not MODELS_JSON.exists():
        print(f"ERROR: {MODELS_JSON} not found")
        return 1

    mj = load_json_models()
    hermes_models = load_hermes_models()

    claude_models = build_custom_models(mj["claude"], "claude")
    codex_models  = build_custom_models(mj["codex"], "codex")
    herm_models   = build_custom_models(hermes_models, "hermes")

    capabilities = {
        "claude_messages": build_capabilities(mj["claude"], "claude_messages"),
        "codex_chat": build_capabilities(mj["codex"], "codex_chat"),
    }

    valid_claude = [m["id"] for m in claude_models]
    valid_codex  = [m["id"] for m in codex_models]
    valid_hermes = [m["id"] for m in herm_models]

    print(f"Claude: {len(claude_models)} models")
    print(f"Codex:  {len(codex_models)} models")
    print(f"Hermes: {len(herm_models)} models")
    print()

    # 2. Find LevelDB paths
    db_paths = find_leveldb_paths()
    if not db_paths:
        print(f"WARNING: no JCEF leveldb found under {JCEF_BASE}")
        print("Is the IDE installed and has been launched at least once?")
        return 1

    for db_path in db_paths:
        print(f"── {db_path} ──")

        if not args.force and is_locked(db_path):
            print(f"  ERROR: LevelDB is locked. Close the IDE first.")
            print(f"  Or use --force (dangerous — may corrupt storage).")
            return 1

        write_ls(db_path, KEY_CLAUDE_CUSTOM, claude_models, dry_run=dry_run)
        write_ls(db_path, KEY_CODEX_CUSTOM, codex_models, dry_run=dry_run)
        write_ls(db_path, KEY_HERMES_CUSTOM, herm_models, dry_run=dry_run)
        write_ls(db_path, KEY_CAPABILITIES, capabilities, dry_run=dry_run)
        fix_model_state(db_path, valid_claude, valid_codex, valid_hermes, dry_run=dry_run)
        print()

    if dry_run:
        print("DRY RUN complete. Use --write to apply.")
    else:
        print("Done. Restart the IDE for changes to take effect.")

    return 0


if __name__ == "__main__":
    sys.exit(main())
