"""Inspect or edit the highest render-resolution grade in an exported AndroidPerf.json."""

import argparse
import json
import struct
from pathlib import Path


def resolution_tables(config):
    try:
        options = config["perfOptions"]["numberArrayItems"]["renderResolution"]["itemOptionMap"]
    except (KeyError, TypeError) as exc:
        raise ValueError("找不到 AndroidPerf 的 renderResolution 表") from exc
    if not isinstance(options, dict) or not options:
        raise ValueError("分辨率表为空")
    tables = {}
    for name, profile in options.items():
        grades = profile.get("itemOptionArray") if isinstance(profile, dict) else None
        if not isinstance(grades, list) or not grades:
            raise ValueError(f"{name} 没有可修改的档位")
        top = grades[-1]
        if (not isinstance(top, list) or len(top) != 4 or
                not all(type(n) in (int, float) and n > 0 for n in top)):
            raise ValueError(f"{name} 的最高档缺少两组有效宽高")
        tables[name] = grades
    return tables


ROW_HEADER = bytes.fromhex("9d af 00 81")
FLOAT_BIAS = 0x4a596539
ANDROID_73_PROFILES = (
    "default", "ResolutionLowMemAndroid_Andreo", "ResolutionLowMemAndroid_Mali",
    "ResolutionLowMemAndroid", "Resolution Adreno Middle", "Resolution Mali Middle",
    "Resolution Adreno High", "Resolution Mali High", "Resolution Mali VeryHigh",
)


def pack_pixels(values):
    words = (struct.unpack("<I", struct.pack("<f", value))[0] for value in values)
    return struct.pack("<4I", *((word + FLOAT_BIAS) & 0xffffffff for word in words))


def unpack_pixels(data):
    words = struct.unpack("<4I", data)
    return struct.unpack("<4f", struct.pack("<4I", *((word - FLOAT_BIAS) & 0xffffffff for word in words)))


def entry_top_rows(data, tables):
    """Locate the nine 7.3 Android tables by their unmodified lower grades."""
    if set(tables) != set(ANDROID_73_PROFILES):
        raise ValueError("参考 JSON 的设备组与 7.3 Android 不一致")
    expected = [(name, tables[name]) for name in ANDROID_73_PROFILES]
    if [len(rows) for _, rows in expected] != [5, 4, 4, 4, 5, 5, 5, 5, 5]:
        raise ValueError("参考 JSON 与 7.3 Android 分辨率表结构不匹配")
    prefix = b"".join(ROW_HEADER + pack_pixels(row) for row in expected[0][1][:3])
    starts = []
    offset = data.find(prefix)
    while offset != -1:
        starts.append(offset)
        offset = data.find(prefix, offset + len(prefix))
    # An exported entry has one set, the decoded 7.3 resource block has two.
    if len(starts) not in (len(expected), 2 * len(expected)):
        raise ValueError("二进制条目未找到完整的九组 Android 分辨率表")
    positions = {name: [] for name in tables}
    for i, start in enumerate(starts):
        name, rows = expected[i % len(expected)]
        lower = b"".join(ROW_HEADER + pack_pixels(row) for row in rows[:-1])
        top = start + len(lower)
        if (data[start:top] != lower or data[top:top + 4] != ROW_HEADER
                or len(data) < top + 20 or data[top + 20:top + 24] == ROW_HEADER):
            raise ValueError(f"{name} 的行数或低档数据与参考 JSON 不一致")
        pixels = unpack_pixels(data[top + 4:top + 20])
        if pixels[:2] != pixels[2:] or not all(1 <= v <= 2**24 and v.is_integer() for v in pixels):
            raise ValueError(f"{name} 的最高档不是两组相同的有效像素宽高")
        if positions[name]:
            previous = positions[name][0]
            if unpack_pixels(data[previous:previous + 16]) != pixels:
                raise ValueError(f"{name} 的两份最高档像素宽高不一致")
        positions[name].append(top + 4)
    return positions


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest="action", required=True)
    show = actions.add_parser("show", help="显示各设备表当前最高档")
    show.add_argument("source", type=Path)
    edit = actions.add_parser("set", help="将指定的像素尺寸写入新的配置副本")
    edit.add_argument("source", type=Path)
    edit.add_argument("width", type=int)
    edit.add_argument("height", type=int)
    edit.add_argument("output", type=Path)
    for action in (show, edit):
        action.add_argument("--entry", type=Path, help="读写从 7.3 Android 客户端导出的 AndroidPerf 二进制条目，source 提供同版本 JSON")
    args = parser.parse_args()
    try:
        config = json.loads(args.source.read_text(encoding="utf-8"))
        tables = resolution_tables(config)
        if args.entry:
            entry = bytearray(args.entry.read_bytes())
            positions = entry_top_rows(entry, tables)
            for name, offsets in positions.items():
                offset = offsets[0]
                tables[name][-1] = unpack_pixels(entry[offset:offset + 16])
        if args.action == "set":
            if args.width <= 0 or args.height <= 0:
                raise ValueError("宽和高必须为正整数")
            if args.entry and max(args.width, args.height) > 2**24:
                raise ValueError("宽高超出单精度浮点数可逐像素表示的范围")
            for grades in tables.values():
                grades[-1] = [args.width, args.height, args.width, args.height]
            if args.entry:
                for name, offsets in positions.items():
                    for offset in offsets:
                        entry[offset:offset + 16] = pack_pixels(tables[name][-1])
                with args.output.open("xb") as output:
                    output.write(entry)
            else:
                content = json.dumps(config, indent=2, ensure_ascii=False) + "\n"
                with args.output.open("x", encoding="utf-8") as output:
                    output.write(content)
        for name, grades in tables.items():
            w, h, w2, h2 = grades[-1]
            print(f"{name} ({len(grades)} 档)  {w:g} × {h:g} / {w2:g} × {h2:g}")
    except (ValueError, OSError) as exc:
        parser.exit(1, f"{exc}\n")


if __name__ == "__main__":
    main()
