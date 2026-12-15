#!/usr/bin/env bash
# README の日本語側と英語側の食い違い、リンク切れを検出する。
#
#   bash test/readme/run.sh
#
# README は日本語が先、その下（"# English" 以降）に同じ内容の英語を置く対訳である（CONTRIBUTING.md の
# 「7. ドキュメントの決まり」）。片方だけ直すと黙って食い違うので、次を機械で確かめる。
#   - 節の印（見出しの直前の <!-- sec:ID -->）が両側で同じ並びにあり、どれも見出しの直前にある
#   - 節ごとに、表の行・コードブロック・箇条の数と、リンク先のファイルの集合が両側でそろう
#   - README の中のアンカー（#…）がすべて解決し、見出しのスラッグが重ならない（GitHub が -1 を付ける）
#   - docs/ から README への、README から docs/ へのアンカー付きのリンクが解決する
#   - README に書いた JDT の版が //DEPS の版と同じ
#   - CONTRIBUTING.md の 4・6・7 節のすべての項目に「検査あり／題材次第／検査なし」の印があり、印が指す検査があり、
#     書いた内訳が印の数と同じ
#   - docs/ のすべての文書が索引にあり、GitHub がライセンスファイルとみなす名前が無い
#   - 解析し直す規則（StaleRule）がすべて docs/cache-design.md の規則の一覧にある
#   - ソースのコメントが指す docs/ の文書と正本の見出しがあり、Q&A は「経緯は docs/…-qa.md」の形で指している
# ファイルの中身を読むだけなので、JDK もネットワークも要らない。
set -uo pipefail
cd "$(dirname "$0")/../.."
python3 - <<'PY'
import re, sys, glob, os, unicodedata

fails = []
def ok(msg): print(f"  OK   {msg}")
def ng(msg): print(f"  NG   {msg}"); fails.append(msg)

text = open('README.md', encoding='utf-8').read()
cut = text.index('\n# English\n') + 1
halves = {'ja': text[:cut], 'en': text[cut:]}

def strip_code(t):
    return re.sub(r'```.*?```', '', t, flags=re.S)

def slug(h):
    return ''.join('-' if ch in ' -' else ch for ch in h.strip().lower()
                   if ch in ' -_' or unicodedata.category(ch)[0] in 'LNM')

def anchors(path):
    res, out = {}, set()
    for h in re.findall(r'^#{1,6} (.*)$', strip_code(open(path, encoding='utf-8').read()), re.M):
        a = slug(h); n = res.get(a, 0); res[a] = n + 1
        out.add(a if n == 0 else f'{a}-{n}')
    return out, res

def sections(t):
    """節の印で区切った [(ID, 本文)]。印が見出しの直前に無ければ NG にする"""
    lines = t.split('\n'); out = []; cur = None
    for k, l in enumerate(lines):
        m = re.match(r'<!-- sec:([a-z0-9-]+) -->$', l)
        if m:
            if k + 1 >= len(lines) or not re.match(r'#{2,3} ', lines[k + 1]):
                ng(f"節の印 {m.group(1)} の直後が見出しではない")
            cur = [m.group(1), '']; out.append(cur)
        elif cur is not None:
            cur[1] += l + '\n'
    return out

# 1. 節の並び
secs = {k: sections(v) for k, v in halves.items()}
ids = {k: [s[0] for s in v] for k, v in secs.items()}
if ids['ja'] == ids['en'] and ids['ja']:
    ok(f"節の印が日本語側と英語側で同じ並び（{len(ids['ja'])} 節）")
else:
    ng(f"節の印の並びが違う: ja={ids['ja']} en={ids['en']}")
for k, t in halves.items():
    fence = False; n = 0
    for l in t.split('\n'):
        if l.startswith('```'): fence = not fence
        if not fence and re.match(r'#{2,3} ', l): n += 1
    if n != len(ids[k]):
        ng(f"{k}: 節の印の無い見出しがある（見出し {n} / 印 {len(ids[k])}）")

# 2. 節ごとの中身の形
def shape(body):
    code = body.count('```') // 2
    plain = strip_code(body)
    rows = len(re.findall(r'^\|', plain, re.M))
    items = len(re.findall(r'^\s*(?:[-*]|\d+\.) ', plain, re.M))
    files = set(p.split('#')[0] for p in re.findall(r'\]\(([^)\s]+)\)', plain)
                if not p.startswith('#') and not p.startswith('http'))
    return rows, code, items, files
bad = 0
for (i, bj), (_, be) in zip(secs['ja'], secs['en']):
    sj, se = shape(bj), shape(be)
    if sj != se:
        bad += 1
        ng(f"節 {i} の形が違う（表の行・コード・箇条・リンク先）: ja={sj[:3]} {sorted(sj[3])} / en={se[:3]} {sorted(se[3])}")
if not bad:
    ok("節ごとの表の行・コードブロック・箇条・リンク先のファイルがそろう")

# 3. README の中のアンカーと見出しの重なり
own, counts = anchors('README.md')
dups = [a for a, n in counts.items() if n > 1]
if dups: ng(f"見出しのスラッグが重なる: {dups}")
else: ok("見出しのスラッグが重ならない")

def check_links(path, body):
    broken = []
    base = os.path.dirname(path)
    for t in re.findall(r'\]\(([^)\s]+)\)', strip_code(body)):
        if t.startswith(('http', 'mailto')): continue
        p, _, frag = t.partition('#')
        target = path if p == '' else os.path.normpath(os.path.join(base, p))
        if not os.path.exists(target): broken.append(t); continue
        if frag and target.endswith('.md') and frag not in anchors(target)[0]:
            broken.append(t)
    return broken

broken = check_links('README.md', text)
if broken: ng(f"README のリンク切れ: {broken}")
else: ok("README のリンク（アンカー付きの docs へのリンクを含む）がすべて解決する")

# 4. docs/ から README へ
broken = []
for f in sorted(glob.glob('docs/*.md')):
    body = open(f, encoding='utf-8').read()
    for t in re.findall(r'\]\((\.\./README\.md#[^)\s]+)\)', strip_code(body)):
        if t.split('#', 1)[1] not in own: broken.append(f"{f}: {t}")
if broken: ng(f"docs から README へのリンク切れ: {broken}")
else: ok("docs/ から README の節へのリンクがすべて解決する")

# 5. JDT の版
deps = re.search(r'org\.eclipse\.jdt\.core:([0-9.]+)', open('src/jche/CallHierarchyExporter.java', encoding='utf-8').read()).group(1)
found = set(re.findall(r'JDT[^|\n]*?([0-9]+\.[0-9]+\.[0-9]+)', text))
if found and found == {deps}: ok(f"README の JDT の版が //DEPS と同じ（{deps}）")
else: ng(f"README の JDT の版 {sorted(found)} が //DEPS の {deps} と違う")

# 6. CONTRIBUTING.md の決まりの印（忘れたら検査が落ちるか）
contrib = open('CONTRIBUTING.md', encoding='utf-8').read()
MARK = r'【(検査あり|題材次第): ([^】]+)】|【(検査なし)】'
def section(text, start, end):
    return text[text.index(start):text.index(end)]
items, unmarked = [], []
table = section(contrib, '## 4. ', '## 5. ')
rows = [l for l in table.split('\n') if l.startswith('| ')]
checklist = rows[rows.index('| 触ったもの | 忘れずにすること | 忘れたら |') + 1:]   # 印の凡例の表は数えない
for l in checklist:
    m = re.search(r'\| (?:' + MARK + r') \|$', l)
    (items if m else unmarked).append((l, m))
for start, end in (('## 6. ', '## 7. '), ('## 7. ', '## 8. ')):
    for l in section(contrib, start, end).split('\n'):
        if l.startswith('- '):
            m = re.match(r'- (?:' + MARK + r') ', l)
            (items if m else unmarked).append((l, m))
if unmarked: ng(f"CONTRIBUTING.md の 4・6・7 節に印の無い項目がある: {[l[:40] for l, _ in unmarked]}")
else: ok(f"CONTRIBUTING.md の 4・6・7 節の項目すべてに印がある（{len(items)} 項目）")
count = {'検査あり': 0, '題材次第': 0, '検査なし': 0}
missing = []
for l, m in items:
    kind = m.group(1) or m.group(3)
    count[kind] += 1
    for name in re.findall(r'test/[a-z-]+', m.group(2) or ''):
        if not os.path.isdir(name): missing.append(name)
    if m.group(2) and not re.fullmatch(r'(?:lint|test/[a-z-]+)(?:・(?:lint|test/[a-z-]+))*', m.group(2)):
        missing.append(f"検査の名前でない: {m.group(2)}")
if missing: ng(f"CONTRIBUTING.md の印が指す検査が無い: {sorted(set(missing))}")
else: ok("CONTRIBUTING.md の印が指す検査がすべてある")
stated = re.search(r'(\d+) 項目のうち、検査あり (\d+)・題材次第 (\d+)・検査なし (\d+)', contrib)
actual = (len(items), count['検査あり'], count['題材次第'], count['検査なし'])
if stated and tuple(int(x) for x in stated.groups()) == actual: ok(f"CONTRIBUTING.md に書いた内訳が印の数と同じ（検査あり {actual[1]}・題材次第 {actual[2]}・検査なし {actual[3]}）")
else: ng(f"CONTRIBUTING.md に書いた内訳 {stated.groups() if stated else None} が印の数 {actual} と違う")

# 7. docs/ の索引と名前、規則の表
index = open('docs/README.md', encoding='utf-8').read()
unlisted = [f for f in sorted(glob.glob('docs/*.md'))
            if os.path.basename(f) != 'README.md' and f"]({os.path.basename(f)})" not in index]
if unlisted: ng(f"docs/README.md の索引に無い文書: {unlisted}")
else: ok("docs/ のすべての文書が docs/README.md の索引にある")
banned = [f for f in sorted(glob.glob('docs/*'))
          if re.search(r'license|licence|copyright|copying|patents', os.path.basename(f), re.I)]
if banned: ng(f"docs/ に GitHub がライセンスファイルとみなす名前がある: {banned}")
else: ok("docs/ に GitHub がライセンスファイルとみなす名前が無い")
rules = re.findall(r'^    ([A-Z][A-Z_]+)\(ReanalysisReason\.', open('src/jche/analysis/StaleRule.java', encoding='utf-8').read(), re.M)
design = open('docs/cache-design.md', encoding='utf-8').read()
absent = [r for r in rules if f"`{r}`" not in design]
if not rules or absent: ng(f"docs/cache-design.md の規則の一覧に無い StaleRule: {absent or '（列挙子を読めない）'}")
else: ok(f"StaleRule の規則 {len(rules)} 個がすべて docs/cache-design.md の規則の一覧にある")

# 8. ソースのコメントから docs/ への参照（今の規則は正本を指し、Q&A は経緯として指す）
bad_form, missing, bad_heading, nrefs = [], [], [], 0
for f in sorted(glob.glob('src/**/*.java', recursive=True)):
    src = open(f, encoding='utf-8').read()
    flat = re.sub(r'\n\s*(?:\*|//)\s?', ' ', src)   # コメントの行の折り返しをつなぐ
    for m in re.finditer(r'docs/([\w.-]+\.md)', flat):
        name = m.group(1)
        if not os.path.exists('docs/' + name): missing.append(f"{f}: docs/{name}")
        if name.endswith('-qa.md'):
            nrefs += 1
            if not re.search(r'経緯は (?:\{@code )?$', flat[max(0, m.start() - 16):m.start()]):
                bad_form.append(f"{f}: docs/{name}")
        else:
            h = re.match(r'\}? の\s?「([^」]+)」', flat[m.end():m.end() + 80])
            if h and os.path.exists('docs/' + name):
                heads = re.findall(r'^#+ (.*)$', open('docs/' + name, encoding='utf-8').read(), re.M)
                want = h.group(1).replace('`', '')
                if not any(want in x.replace('`', '') for x in heads): bad_heading.append(f"{f}: docs/{name} の「{h.group(1)}」")
if missing: ng(f"ソースのコメントが指す文書が無い: {missing}")
else: ok("ソースのコメントが指す docs/ の文書がすべてある")
if bad_form: ng(f"ソースのコメントが Q&A を「経緯は docs/…-qa.md」の形で指していない（今の規則は正本を指す）: {bad_form}")
else: ok(f"ソースのコメントの Q&A への参照 {nrefs} 件がすべて「経緯は …」の形")
if bad_heading: ng(f"ソースのコメントが指す見出しが文書に無い: {bad_heading}")
else: ok("ソースのコメントが指す正本の見出しがすべてある")

print("FAIL" if fails else "PASS")
sys.exit(1 if fails else 0)
PY
