"""Verify Kaggle access before spending time on a 1.2 GB download.

Four things can be wrong and they need separating, because the obvious check
for the last one does not work: **listing competition files succeeds without
rules acceptance.** File metadata is public, so a listing-based check reports
success and the download then fails afterwards, once the credentials have
already been declared fine. Only attempting the download tests authorisation.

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

from . import config, kaggle_auth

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

    if config.ENV_LOADED:
        print(f"{OK} loaded {config.ENV_FILE}")
    else:
        print(f"         (no .env at {config.ENV_FILE})")

    # --- 1. Credentials present ---
    ok, source = kaggle_auth.configure()
    if not ok:
        return _fail(
            f"No Kaggle credentials found ({source}).",
            "",
            "Keep them in the repo-root .env:",
            f"  1. cp .env.example .env          (in {config.REPO_ROOT})",
            f"  2. Sign in, open {TOKEN_URL}",
            "  3. Under 'API', click 'Generate New Token' and copy the token shown",
            "  4. Put it in .env as  KAGGLE_API_TOKEN=...",
            "",
            ".env is gitignored, so the credentials are never committed.",
        )
    print(f"{OK} credentials resolved from {source}")

    # --- 2. Client construction ---
    # Note: KaggleApi.authenticate() only LOADS credentials -- it performs no
    # round trip, so it succeeds happily with a completely invalid key. The real
    # verification is step 3.
    try:
        api, _ = kaggle_auth.build_api()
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
        names = kaggle_auth.list_competition_files(api, config.KAGGLE_COMPETITION)
    except Exception as exc:  # noqa: BLE001
        text = str(exc)
        lowered = text.lower()
        # 401 and 403 mean genuinely different things here and have different
        # fixes, so do not collapse them into one message.
        if "401" in text or "unauthorized" in lowered:
            return _fail(
                "Credentials rejected (401 Unauthorized).",
                "Note KaggleApi.authenticate() above verifies nothing, so a bad",
                "credential always reaches this point.",
                "Most likely: this client wants a single KAGGLE_API_TOKEN, and a",
                "legacy KAGGLE_USERNAME + 32-hex KAGGLE_KEY pair no longer works",
                "against api.kaggle.com even though it still passes on the old",
                f"REST host. Generate a token at {TOKEN_URL} and set KAGGLE_API_TOKEN.",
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

    # Listing proves the competition exists and the token is accepted. It does
    # NOT prove the rules have been accepted -- file metadata is public.
    print(f"{OK} file listing works -- {len(names)} files visible")
    for n in names:
        print(f"         - {n}")

    # --- 4. Download actually authorised (the real rules check) ---
    allowed, detail = kaggle_auth.probe_download_permission(config.KAGGLE_COMPETITION)
    if not allowed:
        return _fail(
            "Listing works, but downloading is refused.",
            f"Server said: {detail}",
            "",
            f"Open {RULES_URL} and click the accept button, then re-run.",
            "",
            "Listing file metadata does not require rules acceptance, which is",
            "why the check above passes for an account that never accepted them.",
        )
    print(f"{OK} download authorised -- {detail}")

    print("\nReady. Next:  python -m tip_ml.pipeline")
    return 0


if __name__ == "__main__":
    sys.exit(check())
