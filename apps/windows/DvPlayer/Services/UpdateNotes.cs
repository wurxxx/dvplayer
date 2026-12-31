namespace DvPlayer.Services;

/// <summary>更新弹窗里的一行说明：正文，或 Release 正文里的分组标题。</summary>
public readonly record struct UpdateNoteLine(string Text, bool Heading);

/// <summary>
/// GitHub Release 正文 → 更新弹窗里的行（与 Android <c>notesLines</c> 同口径）。
///
/// 去掉 <c>#</c> 标题符号和 <c>- </c> / <c>* </c> 列表符号；正文第一行总标题
/// 「更新内容」在弹窗里是重复信息，直接丢掉；空行与 <c>---</c> 不占位置。
/// markdown 的软换行（缩进续行、不以列表符开头）并回上一条，避免被拆成
/// 另一个圆点条目。最多保留 <paramref name="maxLines"/> 行。
/// </summary>
public static class UpdateNotes
{
    public static IReadOnlyList<UpdateNoteLine> Parse(string? raw, int maxLines = 40)
    {
        var result = new List<UpdateNoteLine>();
        if (string.IsNullOrWhiteSpace(raw) || maxLines <= 0)
        {
            return result;
        }

        var normalized = raw.Replace("\r\n", "\n").Replace('\r', '\n');
        foreach (var rawLine in normalized.Split('\n'))
        {
            var line = rawLine.Trim();
            if (line.Length == 0 || line == "---")
            {
                continue;
            }

            if (line.StartsWith('#'))
            {
                var heading = line.TrimStart('#').Trim();
                if (heading.Length > 0)
                {
                    result.Add(new UpdateNoteLine(heading, Heading: true));
                }
                continue;
            }

            var isItem = line.StartsWith("- ", StringComparison.Ordinal)
                         || line.StartsWith("* ", StringComparison.Ordinal);
            var text = isItem ? line[2..].Trim() : line;
            if (text.Length == 0)
            {
                continue;
            }

            // 缩进的续行（markdown 软换行）并回上一条；不缩进的独立段落另起一行。
            var indented = rawLine.Length > 0 && char.IsWhiteSpace(rawLine[0]);
            if (indented && !isItem && result.Count > 0 && !result[^1].Heading)
            {
                var last = result[^1];
                result[^1] = last with { Text = JoinSoftLine(last.Text, text) };
            }
            else
            {
                result.Add(new UpdateNoteLine(text, Heading: false));
            }
        }

        var start = result.Count > 0 && result[0].Heading && result[0].Text == "更新内容"
            ? 1
            : 0;
        var take = Math.Min(result.Count - start, maxLines);
        return take <= 0 ? new List<UpdateNoteLine>() : result.GetRange(start, take);
    }

    /// <summary>
    /// 软换行拼接：只在两侧都是 ASCII 字母 / 数字时补一个空格。
    /// 中文断行直接接上，避免在中文标点后多出空格。
    /// </summary>
    private static string JoinSoftLine(string left, string right)
    {
        static bool Chatty(char? ch) =>
            ch is { } c && c < 128 && char.IsLetterOrDigit(c);
        return Chatty(left.Length > 0 ? left[^1] : null)
               && Chatty(right.Length > 0 ? right[0] : null)
            ? left + " " + right
            : left + right;
    }
}
