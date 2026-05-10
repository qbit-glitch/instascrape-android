"""Logged-in Instagram profile scraper using Playwright.

Pipeline:
    profile -> all post URLs -> each post's carousel images -> download

Usage:
    # 1) ONE-TIME: log into Instagram in a real browser window and save session
    python ig_playwright.py login --state state.json

    # 2) Scrape: profile -> posts -> all carousel slides -> download
    python ig_playwright.py scrape _woonyyyy --state state.json --out images/

Notes:
    The same code works against Obscura: start `obscura serve --port 9222 --stealth`
    and pass --cdp ws://127.0.0.1:9222 to the scrape command. The default uses
    Playwright's bundled Chromium, which is the easier path.

    Carousel handling: opens each post page, captures the visible <img>, clicks
    "Next" until the button disappears. Deduplicates URLs by basename.
"""
from __future__ import annotations

import argparse
import asyncio
import os
import re
import shutil
import sys
import time
import urllib.request
from pathlib import Path
from urllib.parse import urlparse

from playwright.async_api import (
    BrowserContext,
    Locator,
    Page,
    TimeoutError as PWTimeout,
    async_playwright,
)

# Reuse helpers from the earlier script.
from scrape_posts import (
    POST_PATTERN,
    POST_MEDIA_MARKER,
    extract_image_urls,
    _filename_for,
    build_opener,
)

PROFILE_URL = "https://www.instagram.com/{user}/"
REELS_TAB_URL = "https://www.instagram.com/{user}/reels/"
POST_URL = "https://www.instagram.com{path}"  # path includes leading slash


# ---------- session management ----------

def _prepare_chromium_tmp() -> None:
    """Remove stale Chromium singleton/profile dirs from the bound /tmp.

    On Android PRoot, /tmp is a bind to app-private storage. Chromium's
    ProcessSingleton uses pathname Unix sockets there, so stale dirs or long
    translated paths can make launch fail before Playwright gets control.
    """
    tmp = Path(os.environ.get("TMPDIR") or "/tmp")
    tmp.mkdir(parents=True, exist_ok=True)
    for pattern in ("org.chromium.Chromium.*", "playwright_chromiumdev_profile-*"):
        for path in tmp.glob(pattern):
            try:
                if path.is_dir() and not path.is_symlink():
                    shutil.rmtree(path)
                else:
                    path.unlink(missing_ok=True)
            except OSError:
                pass


def _chromium_launch_options(headless: bool) -> dict:
    """Return Playwright launch options, honoring a packaged Chromium when provided."""
    _prepare_chromium_tmp()
    opts: dict = {
        "headless": headless,
        "args": [
            "--no-sandbox",
            "--disable-setuid-sandbox",
            "--disable-dev-shm-usage",
            "--disable-gpu",
            "--no-zygote",
            "--single-process",
            "--disable-crash-reporter",
        ],
    }
    executable = os.environ.get("PLAYWRIGHT_CHROMIUM_EXECUTABLE_PATH")
    if executable:
        opts["executable_path"] = executable
    return opts

async def cmd_login(args: argparse.Namespace) -> None:
    """Open a real browser window so the user logs in, then save storage state."""
    async with async_playwright() as pw:
        browser = await pw.chromium.launch(**_chromium_launch_options(headless=False))
        context = await browser.new_context()
        page = await context.new_page()
        await page.goto("https://www.instagram.com/accounts/login/")
        print(
            "[login] A browser window opened. Log in, dismiss any prompts,\n"
            "[login] then come back here and press Enter to save the session.",
            file=sys.stderr,
        )
        # Block until user finishes logging in.
        loop = asyncio.get_event_loop()
        await loop.run_in_executor(None, input, "")
        await context.storage_state(path=args.state)
        print(f"[login] saved -> {args.state}", file=sys.stderr)
        await browser.close()


# ---------- profile -> post URLs ----------

async def _scroll_collect(
    page: Page,
    max_posts: int,
    type_filter: str | None = None,
) -> list[str]:
    """Scroll the current page and collect unique post/reel paths.

    type_filter: when set to 'reel', only `/reel/<sc>/` paths are kept;
    otherwise both posts and reels are collected.
    """
    seen: set[str] = set()
    last_count = 0
    stable_rounds = 0
    first_seen_deadline = time.monotonic() + 20.0

    while len(seen) < max_posts:
        anchors = await page.eval_on_selector_all(
            "a[href*='/p/'], a[href*='/reel/']",
            "els => els.map(a => a.getAttribute('href'))",
        )
        for href in anchors:
            if not href:
                continue
            m = POST_PATTERN.search(href)
            if not m:
                continue
            if type_filter and m["type"] != type_filter:
                continue
            seen.add(f"/{m['profile']}/{m['type']}/{m['shortcode']}/")

        if len(seen) == last_count:
            stable_rounds += 1
        else:
            stable_rounds = 0
        should_stop = stable_rounds >= 3 and (
            bool(seen) or time.monotonic() >= first_seen_deadline
        )
        last_count = len(seen)
        if should_stop:
            break

        await page.mouse.wheel(0, 4000)
        await page.wait_for_timeout(900)

    return sorted(seen)[:max_posts]


async def collect_post_paths(page: Page, max_posts: int) -> list[str]:
    """Collect unique post paths from the currently-loaded profile page."""
    return await _scroll_collect(page, max_posts)


async def collect_reel_paths(page: Page, user: str, max_posts: int) -> list[str]:
    """Visit the dedicated reels tab and collect every reel path.

    The main profile grid only shows reels that the user also published as
    posts. Reel-only content lives at /<user>/reels/.
    """
    await page.goto(
        REELS_TAB_URL.format(user=user),
        wait_until="domcontentloaded",
        timeout=30_000,
    )
    await page.wait_for_timeout(4000)
    return await _scroll_collect(page, max_posts, type_filter="reel")


# ---------- post -> carousel image URLs ----------

async def _article_post_images(page: Page) -> list[str]:
    """Return highest-res URLs of every post-media <img> belonging to THIS post.

    Scoping logic:
      - Carousel: from the Next button, walk up to the smallest ancestor that
        contains a post-media <img>. That ancestor wraps the carousel and
        nothing else, excluding the 'More posts' sidebar.
      - Single image: no Next button exists. The post's photo is the first
        post-media <img> in document order (the sidebar renders below it).
    """
    return await page.evaluate(
        f"""
        () => {{
            const MARKER = '{POST_MEDIA_MARKER}';
            const pickHigh = (img) => {{
                if (img.srcset) {{
                    let best = null, bestW = -1;
                    for (const part of img.srcset.split(',')) {{
                        const t = part.trim();
                        const sp = t.lastIndexOf(' ');
                        const url = sp > 0 ? t.slice(0, sp) : t;
                        const w = sp > 0 ? parseInt(t.slice(sp+1), 10) : 0;
                        if (w > bestW) {{ best = url; bestW = w; }}
                    }}
                    return best;
                }}
                return img.src;
            }};
            const btn = document.querySelector("button[aria-label='Next']");
            if (btn) {{
                let n = btn.parentElement;
                while (n && !n.querySelector(`img[src*='${{MARKER}}']`)) {{
                    n = n.parentElement;
                }}
                if (n) {{
                    return Array.from(n.querySelectorAll(`img[src*='${{MARKER}}']`))
                        .map(pickHigh).filter(Boolean);
                }}
            }}
            // Single-image post fallback: first post-media img in doc order.
            const first = document.querySelector(`img[src*='${{MARKER}}']`);
            return first ? [pickHigh(first)].filter(Boolean) : [];
        }}
        """
    )


async def _og_image(page: Page) -> str | None:
    """Return the og:image URL from <head>, or None if missing."""
    return await page.evaluate(
        """() => {
            const m = document.querySelector('meta[property="og:image"]');
            return m ? m.getAttribute('content') : null;
        }"""
    )


_VIDEO_URL_PATTERN = re.compile(
    r'"video_versions"\s*:\s*\[\s*\{[^}]*?"url"\s*:\s*"([^"]+)"',
    re.DOTALL,
)


async def _extract_video_urls(page: Page) -> list[str]:
    """Extract progressive-download MP4 URLs from embedded post JSON.

    Instagram embeds post data in a <script> tag containing a
    `video_versions` array. The first URL in each array is the highest
    quality (typically 720p). We also dedupe across the page to handle
    mixed carousels (multiple videos) without double-counting.

    Note: a reel page also includes sidebar 'related reels' in its JSON,
    so we accept multiple — they all belong to the user and will dedupe
    cleanly by URL basename later. The first one is the main reel.
    """
    import json as _json
    scripts = await page.eval_on_selector_all(
        "script", "els => els.map(e => e.textContent || '')"
    )
    urls: list[str] = []
    seen: set[str] = set()
    for body in scripts:
        if "video_versions" not in body:
            continue
        for m in _VIDEO_URL_PATTERN.finditer(body):
            raw = m.group(1)
            try:
                url = _json.loads(f'"{raw}"')  # decodes \/ & %3D etc.
            except _json.JSONDecodeError:
                url = raw.replace("\\/", "/")
            if url and url not in seen:
                seen.add(url)
                urls.append(url)
    return urls


async def collect_post_images(page: Page, path: str, max_slides: int = 20) -> list[str]:
    """Open a post and collect every media URL (image slides AND videos).

    - Image posts and carousels: walk up from the Next button and pull all
      post-media <img> elements in scope; click Next to surface lazy-loaded
      slides.
    - Videos and Reels: parse the embedded `video_versions` JSON in
      <script> tags to get the progressive-download MP4 URL. (The network
      <video> element uses a blob: src and IG serves DASH segments, so
      sniffing requests yields useless fragments — the JSON URL is the
      single-file MP4.)
    - Reel pages skip the image scope-walk (it would only find sidebar
      suggestions). The reel cover is taken from og:image.
    """
    is_reel = "/reel/" in path

    await page.goto(
        POST_URL.format(path=path),
        wait_until="domcontentloaded",
        timeout=30_000,
    )
    # Wait long enough for IG to inject the post JSON.
    await page.wait_for_timeout(3500 if is_reel else 1500)

    urls: list[str] = []
    seen_basename: set[str] = set()

    def _ingest(batch: list[str]) -> int:
        added = 0
        for u in batch:
            base = urlparse(u).path.rsplit("/", 1)[-1]
            if base and base not in seen_basename:
                seen_basename.add(base)
                urls.append(u.replace("&amp;", "&"))
                added += 1
        return added

    if is_reel:
        # Reel cover thumbnail.
        cover = await _og_image(page)
        if cover:
            _ingest([cover])
        # Main reel video (first URL is the highest-quality version on IG).
        videos = await _extract_video_urls(page)
        if videos:
            _ingest([videos[0]])
        return urls

    # Image post / carousel.
    try:
        await page.wait_for_selector(
            f"img[src*='{POST_MEDIA_MARKER}']", timeout=15_000
        )
    except PWTimeout:
        pass
    _ingest(await _article_post_images(page))

    next_btn: Locator = page.locator("button[aria-label='Next']")
    for _ in range(max_slides):
        try:
            if await next_btn.count() == 0:
                break
            await next_btn.first.click(timeout=2000)
        except Exception:
            break
        await page.wait_for_timeout(450)
        added = _ingest(await _article_post_images(page))
        if added == 0:
            break

    # Mixed-media carousels: a slide can be a video. Pull any embedded
    # video URLs and dedupe — the JSON for a /p/ post lists all carousel
    # children so we naturally pick up the videos that aren't <img>.
    _ingest(await _extract_video_urls(page))

    return urls


# ---------- driver ----------

def _configure_page(page: Page) -> None:
    page.set_default_timeout(15_000)
    page.set_default_navigation_timeout(30_000)


async def cmd_scrape(args: argparse.Namespace) -> int | None:
    state = Path(args.state)
    if not state.exists():
        print(f"[scrape] missing session state: {state}. Run 'login' first.", file=sys.stderr)
        sys.exit(2)

    post_delay_ms = _post_delay_ms(args)
    print(f"[scrape] post delay: {post_delay_ms} ms", file=sys.stderr)

    out_dir = Path(args.out) / args.profile
    out_dir.mkdir(parents=True, exist_ok=True)

    async with async_playwright() as pw:
        if args.cdp:
            browser = await pw.chromium.connect_over_cdp(args.cdp)
            context: BrowserContext = browser.contexts[0] if browser.contexts else await browser.new_context()
            await context.add_cookies(_cookies_from_state(state))
        else:
            browser = await pw.chromium.launch(**_chromium_launch_options(headless=args.headless))
            context = await browser.new_context(storage_state=str(state))

        page = await context.new_page()
        _configure_page(page)

        if args.reels_only:
            print(f"[scrape] reels tab @{args.profile}/reels/", file=sys.stderr)
            post_paths = await collect_reel_paths(page, args.profile, args.max_posts)
            print(f"[scrape] --reels-only: found {len(post_paths)} reels", file=sys.stderr)
        else:
            print(f"[scrape] visiting profile @{args.profile}", file=sys.stderr)
            await page.goto(
                PROFILE_URL.format(user=args.profile),
                wait_until="domcontentloaded",
                timeout=30_000,
            )
            await page.wait_for_timeout(4000)
            grid_paths = await collect_post_paths(page, args.max_posts)
            print(f"[scrape] grid: {len(grid_paths)} posts", file=sys.stderr)

            # Reel-only content (not on the main grid) lives at /<user>/reels/.
            reel_paths = await collect_reel_paths(page, args.profile, args.max_posts)
            print(f"[scrape] reels tab: {len(reel_paths)} reels", file=sys.stderr)

            seen: set[str] = set()
            post_paths = []
            for p in grid_paths + reel_paths:
                if p not in seen:
                    seen.add(p)
                    post_paths.append(p)
            post_paths = post_paths[:args.max_posts]
            print(f"[scrape] merged: {len(post_paths)} unique posts", file=sys.stderr)

        if not post_paths and args.max_posts > 0:
            print(
                "ERROR: no posts found. Check the Instagram handle, session login, "
                "and whether the account is private or accessible.",
                file=sys.stderr,
            )
            await browser.close()
            return 3

        # --reels-only implies force redownload, since the typical use case
        # is refreshing previously-bad reel artifacts that exist on disk.
        force = args.force or args.reels_only

        # Use one downloader opener (no cookies needed for CDN).
        opener = build_opener(None)

        for i, path in enumerate(post_paths, 1):
            shortcode = path.rstrip("/").rsplit("/", 1)[-1]
            print(f"[{i}/{len(post_paths)}] {shortcode}", file=sys.stderr)

            # In reels-only mode, sweep stale artifacts from earlier (broken)
            # runs so they don't linger alongside the fresh download.
            if args.reels_only:
                for stale in out_dir.glob(f"{shortcode}_*"):
                    stale.unlink(missing_ok=True)

            try:
                urls = await asyncio.wait_for(
                    collect_post_images(page, path),
                    timeout=args.post_timeout,
                )
            except asyncio.TimeoutError:
                print(
                    f"  WARN: timed out collecting media for {shortcode}; skipping",
                    file=sys.stderr,
                )
                try:
                    await page.close()
                except Exception:
                    pass
                page = await context.new_page()
                _configure_page(page)
                continue
            except Exception as e:
                print(f"  ERROR: {e}", file=sys.stderr)
                continue
            print(f"  {len(urls)} image(s)", file=sys.stderr)

            for j, url in enumerate(urls, 1):
                fname = _filename_for(url, prefix=f"{shortcode}_{j:02d}_")
                dest = out_dir / fname
                if dest.exists() and not force:
                    continue
                tmp = dest.with_name(f"{dest.name}.part")
                tmp.unlink(missing_ok=True)
                try:
                    with opener.open(url, timeout=60) as r:
                        tmp.write_bytes(r.read())
                    tmp.replace(dest)
                    print(f"  saved {fname}", file=sys.stderr)
                except Exception as e:
                    tmp.unlink(missing_ok=True)
                    print(f"  FAIL {fname}: {e}", file=sys.stderr)
                await page.wait_for_timeout(int(args.delay * 1000))

            await page.wait_for_timeout(post_delay_ms)

        await browser.close()


def _post_delay_ms(args: argparse.Namespace) -> int:
    if args.post_delay_ms is not None:
        return max(0, int(args.post_delay_ms))
    return max(0, int(round(args.post_delay * 1000)))


def _cookies_from_state(state_path: Path) -> list[dict]:
    """Load cookies out of a Playwright storage_state.json (for --cdp mode)."""
    import json
    data = json.loads(state_path.read_text())
    return data.get("cookies", [])


# ---------- argparse ----------

def main() -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)

    pl = sub.add_parser("login", help="Interactive login; saves session state")
    pl.add_argument("--state", default="state.json")
    pl.set_defaults(func=cmd_login)

    ps = sub.add_parser("scrape", help="Profile -> posts -> all carousel images")
    ps.add_argument("profile", help="Instagram username (no @)")
    ps.add_argument("--state", default="state.json")
    ps.add_argument("--out", default="images")
    ps.add_argument("--max-posts", type=int, default=24)
    ps.add_argument("--headless", action=argparse.BooleanOptionalAction, default=True)
    ps.add_argument("--cdp", help="Connect to existing CDP endpoint (e.g. ws://127.0.0.1:9222)")
    ps.add_argument("--delay", type=float, default=0.4, help="seconds between image downloads")
    ps.add_argument("--post-delay", type=float, default=1.0, help="seconds between posts")
    ps.add_argument("--post-delay-ms", type=int, default=None, help="milliseconds between posts; overrides --post-delay")
    ps.add_argument("--post-timeout", type=float, default=45.0, help="seconds allowed to inspect one post")
    ps.add_argument("--force", action="store_true")
    ps.add_argument(
        "--reels-only",
        action="store_true",
        help="Only process /reel/ posts; force-redownload them (sweeps any stale "
             "artifacts from previous runs of the same shortcodes).",
    )
    ps.set_defaults(func=cmd_scrape)

    args = p.parse_args()
    result = asyncio.run(args.func(args))
    if isinstance(result, int):
        sys.exit(result)


if __name__ == "__main__":
    main()
