#!/usr/bin/env python3
"""catalog schema 2.0 + 补录规则的回归测试（无需 pytest，直接跑）。

  python tools/test_catalog_schema.py          # 纯 assert 自跑
  pytest tools/test_catalog_schema.py          # 装了 pytest 也能跑

覆盖:
  1. 真 catalog.json 通过 strict 校验（五要素齐全）—— 补录验收线
  2. 校验器能拦住：缺模板级键 / 非法 category / 非法 field type / 重复 id
  3. 宽松模式允许 null（迁移后、补录前的中间态）
  4. migrate_to_v2 只增不改、可重复执行（幂等）
  5. 五类判定规则按 §3 顺序命中即停
  6. 去掉「模板自带分类声明」后，规则仍能复现那两条人工分类（回归护栏）
  7. fields 扩键推断
  8. useCase 拼装格式与 spec 示例一致
"""
from __future__ import annotations

import copy
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import backfill_cards as bf  # noqa: E402
import catalog_schema as schema  # noqa: E402


def _real_catalog() -> dict:
    return schema.load_catalog()


def _minimal_template(**overrides) -> dict:
    tpl = {
        "id": "tpl-a",
        "name": "测试卡",
        "styleTags": [],
        "render": {"type": "static", "width": 1000, "height": 1000, "protocol": "screenshot"},
        "fields": [
            {"name": "title", "label": "标题", "type": "text", "required": True, "default": "标题",
             "unit": "", "range": "", "depends": "", "onInvalid": ""}
        ],
        "useCase": "测试卡，1000x1000 方屏，静态单帧",
        "aiPrompt": "【骨架】测试\n【禁止改动】无",
        "category": "语义结构",
    }
    tpl.update(overrides)
    return tpl


def _catalog(templates: list[dict]) -> dict:
    return {"schemaVersion": "2.0", "library": "test", "description": "test", "templates": templates}


# ---------------------------------------------------------------- 1. 真库验收


def test_real_catalog_passes_strict_validation():
    catalog = _real_catalog()
    errors = schema.validate_catalog(catalog, require_filled=True)
    assert errors == [], f"真 catalog 未通过 strict 校验: {errors[:5]}"
    assert catalog["schemaVersion"] == "2.0"
    assert len(catalog["templates"]) == 46


def test_real_catalog_every_template_has_card_keys_and_field_types():
    catalog = _real_catalog()
    for tpl in catalog["templates"]:
        for key in schema.TEMPLATE_CARD_KEYS:
            assert key in tpl, f"{tpl['id']} 缺 {key}"
        assert tpl["category"] in schema.CATEGORY_ENUM, tpl["id"]
        assert isinstance(tpl["useCase"], str) and tpl["useCase"].strip(), tpl["id"]
        assert isinstance(tpl["aiPrompt"], str) and tpl["aiPrompt"].strip(), tpl["id"]
        for field in tpl.get("fields") or []:
            of = f"{tpl['id']}.{field.get('name')}"
            assert field["type"] in schema.FIELD_TYPE_ENUM, of
            for key in ("unit", "range", "depends", "onInvalid"):
                assert isinstance(field.get(key), str), of


# ---------------------------------------------------------------- 2. 校验器拦截


def test_validate_rejects_missing_card_keys():
    tpl = _minimal_template()
    del tpl["aiPrompt"]
    errors = schema.validate_catalog(_catalog([tpl]))
    assert any("aiPrompt" in err for err in errors), errors


def test_validate_rejects_null_when_strict():
    errors = schema.validate_catalog(_catalog([_minimal_template(category=None, useCase=None)]))
    assert any("category 未回填" in err for err in errors), errors
    assert any("useCase 未回填" in err for err in errors), errors


def test_validate_rejects_unknown_category():
    errors = schema.validate_catalog(_catalog([_minimal_template(category="动效")]))
    assert any("不在五类" in err for err in errors), errors


def test_validate_rejects_unknown_field_type():
    tpl = _minimal_template()
    tpl["fields"][0]["type"] = "date"
    errors = schema.validate_catalog(_catalog([tpl]))
    assert any("不在枚举" in err for err in errors), errors


def test_validate_rejects_missing_field_ext_key():
    tpl = _minimal_template()
    del tpl["fields"][0]["onInvalid"]
    errors = schema.validate_catalog(_catalog([tpl]))
    assert any("onInvalid" in err for err in errors), errors


def test_validate_rejects_duplicate_ids():
    errors = schema.validate_catalog(_catalog([_minimal_template(), _minimal_template()]))
    assert any("id 重复" in err for err in errors), errors


def test_validate_reports_bad_schema_version():
    catalog = _catalog([_minimal_template()])
    catalog["schemaVersion"] = "1.0"
    errors = schema.validate_catalog(catalog)
    assert any("schemaVersion" in err for err in errors), errors


# ---------------------------------------------------------------- 3. 宽松模式


def test_loose_mode_allows_unfilled_values():
    tpl = _minimal_template(useCase=None, aiPrompt=None, category=None)
    tpl["fields"][0]["type"] = None
    catalog = _catalog([tpl])
    assert schema.validate_catalog(catalog, require_filled=False) == []
    assert schema.validate_catalog(catalog, require_filled=True) != []


# ---------------------------------------------------------------- 4. 迁移


def test_migrate_is_additive_and_idempotent():
    legacy = {
        "schemaVersion": "1.0",
        "library": "openmotion-local",
        "description": "本地模板库",
        "templates": [
            {
                "id": "legacy-a",
                "name": "老模板",
                "category": "图片与转场",
                "render": {"type": "motion", "width": 720, "height": 1280},
                "fields": [{"name": "title", "label": "标题", "type": "text", "required": True, "default": "x"}],
            }
        ],
    }
    before = copy.deepcopy(legacy)
    stats = schema.migrate_to_v2(legacy)
    tpl = legacy["templates"][0]

    assert legacy["schemaVersion"] == "2.0"
    assert stats["useCaseAdded"] == 1 and stats["aiPromptAdded"] == 1
    # 只增不改：原有顶层键与模板键的值一字不变
    for key in ("library", "description"):
        assert legacy[key] == before[key]
    assert tpl["name"] == before["templates"][0]["name"]
    assert tpl["category"] == "图片与转场"
    assert tpl["render"] == before["templates"][0]["render"]
    # 新增键存在且为空
    assert tpl["useCase"] is None and tpl["aiPrompt"] is None
    field = tpl["fields"][0]
    assert field["type"] == "text" and field["unit"] is None and field["range"] is None
    assert field["depends"] is None and field["onInvalid"] is None

    # 幂等：再跑一遍不再新增
    again = schema.migrate_to_v2(legacy)
    assert again["useCaseAdded"] == 0 and again["fieldExtAdded"] == 0
    assert schema.validate_catalog(legacy, require_filled=False) == []


# ---------------------------------------------------------------- 5. 分类规则


def _sig(**kwargs) -> bf.Signals:
    return bf.Signals(**kwargs)


def test_rule_order_spatial_before_image_and_numbers():
    sig = _sig(motion=True, spatial_hits=4, transform_seq=9, reveal_hits=9, image_word=True,
               media_total=4, image_media=4, number_fields=2, data_elem_hits=5)
    category, rule, _ = bf.classify_category(sig)
    assert (category, rule) == ("空间与运镜", "R1")


def test_rule_declared_category_wins():
    sig = _sig(declared_category="文字与标题", motion=True, spatial_hits=9, transform_seq=9)
    category, rule, _ = bf.classify_category(sig)
    assert (category, rule) == ("文字与标题", "R0")


def test_rule_image_share_majority():
    sig = _sig(media_total=4, image_media=3, image_share=0.75)
    category, rule, _ = bf.classify_category(sig)
    assert (category, rule) == ("图片与转场", "R2")


def test_rule_reveal_plus_image_word():
    sig = _sig(reveal_hits=10, image_word=True)
    category, rule, _ = bf.classify_category(sig)
    assert (category, rule) == ("图片与转场", "R2")


def test_rule_numbers_before_structure():
    sig = _sig(number_fields=1, data_elem_hits=3, deck_word=True)
    category, rule, _ = bf.classify_category(sig)
    assert (category, rule) == ("数字与图表", "R3")


def test_rule_data_word():
    sig = _sig(data_word=True, deck_word=True)
    category, rule, _ = bf.classify_category(sig)
    assert (category, rule) == ("数字与图表", "R3")


def test_rule_deck_structure():
    sig = _sig(deck_word=True, title_core=True, info_blocks=1)
    category, rule, _ = bf.classify_category(sig)
    assert (category, rule) == ("语义结构", "R4")


def test_rule_title_core_with_few_blocks():
    sig = _sig(title_core=True, info_blocks=3)
    category, rule, _ = bf.classify_category(sig)
    assert (category, rule) == ("文字与标题", "R5")


def test_rule_title_core_with_many_blocks_falls_back():
    sig = _sig(title_core=True, info_blocks=7)
    category, rule, _ = bf.classify_category(sig)
    assert (category, rule) == ("语义结构", "R6")


# ---------------------------------------------------------------- 6. 人工分类回归


def test_classifier_reproduces_human_labels_without_declaration():
    """把 TEMPLATE.md 的分类声明屏蔽掉，纯规则仍应命中这两条人工分类。"""
    catalog = _real_catalog()
    by_id = {t["id"]: t for t in catalog["templates"]}
    for tid, expected, expected_rule in (
        ("real-photo-wrap", "图片与转场", "R2"),
        ("red-tech-brand-intro", "文字与标题", "R5"),
    ):
        tpl = by_id[tid]
        sig = bf.extract_signals(tpl, bf.load_doc_bundle(tid, tpl.get("path")))
        sig.declared_category = None  # 屏蔽 R0，只考验规则本身
        category, rule, _ = bf.classify_category(sig)
        assert (category, rule) == (expected, expected_rule), f"{tid} → {category}/{rule}"


def test_category_distribution_covers_all_five_classes():
    """spec 验收线：市场页五类筛选各非空。"""
    catalog = _real_catalog()
    dist = {}
    for tpl in catalog["templates"]:
        dist[tpl["category"]] = dist.get(tpl["category"], 0) + 1
    for category in schema.CATEGORY_ENUM:
        assert dist.get(category, 0) >= 1, f"{category} 为空: {dist}"


# ---------------------------------------------------------------- 7. fields 扩键


def test_field_type_inference():
    siblings = [
        {"name": "brandColor", "label": "品牌色", "default": "#12286d"},
        {"name": "statNumber", "label": "统计数字", "default": "03"},
        {"name": "photo", "label": "配图", "default": "cover.jpg"},
        {"name": "duration", "label": "时长（秒）", "default": "5"},
        {"name": "summary", "label": "摘要", "default": "一句话说完，不加列表"},
        {"name": "tags", "label": "标签", "default": "a、b、c"},
        {"name": "kicker", "label": "眉标", "default": "PRODUCT · 2026"},
    ]
    types = {f["name"]: bf.infer_field_ext(f, siblings, "")["type"] for f in siblings}
    assert types["brandColor"] == "color"
    assert types["statNumber"] == "number"
    assert types["photo"] == "image"
    assert types["duration"] == "number"
    assert types["summary"] == "text"
    assert types["tags"] == "list"
    assert types["kicker"] == "text"


def test_field_unit_and_depends_inference():
    siblings = [
        {"name": "brand", "label": "品牌名", "default": "NEXUS"},
        {"name": "brandColor", "label": "品牌色", "default": "#12286d"},
        {"name": "durationSec", "label": "时长（秒）", "default": "8"},
        {"name": "conversion", "label": "转化率（百分比）", "default": "12"},
    ]
    color_ext = bf.infer_field_ext(siblings[1], siblings, "")
    assert color_ext["type"] == "color"
    assert color_ext["depends"] == "brand"
    assert color_ext["range"] == ""
    assert bf.infer_field_ext(siblings[2], siblings, "")["unit"] == "s"
    assert bf.infer_field_ext(siblings[3], siblings, "")["unit"] == "%"


def test_on_invalid_only_from_documented_fallback():
    field = {"name": "photo", "label": "配图", "default": "cover.jpg"}
    empty = bf.infer_field_ext(field, [field], "说明里没写失效条件")
    assert empty["onInvalid"] == ""
    documented = bf.infer_field_ext(field, [field], "- 未提供 photo 时该图位留白")
    assert documented["onInvalid"], documented


# ---------------------------------------------------------------- 8. useCase 格式


def test_use_case_matches_spec_example():
    catalog = _real_catalog()
    tpl = next(t for t in catalog["templates"] if t["id"] == "red-tech-brand-intro")
    sig = bf.extract_signals(tpl, bf.load_doc_bundle(tpl["id"], tpl.get("path")))
    skeleton, _ = bf.skeleton_text(tpl, bf.load_doc_bundle(tpl["id"], tpl.get("path")))
    assert bf.build_use_case(tpl, sig, skeleton) == "品牌片头·品牌名+标语，720x1280 竖屏，15s"


def test_use_case_has_no_invented_numbers():
    """useCase 里的尺寸/时长必须来自 render，不能凭空出现。"""
    catalog = _real_catalog()
    for tpl in catalog["templates"]:
        render = tpl.get("render") or {}
        use_case = tpl["useCase"]
        assert f"{render['width']}x{render['height']}" in use_case, tpl["id"]
        if render.get("type") == "motion" and render.get("duration"):
            assert f"{render['duration']:g}s" in use_case, tpl["id"]


# ---------------------------------------------------------------- 草稿一致性


def test_draft_category_and_prompt_are_deterministic():
    catalog = _real_catalog()
    tpl = next(t for t in catalog["templates"] if t["id"] == "card-twitter")
    first = bf.build_draft(tpl)
    second = bf.build_draft(tpl)
    assert json.dumps(first, ensure_ascii=False, sort_keys=True) == json.dumps(
        second, ensure_ascii=False, sort_keys=True
    )
    assert first["category"] == tpl["category"]


def main() -> int:
    tests = [obj for name, obj in sorted(globals().items()) if name.startswith("test_")]
    failed = 0
    for test in tests:
        try:
            test()
        except AssertionError as exc:
            failed += 1
            print(f"FAIL {test.__name__}: {exc}")
        else:
            print(f"ok   {test.__name__}")
    print(f"\n{len(tests) - failed}/{len(tests)} passed")
    return 1 if failed else 0


if __name__ == "__main__":
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8")
        except (AttributeError, ValueError):
            pass
    raise SystemExit(main())