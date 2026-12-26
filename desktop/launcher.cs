using System;
using System.Diagnostics;
using System.IO;
using System.Windows.Forms;

static class Launcher
{
    [STAThread]
    static void Main()
    {
        string selfDir = AppDomain.CurrentDomain.BaseDirectory.TrimEnd('\\', '/');
        string driveRoot = Path.GetPathRoot(selfDir) ?? "";
        // Default: <drive>\_video_tracker_core\app.py (or set STUDY_TRACKER_CORE env var)
        string envCore = Environment.GetEnvironmentVariable("STUDY_TRACKER_CORE");
        string coreScript = !string.IsNullOrWhiteSpace(envCore)
            ? envCore
            : Path.Combine(driveRoot, "_video_tracker_core", "app.py");

        // Uses pythonw.exe from PATH by default (or set STUDY_TRACKER_PYTHONW env var)
        string envPythonw = Environment.GetEnvironmentVariable("STUDY_TRACKER_PYTHONW");
        string pythonw = !string.IsNullOrWhiteSpace(envPythonw) ? envPythonw : "pythonw.exe";

        if (!File.Exists(coreScript))
        {
            MessageBox.Show(
                "Core script not found:\n" + coreScript + "\n\nSet STUDY_TRACKER_CORE if placed elsewhere.",
                "StudyTracker Launcher",
                MessageBoxButtons.OK,
                MessageBoxIcon.Error
            );
            return;
        }

        try
        {
            var psi = new ProcessStartInfo
            {
                FileName = pythonw,
                Arguments = "\"" + coreScript + "\" --folder \"" + selfDir + "\"",
                WorkingDirectory = selfDir,
                UseShellExecute = false,
                CreateNoWindow = true
            };
            Process.Start(psi);
        }
        catch (Exception ex)
        {
            MessageBox.Show(
                "Failed to launch pythonw.exe:\n" + ex.Message + "\n\nEnsure Python is on PATH or set STUDY_TRACKER_PYTHONW.",
                "StudyTracker Launcher",
                MessageBoxButtons.OK,
                MessageBoxIcon.Error
            );
        }
    }
}
