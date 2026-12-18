#!/usr/bin/env python3
"""Validate a private site mapping and overlay only permitted fields onto the Building 4 seed."""
import argparse
import json
import os
from pathlib import Path
import re
import sys
import tempfile

ANDROID = Path(__file__).resolve().parent
REPO = ANDROID.parent
SEED = REPO / "seed" / "building4-catalog.json"
CODE = re.compile(r"[A-Za-z0-9_./:-]{1,64}")
IDENTIFIER = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,127}")


def check(valid, message):
    if not valid:
        raise ValueError(message)


def unique(pairs):
    result = {}
    for key, value in pairs:
        check(key not in result, "JSON 属性重复")
        result[key] = value
    return result


def clean_text(value):
    return isinstance(value, str) and 0 < len(value) <= 200 and value.strip() == value and value.isprintable()


def sample(seed):
    owner = {aid: t["id"] for t in seed["templates"] for aid in t["assetIds"]}
    return {
        "demo": True,
        "assets": [
            {"id": a["id"], "templateId": owner[a["id"]], "name": a["name"],
             "code": f"SAMPLE-{i:03}", "location": f"演示区域 {i:03}"}
            for i, a in enumerate(seed["assets"], 1)
        ],
        "assignees": [{"id": "demo-1", "name": "演示巡检员 1"}, {"id": "demo-2", "name": "演示巡检员 2"}],
    }


def overlay(seed, data):
    check(isinstance(data, dict) and set(data) == {"demo", "assets", "assignees"}, "台账仅接受 demo、assets、assignees")
    check(isinstance(data["demo"], bool), "demo 须为布尔值")
    check(isinstance(data["assets"], list) and len(data["assets"]) == len(seed["assets"]), "设备行数错误，有缺项或多余项")
    owner = {aid: t["id"] for t in seed["templates"] for aid in t["assetIds"]}
    rows, codes = {}, {a["code"].casefold() for a in seed["assets"]}
    for index, row in enumerate(data["assets"], 1):
        prefix = f"设备第 {index} 行"
        check(isinstance(row, dict) and set(row) == {"id", "templateId", "name", "code", "location"}, prefix + " 字段缺失或多余")
        check(all(clean_text(v) for v in row.values()), prefix + " 字段为空、过长或类型错误")
        check(row["id"] not in rows and owner.get(row["id"]) == row["templateId"], prefix + " ID 重复、未知或错绑模板")
        code = row["code"]
        check(CODE.fullmatch(code) and code.casefold() not in codes, prefix + " 资产码不支持、重复或沿用演示编号")
        if not data["demo"]:
            check(not code.upper().startswith("SAMPLE-") and "演示" not in row["location"], prefix + " 仍使用样例内容")
        rows[row["id"]] = row
        codes.add(code.casefold())
    for item in seed["assets"]:
        row = rows[item["id"]]
        check(row["name"] == item["name"], "资产名称与 ID 不一致，请核对设备映射")
        item.update(code=row["code"], location=row["location"])
    people = data["assignees"]
    check(isinstance(people, list) and people, "缺少执行人员")
    ids = set()
    for index, person in enumerate(people, 1):
        prefix = f"人员第 {index} 行"
        check(isinstance(person, dict) and set(person) == {"id", "name"} and all(clean_text(v) for v in person.values()),
              prefix + " 字段不完整")
        check(IDENTIFIER.fullmatch(person["id"]) and person["id"].casefold() not in ids, prefix + " 人员编号重复或无效")
        check(data["demo"] or "演示" not in person["name"], prefix + " 仍使用样例人员")
        ids.add(person["id"].casefold())
    seed.update(assignees=people, demo=data["demo"])
    if not data["demo"]:
        for template in seed["templates"]:
            template["steps"][0]["instruction"] = "核对现场设备、位置、巡检日期与时段，手工输入实测资产码。"
    return seed


def private_write(path, data):
    resolved = path.resolve()
    allowed = (ANDROID / ".private", ANDROID / "protocol/build/generated/inspectionAssets")
    check(REPO not in resolved.parents or any(folder in resolved.parents for folder in allowed),
          "仅可写入仓库外或专用私有目录")
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile("w", dir=path.parent, encoding="utf-8", delete=False) as stream:
        temp = Path(stream.name)
        try:
            json.dump(data, stream, ensure_ascii=False, indent=2)
            stream.write("\n")
            stream.flush()
            os.fsync(stream.fileno())
            os.replace(temp, path)
        finally:
            if temp.exists():
                temp.unlink()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--sample", type=Path, help="生成完整合成示例，不覆盖已有文件")
    source.add_argument("--mapping", type=Path, help="原始现场映射路径")
    parser.add_argument("--output", type=Path, help="校验后保存构建用目录，省略时仅校验")
    args = parser.parse_args()
    seed = json.loads(SEED.read_text(encoding="utf-8"))
    if args.sample:
        check(not args.sample.exists() and args.output is None, "样例路径已存在或参数冲突")
        private_write(args.sample, sample(seed))
        return
    check(args.mapping.stat().st_size <= 2 * 1024 * 1024, "台账超过 2 MiB")
    data = json.loads(args.mapping.read_text(encoding="utf-8"), object_pairs_hook=unique)
    result = overlay(seed, data)
    if args.output:
        check(args.output.resolve() != args.mapping.resolve(), "不能覆盖输入台账")
        private_write(args.output, result)
    print("演示映射校验通过" if result["demo"] else "现场映射结构校验通过，请另行人工核实实物和人员")


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, RecursionError) as exc:
        print(str(exc) if type(exc) is ValueError else "台账读写或解析失败", file=sys.stderr)
        sys.exit(1)
