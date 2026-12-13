#!/usr/bin/env python3
"""catalog schema 2.0 —— 五要素模板卡的数据契约（常量 + 校验 + 迁移）。

为什么单独成模块（而不是塞进 backfill_cards.py）：
  1. 校验函数要同时被「测试」和「补录脚本」import，单一来源，避免两处枚举漂移；
  2. schema 是数据契约，未来技能包导出的 library.json 也复用同一套枚举；
  3. 校验器自身可独立运行（--check），CI / 人工验收不依赖补录脚本。

  Python 契约（tools/catalog_schema.py）
    CATALOG_SCHEMA_VERSION  "2.0"
    CATEGORY_ENUM           五类枚举（与 LocalTemplateRenderer.CATEGORIES 对齐）
    FIELD_TYPE_ENUM         text|number|color|image|list
    TEMPLATE_CARD_KEYS      useCase / aiPrompt / category（模板级必填三键）
    FIELD_EXT_KEYS          type / unit / range / depends / onInvalid（字段级扩键）
    validate_catalog(catalog, require_filled=True) -> list[str]   返回错误列表，空 = 通过
    migrate_to_v2(catalog) -> dict                                就地升级 1.0 → 2.0，只增不改

  Java 侧（code/backend/.../LocalTemplateRenderer.java）把 catalog 读成 Map<String,Object>，
  新增键对它是透明的 —— 所以 schema 2.0 只动数据，不动渲染器。

用法:
  python tools/catalog_schema.py --check              # strict 校验（五要素必须已回填）
  python tools/catalog_schema.py --check --loose      # 只校验结构，允许 null（迁移后、补录前）
  python tools/catalog_schema.py --migrate            # 1.0 → 2.0 就地升级
  python tools/catalog_schema.py --check --file xxx.json
"""
from __future__ import annotations

import argparse
import json
import os
import sys

CATALOG_SCHEMA_VERSION = "2.0"

# 五类分类（与 code/backend/.../LocalTemplateRenderer.java 的 CATEGORIES 保持一致）
CATEGORY_ENUM = ("空间与运镜", "图片与转场", "数字与图表", "语义结构", "文字与标题")

# fields[].type 枚举
FIELD_TYPE_ENUM = ("text", "number", "color", "image", "list")

# 模板级必填键（schema 2.0 新增；键必须存在，值允许 null 表示「待回填」）
TEMPLATE_CARD_KEYS = ("useCase", "aiPrompt", "category")

# 字段级扩键（schema 2.0 新增）
FIELD_EXT_KEYS = ("type", "unit", "range", "depends", "onInvalid")

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DEFAULT_CATALOG = os.path.join(REPO_ROOT, "assets", "templates", "openmotion", "catalog.json")


def default_catalog_path() -> str:
    return DEFAULT_CATALOG


def load_catalog(path: str | None = None) -> dict:
    with open(path or DEFAULT_CATALOG, encoding="utf-8") as fh:
        return json.load(fh)


def save_catalog(catalog: dict, path: str | None = None) -> None:
    """写回 catalog.json（与既有文件风格一致：2 空格缩进 + UTF-8 原字 + 尾行换行）。"""
    target = path or DEFAULT_CATALOG
    text = json.dumps(catalog, ensure_ascii=False, indent=2) + "\n"
    with open(target, "w", encoding="utf-8", newline="\n") as fh:
        fh.write(text)


def _is_blank(value) -> bool:
    return value is None or (isinstance(value, str) and not value.strip())


def validate_catalog(catalog: dict, require_filled: bool = True) -> list[str]:
    """校验 catalog 是否满足 schema 2.0，返回错误列表（空列表 = 通过）。

    require_filled=True  —— 五要素验收口径：useCase/aiPrompt 非空字符串、category 属于五类、
                            fields[].type 属于 5 种类型。补录完成后必须通过。
    require_filled=False —— 迁移后/补录前的结构口径：键必须存在，值允许 null。
    """
    errors: list[str] = []

    if not isinstance(catalog, dict):
        return ["catalog 顶层必须是 JSON object"]

    if catalog.get("schemaVersion") != CATALOG_SCHEMA_VERSION:
        errors.append(
            f"schemaVersion 应为 {CATALOG_SCHEMA_VERSION!r}，实际 {catalog.get('schemaVersion')!r}"
        )

    templates = catalog.get("templates")
    if not isinstance(templates, list) or not templates:
        errors.append("templates 必须是非空数组")
        return errors

    seen_ids: set[str] = set()
    for i, tpl in enumerate(templates):
        if not isinstance(tpl, dict):
            errors.append(f"templates[{i}]: 必须是 object")
            continue
        tid = tpl.get("id")
        where = tid if isinstance(tid, str) and tid.strip() else f"templates[{i}]"
        if not isinstance(tid, str) or not tid.strip():
            errors.append(f"templates[{i}]: 缺 id")
        elif tid in seen_ids:
            errors.append(f"{where}: id 重复")
        else:
            seen_ids.add(tid)

        for key in TEMPLATE_CARD_KEYS:
            if key not in tpl:
                errors.append(f"{where}: 缺模板级键 {key}（schema 2.0 必有键）")
                continue
            value = tpl[key]
            if key == "category":
                if _is_blank(value):
                    if require_filled:
                        errors.append(f"{where}: category 未回填")
                elif value not in CATEGORY_ENUM:
                    errors.append(f"{where}: category {value!r} 不在五类 {list(CATEGORY_ENUM)}")
                continue
            if _is_blank(value):
                if require_filled:
                    errors.append(f"{where}: {key} 未回填")
            elif not isinstance(value, str):
                errors.append(f"{where}: {key} 必须是字符串")

        fields = tpl.get("fields")
        if not isinstance(fields, list):
            errors.append(f"{where}: fields 必须是数组")
            continue
        seen_fields: set[str] = set()
        for j, field in enumerate(fields):
            if not isinstance(field, dict):
                errors.append(f"{where}.fields[{j}]: 必须是 object")
                continue
            fname = field.get("name")
            fwhere = f"{where}.fields[{j}]"
            if not isinstance(fname, str) or not fname.strip():
                errors.append(f"{fwhere}: 缺 name")
            else:
                fwhere = f"{where}.{fname}"
                if fname in seen_fields:
                    errors.append(f"{fwhere}: 字段名重复")
                seen_fields.add(fname)

            for key in FIELD_EXT_KEYS:
                if key not in field:
                    errors.append(f"{fwhere}: 缺字段扩键 {key}")
            ftype = field.get("type")
            if _is_blank(ftype):
                if require_filled:
                    errors.append(f"{fwhere}: type 未回填")
            elif ftype not in FIELD_TYPE_ENUM:
                errors.append(f"{fwhere}: type {ftype!r} 不在枚举 {list(FIELD_TYPE_ENUM)}")
            for key in ("unit", "range", "depends", "onInvalid"):
                value = field.get(key)
                if value is not None and not isinstance(value, str):
                    errors.append(f"{fwhere}: {key} 必须是字符串或 null")

    return errors


def migrate_to_v2(catalog: dict) -> dict:
    """就地升级到 schema 2.0（只增不改），返回统计。已有值一律保留。"""
    stats = {
        "schemaVersion": None,
        "templates": len(catalog.get("templates") or []),
        "useCaseAdded": 0,
        "aiPromptAdded": 0,
        "categoryAdded": 0,
        "fieldTypeAdded": 0,
        "fieldExtAdded": 0,
    }
    stats["schemaVersion"] = catalog.get("schemaVersion")
    catalog["schemaVersion"] = CATALOG_SCHEMA_VERSION

    for tpl in catalog.get("templates") or []:
        for key in TEMPLATE_CARD_KEYS:
            if key not in tpl:
                tpl[key] = None
                stats["categoryAdded" if key == "category" else f"{key}Added"] += 1
        for field in tpl.get("fields") or []:
            for key in FIELD_EXT_KEYS:
                if key in field:
                    continue
                field[key] = None
                if key == "type":
                    stats["fieldTypeAdded"] += 1
                else:
                    stats["fieldExtAdded"] += 1
    return stats


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="catalog schema 2.0 校验 / 迁移")
    parser.add_argument("--file", default=DEFAULT_CATALOG, help="catalog.json 路径")
    parser.add_argument("--check", action="store_true", help="校验（默认 strict）")
    parser.add_argument("--loose", action="store_true", help="宽松校验：允许 null（迁移后、补录前）")
    parser.add_argument("--migrate", action="store_true", help="1.0 → 2.0 就地升级")
    args = parser.parse_args(argv)

    catalog = load_catalog(args.file)
    if args.migrate:
        stats = migrate_to_v2(catalog)
        save_catalog(catalog, args.file)
        print(f"[migrate] {args.file}")
        print(f"  schemaVersion: {stats['schemaVersion']} → {CATALOG_SCHEMA_VERSION}")
        print(f"  templates: {stats['templates']}")
        print(
            f"  新增键: useCase {stats['useCaseAdded']} / aiPrompt {stats['aiPromptAdded']} / "
            f"category {stats['categoryAdded']} / field.type {stats['fieldTypeAdded']} / "
            f"field 扩键 {stats['fieldExtAdded']}"
        )

    if args.check or not args.migrate:
        errors = validate_catalog(catalog, require_filled=not args.loose)
        mode = "loose" if args.loose else "strict"
        if errors:
            print(f"[check:{mode}] FAIL —— {len(errors)} 处问题")
            for err in errors:
                print("  -", err)
            return 1
        filled = sum(1 for t in catalog["templates"] if t.get("category") and t.get("useCase"))
        print(f"[check:{mode}] OK —— {len(catalog['templates'])} 条模板，{filled} 条 useCase+category 已回填")
    return 0


if __name__ == "__main__":
    # Windows 控制台默认 GBK，打印中文前切到 UTF-8（等价于设 PYTHONIOENCODING=utf-8）
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8")
        except (AttributeError, ValueError):
            pass
    raise SystemExit(main())