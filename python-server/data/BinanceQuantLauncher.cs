using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Net;
using System.Reflection;
using System.Threading;
using System.Windows.Forms;

[assembly: AssemblyTitle("Binance & MT5 Quant Terminal")]
[assembly: AssemblyDescription("Multi-Platform AI Quant & ICT Trading Desktop Application (Chrome Platform)")]
[assembly: AssemblyProduct("Binance Quant Terminal")]
[assembly: AssemblyVersion("3.3.0.0")]

namespace BinanceQuantApp
{
    public class QuantTrayContext : ApplicationContext
    {
        public const string EXPECTED_API_VERSION = "3.3.0-mt5-ict-docs";

        private readonly string _rootDir;
        private readonly int _port = 8080;
        private readonly object _healLock = new object();

        private Process _backendProc;
        private Process _chromeProc;
        private DateTime _chromeLaunchTime;
        private bool _backendOwnedByUs = false;
        private volatile bool _isShuttingDown = false;
        private int _healingInProgress = 0;
        private int _consecutiveHealthFailures = 0;
        private DateTime _lastHealthCheckUtc = DateTime.MinValue;
        private DateTime _lastBackendSpawnUtc = DateTime.MinValue;

        private NotifyIcon _trayIcon;
        private System.Windows.Forms.Timer _monitorTimer;

        public QuantTrayContext(string rootDir)
        {
            _rootDir = rootDir;
            InitializeTray();
            StartEngineAndOpenChrome();
        }

        private void InitializeTray()
        {
            Icon appIcon = SystemIcons.Application;
            try
            {
                appIcon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
            }
            catch { }

            ContextMenuStrip menu = new ContextMenuStrip();

            ToolStripMenuItem openItem = new ToolStripMenuItem("📈 Mở Giao Diện Quant Terminal (Google Chrome App)");
            openItem.Font = new Font(openItem.Font, FontStyle.Bold);
            openItem.Click += (s, e) => OpenChromeAppWindow(false);
            menu.Items.Add(openItem);

            ToolStripMenuItem apiItem = new ToolStripMenuItem("🔑 Chọn Ví (Binance / MT5) & Quản Lý Kết Nối");
            apiItem.Click += (s, e) => OpenChromeAppWindow(true);
            menu.Items.Add(apiItem);

            ToolStripMenuItem stopAutoItem = new ToolStripMenuItem("🛑 Tắt Khẩn Cấp Auto Bot (Về Đánh Tay)");
            stopAutoItem.Click += (s, e) => EmergencyStopAutoBot();
            menu.Items.Add(stopAutoItem);

            menu.Items.Add(new ToolStripSeparator());

            ToolStripMenuItem exitItem = new ToolStripMenuItem("🚪 Thoát Hoàn Toàn Ứng Dụng");
            exitItem.Click += (s, e) => ShutdownAndExit();
            menu.Items.Add(exitItem);

            _trayIcon = new NotifyIcon
            {
                Icon = appIcon,
                Text = "Multi-Platform AI Quant & ICT Terminal",
                ContextMenuStrip = menu,
                Visible = true
            };
            _trayIcon.DoubleClick += (s, e) => OpenChromeAppWindow(false);
        }

        private bool CheckEndpointVersion(string url, int timeoutMs)
        {
            try
            {
                HttpWebRequest req = (HttpWebRequest)WebRequest.Create(url);
                req.Method = "GET";
                req.Timeout = timeoutMs;
                req.ReadWriteTimeout = timeoutMs;
                req.KeepAlive = false;
                using (HttpWebResponse resp = (HttpWebResponse)req.GetResponse())
                {
                    if (resp.StatusCode != HttpStatusCode.OK)
                    {
                        return false;
                    }
                    using (Stream stream = resp.GetResponseStream())
                    {
                        if (stream == null)
                        {
                            return false;
                        }
                        using (StreamReader reader = new StreamReader(stream))
                        {
                            string body = reader.ReadToEnd();
                            return !string.IsNullOrEmpty(body) && body.Contains(EXPECTED_API_VERSION);
                        }
                    }
                }
            }
            catch
            {
                return false;
            }
        }

        private bool IsBackendAlive()
        {
            string healthUrl = string.Format("http://127.0.0.1:{0}/api/health", _port);
            if (CheckEndpointVersion(healthUrl, 1200))
            {
                return true;
            }
            string fallbackUrl = string.Format("http://127.0.0.1:{0}/api/action?cmd=auth_status", _port);
            return CheckEndpointVersion(fallbackUrl, 1500);
        }

        private string FindPythonExe()
        {
            string[] candidates = new string[]
            {
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Python", "bin", "pythonw.exe"),
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Python", "bin", "python.exe"),
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), @"Python\bin\pythonw.exe"),
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), @"Python\bin\python.exe"),
                "pythonw.exe",
                "python.exe"
            };
            foreach (string c in candidates)
            {
                if (Path.IsPathRooted(c))
                {
                    if (File.Exists(c)) return c;
                }
                else
                {
                    return c;
                }
            }
            return "python.exe";
        }

        public static string FindGoogleChromeOrFallback()
        {
            string[] chromeCandidates = new string[]
            {
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), @"Google\Chrome\Application\chrome.exe"),
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFilesX86), @"Google\Chrome\Application\chrome.exe"),
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), @"Google\Chrome\Application\chrome.exe"),
                @"C:\Program Files\Google\Chrome\Application\chrome.exe",
                @"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe"
            };
            foreach (string p in chromeCandidates)
            {
                if (!string.IsNullOrEmpty(p) && File.Exists(p)) return p;
            }

            string[] edgeFallback = new string[]
            {
                @"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe",
                @"C:\Program Files\Microsoft\Edge\Application\msedge.exe"
            };
            foreach (string p in edgeFallback)
            {
                if (File.Exists(p)) return p;
            }
            return null;
        }

        private bool EnsureBackendRunning(bool waitUntilReady, bool showErrorOnFailure)
        {
            if (_isShuttingDown)
            {
                return false;
            }

            lock (_healLock)
            {
                if (IsBackendAlive())
                {
                    _consecutiveHealthFailures = 0;
                    return true;
                }

                // Nếu vừa mới khởi chạy backend trong 8 giây gần đây và tiến trình vẫn đang chạy, chờ khởi động nốt
                if (_backendProc != null)
                {
                    try
                    {
                        if (!_backendProc.HasExited && (DateTime.UtcNow - _lastBackendSpawnUtc).TotalSeconds < 8.0)
                        {
                            if (!waitUntilReady)
                            {
                                return true;
                            }
                        }
                    }
                    catch { }
                }

                string pyExe = FindPythonExe();
                string scriptPath = Path.Combine(_rootDir, "desktop_app.py");
                ProcessStartInfo psi = new ProcessStartInfo
                {
                    FileName = pyExe,
                    Arguments = string.Format("\"{0}\" --no-window --port {1}", scriptPath, _port),
                    WorkingDirectory = _rootDir,
                    UseShellExecute = false,
                    CreateNoWindow = true,
                    WindowStyle = ProcessWindowStyle.Hidden
                };

                try
                {
                    _backendProc = Process.Start(psi);
                    _backendOwnedByUs = true;
                    _lastBackendSpawnUtc = DateTime.UtcNow;
                    _consecutiveHealthFailures = 0;
                }
                catch (Exception ex)
                {
                    if (showErrorOnFailure)
                    {
                        MessageBox.Show(
                            "Không thể khởi động Python Quant Engine: " + ex.Message,
                            "Binance Quant Terminal",
                            MessageBoxButtons.OK,
                            MessageBoxIcon.Error
                        );
                    }
                    return false;
                }
            }

            if (waitUntilReady)
            {
                DateTime deadline = DateTime.UtcNow.AddSeconds(16);
                while (DateTime.UtcNow < deadline && !_isShuttingDown)
                {
                    if (IsBackendAlive())
                    {
                        _consecutiveHealthFailures = 0;
                        return true;
                    }
                    Thread.Sleep(200);
                }
                return IsBackendAlive();
            }

            return true;
        }

        private void EnsureBackendRunning()
        {
            EnsureBackendRunning(false, false);
        }

        private void StartEngineAndOpenChrome()
        {
            bool ready = EnsureBackendRunning(true, true);
            if (!ready && _backendProc == null)
            {
                ShutdownAndExit();
                return;
            }

            _lastHealthCheckUtc = DateTime.UtcNow;
            OpenChromeAppWindow(true);

            _monitorTimer = new System.Windows.Forms.Timer { Interval = 1500 };
            _monitorTimer.Tick += OnMonitorTick;
            _monitorTimer.Start();
        }

        private void OpenChromeAppWindow(bool isInitialOrOnboarding)
        {
            if (!isInitialOrOnboarding && !IsBackendAlive())
            {
                EnsureBackendRunning(true, false);
            }

            string url = string.Format("http://127.0.0.1:{0}/?desktop=1", _port);
            string chromeExe = FindGoogleChromeOrFallback();
            if (string.IsNullOrEmpty(chromeExe))
            {
                Process.Start(url);
                return;
            }

            string profileDir = Path.Combine(_rootDir, "data", "chrome_app_profile");
            try { Directory.CreateDirectory(profileDir); } catch { }

            string args = string.Format(
                "--app={0} --window-size=1500,920 --user-data-dir=\"{1}\" --no-first-run --no-default-browser-check --disable-features=Translate --class=BinanceQuantTerminal",
                url,
                profileDir
            );

            ProcessStartInfo psi = new ProcessStartInfo
            {
                FileName = chromeExe,
                Arguments = args,
                WorkingDirectory = _rootDir,
                UseShellExecute = false,
                CreateNoWindow = true
            };

            try
            {
                _chromeLaunchTime = DateTime.UtcNow;
                _chromeProc = Process.Start(psi);
            }
            catch
            {
                Process.Start(url);
            }
        }

        private void EmergencyStopAutoBot()
        {
            try
            {
                HttpWebRequest req = (HttpWebRequest)WebRequest.Create(
                    string.Format("http://127.0.0.1:{0}/api/action?cmd=auto_config&enable=0", _port)
                );
                req.Timeout = 2000;
                req.KeepAlive = false;
                using (HttpWebResponse resp = (HttpWebResponse)req.GetResponse()) { }
                _trayIcon.ShowBalloonTip(
                    2500,
                    "Binance Quant Terminal",
                    "Đã TẮT Auto Bot và chuyển về Chế độ Đánh Tay an toàn.",
                    ToolTipIcon.Info
                );
            }
            catch { }
        }

        private void RunWatchdogCheckAsync(bool backendExited)
        {
            if (_isShuttingDown)
            {
                return;
            }
            if (Interlocked.CompareExchange(ref _healingInProgress, 1, 0) != 0)
            {
                return;
            }

            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    if (_isShuttingDown)
                    {
                        return;
                    }

                    if (IsBackendAlive())
                    {
                        _consecutiveHealthFailures = 0;
                        return;
                    }

                    double sinceSpawnSec = (DateTime.UtcNow - _lastBackendSpawnUtc).TotalSeconds;
                    if (!backendExited && sinceSpawnSec < 10.0)
                    {
                        return;
                    }

                    _consecutiveHealthFailures++;
                    if (backendExited || _consecutiveHealthFailures >= 2)
                    {
                        _consecutiveHealthFailures = 0;
                        EnsureBackendRunning();
                    }
                }
                catch { }
                finally
                {
                    Interlocked.Exchange(ref _healingInProgress, 0);
                }
            });
        }

        private void OnMonitorTick(object sender, EventArgs e)
        {
            if (_isShuttingDown)
            {
                return;
            }

            if (_chromeProc != null)
            {
                try
                {
                    if (_chromeProc.HasExited)
                    {
                        double aliveSec = (DateTime.UtcNow - _chromeLaunchTime).TotalSeconds;
                        _chromeProc = null;
                        // If Chrome ran as a dedicated window (> 3.5s) and user closed it, shut down cleanly
                        if (aliveSec >= 3.5)
                        {
                            ShutdownAndExit();
                            return;
                        }
                    }
                }
                catch
                {
                    _chromeProc = null;
                }
            }

            bool backendExited = false;
            if (_backendProc != null)
            {
                try
                {
                    if (_backendProc.HasExited)
                    {
                        backendExited = true;
                    }
                }
                catch
                {
                    backendExited = true;
                }
            }

            DateTime nowUtc = DateTime.UtcNow;
            if (backendExited || (nowUtc - _lastHealthCheckUtc).TotalSeconds >= 4.0)
            {
                _lastHealthCheckUtc = nowUtc;
                RunWatchdogCheckAsync(backendExited);
            }
        }

        private void ShutdownAndExit()
        {
            _isShuttingDown = true;

            if (_monitorTimer != null)
            {
                _monitorTimer.Stop();
                _monitorTimer.Dispose();
                _monitorTimer = null;
            }
            if (_trayIcon != null)
            {
                _trayIcon.Visible = false;
                _trayIcon.Dispose();
                _trayIcon = null;
            }
            if (_backendOwnedByUs && _backendProc != null)
            {
                try
                {
                    if (!_backendProc.HasExited)
                    {
                        _backendProc.Kill();
                    }
                }
                catch { }
            }
            Application.Exit();
        }
    }

    public static class Program
    {
        [STAThread]
        public static int Main(string[] args)
        {
            string exeDir = Path.GetDirectoryName(Assembly.GetExecutingAssembly().Location);
            if (string.IsNullOrEmpty(exeDir) || !File.Exists(Path.Combine(exeDir, "desktop_app.py")))
            {
                exeDir = Environment.CurrentDirectory;
            }

            foreach (string a in args)
            {
                if (a == "--verify" || a == "--verify-chrome")
                {
                    string browser = QuantTrayContext.FindGoogleChromeOrFallback();
                    Console.WriteLine(
                        "EXE_VERIFY_OK | API_VERSION=" + QuantTrayContext.EXPECTED_API_VERSION +
                        " | PLATFORM=" + (browser ?? "NONE") + " | ROOT=" + exeDir
                    );
                    return (!string.IsNullOrEmpty(browser) && browser.ToLowerInvariant().Contains("chrome.exe")) ? 0 : 2;
                }
            }

            bool createdNew = true;
            using (Mutex mutex = new Mutex(true, "Global\\BinanceQuantTerminal_SingleInstance_v2", out createdNew))
            {
                if (!createdNew)
                {
                    // Already running: just open/focus a Chrome app window pointing to existing engine
                    string chrome = QuantTrayContext.FindGoogleChromeOrFallback();
                    string url = "http://127.0.0.1:8080/?desktop=1";
                    if (!string.IsNullOrEmpty(chrome))
                    {
                        string profileDir = Path.Combine(exeDir, "data", "chrome_app_profile");
                        Process.Start(new ProcessStartInfo
                        {
                            FileName = chrome,
                            Arguments = string.Format("--app={0} --window-size=1500,920 --user-data-dir=\"{1}\" --no-first-run --no-default-browser-check", url, profileDir),
                            UseShellExecute = false
                        });
                    }
                    else
                    {
                        Process.Start(url);
                    }
                    return 0;
                }

                Application.EnableVisualStyles();
                Application.SetCompatibleTextRenderingDefault(false);
                Application.Run(new QuantTrayContext(exeDir));
            }
            return 0;
        }
    }
}

