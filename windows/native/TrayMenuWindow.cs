using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Effects;
using Brushes = System.Windows.Media.Brushes;
using Color = System.Windows.Media.Color;
using ColorConverter = System.Windows.Media.ColorConverter;

namespace Relay;

public sealed class TrayMenuWindow : Window
{
    [StructLayout(LayoutKind.Sequential)]
    private struct POINT { public int X; public int Y; }

    [DllImport("user32.dll")]
    private static extern bool GetCursorPos(out POINT lpPoint);

    public TrayMenuWindow(
        bool light,
        bool ru,
        bool hasProxy,
        bool connected,
        string statusLine,
        Action onOpen,
        Action onToggleProxy,
        Action onQuit)
    {
        _ = statusLine;
        WindowStyle = WindowStyle.None;
        AllowsTransparency = true;
        Background = Brushes.Transparent;
        ShowInTaskbar = false;
        Topmost = true;
        ResizeMode = ResizeMode.NoResize;
        SizeToContent = SizeToContent.WidthAndHeight;
        UseLayoutRounding = true;
        FontFamily = new System.Windows.Media.FontFamily("Segoe UI Variable Text, Segoe UI");

        var bg = Hex(light ? "#FFFFFF" : "#12161E");
        var border = Hex(light ? "#D8DFEB" : "#242C38");
        var fg = Hex(light ? "#141A25" : "#F2F4F8");
        var hoverBg = Hex(light ? "#EEF3FA" : "#1F2633");

        var stack = new StackPanel { MinWidth = 196 };

        stack.Children.Add(MakeItem(
            ru ? "Открыть Relay" : "Open Relay",
            fg, hoverBg, () => { Close(); onOpen(); }));

        if (hasProxy)
        {
            stack.Children.Add(MakeItem(
                connected ? (ru ? "Отключить прокси" : "Disconnect proxy") : (ru ? "Подключить прокси" : "Connect proxy"),
                fg, hoverBg, () => { Close(); onToggleProxy(); }));
        }

        stack.Children.Add(MakeItem(
            ru ? "Закрыть Relay" : "Quit Relay",
            fg, hoverBg, () => { Close(); onQuit(); }));

        var card = new Border
        {
            Background = bg,
            BorderBrush = border,
            BorderThickness = new Thickness(1),
            CornerRadius = new CornerRadius(11),
            Padding = new Thickness(0, 7, 0, 7),
            Margin = new Thickness(10),
            ClipToBounds = true,
            Effect = new DropShadowEffect
            {
                BlurRadius = 18,
                ShadowDepth = 3,
                Opacity = light ? 0.14 : 0.48,
                Color = Colors.Black
            },
            Child = stack
        };

        var slide = new TranslateTransform(0, 4);
        card.RenderTransform = slide;
        Content = card;

        Loaded += (_, _) =>
        {
            PositionNearCursor();
            var ease = new CubicEase { EasingMode = EasingMode.EaseOut };
            BeginAnimation(OpacityProperty, new DoubleAnimation(0, 1, TimeSpan.FromMilliseconds(110)) { EasingFunction = ease });
            slide.BeginAnimation(TranslateTransform.YProperty, new DoubleAnimation(4, 0, TimeSpan.FromMilliseconds(120)) { EasingFunction = ease });
            Activate();
        };
        Deactivated += (_, _) => { try { Close(); } catch { } };
        PreviewKeyDown += (_, e) => { if (e.Key == Key.Escape) Close(); };
    }

    private void PositionNearCursor()
    {
        GetCursorPos(out var pt);
        var source = PresentationSource.FromVisual(this);
        double dpiX = source?.CompositionTarget?.TransformFromDevice.M11 ?? 1.0;
        double dpiY = source?.CompositionTarget?.TransformFromDevice.M22 ?? 1.0;
        double cx = pt.X * dpiX;
        double cy = pt.Y * dpiY;

        var wa = SystemParameters.WorkArea;
        double left = cx - ActualWidth + 16;
        double top = cy - ActualHeight + 8;
        if (left < wa.Left) left = wa.Left + 4;
        if (left + ActualWidth > wa.Right) left = wa.Right - ActualWidth - 4;
        if (top < wa.Top) top = cy - 8;
        if (top + ActualHeight > wa.Bottom) top = wa.Bottom - ActualHeight - 4;

        Left = left;
        Top = top;
    }

    private static System.Windows.Controls.Button MakeItem(
        string label,
        SolidColorBrush fg,
        SolidColorBrush hoverBg,
        Action onClick)
    {
        var border = new Border
        {
            Background = Brushes.Transparent,
            Padding = new Thickness(18, 9, 22, 9),
            Child = new TextBlock
            {
                Text = label,
                Foreground = fg,
                FontSize = 13.5,
                FontWeight = FontWeights.Normal,
                VerticalAlignment = VerticalAlignment.Center
            }
        };

        var btn = new System.Windows.Controls.Button
        {
            Content = border,
            Background = Brushes.Transparent,
            BorderThickness = new Thickness(0),
            Padding = new Thickness(0),
            HorizontalContentAlignment = System.Windows.HorizontalAlignment.Stretch,
            Cursor = System.Windows.Input.Cursors.Hand,
            FocusVisualStyle = null,
            Template = CreateFlatTemplate()
        };
        btn.MouseEnter += (_, _) => border.Background = hoverBg;
        btn.MouseLeave += (_, _) => border.Background = Brushes.Transparent;
        btn.Click += (_, _) => onClick();
        return btn;
    }

    private static ControlTemplate CreateFlatTemplate()
    {
        var tpl = new ControlTemplate(typeof(System.Windows.Controls.Button));
        tpl.VisualTree = new FrameworkElementFactory(typeof(ContentPresenter));
        return tpl;
    }

    private static SolidColorBrush Hex(string hex) => new((Color)ColorConverter.ConvertFromString(hex));
}
