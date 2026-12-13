#!/usr/bin/env python3
"""五要素模板卡 · 半自动补录（catalog schema 2.0）

确定性优先：category / useCase / fields 扩键全部由规则推导，可复现、可复核；
aiPrompt 用「文档要点 + 字段清单」按固定三段式拼装，不调 LLM。
`--llm` 开关（默认关）才走本机 magpie 网关润色，429 时自动回落到确定性草稿。

产物:
  data/cards-draft.jsonl           每条模板的补录草稿（人审用，含判定信号与依据）
  assets/templates/openmotion/catalog.json   --apply 时才写（保留已有非空值不覆盖）

用法:
  python tools/backfill_cards.py                 # 只生成草稿
  python tools/backfill_cards.py --apply         # 草稿写回 catalog.json
  python tools/backfill_cards.py --explain       # 打印逐条判定信号与命中规则
  python tools/backfill_cards.py --llm --apply   # 额外用 magpie 润色 aiPrompt/useCase

分类规则见 spec《五要素模板卡-派单spec》§3，实现顺序（命中即停）:
  R0 模板自带声明：TEMPLATE.md 里写了 `- **分类**: X` —— 人工已经判过，直接采信
  R1 空间与运镜：逐帧渲染 + 空间深度信号（matrix3d/perspective/rotateX|Y/translateZ/parallax…）
  R2 图片与转场：图片素材占素材半数以上，或「揭幕/擦除」动作 + 图片语义
  R3 数字与图表：number 字段 + 图表/计数器元素，或名称/字段含 report|dashboard|数据|周报|chart|counter|stat
  R4 语义结构：Deck/文档型命名，或表格/多屏分栏结构（<table>、≥3 个 <section>）
  R5 文字与标题：字段/名称核心是「一句话」（quote/headline/title/标语/金句/海报/片头），且信息块 ≤ 3
  兜底：语义结构
"""
from __future__ import annotations

import argparse
import json
import os
import re
import sys
from dataclasses import dataclass, field as dc_field

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import catalog_schema as schema  # noqa: E402  (同目录模块)

REPO_ROOT = schema.REPO_ROOT
TEMPLATES_DIR = os.path.join(REPO_ROOT, "assets", "templates", "openmotion")
DRAFT_PATH = os.path.join(REPO_ROOT, "data", "cards-draft.jsonl")

# ---------------------------------------------------------------- 信号正则

IMAGE_EXT = {".png", ".jpg", ".jpeg", ".webp", ".gif", ".svg", ".avif", ".bmp"}
VIDEO_EXT = {".mp4", ".webm", ".mov"}

# R1：空间深度（相机推拉 / 3D 翻转 / 视差），普通 2D translate/scale 不算
SPATIAL_RE = re.compile(
    r"matrix3d|perspective\s*:|\brotate[XYZ]\b|translate3d|translateZ|scale3d|rotate3d|parallax|camera",
    re.I,
)
# R1 辅助证据：GSAP / CSS 里成序列的 transform 属性（"序列"= 至少 3 处在动）
TRANSFORM_SEQ_RE = re.compile(
    r"\b(?:x|y|scale|scaleX|scaleY|rotation|rotate|xPercent|yPercent|skewX|skewY)\s*:", re.I
)
# R2：揭幕 / 擦除 / 真图占位
REVEAL_RE = re.compile(r"crossfade|clip-path|clip\s*:\s*polygon|wipe|mask-image|__IMG_", re.I)
IMAGE_WORD_RE = re.compile(r"图|照片|真图|photo|image|img|pic", re.I)
# R3：图表 / 计数器元素
DATA_ELEM_RE = re.compile(
    r"<canvas|chart\.?js|sparkline|\bkpi\b|\bcounter\b|\bstat[-_( ]|progress-?bar|data-value|趋势图",
    re.I,
)
DATA_WORD_RE = re.compile(r"report|dashboard|数据|周报|报表|图表|chart|counter|stat|指标|finance|财务", re.I)
# R4：Deck / 文档型
DECK_WORD_RE = re.compile(r"deck|slides|slide|ppt|演示|幻灯片|提案", re.I)
DOC_WORD_RE = re.compile(
    r"docs?|document|runbook|spec|invoice|notes|meeting|resume|blog|prd|manual|white-?paper|"
    r"guide|手册|文档|纪要|账单|简历|指南|onboarding|waitlist|landing|pricing",
    re.I,
)
SECTION_RE = re.compile(r"<(?:section|article)\b", re.I)
TABLE_RE = re.compile(r"<table\b", re.I)
# R5：一句话题材词（中英对应同一个概念：标题 / 金句 / 大字 / 标语 / 片头 / 海报）
TITLE_WORD_RE = re.compile(
    r"quote|headline|title|slogan|tagline|poster|hero|标题|金句|大字|标语|片头|主标|海报", re.I
)
# 信息块计数：屏级容器（slide/page）与卡级容器（card/tile/panel/column）
SCREEN_BLOCK_RE = re.compile(r'class="(?:slide|page)[\w-]*[\s"]', re.I)
CARD_BLOCK_RE = re.compile(r'class="(?:card|tile|panel|column)[\w-]*[\s"]', re.I)

TEMPLATE_MD_LINE_RE = re.compile(
    r"^-\s*\*\*(说明|适用场景|分类|尺寸|渲染类型|来源)\*\*\s*[:：]\s*(.+?)\s*$", re.M
)
TITLE_RE = re.compile(r"<title[^>]*>(.*?)</title>", re.I | re.S)
HEADING_RE = re.compile(r"<(h1|h2|h3|h4)[^>]*>(.*?)</\1>", re.I | re.S)
BREAK_RE = re.compile(r"<br\s*/?>", re.I)
TAG_RE = re.compile(r"<[^>]+>")

# R2 图片语义 / R5 一句话题材：名称 + 描述里出现即算
CATEGORY_RULE_NAMES = {
    "R0": "模板自带分类声明",
    "R1": "空间与运镜",
    "R2": "图片与转场",
    "R3": "数字与图表",
    "R4": "语义结构",
    "R5": "文字与标题",
    "R6": "兜底",
}

# fields 扩键推断
COLOR_DEFAULT_RE = re.compile(r"^#(?:[0-9a-fA-F]{3,8})$|^rgba?\(|^hsla?\(", re.I)
NUMBER_DEFAULT_RE = re.compile(r"^-?\d+(?:\.\d+)?$")
NAME_COLOR_RE = re.compile(r"colou?r|色", re.I)
NAME_NUMBER_RE = re.compile(
    r"count|number|amount|price|qty|index|idx|sec\b|second|duration|percent|ratio|"
    r"秒|时长|百分比|率|字数|数量|金额|价格",
    re.I,
)
NAME_IMAGE_RE = re.compile(r"image|img|pic|photo|图|照片", re.I)
IMAGE_DEFAULT_RE = re.compile(r"\.(?:png|jpe?g|webp|gif|svg|bmp|avif)$|^data:image/", re.I)
UNIT_SECOND_RE = re.compile(r"sec|second|duration|秒|时长", re.I)
UNIT_PERCENT_RE = re.compile(r"percent|百分比|率", re.I)
LIST_SEP_RE = re.compile(r"[,，、]")
ONINVALID_DOC_RE = re.compile(r"未提供|缺失|缺省|不填|为空|fallback|回退|占位灰", re.I)


# ---------------------------------------------------------------- 数据载体


@dataclass
class DocBundle:
    """一个模板目录的原始素材。"""

    template_id: str
    dir_path: str
    files: list[str] = dc_field(default_factory=list)
    html: str = ""
    js: str = ""
    template_md: str = ""
    skill_md: str = ""
    other_md: str = ""
    assets: list[str] = dc_field(default_factory=list)

    @property
    def has_template_md(self) -> bool:
        return bool(self.template_md.strip())


@dataclass
class Signals:
    """分类与扩键所需的全部确定性信号，进草稿供人审。"""

    motion: bool = False
    protocol: str = ""
    spatial_hits: int = 0
    transform_seq: int = 0
    reveal_hits: int = 0
    image_media: int = 0
    video_media: int = 0
    media_total: int = 0
    image_share: float = 0.0
    image_word: bool = False
    number_fields: int = 0
    data_elem_hits: int = 0
    data_word: bool = False
    deck_word: bool = False
    doc_word: bool = False
    section_blocks: int = 0
    table_blocks: int = 0
    screen_blocks: int = 0
    card_blocks: int = 0
    info_blocks: int = 0
    title_core: bool = False
    title_field: str = ""
    declared_category: str | None = None

    def as_dict(self) -> dict:
        return {
            "motion": self.motion,
            "spatialHits": self.spatial_hits,
            "transformSeq": self.transform_seq,
            "revealHits": self.reveal_hits,
            "mediaTotal": self.media_total,
            "imageShare": round(self.image_share, 3),
            "imageWord": self.image_word,
            "numberFields": self.number_fields,
            "dataElemHits": self.data_elem_hits,
            "dataWord": self.data_word,
            "deckWord": self.deck_word,
            "docWord": self.doc_word,
            "sectionBlocks": self.section_blocks,
            "tableBlocks": self.table_blocks,
            "screenBlocks": self.screen_blocks,
            "cardBlocks": self.card_blocks,
            "infoBlocks": self.info_blocks,
            "titleCore": self.title_core,
            "titleField": self.title_field,
        }


# ---------------------------------------------------------------- 读取


def _read_text(path: str) -> str:
    try:
        with open(path, encoding="utf-8", errors="replace") as fh:
            return fh.read()
    except OSError:
        return ""


def load_doc_bundle(template_id: str, tpl_path: str | None = None) -> DocBundle:
    dir_path = os.path.join(TEMPLATES_DIR, tpl_path or template_id)
    bundle = DocBundle(template_id=template_id, dir_path=dir_path)
    if not os.path.isdir(dir_path):
        return bundle
    bundle.files = sorted(os.listdir(dir_path))
    bundle.html = _read_text(os.path.join(dir_path, "index.html"))
    bundle.js = _read_text(os.path.join(dir_path, "motion.js"))
    bundle.template_md = _read_text(os.path.join(dir_path, "TEMPLATE.md"))
    bundle.skill_md = _read_text(os.path.join(dir_path, "SKILL.md"))
    others = [
        _read_text(os.path.join(dir_path, name))
        for name in ("MOTION.zh-CN.md", "MOTION.md", "README.md")
    ]
    bundle.other_md = "\n".join(t for t in others if t.strip())
    assets_dir = os.path.join(dir_path, "assets")
    if os.path.isdir(assets_dir):
        for root, _dirs, names in os.walk(assets_dir):
            for name in names:
                bundle.assets.append(os.path.join(root, name))
    return bundle


def parse_template_md(text: str) -> dict:
    """把 TEMPLATE.md 的 `- **键**: 值` 行解析成 dict。"""
    return {key: value.strip() for key, value in TEMPLATE_MD_LINE_RE.findall(text or "")}


def parse_skill_md(text: str) -> dict:
    """解析 SKILL.md 的 YAML frontmatter（name / description，description 支持 `|` 多行）。"""
    out: dict[str, str] = {}
    if not text.startswith("---"):
        return out
    end = text.find("\n---", 3)
    if end < 0:
        return out
    lines = text[3:end].splitlines()
    key = None
    buf: list[str] = []
    for raw in lines:
        if re.match(r"^[A-Za-z_][\w-]*:", raw):
            if key and buf:
                out[key] = " ".join(x.strip() for x in buf if x.strip())
            key = raw.split(":", 1)[0].strip()
            rest = raw.split(":", 1)[1].strip()
            buf = [rest] if rest and rest != "|" else []
        elif key and raw.startswith((" ", "\t")):
            buf.append(raw)
    if key and buf:
        out[key] = " ".join(x.strip() for x in buf if x.strip())
    return out


def html_content_slots(html: str, limit: int = 5) -> list[str]:
    """取 index.html 现文案里的大字块（h1/h2/h3 + title），作未声明 fields 时的「内容位」证据。"""
    slots: list[str] = []
    for _tag, inner in HEADING_RE.findall(html or ""):
        text = _plain(inner)
        if text and text not in slots:
            slots.append(text)
    if not slots:
        match = TITLE_RE.search(html or "")
        if match:
            text = _plain(match.group(1))
            if text:
                slots.append(text)
    return slots[:limit]


def _plain(fragment: str) -> str:
    text = BREAK_RE.sub(" ", fragment or "")
    text = TAG_RE.sub("", text)
    text = (
        text.replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", '"')
    )
    return re.sub(r"\s+", " ", text).strip()


# ---------------------------------------------------------------- 信号


def extract_signals(tpl: dict, bundle: DocBundle) -> Signals:
    render = tpl.get("render") or {}
    protocol = str(render.get("protocol") or "")
    sig = Signals()
    sig.protocol = protocol
    sig.motion = (render.get("type") == "motion") or "__timelines" in protocol

    blob = (bundle.html or "") + "\n" + (bundle.js or "")
    sig.spatial_hits = len(SPATIAL_RE.findall(blob))
    sig.transform_seq = len(TRANSFORM_SEQ_RE.findall(blob))
    sig.reveal_hits = len(REVEAL_RE.findall(blob))

    exts = [os.path.splitext(p)[1].lower() for p in bundle.assets]
    sig.image_media = sum(1 for e in exts if e in IMAGE_EXT)
    sig.video_media = sum(1 for e in exts if e in VIDEO_EXT)
    sig.media_total = sig.image_media + sig.video_media
    sig.image_share = (sig.image_media / sig.media_total) if sig.media_total else 0.0

    name_blob = " ".join(
        [str(tpl.get("name") or ""), str(tpl.get("id") or ""), str(tpl.get("description") or "")]
        + [str(t) for t in (tpl.get("styleTags") or [])]
        + [str(f.get("label") or "") + " " + str(f.get("name") or "") for f in tpl.get("fields") or []]
    )
    sig.image_word = bool(IMAGE_WORD_RE.search(name_blob))

    fields = tpl.get("fields") or []
    sig.number_fields = sum(
        1
        for f in fields
        if NUMBER_DEFAULT_RE.match(str(f.get("default") or "").strip())
        or NAME_NUMBER_RE.search(f"{f.get('name') or ''} {f.get('label') or ''}")
    )
    sig.data_elem_hits = len(DATA_ELEM_RE.findall(bundle.html or ""))
    # 规则 §3 指定作用面：名称 / 字段（不含 tags，避免 card-reddit 之类被 tag 噪音带走）
    name_field_blob = " ".join(
        [str(tpl.get("name") or ""), str(tpl.get("id") or "")]
        + [str(f.get("name") or "") + " " + str(f.get("label") or "") for f in fields]
    )
    sig.data_word = bool(DATA_WORD_RE.search(name_field_blob))

    sig.deck_word = bool(DECK_WORD_RE.search(name_blob))
    sig.doc_word = bool(DOC_WORD_RE.search(name_blob))
    sig.section_blocks = len(SECTION_RE.findall(bundle.html or ""))
    sig.table_blocks = len(TABLE_RE.findall(bundle.html or ""))
    sig.screen_blocks = len(SCREEN_BLOCK_RE.findall(bundle.html or ""))
    sig.card_blocks = len(CARD_BLOCK_RE.findall(bundle.html or ""))
    sig.info_blocks = max(sig.screen_blocks + sig.card_blocks, 1)
    # 「字段核心是 quote|headline|title」= 必填字段（无必填退前两个）里有一句话题材字段；
    # 没有声明 fields 的模板，只认模板名里的题材词，避免把 brand-kimi 的 albumTitle 当核心。
    primary = [f for f in fields if f.get("required")] or fields[:2]
    for f in primary:
        if TITLE_WORD_RE.search(f"{f.get('name') or ''} {f.get('label') or ''}"):
            sig.title_field = str(f.get("name") or "")
            break
    name_hit = bool(TITLE_WORD_RE.search(str(tpl.get("name") or "")))
    sig.title_core = bool(sig.title_field) or (name_hit and not fields)
    if sig.title_core and not sig.title_field:
        sig.title_field = "(模板名)"
    sig.declared_category = parse_template_md(bundle.template_md).get("分类") or None
    if sig.declared_category not in schema.CATEGORY_ENUM:
        sig.declared_category = None
    return sig


# ---------------------------------------------------------------- 分类


def classify_category(sig: Signals) -> tuple[str, str, str]:
    """按 spec §3 五条规则顺序判定，命中即停。返回 (category, rule, reason)。"""
    if sig.declared_category:
        return sig.declared_category, "R0", "TEMPLATE.md 已声明分类，人工判定优先采信"

    if sig.motion and sig.spatial_hits >= 2:
        return "空间与运镜", "R1", f"逐帧渲染 + 空间深度信号 {sig.spatial_hits} 处（matrix3d/perspective/3D rotate/parallax）"
    if sig.motion and sig.transform_seq >= 3:
        return "空间与运镜", "R1", f"逐帧渲染 + transform 动画序列 {sig.transform_seq} 处（matrix3d/translate/rotate/scale）"

    if sig.media_total >= 2 and sig.image_share >= 0.5:
        return "图片与转场", "R2", f"素材 {sig.media_total} 个里图片 {sig.image_media} 个（占 {sig.image_share:.0%}）"
    if sig.reveal_hits >= 3 and sig.image_word:
        return "图片与转场", "R2", f"揭幕/擦除动作 {sig.reveal_hits} 处 + 图片语义命中，属图-图切换"

    if sig.number_fields >= 1 and sig.data_elem_hits >= 1:
        return "数字与图表", "R3", f"number 字段 {sig.number_fields} 个 + 图表/计数器元素 {sig.data_elem_hits} 处"
    if sig.data_word:
        return "数字与图表", "R3", "名称/字段含 report|dashboard|数据|周报|chart|counter|stat"

    if sig.deck_word:
        return "语义结构", "R4", "Deck/幻灯片型命名（翻页结构）"
    if sig.doc_word:
        return "语义结构", "R4", "文档/页面型命名（分栏叙事）"
    if sig.table_blocks >= 1 or sig.section_blocks >= 3:
        return "语义结构", "R4", f"结构信号：<table> {sig.table_blocks} 个 / <section> {sig.section_blocks} 个"

    if sig.title_core and sig.info_blocks <= 3:
        return "文字与标题", "R5", f"字段/名称核心为「一句话」题材 + 信息块 {sig.info_blocks} 个（≤3）"

    return "语义结构", "R6", "判不准，兜底语义结构（待人工复核）"


# ---------------------------------------------------------------- useCase


def type_word(name: str) -> str:
    """从模板名取「类型词」：去掉风格前缀与括注，取 `·` 之后那段。"""
    text = str(name or "").strip()
    text = re.sub(r"[（(][^）)]*[）)]", "", text).strip()
    segments = [s.strip() for s in text.split("·") if s.strip()]
    word = segments[-1] if segments else text
    word = re.sub(r"^[A-Za-z][\w.+-]*\s*", "", word).strip()  # 去英文字体风格前缀：Twitter / HTML / SaaS
    word = re.sub(r"\s*(风|模板|版式)$", "", word).strip()
    if len(word) < 2 and len(segments) > 1:
        word = segments[0]
    return word or text


def main_field_phrase(tpl: dict, skeleton: str) -> str:
    """主字段语义：优先取 fields（必填优先，最多 2 个）的中文 label，合并共同前缀。"""
    fields = tpl.get("fields") or []
    pick = [f for f in fields if f.get("required")] or fields
    labels = [str(f.get("label") or f.get("name") or "").strip() for f in pick[:2]]
    labels = [x for x in labels if x]
    if len(labels) >= 2:
        prefix = os.path.commonprefix(labels)
        if len(prefix) >= 2 and prefix != labels[0]:
            labels[1] = labels[1][len(prefix):] or labels[1]
    if labels:
        return "+".join(labels)
    # 没有声明字段：从说明里抽「含 A、B 与 C」这类信息位描述（原文证据，不臆造）
    match = re.search(r"含([^，。；]{2,40})", skeleton or "")
    if match:
        phrase = re.sub(r"(信息位|区块|信息|信息卡)$", "", match.group(1).strip()).strip("、， ")
        if phrase:
            return phrase
    return ""


def build_use_case(tpl: dict, sig: Signals, skeleton: str) -> str:
    render = tpl.get("render") or {}
    width, height = render.get("width"), render.get("height")
    parts = [type_word(tpl.get("name"))]
    phrase = main_field_phrase(tpl, skeleton)
    if phrase:
        parts.append("·" + phrase)
    base = "".join(parts)
    if isinstance(width, int) and isinstance(height, int):
        ratio = "竖屏" if height > width else ("横屏" if width > height else "方屏")
        geometry = f"{width}x{height} {ratio}"
    else:
        geometry = "尺寸未知"
    duration = render.get("duration")
    if sig.motion and isinstance(duration, (int, float)) and duration > 0:
        tail = f"{duration:g}s"
    elif sig.motion:
        tail = "逐帧动效"
    else:
        tail = "静态单帧"
    return f"{base}，{geometry}，{tail}"


# ---------------------------------------------------------------- aiPrompt


def skeleton_text(tpl: dict, bundle: DocBundle) -> tuple[str, str]:
    """骨架要点 + 来源标记。优先级：TEMPLATE.md 说明 > catalog.description > SKILL.md > index.html。"""
    md = parse_template_md(bundle.template_md)
    if md.get("说明"):
        return md["说明"], "TEMPLATE.md"
    if str(tpl.get("description") or "").strip():
        return str(tpl["description"]).strip(), "catalog.json description"
    skill = parse_skill_md(bundle.skill_md)
    if skill.get("description"):
        return re.sub(r"\s+", " ", skill["description"]).strip(), "SKILL.md"
    for line in (bundle.other_md or "").splitlines():
        text = line.strip()
        if text and not text.startswith(("#", "-", "|", "*", ">")):
            return text, "MOTION/README.md"
    match = TITLE_RE.search(bundle.html or "")
    if match:
        text = _plain(match.group(1))
        if text:
            return f"index.html 首屏标题为「{text}」", "index.html 推断"
    return "", ""


def build_ai_prompt(
    tpl: dict, sig: Signals, bundle: DocBundle, fields_ext: list[dict]
) -> tuple[str, str]:
    """三段式 AI 描述词：①骨架在做什么 ②可替换项 ③禁止改动。返回 (aiPrompt, 骨架来源)。"""
    skeleton, source = skeleton_text(tpl, bundle)
    lines: list[str] = []
    if skeleton:
        lines.append(f"【骨架】{skeleton}")

    if fields_ext:
        lines.append("【可替换项】")
        for f in fields_ext:
            label = str(f.get("label") or f.get("name") or "")
            name = f.get("name")
            default = f.get("default")
            info = f"- {{{{{name}}}}}（{label}"
            if f.get("type") and f.get("type") != "text":
                info += f"，{f['type']}"
            if f.get("unit"):
                info += f"，单位 {f['unit']}"
            info += "）"
            if default not in (None, ""):
                info += f"：默认「{_plain(str(default))[:40]}」"
            lines.append(info)
    else:
        slots = html_content_slots(bundle.html)
        if slots:
            lines.append("【可替换项】（catalog 尚未声明 fields，以下内容位取自 index.html 现文案，建议先补声明再用）")
            for slot in slots:
                lines.append(f"- 「{slot[:40]}」")

    if skeleton or fields_ext:
        render = tpl.get("render") or {}
        geometry = f"{render.get('width')}x{render.get('height')}"
        if sig.motion:
            lines.append(
                "【禁止改动】保持 index.html 的 DOM 结构与 GSAP 时间轴"
                "（window.__timelines.main.render(t) 逐帧驱动）不变；只替换 {{...}} 占位符的文案/数值/图片，"
                f"不改布局尺寸（{geometry}）、动画时长与缓动。"
            )
        elif fields_ext:
            lines.append(
                "【禁止改动】保持 index.html 的栅格、字体与配色不变；只替换 {{...}} 占位符文案与图片，"
                f"按 {geometry} 单帧截图（screenshot 协议）输出。"
            )
        else:
            lines.append(
                "【禁止改动】保持 index.html 的栅格、字体与配色不变；只替换上面列出的内容位文案与图片"
                "（该模板尚未声明 {{...}} 占位符，替换前需先补 fields），"
                f"按 {geometry} 单帧截图（screenshot 协议）输出。"
            )
        return "\n".join(lines), source
    return "", source


# ---------------------------------------------------------------- fields 扩键


def infer_field_ext(field: dict, siblings: list[dict], doc_text: str) -> dict:
    """按 spec §2 规则推断 fields 扩键（确定性，宁缺勿造）。"""
    name = str(field.get("name") or "")
    label = str(field.get("label") or "")
    default_raw = field.get("default")
    default = "" if default_raw is None else str(default_raw).strip()

    ftype = "text"
    if COLOR_DEFAULT_RE.match(default) or NAME_COLOR_RE.search(f"{name} {label}"):
        ftype = "color"
    elif NUMBER_DEFAULT_RE.match(default) or NAME_NUMBER_RE.search(f"{name} {label}"):
        ftype = "number"
    elif IMAGE_DEFAULT_RE.search(default) or NAME_IMAGE_RE.search(f"{name} {label}"):
        ftype = "image"
    else:
        # list：只认「≥3 个短项、逗号/顿号分隔」的真列表，避免把 $84,000/yr 这类
        # 千分位、把「用模板,<br/>别每次重写」这类换行标题误判成列表
        parts = [p.strip() for p in LIST_SEP_RE.split(default) if p.strip()]
        if (
            len(parts) >= 3
            and "<" not in default
            and all(len(p) <= 10 for p in parts)
        ):
            ftype = "list"

    unit = ""
    if ftype == "number":
        if UNIT_SECOND_RE.search(f"{name} {label}"):
            unit = "s"
        elif UNIT_PERCENT_RE.search(f"{name} {label}"):
            unit = "%"

    depends = ""
    if ftype == "color":
        brand = next(
            (
                str(s.get("name"))
                for s in siblings
                if s is not field
                and (
                    "brand" in str(s.get("name") or "").lower()
                    or "品牌" in str(s.get("label") or "")
                )
            ),
            None,
        )
        if brand:
            depends = brand

    on_invalid = ""
    if default and ONINVALID_DOC_RE.search(doc_text or ""):
        for line in doc_text.splitlines():
            if name and name in line and ONINVALID_DOC_RE.search(line):
                on_invalid = _plain(line.lstrip("-* "))[:60]
                break

    return {
        "type": ftype,
        "unit": unit,
        "range": "",
        "depends": depends,
        "onInvalid": on_invalid,
    }


# ---------------------------------------------------------------- 草稿


def build_draft(tpl: dict) -> dict:
    bundle = load_doc_bundle(tpl["id"], tpl.get("path"))
    sig = extract_signals(tpl, bundle)
    category, rule, reason = classify_category(sig)
    skeleton, prompt_source = skeleton_text(tpl, bundle)
    doc_text = "\n".join([bundle.template_md, bundle.skill_md, bundle.other_md])

    siblings = tpl.get("fields") or []
    fields_ext: list[dict] = []
    for field in siblings:
        ext = infer_field_ext(field, siblings, doc_text)
        entry = {"name": field.get("name"), "label": field.get("label"), "default": field.get("default")}
        entry.update(ext)
        fields_ext.append(entry)

    use_case = build_use_case(tpl, sig, skeleton)
    ai_prompt, _ = build_ai_prompt(tpl, sig, bundle, fields_ext)

    return {
        "id": tpl["id"],
        "name": tpl.get("name"),
        "category": category,
        "categoryRule": rule,
        "categoryReason": reason,
        "useCase": use_case,
        "aiPrompt": ai_prompt,
        "aiPromptSource": prompt_source,
        "fields": fields_ext,
        "existing": {
            "category": tpl.get("category"),
            "useCase": tpl.get("useCase"),
            "aiPrompt": tpl.get("aiPrompt"),
        },
        "signals": sig.as_dict(),
    }


def write_draft(drafts: list[dict], path: str = DRAFT_PATH) -> str:
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="\n") as fh:
        for draft in drafts:
            fh.write(json.dumps(draft, ensure_ascii=False) + "\n")
    return path


# ---------------------------------------------------------------- 写回


def apply_drafts(catalog: dict, drafts: list[dict]) -> dict:
    """把草稿写回 catalog（保留已有非空值），返回统计。"""
    by_id = {d["id"]: d for d in drafts}
    stats = {
        "useCaseFilled": 0,
        "useCaseKept": 0,
        "aiPromptFilled": 0,
        "aiPromptKept": 0,
        "categoryFilled": 0,
        "categoryKept": 0,
        "fieldTypeFilled": 0,
        "fieldTypeKept": 0,
        "fieldExtFilled": 0,
    }
    for tpl in catalog.get("templates") or []:
        draft = by_id.get(tpl.get("id"))
        if not draft:
            continue
        for key, filled_key, kept_key in (
            ("useCase", "useCaseFilled", "useCaseKept"),
            ("aiPrompt", "aiPromptFilled", "aiPromptKept"),
            ("category", "categoryFilled", "categoryKept"),
        ):
            current = tpl.get(key)
            if isinstance(current, str) and current.strip():
                stats[kept_key] += 1
                continue
            value = draft.get(key)
            if value:
                tpl[key] = value
                stats[filled_key] += 1
        ext_by_name = {f["name"]: f for f in draft.get("fields") or []}
        for field in tpl.get("fields") or []:
            ext = ext_by_name.get(field.get("name"))
            if not ext:
                continue
            current_type = field.get("type")
            if current_type in (None, "", "text"):
                field["type"] = ext["type"]
                stats["fieldTypeFilled"] += 1
            else:
                stats["fieldTypeKept"] += 1
            for key in ("unit", "range", "depends", "onInvalid"):
                if not field.get(key):
                    field[key] = ext.get(key) or ""
                    if ext.get(key):
                        stats["fieldExtFilled"] += 1
    return stats


# ---------------------------------------------------------------- LLM（可选）


def polish_with_llm(drafts: list[dict], base_url: str, model: str) -> int:
    """用本机 magpie 网关润色 aiPrompt/useCase。429/超时/无凭据时整批跳过，保留确定性草稿。"""
    import urllib.error
    import urllib.request

    endpoint = base_url.rstrip("/") + "/v1/chat/completions"
    polished = 0
    for draft in drafts:
        if not draft.get("aiPrompt"):
            continue
        payload = {
            "model": model,
            "temperature": 0.2,
            "messages": [
                {
                    "role": "system",
                    "content": (
                        "你是视频动效模板卡的文案编辑。只改写措辞，不得新增或删除任何事实："
                        "不许改数字、尺寸、字段名、默认值，不许编造原稿没写的元素。"
                        "输出 JSON：{\"useCase\": \"...\", \"aiPrompt\": \"...\"}。"
                    ),
                },
                {
                    "role": "user",
                    "content": json.dumps(
                        {"useCase": draft["useCase"], "aiPrompt": draft["aiPrompt"]},
                        ensure_ascii=False,
                    ),
                },
            ],
            "response_format": {"type": "json_object"},
        }
        request = urllib.request.Request(
            endpoint,
            data=json.dumps(payload).encode("utf-8"),
            headers={"Content-Type": "application/json"},
        )
        try:
            with urllib.request.urlopen(request, timeout=20) as resp:
                body = json.loads(resp.read().decode("utf-8"))
            content = body["choices"][0]["message"]["content"]
            data = json.loads(content)
            if data.get("useCase"):
                draft["useCase"] = str(data["useCase"]).strip()
                draft["useCaseSource"] = f"llm:{model}"
            if data.get("aiPrompt"):
                draft["aiPrompt"] = str(data["aiPrompt"]).strip()
                draft["aiPromptSource"] = f"{draft.get('aiPromptSource') or 'llm'}+llm"
            polished += 1
        except (urllib.error.URLError, urllib.error.HTTPError, TimeoutError, OSError, KeyError, ValueError) as exc:
            print(f"[--llm] 跳过（{type(exc).__name__}: {exc}），保留确定性草稿", file=sys.stderr)
            return polished
    return polished


# ---------------------------------------------------------------- 报告


def print_explain(drafts: list[dict]) -> None:
    header = f"{'id':26} {'category':6} {'rule':4} {'motion':6} {'sp':>3} {'seq':>4} {'rv':>3} {'img':>5} {'num':>3} {'data':>4} {'sec':>3} {'blk':>3} {'src':16}"
    print(header)
    for d in sorted(drafts, key=lambda x: x["id"]):
        s = d["signals"]
        print(
            f"{d['id']:26} {d['category']:6} {d['categoryRule']:4} {str(s['motion']):6} "
            f"{s['spatialHits']:3} {s['transformSeq']:4} {s['revealHits']:3} "
            f"{str(s['imageShare']):5} {s['numberFields']:3} {s['dataElemHits']:4} "
            f"{s['sectionBlocks']:3} {s['infoBlocks']:3} {d['aiPromptSource'][:16]:16}"
        )


def category_distribution(drafts: list[dict]) -> dict:
    dist: dict[str, int] = {}
    for draft in drafts:
        dist[draft["category"]] = dist.get(draft["category"], 0) + 1
    return dict(sorted(dist.items(), key=lambda kv: (-kv[1], kv[0])))


def filled_report(catalog: dict) -> dict:
    templates = catalog.get("templates") or []
    fields = [f for t in templates for f in (t.get("fields") or [])]
    return {
        "templates": len(templates),
        "useCaseEmpty": sum(1 for t in templates if schema._is_blank(t.get("useCase"))),
        "aiPromptEmpty": sum(1 for t in templates if schema._is_blank(t.get("aiPrompt"))),
        "categoryEmpty": sum(1 for t in templates if schema._is_blank(t.get("category"))),
        "fields": len(fields),
        "fieldTypeEmpty": sum(1 for f in fields if schema._is_blank(f.get("type"))),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="五要素模板卡半自动补录（catalog schema 2.0）")
    parser.add_argument("--catalog", default=schema.DEFAULT_CATALOG, help="catalog.json 路径")
    parser.add_argument("--draft", default=DRAFT_PATH, help="cards-draft.jsonl 输出路径")
    parser.add_argument("--apply", action="store_true", help="把草稿写回 catalog.json（不覆盖已有非空值）")
    parser.add_argument("--explain", action="store_true", help="打印逐条判定信号")
    parser.add_argument("--llm", action="store_true", help="用本机 magpie 网关润色 aiPrompt/useCase（默认关）")
    parser.add_argument("--llm-base-url", default=os.environ.get("MAGPIE_BASE_URL", "http://127.0.0.1:3425"))
    parser.add_argument(
        "--llm-model", default=os.environ.get("MAGPIE_TEXT_MODEL", "subq/subq-savant-1.4")
    )
    args = parser.parse_args(argv)

    catalog = schema.load_catalog(args.catalog)
    drafts = [build_draft(tpl) for tpl in catalog.get("templates") or []]

    if args.llm:
        count = polish_with_llm(drafts, args.llm_base_url, args.llm_model)
        print(f"[--llm] 润色 {count}/{len(drafts)} 条")

    path = write_draft(drafts, args.draft)
    print(f"[draft] {path} —— {len(drafts)} 条")
    print(f"[draft] category 分布: {json.dumps(category_distribution(drafts), ensure_ascii=False)}")
    print(
        f"[draft] 规则命中: "
        + json.dumps(
            {r: sum(1 for d in drafts if d['categoryRule'] == r) for r in CATEGORY_RULE_NAMES},
            ensure_ascii=False,
        )
    )
    print(
        f"[draft] aiPrompt 依据: "
        + json.dumps(
            {s: sum(1 for d in drafts if d['aiPromptSource'] == s)
             for s in sorted({d['aiPromptSource'] for d in drafts})},
            ensure_ascii=False,
        )
    )
    empty_prompt = sum(1 for d in drafts if not d["aiPrompt"].strip())
    print(f"[draft] aiPrompt 空（无任何依据，按规矩不编）: {empty_prompt} 条")

    if args.explain:
        print_explain(drafts)

    if args.apply:
        stats = apply_drafts(catalog, drafts)
        schema.save_catalog(catalog, args.catalog)
        print(f"[apply] 写回 {args.catalog}")
        print(
            f"[apply] useCase 填 {stats['useCaseFilled']} / 保留 {stats['useCaseKept']}；"
            f"aiPrompt 填 {stats['aiPromptFilled']} / 保留 {stats['aiPromptKept']}；"
            f"category 填 {stats['categoryFilled']} / 保留 {stats['categoryKept']}"
        )
        print(
            f"[apply] fields type 填 {stats['fieldTypeFilled']} / 保留 {stats['fieldTypeKept']}；"
            f"unit|range|depends|onInvalid 非空填写 {stats['fieldExtFilled']} 处"
        )
        catalog = schema.load_catalog(args.catalog)
        print("[apply] 回填后统计: " + json.dumps(filled_report(catalog), ensure_ascii=False))
        errors = schema.validate_catalog(catalog, require_filled=True)
        if errors:
            print(f"[apply] 校验 FAIL —— {len(errors)} 处")
            for err in errors[:20]:
                print("  -", err)
            return 1
        print("[apply] 校验 OK（strict：useCase/aiPrompt/category 齐全，fields.type 全在枚举内）")
    return 0


if __name__ == "__main__":
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8")
        except (AttributeError, ValueError):
            pass
    raise SystemExit(main())