// Phone Drop - a tiny HTTP server for sharing files between your phone and PC
// over your home Wi-Fi. Compiled at start-up by server.ps1 (C# 5, no installs needed).
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Threading;

public static class DropServer
{
    const string PartSuffix = ".uploading";
    static string Root, SharedDir, Token, LanUrl;
    static TcpListener Listener;

    public static void Start(int port, bool localOnly, string root, string shared, string token, string lanUrl)
    {
        Root = root; SharedDir = shared; Token = token; LanUrl = lanUrl;
        Directory.CreateDirectory(shared);
        Listener = new TcpListener(localOnly ? IPAddress.Loopback : IPAddress.Any, port);
        Listener.Start();
        var t = new Thread(AcceptLoop);
        t.IsBackground = true;
        t.Start();
    }

    static void AcceptLoop()
    {
        while (true)
        {
            TcpClient c;
            try { c = Listener.AcceptTcpClient(); } catch { return; }
            ThreadPool.QueueUserWorkItem(delegate (object o) { Handle((TcpClient)o); }, c);
        }
    }

    // ---------- HTTP plumbing ----------

    static string ReadLine(Stream s)
    {
        var bytes = new List<byte>();
        while (true)
        {
            int b = s.ReadByte();
            if (b < 0) { if (bytes.Count == 0) return null; break; }
            if (b == '\n') break;
            bytes.Add((byte)b);
            if (bytes.Count > 16384) throw new IOException("Header line too long");
        }
        if (bytes.Count > 0 && bytes[bytes.Count - 1] == '\r') bytes.RemoveAt(bytes.Count - 1);
        return Encoding.UTF8.GetString(bytes.ToArray());
    }

    static void Handle(TcpClient client)
    {
        try
        {
            client.ReceiveTimeout = 60000;
            client.SendTimeout = 60000;
            using (client)
            using (var ns = client.GetStream())
            {
                var inp = new BufferedStream(ns, 65536);
                string reqLine = ReadLine(inp);
                if (string.IsNullOrEmpty(reqLine)) return;
                var parts = reqLine.Split(' ');
                if (parts.Length < 2) return;
                string method = parts[0].ToUpperInvariant();
                string target = parts[1];

                var headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
                string line;
                while (!string.IsNullOrEmpty(line = ReadLine(inp)))
                {
                    int i = line.IndexOf(':');
                    if (i > 0) headers[line.Substring(0, i).Trim()] = line.Substring(i + 1).Trim();
                }

                string path = target, query = "";
                int q = target.IndexOf('?');
                if (q >= 0) { path = target.Substring(0, q); query = target.Substring(q + 1); }

                bool isLocal = IPAddress.IsLoopback(((IPEndPoint)client.Client.RemoteEndPoint).Address);
                try
                {
                    Route(inp, ns, method, path, ParseQuery(query), headers, isLocal);
                }
                catch (IOException) { throw; }
                catch (Exception ex)
                {
                    Err(ns, 500, "Server Error", ex.Message);
                }
                ns.Flush();
            }
        }
        catch (Exception) { /* client went away - nothing to do */ }
    }

    static Dictionary<string, string> ParseQuery(string query)
    {
        var d = new Dictionary<string, string>();
        foreach (var pair in query.Split('&'))
        {
            if (pair.Length == 0) continue;
            int i = pair.IndexOf('=');
            string k = i < 0 ? pair : pair.Substring(0, i);
            string v = i < 0 ? "" : pair.Substring(i + 1);
            d[Uri.UnescapeDataString(k.Replace('+', ' '))] = Uri.UnescapeDataString(v.Replace('+', ' '));
        }
        return d;
    }

    static void Send(Stream o, int code, string status, string ctype, byte[] body, string extraHeaders)
    {
        string h = "HTTP/1.1 " + code + " " + status + "\r\n" +
                   "Content-Type: " + ctype + "\r\n" +
                   "Content-Length: " + body.Length + "\r\n" +
                   "Connection: close\r\nCache-Control: no-store\r\n" +
                   (extraHeaders ?? "") + "\r\n";
        var hb = Encoding.UTF8.GetBytes(h);
        o.Write(hb, 0, hb.Length);
        o.Write(body, 0, body.Length);
    }

    static void Json(Stream o, string json)
    {
        Send(o, 200, "OK", "application/json; charset=utf-8", Encoding.UTF8.GetBytes(json), null);
    }

    static void Err(Stream o, int code, string status, string msg)
    {
        Send(o, code, status, "application/json; charset=utf-8", Encoding.UTF8.GetBytes("{\"error\":" + Js(msg) + "}"), null);
    }

    static string Js(string v)
    {
        var sb = new StringBuilder("\"");
        foreach (char ch in v)
        {
            switch (ch)
            {
                case '"': sb.Append("\\\""); break;
                case '\\': sb.Append("\\\\"); break;
                case '\n': sb.Append("\\n"); break;
                case '\r': sb.Append("\\r"); break;
                case '\t': sb.Append("\\t"); break;
                default:
                    if (ch < 0x20) sb.Append("\\u" + ((int)ch).ToString("x4"));
                    else sb.Append(ch);
                    break;
            }
        }
        return sb.Append('"').ToString();
    }

    // ---------- files ----------

    static string SafeName(string name)
    {
        if (name == null) name = "";
        name = name.Replace('\\', '/');
        int slash = name.LastIndexOf('/');
        if (slash >= 0) name = name.Substring(slash + 1);
        foreach (char bad in Path.GetInvalidFileNameChars()) name = name.Replace(bad.ToString(), "_");
        name = name.Trim().Trim('.').Trim();
        if (name.Length == 0) name = "file";
        if (name.Length > 180) name = name.Substring(0, 180);
        string stem = Path.GetFileNameWithoutExtension(name).ToUpperInvariant();
        string[] reserved = { "CON", "PRN", "AUX", "NUL", "COM1", "COM2", "COM3", "COM4", "LPT1", "LPT2", "LPT3" };
        if (Array.IndexOf(reserved, stem) >= 0) name = "_" + name;
        if (name.EndsWith(PartSuffix, StringComparison.OrdinalIgnoreCase)) name += "_";
        return name;
    }

    static string UniquePath(string name)
    {
        string p = Path.Combine(SharedDir, name);
        if (!File.Exists(p)) return p;
        string stem = Path.GetFileNameWithoutExtension(name), ext = Path.GetExtension(name);
        for (int i = 1; ; i++)
        {
            p = Path.Combine(SharedDir, stem + " (" + i + ")" + ext);
            if (!File.Exists(p)) return p;
        }
    }

    static long EpochMs(DateTime utc)
    {
        return (long)(utc - new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc)).TotalMilliseconds;
    }

    static void CopyN(Stream src, Stream dst, long n)
    {
        var buf = new byte[81920];
        while (n > 0)
        {
            int r = src.Read(buf, 0, (int)Math.Min(buf.Length, n));
            if (r <= 0) throw new IOException("Upload stopped before it finished");
            dst.Write(buf, 0, r);
            n -= r;
        }
    }

    static readonly object NameLock = new object();

    // ---------- routes ----------

    static void Route(Stream inp, Stream o, string method, string path,
                      Dictionary<string, string> qs, Dictionary<string, string> headers, bool isLocal)
    {
        if (method == "GET" && (path == "/" || path == "/index.html"))
        {
            Send(o, 200, "OK", "text/html; charset=utf-8", File.ReadAllBytes(Path.Combine(Root, "index.html")), null);
            return;
        }
        if (!path.StartsWith("/api/")) { Err(o, 404, "Not Found", "Not found"); return; }

        string key;
        if (!qs.TryGetValue("k", out key) || key != Token)
        {
            Err(o, 403, "Forbidden", "Wrong or missing access key. Scan the QR code on your PC again.");
            return;
        }
        string name;
        qs.TryGetValue("name", out name);

        if (method == "GET" && path == "/api/info")
        {
            Json(o, "{\"url\":" + Js(LanUrl + "/?k=" + Token) + ",\"folder\":" + Js(SharedDir) +
                    ",\"isPc\":" + (isLocal ? "true" : "false") + "}");
            return;
        }

        if (method == "GET" && path == "/api/files")
        {
            var files = new DirectoryInfo(SharedDir).GetFiles();
            Array.Sort(files, delegate (FileInfo a, FileInfo b) { return b.LastWriteTimeUtc.CompareTo(a.LastWriteTimeUtc); });
            var sb = new StringBuilder("[");
            bool first = true;
            foreach (var f in files)
            {
                if (f.Name.EndsWith(PartSuffix, StringComparison.OrdinalIgnoreCase)) continue;
                if ((f.Attributes & FileAttributes.Hidden) != 0) continue;
                if (!first) sb.Append(',');
                first = false;
                sb.Append("{\"name\":").Append(Js(f.Name))
                  .Append(",\"size\":").Append(f.Length)
                  .Append(",\"modified\":").Append(EpochMs(f.LastWriteTimeUtc)).Append('}');
            }
            Json(o, sb.Append(']').ToString());
            return;
        }

        if (method == "PUT" && path == "/api/upload")
        {
            string lenStr;
            long len;
            if (!headers.TryGetValue("Content-Length", out lenStr) || !long.TryParse(lenStr, out len) || len < 0)
            {
                Err(o, 411, "Length Required", "Upload needs a Content-Length");
                return;
            }
            string safe = SafeName(name);
            string temp = Path.Combine(SharedDir, Guid.NewGuid().ToString("N") + PartSuffix);
            try
            {
                using (var fs = new FileStream(temp, FileMode.CreateNew, FileAccess.Write, FileShare.None, 81920))
                    CopyN(inp, fs, len);
                string final;
                lock (NameLock)
                {
                    final = UniquePath(safe);
                    File.Move(temp, final);
                }
                Json(o, "{\"name\":" + Js(Path.GetFileName(final)) + ",\"size\":" + len + "}");
            }
            finally
            {
                if (File.Exists(temp)) { try { File.Delete(temp); } catch { } }
            }
            return;
        }

        if (method == "GET" && path == "/api/download")
        {
            string safe = SafeName(name);
            string p = Path.Combine(SharedDir, safe);
            if (!File.Exists(p)) { Err(o, 404, "Not Found", "That file is no longer there"); return; }
            var ascii = new StringBuilder();
            foreach (char ch in safe) ascii.Append(ch < 32 || ch > 126 || ch == '"' || ch == '\\' ? '_' : ch);
            using (var fs = new FileStream(p, FileMode.Open, FileAccess.Read, FileShare.ReadWrite, 81920))
            {
                string h = "HTTP/1.1 200 OK\r\n" +
                           "Content-Type: application/octet-stream\r\n" +
                           "Content-Length: " + fs.Length + "\r\n" +
                           "Content-Disposition: attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + Uri.EscapeDataString(safe) + "\r\n" +
                           "Connection: close\r\nCache-Control: no-store\r\n\r\n";
                var hb = Encoding.UTF8.GetBytes(h);
                o.Write(hb, 0, hb.Length);
                fs.CopyTo(o, 81920);
            }
            return;
        }

        if (method == "DELETE" && path == "/api/files")
        {
            string p = Path.Combine(SharedDir, SafeName(name));
            if (File.Exists(p)) File.Delete(p);
            Json(o, "{\"ok\":true}");
            return;
        }

        if (method == "POST" && path == "/api/open-folder")
        {
            if (!isLocal) { Err(o, 403, "Forbidden", "Only the PC itself can open the folder"); return; }
            Process.Start("explorer.exe", "\"" + SharedDir + "\"");
            Json(o, "{\"ok\":true}");
            return;
        }

        Err(o, 404, "Not Found", "Not found");
    }
}
