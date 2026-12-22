using System.Threading;
using System.Windows;

namespace Relay;

public partial class App : System.Windows.Application
{
    private static Mutex? _singleInstance;
    private bool _isMainInstance;

    protected override void OnStartup(StartupEventArgs e)
    {
        if (e.Args.Length >= 3 && e.Args[0].Equals("--winws-host", StringComparison.OrdinalIgnoreCase)
            && int.TryParse(e.Args[1], out int parentPid))
        {
            int proxyPort = (e.Args.Length >= 4 && int.TryParse(e.Args[3], out int pp)) ? pp : 0;
            string? proxyHost = e.Args.Length >= 5 ? e.Args[4] : null;
            ProxyEngine.RunWinwsHost(parentPid, e.Args[2], proxyPort, proxyHost);
            Environment.Exit(0);
            return;
        }

        bool createdNew;
        _singleInstance = new Mutex(true, @"Local\RelayDesktopSingleInstance", out createdNew);
        if (!createdNew)
        {
            Shutdown();
            return;
        }
        _isMainInstance = true;
        AppDomain.CurrentDomain.ProcessExit += (_, _) => { try { ProxyEngine.Instance.ReleaseOnExit(); } catch { } };
        SessionEnding += (_, _) => { try { ProxyEngine.Instance.ReleaseOnExit(); } catch { } };
        DispatcherUnhandledException += (_, _) => { try { ProxyEngine.Instance.ReleaseOnExit(); } catch { } };
        base.OnStartup(e);
        bool startInTray = e.Args.Any(a => a.Equals("--tray", StringComparison.OrdinalIgnoreCase));
        var window = new MainWindow(startInTray);
        MainWindow = window;
        if (!startInTray) window.Show();
    }

    protected override void OnExit(ExitEventArgs e)
    {
        if (_isMainInstance)
        {
            try { ProxyEngine.Instance.ReleaseOnExit(); } catch { }
            _singleInstance?.ReleaseMutex();
            _singleInstance?.Dispose();
        }
        base.OnExit(e);
    }
}
