"""Extract Instagram post links from a profile HTML, fetch each post's HTML,
and download the post images.

Usage:
    # 1) Extract post URLs from a saved profile HTML
    python scrape_posts.py extract profile.html

    # 2) Visit each link and save its HTML
    python scrape_posts.py fetch profile.html --out posts/ [--cookies cookies.txt]

    # 3) Print image URLs found inside one or more post HTML files
    python scrape_posts.py images posts/*.html

    # 4) Download the actual image files from saved post HTML(s)
    python scrape_posts.py download posts/*.html --out images/

Notes:
    Instagram aggressively blocks unauthenticated scraping. For reliable
    fetching, export your browser cookies (Netscape format) and pass with
    --cookies. Without cookies you'll usually get login walls / 401s.
    The CDN itself (instagram.fXXX.fna.fbcdn.net) does NOT require cookies
    once you have the signed URL, so `download` works without them.
"""
from __future__ import annotations

import argparse
import http.cookiejar
import re
import sys
import time
import urllib.request
from pathlib import Path

POST_PATTERN = re.compile(
    r'/(?P<profile>[A-Za-z0-9_.]+)/(?P<type>p|reel|tv)/(?P<shortcode>[A-Za-z0-9_-]+)/'
)

IMG_SRC_PATTERN = re.compile(r'<img\b[^>]*\bsrc="([^"]+)"', re.IGNORECASE)
SRCSET_PATTERN = re.compile(r'\bsrcset="([^"]+)"', re.IGNORECASE)
POST_MEDIA_MARKER = "t51.82787-15"

BASE = "https://www.instagram.com"

UA = (
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) "
    "AppleWebKit/537.36 (KHTML, like Gecko) "
    "Chrome/124.0.0.0 Safari/537.36"
)


def extract_links(html: str) -> list[tuple[str, str, str]]:
    """Return unique (profile, type, shortcode) tuples from HTML."""
    seen: set[tuple[str, str, str]] = set()
    out: list[tuple[str, str, str]] = []
    for m in POST_PATTERN.finditer(html):
        key = (m["profile"], m["type"], m["shortcode"])
        if key in seen:
            continue
        seen.add(key)
        out.append(key)
    return out


def build_opener(cookies_path: str | None) -> urllib.request.OpenerDirector:
    handlers = []
    if cookies_path:
        jar = http.cookiejar.MozillaCookieJar(cookies_path)
        jar.load(ignore_discard=True, ignore_expires=True)
        handlers.append(urllib.request.HTTPCookieProcessor(jar))
    opener = urllib.request.build_opener(*handlers)
    opener.addheaders = [
        ("User-Agent", UA),
        ("Accept-Language", "en-US,en;q=0.9"),
    ]
    return opener


def fetch(opener: urllib.request.OpenerDirector, url: str, timeout: int = 30) -> str:
    with opener.open(url, timeout=timeout) as resp:
        return resp.read().decode("utf-8", errors="replace")


def _highest_res_from_srcset(srcset: str) -> str:
    """Pick the largest-width URL from a srcset value."""
    best_url, best_w = "", -1
    for entry in srcset.split(","):
        entry = entry.strip()
        if not entry:
            continue
        parts = entry.rsplit(" ", 1)
        url = parts[0].strip()
        w = 0
        if len(parts) == 2 and parts[1].endswith("w"):
            try:
                w = int(parts[1][:-1])
            except ValueError:
                w = 0
        if w > best_w:
            best_url, best_w = url, w
    return best_url


def extract_image_urls(html: str) -> list[str]:
    """Return unique post-media image URLs (deduped, srcset-aware).

    Filters to the post-photo CDN path (`t51.82787-15`) so profile
    pictures and comment avatars are excluded.
    """
    seen: set[str] = set()
    out: list[str] = []

    for tag_match in re.finditer(r"<img\b[^>]*>", html, re.IGNORECASE):
        tag = tag_match.group(0)
        if POST_MEDIA_MARKER not in tag:
            continue

        url = ""
        srcset_match = SRCSET_PATTERN.search(tag)
        if srcset_match:
            url = _highest_res_from_srcset(srcset_match.group(1))
        if not url:
            src_match = re.search(r'\bsrc="([^"]+)"', tag)
            if src_match:
                url = src_match.group(1)

        if not url or POST_MEDIA_MARKER not in url:
            continue
        # HTML entities in attributes
        url = url.replace("&amp;", "&")
        if url in seen:
            continue
        seen.add(url)
        out.append(url)
    return out


def _filename_for(url: str, prefix: str = "") -> str:
    """Derive a stable filename from a CDN URL (uses the basename before query)."""
    path = url.split("?", 1)[0]
    name = path.rsplit("/", 1)[-1] or "image.jpg"
    return f"{prefix}{name}" if prefix else name


def download_binary(opener: urllib.request.OpenerDirector, url: str, dest: Path, timeout: int = 60) -> int:
    with opener.open(url, timeout=timeout) as resp:
        data = resp.read()
    dest.write_bytes(data)
    return len(data)


def cmd_extract(args: argparse.Namespace) -> None:
    html = Path(args.html).read_text(encoding="utf-8", errors="replace")
    links = extract_links(html)
    for profile, type_, shortcode in links:
        print(f"{BASE}/{profile}/{type_}/{shortcode}/")
    print(f"\n[{len(links)} unique links]", file=sys.stderr)


def cmd_fetch(args: argparse.Namespace) -> None:
    html = Path(args.html).read_text(encoding="utf-8", errors="replace")
    links = extract_links(html)
    out_dir = Path(args.out)
    out_dir.mkdir(parents=True, exist_ok=True)

    opener = build_opener(args.cookies)

    for i, (profile, type_, shortcode) in enumerate(links, 1):
        url = f"{BASE}/{profile}/{type_}/{shortcode}/"
        dest = out_dir / f"{profile}_{type_}_{shortcode}.html"
        if dest.exists() and not args.force:
            print(f"[{i}/{len(links)}] skip (exists): {dest.name}")
            continue
        try:
            page = fetch(opener, url)
            dest.write_text(page, encoding="utf-8")
            print(f"[{i}/{len(links)}] saved: {dest.name} ({len(page):,} chars)")
        except Exception as e:
            print(f"[{i}/{len(links)}] FAIL {url}: {e}", file=sys.stderr)
        time.sleep(args.delay)


def cmd_images(args: argparse.Namespace) -> None:
    total = 0
    for path_str in args.html:
        path = Path(path_str)
        html = path.read_text(encoding="utf-8", errors="replace")
        urls = extract_image_urls(html)
        for u in urls:
            print(u)
        total += len(urls)
        print(f"# {path.name}: {len(urls)} images", file=sys.stderr)
    print(f"\n[{total} total image URLs]", file=sys.stderr)


def cmd_download(args: argparse.Namespace) -> None:
    out_dir = Path(args.out)
    out_dir.mkdir(parents=True, exist_ok=True)
    opener = build_opener(args.cookies)

    for path_str in args.html:
        path = Path(path_str)
        html = path.read_text(encoding="utf-8", errors="replace")
        urls = extract_image_urls(html)
        if not urls:
            print(f"[{path.name}] no images found", file=sys.stderr)
            continue

        # Group images per source HTML in its own subdirectory.
        post_dir = out_dir / path.stem
        post_dir.mkdir(parents=True, exist_ok=True)

        print(f"[{path.name}] {len(urls)} images -> {post_dir}/")
        for i, url in enumerate(urls, 1):
            fname = _filename_for(url, prefix=f"{i:02d}_")
            dest = post_dir / fname
            if dest.exists() and not args.force:
                print(f"  [{i}/{len(urls)}] skip (exists): {fname}")
                continue
            try:
                n = download_binary(opener, url, dest)
                print(f"  [{i}/{len(urls)}] saved {fname} ({n:,} bytes)")
            except Exception as e:
                print(f"  [{i}/{len(urls)}] FAIL: {e}", file=sys.stderr)
            time.sleep(args.delay)


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)

    pe = sub.add_parser("extract", help="Print post URLs found in HTML")
    pe.add_argument("html")
    pe.set_defaults(func=cmd_extract)

    pf = sub.add_parser("fetch", help="Fetch each post's HTML to --out")
    pf.add_argument("html")
    pf.add_argument("--out", default="posts")
    pf.add_argument("--cookies", help="Netscape cookies.txt (recommended)")
    pf.add_argument("--delay", type=float, default=2.0, help="seconds between requests")
    pf.add_argument("--force", action="store_true", help="overwrite existing files")
    pf.set_defaults(func=cmd_fetch)

    pa = sub.add_parser("all", help="extract + fetch")
    pa.add_argument("html")
    pa.add_argument("--out", default="posts")
    pa.add_argument("--cookies")
    pa.add_argument("--delay", type=float, default=2.0)
    pa.add_argument("--force", action="store_true")
    pa.set_defaults(func=cmd_fetch)

    pi = sub.add_parser("images", help="Print post-image URLs from saved HTML")
    pi.add_argument("html", nargs="+", help="one or more saved post HTML files")
    pi.set_defaults(func=cmd_images)

    pd = sub.add_parser("download", help="Download post images from saved HTML")
    pd.add_argument("html", nargs="+", help="one or more saved post HTML files")
    pd.add_argument("--out", default="images")
    pd.add_argument("--cookies", help="Netscape cookies.txt (usually NOT needed)")
    pd.add_argument("--delay", type=float, default=0.5)
    pd.add_argument("--force", action="store_true")
    pd.set_defaults(func=cmd_download)

    args = p.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
