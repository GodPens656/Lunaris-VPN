using System;
using System.IO;
using System.Runtime.InteropServices;

namespace LunarisSetup
{
    // .NET Framework has no WPF OpenFolderDialog. Use the same Windows shell picker directly.
    internal static class FolderPicker
    {
        const uint PickFolders = 0x20, ForceFileSystem = 0x40, NoChangeDir = 0x8;
        const uint FileSystemPath = 0x80058000;
        const int Cancelled = unchecked((int)0x800704C7);

        [ComImport, Guid("DC1C5A9C-E88A-4DDE-A5A1-60F82A20AEF7")]
        class FileOpenDialog { }

        // Keep the native method order through GetResult (ShObjIdl_core.h).
        [ComImport, Guid("42F85136-DB7E-439C-85F1-E4075D135FC8"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        interface IFileDialog
        {
            [PreserveSig] int Show(IntPtr owner);
            void SetFileTypes(uint count, IntPtr types);
            void SetFileTypeIndex(uint index);
            void GetFileTypeIndex(out uint index);
            void Advise(IntPtr events, out uint cookie);
            void Unadvise(uint cookie);
            void SetOptions(uint options);
            void GetOptions(out uint options);
            void SetDefaultFolder(IShellItem item);
            void SetFolder(IShellItem item);
            void GetFolder(out IShellItem item);
            void GetCurrentSelection(out IShellItem item);
            void SetFileName([MarshalAs(UnmanagedType.LPWStr)] string name);
            void GetFileName(out IntPtr name);
            void SetTitle([MarshalAs(UnmanagedType.LPWStr)] string title);
            void SetOkButtonLabel([MarshalAs(UnmanagedType.LPWStr)] string label);
            void SetFileNameLabel([MarshalAs(UnmanagedType.LPWStr)] string label);
            void GetResult(out IShellItem item);
        }

        [ComImport, Guid("43826D1E-E718-42EE-BC55-A1E261C37BFE"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        interface IShellItem
        {
            void BindToHandler(IntPtr context, ref Guid handler, ref Guid iid, out IntPtr result);
            void GetParent(out IShellItem parent);
            void GetDisplayName(uint format, [MarshalAs(UnmanagedType.LPWStr)] out string name);
        }

        [DllImport("shell32.dll", CharSet = CharSet.Unicode, ExactSpelling = true)]
        static extern int SHCreateItemFromParsingName(string path, IntPtr context, ref Guid iid, out IShellItem item);

        internal static string Pick(IntPtr owner, string title, string initial)
        {
            var dialog = (IFileDialog)new FileOpenDialog();
            IShellItem folder = null, result = null;
            try
            {
                uint options;
                dialog.GetOptions(out options);
                dialog.SetOptions(options | PickFolders | ForceFileSystem | NoChangeDir);
                dialog.SetTitle(title);
                // A fresh install usually points to a folder that does not exist yet.
                string path = initial.Trim();
                try
                {
                    if (!Path.IsPathRooted(path)) path = null;
                    while (!String.IsNullOrEmpty(path) && !Directory.Exists(path))
                        path = Path.GetDirectoryName(path);
                }
                catch (ArgumentException) { path = null; }
                catch (PathTooLongException) { path = null; }
                var iid = typeof(IShellItem).GUID;
                if (!String.IsNullOrEmpty(path) && SHCreateItemFromParsingName(path, IntPtr.Zero, ref iid, out folder) == 0)
                    dialog.SetFolder(folder);
                int hr = dialog.Show(owner);
                if (hr == Cancelled) return null;
                Marshal.ThrowExceptionForHR(hr);
                dialog.GetResult(out result);
                result.GetDisplayName(FileSystemPath, out path);
                return path;
            }
            finally
            {
                if (result != null) Marshal.ReleaseComObject(result);
                if (folder != null) Marshal.ReleaseComObject(folder);
                Marshal.ReleaseComObject(dialog);
            }
        }
    }
}
