using System.Linq;
using DvPlayer.Services;
using Xunit;

namespace DvPlayer.UpdateTests;

/// <summary>
/// 更新对话框里的说明排版：Release 正文是 markdown，对话框只做轻量解析
/// （分组标题 / 列表项 / 去掉重复的「更新内容」标题），与 Android 同口径。
/// </summary>
public class UpdateNotesTests
{
    [Fact]
    public void StripsMarkdownAndKeepsHeadings()
    {
        var raw = """
            ## 更新内容

            ### 播放

            - 播放页弹出层玻璃化
            - 音轨 / 字幕按轨道表补语言

            ### 界面

            - 修 SDR 整体偏亮

            ---

            感谢使用
            """;

        var lines = UpdateNotes.Parse(raw);
        Assert.Equal(
            new[]
            {
                ("播放", true),
                ("播放页弹出层玻璃化", false),
                ("音轨 / 字幕按轨道表补语言", false),
                ("界面", true),
                ("修 SDR 整体偏亮", false),
                ("感谢使用", false),
            },
            lines.Select(line => (line.Text, line.Heading)).ToArray());
    }

    [Fact]
    public void IndentedSoftLineJoinsPreviousItem()
    {
        var raw = """
            - 播放：mpv 内核硬解，HDR / Dolby Vision 按设备能力路由；手势调进度与音量，
              双击暂停，长按 2 倍速；音轨 / 字幕 / 选集 / 定时关闭面板
            - 观看记录与续播：进度回写服务器
            """;

        var lines = UpdateNotes.Parse(raw);
        Assert.Equal(2, lines.Count);
        Assert.Equal(
            "播放：mpv 内核硬解，HDR / Dolby Vision 按设备能力路由；手势调进度与音量，双击暂停，长按 2 倍速；音轨 / 字幕 / 选集 / 定时关闭面板",
            lines[0].Text);
        Assert.Equal("观看记录与续播：进度回写服务器", lines[1].Text);
    }

    [Fact]
    public void SoftLineJoinOnlyAddsSpaceBetweenAsciiWords()
    {
        var raw = """
            - 显示给用
              户
            - uses the
              player
            """;

        var lines = UpdateNotes.Parse(raw);
        Assert.Equal("显示给用户", lines[0].Text);
        Assert.Equal("uses the player", lines[1].Text);
    }

    [Fact]
    public void DoesNotSwallowFirstLineWithoutTitle()
    {
        var lines = UpdateNotes.Parse("- 只修了一个问题");
        var line = Assert.Single(lines);
        Assert.Equal("只修了一个问题", line.Text);
        Assert.False(line.Heading);
    }

    [Fact]
    public void LimitsLineCount()
    {
        var raw = string.Join("\n", Enumerable.Range(1, 60).Select(i => $"- 第 {i} 行"));
        Assert.Equal(40, UpdateNotes.Parse(raw).Count);
        Assert.Equal(8, UpdateNotes.Parse(raw, maxLines: 8).Count);
    }

    [Fact]
    public void EmptyBodyProducesNoLines()
    {
        Assert.Empty(UpdateNotes.Parse(""));
        Assert.Empty(UpdateNotes.Parse("\n\n---\n\n"));
        Assert.Empty(UpdateNotes.Parse(null));
    }
}
