#!/usr/bin/env python3
"""Generate the mobile SDK pages of the HiPay public docs (Mintlify) from this repo's MkDocs pages.

Usage: scripts/mintlify_convert.py <public-docs-repo> <sdk-version>

Writes only <public-docs-repo>/<folder>/** and the mobile SDK entries of docs.json, as listed in
docs/mintlify-map.json. MkDocs stays the source: never edit the generated pages by hand.
"""
import json
import posixpath
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
DOCS = REPO / "docs"
CALLOUTS = {"note": "Note", "warning": "Warning", "danger": "Warning", "tip": "Tip", "info": "Info"}
KNOWN_TAGS = {"Note", "Warning", "Tip", "Info", "Tabs", "Tab", "CodeGroup", "Steps", "Step", "Card", "CardGroup",
              "AccordionGroup", "Accordion",
              "table", "colgroup", "col", "thead", "tbody", "tr", "th", "td", "code"}
GITHUB = "https://github.com/hipay/hipay-payments-sdk-kmp"


def fail(msg):
    sys.exit(f"mintlify_convert: {msg}")


# ---------------------------------------------------------------- map

def load_map():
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
        if not (DOCS / p).is_file():
            fail(f"mapped page not found: docs/{p}")
    return m, pages


def slug(m, source):
    return f"{m['folder']}/{source[:-3]}"


# ---------------------------------------------------------------- markdown -> MDX

def expand_snippets(text):
    def inc(match):
        path = REPO / match.group(1)
        if not path.is_file():
            fail(f"snippet not found: {match.group(1)}")
        return path.read_text().rstrip("\n")
    return re.sub(r'(?m)^--8<-- "([^"]+)"$', inc, text)


def split_front(text, source):
    lines = text.split("\n")
    if not lines[0].startswith("# "):
        fail(f"{source}: first line must be the H1")
    title = lines[0][2:].strip()
    body = "\n".join(lines[1:]).lstrip("\n")
    first = body.split("\n\n", 1)[0]
    if first.startswith(("#", "```", "!!!", "===", "|", "-")):
        first = ""
    desc = re.sub(r"\[([^\]]+)\]\([^)]+\)", r"\1", first)
    desc = re.sub(r"[*`]", "", " ".join(desc.split()))
    return title, desc, body


def dedent4(block):
    return "\n".join(l[4:] if l.startswith("    ") else l.lstrip() if not l.strip() else l for l in block)


def indented_block(lines, i):
    """Collect the 4-space indented block (blank lines included) starting at lines[i]."""
    block = []
    while i < len(lines) and (lines[i].startswith("    ") or not lines[i].strip()):
        block.append(lines[i])
        i += 1
    while block and not block[-1].strip():
        block.pop()
        i -= 1
    return block, i


def indent(text, n):
    return "\n".join((" " * n + l) if l.strip() else "" for l in text.split("\n"))


def convert_blocks(text):
    """Admonitions -> callouts, collapsibles -> accordions, content tabs -> CodeGroup or Tabs, marked
    step lists -> Steps. Outside code fences only."""
    lines, out, i, fence = text.split("\n"), [], 0, False
    while i < len(lines):
        ln = lines[i]
        if ln.lstrip().startswith("```"):
            fence = not fence
        if not fence and (m := re.match(r'^!!! (\w+)(?: "(.*)")?\s*$', ln)):
            kind = CALLOUTS.get(m.group(1))
            if not kind:
                fail(f"unsupported admonition: {m.group(1)}")
            block, i = indented_block(lines, i + 1)
            inner = dedent4(block).strip("\n")
            title = f"**{m.group(2)}**\n\n" if m.group(2) else ""
            out += [f"<{kind}>", title + inner, f"</{kind}>"]
            continue
        if not fence and re.match(r'^\?\?\? \w+ "(.*)"\s*$', ln):
            out.append("<AccordionGroup>")
            first = True
            while i < len(lines) and (m := re.match(r'^\?\?\? \w+ "(.*)"\s*$', lines[i])):
                block, i = indented_block(lines, i + 1)
                if not first:
                    out.append("")
                first = False
                out += [f'  <Accordion title="{m.group(1)}">', indent(dedent4(block).strip("\n"), 4), "  </Accordion>"]
                j = i
                while j < len(lines) and not lines[j].strip():
                    j += 1
                if j < len(lines) and lines[j].startswith("??? "):
                    i = j
            out.append("</AccordionGroup>")
            continue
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
        if not fence and re.match(r'^=== "(.*)"\s*$', ln):
            tabs = []
            while i < len(lines) and (m := re.match(r'^=== "(.*)"\s*$', lines[i])):
                block, i = indented_block(lines, i + 1)
                tabs.append((m.group(1), dedent4(block).strip("\n")))
                j = i
                while j < len(lines) and not lines[j].strip():
                    j += 1
                if j < len(lines) and lines[j].startswith("=== "):
                    i = j
            code_only = all(re.fullmatch(r"```[^\n]*\n.*?\n```", body, re.S) for _, body in tabs)
            if code_only:
                out += ["<CodeGroup>", ""]
                for label, body in tabs:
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
    """The docs code style: every code block wraps its lines; `{ .expandable }` becomes collapsible."""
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
    """MDX treats { } and < as syntax: escape them outside code, drop HTML comments."""
    out, fence = [], False
    for ln in text.split("\n"):
        if ln.lstrip().startswith("```"):
            fence = not fence
            out.append(ln)
            continue
        if fence:
            out.append(ln)
            continue
        parts = re.split(r"(`[^`]*`)", ln)
        for k in range(0, len(parts), 2):
            p = re.sub(r"<!--.*?-->", "", parts[k])
            p = re.sub(r"<(https?://[^>\s]+)>", r"[\1](\1)", p)
            p = p.replace("{", r"\{").replace("}", r"\}")
            p = re.sub(r"<(?!/?(%s)\b)" % "|".join(KNOWN_TAGS), "&lt;", p)
            parts[k] = p
        out.append("".join(parts))
    return "\n".join(out)


def rewrite_links(text, source, m, published):
    base = posixpath.dirname(source)

    def repl(match):
        label, target = match.group(1), match.group(2)
        if target.startswith("https://docs.hipay.com/"):
            return f"[{label}](/{target[len('https://docs.hipay.com/'):]})"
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


def convert(source, m, published, version, sidebar):
    text = expand_snippets((DOCS / source).read_text())
    title, _, body = split_front(text, source)
    body = convert_blocks(body)
    body = rewrite_links(body, source, m, published)
    body = decorate_fences(escape_prose(strip_markdown_attributes(body))).strip()
    front = [f'title: "{title}"']
    if sidebar and sidebar != title:
        front.append(f'sidebarTitle: "{sidebar}"')
    header = f"{{/* Generated from {GITHUB} docs/{source}, SDK {version}. Edit the source, not this page. */}}"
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


def same_content(a, b):
    """Equal once the layout the web editor varies is ignored: indentation, blank lines, comments."""
    def norm(text):
        text = re.sub(r"\{/\*.*?\*/\}", "", text)
        return [l.strip() for l in text.split("\n") if l.strip()]
    return norm(a) == norm(b)


def keep_editor_format(dest, new):
    """The page as the docs team last saved it when its content did not change; only the front
    matter is replaced when that alone changed. A sync then shows real changes only."""
    if not dest.is_file():
        return new
    old = dest.read_text()
    split = re.compile(r"^---\n.*?\n---\n", re.S)
    old_front, new_front = split.match(old), split.match(new)
    if not (old_front and new_front) or not same_content(old[old_front.end():], new[new_front.end():]):
        return new
    return new_front.group(0) + old[old_front.end():]


# ---------------------------------------------------------------- docs.json

def find_group(nodes, path, where):
    """Find the nested group by title path, starting at the tab name."""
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


def patch_nav(docs_json, m):
    nav = json.loads(docs_json)
    folder = m["folder"] + "/"
    # Guide pages go into groups the docs team owns: place ours in map order, where the first of ours
    # (or of the placeholders they replace) stood, and leave every other entry untouched.
    placed, home = {}, {}
    for g in m["guide"]:
        node = find_group(nav, g["group"], g["source"])
        placed.setdefault(id(node), (node, []))[1].append(g)
        home[slug(m, g["source"])] = id(node)
    for node, entries in placed.values():
        ourpages = [slug(m, g["source"]) for g in entries]
        drop = set(ourpages) | {r for g in entries for r in g.get("replaces", [])}

        def dropped(p):  # a page of ours, or a page or group the map says ours replaces
            return (p if isinstance(p, str) else p.get("group")) in drop

        pos = next((k for k, p in enumerate(node["pages"]) if dropped(p)), len(node["pages"]))
        rest = [p for p in node["pages"] if not dropped(p)]
        before = [p for p in node["pages"][:pos] if not dropped(p)]
        node["pages"] = before + ourpages + rest[len(before):]

    def build(items):
        return [slug(m, it) if isinstance(it, str) else {"group": it["group"], "pages": build(it["pages"])}
                for it in items]

    parent = find_group(nav, m["reference"]["parent"], "reference")
    ours = {"group": m["reference"]["group"], "pages": build(m["reference"]["pages"])}

    def owned(g):  # our group, found by its pages so that renaming it never leaves the old one behind
        flat = json.dumps(g.get("pages", []))
        return g.get("group") == ours["group"] or f'"{folder}' in flat

    idx = next((k for k, g in enumerate(parent["pages"]) if isinstance(g, dict) and owned(g)), None)
    if idx is None:
        parent["pages"].append(ours)
    else:
        parent["pages"][idx] = ours

    def prune(items, node):  # drop our pages from anywhere but their own group
        keep = []
        for it in items:
            if isinstance(it, str) and it.startswith(folder) and home.get(it) != id(node):
                continue
            if isinstance(it, dict) and "pages" in it and it is not ours:
                it["pages"] = prune(it["pages"], it)
            keep.append(it)
        return keep

    for tab in nav["navigation"]["tabs"]:
        tab["groups"] = prune(tab["groups"], tab)
    return nav


def dump_like(data, original):
    """indent=2, keeping on one line the objects the original file writes on one line."""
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

def main():
    if len(sys.argv) != 3:
        fail("usage: mintlify_convert.py <public-docs-repo> <sdk-version>")
    target, version = Path(sys.argv[1]), sys.argv[2]
    m, pages = load_map()
    published = set(pages)

    sidebar = {}

    def titles(items, group=None):
        for it in items:
            if isinstance(it, str):
                sidebar[it] = group
            else:
                titles(it["pages"], it["group"])

    titles(m["reference"]["pages"])
    guide_sidebar = {g["source"]: g.get("sidebarTitle") for g in m["guide"]}

    out_root = target / m["folder"]
    written = set()
    for source in pages:
        group = sidebar.get(source)
        title = split_front(expand_snippets((DOCS / source).read_text()), source)[0]
        side = title[len(group) + 1:].capitalize() if group and title.startswith(group + " ") else None
        side = guide_sidebar.get(source) or side
        dest = out_root / (source[:-3] + ".mdx")
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_text(keep_editor_format(dest, convert(source, m, published, version, side)))
        written.add(dest)
    for stale in out_root.rglob("*.mdx"):
        if stale not in written:
            stale.unlink()

    docs_json = target / "docs.json"
    before = docs_json.read_text()
    nav = patch_nav(before, m)
    if nav != json.loads(before):
        docs_json.write_text(dump_like(nav, before) + "\n")
        print("docs.json: navigation updated")
    print(f"{len(written)} pages written to {out_root}")


if __name__ == "__main__":
    main()
