namespace DvPlayer.Services;

/// <summary>
/// 自定义源管理弹层「统一保存」的纯判据：保存门启停与保存动作分派。
/// 弹层是 WPF 窗口，判据单独成文件，测试工程直接链接本文件验证，
/// 不必实例化窗口。
/// </summary>
public static class CustomSourceSaveRules
{
    /// <summary>统一保存按钮点击后的动作分派。</summary>
    public enum SaveAction
    {
        /// <summary>忙：不动作（防御性判据；弹层里忙时按钮本就不可点）。</summary>
        Blocked,

        /// <summary>替换面板有已选文件：走替换流程；校验在流程内。</summary>
        Replace,

        /// <summary>显示名称为空：提示「显示名称不能为空」。</summary>
        EmptyName,

        /// <summary>来源已从设置里消失：提示「这个来源已经不存在」。</summary>
        Missing,

        /// <summary>名称 / 代理与最新配置无差异：提示「尚无改动，无需保存」。</summary>
        NoChanges,

        /// <summary>名称 / 代理有差异：写入源配置并重连生效。</summary>
        SaveFields,
    }

    /// <summary>
    /// 保存门：常亮——不在忙、来源仍在、名称非空就可点。有无改动不再控制
    /// 启停：禁用形态容易被读成坏了 / 不可点，无改动时点击给状态提示说明。
    /// </summary>
    public static bool CanClickSave(bool busy, bool currentExists, string? nameDraft) =>
        !busy && currentExists && (nameDraft ?? string.Empty).Trim().Length > 0;

    /// <summary>
    /// 保存动作分派：替换面板有已选文件时，保存先处理替换分支，不进名称 /
    /// 代理保存；没有替换文件时维持名称 / 代理语义，无改动给提示不静默。
    /// </summary>
    public static SaveAction DecideSaveAction(
        bool busy,
        bool hasReplaceFile,
        string? nameDraft,
        bool currentExists,
        bool fieldsChanged)
    {
        if (busy)
        {
            return SaveAction.Blocked;
        }

        // 保存纳入替换：选了替换文件就先把替换走完（文件不存在、无法暂存等
        // 失败形态由替换流程自身给状态提示），不静默分流到名称 / 代理保存。
        if (hasReplaceFile)
        {
            return SaveAction.Replace;
        }

        if ((nameDraft ?? string.Empty).Trim().Length == 0)
        {
            return SaveAction.EmptyName;
        }

        if (!currentExists)
        {
            return SaveAction.Missing;
        }

        return fieldsChanged ? SaveAction.SaveFields : SaveAction.NoChanges;
    }
}