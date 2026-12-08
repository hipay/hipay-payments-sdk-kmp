#!/usr/bin/env python3
"""Bring edits made on the HiPay public docs (Mintlify) back into this repo's MkDocs pages.

Usage: scripts/mintlify_pull.py <public-docs-repo>

The reverse of scripts/mintlify_convert.py. The docs team reviews and edits the generated pages in
the Mintlify web editor; this script turns their pages back into MkDocs Markdown so that MkDocs stays
the single source, and the next generation contains their edits.

For each page listed in docs/mintlify-map.json, it reads <public-docs-repo>/<folder>/<page>.mdx and
rewrites docs/<page>.md:
  1. front matter title -> H1; the generated-from comment and the version notice are dropped
     (the forward converter adds them back);
  2. Mintlify components -> MkDocs Material syntax (callouts, tabs, steps, accordions, code options);
  3. Mintlify links -> relative MkDocs links; MDX escapes undone;
  4. shared fragments, copied into each page on Mintlify, are folded back into their own file.

Review the result with `git diff docs/` before committing. A component the forward converter never
emits stops the run instead of being dropped: add its mapping to both scripts first.
"""
import html
import json
import posixpath
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
DOCS = REPO / "docs"

# Mintlify callout component (<Note>) -> MkDocs admonition type (`!!! note`).
CALLOUTS = {"Note": "note", "Warning": "warning", "Tip": "tip", "Info": "info"}

# Every component this script knows how to translate. Anything else is refused, never lost.
SUPPORTED = set(CALLOUTS) | {"CodeGroup", "Tabs", "Tab", "Steps", "Step", "AccordionGroup", "Accordion",
                             "table", "thead", "tbody", "tr", "th", "td", "colgroup", "col"}

INCLUDE = re.compile(r'^--8<-- "([^"]+)"$')


def fail(msg):
    """Stop with a message: a half-pulled docs tree is worse than none."""
    sys.exit(f"mintlify_pull: {msg}")


def load_map():
    """Read docs/mintlify-map.json and return it with the flat list of published sources."""
    m = json.loads((DOCS / "mintlify-map.json").read_text())
    pages = [g["source"] for g in m["guide"]]

    def walk(items):
        for it in items:
            if isinstance(it, str):
                pages.append(it)
            else:
                walk(it["pages"])

    walk(m["reference"]["pages"])
    return m, pages


def indent(text, n=4):
    """Indent every non-blank line by n spaces (the MkDocs body indentation for admonitions and tabs)."""
    return "\n".join((" " * n + l) if l.strip() else "" for l in text.split("\n"))


def dedent(lines):
    """Trim blank lines at both ends and remove the common indentation the editor added."""
    lines = [l for l in lines]
    while lines and not lines[0].strip():
        lines.pop(0)
    while lines and not lines[-1].strip():
        lines.pop()
    pad = min((len(l) - len(l.lstrip()) for l in lines if l.strip()), default=0)
    return "\n".join(l[pad:] for l in lines)


def fence_open(line, label_allowed=False):
    """Parse a Mintlify code block opener.

    ```kotlin [Label] [expandable] lines wrap -> (indentation, language, label, expandable).
    A label is only expected inside a CodeGroup; elsewhere an unknown option stops the run.
    """
    m = re.match(r"^(\s*)```(\w*)(.*)$", line)
    ind, lang, rest = m.group(1), m.group(2), m.group(3).split()
    expandable = "expandable" in rest
    rest = [w for w in rest if w not in ("lines", "wrap", "expandable")]
    label = " ".join(rest) if rest else None
    if label and not label_allowed:
        fail(f"unexpected code block option: {line.strip()}")
    return ind, lang, label, expandable


def md_fence(lang, expandable):
    """The MkDocs opener: `{ .expandable }` carries the collapsible option back."""
    return f"```{lang} {{ .expandable }}" if expandable else f"```{lang}"


def block(lines, i, tag):
    """Lines strictly inside <tag ...> ... </tag>, starting at lines[i] (the opening line).

    Nested tags of the same name are kept inside. Returns (inner lines, index after the closing tag).
    """
    depth, j, inner = 0, i, []
    while j < len(lines):
        s = lines[j].strip()
        if re.match(rf"^<{tag}\b", s):
            depth += 1
            if depth > 1:
                inner.append(lines[j])
        elif s == f"</{tag}>":
            depth -= 1
            if depth == 0:
                return inner, j + 1
            inner.append(lines[j])
        else:
            inner.append(lines[j])
        j += 1
    fail(f"unclosed <{tag}>")


def children(inner, tag):
    """Split the inside of a container into (title, body lines) of its <tag title="..."> children."""
    out, i = [], 0
    while i < len(inner):
        m = re.match(rf'^\s*<{tag} title="(.*)">\s*$', inner[i])
        if m:
            body, i = block(inner, i, tag)
            out.append((html.unescape(m.group(1)), body))
        elif inner[i].strip():
            fail(f"unexpected content in a <{tag}> container: {inner[i].strip()}")
        else:
            i += 1
    return out


def convert_blocks(lines):
    """Translate Mintlify components back into MkDocs Material syntax.

    Mintlify                                   MkDocs
    <Note>**Title** + body</Note>          ->  !!! note "Title" + indented body
    <CodeGroup> labelled fences            ->  === "Label" tabs, one fence each
    <Tabs><Tab title="Label">              ->  === "Label" tabs
    <Steps><Step title="Title">            ->  <!-- mintlify:steps --> ### Title ... <!-- /mintlify:steps -->
    <AccordionGroup><Accordion title="T">  ->  ??? question "T" + indented body
    <table>                                ->  kept as HTML (see below)
    """
    out, i = [], 0
    while i < len(lines):
        line, s = lines[i], lines[i].strip()

        # A code block is copied as is; only its opener changes.
        if s.startswith("```"):
            ind, lang, label, expandable = fence_open(line)
            out.append(ind + md_fence(lang, expandable))
            i += 1
            while not lines[i].strip().startswith("```"):
                out.append(lines[i])
                i += 1
            out.append(lines[i])
            i += 1
            continue

        tag = re.match(r"^<(\w+)[\s>]", s + " ")
        if tag and tag.group(1) not in SUPPORTED:
            fail(f"unsupported component <{tag.group(1)}>: add its mapping before pulling")

        # Callout. A bold first line is the admonition title.
        if s in {f"<{k}>" for k in CALLOUTS}:
            kind = s[1:-1]
            inner, i = block(lines, i, kind)
            body = dedent(inner)
            m = re.match(r"^\*\*(.+?)\*\*\n\n", body)
            title = f' "{m.group(1)}"' if m else ""
            if m:
                body = body[m.end():]
            out.append(f"!!! {CALLOUTS[kind]}{title}")
            out.append(indent(convert_text(body)))
            continue

        # Code group: each labelled fence becomes a code-only tab.
        if s == "<CodeGroup>":
            inner, i = block(lines, i, "CodeGroup")
            j = 0
            while j < len(inner):
                if inner[j].strip().startswith("```"):
                    _, lang, label, expandable = fence_open(inner[j], label_allowed=True)
                    code = []
                    j += 1
                    while not inner[j].strip().startswith("```"):
                        code.append(inner[j])
                        j += 1
                    j += 1
                    out.append(f'=== "{label}"')
                    out.append("")
                    out.append(indent(md_fence(lang, expandable) + "\n" + dedent(code) + "\n```"))
                    out.append("")
                else:
                    j += 1
            while out and not out[-1].strip():
                out.pop()
            continue

        # Tabs with text: each tab body is converted recursively (it may hold callouts or code).
        if s == "<Tabs>":
            inner, i = block(lines, i, "Tabs")
            for title, body in children(inner, "Tab"):
                out.append(f'=== "{title}"')
                out.append("")
                out.append(indent(convert_text(dedent(body))))
                out.append("")
            while out and not out[-1].strip():
                out.pop()
            continue

        # Steps: Material has no steps component; a marked region of ### headings stands for one.
        if s == "<Steps>":
            inner, i = block(lines, i, "Steps")
            out.append("<!-- mintlify:steps -->")
            out.append("")
            for title, body in children(inner, "Step"):
                out.append(f"### {title}")
                out.append("")
                out.append(convert_text(dedent(body)))
                out.append("")
            out.append("<!-- /mintlify:steps -->")
            continue

        # Accordions: each becomes a collapsible block (pymdownx.details).
        if s == "<AccordionGroup>":
            inner, i = block(lines, i, "AccordionGroup")
            for title, body in children(inner, "Accordion"):
                out.append(f'??? question "{title}"')
                out.append(indent(convert_text(dedent(body))))
                out.append("")
            while out and not out[-1].strip():
                out.pop()
            continue

        if s.startswith("<table"):
            # Kept as HTML: the column widths set in the editor have no Markdown equivalent. The markdown
            # attributes let MkDocs render inline code in cells; the forward converter strips them.
            inner, i = block(lines, i, "table")
            rows = [l.strip() for l in [line] + inner + ["</table>"] if l.strip()]
            rows = [re.sub(r"^<(table|thead|tbody|tr)\b", r"<\1 markdown", r) for r in rows]
            out += [re.sub(r"^<(td|th)\b", r'<\1 markdown="span"', r) for r in rows]
            continue

        out.append(line)
        i += 1
    return "\n".join(out)


def convert_text(text):
    return convert_blocks(text.split("\n"))


def unescape_and_relink(text, source, m, published):
    """Undo the MDX escapes and turn Mintlify links back into MkDocs links, outside code.

    /mobile-sdk/<page>#anchor          -> relative link to docs/<page>.md
    versioned MkDocs site + <page>/    -> relative link to docs/<page>.md
    /x (another page of the public docs) -> https://docs.hipay.com/x
    """
    base = posixpath.dirname(source)
    folder = "/" + m["folder"] + "/"
    site = m["versionedSite"]

    def repl(match):
        label, target = match.group(1), match.group(2)
        path, _, anchor = target.partition("#")
        frag = f"#{anchor}" if anchor else ""
        if path.startswith(folder):
            dest = path[len(folder):] + ".md"
            return f"[{label}]({posixpath.relpath(dest, base)}{frag})"
        if path.startswith(site) and path != site:
            dest = path[len(site):].rstrip("/") + ".md"
            return f"[{label}]({posixpath.relpath(dest, base)}{frag})"
        if path.startswith("/") and not path.startswith("//"):
            return f"[{label}](https://docs.hipay.com{path}{frag})"
        return match.group(0)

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
            p = parts[k].replace(r"\{", "{").replace(r"\}", "}").replace("&lt;", "<")
            parts[k] = re.sub(r"\[([^\]]+)\]\(([^)\s]+)\)", repl, p)
        out.append("".join(parts))
    return "\n".join(out)


def pull(source, mdx, m, published):
    """Return the MkDocs Markdown of one page from its Mintlify file."""
    text = mdx.read_text()
    fm = re.match(r"^---\n(.*?)\n---\n", text, re.S)
    if not fm:
        fail(f"{mdx}: no front matter")
    title = re.search(r'^title:\s*"(.*)"\s*$', fm.group(1), re.M).group(1)
    body = text[fm.end():]
    # Added by the forward converter, so not part of the source.
    body = re.sub(r"\{/\* Generated from .*? \*/\}\n?", "", body)
    body = re.sub(r"<Info>\s*Documents SDK .*?</Info>\n?", "", body, flags=re.S)
    body = body.strip("\n")
    body = convert_text(body)
    body = unescape_and_relink(body, source, m, published)
    body = re.sub(r"\n{3,}", "\n\n", body)
    return f"# {title}\n\n{body.strip()}\n"


# ---------------------------------------------------------------- shared fragments
#
# A fragment included in several pages (`--8<-- "docs/reference/snippets/x.md"`) is copied into each
# page on Mintlify. Pulling it as is would duplicate it in every page. Instead, for each include in the
# current source, the region between the line before the include and the line after it is located in
# the pulled page; that region is the fragment as the docs team left it. Every page including the same
# fragment must hold the same text, which then goes back to the fragment file.

def include_regions(old_md):
    """[(fragment path, start anchor, end anchor)] for each include of a current source page."""
    lines = old_md.split("\n")
    regions = []
    for k, ln in enumerate(lines):
        inc = INCLUDE.match(ln)
        if not inc:
            continue
        start = next((lines[j] for j in range(k - 1, -1, -1) if lines[j].strip()), None)
        end = next((lines[j] for j in range(k + 1, len(lines)) if lines[j].strip()), None)
        if start is None:
            fail(f"an include must follow a heading or text line: {inc.group(1)}")
        regions.append((inc.group(1), start, end))
    return regions


def fold_snippets(pulled):
    """Fold copied fragments back into their files. `pulled` maps source -> pulled Markdown (updated)."""
    fragments = {}
    for source, md in list(pulled.items()):
        old = (DOCS / source).read_text()
        for path, start, end in include_regions(old):
            lines = md.split("\n")
            try:
                a = lines.index(start) + 1
                b = lines.index(end, a) if end is not None else len(lines)
            except ValueError:
                fail(f"{source}: cannot locate the copy of {path} (the text around it changed); "
                     f"fold it back by hand")
            text = "\n".join(lines[a:b]).strip("\n")
            if fragments.setdefault(path, text) != text:
                fail(f"{path} was edited differently in two pages; align them on the public docs first")
            md = "\n".join(lines[:a] + ["", f'--8<-- "{path}"', ""] + lines[b:])
            md = re.sub(r"\n{3,}", "\n\n", md)
        pulled[source] = md
    for path, text in fragments.items():
        (REPO / path).write_text(text + "\n")


def main():
    if len(sys.argv) != 2:
        fail("usage: mintlify_pull.py <public-docs-repo>")
    root = Path(sys.argv[1]) / json.loads((DOCS / "mintlify-map.json").read_text())["folder"]
    m, pages = load_map()
    pulled = {}
    for source in pages:
        mdx = root / (source[:-3] + ".mdx")
        if not mdx.is_file():
            fail(f"missing on the public docs: {mdx}")
        pulled[source] = pull(source, mdx, m, set(pages))
    fold_snippets(pulled)
    for source, md in pulled.items():
        (DOCS / source).write_text(md)
    print(f"{len(pages)} pages pulled into docs/. Review with: git diff docs/")


if __name__ == "__main__":
    main()
