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
import re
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
POST_URL = "https://www.instagram.com{path}"  # path includes leading slash


# ---------- session management ----------

async def cmd_login(args: argparse.Namespace) -> None:
    """Open a real browser window so the user logs in, then save storage state."""
    async with async_playwright() as pw:
        browser = await pw.chromium.launch(headless=False)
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

async def collect_post_paths(page: Page, max_posts: int) -> list[str]:
    """Scroll the profile and collect unique post paths (/<user>/p/<sc>/)."""
    seen: set[str] = set()
    last_count = 0
    stable_rounds = 0

    while len(seen) < max_posts and stable_rounds < 3:
        anchors = await page.eval_on_selector_all(
            "a[href*='/p/'], a[href*='/reel/']",
            "els => els.map(a => a.getAttribute('href'))",
        )
        for href in anchors:
            if not href:
                continue
            m = POST_PATTERN.search(href)
            if m:
                seen.add(f"/{m['profile']}/{m['type']}/{m['shortcode']}/")

        if len(seen) == last_count:
            stable_rounds += 1
        else:
            stable_rounds = 0
        last_count = len(seen)

        await page.mouse.wheel(0, 4000)
        await page.wait_for_timeout(900)

    return sorted(seen)[:max_posts]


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


async def collect_post_images(page: Page, path: str, max_slides: int = 20) -> list[str]:
    """Open a post and collect every carousel slide image URL.

    Strategy: pull every image from the main <article> first (Instagram
    pre-renders short carousels). Then click Next a few times to surface
    any lazy-loaded slides on long carousels, deduping by URL basename.
    """
    await page.goto(POST_URL.format(path=path), wait_until="domcontentloaded")
    try:
        await page.wait_for_selector(
            f"img[src*='{POST_MEDIA_MARKER}']", timeout=15_000
        )
    except PWTimeout:
        return []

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

    # First pass: whatever the article currently has.
    _ingest(await _article_post_images(page))

    # Top-up pass for lazy-loaded slides on long carousels.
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
            # No new slides surfaced; carousel is exhausted.
            break

    return urls


# ---------- driver ----------

async def cmd_scrape(args: argparse.Namespace) -> None:
    state = Path(args.state)
    if not state.exists():
        print(f"[scrape] missing session state: {state}. Run 'login' first.", file=sys.stderr)
        sys.exit(2)

    out_dir = Path(args.out) / args.profile
    out_dir.mkdir(parents=True, exist_ok=True)

    async with async_playwright() as pw:
        if args.cdp:
            browser = await pw.chromium.connect_over_cdp(args.cdp)
            context: BrowserContext = browser.contexts[0] if browser.contexts else await browser.new_context()
            await context.add_cookies(_cookies_from_state(state))
        else:
            browser = await pw.chromium.launch(headless=args.headless)
            context = await browser.new_context(storage_state=str(state))

        page = await context.new_page()

        print(f"[scrape] visiting profile @{args.profile}", file=sys.stderr)
        await page.goto(PROFILE_URL.format(user=args.profile), wait_until="domcontentloaded")
        await page.wait_for_timeout(2000)

        post_paths = await collect_post_paths(page, args.max_posts)
        print(f"[scrape] found {len(post_paths)} posts", file=sys.stderr)

        # Use one downloader opener (no cookies needed for CDN).
        opener = build_opener(None)

        for i, path in enumerate(post_paths, 1):
            shortcode = path.rstrip("/").rsplit("/", 1)[-1]
            print(f"[{i}/{len(post_paths)}] {shortcode}", file=sys.stderr)
            try:
                urls = await collect_post_images(page, path)
            except Exception as e:
                print(f"  ERROR: {e}", file=sys.stderr)
                continue
            print(f"  {len(urls)} image(s)", file=sys.stderr)

            for j, url in enumerate(urls, 1):
                fname = _filename_for(url, prefix=f"{shortcode}_{j:02d}_")
                dest = out_dir / fname
                if dest.exists() and not args.force:
                    continue
                try:
                    with opener.open(url, timeout=60) as r:
                        dest.write_bytes(r.read())
                    print(f"  saved {fname}", file=sys.stderr)
                except Exception as e:
                    print(f"  FAIL {fname}: {e}", file=sys.stderr)
                await page.wait_for_timeout(int(args.delay * 1000))

            await page.wait_for_timeout(int(args.post_delay * 1000))

        await browser.close()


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
    ps.add_argument("--post-delay", type=float, default=2.0, help="seconds between posts")
    ps.add_argument("--force", action="store_true")
    ps.set_defaults(func=cmd_scrape)

    args = p.parse_args()
    asyncio.run(args.func(args))


if __name__ == "__main__":
    main()
