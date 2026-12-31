import Foundation

/// 更新弹层里的一行说明：正文，或 Release 正文里的分组标题。
struct UpdateNoteLine: Equatable {
    let text: String
    let heading: Bool
}

/// GitHub Release 正文 → 更新弹层里的行（与 Android `notesLines` 同口径）。
///
/// 去掉 `#` 标题符号和 `- ` / `* ` 列表符号；正文第一行总标题「更新内容」
/// 在弹层里是重复信息，直接丢掉；空行与 `---` 不占位置。markdown 的软换行
/// （缩进续行、不以列表符开头）并回上一条，避免被拆成另一个圆点条目。
/// 最多保留 `maxLines` 行。
enum UpdateNotes {
    static func parse(_ raw: String?, maxLines: Int = 40) -> [UpdateNoteLine] {
        guard let raw, !raw.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              maxLines > 0 else { return [] }

        var result: [UpdateNoteLine] = []
        for rawLine in raw.split(omittingEmptySubsequences: false, whereSeparator: { $0.isNewline }) {
            let rawText = String(rawLine)
            let line = rawText.trimmingCharacters(in: .whitespacesAndNewlines)
            if line.isEmpty || line == "---" { continue }
            if line.hasPrefix("#") {
                let heading = String(line.drop(while: { $0 == "#" }))
                    .trimmingCharacters(in: .whitespaces)
                if !heading.isEmpty {
                    result.append(UpdateNoteLine(text: heading, heading: true))
                }
                continue
            }

            let isItem = line.hasPrefix("- ") || line.hasPrefix("* ")
            let text = (isItem ? String(line.dropFirst(2)) : line)
                .trimmingCharacters(in: .whitespaces)
            if text.isEmpty { continue }

            // 缩进的续行（markdown 软换行）并回上一条；不缩进的独立段落另起一行。
            let indented = rawText.first?.isWhitespace == true
            if indented, !isItem, let last = result.last, !last.heading {
                result[result.count - 1] = UpdateNoteLine(
                    text: joinSoftLine(last.text, text), heading: false)
            } else {
                result.append(UpdateNoteLine(text: text, heading: false))
            }
        }

        if let first = result.first, first.heading, first.text == "更新内容" {
            result.removeFirst()
        }
        return Array(result.prefix(maxLines))
    }

    /// 软换行拼接：只在两侧都是 ASCII 字母 / 数字时补一个空格。
    /// 中文断行直接接上，避免在中文标点后多出空格。
    private static func joinSoftLine(_ left: String, _ right: String) -> String {
        func chatty(_ ch: Character?) -> Bool {
            guard let ch else { return false }
            return ch.isASCII && (ch.isLetter || ch.isNumber)
        }
        if chatty(left.last), chatty(right.first) {
            return left + " " + right
        }
        return left + right
    }
}
