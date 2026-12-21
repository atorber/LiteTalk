#!/usr/bin/env python3
"""Ensure the Kotlin feature-request binding allowlists match the Rust Request enum.

Rust deserializes feature requests with serde deny_unknown_fields. bindFeatureRequest may inject
"generation" only when the variant declares it and "account" only when it does; one stray key
rejects the whole request. The Kotlin sets once lagged at 97 of 114 variants and silently broke
newer actions. Run this after editing session_ffi.rs or InboxController.kt:

    python3 android/scripts/check_feature_action_bindings.py
"""
from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
RUST = ROOT / "rust/crates/protocol-bridge/src/session_ffi.rs"
KOTLIN = ROOT / "android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt"


def _split_top(text: str) -> list[str]:
    """Split comma-separated items at nesting depth zero."""
    items: list[str] = []
    current: list[str] = []
    depth = 0
    for char in text:
        if char in "([{":
            depth += 1
        elif char in ")]}":
            depth -= 1
        if char == "," and depth == 0:
            items.append("".join(current))
            current = []
        else:
            current.append(char)
    if "".join(current).strip():
        items.append("".join(current))
    return items


def parse_rust(path: Path) -> tuple[set[str], set[str]]:
    """Return (actions with account, actions without generation) from enum Request."""
    source = path.read_text(encoding="utf-8")
    marker = re.search(r"(?m)^enum Request\s*\{", source)
    if marker is None:
        raise SystemExit(f"cannot find enum Request in {path}")
    start = source.index("{", marker.start()) + 1
    depth = 1
    end = start
    while depth > 0:
        char = source[end]
        depth += {"{": 1, "}": -1}.get(char, 0)
        end += 1
    body = source[start : end - 1]

    with_account: set[str] = set()
    without_generation: set[str] = set()
    for chunk in _split_top(body):
        text = chunk.strip()
        if not text:
            continue
        flat = re.sub(r"#\[[^\]]*\]", "", text).strip()
        ident = re.match(r"[A-Za-z_][A-Za-z0-9_]*", flat).group(0)
        prefix = text[: text.index(ident)]
        renamed = re.search(r'rename\s*=\s*"([^"]+)"', prefix)
        action = renamed.group(1) if renamed else re.sub(r"(?<!^)(?=[A-Z])", "_", ident).lower()

        fields: set[str] = set()
        brace = flat.find("{")
        if brace >= 0:
            for field in _split_top(flat[brace + 1 : flat.index("}", brace)]):
                cleaned = re.sub(r"#\[[^\]]*\]", "", field).strip()
                if ":" in cleaned:
                    fields.add(cleaned.split(":", 1)[0].split()[-1])
        if "account" in fields:
            with_account.add(action)
        if "generation" not in fields:
            without_generation.add(action)
    return with_account, without_generation


def kotlin_set(source: str, name: str) -> set[str]:
    match = re.search(rf"private val {name} = setOf\((.*?)\n\)", source, re.S)
    if match is None:
        raise SystemExit(f"cannot find {name} in {KOTLIN}")
    return set(re.findall(r'"([a-z0-9_]+)"', match.group(1)))


def main() -> int:
    with_account, without_generation = parse_rust(RUST)
    kotlin = KOTLIN.read_text(encoding="utf-8")
    current_account = kotlin_set(kotlin, "ACTIONS_WITH_ACCOUNT")
    current_without_generation = kotlin_set(kotlin, "ACTIONS_WITHOUT_GENERATION")

    failures = 0
    for label, actual, expected in (
        ("ACTIONS_WITH_ACCOUNT", current_account, with_account),
        ("ACTIONS_WITHOUT_GENERATION", current_without_generation, without_generation),
    ):
        missing = sorted(expected - actual)
        extra = sorted(actual - expected)
        if missing or extra:
            failures += 1
            print(f"{label}: missing {missing}; extra {extra}")
    if failures:
        print(f"allowlists stale ({len(with_account)} account actions, {len(without_generation)} without generation)")
        return 1
    print(
        f"OK: {len(with_account)} actions with account, {len(without_generation)} without generation",
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
