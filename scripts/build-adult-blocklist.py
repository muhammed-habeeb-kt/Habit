#!/usr/bin/env python3
"""Build the Habit offline adult-domain binary index (Option B).

Sources:
  01_oisd_nsfw.txt
  02_hagezi_nsfw.txt
  05_habit_existing_83.txt (+ src/data/blocklist.json fallback)

Every clean domain is hashed with SHA-256, the first 16 bytes are split into two
big-endian signed int64 values, and all unique (hi, lo) pairs are sorted and
written as:
  4 bytes magic "HAD1"
  4 bytes big-endian signed int32 count
  count * 16 bytes struct.pack(">qq", hi, lo)
"""

import hashlib
import ipaddress
import json
import re
import struct
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_SOURCE_DIR = Path("/storage/emulated/0/1 freebuff/Habit/site_blocking_files")
OUTPUT = ROOT / "modules/habit-native/android/src/main/assets/adult_domains.bin"
HABIT_JSON = ROOT / "src/data/blocklist.json"

SAFE_PORTALS = {
    "google.com",
    "youtube.com",
    "wikipedia.org",
    "wikimedia.org",
    "github.com",
    "githubusercontent.com",
    "telegram.org",
    "t.me",
    "whatsapp.com",
    "instagram.com",
    "facebook.com",
    "discord.com",
    "reddit.com",
    "x.com",
    "twitter.com",
    "microsoft.com",
    "apple.com",
    "amazon.com",
    "android.com",
    "openai.com",
    "chatgpt.com",
    "cloudflare.com",
}

MOBILE_PREFIXES = ("www.", "m.", "mobile.")
LABEL_RE = re.compile(r"^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
TLD_RE = re.compile(r"^[a-z]{2,63}$")


def clean_line(raw: str) -> str | None:
    """Normalize one list line into a bare lowercase hostname, or None."""
    line = raw.strip()
    # Strip comments (full-line and trailing).
    if not line or line.startswith("#") or line.startswith("!"):
        return None
    if " #" in line:
        line = line.split(" #", 1)[0].strip()
    if "#" in line and line.startswith("#"):
        return None

    # Hosts-file prefixes.
    if line.startswith("0.0.0.0 "):
        line = line[len("0.0.0.0 "):].strip()
    elif line.startswith("127.0.0.1 "):
        line = line[len("127.0.0.1 "):].strip()
    elif line.startswith("::1 "):
        line = line[len("::1 "):].strip()

    # Adblock-style wrappers.
    if line.startswith("||"):
        line = line[2:]
    if line.startswith("*."):
        line = line[2:]
    line = line.lstrip("*.")
    line = line.rstrip("^")
    # Trim any trailing metadata token after whitespace.
    parts = line.split()
    if not parts:
        return None
    line = parts[0]
    line = line.strip().lower().rstrip(".")

    # Strip URL scheme/path if any entry carries one.
    for scheme in ("http://", "https://"):
        if line.startswith(scheme):
            line = line[len(scheme):]
    line = line.split("/", 1)[0].split("?", 1)[0].split("#", 1)[0]
    line = line.split(":", 1)[0].strip(".")
    if not line:
        return None

    for prefix in MOBILE_PREFIXES:
        while line.startswith(prefix) and len(line) > len(prefix):
            line = line[len(prefix):]
    line = line.strip(".")
    if not line:
        return None

    # Reject IP addresses (v4 / v6).
    try:
        ipaddress.ip_address(line)
        return None
    except ValueError:
        pass

    # Basic hostname validation.
    if len(line) > 253 or "." not in line:
        return None
    labels = line.split(".")
    if any(not LABEL_RE.match(label) for label in labels):
        return None
    if not TLD_RE.match(labels[-1]):
        return None
    return line


def is_safe_portal(host: str) -> bool:
    for portal in SAFE_PORTALS:
        if host == portal or host.endswith("." + portal):
            return True
    return False


def hash_pair(host: str) -> tuple[int, int]:
    digest = hashlib.sha256(host.encode("utf-8")).digest()
    hi = int.from_bytes(digest[:8], "big", signed=True)
    lo = int.from_bytes(digest[8:16], "big", signed=True)
    return hi, lo


def read_plain_lines(path: Path, label: str):
    cleaned = set()
    raw_count = 0
    if not path.exists():
        print(f"{label}: MISSING {path}")
        return cleaned
    for raw in path.read_text(encoding="utf-8", errors="ignore").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or line.startswith("!"):
            continue
        raw_count += 1
        host = clean_line(raw)
        if host is None:
            continue
        if is_safe_portal(host):
            continue
        cleaned.add(host)
    print(f"{label}: raw_entries={raw_count} clean_unique={len(cleaned)} file={path}")
    return cleaned


def read_habit_json(path: Path, label: str):
    cleaned = set()
    raw_count = 0
    if not path.exists():
        print(f"{label}: MISSING {path}")
        return cleaned
    try:
        values = json.loads(path.read_text(encoding="utf-8"))
    except Exception as exc:
        print(f"{label}: JSON parse failed: {exc}")
        return cleaned
    for value in values:
        if not isinstance(value, str):
            continue
        raw_count += 1
        host = clean_line(value)
        if host is None or is_safe_portal(host):
            continue
        cleaned.add(host)
    print(f"{label}: raw_entries={raw_count} clean_unique={len(cleaned)} file={path}")
    return cleaned


def main() -> int:
    source_dir = Path(sys.argv[1]) if len(sys.argv) > 1 else DEFAULT_SOURCE_DIR

    oisd = read_plain_lines(source_dir / "01_oisd_nsfw.txt", "01_oisd_nsfw")
    hagezi = read_plain_lines(source_dir / "02_hagezi_nsfw.txt", "02_hagezi_nsfw")
    habit_file = source_dir / "05_habit_existing_83.txt"
    if habit_file.exists():
        habit = read_plain_lines(habit_file, "05_habit_existing_83")
    else:
        habit = read_habit_json(HABIT_JSON, "src/data/blocklist.json")
    habit_json = read_habit_json(HABIT_JSON, "src/data/blocklist.json (also merged)")

    all_domains = oisd | hagezi | habit | habit_json
    print(f"merged_unique_domains={len(all_domains)}")

    pairs = sorted({hash_pair(host) for host in all_domains})
    count = len(pairs)

    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    with OUTPUT.open("wb") as fh:
        fh.write(b"HAD1")
        fh.write(struct.pack(">i", count))
        for hi, lo in pairs:
            fh.write(struct.pack(">qq", hi, lo))

    size = OUTPUT.stat().st_size
    expected_size = 8 + 16 * count
    assert size == expected_size, (size, expected_size)

    # Report the first / middle / last domains in hash-sorted order.
    ordered = sorted(all_domains, key=hash_pair)
    print(f"unique_hashes={count} binary_size={size} bytes -> {OUTPUT}")
    for label, idx in (("first", 0), ("middle", count // 2), ("last", count - 1)):
        host = ordered[idx]
        hi, lo = hash_pair(host)
        print(f"  {label}[{idx}] = {host} -> ({hi}, {lo})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
