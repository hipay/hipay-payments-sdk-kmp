#!/usr/bin/env python3
"""Generate the mobile SDK pages of the HiPay public docs (Mintlify) from this repo's MkDocs pages.

Usage: scripts/mintlify_convert.py <public-docs-repo> <sdk-version>

MkDocs (docs/) is the source; the public docs repository (Mintlify) receives a generated copy of the
pages listed in docs/mintlify-map.json. Run it on a checkout of that repository, review the diff there,
and push a branch: the docs team merges it.

What it writes, and nothing else:
  - one .mdx per mapped page: docs/guide/x.md -> guides/online-payments/mobile-sdk/x.mdx,
    docs/reference/x.md -> references/sdk/mobile-sdk/x.mdx (the map's "folders"). Any other .mdx in
    these two folders is deleted only if this script generated it ("Generated from" comment): pages the
    docs team adds there are left alone;
  - the legacy folder (mobile-sdk/): its mapped pages are deleted, then its empty directories;
  - docs.json: the mobile SDK navigation entries, and the /mobile-sdk/* redirects to the new pages.
    It is rewritten only when something changed, so a second run is a no-op.

How a page is produced (see convert()):
  1. inline the shared fragments (`--8<--` includes);
  2. turn the MkDocs title into Mintlify front matter;
  3. translate MkDocs Material syntax into Mintlify components (callouts, tabs, steps, accordions);
  4. rewrite links to Mintlify paths, escape what MDX would read as syntax, apply the docs code style;
  5. add the "generated from" comment, and the version notice on reference pages.

A https://docs.hipay.com link that is a redirect source in docs.json stops the run: fix the MkDocs
source with the final destination. A link to no known page only warns (the docs team may be moving it).

The docs team also edits these pages in the Mintlify web editor. scripts/mintlify_pull.py brings their
edits back here; this script then keeps their files byte for byte whenever the content is unchanged
(keep_editor_format), so a sync only shows real changes.
"""
import json
import posixpath
import re
import sys
from pathlib import Path

from mintlify_common import DOCS, REPO, fail, legacy_slugs, load_map, owned_prefixes, slug

# MkDocs admonition type (`!!! note`) -> Mintlify callout component (<Note>).
CALLOUTS = {"note": "Note", "warning": "Warning", "danger": "Warning", "tip": "Tip", "info": "Info"}

# Tags MDX may keep as tags. Any other `<` in prose is escaped so MDX does not read it as JSX.
KNOWN_TAGS = {"Note", "Warning", "Tip", "Info", "Tabs", "Tab", "CodeGroup", "Steps", "Step", "Card", "CardGroup",
              "AccordionGroup", "Accordion",
              "table", "colgroup", "col", "thead", "tbody", "tr", "th", "td", "code"}

GITHUB = "https://github.com/hipay/hipay-payments-sdk-kmp"
# Opens the comment on every generated page: only pages carrying it are ever deleted.
GENERATED_MARK = "Generated from"


# ---------------------------------------------------------------- markdown -> MDX

def expand_snippets(text):
    """Inline the pymdownx.snippets includes (`--8<-- "path"`, path from the repo root).

    Mintlify has no include: the fragment is copied into each page. mintlify_pull.py folds it back
    into its own file (fold_snippets there).
    """
    def inc(match):
        path = REPO / match.group(1)
        if not path.is_file():
            fail(f"snippet not found: {match.group(1)}")
        return path.read_text().rstrip("\n")
    return re.sub(r'(?m)^--8<-- "([^"]+)"$', inc, text)


def split_front(text, source):
    """Split a MkDocs page into (title, description, body). The first line must be the H1.

    The description is the first paragraph in plain text. It is no longer written to the front
    matter (the docs team removes descriptions), but the caller signature keeps it available.
    """
    lines = text.split("\n")
    if not lines[0].startswith("# "):
        fail(f"{source}: first line must be the H1")
    title = lines[0][2:].strip()
    body = "\n".join(lines[1:]).lstrip("\n")
    first = body.split("\n\n", 1)[0]
    if first.startswith(("#", "```", "!!!", "===", "|", "-")):
        first = ""
    desc = re.sub(r"\[([^\]]+)\]\([^)]+\)", r"\1", first)   # [label](url) -> label
    desc = re.sub(r"[*`]", "", " ".join(desc.split()))       # drop emphasis and code marks
    return title, desc, body


def dedent4(block):
    """Remove the 4-space indentation MkDocs uses for the body of admonitions and tabs."""
    return "\n".join(l[4:] if l.startswith("    ") else l.lstrip() if not l.strip() else l for l in block)


def indented_block(lines, i):
    """Collect the 4-space indented block (blank lines included) starting at lines[i].

    Returns the block without its trailing blank lines, and the index of the first line after it.
    """
    block = []
    while i < len(lines) and (lines[i].startswith("    ") or not lines[i].strip()):
        block.append(lines[i])
        i += 1
    while block and not block[-1].strip():
        block.pop()
        i -= 1
    return block, i


def indent(text, n):
    """Indent every non-blank line by n spaces (blank lines stay empty, as the editor saves them)."""
    return "\n".join((" " * n + l) if l.strip() else "" for l in text.split("\n"))


def convert_blocks(text):
    """Translate MkDocs Material block syntax into Mintlify components, outside code fences.

    MkDocs                                        Mintlify
    !!! note "Title" + indented body          ->  <Note>**Title** + body</Note>
    consecutive ??? kind "Title" blocks       ->  <AccordionGroup><Accordion title="Title">
    <!-- mintlify:steps --> ### Title ...     ->  <Steps><Step title="Title">
      <!-- /mintlify:steps -->
    consecutive === "Label" tabs, code only   ->  <CodeGroup> (each fence labelled)
    consecutive === "Label" tabs, with text   ->  <Tabs><Tab title="Label">
    """
    lines, out, i, fence = text.split("\n"), [], 0, False
    while i < len(lines):
        ln = lines[i]
        if ln.lstrip().startswith("```"):
            fence = not fence

        # Callout: `!!! type "optional title"`, body indented by 4 spaces.
        if not fence and (m := re.match(r'^!!! (\w+)(?: "(.*)")?\s*$', ln)):
            kind = CALLOUTS.get(m.group(1))
            if not kind:
                fail(f"unsupported admonition: {m.group(1)}")
            block, i = indented_block(lines, i + 1)
            inner = dedent4(block).strip("\n")
            title = f"**{m.group(2)}**\n\n" if m.group(2) else ""
            out += [f"<{kind}>", title + inner, f"</{kind}>"]
            continue

        # Accordions: a run of collapsible blocks (`??? type "Title"`) becomes one group.
        if not fence and re.match(r'^\?\?\? \w+ "(.*)"\s*$', ln):
            out.append("<AccordionGroup>")
            first = True
            while i < len(lines) and (m := re.match(r'^\?\?\? \w+ "(.*)"\s*$', lines[i])):
                block, i = indented_block(lines, i + 1)
                if not first:
                    out.append("")
                first = False
                out += [f'  <Accordion title="{m.group(1)}">', indent(dedent4(block).strip("\n"), 4), "  </Accordion>"]
                # Skip the blank lines between two accordions; stop at anything else.
                j = i
                while j < len(lines) and not lines[j].strip():
                    j += 1
                if j < len(lines) and lines[j].startswith("??? "):
                    i = j
            out.append("</AccordionGroup>")
            continue

        # Steps: Material has no steps component, so a marked region of ### headings stands for one.
        if not fence and ln.strip() == "<!-- mintlify:steps -->":
            end = lines.index("<!-- /mintlify:steps -->", i)
            steps = re.split(r"(?m)^### ", "\n".join(lines[i + 1:end]))
            if steps[0].strip():
                fail("text between the steps marker and the first ### step")
            out.append("<Steps>")
            for step in steps[1:]:
                title, _, body = step.partition("\n")
                out += [f'  <Step title="{title.strip()}">', indent(body.strip("\n"), 4), "  </Step>"]
            out.append("</Steps>")
            i = end + 1
            continue

        # Content tabs: a run of `=== "Label"` blocks. Code-only tabs become a CodeGroup.
        if not fence and re.match(r'^=== "(.*)"\s*$', ln):
            tabs = []
            while i < len(lines) and (m := re.match(r'^=== "(.*)"\s*$', lines[i])):
                block, i = indented_block(lines, i + 1)
                tabs.append((m.group(1), dedent4(block).strip("\n")))
                # Skip the blank lines between two tabs; stop at anything else.
                j = i
                while j < len(lines) and not lines[j].strip():
                    j += 1
                if j < len(lines) and lines[j].startswith("=== "):
                    i = j
            code_only = all(re.fullmatch(r"```[^\n]*\n.*?\n```", body, re.S) for _, body in tabs)
            if code_only:
                out += ["<CodeGroup>", ""]
                for label, body in tabs:
                    # The tab label becomes the fence title: ```kotlin -> ```kotlin Label
                    out += [re.sub(r"^```(\w*)", lambda f: f"```{f.group(1)} {label}", body, count=1), ""]
                out.append("</CodeGroup>")
            else:
                out.append("<Tabs>")
                for label, body in tabs:
                    out += [f'  <Tab title="{label}">', indent(body, 4), "  </Tab>"]
                out.append("</Tabs>")
            continue

        out.append(ln)
        i += 1
    return "\n".join(out)


def decorate_fences(text):
    """Apply the docs code style to every code block opener.

    ```kotlin                  -> ```kotlin lines wrap
    ```kotlin { .expandable }  -> ```kotlin expandable lines wrap   (collapsible on Mintlify)
    ```kotlin Label            -> ```kotlin Label lines wrap        (inside a CodeGroup)
    Mermaid diagrams and unlabelled fences are left alone.
    """
    out, fence = [], False
    for ln in text.split("\n"):
        m = re.match(r"^(\s*)```(.*)$", ln)
        if m and not fence:
            fence = True
            info = m.group(2).strip()
            if info and not info.startswith("mermaid"):
                expandable = "{ .expandable }" in info
                words = info.replace("{ .expandable }", "").split()
                ln = m.group(1) + "```" + " ".join(words + (["expandable"] if expandable else []) + ["lines", "wrap"])
        elif m:
            fence = False
        out.append(ln)
    return "\n".join(out)


def strip_markdown_attributes(text):
    """`markdown` attributes only tell MkDocs to render Markdown inside HTML; MDX does it on its own."""
    return re.sub(r'\s+markdown(="[^"]*")?(?=[\s/>])', "", text)


def escape_prose(text):
    """Make prose safe for MDX, outside code fences and inline code.

    - drop HTML comments (MDX rejects them);
    - turn <https://...> autolinks into [url](url);
    - escape { and } (MDX expressions);
    - escape < unless it opens or closes a known tag (MDX would read it as JSX).
    """
    out, fence = [], False
    for ln in text.split("\n"):
        if ln.lstrip().startswith("```"):
            fence = not fence
            out.append(ln)
            continue
        if fence:
            out.append(ln)
            continue
        # Even parts are prose, odd parts are inline code (`...`), left untouched.
        parts = re.split(r"(`[^`]*`)", ln)
        for k in range(0, len(parts), 2):
            p = re.sub(r"<!--.*?-->", "", parts[k])
            p = re.sub(r"<(https?://[^>\s]+)>", r"[\1](\1)", p)
            p = p.replace("{", r"\{").replace("}", r"\}")
            p = re.sub(r"<(?!/?(%s)\b)" % "|".join(KNOWN_TAGS), "&lt;", p)
            parts[k] = p
        out.append("".join(parts))
    return "\n".join(out)


def nav_pages(node):
    """Every page id listed in a navigation tree."""
    if isinstance(node, str):
        yield node
    elif isinstance(node, list):
        for it in node:
            yield from nav_pages(it)
    elif isinstance(node, dict):
        for key in ("tabs", "groups", "pages"):
            yield from nav_pages(node.get(key, []))


def site_index(target, m, pages):
    """What a docs.hipay.com link is checked against: the redirects and the known page ids."""
    data = json.loads((target / "docs.json").read_text())
    redirects = {r["source"].rstrip("/") or "/": r["destination"] for r in data.get("redirects", [])}
    known = {str(p.relative_to(target).with_suffix("")) for p in target.rglob("*.mdx")
             if "node_modules" not in p.parts}
    known |= set(nav_pages(data["navigation"]))
    known |= {slug(m, s) for s in pages}
    return {"redirects": redirects, "known": known}


def check_site_link(rel, source, site):
    """Stop on a redirected docs.hipay.com path (naming its final destination); warn on an unknown one."""
    path = re.split(r"[#?]", rel)[0].rstrip("/") or "/"
    if path in site["redirects"]:
        seen, dest = {path}, site["redirects"][path]
        while (nxt := re.split(r"[#?]", dest)[0].rstrip("/")) in site["redirects"] and nxt not in seen:
            seen.add(nxt)
            dest = site["redirects"][nxt]
        fail(f"{source}: https://docs.hipay.com{rel} is redirected: use {dest}")
    page = path.strip("/") or "index"
    if page not in site["known"]:
        print(f"warning: {source}: https://docs.hipay.com{rel} matches no page", file=sys.stderr)


def rewrite_links(text, source, m, published, site):
    """Rewrite Markdown links for Mintlify, outside code fences.

    https://docs.hipay.com/x         -> /x (same site); stop if /x is redirected, warn if no page has it
    relative link to a published page -> /<slug>#anchor
    relative link to an MkDocs-only page -> the versioned MkDocs site
    external URL, mailto:, #anchor   -> unchanged
    anything else                    -> stop: a broken link would only show up after publication
    """
    base = posixpath.dirname(source)

    def repl(match):
        label, target = match.group(1), match.group(2)
        if target.startswith("https://docs.hipay.com/"):
            rel = "/" + target[len("https://docs.hipay.com/"):]
            check_site_link(rel, source, site)
            return f"[{label}]({rel})"
        if re.match(r"^[a-z]+:", target) or target.startswith("#"):
            return match.group(0)
        path, _, anchor = target.partition("#")
        resolved = posixpath.normpath(posixpath.join(base, path))
        frag = f"#{anchor}" if anchor else ""
        if resolved in published:
            return f"[{label}](/{slug(m, resolved)}{frag})"
        if (DOCS / resolved).is_file():
            return f"[{label}]({m['versionedSite']}{resolved[:-3]}/{frag})"
        fail(f"{source}: broken link {target}")

    out, fence = [], False
    for ln in text.split("\n"):
        if ln.lstrip().startswith("```"):
            fence = not fence
        out.append(ln if fence or ln.lstrip().startswith("```") else
                   re.sub(r"\[([^\]]+)\]\(([^)\s]+)\)", repl, ln))
    return "\n".join(out)


def convert(source, m, published, version, sidebar, site):
    """Produce the full MDX text of one page (front matter + body).

    Page layout, matching how the docs team saves pages in the editor:
      guide pages:      front matter, generated-from comment, body;
      reference pages:  front matter, introduction, comment, version notice, rest of the body.
    """
    text = expand_snippets((DOCS / source).read_text())
    title, _, body = split_front(text, source)
    body = convert_blocks(body)
    body = rewrite_links(body, source, m, published, site)
    body = decorate_fences(escape_prose(strip_markdown_attributes(body))).strip()
    front = [f'title: "{title}"']
    if sidebar and sidebar != title:
        front.append(f'sidebarTitle: "{sidebar}"')
    header = f"{{/* {GENERATED_MARK} {GITHUB} docs/{source}, SDK {version}. Edit the source, not this page. */}}"
    if source.startswith("reference/"):
        # The version notice closes the introduction text, before the first section or component.
        banner = (f"<Info>\nDocuments SDK {version}. Other versions, the changelog and the upgrade notes are on "
                  f"the [versioned documentation]({m['versionedSite']}).\n</Info>")
        first = re.search(r"(?m)^(## |<[A-Z])", body)
        cut = first.start() if first else len(body)
        # Reference pages carry the generated-from comment after their introduction, as the editor saves them.
        body = "\n\n".join(p for p in (body[:cut].strip(), header, banner, body[cut:].strip()) if p)
    else:
        body = header + "\n\n" + body
    return "---\n" + "\n".join(front) + "\n---\n\n" + body.strip() + "\n"


# ---------------------------------------------------------------- keeping the editor's layout
#
# The Mintlify web editor rewrites the layout of a page when the docs team saves it (indentation,
# blank lines, where comments sit) and is not consistent from one page to the next. Rewriting their
# files with our own layout would show dozens of meaningless lines in every sync. So a page is only
# rewritten when its content changes.

def same_content(a, b):
    """Equal once the layout the web editor varies is ignored: indentation, blank lines, comments."""
    def norm(text):
        text = re.sub(r"\{/\*.*?\*/\}", "", text)
        return [l.strip() for l in text.split("\n") if l.strip()]
    return norm(a) == norm(b)


def keep_editor_format(dest, new, previous=()):
    """The text to write for one page.

    The current file is `dest`, or before a migration the first existing file of `previous` (legacy path).
    - new page: the generated text;
    - same body (layout aside): the docs team's file, with only the front matter replaced;
    - different body: the generated text.
    """
    dest = next((p for p in (dest, *previous) if p.is_file()), None)
    if not dest:
        return new
    old = dest.read_text()
    split = re.compile(r"^---\n.*?\n---\n", re.S)
    old_front, new_front = split.match(old), split.match(new)
    if not (old_front and new_front) or not same_content(old[old_front.end():], new[new_front.end():]):
        return new
    return new_front.group(0) + old[old_front.end():]


# ---------------------------------------------------------------- docs.json
#
# docs.json is shared with the docs team. This script only:
#   - places the guide pages in their group (map order), where the first of ours, or of the entries
#     they replace, stood;
#   - replaces the whole reference group it owns;
#   - removes our pages, current or legacy ids, from anywhere else (a page moved leaves its old place);
#   - keeps one /mobile-sdk/* redirect per migrated page (patch_redirects).
# It fails, rather than guess, when a group in the map no longer exists (renamed or moved by the
# docs team).

def find_group(nodes, path, where):
    """Find a nested navigation group by its title path, starting at the tab name."""
    tab = next((t for t in nodes["navigation"]["tabs"] if t.get("tab") == path[0]), None)
    if not tab:
        fail(f"docs.json: tab '{path[0]}' not found ({where})")
    items, node = tab["groups"], tab
    for name in path[1:]:
        node = next((g for g in items if isinstance(g, dict) and g.get("group") == name), None)
        if not node:
            fail(f"docs.json: group '{' > '.join(path)}' not found ({where}); it was renamed or moved")
        items = node["pages"]
    return node


def patch_nav(docs_json, m, removed=frozenset()):
    """Return docs.json (parsed) with the mobile SDK entries placed as the map says."""
    nav = json.loads(docs_json)
    prefixes = owned_prefixes(m)
    # Ours: mapped pages (current and legacy ids) and the generated pages just removed. A page the docs
    # team added to our folders is not ours: its navigation entry stays.
    sources = [g["source"] for g in m["guide"]] + list(nav_pages(m["reference"]["pages"]))
    ourids = ({slug(m, s) for s in sources} | {o for s in sources for o in legacy_slugs(m, s)}
              | set(removed))

    # Guide pages go into groups the docs team owns: place ours in map order, where the first of ours
    # (or of the placeholders they replace) stood, and leave every other entry untouched.
    placed, home = {}, {}
    for g in m["guide"]:
        node = find_group(nav, g["group"], g["source"])
        placed.setdefault(id(node), (node, []))[1].append(g)
        home[slug(m, g["source"])] = id(node)
    for node, entries in placed.values():
        ourpages = [slug(m, g["source"]) for g in entries]
        drop = (set(ourpages) | {r for g in entries for r in g.get("replaces", [])}
                | {old for g in entries for old in legacy_slugs(m, g["source"])})

        def dropped(p):  # a page of ours (legacy id too), or a page or group the map says ours replaces
            return (p if isinstance(p, str) else p.get("group")) in drop

        pos = next((k for k, p in enumerate(node["pages"]) if dropped(p)), len(node["pages"]))
        rest = [p for p in node["pages"] if not dropped(p)]
        before = [p for p in node["pages"][:pos] if not dropped(p)]
        node["pages"] = before + ourpages + rest[len(before):]

    # The reference group is ours entirely: rebuilt from the map on every run.
    def build(items):
        return [slug(m, it) if isinstance(it, str) else {"group": it["group"], "pages": build(it["pages"])}
                for it in items]

    parent = find_group(nav, m["reference"]["parent"], "reference")
    ours = {"group": m["reference"]["group"], "pages": build(m["reference"]["pages"])}

    def owned(g):  # our group, found by its pages so that renaming it never leaves the old one behind
        flat = json.dumps(g.get("pages", []))
        return g.get("group") == ours["group"] or any(f'"{p}' in flat for p in prefixes)

    idx = next((k for k, g in enumerate(parent["pages"]) if isinstance(g, dict) and owned(g)), None)
    if idx is None:
        parent["pages"].append(ours)
    else:
        parent["pages"][idx] = ours

    def prune(items, node):  # drop our pages from anywhere but their own group
        keep = []
        for it in items:
            if isinstance(it, str) and it in ourids and home.get(it) != id(node):
                continue
            if isinstance(it, dict) and "pages" in it and it is not ours:
                it["pages"] = prune(it["pages"], it)
            keep.append(it)
        return keep

    for tab in nav["navigation"]["tabs"]:
        tab["groups"] = prune(tab["groups"], tab)
    return nav


def patch_redirects(nav, m, pages, migrated, target):
    """Keep one redirect per migrated page: /mobile-sdk/<source> -> /<slug>. Edits `nav` in place.

    Only sources under a legacy folder are ours: updated in place or appended, never reordered.
    A docs team redirect to a legacy page is pointed at its new page. New pages get no redirect.
    `migrated` holds the legacy ids found on disk this run; the existing redirects keep the others.
    """
    new_id = {"/" + old: "/" + slug(m, s) for s in pages for old in legacy_slugs(m, s)}
    legacy = tuple("/" + f + "/" for f in m.get("legacyFolders", []))
    redirects = nav.get("redirects", [])
    have = set()
    for r in redirects:
        path, sep, frag = r["destination"].partition("#")
        if r["source"].startswith(legacy):
            if r["source"] not in new_id:
                fail(f"docs.json: redirect {r['source']} matches no page in the map")
            if (target / (r["source"][1:] + ".mdx")).is_file():
                fail(f"docs.json: redirect source {r['source']} is still a page")
            r["destination"], r["permanent"] = new_id[r["source"]], True
            have.add(r["source"])
        elif path.startswith(legacy):
            if path not in new_id:
                fail(f"docs.json: redirect {r['source']} -> {r['destination']} matches no page in the map")
            r["destination"] = new_id[path] + sep + frag
    for old in sorted(migrated, key=list(new_id).index):
        if old not in have:
            redirects.append({"source": old, "destination": new_id[old], "permanent": True})
    if redirects:
        nav["redirects"] = redirects


def dump_like(data, original):
    """Serialise docs.json as the docs team writes it, so the diff only shows navigation changes.

    indent=2, except the objects the original file writes on one line (`{ "label": ..., "href": ... }`
    in the footer), which stay on one line.
    """
    inline = {json.dumps(json.loads(t), sort_keys=True) for t in re.findall(r"\{ \"[^{}\n]*\}", original)}

    def enc(v, ind):
        pad, inner = " " * ind, " " * (ind + 2)
        if isinstance(v, dict):
            if json.dumps(v, sort_keys=True) in inline:
                return "{ " + ", ".join(f"{json.dumps(k)}: {json.dumps(x, ensure_ascii=False)}" for k, x in v.items()) + " }"
            if not v:
                return "{}"
            return "{\n" + ",\n".join(f"{inner}{json.dumps(k)}: {enc(x, ind + 2)}" for k, x in v.items()) + f"\n{pad}}}"
        if isinstance(v, list):
            if not v:
                return "[]"
            return "[\n" + ",\n".join(inner + enc(x, ind + 2) for x in v) + f"\n{pad}]"
        return json.dumps(v, ensure_ascii=False)

    return enc(data, 0)


# ---------------------------------------------------------------- main

def migrate_legacy(target, m, pages):
    """The mapped pages still in a legacy folder, as redirect sources; stop on any other file there."""
    found = []
    for folder in m.get("legacyFolders", []):
        mapped = {f"{folder}/{s[:-3]}.mdx": "/" + legacy for s in pages for legacy in legacy_slugs(m, s)
                  if legacy.startswith(folder + "/")}
        for f in sorted((target / folder).rglob("*")) if (target / folder).is_dir() else []:
            rel = str(f.relative_to(target))
            if f.is_file() and rel not in mapped:
                fail(f"{rel}: unknown file in the legacy folder; move or delete it first")
            if f.is_file():
                found.append(mapped[rel])
    return found


def remove_legacy(target, m, migrated):
    """Delete the migrated pages, then the directories left empty."""
    for old in migrated:
        (target / (old[1:] + ".mdx")).unlink()
    for folder in m.get("legacyFolders", []):
        root = target / folder
        if root.is_dir():
            for d in sorted((p for p in root.rglob("*") if p.is_dir()), key=lambda p: -len(p.parts)) + [root]:
                if not any(d.iterdir()):
                    d.rmdir()


def main():
    if len(sys.argv) != 3:
        fail("usage: mintlify_convert.py <public-docs-repo> <sdk-version>")
    target, version = Path(sys.argv[1]), sys.argv[2]
    m, pages = load_map()
    published = set(pages)
    migrated = migrate_legacy(target, m, pages)   # checked before anything is written
    site = site_index(target, m, pages)

    # Sidebar label of each reference page: its group prefix removed
    # ("Android configuration" in group "Android" -> "Configuration").
    sidebar = {}

    def titles(items, group=None):
        for it in items:
            if isinstance(it, str):
                sidebar[it] = group
            else:
                titles(it["pages"], it["group"])

    titles(m["reference"]["pages"])
    guide_sidebar = {g["source"]: g.get("sidebarTitle") for g in m["guide"]}

    written = set()
    for source in pages:
        group = sidebar.get(source)
        title = split_front(expand_snippets((DOCS / source).read_text()), source)[0]
        side = title[len(group) + 1:].capitalize() if group and title.startswith(group + " ") else None
        side = guide_sidebar.get(source) or side
        dest = target / (slug(m, source) + ".mdx")
        dest.parent.mkdir(parents=True, exist_ok=True)
        legacy = [target / (old + ".mdx") for old in legacy_slugs(m, source)]
        dest.write_text(keep_editor_format(dest, convert(source, m, published, version, side, site), legacy))
        written.add(dest)

    # A page removed from the map disappears from the owned folders; a page we did not generate stays.
    removed = set()
    for folder in m["folders"].values():
        for stale in (target / folder).rglob("*.mdx"):
            if stale not in written and GENERATED_MARK in stale.read_text():
                stale.unlink()
                removed.add(str(stale.relative_to(target))[:-4])
    remove_legacy(target, m, migrated)

    docs_json = target / "docs.json"
    before = docs_json.read_text()
    nav = patch_nav(before, m, removed)
    patch_redirects(nav, m, pages, migrated, target)
    if nav != json.loads(before):
        docs_json.write_text(dump_like(nav, before) + "\n")
        print("docs.json: navigation and redirects updated")
    print(f"{len(written)} pages written, {len(migrated)} legacy pages migrated")


if __name__ == "__main__":
    main()
