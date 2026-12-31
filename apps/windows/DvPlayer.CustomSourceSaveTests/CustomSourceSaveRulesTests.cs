using DvPlayer.Services;
using Xunit;

namespace DvPlayer.CustomSourceSaveTests;

/// <summary>
/// 自定义源管理弹层「统一保存」判据：保存纳入替换、保存门常亮与无改动提示。
/// </summary>
public class CustomSourceSaveRulesTests
{
    // —— 保存纳入替换：有已选文件点保存 ——

    [Fact]
    public void ReplaceFileSelected_SaveRunsReplacementInsteadOfFieldSave()
    {
        // 替换面板有已选文件：保存走替换分支，不进名称 / 代理保存——
        // 即使名称 / 代理无改动（「替换文件后点保存提示无改动」的形态）。
        Assert.Equal(
            CustomSourceSaveRules.SaveAction.Replace,
            CustomSourceSaveRules.DecideSaveAction(
                busy: false, hasReplaceFile: true, nameDraft: "原名称",
                currentExists: true, fieldsChanged: false));
    }

    [Fact]
    public void ReplaceFileSelected_EvenWithEmptyNameOrMissingSource_GoesReplacement()
    {
        // 替换分支排在名称 / 来源守卫之前：选了文件就先把替换处理完。
        Assert.Equal(
            CustomSourceSaveRules.SaveAction.Replace,
            CustomSourceSaveRules.DecideSaveAction(
                busy: false, hasReplaceFile: true, nameDraft: "   ",
                currentExists: false, fieldsChanged: false));
    }

    // —— 无文件点保存：名称 / 代理语义 ——

    [Fact]
    public void NoReplaceFile_WithFieldChanges_SavesFields()
    {
        Assert.Equal(
            CustomSourceSaveRules.SaveAction.SaveFields,
            CustomSourceSaveRules.DecideSaveAction(
                busy: false, hasReplaceFile: false, nameDraft: "新名称",
                currentExists: true, fieldsChanged: true));
    }

    [Fact]
    public void NoReplaceFile_WithoutChanges_HintsInsteadOfSilentReturn()
    {
        // 无改动不再静默：分派到 NoChanges，弹层给「尚无改动，无需保存」提示。
        Assert.Equal(
            CustomSourceSaveRules.SaveAction.NoChanges,
            CustomSourceSaveRules.DecideSaveAction(
                busy: false, hasReplaceFile: false, nameDraft: "原名称",
                currentExists: true, fieldsChanged: false));
    }

    [Fact]
    public void NoReplaceFile_EmptyName_HintsEmptyName()
    {
        // 名称为空（含纯空白）提示「显示名称不能为空」，不落笔。
        Assert.Equal(
            CustomSourceSaveRules.SaveAction.EmptyName,
            CustomSourceSaveRules.DecideSaveAction(
                busy: false, hasReplaceFile: false, nameDraft: "   ",
                currentExists: true, fieldsChanged: true));
        Assert.Equal(
            CustomSourceSaveRules.SaveAction.EmptyName,
            CustomSourceSaveRules.DecideSaveAction(
                busy: false, hasReplaceFile: false, nameDraft: null,
                currentExists: true, fieldsChanged: false));
    }

    [Fact]
    public void NoReplaceFile_SourceGone_HintsMissing()
    {
        Assert.Equal(
            CustomSourceSaveRules.SaveAction.Missing,
            CustomSourceSaveRules.DecideSaveAction(
                busy: false, hasReplaceFile: false, nameDraft: "新名称",
                currentExists: false, fieldsChanged: false));
    }

    [Fact]
    public void Busy_NeverActs()
    {
        // 忙时一律不动作：替换进行中也点不动保存（弹层里按钮本就禁用）。
        Assert.Equal(
            CustomSourceSaveRules.SaveAction.Blocked,
            CustomSourceSaveRules.DecideSaveAction(
                busy: true, hasReplaceFile: true, nameDraft: "新名称",
                currentExists: true, fieldsChanged: true));
    }

    // —— 保存门常亮 ——

    [Fact]
    public void SaveGate_StaysEnabledWithoutChanges()
    {
        // 常亮：保存门不消费「有无改动」——不忙、来源仍在、名称非空就可点；
        // 无改动时点击由 NoChanges 分派给提示，而不是置灰。
        Assert.True(CustomSourceSaveRules.CanClickSave(
            busy: false, currentExists: true, nameDraft: "原名称"));
        Assert.True(CustomSourceSaveRules.CanClickSave(
            busy: false, currentExists: true, nameDraft: " 原名称 "));
    }

    [Fact]
    public void SaveGate_DisabledWhenBusyOrMissingSourceOrEmptyName()
    {
        Assert.False(CustomSourceSaveRules.CanClickSave(
            busy: true, currentExists: true, nameDraft: "原名称"));
        Assert.False(CustomSourceSaveRules.CanClickSave(
            busy: false, currentExists: false, nameDraft: "原名称"));
        Assert.False(CustomSourceSaveRules.CanClickSave(
            busy: false, currentExists: true, nameDraft: "   "));
        Assert.False(CustomSourceSaveRules.CanClickSave(
            busy: false, currentExists: true, nameDraft: null));
    }
}