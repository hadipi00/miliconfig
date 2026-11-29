using System.Diagnostics;
using System.IO.Compression;

namespace MiliConfig.Core.Updater;

/// <summary>Result of <see cref="UpdateService.DownloadAndStageAsync"/>: either the extracted
/// installer executable (installer channel) or the staged portable directory (portable channel).</summary>
public sealed class StagedUpdate
{
    public string Channel { get; init; } = "";
    public string? SetupExePath { get; init; }
    public string? StagedDir { get; init; }
}

/// <summary>
/// Update flow (spec §8, architecture §4): check → offer (UI layer) → download → verify SHA-256
/// → stage. Installer channel returns the extracted setup exe to run with /S. Portable channel
/// stages the new files and spawns <c>--apply-update</c>, which waits for the parent to exit,
/// backs the current directory up, swaps files in, and restarts. A failed swap is rolled back on
/// the next start by <see cref="RollbackIfBroken"/> via the update.pending marker.
/// </summary>
public sealed class UpdateService
{
    private readonly ApiClient _api;
    private readonly Settings _settings;

    public UpdateService(ApiClient api, Settings settings)
    {
        _api = api;
        _settings = settings;
    }

    /// <summary>Query /releases/check for this platform + distribution channel.</summary>
    public async Task<ReleaseCheckResponse> CheckAsync(CancellationToken ct = default)
        => await _api.ReleasesCheckAsync(AppInfo.Platform, _settings.DistributionType, AppInfo.AppVersion, ct);

    /// <summary>Download the release zip, verify its SHA-256 and extract it:
    /// installer channel → %APPDATA%\MiliConfig\update\install\ (returns the setup exe);
    /// portable channel → %APPDATA%\MiliConfig\update\staged\ (returns the staged dir).</summary>
    public async Task<StagedUpdate> DownloadAndStageAsync(ReleaseCheckResponse release, IProgress<double>? progress = null, CancellationToken ct = default)
    {
        if (release.DownloadUrl is null || release.Sha256 is null)
            throw new InvalidOperationException("release metadata incomplete (url/sha256 missing)");

        Directory.CreateDirectory(AppPaths.UpdateDownloadDir);
        var fileName = string.IsNullOrWhiteSpace(release.FileName)
            ? $"MiliConfig-{release.Version}.zip"
            : SanitizeFileName(release.FileName);
        var zipPath = Path.Combine(AppPaths.UpdateDownloadDir, fileName);

        await _api.DownloadVerifiedAsync(release.DownloadUrl, release.Sha256, zipPath, progress, ct);

        var channel = _settings.DistributionType == Settings.DistributionPortable
            ? Settings.DistributionPortable
            : Settings.DistributionInstaller;

        if (channel == Settings.DistributionInstaller)
        {
            CleanDirectory(AppPaths.UpdateInstallDir);
            SafeExtract(zipPath, AppPaths.UpdateInstallDir);
            var setup = FindSetupExe(AppPaths.UpdateInstallDir)
                ?? throw new InvalidOperationException("no *setup*.exe / *installer*.exe found in update archive");
            return new StagedUpdate { Channel = channel, SetupExePath = setup };
        }

        CleanDirectory(AppPaths.UpdateStagedDir);
        SafeExtract(zipPath, AppPaths.UpdateStagedDir);
        return new StagedUpdate { Channel = channel, StagedDir = AppPaths.UpdateStagedDir };
    }

    /// <summary>Portable self-update: write the pending marker, then spawn this executable with
    /// "--apply-update stagedDir pid". Returns false when the process cannot be spawned.</summary>
    public bool SpawnApplyUpdate(string stagedDir)
    {
        var exe = Environment.ProcessPath;
        if (string.IsNullOrWhiteSpace(exe) || !Directory.Exists(stagedDir)) return false;
        try
        {
            Directory.CreateDirectory(AppPaths.UpdateRootDir);
            File.WriteAllText(AppPaths.UpdatePendingPath, $"{DateTime.UtcNow:O}|pid={Environment.ProcessId}");
            var psi = new ProcessStartInfo(exe, $"--apply-update \"{stagedDir}\" {Environment.ProcessId}")
            {
                UseShellExecute = true,
            };
            return Process.Start(psi) is not null;
        }
        catch (Exception ex)
        {
            Log.Error("failed to spawn --apply-update process", ex);
            try { File.Delete(AppPaths.UpdatePendingPath); } catch { /* ignore */ }
            return false;
        }
    }

    /// <summary>Executed by the spawned child (no UI): wait for the parent to exit (≤30s), back the
    /// current install up, copy staged files over it, write update.done, clear update.pending, restart.</summary>
    public static void ApplyUpdate(string stagedDir, int parentPid)
    {
        var currentDir = AppContext.BaseDirectory;
        Log.Info($"apply-update started (staged={stagedDir}, parentPid={parentPid})");

        WaitForParentExit(parentPid, TimeSpan.FromSeconds(30));

        // keep a backup until the swap is known good
        CleanDirectory(AppPaths.UpdateBackupDir);
        CopyDirectory(currentDir, AppPaths.UpdateBackupDir);

        // swap: every file from staging lands in the current dir (portable.marker included —
        // the staged portable zip carries it, so detection keeps working after the update)
        CopyDirectory(stagedDir, currentDir, overwrite: true);

        File.WriteAllText(AppPaths.UpdateDonePath, $"{DateTime.UtcNow:O}|staged={stagedDir}");
        try { File.Delete(AppPaths.UpdatePendingPath); } catch { /* already gone */ }
        Log.Info("apply-update completed");

        // restart into the new version
        var exePath = Path.Combine(currentDir, "MiliConfig.exe");
        if (File.Exists(exePath))
        {
            try { Process.Start(new ProcessStartInfo(exePath) { UseShellExecute = true }); }
            catch (Exception ex) { Log.Error("post-update restart failed", ex); }
        }
    }

    /// <summary>Startup safety net: if the previous swap crashed (update.pending still present)
    /// and a backup exists, restore the backup over the current directory. Kept deliberately
    /// simple: overwrite-only restore, backup retained for manual inspection.</summary>
    public static void RollbackIfBroken()
    {
        try
        {
            if (!File.Exists(AppPaths.UpdatePendingPath)) return;
            Log.Warn("update.pending present — previous self-update did not complete");
            if (!Directory.Exists(AppPaths.UpdateBackupDir))
            {
                File.Delete(AppPaths.UpdatePendingPath);
                return;
            }
            CopyDirectory(AppPaths.UpdateBackupDir, AppContext.BaseDirectory, overwrite: true);
            File.Delete(AppPaths.UpdatePendingPath);
            Log.Info("rollback from update/backup completed");
        }
        catch (Exception ex)
        {
            Log.Error("rollback failed", ex);
        }
    }

    // ---------- helpers ----------

    private static void WaitForParentExit(int pid, TimeSpan limit)
    {
        if (pid <= 0) return;
        var sw = Stopwatch.StartNew();
        while (sw.Elapsed < limit)
        {
            try
            {
                using var p = Process.GetProcessById(pid);
                if (p.HasExited) return;
            }
            catch (ArgumentException)
            {
                return; // process no longer exists
            }
            catch (Exception)
            {
                return; // cannot query (permission etc.) — proceed, swap is still safe on Windows file locking
            }
            Thread.Sleep(500);
        }
        Log.Warn("apply-update: parent still alive after timeout — proceeding");
    }

    private static string SanitizeFileName(string name)
    {
        foreach (var c in Path.GetInvalidFileNameChars()) name = name.Replace(c, '_');
        return name.Length > 128 ? name[..128] : name;
    }

    private static string? FindSetupExe(string dir)
        => Directory.EnumerateFiles(dir, "*.exe", SearchOption.AllDirectories)
            .FirstOrDefault(f =>
            {
                var stem = Path.GetFileNameWithoutExtension(f).ToLowerInvariant();
                return stem.Contains("setup") || stem.Contains("installer");
            });

    /// <summary>Zip extraction with zip-slip protection (entries must stay under the target dir).</summary>
    private static void SafeExtract(string zipPath, string destDir)
    {
        Directory.CreateDirectory(destDir);
        var destRoot = Path.GetFullPath(destDir + Path.DirectorySeparatorChar);
        using var archive = ZipFile.OpenRead(zipPath);
        foreach (var entry in archive.Entries)
        {
            var destPath = Path.GetFullPath(Path.Combine(destDir, entry.FullName));
            if (!destPath.StartsWith(destRoot, StringComparison.OrdinalIgnoreCase))
                throw new InvalidDataException($"unsafe archive entry: {entry.FullName}");
            if (string.IsNullOrEmpty(entry.Name)) // directory entry
            {
                Directory.CreateDirectory(destPath);
                continue;
            }
            Directory.CreateDirectory(Path.GetDirectoryName(destPath)!);
            entry.ExtractToFile(destPath, overwrite: true);
        }
    }

    private static void CleanDirectory(string dir)
    {
        if (!Directory.Exists(dir)) return;
        try
        {
            Directory.Delete(dir, recursive: true);
        }
        catch (IOException ex)
        {
            Log.Warn($"clean of {dir} failed (best effort): {ex.Message}");
        }
        Directory.CreateDirectory(dir);
    }

    private static void CopyDirectory(string sourceDir, string destDir, bool overwrite = false)
    {
        Directory.CreateDirectory(destDir);
        foreach (var file in Directory.EnumerateFiles(sourceDir, "*", SearchOption.AllDirectories))
        {
            var rel = Path.GetRelativePath(sourceDir, file);
            var dest = Path.Combine(destDir, rel);
            Directory.CreateDirectory(Path.GetDirectoryName(dest)!);
            File.Copy(file, dest, overwrite);
        }
    }
}
