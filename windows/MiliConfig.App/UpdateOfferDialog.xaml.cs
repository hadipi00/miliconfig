using System.ComponentModel;
using System.Windows;
using System.Windows.Input;
using MiliConfig.Core;

namespace MiliConfig.App;

public partial class UpdateOfferDialog : Window
{
    public bool Accepted { get; private set; }
    private readonly bool _mandatory;
    private bool _downloading;

    public UpdateOfferDialog(ReleaseCheckResponse release)
    {
        InitializeComponent();
        _mandatory = release.Mandatory;

        VersionText.Text = $"نسخه {release.Version}";
        if (!string.IsNullOrWhiteSpace(release.ReleaseNotes))
        {
            NotesText.Text = release.ReleaseNotes;
        }
        else
        {
            NotesHeader.Visibility = Visibility.Collapsed;
            NotesText.Visibility = Visibility.Collapsed;
        }

        if (release.FileSize > 0)
            SizeText.Text = $"حجم فایل: {release.FileSize / 1024.0 / 1024.0:0.0} MB";

        if (_mandatory)
        {
            // mandatory update: no "later" button and no way to close the dialog
            LaterButton.Visibility = Visibility.Collapsed;
            CloseButton.Visibility = Visibility.Collapsed;
            PromptText.Text = "این به‌روزرسانی اجباری است و باید نصب شود.";
        }
    }

    /// <summary>Progress callback (0..100) from the download stream.</summary>
    public void SetProgress(double percent)
    {
        if (percent < 0) return;
        DownloadProgress.Value = Math.Min(100, percent);
        ProgressText.Text = $"در حال دانلود به‌روزرسانی… {Math.Min(100, percent):0}%";
    }

    /// <summary>Switch the dialog into extract/preparing state after the download finished.</summary>
    public void SetPreparing() => ProgressText.Text = "در حال آماده‌سازی فایل‌های به‌روزرسانی…";

    public void ShowDownloadError(string message)
    {
        _downloading = false;
        ProgressPanel.Visibility = Visibility.Collapsed;
        ButtonsPanel.Visibility = Visibility.Visible;
        InstallButton.IsEnabled = true;
        if (!_mandatory) LaterButton.IsEnabled = true;
        MessageBox.Show(this, message, "به‌روزرسانی MiliConfig",
            MessageBoxButton.OK, MessageBoxImage.Warning);
    }

    private void InstallButton_Click(object sender, RoutedEventArgs e)
    {
        Accepted = true;
        _downloading = true;
        ButtonsPanel.Visibility = Visibility.Collapsed;
        ProgressPanel.Visibility = Visibility.Visible;
        DownloadProgress.IsIndeterminate = true; // until the first real progress callback arrives
    }

    private void LaterButton_Click(object sender, RoutedEventArgs e)
    {
        Accepted = false;
        DialogResult = false;
    }

    private void CloseButton_Click(object sender, MouseButtonEventArgs e)
    {
        if (_mandatory || _downloading) return;
        DialogResult = false;
    }

    private void Border_MouseLeftButtonDown(object sender, MouseButtonEventArgs e)
    {
        if (e.ButtonState == MouseButtonState.Pressed)
        {
            try { DragMove(); }
            catch { /* can throw when the window is being closed */ }
        }
    }

    protected override void OnClosing(CancelEventArgs e)
    {
        // mandatory update (or active download) cannot be dismissed
        if (_mandatory || _downloading)
        {
            e.Cancel = true;
            return;
        }
        base.OnClosing(e);
    }
}
