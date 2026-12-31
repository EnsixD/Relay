using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows;

namespace Relay;

public partial class App : System.Windows.Application
{
    private static Mutex? _singleInstance;
    private bool _isMainInstance;
    private EventWaitHandle? _showWindow;
    private RegisteredWaitHandle? _showWait;

    [DllImport("user32.dll")]
    private static extern bool AllowSetForegroundWindow(int processId);

    private void ActivateExisting()
    {
        using var self = Process.GetCurrentProcess();
        foreach (var other in Process.GetProcessesByName(self.ProcessName))
        {
            using (other)
            {
                try
                {
                    if (other.Id != self.Id && other.SessionId == self.SessionId &&
                        string.Equals(other.MainModule?.FileName, Environment.ProcessPath, StringComparison.OrdinalIgnoreCase))
                        AllowSetForegroundWindow(other.Id);
                }
                catch { } // An elevated voice helper can be inaccessible.
            }
        }
        _showWindow!.Set();
    }

    protected override void OnStartup(StartupEventArgs e)
    {
        if (e.Args.Length >= 3 && e.Args[0].Equals("--winws-host", StringComparison.OrdinalIgnoreCase)
            && int.TryParse(e.Args[1], out int parentPid))
        {
            int proxyPort = (e.Args.Length >= 4 && int.TryParse(e.Args[3], out int pp)) ? pp : 0;
            string? proxyHost = e.Args.Length >= 5 ? e.Args[4] : null;
            int localPort = (e.Args.Length >= 6 && int.TryParse(e.Args[5], out int lp)) ? lp : 0;
            string mode = e.Args.Length >= 7 ? e.Args[6] : "discord";
            string? msixCsv = e.Args.Length >= 8 ? e.Args[7] : null;
            ProxyEngine.RunWinwsHost(parentPid, e.Args[2], proxyPort, proxyHost, localPort, mode, msixCsv);
            Environment.Exit(0);
            return;
        }

        bool startInTray = e.Args.Any(a => a.Equals("--tray", StringComparison.OrdinalIgnoreCase));
        // Create the signal before the mutex, so a second launch during startup is not lost.
        _showWindow = new EventWaitHandle(false, EventResetMode.AutoReset, @"Local\RelayDesktopShowWindow");
        bool createdNew;
        _singleInstance = new Mutex(true, @"Local\RelayDesktopSingleInstance", out createdNew);
        if (!createdNew)
        {
            if (!startInTray) ActivateExisting();
            Shutdown();
            return;
        }
        _isMainInstance = true;
        AppDomain.CurrentDomain.ProcessExit += (_, _) => { try { ProxyEngine.Instance.ReleaseOnExit(); } catch { } };
        SessionEnding += (_, _) => { try { ProxyEngine.Instance.ReleaseOnExit(); } catch { } };
        DispatcherUnhandledException += (_, _) => { try { ProxyEngine.Instance.ReleaseOnExit(); } catch { } };
        base.OnStartup(e);
        var window = new MainWindow(startInTray);
        MainWindow = window;
        _showWait = ThreadPool.RegisterWaitForSingleObject(_showWindow,
            (_, _) => Dispatcher.BeginInvoke(window.RestoreWindow), null, Timeout.Infinite, false);
        if (!startInTray) window.Show();
    }

    protected override void OnExit(ExitEventArgs e)
    {
        _showWait?.Unregister(null);
        _showWindow?.Dispose();
        if (_isMainInstance)
        {
            try { ProxyEngine.Instance.ReleaseOnExit(); } catch { }
            _singleInstance?.ReleaseMutex();
        }
        _singleInstance?.Dispose();
        base.OnExit(e);
    }
}
