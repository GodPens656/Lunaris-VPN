using System;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Markup;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Imaging;

namespace LunarisSetup
{
    internal sealed partial class Setup
    {
        enum Page { Home, Progress, Result }
        readonly Window window;
        readonly TextBox program, data;
        readonly bool registered;
        readonly bool animate = SystemParameters.ClientAreaAnimation;
        Page page;
        bool dark, success, restart, update;
        int exitCode = 2;

        T Get<T>(string name) where T : class { return (T)window.FindName(name); }
        Button Button(string name) { return Get<Button>(name); }
        TextBlock Text(string name) { return Get<TextBlock>(name); }
        void Visible(string name, bool show)
        {
            Get<UIElement>(name).Visibility = show ? Visibility.Visible : Visibility.Collapsed;
        }

        public Setup() : this(Installer.RegisteredFolder()) { }

        Setup(string location)
        {
            using (var stream = Installer.Resource("Setup.xaml"))
                window = (Window)XamlReader.Load(stream);
            var scene = Get<Canvas>("Scene");
            double scale = Math.Min(.625, Math.Min(SystemParameters.WorkArea.Width * .96 / scene.Width,
                SystemParameters.WorkArea.Height * .94 / scene.Height));
            window.Width = Math.Ceiling(scene.Width * scale);
            window.Height = Math.Ceiling(scene.Height * scale);
            LoadImage("Logo", "icon.png");
            Get<Border>("DragArea").ToolTip = "Версия " + BuildInfo.Version + " · Windows x64";
            program = Get<TextBox>("ProgramFolder");
            data = Get<TextBox>("DataFolder");
            registered = location != null;
            program.Text = location ?? Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "LunarisClient");
            data.Text = Installer.DefaultData();
            program.IsReadOnly = registered;
            if (registered) program.ToolTip = "При обновлении папка программы сохраняется.";
            if (registered) Get<CheckBox>("DesktopShortcut").IsChecked = Installer.DesktopShortcut();
            program.TextChanged += delegate { if (page == Page.Home) UpdateTitle(); };
            Button("PickProgram").IsEnabled = !registered;
            Button("PickProgram").Click += delegate { Browse(program, "Папка установки"); };
            Button("PickData").Click += delegate { Browse(data, "Папка данных"); };
            Button("Theme").Click += delegate { Palette(!dark, animate); };
            Button("Minimize").Click += delegate { window.WindowState = WindowState.Minimized; };
            Button("Exit").Click += delegate { window.Close(); };
            Button("Secondary").Click += delegate { window.Close(); };
            Button("Primary").Click += delegate { Submit(); };
            Get<Border>("DragArea").MouseLeftButtonDown += delegate { window.DragMove(); };
            window.Closing += (s, e) => { e.Cancel = page == Page.Progress; };
            window.PreviewKeyDown += (s, e) => {
                if (e.Key != Key.Escape) return;
                if (page != Page.Progress) window.Close();
                e.Handled = true;
            };
            Palette(true, false);
            Switch(Page.Home);
        }

        public int Show()
        {
            window.ShowDialog();
            return exitCode;
        }

        void LoadImage(string control, string name)
        {
            var image = new BitmapImage();
            using (var stream = Installer.Resource(name))
            {
                image.BeginInit();
                image.CacheOption = BitmapCacheOption.OnLoad;
                image.StreamSource = stream;
                image.EndInit();
            }
            image.Freeze();
            Get<Image>(control).Source = image;
        }

        static DoubleAnimation Tween(double from, double to, int ms)
        {
            return new DoubleAnimation(from, to, TimeSpan.FromMilliseconds(ms)) {
                EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut }
            };
        }

        void Palette(bool night, bool transition)
        {
            dark = night;
            string[] keys = { "Surface", "Card", "Ink", "Muted", "Line", "Tonal", "Accent", "OnAccent" };
            string[] values = night ?
                new[] { "#17151F", "#272531", "#FFF9F6", "#BDB8CE", "#50495F", "#4A4063", "#CFBCFF", "#240784" } :
                new[] { "#FCF8FF", "#F0EBF7", "#201C28", "#635D70", "#D1C9DE", "#E5DBFC", "#6042A3", "#FFFFFF" };
            for (int i = 0; i < keys.Length; i++)
            {
                var color = (Color)ColorConverter.ConvertFromString(values[i]);
                var old = (SolidColorBrush)window.Resources[keys[i]];
                var brush = new SolidColorBrush(color);
                if (transition)
                    brush.BeginAnimation(SolidColorBrush.ColorProperty, new ColorAnimation(old.Color, color,
                        TimeSpan.FromMilliseconds(400)) { EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut } });
                window.Resources[keys[i]] = brush;
            }
            Visible("Sun", night);
            Visible("Moon", !night);
            var label = night ? "Светлая тема" : "Тёмная тема";
            Button("Theme").ToolTip = label;
            AutomationProperties.SetName(Button("Theme"), label);
        }

        void Browse(TextBox box, string title)
        {
            try
            {
                var path = FolderPicker.Pick(new WindowInteropHelper(window).Handle, title, box.Text);
                if (path != null) box.Text = path;
            }
            catch (COMException ex)
            {
                MessageBox.Show(window, ex.Message, "Не удалось выбрать папку", MessageBoxButton.OK, MessageBoxImage.Warning);
            }
            finally { box.Focus(); box.CaretIndex = box.Text.Length; }
        }

        void UpdateTitle()
        {
            update = registered || IsExistingApp();
            string product = String.IsNullOrEmpty(BuildInfo.Edition) ? "Lunaris" : "Lunaris Lite";
            window.Title = Text("Title").Text = (update ? "Обновление " : "Установка ") + product;
            Text("Label1").Text = update ? "Обновление файлов" : "Установка файлов";
            Text("ActionText").Text = update ? "Обновить" : "Установить";
            AutomationProperties.SetName(Button("Primary"), Text("ActionText").Text);
        }

        void Switch(Page target)
        {
            page = target;
            foreach (Page p in Enum.GetValues(typeof(Page))) Visible(p.ToString(), p == page);
            bool working = target == Page.Progress;
            Visible("Actions", !working);
            Button("Primary").IsEnabled = !working;
            Button("Exit").IsEnabled = !working;
            Button("Primary").Width = target == Page.Result ? Double.NaN : 234;
            if (target != Page.Result)
            {
                UpdateTitle();
                Text("Location").Text = program.Text;
                Text("Location").ToolTip = program.Text;
                Button("Secondary").Content = "Отмена";
            }
            AutomationProperties.SetName(Button("Primary"), Text("ActionText").Text);
            if (!animate) return;
            var group = Get<Canvas>(page.ToString());
            var slide = new TranslateTransform();
            group.RenderTransform = slide;
            group.BeginAnimation(UIElement.OpacityProperty, Tween(0, 1, 260));
            slide.BeginAnimation(TranslateTransform.YProperty, Tween(24, 0, 300));
            var runner = Get<Canvas>("Runner").RenderTransform;
            if (working)
            {
                var shimmer = new DoubleAnimation(0, Get<Grid>("ProgressTrack").Width, TimeSpan.FromMilliseconds(1500)) {
                    RepeatBehavior = RepeatBehavior.Forever
                };
                runner.BeginAnimation(TranslateTransform.XProperty, shimmer);
            }
            else runner.BeginAnimation(TranslateTransform.XProperty, null);
            if (page == Page.Result)
            {
                var badge = Get<Grid>("Badge").RenderTransform;
                badge.BeginAnimation(ScaleTransform.ScaleXProperty, Tween(.6, 1, 410));
                badge.BeginAnimation(ScaleTransform.ScaleYProperty, Tween(.6, 1, 410));
            }
        }

        bool IsExistingApp()
        {
            try
            {
                string path = Installer.LocalFolder(program.Text);
                return File.Exists(Path.Combine(path, "LunarisClient.exe")) &&
                    File.Exists(Path.Combine(path, @"app\LunarisClient.cfg"));
            }
            catch (Exception) { return false; }
        }

        void Step(int active)
        {
            for (int i = 0; i < 3; i++)
            {
                var label = Text("Label" + i);
                label.SetResourceReference(TextBlock.ForegroundProperty, i == active ? "Ink" : "Muted");
                label.FontWeight = i == active ? FontWeights.Bold : FontWeights.Normal;
                var icon = Get<ContentControl>("Step" + i);
                icon.Content = i < active ? "done" : i > active ? "waiting" : animate ? "active" : "static";
                AutomationProperties.SetName(icon, label.Text + (i < active ? " выполнено" : i > active ? " ожидает" : " выполняется"));
            }
        }

        void Finish(string error)
        {
            success = error == null;
            Text("ResultTitle").Text = success ? (update ? "Обновление завершено" : "Установка завершена") : "Ошибка установки";
            Text("Detail").Text = error ?? (restart ? "Для завершения перезагрузите компьютер." :
                "Lunaris client готов к работе.");
            Get<System.Windows.Shapes.Path>("Mark").Data = Geometry.Parse(success ?
                "M32,58 L49,74 L82,39" : "M35,35 L79,79 M35,79 L79,35");
            Text("ActionText").Text = !success ? "К параметрам" : restart ? "Готово" : "Открыть Lunaris";
            Button("Secondary").Content = "Закрыть";
            Visible("Secondary", !restart);
            Step(3);
            Switch(Page.Result);
        }

        async void Submit()
        {
            if (page == Page.Progress) return;
            if (page == Page.Result)
            {
                if (!success) { Switch(Page.Home); (registered ? data : program).Focus(); return; }
                if (!restart)
                {
                    try
                    {
                        Process.Start(new ProcessStartInfo(Path.Combine(program.Text, "LunarisClient.exe")) {
                            WorkingDirectory = program.Text, UseShellExecute = false
                        });
                    }
                    catch (Exception ex) { MessageBox.Show(window, ex.Message, "Не удалось открыть Lunaris"); return; }
                }
                window.Close();
                return;
            }
            try
            {
                program.Text = Installer.LocalFolder(program.Text);
                data.Text = Installer.LocalFolder(data.Text);
                var app = program.Text;
                var folder = data.Text;
                if ((app + "\\").StartsWith(folder + "\\", StringComparison.OrdinalIgnoreCase) ||
                    (folder + "\\").StartsWith(app + "\\", StringComparison.OrdinalIgnoreCase))
                    throw new ArgumentException("Выберите отдельные папки для программы и данных.");
                Switch(Page.Progress);
                Step(0);
                var status = new Progress<int>(Step);
                var args = new[] { "/VERYSILENT", "/SUPPRESSMSGBOXES", "/NORESTART", "/RESTARTEXITCODE=3010",
                    "/DIR=" + app, "/DATADIR=" + folder,
                    "/DESKTOPSHORTCUT=" + (Get<CheckBox>("DesktopShortcut").IsChecked == true ? "1" : "0") };
                exitCode = await Task.Run(() => Installer.Run(args, ((IProgress<int>)status).Report));
                restart = exitCode == 3010;
                if (animate) await Task.Delay(420);
                Finish(null);
            }
            catch (Exception ex) { exitCode = 1; Finish(ex.Message); }
        }
    }
}
