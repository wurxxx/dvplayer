using System.Globalization;
using System.Text;
using System.Text.Json;
using DvPlayer.Services;
using Xunit;

namespace DvPlayer.HomeLibraryTests;

/// <summary>
/// 首页媒体库的排序 / 别名 / 可见性规则。
/// 与 Android `HomeLibraryConfigTest` / `HomeLibraryStoreTest`、macOS
/// `HomeLibrariesTests` 对齐：三端各一份纯函数，这里把同一批边界钉住。
/// </summary>
public class HomeLibraryConfigTests
{
    private static MediaLibraryDto Lib(string id, string? title = null, string sourceId = "src") =>
        new(id, title ?? id, sourceId, null, "movie");

    private static List<ResolvedHomeLibrary> Resolve(
        IReadOnlyList<MediaLibraryDto> libs,
        IEnumerable<HomeLibraryEntry>? entries) =>
        HomeLibraryConfig.Resolve(libs, entries);

    [Theory]
    [InlineData(null, "")]
    [InlineData(-1, "")]
    [InlineData(0, "0")]
    [InlineData(125, "125")]
    public void CountHidesUnknownButShowsEmptyLibraries(int? count, string expected)
    {
        Assert.Equal(expected, HomeLibraryConfig.CountLabel(count));
    }

    [Fact]
    public void DefaultOrderAndVisible()
    {
        var libs = new[] { Lib("a", "电影"), Lib("b", "国产动漫") };
        var resolved = Resolve(libs, null);
        Assert.Equal(new[] { "a", "b" }, resolved.Select(r => r.Library.Id));
        Assert.Equal(new[] { MediaText.Clean("电影"), MediaText.Clean("国产动漫") },
            resolved.Select(r => r.Title));
        Assert.All(resolved, r => Assert.False(r.Hidden));
    }

    [Fact]
    public void ConfiguredOrderWinsAndAliasSkipsCleaning()
    {
        var libs = new[] { Lib("a", "电影"), Lib("b", "国产动漫") };
        var resolved = Resolve(libs, new[]
        {
            new HomeLibraryEntry { Id = "b", Alias = "番剧" },
            new HomeLibraryEntry { Id = "a" },
        });
        Assert.Equal(new[] { "b", "a" }, resolved.Select(r => r.Library.Id));
        Assert.Equal(new[] { "番剧", MediaText.Clean("电影") }, resolved.Select(r => r.Title));
    }

    [Fact]
    public void NewLibrariesAppendAtEndAndDefaultVisible()
    {
        var libs = new[] { Lib("a"), Lib("b"), Lib("c") };
        var resolved = Resolve(libs, new[] { new HomeLibraryEntry { Id = "b", Hidden = true } });
        Assert.Equal(new[] { "b", "a", "c" }, resolved.Select(r => r.Library.Id));
        Assert.True(resolved.First(r => r.Library.Id == "b").Hidden);
        Assert.False(resolved.First(r => r.Library.Id == "c").Hidden);
    }

    [Fact]
    public void RemovedAndDuplicatedEntriesIgnored()
    {
        var libs = new[] { Lib("a") };
        var resolved = Resolve(libs, new[]
        {
            new HomeLibraryEntry { Id = "gone", Alias = "旧库" },
            new HomeLibraryEntry { Id = "a", Alias = "第一" },
            new HomeLibraryEntry { Id = "a", Alias = "第二" },
        });
        Assert.Equal(new[] { "a" }, resolved.Select(r => r.Library.Id));
        Assert.Equal(new[] { "第一" }, resolved.Select(r => r.Title));
    }

    [Fact]
    public void DuplicatedLibraryIdsKeepFirstWithoutThrowing()
    {
        // 服务器返回的库列表可能带重复 id：ToDictionary 会抛异常崩掉应用，
        // 对齐 macOS first-wins——保留第一条、不抛、结果不重复。
        var libs = new[] { Lib("a", "第一个"), Lib("a", "第二个") };
        var resolved = Resolve(libs, new[] { new HomeLibraryEntry { Id = "a" } });
        Assert.Equal(1, resolved.Count);
        var single = resolved.Single();
        Assert.Equal("第一个", single.Library.Title);
        Assert.Equal(MediaText.Clean("第一个"), single.Title);
    }

    [Fact]
    public void AliasTrimmedAndLengthCappedByGraphemes()
    {
        var libs = new[] { Lib("a") };
        var longAlias = new string('字', HomeLibraryConfig.MaxAlias + 8);
        var resolved = Resolve(libs, new[] { new HomeLibraryEntry { Id = "a", Alias = $"  {longAlias}  " } });
        Assert.Equal(HomeLibraryConfig.MaxAlias, resolved.Single().Title.GraphemeCount());
        Assert.False(resolved.Single().Title.StartsWith(' '));
    }

    [Fact]
    public void BlankAliasFallsBackToCleanedTitle()
    {
        var libs = new[] { Lib("a", "Movie.2024.1080p") };
        var resolved = Resolve(libs, new[] { new HomeLibraryEntry { Id = "a", Alias = "   " } });
        Assert.Equal(MediaText.Clean("Movie.2024.1080p"), resolved.Single().Title);
    }

    [Fact]
    public void EmptyLibrariesResolveEmpty()
    {
        Assert.Empty(Resolve(Array.Empty<MediaLibraryDto>(),
            new[] { new HomeLibraryEntry { Id = "a" } }));
    }

    // —— S5：截断按字素簇，不切代理对（三端同口径）——

    [Fact]
    public void TruncationKeepsSurrogatePairsIntact()
    {
        var libs = new[] { Lib("a") };

        string Alias(string value) => Resolve(libs,
            new[] { new HomeLibraryEntry { Id = "a", Alias = value } }).Single().Title;

        // emoji（增补平面，UTF-16 代理对）：直接切码元会切出半个代理对，
        // 按字素簇截应该正好是 24 个完整 emoji。
        Assert.Equal(Repeat("🎬", HomeLibraryConfig.MaxAlias), Alias(Repeat("🎬", 30)));
        Assert.Equal(HomeLibraryConfig.MaxAlias,
            Alias(Repeat("🎬", 30)).GraphemeCount());

        // 旗帜 = 两个区域指示符码位一个字形簇。
        var flag = Alias(Repeat("🇨🇳", 30));
        Assert.Equal(Repeat("🇨🇳", HomeLibraryConfig.MaxAlias), flag);
        Assert.Equal(HomeLibraryConfig.MaxAlias, flag.GraphemeCount());

        // 组合字符：基字 + 音标不能被拆开。
        Assert.Equal(Repeat("e\u0301", HomeLibraryConfig.MaxAlias), Alias(Repeat("e\u0301", 30)));

        // 混合串：截断边界完整。
        Assert.Equal("电影" + Repeat("🍿", 20) + "ab", Alias("电影" + Repeat("🍿", 20) + "abc"));
    }

    private static string Repeat(string value, int count)
    {
        var builder = new StringBuilder();
        for (var i = 0; i < count; i++) builder.Append(value);
        return builder.ToString();
    }
}

/// <summary>首页栏目显式 list/item 与旧版回退分派。</summary>
public class HomeSectionMoreResolverTests
{
    private static HomeSectionDto Section(string? moreId, string? moreTarget) =>
        new("section", "Section title", "custom", moreId, new List<MediaItemDto>(), moreTarget);

    private static MediaLibraryDto Library(string id) =>
        new(id, "Real library", "src", null, "movie");

    private static ResolvedHomeLibrary Resolved(MediaLibraryDto library, bool hidden = false) =>
        new(library, library.Title, hidden);

    [Fact]
    public void MissingMoreTargetDeserializesAsNull()
    {
        const string json = """
            {"id":"section","title":"Section","kind":"custom","moreId":"src:item","items":[]}
            """;
        var section = JsonSerializer.Deserialize<HomeSectionDto>(json,
            new JsonSerializerOptions { PropertyNameCaseInsensitive = true });

        Assert.NotNull(section);
        Assert.Null(section!.MoreTarget);
    }

    [Fact]
    public void ExplicitListOpensVirtualGridWithSectionContext()
    {
        var decision = HomeSectionMoreResolver.Resolve(
            Section("src:virtual", "list"), "src",
            Array.Empty<MediaLibraryDto>(), Array.Empty<ResolvedHomeLibrary>());

        Assert.NotNull(decision);
        Assert.Equal(HomeSectionMoreKind.List, decision!.Kind);
        Assert.Equal("src:virtual", decision!.Id);
        Assert.Equal("Section title", decision!.Title);
        Assert.Equal("src", decision!.SourceId);
    }

    [Fact]
    public void ExplicitItemAndLegacyFallbackOpenDetailForVirtualId()
    {
        var explicitItem = HomeSectionMoreResolver.Resolve(
            Section("src:virtual", "item"), "src",
            Array.Empty<MediaLibraryDto>(), Array.Empty<ResolvedHomeLibrary>());
        var legacy = HomeSectionMoreResolver.Resolve(
            Section("src:virtual", null), "src",
            Array.Empty<MediaLibraryDto>(), Array.Empty<ResolvedHomeLibrary>());

        Assert.Equal(HomeSectionMoreKind.Item, explicitItem!.Kind);
        Assert.Equal(HomeSectionMoreKind.Item, legacy!.Kind);
    }

    [Fact]
    public void HiddenRealLibraryBlocksBothExplicitTargets()
    {
        var library = Library("src:real");
        var resolved = Resolved(library, hidden: true);

        Assert.Null(HomeSectionMoreResolver.Resolve(
            Section(library.Id, "list"), "src", new[] { library }, new[] { resolved }));
        Assert.Null(HomeSectionMoreResolver.Resolve(
            Section(library.Id, "item"), "src", new[] { library }, new[] { resolved }));
    }

    [Fact]
    public void HiddenCategoryRealLibraryBlocksBothExplicitTargets()
    {
        var library = Library("src:real") with { Category = "hidden" };
        var resolved = Resolved(library);

        Assert.Null(HomeSectionMoreResolver.Resolve(
            Section(library.Id, "list"), "src", new[] { library }, new[] { resolved }));
        Assert.Null(HomeSectionMoreResolver.Resolve(
            Section(library.Id, "item"), "src", new[] { library }, new[] { resolved }));
    }

    [Fact]
    public void VisibleRealLibraryHonorsItemAndLegacyList()
    {
        var library = Library("src:real");
        var resolved = Resolved(library);

        var item = HomeSectionMoreResolver.Resolve(
            Section(library.Id, "item"), "src", new[] { library }, new[] { resolved });
        var legacy = HomeSectionMoreResolver.Resolve(
            Section(library.Id, null), "src", new[] { library }, new[] { resolved });

        Assert.Equal(HomeSectionMoreKind.Item, item!.Kind);
        Assert.Equal(HomeSectionMoreKind.List, legacy!.Kind);
        Assert.Equal(library.Title, legacy!.Title);
    }

    [Fact]
    public void BlankMoreIdNeverCreatesAnAction()
    {
        Assert.Null(HomeSectionMoreResolver.Resolve(
            Section(" ", "list"), "src",
            Array.Empty<MediaLibraryDto>(), Array.Empty<ResolvedHomeLibrary>()));
    }
}

/// <summary>
/// C# 要求扩展方法定义在非泛型静态类里，字素计数助手单独放这里。
/// </summary>
file static class GraphemeExtensions
{
    public static int GraphemeCount(this string value)
    {
        var info = StringInfo.GetTextElementEnumerator(value);
        var count = 0;
        while (info.MoveNext()) count++;
        return count;
    }
}
