using System.Windows;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;

namespace DvPlayer.Dialogs;

/// <summary>
/// 深色输入框：给「我的媒体」里改显示名用。
///
/// 返回空字符串表示恢复服务器原名；取消返回 <c>null</c>。
/// </summary>
public partial class RenameLibraryDialog : Window
{
    public RenameLibraryDialog()
    {
        InitializeComponent();
    }

    /// <summary>确认返回新别名（空 = 恢复原名）；取消返回 null。</summary>
    public static string? Ask(Window? owner, string displayTitle, string originalTitle, string alias)
    {
        var dialog = new RenameLibraryDialog();
        dialog.TitleText.Text = $"重命名「{displayTitle}」";
        dialog.OriginalText.Text = $"服务器原名：{originalTitle}";
        dialog.AliasBox.Text = alias;

        if (owner is not null && !ReferenceEquals(owner, dialog))
        {
            dialog.Owner = owner;
        }

        dialog.Loaded += (_, _) =>
        {
            dialog.AliasBox.Focus();
            dialog.AliasBox.SelectAll();
        };

        return dialog.ShowDialog() == true ? dialog.AliasBox.Text.Trim() : null;
    }

    private void OnSaveClick(object sender, RoutedEventArgs e) => DialogResult = true;

    private void OnRestoreClick(object sender, RoutedEventArgs e)
    {
        AliasBox.Text = "";
        DialogResult = true;
    }

    private void OnCancelClick(object sender, RoutedEventArgs e) => DialogResult = false;

    private void OnWindowMouseDown(object sender, MouseButtonEventArgs e)
    {
        if (e.ChangedButton != MouseButton.Left)
        {
            return;
        }

        // 点按钮 / 输入框时不能拖窗口，否则一次点击会被 DragMove 吃掉。
        if (e.OriginalSource is DependencyObject source &&
            (InsideButton(source) || InsideInput(source)))
        {
            return;
        }

        try
        {
            DragMove();
        }
        catch (InvalidOperationException)
        {
            // 快速点击时鼠标已经抬起，忽略。
        }
    }

    private static bool InsideButton(DependencyObject? node)
    {
        while (node is not null)
        {
            if (node is ButtonBase)
            {
                return true;
            }

            node = VisualTreeHelper.GetParent(node);
        }

        return false;
    }

    private static bool InsideInput(DependencyObject? node)
    {
        while (node is not null)
        {
            if (node is TextBoxBase or ToggleButton)
            {
                return true;
            }

            node = VisualTreeHelper.GetParent(node);
        }

        return false;
    }
}
