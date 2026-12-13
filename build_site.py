"""Inline animated Iconify (line-md) SVGs into website/*.html.
Placeholders look like {{icon:security}} or {{icon:security:ic-lg}}.
Run once after editing templates; already-inlined files are left alone."""
import re, sys, urllib.request, pathlib
root = pathlib.Path(__file__).parent / "website"
cache = {}
def icon(name, cls):
    if name not in cache:
        url = f"https://api.iconify.design/line-md/{name}.svg"
        req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
        svg = urllib.request.urlopen(req, timeout=20).read().decode()
        cache[name] = svg
    svg = cache[name]
    svg = re.sub(r'\swidth="[^"]*"', '', svg, count=1)
    svg = re.sub(r'\sheight="[^"]*"', '', svg, count=1)
    klass = "aicon" + (f" {cls}" if cls else "")
    return svg.replace("<svg", f'<svg class="{klass}" data-icon="line-md:{name}" aria-hidden="true" focusable="false"', 1)
for f in sorted(root.glob("*.html")):
    s = f.read_text()
    out, n = re.subn(r"\{\{icon:([a-z0-9-]+)(?::([a-z-]+))?\}\}",
                     lambda m: icon(m.group(1), m.group(2) or ""), s)
    if n:
        f.write_text(out)
    print(f.name, "icons inlined:", n)
