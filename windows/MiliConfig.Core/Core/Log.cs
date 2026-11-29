namespace MiliConfig.Core;

/// <summary>Minimal thread-safe file logger (English messages) — %APPDATA%\MiliConfig\mili.log.</summary>
public static class Log
{
    private static readonly object Lock = new();

    public static string LogFilePath => Path.Combine(AppPaths.SettingsDir, "mili.log");

    public static void Info(string message) => Write("INFO ", message);
    public static void Warn(string message) => Write("WARN ", message);
    public static void Error(string message, Exception? ex = null)
        => Write("ERROR", ex is null ? message : $"{message} :: {ex.GetType().Name}: {ex.Message}");

    private static void Write(string level, string message)
    {
        try
        {
            Directory.CreateDirectory(AppPaths.SettingsDir);
            lock (Lock)
            {
                File.AppendAllText(LogFilePath, $"{DateTime.Now:yyyy-MM-dd HH:mm:ss.fff} {level} {message}{Environment.NewLine}");
            }
        }
        catch
        {
            // logging must never break the app (best effort)
        }
    }
}
