#!/usr/bin/env python3
# Copyright 2026 Arif Banai (arif-banai)
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#      http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
"""Check (and optionally fix) the bundled Spotify web-player values.

MusicBot ships src/main/resources/spotify/web-values.json: GraphQL persisted-
query operation hashes and TOTP secrets that Spotify's web player uses and
periodically rotates. This script fetches Spotify's web player bundle,
extracts the current values, and compares them with the values file.

It only ever reads public pages (https://open.spotify.com and its CDN
bundle). It never logs in and never runs the bot.

Exit codes:
  0  - the values file matches the live web player.
  10 - the values differ. With --write, the file is rewritten in place with
       "version" incremented by 1 (key order and formatting preserved).
  20 - one or more values could not be found in the live bundle (printed by
       name). The file is never written in this case, even with --write.

Standard library only (argparse, json, re, urllib).
"""
import argparse
import json
import re
import sys
import urllib.request

# A fixed, self-identifying User-Agent: no name, project, or URL, just what
# this script is and that it's automated and read-only. open.spotify.com
# serves a different bundle (mobile-web-player, under a different file name
# our regexes don't match) to some User-Agents it doesn't treat as a
# desktop browser; this string was checked against the live site and gets
# the desktop web-player bundle.
USER_AGENT = "spotify-values-check-bot/1.0 (automated; read-only)"

INDEX_URL = "https://open.spotify.com/"

# <script ... src="https://open.spotifycdn.com/cdn/build/web-player/web-player.<hash>.js">
# Deliberately anchored on ".../web-player/web-player." so the vendor~ and
# encore~ bundles (which do not contain the values we need) never match.
BUNDLE_SCRIPT_RE = re.compile(
    r'<script[^>]+src="'
    r'(https://open\.spotifycdn\.com/cdn/build/web-player/web-player\.[0-9a-f]+\.js)"'
)

# [{secret:'...',version:61},{secret:"...",version:60}, ...].map(...)
TOTP_ARRAY_RE = re.compile(r"\[(\{secret:.*?)\]\.map\(")
TOTP_ENTRY_RE = re.compile(
    r"\{secret:('(?:[^'\\]|\\.)*'|\"(?:[^\"\\]|\\.)*\"),version:(\d+)\}"
)
# Counts every {secret:...,version:N} entry in the array, including ones
# TOTP_ENTRY_RE can't parse (e.g. a non-string secret), so a partially
# parsed array is detected instead of silently dropping an entry.
TOTP_VERSION_FIELD_RE = re.compile(r"version:\d+\}")

REQUEST_TIMEOUT_SECONDS = 30


def fetch(url):
    """Fetch a URL with a polite fixed User-Agent and return decoded text."""
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(request, timeout=REQUEST_TIMEOUT_SECONDS) as response:
        charset = response.headers.get_content_charset() or "utf-8"
        return response.read().decode(charset, errors="replace")


def read_local_file(path):
    with open(path, "r", encoding="utf-8", errors="replace") as handle:
        return handle.read()


def find_bundle_urls(index_html):
    """Return every web-player bundle script URL referenced by the index page."""
    return BUNDLE_SCRIPT_RE.findall(index_html)


def js_unescape(string_literal):
    """Unescape the body of a JS single- or double-quoted string literal.

    This only needs to handle what minified bundle literals actually contain,
    but implements the common JS escape sequences generally. Most important:
    a two-character "\\\\" in the literal becomes one literal backslash. The
    reference Python library that inspired this check got that case wrong
    for the TOTP v60 secret, which contains exactly one backslash.
    """
    body = string_literal[1:-1]
    simple = {
        "\\": "\\",
        "'": "'",
        '"': '"',
        "n": "\n",
        "r": "\r",
        "t": "\t",
        "b": "\b",
        "f": "\f",
        "v": "\v",
        "0": "\0",
    }
    out = []
    i = 0
    length = len(body)
    while i < length:
        char = body[i]
        if char == "\\" and i + 1 < length:
            nxt = body[i + 1]
            if nxt in simple:
                out.append(simple[nxt])
                i += 2
                continue
            if nxt == "x" and i + 3 < length:
                out.append(chr(int(body[i + 2:i + 4], 16)))
                i += 4
                continue
            if nxt == "u" and i + 2 < length and body[i + 2] == "{":
                end = body.index("}", i + 2)
                out.append(chr(int(body[i + 3:end], 16)))
                i = end + 1
                continue
            if nxt == "u" and i + 5 < length:
                out.append(chr(int(body[i + 2:i + 6], 16)))
                i += 6
                continue
            # Unknown escape: JS drops the backslash and keeps the character.
            out.append(nxt)
            i += 2
            continue
        out.append(char)
        i += 1
    return "".join(out)


def extract_operations(bundle_text, operation_names):
    """Find the persisted-query hash for each operation name in bundle_text.

    Matches "<name>","query","<64 hex chars>" without anchoring on the
    minified identifier the operation object is assigned to (e.g. "i.l",
    "aX.l"). Returns a dict of only the names that were found.
    """
    found = {}
    for name in operation_names:
        pattern = re.compile(r'"' + re.escape(name) + r'","query","([0-9a-f]{64})"')
        match = pattern.search(bundle_text)
        if match:
            found[name] = match.group(1)
    return found


def extract_totp(bundle_text):
    """Find the TOTP secret/version list in bundle_text.

    Returns a list of {"v": int, "secret": str} in the order the bundle
    lists them (newest first), with each secret JS-unescaped. Returns None
    if the array could not be found, or if it was found but not every entry
    could be parsed (e.g. the bundle's own TOTP mapper accepts a non-string
    secret, which TOTP_ENTRY_RE would silently skip) -- a partial result
    must never be mistaken for a complete one.
    """
    array_match = TOTP_ARRAY_RE.search(bundle_text)
    if not array_match:
        return None
    array_body = array_match.group(1)
    total_entries = len(TOTP_VERSION_FIELD_RE.findall(array_body))
    entries = []
    for entry_match in TOTP_ENTRY_RE.finditer(array_body):
        literal, version = entry_match.group(1), entry_match.group(2)
        entries.append({"v": int(version), "secret": js_unescape(literal)})
    if len(entries) != total_entries:
        return None
    return entries


def get_live_bundle_text(bundle_file=None):
    """Return the web-player bundle text, from a local file or the network."""
    if bundle_file:
        return read_local_file(bundle_file)

    index_html = fetch(INDEX_URL)
    bundle_urls = find_bundle_urls(index_html)
    if not bundle_urls:
        return None
    return "\n".join(fetch(url) for url in bundle_urls)


def totp_sort_key(entry):
    return -entry["v"]


def build_argument_parser():
    parser = argparse.ArgumentParser(
        description=(
            "Check the bundled Spotify web-player values (GraphQL operation "
            "hashes and TOTP secrets) against Spotify's live web player."
        )
    )
    parser.add_argument(
        "--values",
        required=True,
        help="Path to the web-values.json file to check (e.g. "
        "src/main/resources/spotify/web-values.json).",
    )
    parser.add_argument(
        "--write",
        action="store_true",
        help="When the values differ, rewrite --values in place with the "
        "live values and version incremented by 1.",
    )
    parser.add_argument(
        "--bundle-file",
        help="Read the web-player bundle JS from this local file instead of "
        "fetching it from Spotify. Intended for tests.",
    )
    return parser


def main(argv=None):
    args = build_argument_parser().parse_args(argv)

    with open(args.values, "r", encoding="utf-8") as handle:
        current = json.load(handle)

    operation_names = list(current.get("operations", {}).keys())

    bundle_text = get_live_bundle_text(args.bundle_file)
    if bundle_text is None:
        print(
            "Could not find a web-player bundle script URL on "
            f"{INDEX_URL} (the index page's markup may have changed)."
        )
        return 20

    live_operations = extract_operations(bundle_text, operation_names)
    live_totp = extract_totp(bundle_text)

    missing = [name for name in operation_names if name not in live_operations]
    if not live_totp:
        missing.append("totp")

    if missing:
        print("Could not find the following value(s) in the live Spotify web-player bundle:")
        for name in missing:
            print(f"  - {name}")
        return 20

    current_totp_sorted = sorted(current.get("totp", []), key=totp_sort_key)
    live_totp_sorted = sorted(live_totp, key=totp_sort_key)

    operations_match = current.get("operations", {}) == live_operations
    totp_match = current_totp_sorted == live_totp_sorted

    if operations_match and totp_match:
        print("OK: Spotify web values are up to date.")
        return 0

    print("Spotify web values differ from the live web player:")
    for name in operation_names:
        current_hash = current["operations"].get(name)
        live_hash = live_operations.get(name)
        if current_hash != live_hash:
            print(f"  operations.{name}: {current_hash} -> {live_hash}")
    if not totp_match:
        print(
            "  totp: "
            + json.dumps(current_totp_sorted)
            + " -> "
            + json.dumps(live_totp_sorted)
        )

    if args.write:
        new_version = current.get("version", 0) + 1
        # Mutate the loaded object in place (rather than building a fresh
        # dict) so any key besides version/operations/totp survives a
        # rewrite, and so key order for those three is whatever it already
        # was in the file.
        current["version"] = new_version
        for name in operation_names:
            current["operations"][name] = live_operations[name]
        current["totp"] = live_totp_sorted
        with open(args.values, "w", encoding="utf-8", newline="\n") as handle:
            handle.write(json.dumps(current, indent=2))
            handle.write("\n")
        print(f"Wrote updated values to {args.values} (version {new_version}).")

    return 10


if __name__ == "__main__":
    sys.exit(main())
