"""What mintlify_convert.py and mintlify_pull.py share: the map, page ids and the folders they own.

docs/mintlify-map.json says which MkDocs pages are published and where they go:
  folders       -- first segment of a source (guide|reference) -> folder of the public docs repository;
  legacyFolders -- former folders, migrated away (pages deleted, redirects kept);
  versionedSite -- the versioned MkDocs site, target of links to pages that are not published;
  guide         -- pages placed into groups the docs team owns (Guides tab): source, group path,
                   optional "replaces" (entries ours take the place of) and "sidebarTitle";
  reference     -- the group the converter owns entirely, with its pages and sub-groups in display order.
"""
import json
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
DOCS = REPO / "docs"


def fail(msg):
    """Stop with a message, prefixed with the script name: a half-done docs tree is worse than none."""
    sys.exit(f"{Path(sys.argv[0]).stem}: {msg}")


def load_map(check_files=True):
    """Read the map and return it with the flat list of published sources (paths under docs/)."""
    m = json.loads((DOCS / "mintlify-map.json").read_text())
    pages = [g["source"] for g in m["guide"]]

    def walk(items):
        for it in items:
            if isinstance(it, str):
                pages.append(it)
            else:
                walk(it["pages"])

    walk(m["reference"]["pages"])
    for p in pages:
        slug(m, p)  # fails on a source outside guide/ and reference/
        if check_files and not (DOCS / p).is_file():
            fail(f"mapped page not found: docs/{p}")
    return m, pages


def slug(m, source):
    """The Mintlify page id: guide/overview.md -> guides/online-payments/mobile-sdk/overview."""
    first, _, rest = source.partition("/")
    if first not in m["folders"] or not rest.endswith(".md"):
        fail(f"{source}: a published page must be docs/guide/*.md or docs/reference/*.md")
    return f"{m['folders'][first]}/{rest[:-3]}"


def legacy_slugs(m, source):
    """The former page ids of a source: guide/overview.md -> [mobile-sdk/guide/overview]."""
    return [f"{f}/{source[:-3]}" for f in m.get("legacyFolders", [])]


def owned_prefixes(m):
    """Page id prefixes the converter owns: the current folders and the legacy ones."""
    return tuple(f + "/" for f in list(m["folders"].values()) + m.get("legacyFolders", []))
