using System.Diagnostics;
using System.Net;
using System.Net.Http;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text.Json;
using System.Text.Json.Nodes;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

namespace TextBridge;

static class Program
{
    const string MutexName = "TextBridge.SingleInstance.v1";
    const string ShowEventName = "TextBridge.ShowWindow.v1";

    [STAThread]
    static void Main()
    {
        using var mutex = new Mutex(true, MutexName, out bool first);
        if (!first)
        {
            try { EventWaitHandle.OpenExisting(ShowEventName).Set(); } catch { }
            return;
        }
        ApplicationConfiguration.Initialize();
        var showEvent = new EventWaitHandle(false, EventResetMode.AutoReset, ShowEventName);
        var form = new MainForm();
        var t = new Thread(() =>
        {
            while (true)
            {
                showEvent.WaitOne();
                try { form.BeginInvoke(new Action(form.ShowFromTray)); } catch { }
            }
        }) { IsBackground = true };
        t.Start();
        Application.Run(form);
    }
}

class Settings
{
    public string LastIp { get; set; }
    public string Token { get; set; }
    public int X { get; set; } = -1;
    public int Y { get; set; } = -1;
    public int W { get; set; } = 1100;
    public int H { get; set; } = 740;
    public bool Maximized { get; set; }
    public bool TrayHintShown { get; set; }

    static string Dir => Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "TextBridge");
    static string FilePath => Path.Combine(Dir, "settings.json");

    public static Settings Load()
    {
        try { return JsonSerializer.Deserialize<Settings>(File.ReadAllText(FilePath)) ?? new Settings(); }
        catch { return new Settings(); }
    }

    public void Save()
    {
        try { Directory.CreateDirectory(Dir); File.WriteAllText(FilePath, JsonSerializer.Serialize(this)); } catch { }
    }
}

class MainForm : Form
{
    const int Port = 8787;
    readonly Settings settings = Settings.Load();
    readonly WebView2 web = new() { Dock = DockStyle.Fill, Visible = false };
    readonly Panel waitPanel = new() { Dock = DockStyle.Fill };
    readonly Label waitTitle = new() { AutoSize = false, TextAlign = ContentAlignment.MiddleCenter, Dock = DockStyle.Top, Height = 60 };
    readonly Label waitText = new() { AutoSize = false, TextAlign = ContentAlignment.TopCenter, Dock = DockStyle.Top, Height = 140 };
    readonly Button manualBtn = new() { Text = "Type the phone's IP address", AutoSize = true };
    readonly NotifyIcon tray = new();
    readonly HttpClient http = new(new SocketsHttpHandler { UseProxy = false, ConnectTimeout = TimeSpan.FromMilliseconds(900) })
    { Timeout = TimeSpan.FromMilliseconds(1500) };
    string phoneIp;
    string lastNotifyConv;
    bool quitting;
    bool searching;
    bool webReady;

    public MainForm()
    {
        Text = "TextBridge";
        Icon = LoadIcon();
        MinimumSize = new Size(700, 480);
        StartPosition = FormStartPosition.Manual;
        var area = Screen.PrimaryScreen.WorkingArea;
        Size = new Size(settings.W, settings.H);
        Location = settings.X >= 0 ? new Point(settings.X, settings.Y)
            : new Point(area.Left + (area.Width - Width) / 2, area.Top + (area.Height - Height) / 2);
        if (!Screen.AllScreens.Any(s => s.WorkingArea.IntersectsWith(Bounds)))
            Location = new Point(area.Left + 40, area.Top + 40);
        if (settings.Maximized) WindowState = FormWindowState.Maximized;

        bool dark = IsDarkMode();
        var bg = dark ? Color.FromArgb(32, 32, 32) : Color.FromArgb(243, 243, 243);
        var fg = dark ? Color.FromArgb(240, 240, 240) : Color.FromArgb(27, 27, 27);
        BackColor = bg;
        waitPanel.BackColor = bg;
        waitTitle.ForeColor = fg; waitText.ForeColor = dark ? Color.FromArgb(170, 170, 170) : Color.FromArgb(95, 95, 95);
        waitTitle.Font = new Font("Segoe UI Semibold", 16f);
        waitText.Font = new Font("Segoe UI", 11f);
        waitTitle.Text = "Looking for your phone...";
        waitText.Text = "Make sure your phone and this PC are both on your home WiFi\nand TextBridge is turned ON in the phone app.";
        var spacer = new Panel { Dock = DockStyle.Top, Height = 150, BackColor = bg };
        var btnHolder = new Panel { Dock = DockStyle.Top, Height = 50, BackColor = bg };
        manualBtn.Font = new Font("Segoe UI", 10f);
        manualBtn.Click += (_, _) => AskManualIp();
        btnHolder.Controls.Add(manualBtn);
        btnHolder.Resize += (_, _) => manualBtn.Location = new Point((btnHolder.Width - manualBtn.Width) / 2, 5);
        waitPanel.Controls.Add(btnHolder);
        waitPanel.Controls.Add(waitText);
        waitPanel.Controls.Add(waitTitle);
        waitPanel.Controls.Add(spacer);
        Controls.Add(web);
        Controls.Add(waitPanel);

        tray.Icon = Icon;
        tray.Text = "TextBridge";
        tray.Visible = true;
        var menu = new ContextMenuStrip();
        menu.Items.Add("Open TextBridge", null, (_, _) => ShowFromTray());
        menu.Items.Add("New message", null, (_, _) => { ShowFromTray(); Post(new JsonObject { ["type"] = "new" }); });
        menu.Items.Add("Find phone again", null, (_, _) => { ShowFromTray(); _ = Rediscover(force: true); });
        menu.Items.Add(new ToolStripSeparator());
        menu.Items.Add("Quit", null, (_, _) => { quitting = true; Close(); });
        tray.ContextMenuStrip = menu;
        tray.DoubleClick += (_, _) => ShowFromTray();
        tray.BalloonTipClicked += (_, _) =>
        {
            ShowFromTray();
            if (lastNotifyConv != null) Post(new JsonObject { ["type"] = "open", ["conv"] = lastNotifyConv });
        };

        Shown += async (_, _) => { await InitWeb(); _ = Rediscover(force: false); };
    }

    static Icon LoadIcon()
    {
        try
        {
            using var s = typeof(MainForm).Assembly.GetManifestResourceStream("app.ico");
            if (s != null) return new Icon(s);
        }
        catch { }
        return SystemIcons.Application;
    }

    static bool IsDarkMode()
    {
        try
        {
            using var k = Microsoft.Win32.Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Themes\Personalize");
            return (k?.GetValue("AppsUseLightTheme") as int?) == 0;
        }
        catch { return false; }
    }

    async Task InitWeb()
    {
        try
        {
            var dataDir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "TextBridge", "WebView2");
            var env = await CoreWebView2Environment.CreateAsync(null, dataDir);
            await web.EnsureCoreWebView2Async(env);
            var core = web.CoreWebView2;
            core.Settings.IsStatusBarEnabled = false;
            core.Settings.AreDevToolsEnabled = false;
            core.Settings.IsZoomControlEnabled = true;
            core.WebMessageReceived += OnWebMessage;
            core.NewWindowRequested += (_, e) =>
            {
                e.Handled = true;
                OpenExternal(e.Uri);
            };
            core.NavigationStarting += (_, e) =>
            {
                if (phoneIp != null && !e.Uri.StartsWith($"http://{phoneIp}:{Port}/"))
                {
                    e.Cancel = true;
                    OpenExternal(e.Uri);
                }
            };
            core.NavigationCompleted += (_, e) =>
            {
                if (!e.IsSuccess) _ = Rediscover(force: true);
            };
            webReady = true;
        }
        catch (Exception ex)
        {
            waitTitle.Text = "Microsoft Edge WebView2 is missing";
            waitText.Text = "Windows 11 normally has it. Install 'WebView2 Runtime' from Microsoft, then open TextBridge again.\n\n" + ex.Message;
        }
    }

    static void OpenExternal(string uri)
    {
        if (uri.StartsWith("http://") || uri.StartsWith("https://"))
            try { Process.Start(new ProcessStartInfo(uri) { UseShellExecute = true }); } catch { }
    }

    void Post(JsonObject o)
    {
        try { if (webReady && phoneIp != null) web.CoreWebView2.PostWebMessageAsString(o.ToJsonString()); } catch { }
    }

    void OnWebMessage(object sender, CoreWebView2WebMessageReceivedEventArgs e)
    {
        JsonNode msg;
        try { msg = JsonNode.Parse(e.TryGetWebMessageAsString()); } catch { return; }
        var type = (string)msg?["type"];
        switch (type)
        {
            case "token":
                var tok = (string)msg["token"];
                if (!string.IsNullOrEmpty(tok) && tok != settings.Token) { settings.Token = tok; settings.Save(); }
                break;
            case "notify":
                lastNotifyConv = (string)msg["conv"];
                var title = (string)msg["title"] ?? "New message";
                var body = (string)msg["body"] ?? "";
                if (body.Length > 240) body = body[..240] + "...";
                tray.ShowBalloonTip(6000, title, body.Length == 0 ? " " : body, ToolTipIcon.None);
                if (!ContainsFocus) FlashTaskbar();
                break;
            case "lost":
                _ = Rediscover(force: false);
                break;
        }
    }

    // ---------- finding the phone ----------

    async Task<bool> IsPhone(string ip)
    {
        try
        {
            var s = await http.GetStringAsync($"http://{ip}:{Port}/api/hello");
            return (string)JsonNode.Parse(s)?["app"] == "TextBridge";
        }
        catch { return false; }
    }

    async Task Rediscover(bool force)
    {
        if (searching) return;
        searching = true;
        try
        {
            if (!force && phoneIp != null && await IsPhone(phoneIp)) return;
            ShowWaiting();
            while (!IsDisposed)
            {
                if (settings.LastIp != null && await IsPhone(settings.LastIp)) { Connect(settings.LastIp); return; }
                var found = await ScanLan();
                if (found != null) { Connect(found); return; }
                await Task.Delay(4000);
            }
        }
        finally { searching = false; }
    }

    static IEnumerable<string> CandidateIps()
    {
        var seen = new HashSet<string>();
        foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (ni.OperationalStatus != OperationalStatus.Up) continue;
            if (ni.NetworkInterfaceType is not (NetworkInterfaceType.Wireless80211 or NetworkInterfaceType.Ethernet or NetworkInterfaceType.GigabitEthernet)) continue;
            var desc = (ni.Description + " " + ni.Name).ToLowerInvariant();
            if (desc.Contains("virtual") || desc.Contains("vmware") || desc.Contains("hyper-v") || desc.Contains("vpn") || desc.Contains("tailscale") || desc.Contains("wsl")) continue;
            foreach (var ua in ni.GetIPProperties().UnicastAddresses)
            {
                if (ua.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                var ip = ua.Address.GetAddressBytes();
                if (ip[0] == 169 && ip[1] == 254) continue;
                int prefix = Math.Clamp(ua.PrefixLength, 22, 30);
                uint addr = (uint)(ip[0] << 24 | ip[1] << 16 | ip[2] << 8 | ip[3]);
                uint mask = prefix == 0 ? 0 : 0xFFFFFFFFu << (32 - prefix);
                uint net = addr & mask;
                uint count = ~mask;
                // check this PC's own /24 first, then the rest of the subnet
                uint own24 = addr & 0xFFFFFF00u;
                var order = new List<uint>();
                for (uint i = 1; i < 255; i++) order.Add(own24 | i);
                for (uint i = 1; i < count; i++) { var a = net | i; if ((a & 0xFFFFFF00u) != own24) order.Add(a); }
                foreach (var a in order)
                {
                    if (a == addr) continue;
                    var s = $"{a >> 24}.{(a >> 16) & 255}.{(a >> 8) & 255}.{a & 255}";
                    if (seen.Add(s)) yield return s;
                }
            }
        }
    }

    async Task<string> ScanLan()
    {
        using var cts = new CancellationTokenSource();
        var gate = new SemaphoreSlim(96);
        string found = null;
        var tasks = new List<Task>();
        foreach (var ip in CandidateIps())
        {
            await gate.WaitAsync();
            if (found != null) { gate.Release(); break; }
            tasks.Add(Task.Run(async () =>
            {
                try
                {
                    using var c = new TcpClient();
                    var connect = c.ConnectAsync(ip, Port, cts.Token).AsTask();
                    if (await Task.WhenAny(connect, Task.Delay(600)) == connect && c.Connected)
                    {
                        if (await IsPhone(ip)) { found ??= ip; cts.Cancel(); }
                    }
                }
                catch { }
                finally { gate.Release(); }
            }));
        }
        try { await Task.WhenAll(tasks); } catch { }
        return found;
    }

    void ShowWaiting()
    {
        if (InvokeRequired) { BeginInvoke(new Action(ShowWaiting)); return; }
        web.Visible = false;
        waitPanel.Visible = true;
        waitTitle.Text = "Looking for your phone...";
    }

    void Connect(string ip)
    {
        if (InvokeRequired) { BeginInvoke(new Action(() => Connect(ip))); return; }
        phoneIp = ip;
        if (settings.LastIp != ip) { settings.LastIp = ip; settings.Save(); }
        if (!webReady) return;
        var url = $"http://{ip}:{Port}/" + (string.IsNullOrEmpty(settings.Token) ? "" : "#t=" + settings.Token);
        web.CoreWebView2.Navigate(url);
        waitPanel.Visible = false;
        web.Visible = true;
    }

    void AskManualIp()
    {
        using var f = new Form { Text = "Phone IP address", Width = 380, Height = 170, FormBorderStyle = FormBorderStyle.FixedDialog, StartPosition = FormStartPosition.CenterParent, MaximizeBox = false, MinimizeBox = false };
        var lbl = new Label { Text = "Type the IP shown in the TextBridge phone app (example 192.168.1.23):", Left = 12, Top = 12, Width = 340, Height = 36 };
        var box = new TextBox { Left = 12, Top = 52, Width = 340, Text = settings.LastIp ?? "" };
        var ok = new Button { Text = "Connect", Left = 262, Top = 86, Width = 90, DialogResult = DialogResult.OK };
        f.Controls.AddRange(new Control[] { lbl, box, ok });
        f.AcceptButton = ok;
        if (f.ShowDialog(this) == DialogResult.OK && IPAddress.TryParse(box.Text.Trim(), out var addr))
        {
            settings.LastIp = addr.ToString(); settings.Save();
            _ = Task.Run(async () =>
            {
                if (await IsPhone(addr.ToString())) Connect(addr.ToString());
                else BeginInvoke(new Action(() => MessageBox.Show(this, "No TextBridge phone answered at " + addr + ".\nCheck the phone is on home WiFi and TextBridge is ON.", "TextBridge")));
            });
        }
    }

    // ---------- window / tray ----------

    public void ShowFromTray()
    {
        Show();
        if (WindowState == FormWindowState.Minimized) WindowState = FormWindowState.Normal;
        Activate();
        BringToFront();
    }

    [System.Runtime.InteropServices.DllImport("user32.dll")]
    static extern bool FlashWindow(IntPtr hwnd, bool invert);

    void FlashTaskbar() { try { FlashWindow(Handle, true); } catch { } }

    void SaveBounds()
    {
        settings.Maximized = WindowState == FormWindowState.Maximized;
        var b = WindowState == FormWindowState.Normal ? Bounds : RestoreBounds;
        settings.X = b.X; settings.Y = b.Y; settings.W = b.Width; settings.H = b.Height;
        settings.Save();
    }

    protected override void OnFormClosing(FormClosingEventArgs e)
    {
        SaveBounds();
        if (!quitting && e.CloseReason == CloseReason.UserClosing)
        {
            e.Cancel = true;
            Hide();
            if (!settings.TrayHintShown)
            {
                settings.TrayHintShown = true; settings.Save();
                tray.ShowBalloonTip(5000, "TextBridge is still running", "It keeps getting your texts. Right-click the tray icon and pick Quit to close it fully.", ToolTipIcon.None);
            }
            return;
        }
        tray.Visible = false;
        tray.Dispose();
        base.OnFormClosing(e);
    }
}
