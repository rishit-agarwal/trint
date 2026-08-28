"""Tests for Kaggle credential normalisation.

Pure logic only -- no network. The behaviour under test is the reconciliation of
two generations of the Kaggle client: older versions took a username plus a
32-character hex key, while client 2.2.x wants a single opaque token.

This matters because the real-world failure is misleading rather than loud. A
new-style token left in KAGGLE_KEY still authenticates against the legacy REST
host (HTTP 200 from www.kaggle.com/api/v1) while the 2.2.x client's calls to
api.kaggle.com return 401 -- which reads like a bad key and sends you off to
regenerate a token that was correct all along.
"""

from __future__ import annotations

import json

import pytest

from tip_ml import kaggle_auth

KAGGLE_VARS = ("KAGGLE_API_TOKEN", "KAGGLE_KEY", "KAGGLE_USERNAME")

LEGACY_KEY = "0123456789abcdef0123456789abcdef"     # 32 lowercase hex
NEW_TOKEN = "KG" + "a1b2c3d4e5" * 3 + "xyzab"       # opaque, not hex, not 32


@pytest.fixture(autouse=True)
def clean_env(monkeypatch, tmp_path):
    """Isolate every test from the developer's real credentials and home dir."""
    for var in KAGGLE_VARS:
        monkeypatch.delenv(var, raising=False)
    # Point the file fallbacks at an empty temp dir so a real ~/.kaggle on the
    # machine cannot make these tests pass or fail spuriously.
    monkeypatch.setattr(kaggle_auth, "ACCESS_TOKEN_FILE", tmp_path / "access_token")
    monkeypatch.setattr(kaggle_auth, "KAGGLE_JSON", tmp_path / "kaggle.json")
    return tmp_path


class TestLegacyKeyDetection:
    def test_32_hex_is_legacy(self):
        assert kaggle_auth.looks_like_legacy_key(LEGACY_KEY)

    def test_new_style_token_is_not_legacy(self):
        assert not kaggle_auth.looks_like_legacy_key(NEW_TOKEN)

    def test_wrong_length_is_not_legacy(self):
        assert not kaggle_auth.looks_like_legacy_key("0123456789abcdef")        # 16
        assert not kaggle_auth.looks_like_legacy_key(LEGACY_KEY + "ab")         # 34

    def test_uppercase_hex_is_not_legacy(self):
        """Kaggle emitted lowercase. Being strict avoids classifying an unknown
        format as legacy and routing it down the wrong auth path."""
        assert not kaggle_auth.looks_like_legacy_key(LEGACY_KEY.upper())

    def test_surrounding_whitespace_is_tolerated(self):
        assert kaggle_auth.looks_like_legacy_key(f"  {LEGACY_KEY}  ")


class TestConfigurePrecedence:
    def test_explicit_api_token_wins(self, monkeypatch):
        monkeypatch.setenv("KAGGLE_API_TOKEN", NEW_TOKEN)
        monkeypatch.setenv("KAGGLE_KEY", LEGACY_KEY)
        ok, source = kaggle_auth.configure()
        assert ok and source == "KAGGLE_API_TOKEN"

    def test_new_style_token_in_kaggle_key_is_promoted(self, monkeypatch):
        """The likeliest local mistake: the older docs name KAGGLE_KEY, so that
        is where people paste the new token. Promote it rather than failing with
        a 401 that looks like a bad credential."""
        monkeypatch.setenv("KAGGLE_KEY", NEW_TOKEN)
        ok, source = kaggle_auth.configure()
        assert ok
        assert "promoted" in source
        import os
        assert os.environ["KAGGLE_API_TOKEN"] == NEW_TOKEN

    def test_genuine_legacy_pair_is_left_alone(self, monkeypatch):
        monkeypatch.setenv("KAGGLE_USERNAME", "someone")
        monkeypatch.setenv("KAGGLE_KEY", LEGACY_KEY)
        ok, source = kaggle_auth.configure()
        assert ok and "legacy" in source
        import os
        # Must NOT be promoted: a legacy key is not a bearer token.
        assert "KAGGLE_API_TOKEN" not in os.environ

    def test_legacy_key_without_username_is_rejected(self, monkeypatch):
        monkeypatch.setenv("KAGGLE_KEY", LEGACY_KEY)
        ok, source = kaggle_auth.configure()
        assert not ok
        assert "USERNAME" in source

    def test_nothing_present_reports_cleanly(self):
        ok, source = kaggle_auth.configure()
        assert not ok
        assert source == "no credentials found"

    def test_whitespace_only_values_count_as_absent(self, monkeypatch):
        monkeypatch.setenv("KAGGLE_API_TOKEN", "   ")
        monkeypatch.setenv("KAGGLE_KEY", "")
        ok, _ = kaggle_auth.configure()
        assert not ok


class TestFileFallbacks:
    def test_access_token_file_is_read(self, monkeypatch, clean_env):
        (clean_env / "access_token").write_text(NEW_TOKEN, encoding="utf-8")
        ok, source = kaggle_auth.configure()
        assert ok and "access_token" in source
        import os
        assert os.environ["KAGGLE_API_TOKEN"] == NEW_TOKEN

    def test_kaggle_json_with_new_style_token_becomes_api_token(self, clean_env):
        (clean_env / "kaggle.json").write_text(
            json.dumps({"username": "someone", "key": NEW_TOKEN}), encoding="utf-8")
        ok, source = kaggle_auth.configure()
        assert ok and "kaggle.json" in source
        import os
        assert os.environ["KAGGLE_API_TOKEN"] == NEW_TOKEN

    def test_kaggle_json_with_legacy_key_stays_legacy(self, clean_env):
        (clean_env / "kaggle.json").write_text(
            json.dumps({"username": "someone", "key": LEGACY_KEY}), encoding="utf-8")
        ok, _ = kaggle_auth.configure()
        assert ok
        import os
        assert os.environ["KAGGLE_USERNAME"] == "someone"
        assert os.environ["KAGGLE_KEY"] == LEGACY_KEY
        assert "KAGGLE_API_TOKEN" not in os.environ

    def test_malformed_kaggle_json_reports_rather_than_raises(self, clean_env):
        (clean_env / "kaggle.json").write_text("{not json", encoding="utf-8")
        ok, source = kaggle_auth.configure()
        assert not ok
        assert "not valid JSON" in source

    def test_env_beats_the_file(self, monkeypatch, clean_env):
        (clean_env / "kaggle.json").write_text(
            json.dumps({"username": "file-user", "key": LEGACY_KEY}), encoding="utf-8")
        monkeypatch.setenv("KAGGLE_API_TOKEN", NEW_TOKEN)
        ok, source = kaggle_auth.configure()
        assert ok and source == "KAGGLE_API_TOKEN"


class TestBuildApi:
    def test_missing_credentials_raise_an_actionable_error(self):
        with pytest.raises(RuntimeError) as exc:
            kaggle_auth.build_api()
        message = str(exc.value)
        assert "KAGGLE_API_TOKEN" in message
        assert "kaggle.com" in message


class TestListCompetitionFiles:
    """Client 2.2.x returns a response object whose files hang off `.files`;
    older clients returned something directly iterable. Both must work."""

    class _File:
        def __init__(self, name):
            self.name = name

    class _NewResponse:
        def __init__(self, files):
            self.files = files

    class _FakeApi:
        def __init__(self, response):
            self._response = response

        def competition_list_files(self, competition):
            return self._response

    def test_new_style_response_object(self):
        api = self._FakeApi(self._NewResponse(
            [self._File("b.csv"), self._File("a.csv")]))
        assert kaggle_auth.list_competition_files(api, "x") == ["a.csv", "b.csv"]

    def test_old_style_iterable_response(self):
        api = self._FakeApi([self._File("b.csv"), self._File("a.csv")])
        assert kaggle_auth.list_competition_files(api, "x") == ["a.csv", "b.csv"]

    def test_empty_listing(self):
        assert kaggle_auth.list_competition_files(self._FakeApi(self._NewResponse([])), "x") == []
