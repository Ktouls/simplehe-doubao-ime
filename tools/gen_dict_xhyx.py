#!/usr/bin/env python3
"""从「小鹤音形for手机搜狗百度自定义方案.txt」(UTF-16LE, 词<TAB>码) 生成挂载词库。

xhyx 分支专用：词库直接来自官方 flypy.cc 的完整版手机自定义方案文本码表，
而不是 rime 上游 yaml。行为沿用 main 完整版（全塞、简单鹤置顶、豆包顺延）。

规则：
1. 严格按 txt 的文件行序累积 -> 保「首选/次选/填空码/表外字/符号/一简次选/随心」优先级；
2. 同 (编码) 下按首次出现顺序收集候选词，同 (编码,词) 去重；
3. 只保留纯小写 1~4 码（与音形主码一致）；
4. 输出 UTF-8，制表符分隔，每行 `编码<TAB>词 词 词`，无 BOM，编码升序。
"""
import os
import re
import sys

SRC = sys.argv[1] if len(sys.argv) > 1 else \
    "/storage/emulated/0/Download/小鹤音形for手机搜狗百度自定义方案.txt"
OUT = sys.argv[2] if len(sys.argv) > 2 else "assets/jdh_dict_multi.txt"

CODE_RE = re.compile(r"^[a-z]{1,4}$")


def main():
    table = {}
    order = []
    total = 0
    skip = 0
    with open(SRC, encoding="utf-16") as fh:
        for raw in fh:
            line = raw.rstrip("\r\n")
            if not line or line.startswith("#"):
                continue
            if "\t" not in line:
                skip += 1
                continue
            word, code = line.split("\t", 1)
            word = word.strip()
            code = code.strip()
            if not word or " " in word or not CODE_RE.fullmatch(code):
                skip += 1
                continue
            total += 1
            bucket = table.get(code)
            if bucket is None:
                bucket = []
                table[code] = bucket
                order.append(code)
            if word in bucket:
                continue
            bucket.append(word)

    with open(OUT, "w", encoding="utf-8", newline="\n") as fh:
        for code in sorted(order):
            fh.write(code + "\t" + " ".join(table[code]) + "\n")

    lens = {}
    for code in table:
        lens[len(code)] = lens.get(len(code), 0) + 1
    print("读入有效行", total, "跳过", skip)
    print("编码数", len(table), "候选项", sum(len(v) for v in table.values()))
    print("码长分布", dict(sorted(lens.items())))
    print("写出", OUT, os.path.getsize(OUT), "bytes")


if __name__ == "__main__":
    main()
