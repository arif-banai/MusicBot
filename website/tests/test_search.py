"""Checks for how the site shows up in search engines and AI answers."""
import json
from pathlib import Path

import yaml

from sitecheck import html_pages, page_text, soup

WEB = Path(__file__).resolve().parents[1]


def _title(page):
    return soup(page).title.get_text(strip=True)


def _extra():
    # mkdocs.yml uses no custom tags, so a plain load is enough.
    return yaml.safe_load((WEB / "mkdocs.yml").read_text(encoding="utf-8")).get("extra", {})


def test_home_title_says_what_it_is(site_dir):
    t = _title(site_dir / "index.html")
    assert t.startswith("JMusicBot") and "Discord music bot" in t, t


def test_key_pages_have_search_titles(site_dir):
    expected = {
        "setup/index.html": "How to set up JMusicBot",
        "setup/docker/index.html": "Run JMusicBot with Docker",
        "help/troubleshooting/index.html": "JMusicBot troubleshooting",
        "reference/commands/index.html": "JMusicBot commands",
        "migrating/index.html": "original JMusicBot",
    }
    for rel, needle in expected.items():
        assert needle in _title(site_dir / rel), (rel, _title(site_dir / rel))


def test_every_title_is_unique_and_names_the_bot(site_dir):
    titles = [_title(p) for p in html_pages(site_dir)]
    assert all("JMusicBot" in t for t in titles), [t for t in titles if "JMusicBot" not in t]
    assert len(titles) == len(set(titles)), sorted(t for t in titles if titles.count(t) > 1)


def test_og_title_matches_search_title(site_dir):
    page = site_dir / "setup/index.html"
    og = soup(page).select_one('meta[property="og:title"]')["content"]
    assert og == _title(page)


def test_home_has_software_structured_data(site_dir):
    blocks = [json.loads(s.string) for s in soup(site_dir / "index.html").select('script[type="application/ld+json"]')]
    app = next(b for b in blocks if b.get("@type") == "SoftwareApplication")
    assert app["name"] == "JMusicBot"
    assert app["url"] == "https://arif-banai.github.io/MusicBot/"
    assert app["downloadUrl"].endswith("/releases/latest")
    assert "https://github.com/arif-banai/MusicBot" in app["sameAs"]
    assert app["offers"]["price"] == "0"


def test_structured_data_only_on_home(site_dir):
    assert not soup(site_dir / "setup/index.html").select('script[type="application/ld+json"]')


def test_llms_txt_published(site_dir):
    t = (site_dir / "llms.txt").read_text(encoding="utf-8")
    assert t.startswith("# JMusicBot")
    assert "https://arif-banai.github.io/MusicBot/setup/" in t
    assert "jmusicbot.com" not in t


def test_verification_tags_follow_config(site_dir):
    extra = _extra()
    home = soup(site_dir / "index.html")
    for key, name in (("google_site_verification", "google-site-verification"),
                      ("bing_site_verification", "msvalidate.01")):
        tag = home.select_one(f'meta[name="{name}"]')
        if extra.get(key):
            assert tag is not None and tag["content"] == extra[key], key
        else:
            assert tag is None, key


def test_faq_answers_maintenance_question(site_dir):
    t = page_text(site_dir / "help/faq/index.html")
    assert "Is JMusicBot still maintained?" in t
    assert "0.4.3" in t


def test_troubleshooting_names_upstream_voice_errors(site_dir):
    t = page_text(site_dir / "help/troubleshooting/index.html")
    assert "None of the provided encryption modes are supported" in t
