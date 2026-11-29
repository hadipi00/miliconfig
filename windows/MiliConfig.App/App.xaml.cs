using System.Windows;
using System.Windows.Threading;
using MiliConfig.Core;
using MiliConfig.Core.Updater;

namespace MiliConfig.App;

public partial class App : Application
{
    protected override void OnStartup(StartupEventArgs e)
    {
        // v1.0.10 crash guard: the app must never die silently (the "splash appears then the
        // app vanishes" report). Every unhandled exception — UI thread, background thread or
        // task — is logged to %APPDATA%\MiliConfig\mili.log and shown to the user in Persian.
        DispatcherUnhandledException += OnDispatcherUnhandledException;
        AppDomain.CurrentDomain.UnhandledException += OnDomainUnhandledException;
        TaskScheduler.UnobservedTaskException += OnUnobservedTaskException;

        base.OnStartup(e);
        try
        {
            var args = e.Args ?? Array.Empty<string>();
            if (args.Length >= 3 && args[0].Equals("--apply-update", StringComparison.OrdinalIgnoreCase))
            {
                // headless self-update child: swap files after the parent exits, then exit (no UI)
                try
                {
                    var stagedDir = args[1];
                    _ = int.TryParse(args[2], out var parentPid);
                    UpdateService.ApplyUpdate(stagedDir, parentPid);
                }
                catch (Exception ex)
                {
                    Log.Error("apply-update failed", ex);
                }
                Shutdown();
                return;
            }

            if (args.Any(a => a.Equals("--rollback-check", StringComparison.OrdinalIgnoreCase)))
            {
                // explicit rollback probe (used by tooling/tests): run it and exit without UI
                UpdateService.RollbackIfBroken();
                Shutdown();
                return;
            }

            // default path: restore a broken previous update, then start normally
            UpdateService.RollbackIfBroken();

            var splash = new SplashWindow();
            splash.Show();

            var main = new MainWindow(splash);
            main.Show();
            main.RunInitAsync();
        }
        catch (Exception ex)
        {
            Log.Error("startup failed (guarded)", ex);
            ShowFatal("خطا در راه‌اندازی برنامه", ex);
            Shutdown(-1);
        }
    }

    private void OnDispatcherUnhandledException(object? sender, DispatcherUnhandledExceptionEventArgs e)
    {
        Log.Error("UI thread crash (guarded)", e.Exception);
        e.Handled = true; // keep the window alive — show the error instead of vanishing
        ShowFatal("خطای غیرمنتظره", e.Exception);
    }

    private void OnDomainUnhandledException(object? sender, UnhandledExceptionEventArgs e)
    {
        if (e.ExceptionObject is Exception ex)
            Log.Error("background thread crash (guarded)", ex);
    }

    private void OnUnobservedTaskException(object? sender, UnobservedTaskExceptionEventArgs e)
    {
        Log.Error("unobserved task exception (guarded)", e.Exception);
        e.SetObserved();
    }

    private static void ShowFatal(string title, Exception ex)
    {
        try
        {
            MessageBox.Show(
                $"{title}\n\n{ex.GetType().Name}: {ex.Message}\n\n" +
                $"گزارش کامل در این مسیر ذخیره شد:\n{Log.LogFilePath}",
                "MiliConfig Pro",
                MessageBoxButton.OK,
                MessageBoxImage.Warning);
        }
        catch
        {
            // the guard itself must never crash the process
        }
    }
}
