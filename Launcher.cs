using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Windows.Forms;

internal static class Launcher
{
    [STAThread]
    private static void Main()
    {
        string folder = AppDomain.CurrentDomain.BaseDirectory;
        string script = Path.Combine(folder, "source", "desktop_ui.py");
        if (!File.Exists(script))
        {
            ShowError("Extract the entire Reno USB Camera folder before opening the app.");
            return;
        }

        foreach (string pythonw in FindPython(folder))
        {
            if (!File.Exists(pythonw) || !HasDependencies(pythonw)) continue;
            try
            {
                Process.Start(new ProcessStartInfo(pythonw, "-B \"" + script + "\"")
                {
                    WorkingDirectory = folder,
                    UseShellExecute = false,
                    CreateNoWindow = true
                });
                return;
            }
            catch (System.ComponentModel.Win32Exception) { }
        }

        ShowError("Install Python 3.12 (64-bit) with Tk, then run python -m pip install -r source\\requirements.txt.");
    }

    private static bool HasDependencies(string pythonw)
    {
        string python = Path.Combine(Path.GetDirectoryName(pythonw), "python.exe");
        if (!File.Exists(python)) return false;
        try
        {
            using (Process probe = Process.Start(new ProcessStartInfo(python, "-c \"import av, numpy, tkinter\"" )
            {
                UseShellExecute = false,
                CreateNoWindow = true
            }))
            {
                return probe != null && probe.WaitForExit(4000) && probe.ExitCode == 0;
            }
        }
        catch (System.ComponentModel.Win32Exception) { return false; }
    }

    private static IEnumerable<string> FindPython(string folder)
    {
        yield return Path.Combine(folder, ".venv", "Scripts", "pythonw.exe");
        string installs = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Programs", "Python");
        yield return Path.Combine(installs, "Python312", "pythonw.exe");
        foreach (string location in (Environment.GetEnvironmentVariable("PATH") ?? "").Split(';'))
        {
            string entry = location.Trim().Trim('"');
            if (entry.Length == 0) continue;
            yield return Path.Combine(entry, "pythonw.exe");
        }
    }

    private static void ShowError(string message)
    {
        MessageBox.Show(message, "Reno USB Camera", MessageBoxButtons.OK, MessageBoxIcon.Error);
    }
}
