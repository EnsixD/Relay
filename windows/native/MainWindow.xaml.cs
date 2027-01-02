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
using WpfImage = System.Windows.Controls.Image;
using WpfPath = System.Windows.Shapes.Path;

namespace Relay;

using Button = System.Windows.Controls.Button;
using TextBox = System.Windows.Controls.TextBox;
using CheckBox = System.Windows.Controls.CheckBox;
using Panel = System.Windows.Controls.Panel;
using Orientation = System.Windows.Controls.Orientation;
using HorizontalAlignment = System.Windows.HorizontalAlignment;
using VerticalAlignment = System.Windows.VerticalAlignment;
using Brushes = System.Windows.Media.Brushes;
using Color = System.Windows.Media.Color;
using ColorConverter = System.Windows.Media.ColorConverter;
using Path = System.IO.Path;
using Viewbox = System.Windows.Controls.Viewbox;
public partial class MainWindow : Window
{
    private readonly ProxyEngine _engine = ProxyEngine.Instance;
    private readonly NotifyIcon _tray;
    private readonly Dictionary<string, BitmapImage> _iconCache = new();
    private bool _ru;
    private bool _light;
    private static readonly (string Ru, string En, string Night, string Day)[] Palettes =
    [
        ("Синий", "Blue", "#AABCF1", "#245BC1"), ("Мята", "Mint", "#63DFBE", "#00755E"),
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
    private string _page = "home";
    private bool _busy;
    private bool _exiting;
    private string _error = "";

    private TrayMenuWindow? _trayMenu;
    private readonly bool _startedInTray;
    private CancellationTokenSource? _checkCts;
    private string? _busyText;
    private bool _refreshingApps;
    private long _lastAppRefresh;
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

        PaintShell();
        UpdateHero();
        Activated += (_,_) => _ = RefreshAppsAsync();
        var timer = new System.Windows.Threading.DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
        timer.Tick += (_,_) => { if (_elapsed != null && IsVisible) _elapsed.Text=Elapsed(); };
        timer.Start();
        Closed += (_,_) => timer.Stop();
        PreviewKeyDown += (_,e) =>
        {
            if (e.Key != Key.Escape || _busy) return;
            Go(_page is "connection" or "rules" or "look" or "help" ? "settings" : "home");
            e.Handled = true;
        };
        _engine.ConnectionDropped += () => Dispatcher.BeginInvoke(UpdateHero);

        if (_startedInTray && _engine.Proxy is not null && !_engine.Paused && !_engine.IsRunning)
            _ = RunConnectAsync(boot: true);

        Loaded += (_, _) =>
        {
            _ = RefreshAppsAsync();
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
    private async Task RefreshAppsAsync()
    {
        if (_refreshingApps || (_detectedApps != null && Environment.TickCount64 - _lastAppRefresh < 3000)) return;
        _refreshingApps = true;
        try
        {
            var apps = await Task.Run(ProxyEngine.DetectDesktopApps);
            _lastAppRefresh = Environment.TickCount64;
            if (_detectedApps is not null && _detectedApps.SequenceEqual(apps)) return;
            _detectedApps = apps;
            _nativeIcons = await Task.Run(() => ReadNativeIcons(apps));
            if (_page is "apps" or "favorites") Catalog();
            else if (_page=="home") RefreshShortcuts();
        }
        catch (Exception ex) { Debug.WriteLine(ex.Message); }
        finally { _refreshingApps = false; }
    }
    private void Header_MouseLeftButtonDown(object sender, MouseButtonEventArgs e) { if (e.ButtonState == MouseButtonState.Pressed) DragMove(); }
    protected override void OnClosing(CancelEventArgs e) { if (!_exiting) { e.Cancel = true; Hide(); return; } base.OnClosing(e); }
    private async Task<bool> RunChangeAsync(Action change, string status)
    {
        if (_busy) return false;
        _busy = true; _busyText = status; _error = ""; UpdateHero();
        try { await Task.Run(change); return true; }
        catch (ProxyEngine.ProxyReleaseException) { _error = T("Не удалось вернуть настройки прокси Windows. Повторите отключение.", "Could not restore the Windows proxy. Try disconnecting again."); }
        catch (FormatException) { _error = T("Проверьте домены в правилах.", "Check the domains in your rules."); }
        catch (Exception) { _error = T("Не удалось применить изменения.", "Could not apply changes."); }
        finally { _busy = false; _busyText = null; UpdateHero(); }
        return false;
    }

    private async Task ToggleConnectionAsync()
    {
        if (_checkCts is not null)
        {
            _busyText = T("Отменяем…", "Cancelling…");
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
        bool checkingLiveSession = Live;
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
            if (cts.IsCancellationRequested && !checkingLiveSession)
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
    private SolidColorBrush Ink => Hex(_light ? "#141A25" : "#F1F1F5");
    private SolidColorBrush Muted => Hex(_light ? "#536179" : "#A3A5B1");
    private SolidColorBrush Surface => Hex(_light ? "#FFFFFF" : "#191B20");
    private SolidColorBrush Line => Hex(_light ? "#D8DFEB" : "#292B32");
    private SolidColorBrush Accent => AccentColor(AccentIndex);
    private SolidColorBrush Danger => Hex(_light ? "#B12A45" : "#F8A2A9");
    private bool Live => _engine.IsRunning && !_engine.Paused && !string.IsNullOrEmpty(_engine.LastIp);
    private readonly Stopwatch _uptime = new();
    private TextBlock? _elapsed;
    private readonly string[] _pages = ["home","apps","sites","settings"];
    private readonly string[] _icons = ["house","layout_grid","globe","settings"];
    private string[] Titles => [T("Главная","Home"), T("Приложения","Apps"), T("Сайты","Sites"), T("Настройки","Settings")];
    private string[] Favorites => _engine.Ui.Favorites ?? ["ChatGPT","Claude","Telegram","Discord","YouTube"];

    private static StackPanel Row(params UIElement[] children)
    {
        var row = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center };
        foreach (var child in children) row.Children.Add(child);
        return row;
    }

    private static Grid Pair(UIElement left, UIElement right)
    {
        var grid = new Grid();
        grid.ColumnDefinitions.Add(new ColumnDefinition());
        grid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        Grid.SetColumn(right, 1);
        grid.Children.Add(left);
        grid.Children.Add(right);
        return grid;
    }

    private TextBlock Label(string text, double size = 14, SolidColorBrush? color = null, bool bold = false, double gap = 0) =>
        new() { Text = text, FontSize = size, Foreground = color ?? Ink, FontWeight = bold ? FontWeights.SemiBold : FontWeights.Normal,
            Margin = new Thickness(gap,0,0,0), VerticalAlignment = VerticalAlignment.Center, TextTrimming = TextTrimming.CharacterEllipsis };

    private FrameworkElement Glyph(string key, double size, SolidColorBrush? brush = null)
    {
        var planet = key == "planet";
        var n = planet ? 80 : 24;
        var panel = new Canvas { Width = n, Height = n };
        var shape = new WpfPath { Data = (Geometry)FindResource("icon_" + key), StrokeLineJoin = PenLineJoin.Round,
            StrokeStartLineCap = PenLineCap.Round, StrokeEndLineCap = PenLineCap.Round, StrokeThickness = 1.85 };
        if (planet) shape.Fill = brush ?? Accent;
        else shape.Stroke = brush ?? Muted;
        if (key is "settings" or "house") shape.RenderTransform = new ScaleTransform(1.111, 1, 12, 12);
        panel.Children.Add(shape);
        return new Viewbox { Child = panel, Width = size, Height = size, VerticalAlignment = VerticalAlignment.Center };
    }

    private Button ActionButton(object content, Action? click, bool filled = false, bool primary = false)
    {
        var button = new Button { Style = (Style)FindResource("Action"), Content = content, FontSize = 14,
            FontWeight = FontWeights.SemiBold, Padding = new Thickness(15,10,15,10), VerticalAlignment = VerticalAlignment.Center,
            Foreground = primary ? (_light ? Brushes.White : Hex("#131924")) : Ink,
            Background = primary ? Accent : filled ? Surface : Brushes.Transparent };
        if (click != null) button.Click += (_,e) => { e.Handled = true; click(); };
        return button;
    }

    private Button IconButton(string id, string hint, Action click)
    {
        var b = ActionButton(Glyph(id,18),click);
        b.ToolTip = hint;
        System.Windows.Automation.AutomationProperties.SetName(b,hint);
        b.Padding = new Thickness(9);
        return b;
    }

    private static void Add(Panel target, FrameworkElement child, double top = 0, bool center = false)
    {
        child.Margin = new Thickness(0,top,0,0);
        if (center) child.HorizontalAlignment = HorizontalAlignment.Center;
        target.Children.Add(child);
    }

    private void PaintShell()
    {
        Frame.Background = Hex(_light ? "#F2F4F9" : "#0E0F12");
        Rail.Background = Hex(_light ? "#FAFBFE" : "#141519");
        Frame.BorderBrush = Rail.BorderBrush = Line;
        Marker.Background = Accent;
        Resources["AccentBrush"] = Accent;
        Resources["OnAccentBrush"] = _light ? Brushes.White : Hex("#182031");
        Resources["SwitchTrackOffBrush"] = Line;
        Resources["SwitchThumbOffBrush"] = Muted;
        Brand.Children.Clear();
        var logo = Glyph("planet",36);
        logo.Margin = new Thickness(21,0,9,0);
        Brand.Children.Add(logo);
        Brand.Children.Add(Label("Relay",23,Ink,true));
        Controls.Children.Clear();
        foreach (var (geo, name, click) in new (string,string,Action)[] {
            ("GeoMin",T("Свернуть","Minimize"), () => WindowState = WindowState.Minimized),
            ("GeoClose",T("Скрыть","Hide"), Hide) })
        {
            var b = ActionButton(new WpfPath { Data = (Geometry)FindResource(geo), Stroke = Muted,
                StrokeThickness = 1.7, Stretch = Stretch.Fill, Width = 12, Height = geo == "GeoMin" ? 2 : 12 },click);
            b.Width = 38; b.Height = 34; b.Padding = new Thickness(0); b.ToolTip = name;
            Controls.Children.Add(b);
        }
        PaintNav(false);
    }

    private void PaintNav(bool animate)
    {
        int selected = Math.Max(0, Array.IndexOf(_pages,_page));
        if (_page is "connection" or "rules" or "look" or "help") selected = 3;
        Nav.Children.Clear();
        for (int i=0; i<_pages.Length; i++)
        {
            var id = _pages[i];
            var color = i == selected ? Accent : Muted;
            var b = ActionButton(Row(Glyph(_icons[i],21,color),Label(Titles[i],15,color,i==selected,13)), () => Go(id));
            b.Height = 48;
            b.HorizontalContentAlignment = HorizontalAlignment.Left;
            Nav.Children.Add(b);
        }
        double y = 48 * selected;
        double old = Slide.Y;
        Slide.Y = y;
        Slide.BeginAnimation(TranslateTransform.YProperty, animate ? new DoubleAnimation(old,y,TimeSpan.FromMilliseconds(240))
            { EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut }, FillBehavior = FillBehavior.Stop } : null);
    }

    private string Status => _busy ? _busyText ?? T("Проверяем…","Checking…") :
        Live ? T("Подключено","Connected") : T("Отключено","Disconnected");

    private void UpdateHero()
    {
        if (Live && !_uptime.IsRunning) _uptime.Restart();
        if (!Live && !_busy) _uptime.Reset();
        Footer.Children.Clear();
        Footer.Children.Add(Row(new Ellipse { Width = 7, Height = 7, Fill = _busy ? Accent : Live ?
            Hex(_light ? "#25805B" : "#83D2AB") : Muted }, Label(Status,13,Muted,false,9)));
        if (_page == "home") Home();
    }

    private void Go(string page)
    {
        if (_page == "editor" && _busy) return;
        _elapsed = null;
        _shortcuts = null;
        _page = page;
        PaintNav(true);
        Body.Children.Clear();
        switch (page)
        {
            case "home": Home(); break;
            case "apps": case "sites": case "favorites": Catalog(); break;
            case "settings": case "connection": case "look": case "rules": case "help": Settings(); break;
        }
        Body.BeginAnimation(OpacityProperty,new DoubleAnimation(.35,1,TimeSpan.FromMilliseconds(180)));
    }

    private StackPanel Page(string name, string? back = null)
    {
        Body.Children.Clear();
        var list = new StackPanel { Margin = new Thickness(10,6,10,18) };
        var scroll = new ScrollViewer { Content = list, VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
            HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled, PanningMode = PanningMode.VerticalOnly };
        Body.Children.Add(scroll);
        var title = Label(name,25,Ink,true);
        Add(list,back == null ? title : Row(IconButton("arrow_left",T("Назад","Back"),()=>Go(back)),title));
        Add(list,new Border(),14);
        return list;
    }

    private Grid Sky(double width)
    {
        var grid = new Grid { Width = width, Height = width * .58 };
        grid.Background = new RadialGradientBrush(Tint(26).Color, Tint(0).Color);
        grid.Children.Add(Glyph("planet",width*.415));
        foreach (var (x,y,n) in new[] { (-.33,-.073,8),(.32,.08,10),(-.23,.14,5),(.22,-.18,4) })
        {
            grid.Children.Add(new WpfPath { Data = Geometry.Parse("M5 0Q5.5 4.5 10 5Q5.5 5.5 5 10Q4.5 5.5 0 5Q4.5 4.5 5 0Z"),
                Stretch = Stretch.Fill, Fill = Tint(160), Width = n, Height = n, RenderTransform = new TranslateTransform(x*width,y*width) });
        }
        return grid;
    }

    private void Home()
    {
        Body.Children.Clear();
        var area = new Grid();
        area.RowDefinitions.Add(new RowDefinition());
        area.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        Body.Children.Add(area);
        var hero = new StackPanel { VerticalAlignment = VerticalAlignment.Center, HorizontalAlignment = HorizontalAlignment.Center };
        area.Children.Add(hero);
        var sky = new Viewbox { Child = Sky(280), MaxHeight = 170, StretchDirection = StretchDirection.DownOnly };
        void FitPlanet() => sky.MaxHeight = Math.Clamp(Body.ActualHeight - 360, 92, 170);
        sky.Loaded += (_,_) => FitPlanet();
        area.SizeChanged += (_,_) => FitPlanet();
        Add(hero,sky,0,true);
        var p = _engine.Proxy;
        _elapsed = null;
        if (p == null)
        {
            Add(hero,Label(T("Добавьте прокси","Add a proxy"),26,Ink,true),10,true);
            Add(hero,Label("Relay   ·   HTTP   ·   HTTPS   ·   SOCKS5",14,Muted),9,true);
            var manual = ActionButton(T("Ввести вручную","Enter manually"),OpenEditor,true);
            manual.Margin = new Thickness(10,0,0,0);
            Add(hero,Row(ActionButton(Row(Glyph("clipboard",17,_light ? Brushes.White : Hex("#131924")),
                Label(T("Из буфера обмена","Paste from clipboard"),14,_light ? Brushes.White : Hex("#131924"),true,9)),Paste,false,true),manual),25,true);
        }
        else
        {
            var title = Label(_engine.ProxyName.Length > 0 ? _engine.ProxyName : p.Server,26,Ink,true);
            title.MaxWidth = 340;
            var edit = ActionButton(Row(title,Glyph("pencil",16)), OpenEditor);
            title.Margin = new Thickness(22,0,10,0);
            edit.Padding = new Thickness(6);
            edit.IsEnabled = !_busy;
            Add(hero,edit,0,true);
            var parts = new List<string> { p.Scheme.ToUpperInvariant() };
            if (Live) parts.Add($"{_engine.LastMs} {T("мс","ms")}");
            if (_engine.Port>0) parts.Add($"127.0.0.1:{_engine.Port}");
            Add(hero,Label(string.Join("   ·   ",parts),14,Muted),3,true);
            var text = _checkCts != null ? T("Отменить","Cancel") : _engine.IsRunning && !_engine.Paused ? T("Отключиться","Disconnect") : T("Подключиться","Connect");
            var color = Live || _busy ? Ink : _light ? Brushes.White : Hex("#131924");
            var toggle = ActionButton(Row(Glyph("power",18,color),Label(text,15,color,true,9)),()=>_ = ToggleConnectionAsync(),true,!Live && !_busy);
            toggle.IsEnabled = !_busy || _checkCts != null;
            toggle.MinWidth = 172;
            var buttons = Row(toggle);
            if (Live && !_busy) buttons.Children.Add(IconButton("refresh_cw",T("Проверить","Check"),()=>_ = RunConnectAsync()));
            Add(hero,buttons,20,true);
            if (Live && !_busy) Add(hero,_elapsed = Label(Elapsed(),13,Muted),14,true);
        }
        if (_error.Length>0) Add(hero,Label(_error,13,Danger),10,true);

        var quick = new StackPanel { Margin = new Thickness(10,0,10,8) };
        Grid.SetRow(quick,1);
        area.Children.Add(quick);
        Add(quick,new Border { Height=1, Background = Line });
        Add(quick,Pair(Label(T("Быстрый доступ","Quick access"),16,Ink,true),
            IconButton("pencil",T("Изменить","Edit"),()=>Go("favorites"))),10);
        _shortcuts = new() { Rows = 1, Columns = 5 };
        Add(quick,_shortcuts,4);
        RefreshShortcuts();
    }

    private System.Windows.Controls.Primitives.UniformGrid? _shortcuts;
    private void RefreshShortcuts()
    {
        if (_shortcuts is not { } tiles) return;
        tiles.Children.Clear();
        var services = Services().ToArray();
        foreach (var title in Favorites.Take(5))
        {
            var item = Array.Find(services, s=>s.Title==title);
            if (item == null) continue;
            var tile = new StackPanel();
            Add(tile,ServiceIcon(item,44),0,true);
            Add(tile,Label(title,13),8,true);
            var b = ActionButton(tile,()=>Launch(item,true));
            b.Padding = new Thickness(1,8,1,8);
            tiles.Children.Add(b);
        }
        if (tiles.Children.Count == 0) tiles.Children.Add(IconButton("plus",T("Добавить","Add"),()=>Go("favorites")));
    }

    private string Elapsed() => T("Время работы  ","Uptime  ") + _uptime.Elapsed.ToString(@"hh\:mm\:ss");

    private record Service(string Title,string Logo,bool Mono,int Desktop,string? Url);
    private IEnumerable<Service> Services()
    {
        foreach (var web in ProxyEngine.WebServices)
            yield return new(web.Title,web.LogoResource,web.Mono,Array.FindIndex(ProxyEngine.DesktopApps,a=>a.Title==web.Title),web.Url);
        for (int i=0; i<ProxyEngine.DesktopApps.Length; i++)
        {
            var a = ProxyEngine.DesktopApps[i];
            if (!ProxyEngine.WebServices.Any(s=>s.Title==a.Title)) yield return new(a.Title,a.LogoResource,a.Mono,i,null);
        }
    }

    private DetectedApp Installed(Service s) => s.Desktop<0 ? new(null,null) : _detectedApps?[s.Desktop] ?? new(null,null);

    private Border? _launchNotice;

    private void TryLaunch(Action open)
    {
        if (_launchNotice != null) Body.Children.Remove(_launchNotice);
        try { open(); }
        catch (Exception e) when (e is FormatException or Win32Exception or IOException or InvalidOperationException)
        {
            var reason = e is FormatException ? T("Укажите адрес HTTP или HTTPS.", "Enter an HTTP or HTTPS address.")
                : T("Не удалось открыть приложение. Проверьте установку.", "Could not open the app. Check its installation.");
            var notice = new Border
            {
                Background = Surface, BorderBrush = Line, BorderThickness = new Thickness(1),
                CornerRadius = new CornerRadius(11), Padding = new Thickness(15,10,15,10),
                VerticalAlignment = VerticalAlignment.Bottom, HorizontalAlignment = HorizontalAlignment.Center,
                Child = Label(reason,14,Danger), IsHitTestVisible = false
            };
            _launchNotice = notice;
            Body.Children.Add(notice);
            var fade = new DoubleAnimation(1,0,TimeSpan.FromMilliseconds(200)) { BeginTime = TimeSpan.FromSeconds(4) };
            fade.Completed += (_,_) =>
            {
                Body.Children.Remove(notice);
                if (_launchNotice == notice) _launchNotice = null;
            };
            notice.BeginAnimation(OpacityProperty,fade);
        }
    }

    private void Launch(Service s,bool quick = false)
    {
        if (s.Url != null && (_page == "sites" || quick && !Installed(s).IsInstalled)) TryLaunch(() => _engine.OpenUrl(s.Url));
        else if (s.Desktop>=0) TryLaunch(() => _engine.OpenDesktopApp(ProxyEngine.DesktopApps[s.Desktop],Installed(s)));
    }

    private Dictionary<string,BitmapSource> _nativeIcons = new();
    private static Dictionary<string,BitmapSource> ReadNativeIcons(DetectedApp[] apps)
    {
        var icons = new Dictionary<string,BitmapSource>();
        foreach (var app in apps)
        {
            if (app.ExePath is not string exe || icons.ContainsKey(exe)) continue;
            try
            {
                using var icon = System.Drawing.Icon.ExtractAssociatedIcon(exe);
                if (icon != null)
                {
                    var image = System.Windows.Interop.Imaging.CreateBitmapSourceFromHIcon(icon.Handle,Int32Rect.Empty,BitmapSizeOptions.FromEmptyOptions());
                    image.Freeze();
                    icons[exe] = image;
                }
            }
            catch (Exception ex) { Debug.WriteLine(ex.Message); }
        }
        return icons;
    }

    private Border ServiceIcon(Service s,int size)
    {
        BitmapSource? image = _page != "sites" && Installed(s).ExePath is string exe && _nativeIcons.TryGetValue(exe,out var cached)
            ? cached : LoadLogo(s.Logo,s.Mono);
        var side = size*.79;
        return new Border { Background = _light ? Hex("#FDFEFF") : Hex("#22252D"), BorderThickness = new Thickness(1), BorderBrush = Line,
            Width = size, Height = size, CornerRadius = new CornerRadius(size*.28),
            Child = new WpfImage { Source = image, Width = side, Height = side, Stretch = Stretch.Uniform } };
    }

    private TextBox Input(string value = "") => new() { Text = value, Style = (Style)FindResource("ModernInput"),
        CaretBrush = Accent, Foreground = Ink, Background = Surface, BorderBrush = Line };

    private void Catalog()
    {
        bool picking = _page == "favorites", apps = _page == "apps";
        var list = Page(picking ? T("Быстрый доступ","Quick access") : Titles[apps ? 1 : 2],picking ? "home" : null);
        var chosen = Favorites.ToList();
        if (picking) Add(list,Label(T("Выберите до пяти ярлыков в нужном порядке","Choose up to five shortcuts in order"),14,Muted),3);
        if (_page == "sites")
        {
            var url = Input();
            url.ToolTip = T("Адрес сайта","Website address");
            url.KeyDown += (_,e)=> { if (e.Key==Key.Enter) TryLaunch(() => _engine.OpenUrl(url.Text)); };
            var open = ActionButton(T("Открыть","Open"),()=>TryLaunch(() => _engine.OpenUrl(url.Text)),false,true);
            open.Margin = new Thickness(8,0,0,0);
            Add(list,Label(T("Адрес сайта","Website address"),13,Muted),4);
            Add(list,Pair(url,open),7);
            Add(list,new Border(),10);
        }
        var items = Services().Where(s => picking || (apps ? s.Desktop>=0 : s.Url != null));
        var entries = new List<(Service Item,Button Row,TextBlock Rank)>();
        void UpdateSelection()
        {
            foreach (var (item,row,rank) in entries)
            {
                int i = chosen.IndexOf(item.Title);
                row.IsEnabled = i>=0 || chosen.Count<5;
                rank.Text = i<0 ? "+" : (i+1).ToString();
                rank.Foreground = i<0 ? Muted : Accent;
                row.Background = i<0 ? Surface : Tint(24);
            }
        }
        foreach (var item in items.OrderBy(s=>apps ? s.Desktop : 0))
        {
            var action = Label(apps && !Installed(item).IsInstalled ? T("Установить","Install") : T("Открыть","Open"),14,Accent,true);
            var b = ActionButton(Pair(Row(ServiceIcon(item,36),Label(item.Title,15,Ink,true,13)),action),()=>
            {
                if (!picking) { Launch(item); return; }
                if (!chosen.Remove(item.Title) && chosen.Count<5) chosen.Add(item.Title);
                _engine.SaveUi(_ru,_light,favorites:chosen.ToArray());
                UpdateSelection();
            },true);
            b.HorizontalContentAlignment = HorizontalAlignment.Stretch;
            Add(list,b,7);
            entries.Add((item,b,action));
        }
        if (picking) UpdateSelection();
    }

    private void Paste()
    {
        try
        {
            string value = System.Windows.Clipboard.GetText().Trim();
            if (value.Length>0 && value.Length<=2048) { Editor(value); return; }
        }
        catch (Exception ex) { Debug.WriteLine(ex.Message); }
        Editor("",T("В буфере нет ссылки на прокси","No proxy link in the clipboard"));
    }

    private void OpenEditor() => Editor("");
    private void Editor(string value,string message = "")
    {
        if (_busy) return;
        _elapsed = null;
        _page = "editor";
        PaintNav(true);
        var list = Page(_engine.Proxy == null ? T("Добавить прокси","Add proxy") : T("Изменить прокси","Edit proxy"),"home");
        string scheme = _engine.Proxy?.Scheme ?? "https";
        var protocols = Row();
        Action<string>? changeScheme = null;
        void PaintProtocols()
        {
            protocols.Children.Clear();
            foreach (var key in new[] {"https","http","socks5"})
            {
                var b = ActionButton(key.ToUpperInvariant(),()=>{ scheme=key; changeScheme?.Invoke(key); PaintProtocols(); },true,key==scheme);
                b.Margin = new Thickness(0,0,8,0);
                protocols.Children.Add(b);
            }
        }
        PaintProtocols();
        Add(list,protocols,12);
        var visible = Input();
        var hidden = new PasswordBox { Style=(Style)FindResource("ModernPassword"), CaretBrush=Accent, Foreground=Ink,
            Background=Surface, BorderBrush=Line, Password=value };
        bool reveal = false;
        string Address() => reveal ? visible.Text : hidden.Password;
        var field = new Grid();
        field.Children.Add(hidden); field.Children.Add(visible);
        visible.Visibility = Visibility.Collapsed;
        changeScheme = key =>
        {
            var current = Address();
            var updated = System.Text.RegularExpressions.Regex.Replace(current, @"(?i)^\s*(https?|socks5h?)://", key + "://");
            if (current == updated) return;
            if (reveal) visible.Text = updated; else hidden.Password = updated;
        };
        void DetectScheme()
        {
            var raw = Address().TrimStart().ToLowerInvariant();
            string selected = raw.StartsWith("socks5://") || raw.StartsWith("socks5h://") ? "socks5" :
                raw.StartsWith("http://") ? "http" : raw.StartsWith("https://") || raw.StartsWith("relay://") ? "https" : scheme;
            if (selected == scheme) return;
            scheme = selected;
            PaintProtocols();
        }
        visible.TextChanged += (_,_) => DetectScheme();
        hidden.PasswordChanged += (_,_) => DetectScheme();
        DetectScheme();
        var eye = ActionButton(T("Показать","Show"),null);
        eye.Click += (_,_) =>
        {
            if (reveal) hidden.Password=visible.Text; else visible.Text=hidden.Password;
            reveal=!reveal;
            visible.Visibility=reveal ? Visibility.Visible : Visibility.Collapsed;
            hidden.Visibility=reveal ? Visibility.Collapsed : Visibility.Visible;
            eye.Content=reveal ? T("Скрыть","Hide") : T("Показать","Show");
        };
        Add(list,Label(T("Ссылка Relay или адрес прокси","Relay link or proxy address"),14,Ink,true),24);
        Add(list,Pair(field,eye),8);
        Add(list,Label(T("сервер:порт   или   логин:пароль@сервер:порт","host:port   or   user:password@host:port"),13,Muted),7);
        var note = Label(message,13,Danger);
        note.TextWrapping = TextWrapping.Wrap;
        var file = ActionButton(T("Из файла","From file"),()=>
        {
            var dlg = new Microsoft.Win32.OpenFileDialog { Filter = "Text (*.txt)|*.txt|All (*.*)|*.*" };
            if (dlg.ShowDialog()!=true) return;
            try
            {
                if (new FileInfo(dlg.FileName).Length>8192) throw new InvalidDataException();
                var input = File.ReadAllText(dlg.FileName).Trim();
                if (reveal) visible.Text=input; else hidden.Password=input;
            }
            catch { note.Text = T("Не удалось прочитать файл","Unable to read file"); }
        });
        var cancel = ActionButton(T("Отменить","Cancel"),_engine.CancelCheck);
        cancel.Visibility = Visibility.Collapsed;
        var save = ActionButton(T("Сохранить и подключить","Save and connect"),async ()=>
        {
            if (_busy) return;
            _busy=true; _error=""; UpdateHero();
            string address=Address();
            note.Text=T("Проверяем подключение…","Checking connection…");
            note.Foreground=Muted;
            cancel.Visibility=Visibility.Visible;
            foreach (UIElement child in list.Children) if (child!=cancel) child.IsEnabled=false;
            bool ok=false;
            try
            {
                var cfg = await Task.Run(()=>ProxyEngine.ParseLink(address,scheme));
                await _engine.SaveAndConnectAsync(cfg);
                _uptime.Restart();
                ok=true;
            }
            catch (Exception ex)
            {
                note.Text=ex is ArgumentException or FormatException ? T("Проверьте ссылку или адрес","Check the link or address") : FriendlyError(ex);
            }
            finally
            {
                foreach (UIElement child in list.Children) child.IsEnabled=true;
                note.Foreground=Danger; cancel.Visibility=Visibility.Collapsed;
                _busy=false; UpdateHero();
            }
            if (ok) Go("home");
        },false,true);
        Add(list,Row(save,IconButton("clipboard",T("Вставить","Paste"),Paste),file),20);
        Add(list,cancel,4);
        Add(list,note,7);
        if (_engine.Proxy == null) return;
        Add(list,new Border { Height=1, Background=Line },20);
        Add(list,Label(T("Текущее подключение","Current connection"),16,Ink,true),18);
        var format = ActionButton("Relay",null,true);
        bool compact=true;
        format.Click += (_,_)=>{ compact=!compact; format.Content=compact ? "Relay" : "URL"; };
        void Export(bool toFile)
        {
            try
            {
                var link=_engine.ExportLink(compact);
                if (toFile)
                {
                    var dlg = new Microsoft.Win32.SaveFileDialog { FileName="relay-link.txt",Filter="Text file|*.txt" };
                    if (dlg.ShowDialog()!=true) return;
                    File.WriteAllText(dlg.FileName,link);
                }
                else System.Windows.Clipboard.SetText(link);
                note.Foreground=Accent; note.Text=toFile ? T("Сохранено","Saved") : T("Скопировано","Copied");
            }
            catch { note.Foreground=Danger; note.Text=T("Не удалось экспортировать ссылку","Could not export link"); }
        }
        Add(list,Label(T("Ссылка содержит данные для входа","The link contains login details"),13,Muted),6);
        Add(list,Row(format,ActionButton(T("Копировать","Copy"),()=>Export(false)),ActionButton(T("Сохранить в файл","Save file"),()=>Export(true))),12);
        var remove=ActionButton(T("Удалить прокси","Remove proxy"),null);
        remove.Foreground=Danger;
        bool confirm=false;
        remove.Click += async (_,_) =>
        {
            if (!confirm) { confirm=true; remove.Content=T("Подтвердить удаление","Confirm removal"); return; }
            if (await RunChangeAsync(_engine.Forget,T("Удаляем…","Removing…"))) Go("home");
            else note.Text=_error;
        };
        Add(list,remove,12);
        remove.HorizontalAlignment=HorizontalAlignment.Left;
    }

    private void Settings()
    {
        var sections = new[] {
            ("connection","cable",T("Подключение","Connection"),T("Системный прокси, приложения и автозапуск","System proxy, apps and startup")),
            ("rules","route",T("Правила","Rules"),T("Сайты с прямым подключением","Sites that connect directly")),
            ("look","palette",T("Оформление","Appearance"),T("Тема, цвет и язык","Theme, accent and language")),
            ("help","circle_question_mark",T("Справка","Help"),T("Подключение и решение проблем","Getting started and troubleshooting"))
        };
        bool root = _page == "settings";
        var list = Page(root ? Titles[3] : sections.First(s=>s.Item1==_page).Item3,root ? null : "settings");
        void Heading(string text) => Add(list,Label(text,16,Ink,true),18);
        void Explain(string text)
        {
            var label=Label(text,14,Muted);
            label.TextWrapping=TextWrapping.Wrap;
            label.LineHeight=21;
            Add(list,label,7);
        }
        if (root)
        {
            foreach (var (id,icon,name,caption) in sections)
            {
                var info = new StackPanel { Margin=new Thickness(15,6,0,6) };
                Add(info,Label(name,16,Ink,true));
                Add(info,Label(caption,13,Muted),5);
                var b = ActionButton(Pair(Row(Glyph(icon,23,Accent),info),Glyph("chevron_right",18)),()=>Go(id),true);
                b.HorizontalContentAlignment = HorizontalAlignment.Stretch;
                Add(list,b,10);
            }
        Explain("Relay   ·   Windows   ·   1.2.6");
            return;
        }
        if (_page == "look")
        {
            void Set(bool ru,bool light,int? accent=null)
            {
                _ru=ru; _light=light;
                _engine.SaveUi(ru,light,accent);
                PaintShell(); UpdateHero(); Settings();
            }
            Heading(T("Тема","Theme"));
            var themes = new System.Windows.Controls.Primitives.UniformGrid { Columns=2 };
            foreach (bool light in new[]{false,true})
            {
                var color=Hex(light ? Palettes[AccentIndex].Day : Palettes[AccentIndex].Night);
                var tile = new StackPanel();
                Add(tile,Glyph("planet",52,color),0,true);
                Add(tile,Label(light ? T("Светлая","Light") : T("Тёмная","Dark"),14,light ? Hex("#141A25") : Brushes.White,true),7,true);
                var b=ActionButton(tile,()=>Set(_ru,light));
                b.Background=Hex(light ? "#F2F4F9" : "#121317");
                b.HorizontalContentAlignment=HorizontalAlignment.Stretch;
                themes.Children.Add(new Border { BorderBrush=light==_light ? Accent : Line, BorderThickness=new Thickness(2),
                    CornerRadius=new CornerRadius(14),Child=b,Margin=new Thickness(0,0,8,0) });
            }
            Add(list,themes,12);
            Heading(T("Цвет акцента","Accent color"));
            var colors=Row();
            for(int i=0;i<Palettes.Length;i++)
            {
                int k=i;
                var circle=new Grid();
                circle.Children.Add(new Ellipse { Width=32,Height=32,Fill=AccentColor(k) });
                if (i==AccentIndex) circle.Children.Add(Glyph("check",18,_light ? Brushes.White : Hex("#101217")));
                var b=ActionButton(circle,()=>Set(_ru,_light,k));
                b.Padding=new Thickness(7); b.ToolTip=T(Palettes[i].Ru,Palettes[i].En);
                colors.Children.Add(b);
            }
            Add(list,colors,8);
            Heading(T("Язык","Language"));
            Add(list,Row(ActionButton("Русский",()=>Set(true,_light),true,_ru),ActionButton("English",()=>Set(false,_light),true,!_ru)),12);
            return;
        }
        if (_page == "help")
        {
            Heading(T("Как подключиться?","How do I connect?"));
            Explain(T("На главной вставьте ссылку Relay или введите адрес сервера и порт. Сохраните подключение. Для замены сервера нажмите карандаш рядом с его именем.",
                "Paste a Relay link or enter a host and port on Home. Save the connection. Click the pencil next to the server to replace it."));
            Heading(T("Как открыть приложение?","How do I open an app?"));
            Explain(T("Откройте раздел «Приложения». Если программы нет на компьютере, Relay откроет страницу загрузки. Ярлыки на главной можно менять карандашом.",
                "Open Apps. For missing apps, Relay opens the download page. Use the pencil on Home to choose shortcuts."));
            Heading(T("Сайт не открывается?","Site not loading?"));
            Explain(T("В Firefox выберите «Использовать системные настройки прокси». После отключения оставьте Relay в трее и обновите вкладку. Если Firefox запомнил адрес Relay, запросы к сайтам пойдут напрямую, когда Windows вернётся к прямому подключению.",
                "In Firefox, select Use system proxy settings. After disconnecting, leave Relay in the tray and reload the tab. If Firefox remembers the Relay address, public sites will open directly once Windows returns to a direct connection."));
            return;
        }
        var routes=_engine.Routes;
        var sys = Toggle(T("Системный прокси","System proxy"),routes.SystemProxy);
        var tg = Toggle("Telegram",routes.TelegramProxy);
        var discord = Toggle(T("Голосовые каналы Discord","Discord voice"),routes.DiscordVoice);
        var meta = Toggle(T("Facebook и Messenger (все приложения)","Facebook & Messenger (all apps)"),routes.MetaRouting);
        bool autoStart=ProxyEngine.IsAutoStartEnabled();
        var startup = Toggle(T("Запускать вместе с Windows","Launch on Windows startup"),autoStart);
        var domains=Input(routes.Direct);
        bool rules=_page=="rules";
        if (rules)
        {
            Heading(T("Общий профиль · GeoIP + GeoSite","Default profile · GeoIP + GeoSite"));
            Explain(T("Российские и локальные IP-адреса, российские сайты, игры и лаунчеры открываются напрямую. Facebook и Messenger всегда идут через прокси. Укажите дополнительные домены по одному на строке.",
                "Russian and local IP addresses, Russian sites, games and launchers connect directly. Facebook and Messenger always use the proxy. Add extra domains, one per line."));
            domains.Height=170; domains.AcceptsReturn=true; domains.TextWrapping=TextWrapping.Wrap;
            domains.VerticalScrollBarVisibility=ScrollBarVisibility.Auto;
            domains.Padding=new Thickness(12,10,12,10);
            Add(list,domains,14);
        }
        else
        {
            foreach (var item in new[]{sys,tg,discord,meta,startup})
                Add(list,new Border { Background=Surface, CornerRadius=new CornerRadius(11), Padding=new Thickness(14,8,14,8),Child=item },7);
            if (_engine.Port>0) Explain($"127.0.0.1:{_engine.Port}");
        }
        var hint=Label("",13,Muted);
        var save=ActionButton(T("Применить","Apply"),async ()=>
        {
            var next=new RoutingPrefs { SystemProxy=sys.IsChecked==true, TelegramProxy=tg.IsChecked==true,
                DiscordVoice=discord.IsChecked==true, MetaRouting=meta.IsChecked==true, Direct=domains.Text };
            bool launch=startup.IsChecked==true;
            hint.Text=T("Сохраняем…","Saving…");
            list.IsEnabled=false;
            bool ok=await RunChangeAsync(()=>
            {
                _engine.ApplyRoutes(next);
                if (!rules && launch!=autoStart) ProxyEngine.SetAutoStart(launch);
            },T("Сохраняем…","Saving…"));
            list.IsEnabled=true;
            if (ok) autoStart=launch;
            hint.Foreground=ok ? Accent : Danger;
            hint.Text=ok ? T("Сохранено","Saved") : _error.Length>0 ? _error : Status;
        },false,true);
        Add(list,save,20); save.HorizontalAlignment=HorizontalAlignment.Left;
        Add(list,hint,8);
    }

    private CheckBox Toggle(string title,bool enabled) => new() { Content=Label(title,15), IsChecked=enabled,Style=(Style)FindResource("ToggleSwitch") };

}
