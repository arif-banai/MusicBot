"""Tests for scripts/spotify_values_check.py.

These tests never touch the network: they point the checker at the local
bundle fixtures copied from Task 3 (src/test/resources/spotify) via
--bundle-file.
"""
import json
import shutil
import subprocess
import sys
from pathlib import Path

FIXTURES = Path(__file__).parent / "fixtures"
SCRIPT = Path(__file__).parent.parent / "spotify_values_check.py"

SAMPLE_VALUES = FIXTURES / "web-values-sample.json"
SAMPLE_BUNDLE = FIXTURES / "webplayer-bundle-sample.js"
MISSING_OP_BUNDLE = FIXTURES / "webplayer-bundle-missing-op.js"
PARTIAL_TOTP_BUNDLE = FIXTURES / "webplayer-bundle-partial-totp.js"
NO_TOTP_BUNDLE = FIXTURES / "webplayer-bundle-no-totp.js"


def run_checker(values_path, bundle_path, extra_args=None):
    args = [
        sys.executable,
        str(SCRIPT),
        "--values",
        str(values_path),
        "--bundle-file",
        str(bundle_path),
    ]
    if extra_args:
        args.extend(extra_args)
    return subprocess.run(args, capture_output=True, text=True)


def test_matching_values_exit_0(tmp_path):
    values_path = tmp_path / "web-values.json"
    shutil.copy(SAMPLE_VALUES, values_path)

    result = run_checker(values_path, SAMPLE_BUNDLE)

    assert result.returncode == 0, result.stdout + result.stderr
    # File must be untouched.
    assert values_path.read_text() == SAMPLE_VALUES.read_text()


def test_changed_hash_exit_10_without_write(tmp_path):
    values_path = tmp_path / "web-values.json"
    data = json.loads(SAMPLE_VALUES.read_text())
    original_hash = data["operations"]["getTrack"]
    data["operations"]["getTrack"] = "0" * 64
    values_path.write_text(json.dumps(data, indent=2) + "\n")

    result = run_checker(values_path, SAMPLE_BUNDLE)

    assert result.returncode == 10, result.stdout + result.stderr
    assert "getTrack" in result.stdout
    # Without --write the file must not change.
    on_disk = json.loads(values_path.read_text())
    assert on_disk["operations"]["getTrack"] == "0" * 64
    assert on_disk["version"] == data["version"]
    assert original_hash  # sanity: the original hash existed


def test_changed_hash_exit_10_with_write_updates_file(tmp_path):
    values_path = tmp_path / "web-values.json"
    data = json.loads(SAMPLE_VALUES.read_text())
    original_version = data["version"]
    correct_hash = data["operations"]["getTrack"]
    data["operations"]["getTrack"] = "0" * 64
    values_path.write_text(json.dumps(data, indent=2) + "\n")

    result = run_checker(values_path, SAMPLE_BUNDLE, extra_args=["--write"])

    assert result.returncode == 10, result.stdout + result.stderr

    updated = json.loads(values_path.read_text())
    assert updated["version"] == original_version + 1
    assert updated["operations"]["getTrack"] == correct_hash
    # Key order preserved: version, operations, totp.
    assert list(updated.keys()) == ["version", "operations", "totp"]
    # Other operations untouched.
    assert updated["operations"]["getAlbum"] == data["operations"]["getAlbum"]
    # Trailing newline, 2-space indent style preserved.
    raw = values_path.read_text()
    assert raw.endswith("\n") and not raw.endswith("\n\n")


def test_changed_totp_exit_10_with_write_updates_file(tmp_path):
    """A TOTP-only rotation: the newest secret (v61) is missing and the rest
    are listed oldest first. --write must add it, list the secrets newest
    first with their JS escapes undone, bump the version and leave every
    operation hash alone."""
    values_path = tmp_path / "web-values.json"
    data = json.loads(SAMPLE_VALUES.read_text())
    original_version = data["version"]
    original_operations = dict(data["operations"])
    expected_totp = data["totp"]
    data["totp"] = sorted(
        (entry for entry in data["totp"] if entry["v"] != 61), key=lambda entry: entry["v"]
    )
    values_path.write_text(json.dumps(data, indent=2) + "\n")

    result = run_checker(values_path, SAMPLE_BUNDLE, extra_args=["--write"])

    assert result.returncode == 10, result.stdout + result.stderr
    assert "totp" in result.stdout
    assert "operations." not in result.stdout, "no hash changed"

    updated = json.loads(values_path.read_text())
    assert updated["version"] == original_version + 1
    assert updated["operations"] == original_operations
    assert [entry["v"] for entry in updated["totp"]] == [61, 60, 59]
    assert updated["totp"] == expected_totp
    assert updated["totp"][1]["secret"] == 'OmE{ZA.J^":0FG\\Uz?[@WW'


def test_missing_operation_exit_20_names_it(tmp_path):
    values_path = tmp_path / "web-values.json"
    shutil.copy(SAMPLE_VALUES, values_path)

    result = run_checker(values_path, MISSING_OP_BUNDLE)

    assert result.returncode == 20, result.stdout + result.stderr
    assert "fetchLibraryTracks" in result.stdout
    # File must not be touched even if the operation hash would otherwise differ.
    assert values_path.read_text() == SAMPLE_VALUES.read_text()


def test_missing_operation_exit_20_even_with_write(tmp_path):
    values_path = tmp_path / "web-values.json"
    shutil.copy(SAMPLE_VALUES, values_path)

    result = run_checker(values_path, MISSING_OP_BUNDLE, extra_args=["--write"])

    assert result.returncode == 20, result.stdout + result.stderr
    # --write must never apply when values could not be fully extracted.
    assert values_path.read_text() == SAMPLE_VALUES.read_text()


def test_partial_totp_array_exit_20_names_totp(tmp_path):
    """A TOTP entry the regex can't parse (e.g. a non-string secret) must
    make the whole list count as not-found, not silently drop an entry."""
    values_path = tmp_path / "web-values.json"
    shutil.copy(SAMPLE_VALUES, values_path)

    result = run_checker(values_path, PARTIAL_TOTP_BUNDLE)

    assert result.returncode == 20, result.stdout + result.stderr
    assert "totp" in result.stdout
    assert values_path.read_text() == SAMPLE_VALUES.read_text()


def test_partial_totp_array_exit_20_even_with_write(tmp_path):
    values_path = tmp_path / "web-values.json"
    shutil.copy(SAMPLE_VALUES, values_path)

    result = run_checker(values_path, PARTIAL_TOTP_BUNDLE, extra_args=["--write"])

    assert result.returncode == 20, result.stdout + result.stderr
    assert values_path.read_text() == SAMPLE_VALUES.read_text()


def test_missing_totp_array_exit_20_names_totp(tmp_path):
    values_path = tmp_path / "web-values.json"
    shutil.copy(SAMPLE_VALUES, values_path)

    result = run_checker(values_path, NO_TOTP_BUNDLE)

    assert result.returncode == 20, result.stdout + result.stderr
    assert "totp" in result.stdout
    assert values_path.read_text() == SAMPLE_VALUES.read_text()


def test_write_produces_exact_expected_bytes(tmp_path):
    """Byte-level check of --write's output: only "version" changes (1 -> 2),
    every other byte matches the fixture exactly, and there is no \\r."""
    values_path = tmp_path / "web-values.json"
    data = json.loads(SAMPLE_VALUES.read_text())
    data["operations"]["getTrack"] = "0" * 64
    values_path.write_text(json.dumps(data, indent=2) + "\n")

    result = run_checker(values_path, SAMPLE_BUNDLE, extra_args=["--write"])
    assert result.returncode == 10, result.stdout + result.stderr

    written_bytes = values_path.read_bytes()
    assert b"\r" not in written_bytes

    expected_text = SAMPLE_VALUES.read_text().replace('"version": 1,', '"version": 2,', 1)
    assert written_bytes.decode("utf-8") == expected_text


def test_totp_js_unescape_matches_reference_secret():
    """v60's secret in the bundle has one literal backslash after JS-unescaping
    (the reference Python library got this wrong and produced two)."""
    sys.path.insert(0, str(SCRIPT.parent))
    import spotify_values_check as checker

    bundle_text = SAMPLE_BUNDLE.read_text()
    totp = checker.extract_totp(bundle_text)
    by_version = {entry["v"]: entry["secret"] for entry in totp}

    assert by_version[60] == 'OmE{ZA.J^":0FG\\Uz?[@WW'
    assert by_version[61] == ',7/*F("rLJ2oxaKL^f+E1xvP@N'
    assert by_version[59] == "{iOFn;4}<1PFYKPV?5{%u14]M>/V0hDH"


def test_extract_operations_matches_sample_values():
    sys.path.insert(0, str(SCRIPT.parent))
    import spotify_values_check as checker

    bundle_text = SAMPLE_BUNDLE.read_text()
    values = json.loads(SAMPLE_VALUES.read_text())
    names = list(values["operations"].keys())

    live = checker.extract_operations(bundle_text, names)

    assert live == values["operations"]


def test_find_bundle_urls_from_index_fixture():
    sys.path.insert(0, str(SCRIPT.parent))
    import spotify_values_check as checker

    index_html = (FIXTURES / "webplayer-index-sample.html").read_text()
    urls = checker.find_bundle_urls(index_html)

    assert urls == [
        "https://open.spotifycdn.com/cdn/build/web-player/web-player.fd85c204.js"
    ]
