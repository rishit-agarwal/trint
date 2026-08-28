"""Kaggle authentication, normalised across two generations of the client.

The Kaggle client changed its auth model. Older versions took a username plus a
32-character hex key, as `KAGGLE_USERNAME` / `KAGGLE_KEY` or a `kaggle.json`.
Client 2.2.x instead wants a single opaque token (the `KG...` string the settings
UI now hands out) supplied as `KAGGLE_API_TOKEN`, `~/.kaggle/access_token`, or an
OAuth login.

This matters because the failure is misleading. A new-style token placed in
`KAGGLE_KEY` still authenticates against the legacy REST host -- `HTTP 200` from
`www.kaggle.com/api/v1` -- while the 2.2.x client's own calls to `api.kaggle.com`
return **401**. Read at face value that looks like a bad key, and the natural
response is to regenerate a token that was correct all along.

So: whatever the user pasted, put it where the installed client expects it.
"""

from __future__ import annotations

import os
import re
from pathlib import Path

# The legacy credential shape: exactly 32 lowercase hex characters.
_LEGACY_KEY = re.compile(r"^[0-9a-f]{32}$")

ACCESS_TOKEN_FILE = Path.home() / ".kaggle" / "access_token"
KAGGLE_JSON = Path.home() / ".kaggle" / "kaggle.json"

TOKEN_URL = "https://www.kaggle.com/settings/api"


def looks_like_legacy_key(value: str) -> bool:
    return bool(_LEGACY_KEY.match(value.strip()))


def configure() -> tuple[bool, str]:
    """Normalise whatever credentials are available into the environment.

    Returns ``(ok, description)``. Call before constructing ``KaggleApi``.
    Nothing here performs a network round trip -- see the note in ``check_kaggle``
    about ``authenticate()`` verifying nothing.
    """
    token = os.environ.get("KAGGLE_API_TOKEN", "").strip()
    if token:
        return True, "KAGGLE_API_TOKEN"

    # A new-style token parked in KAGGLE_KEY is the likeliest local mistake,
    # because that is the variable the older documentation names. Promote it.
    key = os.environ.get("KAGGLE_KEY", "").strip()
    if key and not looks_like_legacy_key(key):
        os.environ["KAGGLE_API_TOKEN"] = key
        return True, "KAGGLE_KEY (promoted to KAGGLE_API_TOKEN)"

    if key and looks_like_legacy_key(key):
        # Genuinely a legacy key. Leave it for the legacy code path, but say so:
        # a 2.2.x client will reject it against api.kaggle.com.
        if os.environ.get("KAGGLE_USERNAME", "").strip():
            return True, "legacy KAGGLE_USERNAME + KAGGLE_KEY"
        return False, "KAGGLE_KEY is set but KAGGLE_USERNAME is missing"

    if ACCESS_TOKEN_FILE.exists():
        value = ACCESS_TOKEN_FILE.read_text(encoding="utf-8").strip()
        if value:
            os.environ["KAGGLE_API_TOKEN"] = value
            return True, str(ACCESS_TOKEN_FILE)

    if KAGGLE_JSON.exists():
        import json

        try:
            creds = json.loads(KAGGLE_JSON.read_text(encoding="utf-8"))
        except json.JSONDecodeError:
            return False, f"{KAGGLE_JSON} is not valid JSON"
        username, key = creds.get("username", ""), creds.get("key", "")
        if username and key:
            os.environ.setdefault("KAGGLE_USERNAME", username)
            if looks_like_legacy_key(key):
                os.environ.setdefault("KAGGLE_KEY", key)
            else:
                os.environ["KAGGLE_API_TOKEN"] = key
            return True, str(KAGGLE_JSON)

    return False, "no credentials found"


def build_api():
    """Configure credentials and return an authenticated-ish KaggleApi.

    "-ish" is deliberate: ``authenticate()`` only loads credentials and performs
    no round trip, so it succeeds with a completely invalid token.
    """
    ok, source = configure()
    if not ok:
        raise RuntimeError(
            f"Kaggle credentials unavailable ({source}). Put your token in the "
            f"repo-root .env as KAGGLE_API_TOKEN=..., from {TOKEN_URL}"
        )
    from kaggle.api.kaggle_api_extended import KaggleApi

    api = KaggleApi()
    api.authenticate()
    return api, source


def list_competition_files(api, competition: str) -> list[str]:
    """Return competition file names across both client response shapes.

    Client 2.2.x returns an ``ApiListDataFilesResponse`` whose files hang off a
    ``.files`` attribute; older clients returned a directly iterable collection.
    """
    response = api.competition_list_files(competition)
    files = getattr(response, "files", response)
    return sorted(str(getattr(f, "name", f)) for f in files)


def probe_download_permission(competition: str) -> tuple[bool, str]:
    """Check whether this account may actually DOWNLOAD the competition data.

    Listing files is not a proxy for this. File metadata is public, so
    ``competition_list_files`` returns 200 for an account that has never accepted
    the rules -- which makes a listing-based check report success and then fail at
    download time, after the credentials have already been declared fine.

    The probe issues the download request but does not consume the body: the
    response is streamed and closed immediately, so a 200 costs a redirect rather
    than a gigabyte.
    """
    import requests

    token = os.environ.get("KAGGLE_API_TOKEN", "").strip()
    if not token:
        return False, "no KAGGLE_API_TOKEN available to probe with"

    url = "https://api.kaggle.com/v1/competitions.CompetitionApiService/DownloadDataFiles"
    try:
        response = requests.post(
            url,
            json={"competition_name": competition},
            headers={"Authorization": f"Bearer {token}"},
            allow_redirects=False,
            stream=True,
            timeout=30,
        )
    except Exception as exc:  # noqa: BLE001
        return False, f"network error during download probe: {exc}"

    try:
        status = response.status_code
        if status in (200, 302, 303, 307):
            return True, f"download authorised (HTTP {status})"
        # Kaggle's message here is explicit and worth surfacing verbatim rather
        # than paraphrasing.
        detail = " ".join(response.text[:300].split())
        return False, f"HTTP {status}: {detail}"
    finally:
        response.close()
