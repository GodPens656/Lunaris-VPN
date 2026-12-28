// Compiled by preview_windows_setup.ps1 only. Never embedded in a release.
using System;
using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;

namespace LunarisSetup
{
    internal sealed partial class Setup
    {
        [STAThread]
        public static int PreviewMain(string[] args)
        {
            try
            {
                var demo = new Setup(null);
                if (!demo.dark) throw new Exception("Expected dark theme on startup");
                demo.Capture(args[0], "defaults");
                foreach (bool night in new[] { true, false })
                {
                    demo = new Setup(null);
                    demo.program.Text = @"C:\Programs\Lunaris";
                    demo.data.Text = @"D:\Lunaris\Data";
                    if (!night) demo.Button("Theme").RaiseEvent(new RoutedEventArgs(System.Windows.Controls.Button.ClickEvent));
                    if (demo.dark != night) throw new Exception("Theme switch failed");
                    demo.Switch(Page.Home);
                    demo.Capture(args[0], "home");
                    demo.Get<CheckBox>("DesktopShortcut").IsChecked = false;
                    demo.Capture(args[0], "unchecked");
                    demo.Get<CheckBox>("DesktopShortcut").IsChecked = true;
                    demo.Switch(Page.Progress);
                    demo.Step(0);
                    demo.Step(1);
                    demo.Capture(args[0], "progress");
                    if (demo.animate) demo.Capture(args[0], "progress-wrap");
                    demo.Step(2);
                    demo.Finish(null);
                    demo.Capture(args[0], "finish");
                    demo.restart = true;
                    demo.Finish(null);
                    demo.Capture(args[0], "restart");
                    demo.restart = false;
                    demo.Switch(Page.Home);
                    demo.program.Text = demo.data.Text = Path.GetTempPath();
                    demo.Submit();
                    if (demo.success || demo.page != Page.Result) throw new Exception("Path validation failed");
                    demo.Capture(args[0], "error");
                    demo.Submit();
                    if (demo.page != Page.Home) throw new Exception("Retry failed");
                    demo.Capture(args[0], "retry");
                    if (demo.Button("Primary").ActualWidth != 234) throw new Exception("Unexpected action width after retry");
                }
                var existing = new Setup(@"C:\Programs\Lunaris");
                if (!existing.program.IsReadOnly || existing.Button("PickProgram").IsEnabled ||
                    existing.Text("ActionText").Text != "Обновить") throw new Exception("Update state failed");
                existing.Capture(args[0], "update");
                return 0;
            }
            catch (Exception ex) { Console.Error.WriteLine(ex); return 1; }
        }

        void Capture(string output, string state)
        {
            var root = (Viewbox)window.Content;
            var size = new Size(window.Width, window.Height);
            root.Measure(size);
            root.Arrange(new Rect(size));
            root.UpdateLayout();
            var frame = new DispatcherFrame();
            var timer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(520) };
            timer.Tick += delegate { timer.Stop(); frame.Continue = false; };
            timer.Start();
            Dispatcher.PushFrame(frame);
            root.Measure(size);
            root.Arrange(new Rect(size));
            root.UpdateLayout();
            var target = new RenderTargetBitmap((int)Math.Ceiling(size.Width), (int)Math.Ceiling(size.Height), 96, 96, PixelFormats.Pbgra32);
            target.Render(root);
            var encoder = new PngBitmapEncoder();
            encoder.Frames.Add(BitmapFrame.Create(target));
            using (var file = File.Create(Path.Combine(output, state + (dark ? "-dark" : "-light") + ".png")))
                encoder.Save(file);
        }
    }

    static class Preview
    {
        [STAThread]
        static int Main(string[] args) { return Setup.PreviewMain(args); }
    }
}

static class BuildInfo
{
    internal const string Version = "1.2.0";
    internal const string Upgrade = "{00000000-0000-0000-0000-000000000000}";
    internal const string Edition = "";
}
