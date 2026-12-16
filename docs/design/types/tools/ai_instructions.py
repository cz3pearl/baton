#!/usr/bin/env python3
"""生成或核对给外部模型用的说明文字（设计阶段的核对工具，不是产品代码）。

说明文字由两部分组成：
  1. 手写部分：只写讨论流程与 JSON 输出约定，不复述任何 S 规则或 V 规则；
  2. 原文摘录：按章节标题从《元逻辑》和《交换格式 baton-types/2》原样截取：
     - 《元逻辑》一、5 字面量；
     - 《元逻辑》三、1 总览（含其后的写法表）；
     - 《元逻辑》四、1 机械规则（S1–S20，含 S12 的表）；
     - 《交换格式 baton-types/2》第四节（类型条目）、第五节（写法细则）。

用法：
  写入：
    python3 docs/design/types/tools/ai_instructions.py docs/meta-logic-v9.16.md docs/design/exchange-format.md \
      --write docs/design/types/ai-instructions.txt
  核对：
    python3 docs/design/types/tools/ai_instructions.py docs/meta-logic-v9.16.md docs/design/exchange-format.md \
      --check docs/design/types/ai-instructions.txt
"""
import os
import re
import sys

sys.dont_write_bytecode = True

HANDWRITTEN = """\
你将看到一份 Baton 类型库的“设计包”（格式为 baton-types/2），以及一组仅供查阅的外部已定稿类型参考。我会和你讨论如何审视、修改、新增或删除这个设计里的类型草稿。在我明确说“输出 JSON”之前，请先用文字和我讨论；我说“输出 JSON”时，再严格按下面的约定和摘录的规范原文输出。

## 流程与输出约定

1. **输出完整的设计包**：一个设计包代表该设计内的全部草稿。输出时必须包含本设计要保留的全部类型——没有改动的类型也要原样输出；漏写的类型在导入时会被删除。新增类型就在 `types` 中增加条目；删除类型就从 `types` 中去掉该条目。
2. **外层固定字段不改**：`format`、`language_version`、`package` 保持原值不改。
3. **`design.name` 的含义**：保持原名导入会替换该设计的内容；改成别的名字会导入成一个新设计（除非我明确要求另建设计，否则不要改 `design.name`）。新设计的名称不能以“级联：”开头。`design.description` 为可选的设计说明，省略不写即清除说明。
4. **外部参考只读、不要输出**：后面附带的“外部已定稿类型参考”仅供只读查阅，不要把它们放进输出的 `types` 中。引用设计外的类型时，一律写参考里给出的版本号。要引用参考里没有的外部类型时，先问我它的全名和最新版本号，不要猜。
5. **如何把参考里的类型纳入本设计修改**：只有在我明确要求修改参考里的某个外部类型时，才把它放进输出的 `types` 中，此时它的 `identifier` 不带版本号，包内各处对它的引用也必须一并改为不带版本号的写法。
6. **JSON 写法以交换格式摘录为准**：包内各层对象的键名与写法一律以下方《交换格式 baton-types/2》第四、五节摘录为准（例如字段校验一律展开写完整表达式，不用句法总览里的简写；没有值的键不写）。
7. **只输出一个代码块**：只输出一个 `json` 代码块（```` ```json ... ``` ````），使用 2 个空格缩进，JSON 内不要加任何注释。
8. **报错修正闭环**：导入检查不通过时，我会把系统报出的问题清单贴回给你；请据此修正后，重新输出完整的设计包。"""


def extract_section(doc_text, parent_heading, section_heading, stop_pattern):
    """在 parent_heading 之后定位 section_heading，连同该小节标题原样截取到下一个同级/上级标题或分隔线之前。"""
    m_parent = re.search(rf"^{re.escape(parent_heading)}[ \t]*$", doc_text, re.M)
    if not m_parent:
        raise ValueError(f"未找到父章节标题: {parent_heading}")
    p_idx = m_parent.start()
    m_start = re.search(rf"^{re.escape(section_heading)}[ \t]*$", doc_text[p_idx:], re.M)
    if not m_start:
        raise ValueError(f"在 {parent_heading} 下未找到目标标题: {section_heading}")
    start = p_idx + m_start.start()
    after_title = p_idx + m_start.end()
    m_end = re.search(stop_pattern, doc_text[after_title:], re.M)
    end = after_title + m_end.start() if m_end else len(doc_text)
    excerpt = doc_text[start:end].strip()
    if not excerpt:
        raise ValueError(f"截取内容为空: {section_heading}")
    return excerpt


def build_instructions(spec_text, exchange_text):
    lit_sec = extract_section(
        spec_text,
        "## 一、词法与命名",
        "### 5. 字面量",
        r"^(?:---\s*$|#{1,3}\s)",
    )
    syntax_sec = extract_section(
        spec_text,
        "## 三、句法",
        "### 1. 总览",
        r"^(?:---\s*$|#{1,3}\s)",
    )
    rules_sec = extract_section(
        spec_text,
        "## 四、静态语义（定义时检查）",
        "### 1. 机械规则（全部由系统检查）",
        r"^(?:---\s*$|#{1,3}\s)",
    )
    ex_sec4 = extract_section(
        exchange_text,
        "## 四、类型条目",
        "## 四、类型条目",
        r"^(?:---\s*$|#{1,2}\s)",
    )
    ex_sec5 = extract_section(
        exchange_text,
        "## 五、写法细则",
        "## 五、写法细则",
        r"^(?:---\s*$|#{1,2}\s)",
    )

    parts = [
        HANDWRITTEN,
        "---",
        "# 规范原文摘录：《元逻辑》",
        "## 一、词法与命名\n\n" + lit_sec,
        "## 三、句法\n\n" + syntax_sec,
        "## 四、静态语义（定义时检查）\n\n" + rules_sec,
        "---",
        "# 规范原文摘录：《交换格式 baton-types/2》",
        ex_sec4,
        ex_sec5,
    ]
    return "\n\n".join(parts) + "\n", (lit_sec, syntax_sec, rules_sec, ex_sec4, ex_sec5)


def main():
    args = sys.argv[1:]
    if len(args) != 4 or args[2] not in ("--write", "--check"):
        sys.stderr.write(
            "用法: python3 ai_instructions.py <规范.md> <交换格式.md> (--write | --check) <ai-instructions.txt>\n"
        )
        sys.exit(2)

    spec_path, exchange_path, mode, target_path = args
    with open(spec_path, encoding="utf-8") as fh:
        spec_text = fh.read()
    with open(exchange_path, encoding="utf-8") as fh:
        exchange_text = fh.read()

    expected, excerpts = build_instructions(spec_text, exchange_text)

    if mode == "--write":
        os.makedirs(os.path.dirname(os.path.abspath(target_path)), exist_ok=True)
        with open(target_path, "w", encoding="utf-8", newline="\n") as fh:
            fh.write(expected)
        print(f"已写入 {target_path}（{len(expected.encode('utf-8'))} 字节，5 段原文摘录）")
        return

    if not os.path.isfile(target_path):
        sys.stderr.write(f"找不到说明文字文件: {target_path}\n")
        sys.exit(1)
    with open(target_path, encoding="utf-8") as fh:
        actual = fh.read()

    for idx, raw_sec in enumerate(excerpts, 1):
        if raw_sec not in actual:
            sys.stderr.write(f"第 {idx} 段原文摘录与源文件不一致，请用 --write 重新生成: {target_path}\n")
            sys.exit(1)

    if actual != expected:
        sys.stderr.write(f"说明文字与当前生成结果不一致，请用 --write 重新生成: {target_path}\n")
        sys.exit(1)

    print("说明文字核对通过（手写约定与 5 段源文件原文摘录逐字一致）")


if __name__ == "__main__":
    main()
