"""Verify Kaggle access before spending time on a download.

There are three distinct failure modes and Kaggle's own error messages do not
separate them cleanly. The worst is the third: if you have valid credentials but
have not accepted the competition rules, the API returns a 403 whose text says
nothing about rules, which reads like a broken token and sends you back to
regenerate a key that was fine all along.

    python -m tip_ml.check_kaggle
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


def check() -> int:
    print(f"Checking Kaggle access for '{config.KAGGLE_COMPETITION}'...\n")

    # --- 1. Credentials present ---
    env_creds = bool(os.environ.get("KAGGLE_USERNAME") and os.environ.get("KAGGLE_KEY"))
    if not CRED_PATH.exists() and not env_creds:
        return _fail(
            f"No credentials. Expected {CRED_PATH}",
            f"1. Sign in, then open {TOKEN_URL}",
            "2. Under 'API', click 'Create New Token' -- it downloads kaggle.json",
            f"3. Move that file to {CRED_PATH}",
        )

    if CRED_PATH.exists():
        try:
            creds = json.loads(CRED_PATH.read_text(encoding="utf-8"))
        except json.JSONDecodeError as exc:
            return _fail(f"{CRED_PATH} is not valid JSON: {exc}",
                         "Re-download the token; do not edit it by hand.")
        if not creds.get("username") or not creds.get("key"):
            return _fail(f"{CRED_PATH} is missing 'username' or 'key'.",
                         "Re-download the token from " + TOKEN_URL)
        print(f"{OK} credentials found for user '{creds['username']}'")
    else:
        print(f"{OK} credentials found in KAGGLE_USERNAME / KAGGLE_KEY")

    # --- 2. Authentication ---
    try:
        from kaggle.api.kaggle_api_extended import KaggleApi
        api = KaggleApi()
        api.authenticate()
    except Exception as exc:  # noqa: BLE001 -- surface whatever the client raises
        return _fail(f"Authentication failed: {exc}",
                     "The token may be revoked. Create a new one at " + TOKEN_URL)
    print(f"{OK} authenticated")

    # --- 3. Competition rules accepted ---
    # This is the check that matters. A 403 here almost always means the rules
    # have not been accepted, NOT that the token is bad.
    try:
        files = api.competition_list_files(config.KAGGLE_COMPETITION)
        names = sorted(str(getattr(f, "name", f)) for f in files)
    except Exception as exc:  # noqa: BLE001
        text = str(exc)
        if "403" in text or "Forbidden" in text.lower():
            return _fail(
                "Authenticated, but access to the competition data is forbidden.",
                "This is almost certainly unaccepted competition rules, not a bad token.",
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
