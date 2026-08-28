"""Verify Kaggle access before spending time on a 1.2 GB download.

There are three distinct failure modes and Kaggle's own error messages do not
separate them cleanly. The worst is the third: if you have valid credentials but
have not accepted the competition rules, the API returns a 403 whose text says
nothing about rules, which reads like a broken token and sends you off to
regenerate a key that was fine all along.

Credentials are read from, in order of precedence:

  1. Real environment variables (`KAGGLE_USERNAME` / `KAGGLE_KEY`) -- how CI
     should inject them.
  2. The repo-root `.env`, loaded by `tip_ml.config` at import. This is the
     recommended local setup: one gitignored file at the project root, which
     Docker Compose also reads natively.
  3. `~/.kaggle/kaggle.json`, the Kaggle CLI's own default.

Usage:  python -m tip_ml.check_kaggle
"""

from __future__ import annotations

import json
import os
import sys
from pathlib import Path

from . import config

CRED_PATH = Path.home() / ".kaggle" / "kaggle.json"
RULES_URL = f"https://www.kaggle.com/c/{config.KAGGLE_COMPETITION}/rules"
TOKEN_URL = "https://www.kaggle.com/settings"

OK = "  [OK]  "
BAD = "  [FAIL]"


def _fail(message: str, *remedy: str) -> int:
    print(f"{BAD} {message}")
    for line in remedy:
        print(f"         {line}")
    return 1


def _resolve_credentials() -> tuple[str, str] | None:
    """Return (source, username), or None. Also populates the environment.

    The Kaggle client reads KAGGLE_USERNAME / KAGGLE_KEY at authenticate() time,
    so promoting kaggle.json into the environment lets one code path serve all
    three credential sources.
    """
    username = os.environ.get("KAGGLE_USERNAME", "").strip()
    key = os.environ.get("KAGGLE_KEY", "").strip()
    if username and key:
        source = ".env" if config.ENV_LOADED else "environment variables"
        return source, username

    if CRED_PATH.exists():
        try:
            creds = json.loads(CRED_PATH.read_text(encoding="utf-8"))
        except json.JSONDecodeError as exc:
            print(f"{BAD} {CRED_PATH} is not valid JSON: {exc}")
            return None
        username, key = creds.get("username", ""), creds.get("key", "")
        if username and key:
            os.environ["KAGGLE_USERNAME"] = username
            os.environ["KAGGLE_KEY"] = key
            return str(CRED_PATH), username

    return None


def check() -> int:
    print(f"Checking Kaggle access for '{config.KAGGLE_COMPETITION}'...\n")

    if config.ENV_LOADED:
        print(f"{OK} loaded {config.ENV_FILE}")
    else:
        print(f"         (no .env at {config.ENV_FILE})")

    # --- 1. Credentials present ---
    resolved = _resolve_credentials()
    if resolved is None:
        return _fail(
            "No Kaggle credentials found.",
            "",
            "Recommended -- keep them in the repo-root .env:",
            f"  1. cp .env.example .env          (in {config.REPO_ROOT})",
            f"  2. Sign in, open {TOKEN_URL}",
            "  3. Under 'API', click 'Create New Token' -- it downloads kaggle.json",
            "  4. Copy the username and key values from it into .env as",
            "     KAGGLE_USERNAME= and KAGGLE_KEY=",
            "",
            ".env is gitignored, so the credentials are never committed.",
        )
    source, username = resolved
    print(f"{OK} credentials for '{username}' (from {source})")

    # --- 2. Client construction ---
    # Note: KaggleApi.authenticate() only LOADS credentials -- it performs no
    # round trip, so it succeeds happily with a completely invalid key. The real
    # verification is step 3.
    try:
        from kaggle.api.kaggle_api_extended import KaggleApi

        api = KaggleApi()
        api.authenticate()
    except Exception as exc:  # noqa: BLE001 -- surface whatever the client raises
        return _fail(
            f"Could not initialise the Kaggle client: {exc}",
            "If you pasted into .env, check for stray quotes or whitespace.",
        )
    print(f"{OK} client initialised (credentials not yet verified)")

    # --- 3. Competition rules accepted ---
    # The check that actually matters. A 403 here almost always means the rules
    # have not been accepted, NOT that the token is bad.
    try:
        files = api.competition_list_files(config.KAGGLE_COMPETITION)
        names = sorted(str(getattr(f, "name", f)) for f in files)
    except Exception as exc:  # noqa: BLE001
        text = str(exc)
        lowered = text.lower()
        # 401 and 403 mean genuinely different things here and have different
        # fixes, so do not collapse them into one message.
        if "401" in text or "unauthorized" in lowered:
            return _fail(
                "Credentials rejected (401 Unauthorized).",
                "The username/key pair is wrong, revoked, or mistyped -- note that",
                "KaggleApi.authenticate() above does NOT verify anything, so a bad",
                "key gets that far regardless.",
                f"Create a fresh token at {TOKEN_URL} and re-copy both values.",
            )
        if "403" in text or "forbidden" in lowered:
            return _fail(
                "Credentials are valid, but competition data access is forbidden (403).",
                "This means the competition rules have not been accepted.",
                f"Open {RULES_URL} and click 'I Understand and Accept'.",
            )
        return _fail(f"Could not list competition files: {exc}")

    if not names:
        return _fail(
            "Competition returned no files.",
            f"Accept the rules at {RULES_URL}, then re-run this check.",
        )

    print(f"{OK} competition rules accepted -- {len(names)} files visible")
    for n in names:
        print(f"         - {n}")

    print("\nReady. Next:  python -m tip_ml.pipeline")
    return 0


if __name__ == "__main__":
    sys.exit(check())
