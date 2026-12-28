using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Text;
using System.Windows;
using Microsoft.Win32;

namespace LunarisSetup
{
    // Keep MSI ownership, upgrades, migration and rollback in the existing Inno engine.
    internal static class Installer
    {
        [DllImport("msi.dll", CharSet = CharSet.Unicode)]
        static extern uint MsiEnumRelatedProducts(string upgrade, uint reserved, uint index, StringBuilder product);
        [DllImport("msi.dll", CharSet = CharSet.Unicode)]
        static extern uint MsiGetProductInfo(string product, string key, StringBuilder value, ref uint length);

        static string Property(string product, string key)
        {
            uint size = 32768;
            var value = new StringBuilder((int)size);
            return MsiGetProductInfo(product, key, value, ref size) == 0 ? value.ToString() : "";
        }

        public static string RegisteredFolder()
        {
            var code = new StringBuilder(39);
            Version newest = new Version(0, 0);
            string result = null;
            for (uint i = 0; MsiEnumRelatedProducts(BuildInfo.Upgrade, 0, i, code) == 0; ++i)
            {
                Version version;
                var location = Property(code.ToString(), "InstallLocation");
                if (location.Length > 0 && Version.TryParse(Property(code.ToString(), "VersionString"), out version)
                    && version >= newest)
                {
                    newest = version;
                    result = location;
                }
            }
            return result;
        }

        public static string LocalFolder(string text)
        {
            string path = text.Trim().Replace('/', '\\');
            if (path.Length < 4 || path[1] != ':' || path[2] != '\\' ||
                path.Substring(2).IndexOfAny(new[] { ':', '"', '*', '?', '<', '>', '|' }) >= 0)
                throw new ArgumentException("Укажите полный путь к папке на локальном диске.");
            path = Path.GetFullPath(path).TrimEnd('\\');
            if (path.Length < 4 || !Directory.Exists(Path.GetPathRoot(path)))
                throw new ArgumentException("Выберите папку на доступном локальном диске.");
            return path;
        }

        public static bool DesktopShortcut()
        {
            return File.Exists(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory),
                "LunarisClient.lnk"));
        }

        public static string DefaultData()
        {
            var path = Registry.GetValue(@"HKEY_CURRENT_USER\Software\LunarisClient", "DataDirectory", null) as string;
            return !String.IsNullOrWhiteSpace(path) ? path :
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "SeverVPN");
        }

        public static Stream Resource(string name)
        {
            return Assembly.GetExecutingAssembly().GetManifestResourceStream(name);
        }

        // ProcessStartInfo on .NET Framework has no ArgumentList. Quote even trailing slashes.
        static string Quote(string arg)
        {
            var result = new StringBuilder("\"");
            int slashes = 0;
            foreach (char c in arg)
            {
                if (c == '\\') { ++slashes; continue; }
                result.Append('\\', c == '"' ? 2 * slashes + 1 : slashes).Append(c);
                slashes = 0;
            }
            return result.Append('\\', 2 * slashes).Append('"').ToString();
        }

        static string ReadLog(string file)
        {
            try
            {
                using (var stream = File.Open(file, FileMode.Open, FileAccess.Read, FileShare.ReadWrite))
                using (var reader = new StreamReader(stream, Encoding.UTF8, true))
                    return reader.ReadToEnd();
            }
            catch (IOException) { return ""; }
        }

        static string Failure(string log)
        {
            const string marker = "Lunaris.Error=";
            int start = log.LastIndexOf(marker, StringComparison.Ordinal);
            if (start >= 0) return log.Substring(start + marker.Length).Split('\r', '\n')[0];
            if (log.Contains("Lunaris.Running")) return "Закройте Lunaris через меню в области уведомлений и повторите попытку.";
            if (log.Contains("Lunaris.Newer")) return "Уже установлена более новая версия Lunaris client.";
            return "Не удалось установить Lunaris. Проверьте права на запись и свободное место на диске.";
        }

        public static int Run(string[] args, Action<int> progress)
        {
            var folder = Path.Combine(Path.GetTempPath(), "Lunaris-" + Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(folder);
            var engine = Path.Combine(folder, "Setup.exe");
            var log = Path.Combine(folder, "Setup.log");
            try
            {
                using (var source = Resource("setup.exe"))
                using (var dest = new FileStream(engine, FileMode.CreateNew, FileAccess.Write, FileShare.None))
                    source.CopyTo(dest);
                var parameters = String.Join(" ", args.Select(Quote));
                if (progress != null) parameters += " " + Quote("/LOG=" + log);
                // Keep the extracted executable read-only while Inno runs.
                using (var guard = File.Open(engine, FileMode.Open, FileAccess.Read, FileShare.Read))
                using (var child = Process.Start(new ProcessStartInfo(engine, parameters) { UseShellExecute = false }))
                {
                    if (progress == null) child.WaitForExit();
                    else
                    {
                        int stage = 0;
                        while (!child.WaitForExit(120))
                        {
                            var text = ReadLog(log);
                            int next = text.Contains("Lunaris.Stage=finish") ? 2 :
                                text.Contains("Lunaris.Stage=files") ? 1 : 0;
                            if (next > stage) progress(stage = next);
                        }
                        if (child.ExitCode != 0 && child.ExitCode != 3010)
                            throw new InvalidOperationException(Failure(ReadLog(log)));
                        if (stage < 2) progress(2);
                    }
                    return child.ExitCode;
                }
            }
            finally
            {
                try { File.Delete(log); File.Delete(engine); Directory.Delete(folder); }
                catch (IOException) { }
                catch (UnauthorizedAccessException) { }
            }
        }

        [STAThread]
        public static int Main(string[] args)
        {
            // Preserve all Inno command line switches, especially the signed updater protocol.
            bool unattended = args.Any(a => a.Equals("/VERYSILENT", StringComparison.OrdinalIgnoreCase)
                || a.Equals("/SILENT", StringComparison.OrdinalIgnoreCase));
            try
            {
                if (args.Length != 0) return Run(args, null);
                return new Setup().Show();
            }
            catch (Exception ex)
            {
                if (!unattended) MessageBox.Show(ex.Message, "Установка Lunaris", MessageBoxButton.OK, MessageBoxImage.Error);
                return 1;
            }
        }
    }
}
