using System.ComponentModel;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Forms;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Imaging;
using System.Windows.Shapes;
using Brushes = System.Windows.Media.Brushes;
using Color = System.Windows.Media.Color;
using ColorConverter = System.Windows.Media.ColorConverter;
using Path = System.IO.Path;
using Point = System.Windows.Point;
using WpfImage = System.Windows.Controls.Image;
using WpfPath = System.Windows.Shapes.Path;

namespace Relay;

public partial class MainWindow : Window
{
    private readonly ProxyEngine _engine = ProxyEngine.Instance;
    private readonly NotifyIcon _tray;
    private readonly Dictionary<string, BitmapImage> _iconCache = new();
    private readonly Stopwatch _artClock = Stopwatch.StartNew();

    // Live animated circuit signal dots + smooth 3-layer unfold/fold (zero levitation)
    private readonly List<(Ellipse Dot, Ellipse Glow, Point[] Pts, double[] SegLen, double TotalLen, int Index)> _pulses = [];
    private Ellipse? _heroHalo;
    private TranslateTransform? _heroShadowShift;
    private readonly Canvas?[] _heroTiers = new Canvas?[3];
    private readonly TranslateTransform?[] _heroTierShifts = new TranslateTransform?[3];
    private WpfPath? _heroTopCover;
    private SolidColorBrush? _heroLedBrush;
    private WpfPath? _heroNeonPath;
    private RectangleGeometry? _heroNeonClip;
    private double _heroBuiltW, _heroBuiltH;
    private bool _heroBuiltLight, _heroBuilt;
    private bool _artTargetConnected;
    private double _artSpread, _artSpreadFrom, _artSpreadStartSec, _artSpreadDur = 0.84;
    private double _artPower, _artPowerFrom, _artPowerStartSec, _artPowerDelay, _artPowerDur = 0.72;
    private bool _artAnimating;
    private bool _syncingToggles;

    private bool _ru;
    private bool _light;
    private static readonly (string Ru, string En, string Night, string Day)[] Palettes =
    [
        ("Синий", "Blue", "#9DBFFF", "#245BC1"), ("Мята", "Mint", "#63DFBE", "#00755E"),
        ("Лаванда", "Lavender", "#C1A8FF", "#7341BD"), ("Роза", "Rose", "#FFA7C4", "#B32E68"),
        ("Янтарь", "Amber", "#FFC477", "#974D07"), ("Бирюза", "Teal", "#72DBF7", "#006D87")
    ];
    private int AccentIndex => Math.Clamp(_engine.Ui.Accent, 0, Palettes.Length - 1);
    private SolidColorBrush AccentColor(int i) => Hex(_light ? Palettes[i].Day : Palettes[i].Night);
    private SolidColorBrush Tint(byte opacity)
    {
        var c = AccentColor(AccentIndex).Color;
        return new SolidColorBrush(Color.FromArgb(opacity,c.R,c.G,c.B));
    }
    private void PaintSwatches()
    {
        var choice=Palettes[AccentIndex];
        AccentName.Text=T(choice.Ru,choice.En);
        AccentName.Foreground=AccentColor(AccentIndex);
        AccentLabel.Text=T("Цвет акцента","Accent color");
        DarkSample.Fill=Hex(choice.Night);
        LightSample.Fill=Hex(choice.Day);
        for (int i=0; i<Palettes.Length; i++)
        {
            if (Swatches.Children.Count <= i)
            {
                var radio = new System.Windows.Controls.RadioButton {
                    Tag=i, GroupName="AccentSelection", Style=(Style)FindResource("AccentOption")
                };
                radio.Click += (_,_) => {
                    _engine.SaveUi(_ru,_light,(int)radio.Tag);
                    ApplyTheme();
                };
                Swatches.Children.Add(radio);
            }
            var item=(System.Windows.Controls.RadioButton)Swatches.Children[i];
            string label=T(Palettes[i].Ru,Palettes[i].En);
            item.Background=AccentColor(i);
            item.Foreground=Hex(_light ? "#FFFFFF" : "#101826");
            item.IsChecked=i==AccentIndex;
            item.ToolTip=label;
            System.Windows.Automation.AutomationProperties.SetName(item,label);
        }
    }
    private bool _webTab;
    private int _settingsTab;
    private bool _compactLink = true;
    private string _page = "home";
    private bool _busy;
    private bool _syncingInput;
    private bool _exiting;
    private string _selectedScheme = "https";
    private string _inputValue = "";
    private string _error = "";

    private TrayMenuWindow? _trayMenu;
    private readonly bool _startedInTray;
    private CancellationTokenSource? _checkCts;
    private string? _busyText;
    private bool _refreshingApps;
    private DetectedApp[]? _detectedApps;

    public MainWindow(bool startInTray = false)
    {
        InitializeComponent();
        _startedInTray = startInTray;
        _ru = _engine.Ui.Ru;
        _light = _engine.Ui.Light;

        _tray = new NotifyIcon
        {
            Text = "Relay",
            Visible = true,
            Icon = LoadTrayIcon(),
        };
        _tray.MouseUp += (_, e) =>
        {
            if (e.Button == MouseButtons.Right)
                Dispatcher.BeginInvoke(ShowTrayMenu);
            else if (e.Button == MouseButtons.Left)
                Dispatcher.BeginInvoke(RestoreWindow);
        };

        WhereTelegramImg.Source = LoadLogo("assets/logo_telegram.png");
        WhereDiscordImg.Source = LoadLogo("assets/logo_discord.png");
        ApplyTheme();
        ApplyLanguage();
        HeroArtCanvas.SizeChanged += (_, _) => DrawHeroArt();
        PreviewDarkArt.SizeChanged += (_, _) => DrawMiniThemeArt(PreviewDarkArt, light: false);
        PreviewLightArt.SizeChanged += (_, _) => DrawMiniThemeArt(PreviewLightArt, light: true);
        TabGrid.SizeChanged += (_, _) => PositionTabIndicator(animate: false);
        SettingsTabGrid.SizeChanged += (_, _) => PositionSettingsTabIndicator(animate: false);
        TxtWebUrl.TextChanged += (_, _) => WebUrlPlaceholder.Visibility = string.IsNullOrEmpty(TxtWebUrl.Text) ? Visibility.Visible : Visibility.Collapsed;
        TxtForce.TextChanged += (_, _) => ForcePlaceholder.Visibility = string.IsNullOrEmpty(TxtForce.Text) ? Visibility.Visible : Visibility.Collapsed;
        TxtDirect.TextChanged += (_, _) => DirectPlaceholder.Visibility = string.IsNullOrEmpty(TxtDirect.Text) ? Visibility.Visible : Visibility.Collapsed;

        // Auto-refresh installed PC apps whenever user returns to the window
        Activated += (_, _) => { _ = RefreshAppsAsync(); SyncArtLoop(); };
        Deactivated += (_, _) => SyncArtLoop();
        IsVisibleChanged += (_, _) => SyncArtLoop();
        _engine.ConnectionDropped += () => Dispatcher.BeginInvoke(UpdateHero);

        if (_startedInTray && _engine.Proxy is not null && !_engine.Paused && !_engine.IsRunning)
            _ = RunConnectAsync(boot: true);

        Loaded += (_, _) =>
        {
            DrawHeroArt();
            PositionTabIndicator(animate: false);
            if (!_startedInTray) PlayEntrance();
            else EntranceOverlay.Visibility = Visibility.Collapsed;
            if (!_startedInTray && _engine.Proxy is not null && !_engine.Paused && !_engine.IsRunning)
                _ = RunConnectAsync();
        };
    }

    private static Icon LoadTrayIcon()
    {
        var path = Path.Combine(AppContext.BaseDirectory, "relay.ico");
        return File.Exists(path) ? new Icon(path) : SystemIcons.Application;
    }

    private void ShowTrayMenu()
    {
        try { _trayMenu?.Close(); } catch { }
        bool hasProxy = _engine.Proxy is not null;
        bool connected = _engine.IsRunning && !_engine.Paused && !string.IsNullOrEmpty(_engine.LastIp);
        string statusLine = !hasProxy ? T("Прокси не настроен", "No proxy yet")
            : connected ? $"{(!string.IsNullOrEmpty(_engine.ProxyName) ? _engine.ProxyName : _engine.Proxy!.Server)} · {_engine.LastMs} {T("мс", "ms")}"
            : T("Нет подключения", "Disconnected");

        _trayMenu = new TrayMenuWindow(
            light: _light,
            ru: _ru,
            hasProxy: hasProxy,
            connected: connected,
            statusLine: statusLine,
            onOpen: RestoreWindow,
            onToggleProxy: () => _ = ToggleConnectionAsync(),
            onQuit: () =>
            {
                _exiting = true;
                _tray.Visible = false;
                _tray.Dispose();
                System.Windows.Application.Current.Shutdown();
            });
        _trayMenu.Show();
    }

    internal void RestoreWindow()
    {
        if (_exiting) return;
        if (_trayMenu is { IsVisible: true }) _trayMenu.Close();
        if (!IsVisible) Show();
        if (WindowState == WindowState.Minimized) WindowState = WindowState.Normal;
        if (!Activate())
        {
            Topmost = true;
            Topmost = false;
            Activate();
        }
        Focus();
    }

    private string T(string ru, string en) => _ru ? ru : en;
    private static SolidColorBrush Hex(string hex) => new((Color)ColorConverter.ConvertFromString(hex));
    private static Color ParseColor(string hex) => (Color)ColorConverter.ConvertFromString(hex);

    private static double CubicBezier(double x1, double y1, double x2, double y2, double x)
    {
        if (x <= 0) return 0;
        if (x >= 1) return 1;
        double t = x;
        for (int i = 0; i < 6; i++)
        {
            double u = 1 - t;
            double bx = 3 * u * u * t * x1 + 3 * u * t * t * x2 + t * t * t;
            double dx = 3 * u * u * x1 + 6 * u * t * (x2 - x1) + 3 * t * t * (1 - x2);
            if (Math.Abs(dx) < 1e-6) break;
            t = Math.Clamp(t - (bx - x) / dx, 0, 1);
        }
        double v = 1 - t;
        return 3 * v * v * t * y1 + 3 * v * t * t * y2 + t * t * t;
    }

    private bool IsArtTransitioning()
    {
        double target = _artTargetConnected ? 1.0 : 0.0;
        return Math.Abs(_artSpread - target) > 0.0005 || Math.Abs(_artPower - target) > 0.0005;
    }

    private void SyncArtLoop()
    {
        bool connected = _engine.IsRunning && !_engine.Paused && !string.IsNullOrEmpty(_engine.LastIp);
        bool want = IsVisible && WindowState != WindowState.Minimized && _page == "home"
            && (connected || _busy || IsArtTransitioning());
        if (want && !_artAnimating)
        {
            _artAnimating = true;
            CompositionTarget.Rendering += OnArtFrame;
        }
        else if (!want && _artAnimating)
        {
            _artAnimating = false;
            CompositionTarget.Rendering -= OnArtFrame;
        }
    }

    private void OnArtFrame(object? sender, EventArgs e)
    {
        double sec = _artClock.Elapsed.TotalSeconds;
        double target = _artTargetConnected ? 1.0 : 0.0;

        double spT = _artSpreadDur > 0 ? Math.Clamp((sec - _artSpreadStartSec) / _artSpreadDur, 0, 1) : 1;
        double spEase = CubicBezier(0.23, 0.76, 0.25, 1.0, spT);
        _artSpread = _artSpreadFrom + (target - _artSpreadFrom) * spEase;

        double pwElapsed = sec - _artPowerStartSec - _artPowerDelay;
        double pwT = pwElapsed <= 0 ? 0 : (_artPowerDur > 0 ? Math.Clamp(pwElapsed / _artPowerDur, 0, 1) : 1);
        double pwEase = CubicBezier(0.4, 0.0, 0.2, 1.0, pwT);
        _artPower = _artPowerFrom + (target - _artPowerFrom) * pwEase;

        ApplyHeroArtVisuals();

        double period = _busy ? 1.35 : 5.1;
        double wave = (sec % period) / period;
        double flow = _busy ? 1.0 : _artSpread * 0.85;
        foreach (var p in _pulses)
        {
            if (flow <= 0.002)
            {
                p.Dot.Opacity = 0;
                p.Glow.Opacity = 0;
                continue;
            }
            double t = (wave * (_busy ? 1.0 : 2.0) + p.Index * 0.381966) % 1.0;
            double dist = t * p.TotalLen;
            var pos = PointAlong(p.Pts, p.SegLen, dist);
            double alpha = flow * Math.Sin(t * Math.PI);
            Canvas.SetLeft(p.Dot, pos.X - 1.7);
            Canvas.SetTop(p.Dot, pos.Y - 1.7);
            p.Dot.Opacity = alpha;
            Canvas.SetLeft(p.Glow, pos.X - 4.2);
            Canvas.SetTop(p.Glow, pos.Y - 4.2);
            p.Glow.Opacity = alpha * 0.24;
        }

        if (!_artTargetConnected && !_busy && !IsArtTransitioning())
            SyncArtLoop();
    }

    private void ApplyHeroArtVisuals()
    {
        if (!_heroBuilt) return;
        double a = _artSpread;
        double lit = _artPower;

        if (_heroHalo is not null) _heroHalo.Opacity = a;
        if (_heroShadowShift is not null) _heroShadowShift.Y = 10.0 + 25.0 * a;

        double subOpacity = a > 0.004 ? Math.Min(1.0, a * 5.0) : 0.0;
        if (_heroTierShifts[0] is not null) _heroTierShifts[0]!.Y = 25.0 * a - 3.0;
        if (_heroTiers[0] is not null) _heroTiers[0]!.Opacity = subOpacity;
        if (_heroTierShifts[1] is not null) _heroTierShifts[1]!.Y = -3.0;
        if (_heroTiers[1] is not null) _heroTiers[1]!.Opacity = subOpacity;
        if (_heroTierShifts[2] is not null) _heroTierShifts[2]!.Y = -25.0 * a - 3.0;

        if (_heroTopCover is not null) _heroTopCover.Opacity = 0.33 + 0.67 * a;
        if (_heroLedBrush is not null)
        {
            _heroLedBrush.Color = Color.FromRgb(
                (byte)(0x70 + (0xDD - 0x70) * a),
                (byte)(0x86 + (0xF6 - 0x86) * a),
                (byte)(0xA3 + (0xFF - 0xA3) * a));
        }
        if (_heroNeonClip is not null) _heroNeonClip.Rect = new Rect(-24, -28, Math.Max(0, 46.0 * lit), 40);
        if (_heroNeonPath is not null) _heroNeonPath.Opacity = Math.Min(1.0, lit * 4.0);
    }

    private static Point PointAlong(Point[] pts, double[] segLen, double dist)
    {
        double acc = 0;
        for (int i = 0; i < segLen.Length; i++)
        {
            if (acc + segLen[i] >= dist || i == segLen.Length - 1)
            {
                double f = segLen[i] > 0 ? Math.Clamp((dist - acc) / segLen[i], 0, 1) : 0;
                return new Point(pts[i].X + (pts[i + 1].X - pts[i].X) * f, pts[i].Y + (pts[i + 1].Y - pts[i].Y) * f);
            }
            acc += segLen[i];
        }
        return pts[^1];
    }

    private void NavigateTo(string destination)
    {
        if (_page == destination) return;
        bool forward = destination != "home";
        _page = destination;

        UIElement incoming = destination switch { "settings" => SettingsPage, "help" => HelpPage, _ => HomePage };
        var incomingShift = destination switch { "settings" => SettingsShift, "help" => HelpShift, _ => HomeShift };
        UIElement outgoing = destination == "home"
            ? (SettingsPage.Visibility == Visibility.Visible ? (UIElement)SettingsPage : HelpPage)
            : HomePage;
        var outgoingShift = destination == "home"
            ? (SettingsPage.Visibility == Visibility.Visible ? SettingsShift : HelpShift)
            : HomeShift;

        HomeHeaderLeft.Visibility = destination == "home" ? Visibility.Visible : Visibility.Collapsed;
        SubHeaderLeft.Visibility = destination == "home" ? Visibility.Collapsed : Visibility.Visible;
        BtnPrefs.Visibility = destination == "home" ? Visibility.Visible : Visibility.Collapsed;
        BtnHelp.Visibility = destination == "home" ? Visibility.Visible : Visibility.Collapsed;
        SubPageTitle.Text = destination == "settings" ? T("Настройки", "Settings") : T("Как пользоваться", "How to use Relay");

        if (destination == "settings")
        {
            _syncingToggles = true;
            ChkSystemProxy.IsChecked = _engine.Routes.SystemProxy;
            ChkTelegramProxy.IsChecked = _engine.Routes.TelegramProxy;
            ChkDiscordVoice.IsChecked = _engine.Routes.DiscordVoice;
            ChkAutoStart.IsChecked = ProxyEngine.IsAutoStartEnabled();
            RbAll.IsChecked = !_engine.Routes.Selective;
            RbSelective.IsChecked = _engine.Routes.Selective;
            ChkBypass.IsChecked = _engine.Routes.Bypass;
            TxtForce.Text = _engine.Routes.Force;
            TxtDirect.Text = _engine.Routes.Direct;
            _syncingToggles = false;
            UpdateSettingsView();
        }

        double width = Math.Max(400, ActualWidth);
        incoming.Visibility = Visibility.Visible;
        var ease = new CubicEase { EasingMode = EasingMode.EaseOut };
        var dur = TimeSpan.FromMilliseconds(280);

        incomingShift.BeginAnimation(TranslateTransform.XProperty, new DoubleAnimation(forward ? width * 0.28 : -width * 0.18, 0, dur) { EasingFunction = ease });
        incoming.BeginAnimation(OpacityProperty, new DoubleAnimation(0.25, 1, dur) { EasingFunction = ease });

        var outAnim = new DoubleAnimation(forward ? -width * 0.14 : width * 0.22, dur) { EasingFunction = ease };
        var outFade = new DoubleAnimation(1, 0, TimeSpan.FromMilliseconds(220)) { EasingFunction = ease };
        outFade.Completed += (_, _) =>
        {
            if (_page != (outgoing == HomePage ? "home" : outgoing == SettingsPage ? "settings" : "help"))
                outgoing.Visibility = Visibility.Collapsed;
            outgoingShift.BeginAnimation(TranslateTransform.XProperty, null);
            outgoingShift.X = 0;
        };
        outgoingShift.BeginAnimation(TranslateTransform.XProperty, outAnim);
        outgoing.BeginAnimation(OpacityProperty, outFade);
        SyncArtLoop();
    }

    private void ApplyTheme()
    {
        var bg = Hex(_light ? "#F2F4F9" : "#0D0F13");
        var surface = Hex(_light ? "#FFFFFF" : "#171A20");
        var border = Hex(_light ? "#D8DFEB" : "#272E39");
        var ink = Hex(_light ? "#141A25" : "#F2F4F8");
        var muted = Hex(_light ? "#536179" : "#9AA4B6");
        var accent = AccentColor(AccentIndex);
        var accentInk = Hex(_light ? "#FFFFFF" : "#0E1B34");
        var action = Hex(_light ? "#E9EEF6" : "#232936");
        var secondary = Hex(_light ? "#E4E9F2" : "#2A303C");
        var tabTrack = Hex(_light ? "#E9EEF6" : "#11141A");
        var tabActive = Hex(_light ? "#FFFFFF" : "#2A3241");
        var panelStart = surface.Color;
        byte Shade(byte a, byte b) => (byte)((9 * a + b) / 10);
        var panelEnd = Color.FromRgb(Shade(panelStart.R,accent.Color.R),Shade(panelStart.G,accent.Color.G),Shade(panelStart.B,accent.Color.B));

        // Update dynamic resources for ScrollBar, ToggleSwitch, AndroidRadio
        var res = System.Windows.Application.Current.Resources;
        res["AccentBrush"] = accent;
        res["SelectionTint"] = Tint(27);
        res["OnAccentBrush"] = accentInk;
        res["SwitchTrackOffBrush"] = Hex(_light ? "#CDD6E6" : "#2C3443");
        res["SwitchThumbOffBrush"] = Hex(_light ? "#FFFFFF" : "#9AA4B6");
        res["RadioRingOffBrush"] = Hex(_light ? "#8593AA" : "#637089");
        res["ScrollThumbBrush"] = new SolidColorBrush(_light ? Color.FromArgb(62, 0x24, 0x5B, 0xC1) : Color.FromArgb(62, 0x98, 0xBB, 0xFF));
        res["ScrollThumbHoverBrush"] = new SolidColorBrush(_light ? Color.FromArgb(128, 0x24, 0x5B, 0xC1) : Color.FromArgb(128, 0x98, 0xBB, 0xFF));

        RootBorder.Background = bg;
        RootBorder.BorderBrush = border;
        HeaderTitle.Foreground = ink;
        SubPageTitle.Foreground = ink;
        HeaderDivider.Fill = border;
        BtnBack.Background = surface;
        BtnBack.Foreground = ink;

        foreach (var path in new[] { IcoPrefs, IcoHelp, IcoMin, IcoClose, IcoEye, IcoEdClose, IcoOpenUrl })
            path.Stroke = muted;
        foreach (var path in new[] { IcoRoute, IcoWhere1, IcoWhere3, IcoH1, IcoH2, IcoH3, IcoH4, IcoH5 })
            path.Stroke = accent;

        EntranceBackdrop.Background = bg;
        EntranceWordmark.Foreground = ink;

        HeroCard.Background = new LinearGradientBrush(panelStart, panelEnd, new Point(0, 0), new Point(1, 0));
        HeroCard.BorderBrush = new SolidColorBrush(Color.FromArgb(41, muted.Color.R, muted.Color.G, muted.Color.B));
        ProxyTitle.Foreground = ink;
        ProxySubtitle.Foreground = new SolidColorBrush(Color.FromArgb(204, ink.Color.R, ink.Color.G, ink.Color.B));
        IcoEdit.Stroke = ink;
        RouteChevron.Foreground = muted;

        TabTrack.Background = bg;
        RouteDivider.Background = border;
        RouteText.Foreground = muted;
        ColourDot.Fill = accent;
        RouteHeading.Foreground = AppearanceLink.Foreground = ink;
        TabTrack.BorderBrush = border;
        TabIndicator.Background = accent;
        ListCard.Background = bg;
        SectionLabel.Foreground = muted;
        TxtWebUrl.Background = surface; TxtWebUrl.BorderBrush = border; TxtWebUrl.Foreground = ink;
        WebUrlPlaceholder.Foreground = muted;

        // Settings page
        SettingsTabTrack.Background = surface;
        SettingsTabTrack.BorderBrush = border;
        SettingsTabIndicator.Background = Tint(32);
        ShareCard.Background = new LinearGradientBrush(panelEnd, panelStart, new Point(0, 0), new Point(1, 1));
        ShareName.Foreground = ink;
        ShareAddr.Foreground = muted;
        ShareDivider.Fill = muted;
        FormatLabel.Foreground = ink;
        FormatTrack.Background = bg;
        ShareHint.Foreground = muted;
        BtnExportFile.Background = secondary; BtnExportFile.Foreground = ink;
        WhereHeading.Foreground = ink;
        WhereCard.Background = surface;
        WhereIconBg1.Background = action;
        WhereIconBg2.Background = action;
        WhereIconBgDiscord.Background = action;
        WhereIconBg3.Background = action;
        WhereSysTitle.Foreground = ink; WhereSysSub.Foreground = muted;
        WhereTgTitle.Foreground = ink; WhereTgSub.Foreground = muted;
        WhereDiscordTitle.Foreground = ink; WhereDiscordSub.Foreground = muted;
        WhereAutoTitle.Foreground = ink; WhereAutoSub.Foreground = muted;
        WhereDiv.Fill = border;
        WhereDivDiscord.Fill = border;
        WhereDiv2.Fill = border;
        LocalPortLabel.Foreground = muted;

        RoutesHeading.Foreground = ink;
        ExceptionsHeading.Foreground = ink;
        ModeCard.Background = surface;
        RbAllTitle.Foreground = ink; RbAllSub.Foreground = muted;
        RbSelTitle.Foreground = ink; ModeSelSub.Foreground = muted; ModeDiv.Fill = border;
        DomainsCard.Background = surface;
        DomainsDiv.Fill = border;
        BypassTitle.Foreground = ink; BypassSub.Foreground = muted;
        ForceLabel.Foreground = ink; DirectLabel.Foreground = ink; DomainsHint.Foreground = muted;
        ForcePlaceholder.Foreground = muted; DirectPlaceholder.Foreground = muted;
        TxtForce.Background = bg; TxtForce.BorderBrush = border; TxtForce.Foreground = ink;
        TxtDirect.Background = bg; TxtDirect.BorderBrush = border; TxtDirect.Foreground = ink;

        AccentCard.Background = surface; AccentLabel.Foreground = ink;
        ThemeLabel.Foreground = ink;
        LangLabel.Foreground = ink;
        PreviewDark.Background = surface; PreviewDark.BorderBrush = !_light ? accent : border;
        PreviewLight.Background = surface; PreviewLight.BorderBrush = _light ? accent : border;
        PreviewDarkLbl.Foreground = ink; PreviewLightLbl.Foreground = ink;
        CheckDark.Visibility = !_light ? Visibility.Visible : Visibility.Collapsed;
        CheckLight.Visibility = _light ? Visibility.Visible : Visibility.Collapsed;
        LangCard.Background = surface; LangTrack.Background = bg;
        VersionFooter.Foreground = muted;

        BtnApplySettings.Background = accent; BtnApplySettings.Foreground = accentInk;

        // Help cards
        foreach (var card in new[] { HelpCard1, HelpCard2, HelpCard3, HelpCard4, HelpCard5 }) card.Background = surface;
        foreach (var t in new[] { H1Title, H2Title, H3Title, H4Title, H5Title }) t.Foreground = ink;
        foreach (var t in new[] { H1Body, H2Body, H3Body, H4Body, H5Body }) t.Foreground = muted;

        // Editor modal
        EditorCard.Background = surface;
        EditorCard.BorderBrush = border;
        EditorTitle.Foreground = ink;
        ProtocolLabel.Foreground = ink;
        AddressLabel.Foreground = ink;
        EditorHint.Foreground = muted;
        AddressHidden.Background = bg; AddressHidden.BorderBrush = border; AddressHidden.Foreground = ink;
        AddressVisible.Background = bg; AddressVisible.BorderBrush = border; AddressVisible.Foreground = ink;
        BtnImportFile.Background = secondary; BtnImportFile.Foreground = ink;
        BtnForget.Background = Brushes.Transparent;
        BtnSave.Background = accent; BtnSave.Foreground = accentInk;

        UpdateTabAppearance();
        UpdateSettingsView();
        UpdateProtocolButtons();
        RenderServices();
        UpdateHero();
        DrawHeroArt();
        DrawMiniThemeArt(PreviewDarkArt, light: false);
        DrawMiniThemeArt(PreviewLightArt, light: true);
    }

    private void UpdateTabAppearance()
    {
        var accent = AccentColor(AccentIndex);
        var ink = Hex(_light ? "#141A25" : "#F2F4F8");
        var muted = Hex(_light ? "#536179" : "#9AA4B6");

        TxtTabApps.Foreground = _webTab ? muted : accent;
        IcoTabApps.Stroke = _webTab ? muted : accent;
        TxtTabWeb.Foreground = _webTab ? accent : muted;
        IcoTabWeb.Stroke = _webTab ? accent : muted;
        WebUrlBar.Visibility = _webTab ? Visibility.Visible : Visibility.Collapsed;
        SectionLabel.Text = _webTab ? T("Системный браузер", "System browser") : T("Приложения Windows", "Windows apps");
        PositionTabIndicator(animate: true);
    }

    private void PositionTabIndicator(bool animate)
    {
        double w = TabGrid.ActualWidth;
        if (w <= 0) return;
        double targetX = _webTab ? w / 2.0 : 0;
        if (animate)
            TabSlide.BeginAnimation(TranslateTransform.XProperty,
                new DoubleAnimation(targetX, TimeSpan.FromMilliseconds(220)) { EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut } });
        else
            TabSlide.X = targetX;
    }

    private void UpdateSettingsView()
    {
        var accent = AccentColor(AccentIndex);
        var accentInk = Hex(_light ? "#FFFFFF" : "#0E1B34");
        var muted = Hex(_light ? "#536179" : "#9AA4B6");
        var ink = Hex(_light ? "#141A25" : "#F2F4F8");
        var action = Hex(_light ? "#E9EEF6" : "#232936");

        PaintSwatches();
        STabProxyTxt.Foreground = _settingsTab == 0 ? accent : muted;
        STabRoutesTxt.Foreground = _settingsTab == 1 ? accent : muted;
        STabStyleTxt.Foreground = _settingsTab == 2 ? accent : muted;
        SecProxy.Visibility = _settingsTab == 0 ? Visibility.Visible : Visibility.Collapsed;
        SecRoutes.Visibility = _settingsTab == 1 ? Visibility.Visible : Visibility.Collapsed;
        SecStyle.Visibility = _settingsTab == 2 ? Visibility.Visible : Visibility.Collapsed;
        BtnApplySettings.Visibility = _settingsTab == 1 ? Visibility.Visible : Visibility.Collapsed;
        PositionSettingsTabIndicator(animate: true);

        bool hasProxy = _engine.Proxy is not null;
        ShareCard.Visibility = hasProxy ? Visibility.Visible : Visibility.Collapsed;
        if (hasProxy)
        {
            var p = _engine.Proxy!;
            ShareName.Text = !string.IsNullOrEmpty(_engine.ProxyName) ? _engine.ProxyName : $"{p.Server}:{p.ServerPort}";
            ShareAddr.Text = $"{p.Scheme.ToUpperInvariant()} · {p.Server}:{p.ServerPort}";
            ShareDot.Fill = _engine.IsRunning && !_engine.Paused ? accent : muted;
        }
        FmtRelay.Background = _compactLink ? action : Brushes.Transparent;
        FmtRelay.Foreground = _compactLink ? ink : muted;
        FmtUrl.Background = !_compactLink ? action : Brushes.Transparent;
        FmtUrl.Foreground = !_compactLink ? ink : muted;
        BtnCopyLink.Background = accent; BtnCopyLink.Foreground = accentInk;
        ShareHint.Text = _compactLink
            ? T("Для новой Relay. В ссылке есть пароль.", "For the new Relay. Includes a password.")
            : T("Для старых версий. В ссылке есть пароль.", "For older versions. Includes a password.");

        LangEn.Background = !_ru ? action : Brushes.Transparent; LangEn.Foreground = !_ru ? ink : muted;
        LangRu.Background = _ru ? action : Brushes.Transparent; LangRu.Foreground = _ru ? ink : muted;
        LocalPortLabel.Text = _engine.Port > 0 ? $"{T("Локальный адрес", "Local address")}  ·  127.0.0.1:{_engine.Port}" : "";
        if (_settingsTab == 2)
        {
            DrawMiniThemeArt(PreviewDarkArt, light: false);
            DrawMiniThemeArt(PreviewLightArt, light: true);
        }
    }

    private void PositionSettingsTabIndicator(bool animate)
    {
        double w = SettingsTabGrid.ActualHeight;
        if (w <= 0) return;
        double targetX = _settingsTab * (w / 3.0);
        if (animate)
            SettingsTabSlide.BeginAnimation(TranslateTransform.YProperty,
                new DoubleAnimation(targetX, TimeSpan.FromMilliseconds(220)) { EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut } });
        else
            SettingsTabSlide.Y = targetX;
    }

    private void ApplyLanguage()
    {
        HeaderTitle.Text = "Relay";
        BtnPrefs.ToolTip = T("Настройки", "Settings");
        BtnHelp.ToolTip = T("Справка", "Help");
        BtnMin.ToolTip = T("Свернуть", "Minimize");
        BtnClose.ToolTip = T("Скрыть в трей", "Hide to tray");
        TxtTabApps.Text = T("Приложения", "Applications");
        TxtTabWeb.Text = T("Сайты", "Web");
        STabProxyTxt.Text = T("Прокси", "Proxy");
        RouteHeading.Text = STabRoutesTxt.Text = T("Правила", "Routing");
        AppearanceLink.Text = STabStyleTxt.Text = T("Оформление", "Appearance");
        FormatLabel.Text = T("Формат ссылки", "Link format");
        BtnCopyLink.Content = T("Копировать", "Copy link");
        BtnExportFile.Content = T("Сохранить", "Save file");
        WhereHeading.Text = T("Подключения", "Connections");
        WhereSysTitle.Text = T("Прокси Windows", "Windows proxy");
        WhereSysSub.Text = T("Браузер и совместимые приложения", "Browser and supported apps");
        WhereTgTitle.Text = "Telegram";
        WhereTgSub.Text = T("Передавать SOCKS5 при открытии", "Offer SOCKS5 on launch");
        WhereDiscordTitle.Text = "Discord Voice (winws)";
        WhereDiscordSub.Text = T("Обход RTC для голосовых каналов (UDP)", "Bypass voice channel blocking (UDP)");
        WhereAutoTitle.Text = T("Запускать при включении ПК", "Start with Windows");
        WhereAutoSub.Text = T("В фоне в системном трее", "Silently in the system tray");
        RoutesHeading.Text = T("Маршрутизация", "Routing mode");
        ExceptionsHeading.Text = T("Исключения и свои домены", "Exclusions & custom domains");
        RbAllTitle.Text = T("Все сайты, кроме исключений", "All sites except exclusions");
        RbAllSub.Text = T("Игры и лаунчеры идут напрямую", "Games and launchers connect directly");
        RbSelTitle.Text = T("Только выбранные сервисы", "Selected services only");
        ModeSelSub.Text = T("ИИ, видео, соцсети и загрузчики", "AI, video, social media & downloaders");
        BypassTitle.Text = T("Российские сайты напрямую", "Bypass Russian sites");
        BypassSub.Text = T("Зоны .ru, .рф, .su и популярные сервисы", ".ru, .рф, .su and popular services");
        ForceLabel.Text = T("Через прокси, кроме исключений", "Proxy unless excluded");
        DirectLabel.Text = T("Всегда напрямую", "Always direct");
        DomainsHint.Text = T("Домены через запятую. Прямые правила важнее.", "Separate with commas. Direct rules take priority.");
        BtnApplySettings.Content = T("Применить изменения", "Apply changes");
        ThemeLabel.Text = T("Тема", "Theme");
        PreviewDarkLbl.Text = T("Тёмная", "Dark");
        PreviewLightLbl.Text = T("Светлая", "Light");
        LangLabel.Text = T("Язык", "Language");
        ProtocolLabel.Text = T("Протокол", "Protocol");
        AddressLabel.Text = T("Адрес прокси", "Proxy address");
        EditorHint.Text = T("Поддерживаются relay://v1/…, URL и сервер:порт:логин:пароль.", "Supports relay://v1/…, URL and host:port:user:pass.");
        BtnImportFile.Content = T("Из файла", "Import file");
        BtnForget.Content = T("Удалить", "Forget");
        BtnSave.Content = T("Проверить и сохранить", "Check and save");
        H1Title.Text = T("Добавьте прокси", "Add a proxy");
        H1Body.Text = T("Вставьте ссылку Relay, HTTP, HTTPS или SOCKS5. Можно выбрать текстовый файл. Нажмите «Проверить и сохранить».\n\nПосле проверки карточка покажет задержку. Карандаш меняет адрес, круговая стрелка проверяет связь.",
            "Paste a Relay, HTTP, HTTPS or SOCKS5 link, or import a text file. Click Check and save.\n\nThe card shows latency. Use the pencil to change the address and the circular arrow to check connectivity.");
        H2Title.Text = T("Приложения и сайты", "Apps and sites");
        H2Body.Text = T("Во вкладке «Приложения» Relay автоматически находит установленные на ПК программы (ChatGPT, Claude, Antigravity, Telegram, Discord, Firefox, Cursor). Во вкладке «Сайты» ссылки открываются в браузере по умолчанию.",
            "Under Apps, Relay auto-detects installed desktop apps (ChatGPT, Claude, Antigravity, Telegram, Discord, Firefox, Cursor). Under Web, links open in your default browser.");
        H3Title.Text = "Telegram";
        H3Body.Text = T("В разделе «Приложения» нажмите «Открыть» рядом с Telegram и подтвердите подключение в Telegram. После отключения Relay выключите SOCKS5 в настройках Telegram.",
            "Click Open next to Telegram and confirm in Telegram. Disable SOCKS5 in Telegram settings after disconnecting Relay.");
        H4Title.Text = T("Отправьте ссылку", "Share a link");
        H4Body.Text = T("В Настройках выберите Relay для короткой ссылки или URL для старой версии. Отправляйте ссылку только тем, кому доверяете доступ к серверу.",
            "In Settings, choose Relay for a short link or URL for older versions. Share only with people you trust to access your server.");
        H5Title.Text = T("Если пропал интернет", "Troubleshooting");
        H5Body.Text = T("Отключите прокси и подключитесь снова. Закрытие окна сворачивает Relay в трей; при выходе из трея системный прокси Windows автоматически сбрасывается.",
            "Disconnect and reconnect. Closing hides Relay to the tray; quitting from the tray clears the Windows system proxy automatically.");
        if (_page != "home") SubPageTitle.Text = _page == "settings" ? T("Настройки", "Settings") : T("Как пользоваться", "How to use Relay");
        UpdateTabAppearance();
        UpdateSettingsView();
        UpdateHero();
        RenderServices();
    }

    private void UpdateProtocolButtons()
    {
        var activeBg = AccentColor(AccentIndex);
        var activeFg = Hex(_light ? "#FFFFFF" : "#0E1B34");
        var idleBg = Hex(_light ? "#E4E9F2" : "#2A303C");
        var idleFg = Hex(_light ? "#141A25" : "#F2F4F8");
        foreach (var b in new[] { ProtoHttp, ProtoHttps, ProtoSocks5 })
        {
            bool on = (string)b.Tag == _selectedScheme;
            b.Background = on ? activeBg : idleBg;
            b.Foreground = on ? activeFg : idleFg;
        }
    }

    private void UpdateHero()
    {
        var p = _engine.Proxy;
        bool running = _engine.IsRunning && !_engine.Paused;
        bool live = running && !string.IsNullOrEmpty(_engine.LastIp);
        var accent = AccentColor(AccentIndex);
        var accentInk = Hex(_light ? "#FFFFFF" : "#0E1B34");
        var muted = Hex(_light ? "#536179" : "#9AA4B6");
        var secondaryBg = Hex(_light ? "#E4E9F2" : "#2A303C");
        var ink = Hex(_light ? "#141A25" : "#F2F4F8");

        var stateColor = live || _busy ? accent : muted;
        StatusDot.Fill = stateColor;
        StatusHalo.Fill = stateColor;
        StatusLabel.Foreground = stateColor;
        StatusLabel.Text = _busy ? (_busyText ?? T("Проверяем…", "Checking…"))
            : p is null || _engine.Paused ? T("Нет подключения", "Disconnected")
            : live ? (_engine.Routes.SystemProxy ? T("Прокси Windows", "Windows proxy") : T("Локальный прокси", "Local proxy"))
            : T("Не проверен", "Unverified");

        ProxyTitle.Text = p is null
            ? T("Прокси не настроен", "No proxy yet")
            : !string.IsNullOrEmpty(_engine.ProxyName) ? _engine.ProxyName : $"{p.Server}:{p.ServerPort}";
        ProxyTitle.FontSize = ProxyTitle.Text.Length > 14 ? 20 : 26;
        ProxyTitle.ToolTip = ProxyTitle.Text;
        EditGlyphBox.Visibility = p is null ? Visibility.Collapsed : Visibility.Visible;

        ProxySubtitle.Text = p is null
            ? T("HTTP, HTTPS или SOCKS5", "HTTP, HTTPS or SOCKS5")
            : live ? $"{p.Scheme.ToUpperInvariant()} · {_engine.LastMs} {T("мс", "ms")}"
            : $"{p.Scheme.ToUpperInvariant()} · {(_engine.Paused ? T("Отключено", "Paused") : T("Сохранён", "Saved"))}";

        RouteText.Text = _engine.Routes.Selective
            ? T("Только выбранные сервисы", "Selected services only")
            : T("Все сайты, кроме исключений", "All sites except exclusions");

        ErrorBanner.Text = _error;
        ErrorBanner.Visibility = string.IsNullOrWhiteSpace(_error) ? Visibility.Collapsed : Visibility.Visible;

        if (p is null)
        {
            ConnectPlusBox.Visibility = Visibility.Visible;
            ConnectText.Text = T("Добавить прокси", "Add proxy");
            ConnectText.Foreground = accentInk;
            IcoPlus.Stroke = accentInk;
            BtnConnect.Background = accent;
            BtnCheck.Visibility = Visibility.Collapsed;
        }
        else
        {
            ConnectPlusBox.Visibility = Visibility.Collapsed;
            ConnectText.Text = _engine.Paused ? T("Подключиться", "Connect") : T("Отключиться", "Disconnect");
            ConnectText.Foreground = _engine.Paused ? accentInk : ink;
            BtnConnect.Background = _engine.Paused ? accent : secondaryBg;
            BtnCheck.Background = secondaryBg;
            IcoRefresh.Stroke = ink;
            BtnCheck.Visibility = _engine.Paused ? Visibility.Collapsed : Visibility.Visible;
        }
        bool checking = _checkCts is { IsCancellationRequested: false };
        if (checking) ConnectText.Text = T("Отключиться", "Disconnect");
        BtnConnect.IsEnabled = !_busy || checking;
        BtnCheck.IsEnabled = BtnForget.IsEnabled = BtnApplySettings.IsEnabled = !_busy;
        ChkSystemProxy.IsEnabled = ChkTelegramProxy.IsEnabled = ChkDiscordVoice.IsEnabled = !_busy;
        SecRoutes.IsEnabled = !_busy;
        BtnApplySettings.Content = _busyText ?? T("Применить изменения", "Apply changes");
        DrawHeroArt();
        SyncArtLoop();
    }

    private void DrawMiniThemeArt(Canvas target, bool light)
    {
        double w = target.ActualWidth;
        double h = target.ActualHeight;
        if (w < 10 || h < 10) return;
        RenderIsometricStack(target, w, h, connected: true, light: light, animated: false);
    }

    private void DrawHeroArt()
    {
        double w = HeroArtCanvas.ActualWidth;
        double h = HeroArtCanvas.ActualHeight;
        if (w < 10 || h < 10) return;

        bool connected = _engine.IsRunning && !_engine.Paused && !string.IsNullOrEmpty(_engine.LastIp);
        bool firstBuild = !_heroBuilt;
        if (!_heroBuilt || Math.Abs(w - _heroBuiltW) > 0.5 || Math.Abs(h - _heroBuiltH) > 0.5 || _light != _heroBuiltLight)
        {
            if (firstBuild)
            {
                _artTargetConnected = connected;
                _artSpread = _artSpreadFrom = connected ? 1.0 : 0.0;
                _artPower = _artPowerFrom = connected ? 1.0 : 0.0;
                _artSpreadStartSec = _artPowerStartSec = _artClock.Elapsed.TotalSeconds;
            }
            RenderIsometricStack(HeroArtCanvas, w, h, connected: connected, light: _light, animated: true);
            _heroBuilt = true;
            _heroBuiltW = w;
            _heroBuiltH = h;
            _heroBuiltLight = _light;
        }

        if (!firstBuild && connected != _artTargetConnected)
        {
            double now = _artClock.Elapsed.TotalSeconds;
            _artTargetConnected = connected;
            _artSpreadFrom = _artSpread;
            _artSpreadStartSec = now;
            _artSpreadDur = connected ? 0.84 : 0.64;

            _artPowerFrom = _artPower;
            _artPowerStartSec = now;
            _artPowerDelay = connected ? 0.44 : 0.0;
            _artPowerDur = connected ? 0.72 : 0.26;
        }

        ApplyHeroArtVisuals();
    }

    // Vector-identical port of Android RelayArt.kt with smooth 3-layer unfold & pulsing circuit traces (zero levitation)
    private void RenderIsometricStack(Canvas target, double w, double h, bool connected, bool light, bool animated)
    {
        target.Children.Clear();
        if (animated) _pulses.Clear();

        double a = animated ? _artSpread : (connected ? 1.0 : 0.0);
        double x = w * 0.5;
        double y = h * 0.505;
        double unit = Math.Min(w / (animated ? 224.0 : 175.0), h / 155.0);

        var root = new Canvas();
        var tg = new TransformGroup();
        tg.Children.Add(new ScaleTransform(unit, unit));
        tg.Children.Add(new TranslateTransform(x, y));
        root.RenderTransform = tg;

        if (animated || connected)
        {
            var halo = new Ellipse
            {
                Width = 166, Height = 166, Opacity = a,
                Fill = new RadialGradientBrush(Color.FromArgb(62, 0x55, 0x8D, 0xFF), Colors.Transparent)
            };
            Canvas.SetLeft(halo, -83); Canvas.SetTop(halo, -83);
            root.Children.Add(halo);
            if (animated) _heroHalo = halo;
        }

        var traceColor = ParseColor(light ? "#5275AE" : "#87A2CA");
        var signalColor = ParseColor(light ? "#386BD0" : "#97C6FF");
        var traceBrush = new SolidColorBrush(Color.FromArgb(66, traceColor.R, traceColor.G, traceColor.B));
        var nodeBrush = new SolidColorBrush(Color.FromArgb(132, traceColor.R, traceColor.G, traceColor.B));
        var signalBrush = new SolidColorBrush(signalColor);

        int[][] tracePts =
        [
            [-105,-96,-77,-68,-45,-68,-12,-35,-12,0], [-39,-103,-39,-82,-5,-48,-5,-10],
            [14,-102,14,-63,3,-52,3,-4], [78,-96,41,-59,41,-43,17,-19,17,0],
            [94,-52,70,-52,47,-29,47,-17,30,0], [94,-12,70,-12,58,0,34,0],
            [98,39,75,39,52,16,21,16], [88,80,62,54,62,38,38,14,24,14],
            [32,112,32,63,12,43,12,8], [-5,111,-5,77,2,70,2,15],
            [-84,113,-48,77,-48,64,-16,32,-16,0], [-102,88,-79,65,-68,65,-33,30,-33,8],
        ];
        for (int idx = 0; idx < tracePts.Length; idx++)
        {
            var raw = tracePts[idx];
            var pts = new Point[raw.Length / 2];
            for (int i = 0; i < pts.Length; i++) pts[i] = new Point(raw[i * 2], raw[i * 2 + 1]);
            var fig = new PathFigure { StartPoint = pts[0] };
            var segLen = new double[pts.Length - 1];
            double total = 0;
            for (int i = 1; i < pts.Length; i++)
            {
                fig.Segments.Add(new LineSegment(pts[i], true));
                double dx = pts[i].X - pts[i - 1].X, dy = pts[i].Y - pts[i - 1].Y;
                segLen[i - 1] = Math.Sqrt(dx * dx + dy * dy);
                total += segLen[i - 1];
            }
            root.Children.Add(new WpfPath { Data = new PathGeometry([fig]), Stroke = traceBrush, StrokeThickness = 0.85, StrokeStartLineCap = PenLineCap.Round, StrokeEndLineCap = PenLineCap.Round, StrokeLineJoin = PenLineJoin.Round });
            var nodePos = PointAlong(pts, segLen, total * 0.37);
            var node = new Ellipse { Width = 3.1, Height = 3.1, Fill = nodeBrush };
            Canvas.SetLeft(node, nodePos.X - 1.55); Canvas.SetTop(node, nodePos.Y - 1.55);
            root.Children.Add(node);

            if (animated)
            {
                var glow = new Ellipse { Width = 8.4, Height = 8.4, Fill = signalBrush, Opacity = 0 };
                var dot = new Ellipse { Width = 3.4, Height = 3.4, Fill = signalBrush, Opacity = 0 };
                root.Children.Add(glow);
                root.Children.Add(dot);
                _pulses.Add((dot, glow, pts, segLen, total, idx));
            }
        }

        var faceGeo = Geometry.Parse("M-51,-4 L-9,-25 Q0,-29 9,-25 L51,-4 Q59,0 51,4 L9,25 Q0,29 -9,25 L-51,4 Q-59,0 -51,-4 Z");
        var wallGeo = Geometry.Parse("M-55,0 L-55,9 Q-55,11 -51,13 L-9,34 Q0,38 9,34 L51,13 Q55,11 55,9 L55,0 Z");
        var edgeBrush = new SolidColorBrush(Color.FromArgb(158, 0x9E, 0xC6, 0xFF));
        var topEdgeBrush = new SolidColorBrush(Color.FromArgb(210, 0x9E, 0xC6, 0xFF));
        var shellBrush = new LinearGradientBrush(new GradientStopCollection
        {
            new(ParseColor("#50688B"), 0.0), new(ParseColor("#2B3C58"), 0.07), new(ParseColor("#465977"), 0.43),
            new(ParseColor("#7188AC"), 0.50), new(ParseColor("#2E405E"), 0.58), new(ParseColor("#1A2539"), 0.94), new(ParseColor("#495D7D"), 1.0),
        }, new Point(0, 0.5), new Point(1, 0.5));
        var glassBrush = new LinearGradientBrush(new GradientStopCollection
        {
            new(ParseColor("#6D82A2"), 0.0), new(ParseColor("#344661"), 0.5), new(ParseColor("#25354E"), 1.0),
        }, new Point(0, 0), new Point(1, 1));
        var coverBrush = new LinearGradientBrush(new GradientStopCollection
        {
            new(ParseColor("#EBF4FF"), 0.0), new(ParseColor("#9EC0FC"), 0.5), new(ParseColor("#638ED5"), 1.0),
        }, new Point(0, 0), new Point(1, 1));
        var ledBrush = new SolidColorBrush(Color.FromRgb(
            (byte)(0x70 + (0xDD - 0x70) * a),
            (byte)(0x86 + (0xF6 - 0x86) * a),
            (byte)(0xA3 + (0xFF - 0xA3) * a)));
        if (animated) _heroLedBrush = ledBrush;

        var stackGroup = new Canvas();
        var shadowShift = new TranslateTransform(0, 10 + 25 * a);
        stackGroup.Children.Add(new WpfPath { Data = faceGeo, Fill = new SolidColorBrush(Color.FromArgb(54, 0, 0, 0)), RenderTransform = shadowShift });
        if (animated) _heroShadowShift = shadowShift;

        int tierIdx = 0;
        for (int level = 1; level >= -1; level--, tierIdx++)
        {
            if (!animated && !connected && level != -1) continue;
            var tierShift = new TranslateTransform(0, (level * 25 * a) - 3);
            var tier = new Canvas { RenderTransform = tierShift };
            if (animated)
            {
                _heroTiers[tierIdx] = tier;
                _heroTierShifts[tierIdx] = tierShift;
                if (level != -1) tier.Opacity = a > 0.004 ? Math.Min(1.0, a * 5.0) : 0.0;
            }

            tier.Children.Add(new WpfPath { Data = wallGeo, Fill = shellBrush, Stroke = edgeBrush, StrokeThickness = 0.8 });
            tier.Children.Add(new WpfPath { Data = faceGeo, Fill = glassBrush });
            if (level == -1)
            {
                var topCover = new WpfPath { Data = faceGeo, Fill = coverBrush, Opacity = 0.33 + 0.67 * a };
                tier.Children.Add(topCover);
                if (animated) _heroTopCover = topCover;
            }
            tier.Children.Add(new WpfPath { Data = faceGeo, Stroke = topEdgeBrush, StrokeThickness = 1.05 });
            tier.Children.Add(new Line { X1 = -43, Y1 = 13, X2 = -23, Y2 = 23, Stroke = ledBrush, StrokeThickness = 1.65, StrokeStartLineCap = PenLineCap.Round, StrokeEndLineCap = PenLineCap.Round });
            for (int i = 0; i <= 2; i++)
                tier.Children.Add(new Line { X1 = 14 + i * 8, Y1 = 26 - i * 4, X2 = 18 + i * 8, Y2 = 24 - i * 4, Stroke = ledBrush, StrokeThickness = 1.7, StrokeStartLineCap = PenLineCap.Round, StrokeEndLineCap = PenLineCap.Round });
            if (level == -1)
            {
                tier.Children.Add(new WpfPath { Data = faceGeo, Stroke = new SolidColorBrush(Color.FromArgb(118, 255, 255, 255)), StrokeThickness = 0.85, RenderTransform = new ScaleTransform(0.87, 0.87) });
                var badgeGeo = Geometry.Parse("M-16,-2 L-9,-14 Q-7,-18 0,-18 L10,-18 M-7,3 L0,-9 L11,-9 M4,3 L11,-8");
                var btg = new TransformGroup();
                btg.Children.Add(new RotateTransform(45)); btg.Children.Add(new ScaleTransform(1.48, 0.77)); btg.Children.Add(new TranslateTransform(-6, 4));
                tier.Children.Add(new WpfPath { Data = badgeGeo, Stroke = Hex("#162948"), StrokeThickness = 7.5, StrokeStartLineCap = PenLineCap.Round, StrokeEndLineCap = PenLineCap.Round, StrokeLineJoin = PenLineJoin.Round, RenderTransform = btg });
                if (animated || connected)
                {
                    var neon = new LinearGradientBrush(new GradientStopCollection { new(ParseColor("#F1FFFF"), 0.0), new(ParseColor("#5DFFFF"), 0.55), new(ParseColor("#1CCAFD"), 1.0) }, new Point(0, 0), new Point(1, 1));
                    var neonPath = new WpfPath { Data = badgeGeo, Stroke = neon, StrokeThickness = 4.5, StrokeStartLineCap = PenLineCap.Round, StrokeEndLineCap = PenLineCap.Round, StrokeLineJoin = PenLineJoin.Round, RenderTransform = btg };
                    if (animated)
                    {
                        var neonClip = new RectangleGeometry(new Rect(-24, -28, Math.Max(0, 46.0 * _artPower), 40));
                        neonPath.Clip = neonClip;
                        neonPath.Opacity = Math.Min(1.0, _artPower * 4.0);
                        _heroNeonClip = neonClip;
                        _heroNeonPath = neonPath;
                    }
                    tier.Children.Add(neonPath);
                }
            }
            stackGroup.Children.Add(tier);
        }
        root.Children.Add(stackGroup);
        target.Children.Add(root);
    }

    private BitmapImage? LoadLogo(string relativePath, bool mono = false)
    {
        var key = mono ? $"{relativePath}_{(_light ? "light" : "dark")}.png" : relativePath;
        if (_iconCache.TryGetValue(key, out var cached)) return cached;
        try
        {
            var bmp = new BitmapImage();
            bmp.BeginInit();
            bmp.UriSource = new Uri($"pack://application:,,,/{key}", UriKind.Absolute);
            bmp.CacheOption = BitmapCacheOption.OnLoad;
            bmp.EndInit();
            bmp.Freeze();
            _iconCache[key] = bmp;
            return bmp;
        }
        catch { return null; }
    }

    private FrameworkElement BuildIconElement(string logoResource, bool mono, bool whitePlate = false)
    {
        var img = new WpfImage
        {
            Source = LoadLogo(logoResource, mono),
            Width = whitePlate ? 22 : 28,
            Height = whitePlate ? 22 : 28,
            VerticalAlignment = VerticalAlignment.Center,
            HorizontalAlignment = System.Windows.HorizontalAlignment.Center,
            SnapsToDevicePixels = true
        };
        RenderOptions.SetBitmapScalingMode(img, BitmapScalingMode.Fant);
        if (!whitePlate) return img;
        return new Border
        {
            Width = 28, Height = 28, CornerRadius = new CornerRadius(8),
            Background = Brushes.White, VerticalAlignment = VerticalAlignment.Center,
            Child = img
        };
    }

    private async Task RefreshAppsAsync()
    {
        if (_refreshingApps) return;
        _refreshingApps = true;
        try
        {
            var apps = await Task.Run(() => ProxyEngine.DesktopApps.Select(ProxyEngine.DetectDesktopApp).ToArray());
            if (_detectedApps is not null && _detectedApps.SequenceEqual(apps)) return;
            _detectedApps = apps;
            if (!_webTab) RenderServices();
        }
        catch (Exception ex) { Debug.WriteLine(ex.Message); }
        finally { _refreshingApps = false; }
    }

    private void RenderServices()
    {
        ServiceList.Children.Clear();
        var border = Hex(_light ? "#D8DFEB" : "#272E39");
        var ink = Hex(_light ? "#141A25" : "#F2F4F8");
        var muted = Hex(_light ? "#536179" : "#9AA4B6");
        var secondaryBg = Hex(_light ? "#E4E9F2" : "#2A303C");
        var accentTintBg = Tint(30);
        var accentFg = AccentColor(AccentIndex);

        if (!_webTab)
        {
            // Desktop Windows Apps tab — auto-detects installed PC apps (.exe + Store MSIX!)
            var apps = ProxyEngine.DesktopApps;
            for (int i = 0; i < apps.Length; i++)
            {
                var app = apps[i];
                var detected = _detectedApps?[i] ?? new DetectedApp(null, null);
                if (i > 0) ServiceList.Children.Add(new Border { Height = 1, Margin = new Thickness(54, 0, 14, 0), Background = border, Opacity = 0.7 });

                var row = new Grid { Margin = new Thickness(6, 9, 8, 9), MinHeight = 44 };
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

                row.Children.Add(BuildIconElement(app.LogoResource, app.Mono, app.WhitePlate));

                var info = new StackPanel { Margin = new Thickness(12, 0, 8, 0), VerticalAlignment = VerticalAlignment.Center };
                info.Children.Add(new TextBlock { Text = app.Title, Foreground = ink, FontWeight = FontWeights.SemiBold, FontSize = 16 });
                if (!detected.IsInstalled)
                    info.Children.Add(new TextBlock { Text = T("Не установлено", "Not installed"), Foreground = muted, FontSize = 12, Margin = new Thickness(0, 1, 0, 0) });
                Grid.SetColumn(info, 1); row.Children.Add(info);

                bool isInstall = !detected.IsInstalled;
                var btn = new System.Windows.Controls.Button
                {
                    Content = isInstall ? T("Установить", "Install") : T("Открыть", "Open"),
                    Style = (Style)FindResource("PillButton"),
                    Height = 34, MinWidth = _ru ? 104 : 92, Padding = new Thickness(12, 0, 12, 0),
                    Background = isInstall ? accentTintBg : Hex(_light ? "#FFFFFF" : "#1C2028"),
                    Foreground = isInstall ? accentFg : ink,
                    FontSize = 14
                };
                btn.IsEnabled = _detectedApps is not null;
                btn.Click += (_, _) => _engine.OpenDesktopApp(app, detected);
                Grid.SetColumn(btn, 2); row.Children.Add(btn);
                ServiceList.Children.Add(row);
            }
            return;
        }

        // Web Services tab
        var sites = ProxyEngine.WebServices;
        for (int i = 0; i < sites.Length; i++)
        {
            var site = sites[i];
            if (i > 0) ServiceList.Children.Add(new Border { Height = 1, Margin = new Thickness(54, 0, 14, 0), Background = border, Opacity = 0.7 });

            var row = new Grid { Margin = new Thickness(6, 9, 8, 9), MinHeight = 44 };
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            row.Children.Add(BuildIconElement(site.LogoResource, site.Mono));

            var info = new StackPanel { Margin = new Thickness(12, 0, 8, 0), VerticalAlignment = VerticalAlignment.Center };
            info.Children.Add(new TextBlock { Text = site.Title, Foreground = ink, FontWeight = FontWeights.SemiBold, FontSize = 16 });
            info.Children.Add(new TextBlock { Text = site.Url, Foreground = muted, FontSize = 12, Margin = new Thickness(0, 1, 0, 0) });
            Grid.SetColumn(info, 1); row.Children.Add(info);

            var btn = new System.Windows.Controls.Button
            {
                Content = T("Открыть", "Open"),
                Style = (Style)FindResource("PillButton"),
                Height = 34, MinWidth = _ru ? 104 : 92, Padding = new Thickness(12, 0, 12, 0),
                Background = secondaryBg, Foreground = ink, FontSize = 14
            };
            btn.Click += (_, _) => _engine.OpenUrl(site.Url);
            Grid.SetColumn(btn, 2); row.Children.Add(btn);
            ServiceList.Children.Add(row);
        }
    }

    private void PlayEntrance()
    {
        var easeOut = new CubicEase { EasingMode = EasingMode.EaseOut };
        var strokeEase = new CubicEase { EasingMode = EasingMode.EaseInOut };
        var flyEase = new CubicEase { EasingMode = EasingMode.EaseInOut };

        const double startScale = 3.35;
        double logoPx = 30.0 * startScale;
        double centerX = Math.Max(0, (ActualWidth / 2.0) - (logoPx / 2.0) - 17.0);
        double centerY = Math.Max(0, (ActualHeight / 2.0) - (logoPx / 2.0) - 24.0);
        LogoShift.X = centerX; LogoShift.Y = centerY;

        Dispatcher.BeginInvoke(System.Windows.Threading.DispatcherPriority.Render, () =>
        {
            var logoFade = new DoubleAnimation(0, 1, TimeSpan.FromSeconds(0.32)) { BeginTime = TimeSpan.FromSeconds(0.06), EasingFunction = easeOut };
            var pop = new DoubleAnimation(2.85, startScale, TimeSpan.FromSeconds(0.38)) { BeginTime = TimeSpan.FromSeconds(0.06), EasingFunction = easeOut };
            EntranceLogo.BeginAnimation(OpacityProperty, logoFade);
            LogoScale.BeginAnimation(ScaleTransform.ScaleXProperty, pop);
            LogoScale.BeginAnimation(ScaleTransform.ScaleYProperty, pop);

            void AnimateStroke(WpfPath path, double fromDash, double startSec, double durSec) =>
                path.BeginAnimation(Shape.StrokeDashOffsetProperty, new DoubleAnimation(fromDash, 0, TimeSpan.FromSeconds(durSec)) { BeginTime = TimeSpan.FromSeconds(startSec), EasingFunction = strokeEase });

            AnimateStroke(Stroke1, 10.0, 0.22, 0.68);
            AnimateStroke(Stroke2, 7.5, 0.44, 0.62);
            AnimateStroke(Stroke3, 4.8, 0.64, 0.54);

            var wordFade = new DoubleAnimationUsingKeyFrames();
            wordFade.KeyFrames.Add(new LinearDoubleKeyFrame(0, KeyTime.FromTimeSpan(TimeSpan.FromSeconds(0.84))));
            wordFade.KeyFrames.Add(new EasingDoubleKeyFrame(1, KeyTime.FromTimeSpan(TimeSpan.FromSeconds(1.26)), easeOut));
            wordFade.KeyFrames.Add(new LinearDoubleKeyFrame(1, KeyTime.FromTimeSpan(TimeSpan.FromSeconds(1.48))));
            wordFade.KeyFrames.Add(new EasingDoubleKeyFrame(0, KeyTime.FromTimeSpan(TimeSpan.FromSeconds(1.78)), easeOut));
            EntranceWordmark.BeginAnimation(OpacityProperty, wordFade);
            WordmarkShift.BeginAnimation(TranslateTransform.YProperty, new DoubleAnimation(18, 0, TimeSpan.FromSeconds(0.46)) { BeginTime = TimeSpan.FromSeconds(0.84), EasingFunction = easeOut });

            var bgFade = new DoubleAnimation(1, 0, TimeSpan.FromSeconds(0.56)) { BeginTime = TimeSpan.FromSeconds(1.52), EasingFunction = easeOut };
            bgFade.Completed += (_, _) => EntranceOverlay.Visibility = Visibility.Collapsed;
            LogoShift.BeginAnimation(TranslateTransform.XProperty, new DoubleAnimation(centerX, 0, TimeSpan.FromSeconds(0.62)) { BeginTime = TimeSpan.FromSeconds(1.48), EasingFunction = flyEase });
            LogoShift.BeginAnimation(TranslateTransform.YProperty, new DoubleAnimation(centerY, 0, TimeSpan.FromSeconds(0.62)) { BeginTime = TimeSpan.FromSeconds(1.48), EasingFunction = flyEase });
            LogoScale.BeginAnimation(ScaleTransform.ScaleXProperty, new DoubleAnimation(startScale, 1.0, TimeSpan.FromSeconds(0.62)) { BeginTime = TimeSpan.FromSeconds(1.48), EasingFunction = flyEase });
            LogoScale.BeginAnimation(ScaleTransform.ScaleYProperty, new DoubleAnimation(startScale, 1.0, TimeSpan.FromSeconds(0.62)) { BeginTime = TimeSpan.FromSeconds(1.48), EasingFunction = flyEase });
            EntranceBackdrop.BeginAnimation(OpacityProperty, bgFade);
        });
    }

    private void EntranceOverlay_Click(object sender, MouseButtonEventArgs e) => EntranceOverlay.Visibility = Visibility.Collapsed;
    private void Header_MouseLeftButtonDown(object sender, MouseButtonEventArgs e) { if (e.ButtonState == MouseButtonState.Pressed) DragMove(); }
    private void BtnMin_Click(object sender, RoutedEventArgs e) => WindowState = WindowState.Minimized;
    private void BtnClose_Click(object sender, RoutedEventArgs e) => Hide();
    protected override void OnClosing(CancelEventArgs e) { if (!_exiting) { e.Cancel = true; Hide(); return; } base.OnClosing(e); }

    private void BtnPrefs_Click(object sender, RoutedEventArgs e) { _settingsTab = 0; OptionsScroll.ScrollToTop(); NavigateTo("settings"); }
    private void OpenRoutingPage_Click(object sender, RoutedEventArgs e) { _settingsTab = 1; OptionsScroll.ScrollToTop(); NavigateTo("settings"); }
    private void OpenLook_Click(object sender, RoutedEventArgs e) { _settingsTab = 2; OptionsScroll.ScrollToTop(); NavigateTo("settings"); }
    private void BtnHelp_Click(object sender, RoutedEventArgs e) => NavigateTo("help");
    private void BtnBack_Click(object sender, RoutedEventArgs e) => NavigateTo("home");

    private void STabProxy_Click(object sender, RoutedEventArgs e) { _settingsTab = 0; OptionsScroll.ScrollToTop(); UpdateSettingsView(); }
    private void STabRoutes_Click(object sender, RoutedEventArgs e) { _settingsTab = 1; OptionsScroll.ScrollToTop(); UpdateSettingsView(); }
    private void STabStyle_Click(object sender, RoutedEventArgs e) { _settingsTab = 2; OptionsScroll.ScrollToTop(); UpdateSettingsView(); }
    private void FmtRelay_Click(object sender, RoutedEventArgs e) { _compactLink = true; UpdateSettingsView(); }
    private void FmtUrl_Click(object sender, RoutedEventArgs e) { _compactLink = false; UpdateSettingsView(); }

    private void AutoStart_Changed(object sender, RoutedEventArgs e)
    {
        if (_syncingToggles) return;
        ProxyEngine.SetAutoStart(ChkAutoStart.IsChecked == true);
    }

    private async void WhereToggle_Changed(object sender, RoutedEventArgs e)
    {
        if (_syncingToggles || _busy) return;
        await ApplySettingsAsync(false);
    }

    private void BtnCopyLink_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var text = _engine.ExportLink(_compactLink);
            System.Windows.Clipboard.SetText(text);
            BtnCopyLink.Content = T("Скопировано!", "Copied!");
            _ = Task.Delay(1600).ContinueWith(_ => Dispatcher.Invoke(() => BtnCopyLink.Content = T("Копировать", "Copy link")));
        }
        catch { }
    }

    private void BtnExportFile_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var text = _engine.ExportLink(_compactLink);
            var dlg = new Microsoft.Win32.SaveFileDialog { FileName = "relay-link.txt", Filter = "Text file|*.txt" };
            if (dlg.ShowDialog() == true)
            {
                File.WriteAllText(dlg.FileName, text);
                BtnExportFile.Content = T("Сохранено!", "Saved!");
                _ = Task.Delay(1600).ContinueWith(_ => Dispatcher.Invoke(() => BtnExportFile.Content = T("Сохранить", "Save file")));
            }
        }
        catch { }
    }

    private void ThemeDark_Click(object sender, MouseButtonEventArgs e) { _light = false; _engine.SaveUi(_ru, _light); ApplyTheme(); }
    private void ThemeLight_Click(object sender, MouseButtonEventArgs e) { _light = true; _engine.SaveUi(_ru, _light); ApplyTheme(); }
    private void LangRu_Click(object sender, RoutedEventArgs e) { _ru = true; _engine.SaveUi(_ru, _light); ApplyLanguage(); }
    private void LangEn_Click(object sender, RoutedEventArgs e) { _ru = false; _engine.SaveUi(_ru, _light); ApplyLanguage(); }

    private async void BtnApplySettings_Click(object sender, RoutedEventArgs e) => await ApplySettingsAsync(true);

    private async Task ApplySettingsAsync(bool includeDomains)
    {
        if (_busy) return;
        var current = _engine.Routes;
        var next = new RoutingPrefs
        {
            SystemProxy = ChkSystemProxy.IsChecked == true,
            TelegramProxy = ChkTelegramProxy.IsChecked == true,
            DiscordVoice = ChkDiscordVoice.IsChecked == true,
            Bypass = includeDomains ? ChkBypass.IsChecked == true : current.Bypass,
            Selective = includeDomains ? RbSelective.IsChecked == true : current.Selective,
            Force = includeDomains ? TxtForce.Text.Trim() : current.Force,
            Direct = includeDomains ? TxtDirect.Text.Trim() : current.Direct,
        };
        bool ok = await RunChangeAsync(() => _engine.ApplyRoutes(next), T("Применяем…", "Applying…"));
        if (!ok)
        {
            _syncingToggles = true;
            ChkSystemProxy.IsChecked = current.SystemProxy;
            ChkTelegramProxy.IsChecked = current.TelegramProxy;
            ChkDiscordVoice.IsChecked = current.DiscordVoice;
            _syncingToggles = false;
            System.Windows.MessageBox.Show(this, _error, "Relay", MessageBoxButton.OK, MessageBoxImage.Warning);
        }
        else if (includeDomains && _page == "settings" && _settingsTab == 1) NavigateTo("home");
    }

    private async Task<bool> RunChangeAsync(Action change, string status)
    {
        if (_busy) return false;
        _busy = true; _busyText = status; _error = ""; UpdateHero();
        try { await Task.Run(change); return true; }
        catch (FormatException) { _error = T("Проверьте домены в правилах.", "Check the domains in your rules."); }
        catch (Exception) { _error = T("Не удалось применить изменения.", "Could not apply changes."); }
        finally { _busy = false; _busyText = null; UpdateHero(); }
        return false;
    }

    private void TabApps_Click(object sender, RoutedEventArgs e) { _webTab = false; UpdateTabAppearance(); CatalogScroll.ScrollToTop(); RenderServices(); }
    private void TabWeb_Click(object sender, RoutedEventArgs e) { _webTab = true; UpdateTabAppearance(); CatalogScroll.ScrollToTop(); RenderServices(); }
    private void BtnOpenUrl_Click(object sender, RoutedEventArgs e) => _engine.OpenUrl(TxtWebUrl.Text);
    private void TxtWebUrl_KeyDown(object sender, System.Windows.Input.KeyEventArgs e) { if (e.Key == Key.Enter) _engine.OpenUrl(TxtWebUrl.Text); }

    private void ProxyTitle_Click(object sender, MouseButtonEventArgs e) { if (!_busy) OpenEditor(); }
    private async void BtnConnect_Click(object sender, RoutedEventArgs e) => await ToggleConnectionAsync();
    private async void BtnCheck_Click(object sender, RoutedEventArgs e) => await RunConnectAsync();

    private async Task ToggleConnectionAsync()
    {
        if (_checkCts is not null)
        {
            _busyText = T("Отключаем…", "Disconnecting…");
            _checkCts.Cancel();
            UpdateHero();
            return;
        }
        if (_busy) return;
        if (_engine.Proxy is null) { RestoreWindow(); OpenEditor(); return; }
        if (_engine.Paused || !_engine.IsRunning) await RunConnectAsync();
        else await RunChangeAsync(_engine.Disconnect, T("Отключаем…", "Disconnecting…"));
    }

    private async Task RunConnectAsync(bool boot = false)
    {
        if (_busy || _engine.Proxy is null) return;
        using var cts = new CancellationTokenSource();
        _checkCts = cts;
        _busy = true; _error = ""; UpdateHero();
        try
        {
            await Task.Run(() => boot ? _engine.ConnectOnBootAsync(cts.Token)
                                     : _engine.ConnectOrCheckAsync(externalCt: cts.Token));
        }
        catch (Exception ex) { if (!cts.IsCancellationRequested) _error = FriendlyError(ex); }
        finally
        {
            if (cts.IsCancellationRequested)
            {
                try { await Task.Run(_engine.Disconnect); }
                catch { _error = T("Ошибка отключения.", "Disconnect failed."); }
            }
            _checkCts = null;
            _busy = false; _busyText = null; UpdateHero();
        }
    }

    private string FriendlyError(Exception ex) => ex switch
    {
        OperationCanceledException or TimeoutException => T("Сервер не ответил вовремя.", "Server timed out."),
        FileNotFoundException => T("Не найден relay-net.exe рядом с программой.", "relay-net.exe not found."),
        _ => T("Не удалось подключиться. Проверьте ссылку и сеть.", "Could not connect. Check the link and network.")
    };

    private void OpenEditor()
    {
        _selectedScheme = _engine.Proxy?.Scheme ?? "https";
        _inputValue = "";
        _syncingInput = true; AddressHidden.Password = ""; AddressVisible.Text = ""; _syncingInput = false;
        EditorTitle.Text = _engine.Proxy is null ? T("Добавить прокси", "Add proxy") : T("Заменить прокси", "Replace proxy");
        EditorError.Visibility = Visibility.Collapsed;
        EditorProgress.Visibility = Visibility.Collapsed;
        BtnForget.Visibility = _engine.Proxy is null ? Visibility.Collapsed : Visibility.Visible;
        BtnSave.IsEnabled = true;
        UpdateProtocolButtons();
        EditorOverlay.Visibility = Visibility.Visible;
    }

    private void EditorClose_Click(object sender, RoutedEventArgs e) { if (_busy) _engine.CancelCheck(); EditorOverlay.Visibility = Visibility.Collapsed; }
    private void Proto_Click(object sender, RoutedEventArgs e) { _selectedScheme = (string)((System.Windows.Controls.Button)sender).Tag; UpdateProtocolButtons(); }
    private void DetectScheme(string text)
    {
        var t = text.Trim().ToLowerInvariant();
        if (t.StartsWith("relay://v1/") || t.StartsWith("https://")) _selectedScheme = "https";
        else if (t.StartsWith("socks5")) _selectedScheme = "socks5";
        else if (t.StartsWith("http://")) _selectedScheme = "http";
        UpdateProtocolButtons();
    }
    private void AddressHidden_PasswordChanged(object sender, RoutedEventArgs e) { if (!_syncingInput) { _inputValue = AddressHidden.Password; DetectScheme(_inputValue); } }
    private void AddressVisible_TextChanged(object sender, TextChangedEventArgs e) { if (!_syncingInput) { _inputValue = AddressVisible.Text; DetectScheme(_inputValue); } }
    private void BtnEye_Click(object sender, RoutedEventArgs e)
    {
        bool show = AddressVisible.Visibility != Visibility.Visible;
        _syncingInput = true;
        if (show) { AddressVisible.Text = AddressHidden.Password; AddressHidden.Visibility = Visibility.Collapsed; AddressVisible.Visibility = Visibility.Visible; }
        else { AddressHidden.Password = AddressVisible.Text; AddressVisible.Visibility = Visibility.Collapsed; AddressHidden.Visibility = Visibility.Visible; }
        _syncingInput = false;
    }
    private void BtnImportFile_Click(object sender, RoutedEventArgs e)
    {
        var dlg = new Microsoft.Win32.OpenFileDialog { Filter = "Text files|*.txt;*.*" };
        if (dlg.ShowDialog() == true)
        {
            var content = File.ReadAllText(dlg.FileName).Trim();
            _inputValue = content;
            _syncingInput = true; AddressHidden.Password = content; AddressVisible.Text = content; _syncingInput = false;
            DetectScheme(content);
        }
    }
    private async void BtnForget_Click(object sender, RoutedEventArgs e)
    {
        if (await RunChangeAsync(_engine.Forget, T("Удаляем…", "Removing…"))) EditorOverlay.Visibility = Visibility.Collapsed;
    }
    private async void BtnSave_Click(object sender, RoutedEventArgs e)
    {
        if (_busy) return;
        if (string.IsNullOrWhiteSpace(_inputValue))
        {
            EditorError.Text = T("Вставьте ссылку прокси.", "Paste a proxy link.");
            EditorError.Visibility = Visibility.Visible;
            return;
        }
        _busy = true; EditorError.Visibility = Visibility.Collapsed; EditorProgress.Visibility = Visibility.Visible; BtnSave.IsEnabled = false; UpdateHero();
        try
        {
            var cfg = await Task.Run(() => ProxyEngine.ParseLink(_inputValue, _selectedScheme));
            await _engine.SaveAndConnectAsync(cfg);
            EditorOverlay.Visibility = Visibility.Collapsed; _error = "";
        }
        catch (Exception ex) { EditorError.Text = FriendlyError(ex); EditorError.Visibility = Visibility.Visible; }
        finally { _busy = false; EditorProgress.Visibility = Visibility.Collapsed; BtnSave.IsEnabled = true; UpdateHero(); }
    }
}
