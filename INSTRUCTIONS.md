# Instagram Profile Scraper — Instructions

A logged-in headless-Playwright scraper that walks an Instagram profile,
opens each post, captures every carousel slide (including long carousels
of 16-20 images), and downloads them flat into one folder per profile.

---

## Setup (one-time)

```bash
cd /Volumes/code_files/mac_desktop/recordings/series/may_e_2/instaloader

# Python deps
python3 -m venv venv
venv/bin/pip install playwright

# Browser binary used by Playwright
venv/bin/playwright install chromium
```

---

## Login (one-time, then again whenever the session expires)

```bash
./run.sh login
```

A real Chrome window opens. Sign into Instagram with the account you want
to scrape from, dismiss any "Save your login info" / notifications prompts,
then return to the terminal and press **Enter**. The session is saved to
`state.json` and reused by every subsequent run.

> Sessions usually last weeks. If a future scrape silently returns zero
> posts or hits a login wall, just re-run `./run.sh login`.

---

## Scrape a profile

```bash
# Download every post (default cap is 1000, well above any real profile)
./run.sh _woonyyyy

# Cap to N most-recent-grid posts
./run.sh _woonyyyy 10

# Watch the browser do its thing (debugging)
./run.sh _woonyyyy 5 --watch

# Slower / more cautious — fewer rate-limit risks on long runs
./run.sh _woonyyyy 1000 --slow
```

`--watch` and `--slow` can be combined.

---

## Output layout

```
images/
└── <profile>/
    ├── <shortcode>_01_<originalname>.jpg
    ├── <shortcode>_02_<originalname>.jpg
    ├── <shortcode>_03_<originalname>.jpg     # carousel slide 3
    ├── <other-shortcode>_01_<originalname>.jpg
    └── ...
```

- All images of a profile live flat in one folder.
- Filenames preserve post grouping by `<shortcode>_<NN>_` prefix.
- Re-running on the same profile is incremental — existing files are
  skipped unless you pass `--force`.

To list all slides of a single post:

```bash
ls images/_woonyyyy/DOL0ee-j1Ay_*
```

---

## Files in this repo

| File | Purpose |
|------|---------|
| `run.sh` | Wrapper that activates the venv and forwards args. Usual entry point. |
| `ig_playwright.py` | Main scraper: login + scrape subcommands. |
| `scrape_posts.py` | Lower-level helpers (regex extraction, downloader). Used as a library by `ig_playwright.py`; also has its own `extract` / `fetch` / `images` / `download` CLI for offline HTML files. |
| `state.json` | Saved login session (gitignored). Created by `./run.sh login`. |
| `images/` | Downloaded media. Gitignored. |

---

## How it handles carousels

Two-phase capture inside each post page:

1. **Initial scoop**: from the carousel's `Next` button, walk up to the
   smallest DOM ancestor that contains post-media images (URLs containing
   `t51.82787-15`). That ancestor wraps the carousel and excludes
   Instagram's "More posts" sidebar. Every slide already in the DOM is
   collected.
2. **Top-up loop**: click `button[aria-label="Next"]` up to 30 times,
   re-querying the same scope, deduping by URL basename. This catches
   slides that are lazy-loaded as you advance.

Verified up to **20-slide carousels** (Instagram's per-post limit).

---

## Common issues

| Symptom | Likely cause | Fix |
|---------|-------------|-----|
| `0 images` for every post | Session expired | `./run.sh login` |
| `ModuleNotFoundError: playwright` | venv not activated | Use `./run.sh` (it handles it) or `source venv/bin/activate` first |
| `Browser closed` / page timeouts | IG soft-banned this session | Wait 1-2 hours, retry with `--slow` |
| One slide missing from a long carousel | 450 ms render wait too short | Edit `ig_playwright.py`, bump `wait_for_timeout(450)` to 800-1000 ms |
| Files redownload every run | Probably not — check; if it really is, you may have passed `--force` |

---

## Tips

- **Multiple profiles**: just run `./run.sh <other-handle>` — each
  profile gets its own subfolder under `images/`.
- **Re-running**: cheap. Skip-if-exists means re-running after IG drops
  more posts only fetches the new ones.
- **Don't crank concurrency.** This script processes posts sequentially
  with deliberate delays. Faster is not better here; rate-limits are.
- **`--slow` for big profiles.** A 200-post profile is safest at
  `--delay 1.0 --post-delay 5.0` (~20 minutes).
- **Resetting**: `rm -rf images/<profile>` if you want to redownload
  cleanly. `rm state.json` to force re-login.

---

## Why not `instaloader` (which is also in this repo)?

`instaloader` is purpose-built and uses Instagram's GraphQL endpoints —
faster, less detectable, more metadata. Use it if it works for you:

```bash
venv/bin/instaloader --login=<your-handle> _woonyyyy
```

This Playwright scraper exists as a fallback when the GraphQL path is
blocked (it sometimes is), or when you want a logged-in browser session
for more complex flows down the road.
