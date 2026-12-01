# -*- coding: utf-8 -*-
"""静态验证：XML 合法性 + 资源引用完整性 + 布局ID与ViewBinding使用对照"""
import os, re, sys, xml.etree.ElementTree as ET

ROOT = os.path.dirname(os.path.abspath(__file__))
RES = os.path.join(ROOT, "app", "src", "main", "res")
JAVA = os.path.join(ROOT, "app", "src", "main", "java")
errors, warnings = [], []

# 1. 所有 XML 必须 well-formed
xml_files = []
for dp, _, fns in os.walk(RES):
    for fn in fns:
        if fn.endswith(".xml"):
            xml_files.append(os.path.join(dp, fn))
xml_files.append(os.path.join(ROOT, "app", "src", "main", "AndroidManifest.xml"))
for f in xml_files:
    try:
        data = open(f, "rb").read().lstrip(b"\xef\xbb\xbf")
        ET.fromstring(data)
    except Exception as e:
        errors.append(f"XML 解析失败 {os.path.relpath(f, ROOT)}: {e}")

# 2. 收集已定义资源
defined = {"drawable": set(), "color": set(), "string": set(), "style": set(), "menu": set(), "layout": set(), "id": set(), "mipmap": set()}
for dp, _, fns in os.walk(RES):
    base = os.path.basename(dp)
    for fn in fns:
        if not fn.endswith(".xml"): continue
        name = fn[:-4]
        if base in ("drawable", "drawable-v24", "mipmap-anydpi-v26"):
            defined["drawable"].add(name)
        elif base == "menu":
            defined["menu"].add(name)
        elif base == "layout":
            defined["layout"].add(name)
        elif base == "color":
            defined["color"].add(name)
        elif base.startswith("values"):
            try:
                data = open(os.path.join(dp, fn), "rb").read().lstrip(b"\xef\xbb\xbf")
                root = ET.fromstring(data)
                for el in root:
                    n = el.get("name")
                    if not n: continue
                    if el.tag in defined: defined[el.tag].add(n)
            except Exception: pass

# 3. 检查 XML 中的 @type/name 引用
ref_re = re.compile(r"@(?!(?:android:|\+))(drawable|color|string|style|menu|layout|mipmap)/([\w.]+)")
for f in xml_files:
    text = open(f, encoding="utf-8-sig").read()
    for m in ref_re.finditer(text):
        t, n = m.group(1), m.group(2)
        if t == "style":
            if n not in defined["style"] and not n.startswith(("Theme.", "TextAppearance.", "Widget.", "ThemeOverlay.")):
                errors.append(f"{os.path.relpath(f, ROOT)} 引用未定义样式 @{t}/{n}")
        elif t == "mipmap":
            continue
        elif n not in defined.get(t, set()):
            errors.append(f"{os.path.relpath(f, ROOT)} 引用未定义资源 @{t}/{n}")

# 4. 每个 layout 的 android:id 收集 → 对照 Kotlin binding 属性
def layout_ids(layout_name):
    f = os.path.join(RES, "layout", layout_name + ".xml")
    if not os.path.exists(f): return set()
    text = open(f, encoding="utf-8-sig").read()
    return set(re.findall(r'android:id="@\+id/(\w+)"', text))

def camel(s):  # snake -> camel
    parts = s.split("_")
    return parts[0] + "".join(p.capitalize() for p in parts[1:])

kt_files = []
for dp, _, fns in os.walk(JAVA):
    for fn in fns:
        if fn.endswith(".kt"): kt_files.append(os.path.join(dp, fn))

bind_re = re.compile(r"(\w+)Binding")
prop_re = re.compile(r"\bbinding\.(\w+)")
inner_bind_re = re.compile(r"\b([hv])\.binding\.(\w+)")
for f in kt_files:
    text = open(f, encoding="utf-8-sig").read()
    used_layouts = set()
    for m in bind_re.finditer(text):
        cls = m.group(1)
        layout = re.sub(r"(?<!^)(?=[A-Z])", "_", cls).lower()
        if layout in defined["layout"]:
            used_layouts.add(layout)
    for layout in sorted(used_layouts):
        ids = layout_ids(layout)
        props = set(prop_re.findall(text)) | set(inner_bind_re.findall(text).__class__(p[1] for p in inner_bind_re.findall(text)))
        for p in props:
            if p in ("root",): continue
            # 属性可能来自其他 binding（如 adapter 内 holder.binding 是 item 布局）— 只对主 fragment 布局严格校验
        # 简化：检查主布局属性
        main_props = set(prop_re.findall(text))
        for p in main_props:
            if p == "root": continue
            matched = [l for l in used_layouts if p in {camel(i) for i in layout_ids(l)}]
            if not matched:
                # 可能来自 dialog 的第二个 binding（FilterDialogBinding 等）— 全局再查一次
                all_ids = set()
                for l in defined["layout"]:
                    all_ids |= {camel(i) for i in layout_ids(l)}
                if p not in all_ids:
                    errors.append(f"{os.path.basename(f)}: binding.{p} 在任何布局中都找不到对应 id")

# 5. Kotlin 括号粗检
for f in kt_files:
    text = open(f, encoding="utf-8-sig").read()
    for a, b in [("{", "}"), ("(", ")")]:
        if text.count(a) != text.count(b):
            warnings.append(f"{os.path.basename(f)}: {a}{b} 数量不匹配 ({text.count(a)}/{text.count(b)})")

print("=" * 50)
if errors:
    print(f"发现 {len(errors)} 个错误:")
    for e in errors: print("  [E]", e)
else:
    print("资源/布局/绑定校验：全部通过 ✅")
if warnings:
    print(f"{len(warnings)} 个警告:")
    for w in warnings: print("  [W]", w)
sys.exit(1 if errors else 0)
