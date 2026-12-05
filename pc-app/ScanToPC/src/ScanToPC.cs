// Scan to PC — penerima hasil scan dari aplikasi Data Check (Android) di jaringan Wi-Fi yang sama.
// Cara kerja koneksi terinspirasi LocalSend: penemuan lewat UDP multicast + REST/HTTP di jaringan lokal.
// Setiap resi yang diterima diketik ke jendela yang sedang aktif (seperti scanner Bluetooth), diikuti Enter.
//
// Dikompilasi dengan compiler .NET Framework 4.8 bawaan Windows (C# 5) — lihat build.bat.

using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;
using System.Windows.Forms;

namespace ScanToPC
{
    static class Program
    {
        public const int HttpPort = 53318;
        public const int DiscoveryPort = 53319;
        public static readonly IPAddress MulticastGroup = IPAddress.Parse("224.0.0.168");
        public const string Version = "1.1.0";

        [STAThread]
        static void Main()
        {
            bool created;
            using (var mutex = new Mutex(true, "ScanToPC_DataCheck_SingleInstance", out created))
            {
                if (!created)
                {
                    MessageBox.Show("Scan to PC sudah berjalan.", "Scan to PC", MessageBoxButtons.OK, MessageBoxIcon.Information);
                    return;
                }
                Application.EnableVisualStyles();
                Application.SetCompatibleTextRenderingDefault(false);
                Application.Run(new MainForm());
            }
        }
    }

    // ---------------------------------------------------------------- Konfigurasi
    class Config
    {
        public string Id;
        public string Suffix = "enter";      // enter | tab | none
        public bool Active = true;
        public bool Tray = true;            // sembunyikan ke system tray saat diminimalkan
        public Dictionary<string, string> Tokens = new Dictionary<string, string>(); // token -> nama HP

        static string Dir
        {
            get
            {
                // SCANTOPC_CONFIG_DIR hanya untuk pengujian otomatis
                string d = Environment.GetEnvironmentVariable("SCANTOPC_CONFIG_DIR");
                return string.IsNullOrEmpty(d) ? Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "ScanToPC") : d;
            }
        }
        static string FilePath { get { return Path.Combine(Dir, "config.txt"); } }

        public static Config Load()
        {
            var c = new Config();
            try
            {
                if (File.Exists(FilePath))
                {
                    foreach (var line in File.ReadAllLines(FilePath, Encoding.UTF8))
                    {
                        int i = line.IndexOf('=');
                        if (i <= 0) continue;
                        string k = line.Substring(0, i), v = line.Substring(i + 1);
                        if (k == "id") c.Id = v;
                        else if (k == "suffix") c.Suffix = v;
                        else if (k == "active") c.Active = v != "0";
                        else if (k == "tray") c.Tray = v != "0";
                        else if (k == "token")
                        {
                            int j = v.IndexOf('|');
                            if (j > 0) c.Tokens[v.Substring(0, j)] = v.Substring(j + 1);
                        }
                    }
                }
            }
            catch { }
            if (string.IsNullOrEmpty(c.Id)) { c.Id = Crypto.RandomHex(8); c.Save(); }
            return c;
        }

        public void Save()
        {
            try
            {
                Directory.CreateDirectory(Dir);
                var sb = new StringBuilder();
                sb.AppendLine("id=" + Id);
                sb.AppendLine("suffix=" + Suffix);
                sb.AppendLine("active=" + (Active ? "1" : "0"));
                sb.AppendLine("tray=" + (Tray ? "1" : "0"));
                lock (Tokens)
                    foreach (var t in Tokens) sb.AppendLine("token=" + t.Key + "|" + t.Value.Replace("\n", " ").Replace("\r", " "));
                File.WriteAllText(FilePath, sb.ToString(), Encoding.UTF8);
            }
            catch { }
        }
    }

    static class Crypto
    {
        static readonly RNGCryptoServiceProvider Rng = new RNGCryptoServiceProvider();

        public static string RandomHex(int bytes)
        {
            var b = new byte[bytes];
            lock (Rng) Rng.GetBytes(b);
            return BitConverter.ToString(b).Replace("-", "").ToLowerInvariant();
        }

        public static string RandomPin()
        {
            var b = new byte[4];
            lock (Rng) Rng.GetBytes(b);
            return (BitConverter.ToUInt32(b, 0) % 1000000).ToString("D6");
        }
    }

    // ---------------------------------------------------------------- Pengetik (SendInput)
    static class Typer
    {
        [StructLayout(LayoutKind.Sequential)]
        struct INPUT { public uint type; public InputUnion U; }

        [StructLayout(LayoutKind.Explicit)]
        struct InputUnion
        {
            [FieldOffset(0)] public MOUSEINPUT mi;
            [FieldOffset(0)] public KEYBDINPUT ki;
        }

        [StructLayout(LayoutKind.Sequential)]
        struct MOUSEINPUT { public int dx; public int dy; public uint mouseData; public uint dwFlags; public uint time; public IntPtr dwExtraInfo; }

        [StructLayout(LayoutKind.Sequential)]
        struct KEYBDINPUT { public ushort wVk; public ushort wScan; public uint dwFlags; public uint time; public IntPtr dwExtraInfo; }

        const uint INPUT_KEYBOARD = 1, KEYEVENTF_KEYUP = 0x0002, KEYEVENTF_UNICODE = 0x0004;

        [DllImport("user32.dll", SetLastError = true)]
        static extern uint SendInput(uint nInputs, INPUT[] pInputs, int cbSize);

        [DllImport("user32.dll")]
        public static extern IntPtr GetForegroundWindow();

        [DllImport("user32.dll")]
        static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint processId);

        [DllImport("user32.dll", CharSet = CharSet.Unicode)]
        static extern int GetWindowText(IntPtr hWnd, StringBuilder text, int count);

        /// Judul jendela yang sedang aktif (tujuan ketikan), untuk ditampilkan di log.
        public static string ForegroundTitle()
        {
            var sb = new StringBuilder(256);
            GetWindowText(GetForegroundWindow(), sb, sb.Capacity);
            string t = sb.ToString().Trim();
            if (t.Length == 0) return "(jendela tanpa judul)";
            return t.Length > 40 ? t.Substring(0, 40) + "…" : t;
        }

        public static bool ForegroundIsSelf()
        {
            uint pid;
            GetWindowThreadProcessId(GetForegroundWindow(), out pid);
            return pid == (uint)System.Diagnostics.Process.GetCurrentProcess().Id;
        }

        static INPUT Key(ushort vk, ushort scan, uint flags)
        {
            var i = new INPUT { type = INPUT_KEYBOARD };
            i.U.ki = new KEYBDINPUT { wVk = vk, wScan = scan, dwFlags = flags };
            return i;
        }

        /// Ketik teks (karakter Unicode, tidak tergantung layout keyboard) lalu tombol akhiran.
        public static bool Type(string text, string suffix)
        {
            var list = new List<INPUT>();
            foreach (char ch in text)
            {
                list.Add(Key(0, ch, KEYEVENTF_UNICODE));
                list.Add(Key(0, ch, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP));
            }
            ushort vk = suffix == "tab" ? (ushort)0x09 : suffix == "enter" ? (ushort)0x0D : (ushort)0;
            if (vk != 0)
            {
                list.Add(Key(vk, 0, 0));
                list.Add(Key(vk, 0, KEYEVENTF_KEYUP));
            }
            var arr = list.ToArray();
            uint sent = SendInput((uint)arr.Length, arr, Marshal.SizeOf(typeof(INPUT)));
            return sent == arr.Length;
        }
    }

    // ---------------------------------------------------------------- Server
    class ScanEvent
    {
        public DateTime Time;
        public string Code;
        public string Device;
        public string Status;
    }

    class Server
    {
        readonly Config cfg;
        // SCANTOPC_TEST_PIN hanya untuk pengujian otomatis
        public volatile string Pin = Environment.GetEnvironmentVariable("SCANTOPC_TEST_PIN") ?? Crypto.RandomPin();
        public event Action<ScanEvent> Scanned;
        public event Action<string> Info;
        public event Action Paired;

        readonly BlockingCollection<Tuple<string, string>> queue = new BlockingCollection<Tuple<string, string>>();
        readonly Dictionary<string, long> lastSeq = new Dictionary<string, long>();
        readonly Dictionary<string, Tuple<int, DateTime>> failedPins = new Dictionary<string, Tuple<int, DateTime>>();
        readonly JavaScriptSerializer json = new JavaScriptSerializer();
        TcpListener tcp;
        UdpClient udp;
        readonly bool dryRun = Environment.GetEnvironmentVariable("SCANTOPC_DRYRUN") == "1";
        // SCANTOPC_LOG hanya untuk pengujian otomatis: catat status tiap ketikan ke file
        readonly string logFile = Environment.GetEnvironmentVariable("SCANTOPC_LOG");

        public Server(Config cfg) { this.cfg = cfg; }

        public void Start()
        {
            tcp = new TcpListener(IPAddress.Any, Program.HttpPort);
            tcp.Start();
            new Thread(AcceptLoop) { IsBackground = true, Name = "http" }.Start();
            new Thread(TypeLoop) { IsBackground = true, Name = "typer" }.Start();
            try
            {
                udp = new UdpClient();
                udp.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
                udp.Client.Bind(new IPEndPoint(IPAddress.Any, Program.DiscoveryPort));
                udp.EnableBroadcast = true;
                foreach (var ip in LocalAddresses())
                {
                    try { udp.JoinMulticastGroup(Program.MulticastGroup, ip); } catch { }
                }
                new Thread(DiscoveryLoop) { IsBackground = true, Name = "discovery" }.Start();
            }
            catch (Exception e)
            {
                Notify("Penemuan otomatis tidak aktif (" + e.Message + "). HP tetap bisa terhubung lewat alamat IP.");
            }
        }

        void Notify(string s) { var h = Info; if (h != null) h(s); }

        public static List<IPAddress> LocalAddresses()
        {
            var list = new List<IPAddress>();
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up || ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                foreach (var a in ni.GetIPProperties().UnicastAddresses)
                    if (a.Address.AddressFamily == AddressFamily.InterNetwork && !IPAddress.IsLoopback(a.Address)) list.Add(a.Address);
            }
            return list;
        }

        Dictionary<string, object> InfoJson()
        {
            return new Dictionary<string, object> {
                { "app", "scantopc" }, { "v", 1 }, { "version", Program.Version },
                { "id", cfg.Id }, { "name", Environment.MachineName }, { "port", Program.HttpPort },
            };
        }

        // ----- UDP: balas pesan "discover" dari HP dengan info PC (unicast ke pengirim)
        void DiscoveryLoop()
        {
            while (true)
            {
                try
                {
                    var from = new IPEndPoint(IPAddress.Any, 0);
                    byte[] data = udp.Receive(ref from);
                    if (data.Length > 2048) continue;
                    var msg = json.Deserialize<Dictionary<string, object>>(Encoding.UTF8.GetString(data));
                    object t;
                    if (msg == null || !msg.TryGetValue("type", out t) || (t as string) != "discover") continue;
                    var reply = InfoJson();
                    reply["type"] = "pc";
                    byte[] r = Encoding.UTF8.GetBytes(json.Serialize(reply));
                    udp.Send(r, r.Length, from);
                }
                catch (ObjectDisposedException) { return; }
                catch { }
            }
        }

        // ----- HTTP sederhana di atas TCP (tanpa HttpListener supaya tidak butuh hak admin)
        void AcceptLoop()
        {
            while (true)
            {
                TcpClient c;
                try { c = tcp.AcceptTcpClient(); }
                catch { return; }
                ThreadPool.QueueUserWorkItem(_ => Handle(c));
            }
        }

        void Handle(TcpClient client)
        {
            using (client)
            {
                try
                {
                    client.ReceiveTimeout = 5000;
                    client.SendTimeout = 5000;
                    var stream = client.GetStream();
                    string method, path; Dictionary<string, string> headers; string body;
                    if (!ReadRequest(stream, out method, out path, out headers, out body)) return;
                    string remote = ((IPEndPoint)client.Client.RemoteEndPoint).Address.ToString();
                    int code; object resp;
                    Route(method, path, headers, body, remote, out code, out resp);
                    byte[] payload = Encoding.UTF8.GetBytes(json.Serialize(resp));
                    string head = string.Format(
                        "HTTP/1.1 {0} {1}\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: {2}\r\nConnection: close\r\n\r\n",
                        code, code == 200 ? "OK" : "Error", payload.Length);
                    byte[] h = Encoding.ASCII.GetBytes(head);
                    stream.Write(h, 0, h.Length);
                    stream.Write(payload, 0, payload.Length);
                }
                catch { }
            }
        }

        static bool ReadRequest(NetworkStream s, out string method, out string path, out Dictionary<string, string> headers, out string body)
        {
            method = path = body = null;
            headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
            var buf = new List<byte>();
            int b;
            while ((b = s.ReadByte()) >= 0)
            {
                buf.Add((byte)b);
                int n = buf.Count;
                if (n >= 4 && buf[n - 4] == 13 && buf[n - 3] == 10 && buf[n - 2] == 13 && buf[n - 1] == 10) break;
                if (n > 8192) return false;
            }
            string[] lines = Encoding.ASCII.GetString(buf.ToArray()).Split(new[] { "\r\n" }, StringSplitOptions.None);
            string[] first = lines[0].Split(' ');
            if (first.Length < 2) return false;
            method = first[0]; path = first[1];
            for (int i = 1; i < lines.Length; i++)
            {
                int c = lines[i].IndexOf(':');
                if (c > 0) headers[lines[i].Substring(0, c).Trim()] = lines[i].Substring(c + 1).Trim();
            }
            int len = 0;
            string cl;
            if (headers.TryGetValue("Content-Length", out cl)) int.TryParse(cl, out len);
            if (len < 0 || len > 4096) return false;
            var data = new byte[len];
            int read = 0;
            while (read < len)
            {
                int r = s.Read(data, read, len - read);
                if (r <= 0) return false;
                read += r;
            }
            body = Encoding.UTF8.GetString(data);
            return true;
        }

        void Route(string method, string path, Dictionary<string, string> headers, string body, string remote, out int code, out object resp)
        {
            code = 200;
            Dictionary<string, object> req = null;
            if (!string.IsNullOrEmpty(body))
            {
                try { req = json.Deserialize<Dictionary<string, object>>(body); } catch { }
            }
            if (method == "GET" && path == "/api/info") { resp = InfoJson(); return; }

            if (method == "POST" && path == "/api/pair")
            {
                Tuple<int, DateTime> f;
                lock (failedPins)
                {
                    if (failedPins.TryGetValue(remote, out f) && f.Item1 >= 5 && DateTime.Now < f.Item2)
                    {
                        code = 429; resp = Err("Terlalu banyak PIN salah. Coba lagi 1 menit lagi."); return;
                    }
                }
                string pin = Str(req, "pin"), device = Str(req, "device");
                if (string.IsNullOrEmpty(device)) device = remote;
                if (device.Length > 60) device = device.Substring(0, 60);
                if (pin != Pin)
                {
                    lock (failedPins)
                    {
                        int n = failedPins.TryGetValue(remote, out f) ? f.Item1 + 1 : 1;
                        failedPins[remote] = Tuple.Create(n, DateTime.Now.AddMinutes(1));
                    }
                    code = 403; resp = Err("PIN salah"); return;
                }
                lock (failedPins) failedPins.Remove(remote);
                string token = Crypto.RandomHex(24);
                lock (cfg.Tokens) cfg.Tokens[token] = device;
                cfg.Save();
                Notify("HP terhubung: " + device + " (" + remote + ")");
                var p = Paired; if (p != null) p();
                var ok = InfoJson(); ok["token"] = token; ok["ok"] = true;
                resp = ok; return;
            }

            if (method == "POST" && path == "/api/scan")
            {
                string token; headers.TryGetValue("X-Token", out token);
                string device = null;
                lock (cfg.Tokens) { if (token == null || !cfg.Tokens.TryGetValue(token, out device)) device = null; }
                if (device == null) { code = 401; resp = Err("HP belum dipasangkan. Masukkan PIN lagi."); return; }

                string text = Clean(Str(req, "code"));
                if (text.Length == 0) { code = 400; resp = Err("Kode kosong"); return; }
                long seq = 0;
                object so;
                if (req != null && req.TryGetValue("seq", out so)) long.TryParse(Convert.ToString(so), out seq);
                lock (lastSeq)
                {
                    long last;
                    // kiriman ulang (retry) dengan nomor urut yang sama tidak diketik dua kali
                    if (seq > 0 && lastSeq.TryGetValue(token, out last) && seq <= last)
                    {
                        resp = new Dictionary<string, object> { { "ok", true }, { "duplicate", true } }; return;
                    }
                    if (seq > 0) lastSeq[token] = seq;
                }
                if (!cfg.Active)
                {
                    Raise(text, device, "dijeda");
                    code = 409; resp = Err("Scan to PC sedang dijeda di PC"); return;
                }
                queue.Add(Tuple.Create(text, device));
                resp = new Dictionary<string, object> { { "ok", true } }; return;
            }
            code = 404; resp = Err("Tidak ditemukan");
        }

        static Dictionary<string, object> Err(string m) { return new Dictionary<string, object> { { "ok", false }, { "error", m } }; }

        static string Str(Dictionary<string, object> d, string k)
        {
            object v;
            return d != null && d.TryGetValue(k, out v) && v != null ? Convert.ToString(v) : "";
        }

        /// Hanya karakter cetak biasa (tanpa tombol kontrol), maks 64 karakter.
        public static string Clean(string s)
        {
            var sb = new StringBuilder();
            foreach (char ch in s ?? "")
                if (ch >= 0x20 && ch != 0x7F && !char.IsControl(ch)) sb.Append(ch);
            string r = sb.ToString().Trim();
            return r.Length > 64 ? r.Substring(0, 64) : r;
        }

        void Raise(string code, string device, string status)
        {
            var h = Scanned;
            if (h != null) h(new ScanEvent { Time = DateTime.Now, Code = code, Device = device, Status = status });
        }

        void TypeLoop()
        {
            foreach (var item in queue.GetConsumingEnumerable())
            {
                string status;
                if (dryRun) status = "uji (tidak diketik)";
                else if (Typer.ForegroundIsSelf()) status = "TIDAK diketik — klik dulu jendela tujuan";
                else
                {
                    string target = Typer.ForegroundTitle();
                    status = Typer.Type(item.Item1, cfg.Suffix) ? "diketik → " + target : "GAGAL diketik ke " + target + " (jendela admin?)";
                }
                if (logFile != null) { try { File.AppendAllText(logFile, item.Item1 + "\t" + status + Environment.NewLine, Encoding.UTF8); } catch { } }
                Raise(item.Item1, item.Item2, status);
                Thread.Sleep(30);
            }
        }

        public void ForgetAll()
        {
            lock (cfg.Tokens) cfg.Tokens.Clear();
            lock (lastSeq) lastSeq.Clear();
            cfg.Save();
        }
    }

    // ---------------------------------------------------------------- Tampilan (3.1)
    static class Theme
    {
        public static readonly Color Primary = Color.FromArgb(31, 58, 147);
        public static readonly Color PrimarySoft = Color.FromArgb(232, 236, 252);
        public static readonly Color Bg = Color.FromArgb(242, 244, 249);
        public static readonly Color Border = Color.FromArgb(224, 228, 238);
        public static readonly Color Text = Color.FromArgb(28, 31, 42);
        public static readonly Color Muted = Color.FromArgb(108, 114, 130);
        public static readonly Color Green = Color.FromArgb(46, 125, 50);
        public static readonly Color Orange = Color.FromArgb(230, 120, 0);
        public static readonly Color Red = Color.FromArgb(198, 40, 40);

        public static GraphicsPath Round(Rectangle r, int rad)
        {
            var p = new GraphicsPath();
            int d = Math.Max(1, Math.Min(rad * 2, Math.Min(r.Width, r.Height)));
            p.AddArc(r.X, r.Y, d, d, 180, 90);
            p.AddArc(r.Right - d, r.Y, d, d, 270, 90);
            p.AddArc(r.Right - d, r.Bottom - d, d, d, 0, 90);
            p.AddArc(r.X, r.Bottom - d, d, d, 90, 90);
            p.CloseFigure();
            return p;
        }
    }

    /// Kartu putih bersudut bulat.
    class Card : Panel
    {
        public int Radius = 14;
        public Card()
        {
            SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
            BackColor = Color.White;
        }

        protected override void OnPaintBackground(PaintEventArgs e)
        {
            var g = e.Graphics;
            g.Clear(Parent != null ? Parent.BackColor : Theme.Bg);
            g.SmoothingMode = SmoothingMode.AntiAlias;
            var r = new Rectangle(0, 0, Width - 1, Height - 1);
            using (var path = Theme.Round(r, Radius))
            using (var b = new SolidBrush(Color.White))
            using (var pen = new Pen(Theme.Border))
            {
                g.FillPath(b, path);
                g.DrawPath(pen, path);
            }
        }
    }

    /// Sakelar on/off.
    class ToggleSwitch : CheckBox
    {
        public ToggleSwitch()
        {
            SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
            AutoSize = false;
            Cursor = Cursors.Hand;
        }

        protected override void OnPaint(PaintEventArgs e)
        {
            var g = e.Graphics;
            g.Clear(Parent != null ? Parent.BackColor : Color.White);
            g.SmoothingMode = SmoothingMode.AntiAlias;
            var r = new Rectangle(1, 1, Width - 3, Height - 3);
            using (var path = Theme.Round(r, r.Height / 2))
            using (var b = new SolidBrush(Checked ? Theme.Primary : Color.FromArgb(196, 201, 214)))
                g.FillPath(b, path);
            int d = r.Height - 6;
            int x = Checked ? r.Right - d - 3 : r.X + 3;
            g.FillEllipse(Brushes.White, x, r.Y + 3, d, d);
        }

        protected override void OnCheckedChanged(EventArgs e) { base.OnCheckedChanged(e); Invalidate(); }
    }

    /// Tombol datar modern (utama = biru penuh, biasa = garis tepi).
    class FlatBtn : Button
    {
        public FlatBtn(string text, bool primary)
        {
            Text = text;
            AutoSize = true;
            FlatStyle = FlatStyle.Flat;
            Cursor = Cursors.Hand;
            Padding = new Padding(10, 3, 10, 3);
            Primary = primary;
        }

        public bool Primary
        {
            set
            {
                BackColor = value ? Theme.Primary : Color.White;
                ForeColor = value ? Color.White : Theme.Primary;
                FlatAppearance.BorderColor = value ? Theme.Primary : Theme.Border;
                FlatAppearance.MouseOverBackColor = value ? Color.FromArgb(44, 74, 170) : Theme.PrimarySoft;
            }
        }
    }

    /// PIN 6 angka dalam kotak-kotak.
    class PinView : Control
    {
        string pin = "";
        public string Pin { get { return pin; } set { pin = value ?? ""; Invalidate(); } }

        public PinView()
        {
            SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
        }

        protected override void OnPaint(PaintEventArgs e)
        {
            var g = e.Graphics;
            g.Clear(Parent != null ? Parent.BackColor : Color.White);
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.TextRenderingHint = System.Drawing.Text.TextRenderingHint.AntiAliasGridFit;
            int gap = Height / 7, mid = Height / 3;
            int w = (Width - 5 * gap - mid) / 6;
            using (var font = new Font("Consolas", Height * 0.42f, FontStyle.Bold, GraphicsUnit.Pixel))
            using (var fill = new SolidBrush(Theme.PrimarySoft))
            using (var pen = new Pen(Color.FromArgb(190, 200, 235), 1.5f))
            using (var txt = new SolidBrush(Theme.Primary))
            using (var sf = new StringFormat { Alignment = StringAlignment.Center, LineAlignment = StringAlignment.Center })
            {
                int x = 0;
                for (int i = 0; i < 6; i++)
                {
                    if (i == 3) x += mid;
                    var r = new Rectangle(x, 1, w, Height - 3);
                    using (var path = Theme.Round(r, Height / 6)) { g.FillPath(fill, path); g.DrawPath(pen, path); }
                    if (i < pin.Length) g.DrawString(pin[i].ToString(), font, txt, r, sf);
                    x += w + gap;
                }
            }
        }
    }

    class MainForm : Form
    {
        readonly Config cfg = Config.Load();
        readonly Server server;
        readonly PinView pinView = new PinView();
        readonly Label devicesLabel = new Label();
        readonly Label countLabel = new Label();
        readonly ListView log = new ListView();
        readonly ToggleSwitch active = new ToggleSwitch();
        readonly ToggleSwitch tray = new ToggleSwitch();
        readonly FlatBtn[] suffixBtns = new FlatBtn[3];
        readonly Panel header = new Panel();
        readonly NotifyIcon trayIcon = new NotifyIcon();
        readonly string ips;
        int count;
        bool trayTipShown;
        float k = 1f;

        int px(int v) { return (int)(v * k); }

        public MainForm()
        {
            server = new Server(cfg);
            Text = "Scan to PC";
            try { Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath); } catch { }
            Font = new Font("Segoe UI", 10f);
            AutoScaleMode = AutoScaleMode.Font;
            BackColor = Theme.Bg;
            using (var g = CreateGraphics()) k = g.DpiX / 96f; // skala tampilan Windows (100% = 1, 150% = 1.5)
            ips = string.Join(", ", Server.LocalAddresses().Where(a => !a.ToString().StartsWith("169.254.")).Select(a => a.ToString()).ToArray());

            // ---- header biru
            header.Dock = DockStyle.Top;
            header.Height = px(86);
            header.BackColor = Theme.Primary;
            header.Paint += PaintHeader;
            typeof(Panel).GetProperty("DoubleBuffered", System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic).SetValue(header, true, null);

            // ---- isi: 2 kolom (kiri: hubungkan + pengaturan, kanan: riwayat)
            var body = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 2, RowCount = 1, Padding = new Padding(px(14)), BackColor = Theme.Bg };
            body.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, px(380)));
            body.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
            body.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));

            var left = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 1, BackColor = Theme.Bg, Margin = new Padding(0, 0, px(14), 0) };
            left.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            left.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            left.Controls.Add(BuildConnectCard());
            left.Controls.Add(BuildSettingsCard());

            body.Controls.Add(left, 0, 0);
            body.Controls.Add(BuildLogCard(), 1, 0);
            Controls.Add(body);
            Controls.Add(header);

            // ---- tray
            trayIcon.Icon = Icon;
            trayIcon.Text = "Scan to PC";
            var menu = new ContextMenuStrip();
            menu.Items.Add("Buka Scan to PC", null, (s, e) => RestoreFromTray());
            var pauseItem = new ToolStripMenuItem("Ketik otomatis aktif") { CheckOnClick = true, Checked = cfg.Active };
            pauseItem.CheckedChanged += (s, e) => { active.Checked = pauseItem.Checked; };
            menu.Items.Add(pauseItem);
            menu.Items.Add(new ToolStripSeparator());
            menu.Items.Add("Keluar", null, (s, e) => Close());
            menu.Opening += (s, e) => { pauseItem.Checked = cfg.Active; };
            trayIcon.ContextMenuStrip = menu;
            trayIcon.DoubleClick += (s, e) => RestoreFromTray();
            trayIcon.Visible = true;

            Resize += (s, e) =>
            {
                if (WindowState == FormWindowState.Minimized && cfg.Tray)
                {
                    Hide();
                    if (!trayTipShown)
                    {
                        trayTipShown = true;
                        trayIcon.ShowBalloonTip(3000, "Scan to PC tetap berjalan", "Klik dua kali ikon ini untuk membuka lagi.", ToolTipIcon.Info);
                    }
                }
            };
            FormClosed += (s, e) => { trayIcon.Visible = false; trayIcon.Dispose(); };

            server.Scanned += ev => BeginInvoke((Action)(() => AddLog(ev)));
            server.Info += m => BeginInvoke((Action)(() =>
            {
                AddLog(new ScanEvent { Time = DateTime.Now, Code = "", Device = "", Status = m });
                if (!Visible) trayIcon.ShowBalloonTip(3000, "Scan to PC", m, ToolTipIcon.Info);
            }));
            server.Paired += () => BeginInvoke((Action)ShowDevices);
            ShowPin();
            ShowDevices();

            ClientSize = new Size(px(940), px(640));
            MinimumSize = new Size(px(820), px(560));
            StartPosition = FormStartPosition.CenterScreen;
            Load += (s, e) =>
            {
                try { server.Start(); }
                catch (Exception ex)
                {
                    MessageBox.Show("Gagal membuka port " + Program.HttpPort + ": " + ex.Message +
                        "\r\nMungkin Scan to PC lain sedang berjalan.", "Scan to PC", MessageBoxButtons.OK, MessageBoxIcon.Error);
                    Close();
                }
            };
        }

        /// Nama/IP contoh untuk screenshot dokumentasi (SCANTOPC_DEMO_*), selain itu nilai asli.
        static string DemoOr(string env, string real)
        {
            string v = Environment.GetEnvironmentVariable(env);
            return string.IsNullOrEmpty(v) ? real : v;
        }

        void RestoreFromTray()
        {
            Show();
            WindowState = FormWindowState.Normal;
            Activate();
        }

        // ---------- header
        void PaintHeader(object sender, PaintEventArgs e)
        {
            var g = e.Graphics;
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.TextRenderingHint = System.Drawing.Text.TextRenderingHint.ClearTypeGridFit;
            int pad = px(18), icon = px(48);
            try { using (var bmp = new Icon(Icon, icon, icon).ToBitmap()) g.DrawImage(bmp, pad, (header.Height - icon) / 2, icon, icon); } catch { }
            int x = pad + icon + px(14);
            using (var title = new Font("Segoe UI Semibold", 17f))
            using (var sub = new Font("Segoe UI", 9.5f))
            using (var subBrush = new SolidBrush(Color.FromArgb(200, 210, 245)))
            {
                g.DrawString("Scan to PC", title, Brushes.White, x, px(14));
                g.DrawString(DemoOr("SCANTOPC_DEMO_NAME", Environment.MachineName) + "   •   " + DemoOr("SCANTOPC_DEMO_IP", ips.Length > 0 ? ips : "tidak ada jaringan") + "   •   v" + Program.Version,
                    sub, subBrush, x + px(2), px(50));
            }
            // status di kanan
            string status = cfg.Active ? "Siap menerima scan" : "Dijeda";
            Color dot = cfg.Active ? Color.FromArgb(105, 220, 120) : Color.FromArgb(255, 183, 77);
            using (var f = new Font("Segoe UI Semibold", 10f))
            {
                var size = g.MeasureString(status, f);
                int w = (int)size.Width + px(40), h = px(34);
                var r = new Rectangle(header.Width - w - pad, (header.Height - h) / 2, w, h);
                using (var path = Theme.Round(r, h / 2))
                using (var bg = new SolidBrush(Color.FromArgb(45, 255, 255, 255)))
                    g.FillPath(bg, path);
                using (var db = new SolidBrush(dot)) g.FillEllipse(db, r.X + px(14), r.Y + h / 2 - px(5), px(10), px(10));
                g.DrawString(status, f, Brushes.White, r.X + px(30), r.Y + (h - size.Height) / 2);
            }
        }

        // ---------- kartu
        Card NewCard(out TableLayoutPanel inner)
        {
            var card = new Card { Dock = DockStyle.Fill, Padding = new Padding(px(18), px(14), px(18), px(16)), Margin = new Padding(0, 0, 0, px(14)), AutoSize = true, AutoSizeMode = AutoSizeMode.GrowAndShrink };
            inner = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 1, AutoSize = true, AutoSizeMode = AutoSizeMode.GrowAndShrink, BackColor = Color.White };
            inner.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
            card.Controls.Add(inner);
            return card;
        }

        static Label Title(string t) { return new Label { Text = t, AutoSize = true, Font = new Font("Segoe UI Semibold", 12f), ForeColor = Theme.Text, Margin = new Padding(0, 0, 0, 4) }; }

        Label Muted(string t) { return new Label { Text = t, AutoSize = true, MaximumSize = new Size(px(340), 0), ForeColor = Theme.Muted, Font = new Font("Segoe UI", 9f), Margin = new Padding(0, 0, 0, px(8)) }; }

        void Add(TableLayoutPanel t, Control c) { t.RowStyles.Add(new RowStyle(SizeType.AutoSize)); t.Controls.Add(c); }

        Control BuildConnectCard()
        {
            TableLayoutPanel t;
            var card = NewCard(out t);
            Add(t, Title("Hubungkan HP"));
            Add(t, Muted("Di HP buka Data Check → Atur → Scan to PC → Cari PC, pilih PC ini lalu masukkan PIN berikut."));
            pinView.Size = new Size(px(330), px(62));
            pinView.Margin = new Padding(0, px(2), 0, px(12));
            Add(t, pinView);

            var row = new FlowLayoutPanel { AutoSize = true, WrapContents = false, BackColor = Color.White, Margin = new Padding(0) };
            var newPin = new FlatBtn("PIN baru", false);
            newPin.Click += (s, e) => { server.Pin = Crypto.RandomPin(); ShowPin(); };
            var forget = new FlatBtn("Putuskan semua HP", false) { Margin = new Padding(px(8), 3, 3, 3) };
            forget.ForeColor = Theme.Red;
            forget.Click += (s, e) =>
            {
                if (MessageBox.Show("Semua HP harus memasukkan PIN lagi untuk terhubung. Lanjutkan?", "Scan to PC",
                        MessageBoxButtons.YesNo, MessageBoxIcon.Question) == DialogResult.Yes)
                {
                    server.ForgetAll(); ShowDevices();
                }
            };
            row.Controls.AddRange(new Control[] { newPin, forget });
            Add(t, row);

            devicesLabel.AutoSize = true;
            devicesLabel.MaximumSize = new Size(px(340), 0);
            devicesLabel.ForeColor = Theme.Text;
            devicesLabel.Margin = new Padding(0, px(10), 0, 0);
            Add(t, devicesLabel);
            return card;
        }

        Control BuildSettingsCard()
        {
            TableLayoutPanel t;
            var card = NewCard(out t);
            Add(t, Title("Pengaturan"));

            active.Size = new Size(px(44), px(24));
            active.Checked = cfg.Active;
            active.CheckedChanged += (s, e) => { cfg.Active = active.Checked; cfg.Save(); header.Invalidate(); };
            Add(t, SwitchRow(active, "Ketik otomatis ke jendela aktif", "Matikan untuk menjeda sementara."));

            var sufLabel = new Label { Text = "Setelah resi tekan", AutoSize = true, ForeColor = Theme.Text, Margin = new Padding(0, px(10), 0, px(4)) };
            Add(t, sufLabel);
            var seg = new FlowLayoutPanel { AutoSize = true, WrapContents = false, BackColor = Color.White, Margin = new Padding(0) };
            string[] names = { "Enter", "Tab", "Tidak ada" }, keys = { "enter", "tab", "none" };
            for (int i = 0; i < 3; i++)
            {
                int idx = i;
                suffixBtns[i] = new FlatBtn(names[i], false) { Margin = new Padding(0, 0, px(6), 0), MinimumSize = new Size(px(84), 0) };
                suffixBtns[i].Click += (s, e) => { cfg.Suffix = keys[idx]; cfg.Save(); ShowSuffix(); };
                seg.Controls.Add(suffixBtns[i]);
            }
            Add(t, seg);
            ShowSuffix();

            var testRow = new FlowLayoutPanel { AutoSize = true, WrapContents = false, BackColor = Color.White, Margin = new Padding(0, px(12), 0, 0) };
            var testType = new FlatBtn("Tes ketik", true);
            var testHint = new Label { Text = "lalu klik Notepad/Excel dalam 3 detik", AutoSize = true, ForeColor = Theme.Muted, Font = new Font("Segoe UI", 9f), Anchor = AnchorStyles.Left, Margin = new Padding(px(8), px(8), 0, 0) };
            testType.Click += (s, e) => StartTypingTest(testType);
            testRow.Controls.AddRange(new Control[] { testType, testHint });
            Add(t, testRow);

            tray.Size = new Size(px(44), px(24));
            tray.Checked = cfg.Tray;
            tray.CheckedChanged += (s, e) => { cfg.Tray = tray.Checked; cfg.Save(); };
            var trayRow = SwitchRow(tray, "Sembunyikan ke tray saat diminimalkan", "Tetap berjalan di samping jam Windows.");
            trayRow.Margin = new Padding(0, px(12), 0, 0);
            Add(t, trayRow);
            return card;
        }

        Control SwitchRow(ToggleSwitch sw, string title, string sub)
        {
            var row = new TableLayoutPanel { AutoSize = true, ColumnCount = 2, BackColor = Color.White, Margin = new Padding(0), Dock = DockStyle.Top };
            row.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
            row.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
            var texts = new FlowLayoutPanel { AutoSize = true, FlowDirection = FlowDirection.TopDown, WrapContents = false, BackColor = Color.White, Margin = new Padding(0) };
            texts.Controls.Add(new Label { Text = title, AutoSize = true, ForeColor = Theme.Text, Margin = new Padding(0) });
            texts.Controls.Add(new Label { Text = sub, AutoSize = true, ForeColor = Theme.Muted, Font = new Font("Segoe UI", 9f), Margin = new Padding(0) });
            sw.Anchor = AnchorStyles.Right;
            sw.Margin = new Padding(px(8), 0, 0, 0);
            row.Controls.Add(texts, 0, 0);
            row.Controls.Add(sw, 1, 0);
            return row;
        }

        Control BuildLogCard()
        {
            var card = new Card { Dock = DockStyle.Fill, Padding = new Padding(px(18), px(14), px(18), px(16)), Margin = new Padding(0, 0, 0, px(14)) };
            var t = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 1, BackColor = Color.White };
            t.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
            card.Controls.Add(t);

            var top = new TableLayoutPanel { AutoSize = true, ColumnCount = 2, Dock = DockStyle.Top, BackColor = Color.White, Margin = new Padding(0, 0, 0, px(8)) };
            top.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
            top.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
            top.Controls.Add(Title("Riwayat scan"), 0, 0);
            countLabel.AutoSize = true;
            countLabel.ForeColor = Theme.Primary;
            countLabel.Font = new Font("Segoe UI Semibold", 10f);
            countLabel.Anchor = AnchorStyles.Right;
            countLabel.Text = "0 resi";
            top.Controls.Add(countLabel, 1, 0);
            t.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            t.Controls.Add(top);

            log.View = View.Details;
            log.FullRowSelect = true;
            log.BorderStyle = BorderStyle.None;
            log.HeaderStyle = ColumnHeaderStyle.Nonclickable;
            log.OwnerDraw = true;
            log.SmallImageList = new ImageList { ImageSize = new Size(1, px(30)) }; // tinggi baris
            log.Columns.Add("Waktu", px(76));
            log.Columns.Add("No. Resi", px(150));
            log.Columns.Add("HP", px(130));
            log.Columns.Add("Status", px(300));
            log.Dock = DockStyle.Fill;
            log.DrawColumnHeader += (s, e) =>
            {
                using (var bg = new SolidBrush(Color.FromArgb(246, 247, 251))) e.Graphics.FillRectangle(bg, e.Bounds);
                using (var f = new Font("Segoe UI Semibold", 9f))
                using (var b = new SolidBrush(Theme.Muted))
                    e.Graphics.DrawString(e.Header.Text, f, b, e.Bounds.X + px(6), e.Bounds.Y + (e.Bounds.Height - f.Height) / 2);
            };
            log.DrawItem += (s, e) => { };
            // kolom Status mengisi sisa lebar (tanpa scrollbar mendatar)
            log.ClientSizeChanged += (s, e) =>
            {
                int rest = log.ClientSize.Width - log.Columns[0].Width - log.Columns[1].Width - log.Columns[2].Width - 2;
                if (rest > px(120)) log.Columns[3].Width = rest;
            };
            log.DrawSubItem += DrawLogCell;
            t.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));
            t.Controls.Add(log);

            var bottom = new FlowLayoutPanel { AutoSize = true, WrapContents = false, BackColor = Color.White, Margin = new Padding(0, px(10), 0, 0) };
            var copy = new FlatBtn("Salin semua resi", false);
            copy.Click += (s, e) =>
            {
                var codes = log.Items.Cast<ListViewItem>().Select(i => i.Tag as ScanEvent)
                    .Where(ev => ev != null && ev.Code.Length > 0 && ev.Device != "Tes ketik").Select(ev => ev.Code).Reverse().ToArray();
                if (codes.Length == 0) return;
                Clipboard.SetText(string.Join(Environment.NewLine, codes));
                AddLog(new ScanEvent { Time = DateTime.Now, Code = "", Device = "", Status = codes.Length + " resi disalin ke clipboard" });
            };
            var clear = new FlatBtn("Bersihkan", false) { Margin = new Padding(px(8), 3, 3, 3) };
            clear.Click += (s, e) => { log.Items.Clear(); count = 0; countLabel.Text = "0 resi"; };
            bottom.Controls.AddRange(new Control[] { copy, clear });
            t.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            t.Controls.Add(bottom);
            return card;
        }

        void DrawLogCell(object sender, DrawListViewSubItemEventArgs e)
        {
            var ev = e.Item.Tag as ScanEvent;
            var g = e.Graphics;
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.TextRenderingHint = System.Drawing.Text.TextRenderingHint.ClearTypeGridFit;
            Color rowBg = e.Item.Selected ? Theme.PrimarySoft : (e.ItemIndex % 2 == 0 ? Color.White : Color.FromArgb(250, 251, 253));
            using (var bg = new SolidBrush(rowBg)) g.FillRectangle(bg, e.Bounds);
            var r = new Rectangle(e.Bounds.X + px(6), e.Bounds.Y, e.Bounds.Width - px(8), e.Bounds.Height);
            var sf = new StringFormat { LineAlignment = StringAlignment.Center, Trimming = StringTrimming.EllipsisCharacter, FormatFlags = StringFormatFlags.NoWrap };
            if (e.ColumnIndex == 3 && ev != null)
            {
                Color c = Kind(ev);
                using (var b = new SolidBrush(c)) g.FillEllipse(b, r.X, r.Y + r.Height / 2 - px(4), px(8), px(8));
                r = new Rectangle(r.X + px(14), r.Y, r.Width - px(14), r.Height);
                using (var b = new SolidBrush(c == Theme.Green || c == Theme.Muted ? Theme.Text : c)) g.DrawString(e.SubItem.Text, Font, b, r, sf);
            }
            else if (e.ColumnIndex == 1)
            {
                using (var f = new Font("Consolas", 10.5f, FontStyle.Bold)) using (var b = new SolidBrush(Theme.Text)) g.DrawString(e.SubItem.Text, f, b, r, sf);
            }
            else
            {
                using (var b = new SolidBrush(Theme.Muted)) g.DrawString(e.SubItem.Text, Font, b, r, sf);
            }
        }

        static Color Kind(ScanEvent ev)
        {
            if (ev.Code.Length == 0) return Theme.Muted;
            if (ev.Status.StartsWith("GAGAL")) return Theme.Red;
            if (ev.Status.StartsWith("TIDAK") || ev.Status == "dijeda") return Theme.Orange;
            return Theme.Green;
        }

        void ShowSuffix()
        {
            string[] keys = { "enter", "tab", "none" };
            for (int i = 0; i < 3; i++) suffixBtns[i].Primary = cfg.Suffix == keys[i];
        }

        /// Hitung mundur 3 detik (waktu untuk klik jendela tujuan), lalu ketik "TES-12345" + akhiran.
        void StartTypingTest(Button b)
        {
            int left = 3;
            b.Enabled = false;
            var t = new System.Windows.Forms.Timer { Interval = 1000 };
            b.Text = "Klik tujuan… 3";
            t.Tick += (s, e) =>
            {
                left--;
                if (left > 0) { b.Text = "Klik tujuan… " + left; return; }
                t.Stop(); t.Dispose();
                string status;
                if (Typer.ForegroundIsSelf()) status = "TIDAK diketik — klik jendela tujuan dalam 3 detik";
                else
                {
                    string target = Typer.ForegroundTitle();
                    status = Typer.Type("TES-12345", cfg.Suffix) ? "tes diketik → " + target : "GAGAL diketik ke " + target + " (jendela admin?)";
                }
                AddLog(new ScanEvent { Time = DateTime.Now, Code = "TES-12345", Device = "Tes ketik", Status = status });
                b.Text = "Tes ketik";
                b.Enabled = true;
            };
            t.Start();
        }

        void ShowPin() { pinView.Pin = server.Pin; }

        void ShowDevices()
        {
            List<string> names;
            lock (cfg.Tokens) names = cfg.Tokens.Values.Distinct().ToList();
            devicesLabel.Text = names.Count == 0 ? "Belum ada HP terhubung."
                : names.Count + " HP terhubung: " + string.Join(", ", names.Take(4).ToArray()) + (names.Count > 4 ? ", …" : "");
        }

        void AddLog(ScanEvent ev)
        {
            var it = new ListViewItem(new[] { ev.Time.ToString("HH:mm:ss"), ev.Code, ev.Device, ev.Status }) { Tag = ev };
            log.Items.Insert(0, it);
            while (log.Items.Count > 500) log.Items.RemoveAt(log.Items.Count - 1);
            if (ev.Code.Length > 0 && ev.Device != "Tes ketik")
            {
                count++;
                countLabel.Text = count + " resi";
                Text = "Scan to PC — " + count + " resi diterima";
            }
        }
    }
}
