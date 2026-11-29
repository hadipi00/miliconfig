using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Animation;
using MiliConfig.Core;

namespace MiliConfig.App;

public partial class SplashWindow : Window
{
    private static readonly double[] StageProgress = { 12, 30, 52, 74, 92, 100 };

    private bool _closing;

    public SplashWindow()
    {
        InitializeComponent();
        VersionText.Text = $"نسخه {AppInfo.AppVersion}";
        Loaded += OnLoaded;
    }

    private void OnLoaded(object sender, RoutedEventArgs e)
    {
        // fade-in the whole splash
        var fadeIn = new DoubleAnimation(0, 1, TimeSpan.FromMilliseconds(220));
        BeginAnimation(OpacityProperty, fadeIn);

        // arc spinner: one turn per 1.1s
        var spin = new DoubleAnimation(0, 360, TimeSpan.FromSeconds(1.1))
        {
            RepeatBehavior = RepeatBehavior.Forever,
        };
        SpinnerRotation.BeginAnimation(RotateTransform.AngleProperty, spin);

        // logo breathing (subtle 1.0 → 1.07, eased, reversed)
        var pulse = new DoubleAnimation(1, 1.07, TimeSpan.FromSeconds(1.4))
        {
            AutoReverse = true,
            RepeatBehavior = RepeatBehavior.Forever,
            EasingFunction = new QuadraticEase { EasingMode = EasingMode.EaseInOut },
        };
        LogoPulse.BeginAnimation(ScaleTransform.ScaleXProperty, pulse);
        LogoPulse.BeginAnimation(ScaleTransform.ScaleYProperty, pulse);
    }

    /// <summary>Report initialization progress: 0=راه‌اندازی, 1=اتصال به سرور, 2=شبکهٔ امن,
    /// 3=بررسی نسخه, 4=بارگذاری صفحه. The bar glides and the label cross-fades.</summary>
    public void SetStage(int stage, string label)
    {
        if (_closing) return;
        Dispatcher.Invoke(() =>
        {
            var target = stage >= 0 && stage < StageProgress.Length ? StageProgress[stage] : 100;
            var glide = new DoubleAnimation(Progress.Value, target, TimeSpan.FromMilliseconds(450))
            {
                EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut },
            };
            Progress.BeginAnimation(ProgressBar.ValueProperty, glide);

            var fadeOut = new DoubleAnimation(StatusText.Opacity, 0, TimeSpan.FromMilliseconds(110));
            fadeOut.Completed += (_, _) =>
            {
                if (_closing) return;
                StatusText.Text = label;
                StatusText.BeginAnimation(OpacityProperty,
                    new DoubleAnimation(0, 1, TimeSpan.FromMilliseconds(170)));
            };
            StatusText.BeginAnimation(OpacityProperty, fadeOut);
        });
    }

    /// <summary>Fade out over 250ms, then invoke <paramref name="onClosed"/> (still on the UI thread)
    /// and close. Safe to call multiple times.</summary>
    public void FinishAndClose(Action? onClosed = null)
    {
        Dispatcher.Invoke(() =>
        {
            if (_closing) return;
            _closing = true;

            var fade = new DoubleAnimation(1, 0, TimeSpan.FromMilliseconds(250));
            fade.Completed += (_, _) =>
            {
                onClosed?.Invoke();
                Close();
            };
            BeginAnimation(OpacityProperty, fade);
        });
    }
}
