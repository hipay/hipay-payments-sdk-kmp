#!/usr/bin/env python3
"""Bring edits made on the HiPay public docs (Mintlify) back into this repo's MkDocs pages.

Usage: scripts/mintlify_pull.py <public-docs-repo>

Reverses scripts/mintlify_convert.py for the pages listed in docs/mintlify-map.json and rewrites
docs/<page>.md. Review the result with `git diff docs/` before committing. A component the forward
converter never emits stops the run instead of being dropped.
"""
import html
import json
import posixpath
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
DOCS = REPO / "docs"
CALLOUTS = {"Note": "note", "Warning": "warning", "Tip": "tip", "Info": "info"}
SUPPORTED = set(CALLOUTS) | {"CodeGroup", "Tabs", "Tab", "Steps", "Step", "AccordionGroup", "Accordion",
                             "table", "thead", "tbody", "tr", "th", "td", "colgroup", "col"}


def fail(msg):
    sys.exit(f"mintlify_pull: {msg}")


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
    return m, pages


def indent(text, n=4):
    return "\n".join((" " * n + l) if l.strip() else "" for l in text.split("\n"))


def dedent(lines):
    lines = [l for l in lines]
    while lines and not lines[0].strip():
        lines.pop(0)
    while lines and not lines[-1].strip():
        lines.pop()
    pad = min((len(l) - len(l.lstrip()) for l in lines if l.strip()), default=0)
    return "\n".join(l[pad:] for l in lines)


def fence_open(line, label_allowed=False):
    """```kotlin [Label] [expandable] lines wrap -> (indent, lang, label, expandable)."""
    m = re.match(r"^(\s*)```(\w*)(.*)$", line)
    ind, lang, rest = m.group(1), m.group(2), m.group(3).split()
    expandable = "expandable" in rest
    rest = [w for w in rest if w not in ("lines", "wrap", "expandable")]
    label = " ".join(rest) if rest else None
    if label and not label_allowed:
        fail(f"unexpected code block option: {line.strip()}")
    return ind, lang, label, expandable


def md_fence(lang, expandable):
    return f"```{lang} {{ .expandable }}" if expandable else f"```{lang}"


def block(lines, i, tag):
    """Lines strictly inside <tag ...> ... </tag> starting at lines[i] (the opening line)."""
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
    """Split the inside of a container into (title, body_lines) of its <tag title="..."> children."""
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
    out, i = [], 0
    while i < len(lines):
        line, s = lines[i], lines[i].strip()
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
        parts = re.split(r"(`[^`]*`)", ln)
        for k in range(0, len(parts), 2):
            p = parts[k].replace(r"\{", "{").replace(r"\}", "}").replace("&lt;", "<")
            parts[k] = re.sub(r"\[([^\]]+)\]\(([^)\s]+)\)", repl, p)
        out.append("".join(parts))
    return "\n".join(out)


def pull(source, mdx, m, published):
    text = mdx.read_text()
    fm = re.match(r"^---\n(.*?)\n---\n", text, re.S)
    if not fm:
        fail(f"{mdx}: no front matter")
    title = re.search(r'^title:\s*"(.*)"\s*$', fm.group(1), re.M).group(1)
    body = text[fm.end():]
    body = re.sub(r"\{/\* Generated from .*? \*/\}\n?", "", body)
    body = re.sub(r"<Info>\s*Documents SDK .*?</Info>\n?", "", body, flags=re.S)
    body = body.strip("\n")
    body = convert_text(body)
    body = unescape_and_relink(body, source, m, published)
    body = re.sub(r"\n{3,}", "\n\n", body)
    return f"# {title}\n\n{body.strip()}\n"


def main():
    if len(sys.argv) != 2:
        fail("usage: mintlify_pull.py <public-docs-repo>")
    root = Path(sys.argv[1]) / json.loads((DOCS / "mintlify-map.json").read_text())["folder"]
    m, pages = load_map()
    for source in pages:
        mdx = root / (source[:-3] + ".mdx")
        if not mdx.is_file():
            fail(f"missing on the public docs: {mdx}")
        (DOCS / source).write_text(pull(source, mdx, m, set(pages)))
    print(f"{len(pages)} pages pulled into docs/. Review with: git diff docs/")


if __name__ == "__main__":
    main()
