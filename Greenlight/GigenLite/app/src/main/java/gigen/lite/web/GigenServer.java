package gigen.lite.web;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * سيرفر جيرين لايت المحلي (Java خالص بدون أي مكتبات).
 * يقدّم الواجهة والألعاب للمتصفح على نفس الشبكة، وينقل ضغطات الأزرار فقط (WebSocket).
 * ما فيه أي فيديو: جهاز المتصفح هو اللي يشغّل اللعبة ويعالجها.
 */
public class GigenServer {
    private static final int MAX_CLIENTS = 32, MAX_FRAME = 64 * 1024;

    private final byte[] page;
    private final Map<String, byte[]> games = new ConcurrentHashMap<>();
    /** ملفات خارجية ثنائية (فيديو/صوت/صور) تُقدَّم عبر GET /asset/<name> مع دعم Range */
    private final Map<String, byte[]> assets = new ConcurrentHashMap<>();
    private final Map<String, String> assetMime = new ConcurrentHashMap<>();
    private final Map<String, Client> clients = new ConcurrentHashMap<>();
    private final Set<Socket> sockets = Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());
    private volatile String library = "[]";
    private volatile String code = "0000";
    /** يقدّم ملفات ألعاب الحزم (مجلد فيه ملفات كثيرة) وقت الطلب فقط، بدون تحميلها كلها ولا عدّها: يدعم أي عدد ملفات */
    public interface PackageProvider { InputStream open(String id, String rel) throws IOException; }
    private volatile PackageProvider pkgProvider;
    public void setPackageProvider(PackageProvider p) { pkgProvider = p; }

    private volatile ServerSocket server;
    private volatile boolean lan;   // true = مفتوح للشبكة، false = داخلي فقط (127.0.0.1) لربط الجوال مع شاشة HDMI
    private ExecutorService pool;
    private int nextId = 1;
    /** رسائل الشاشة الموجهة لجوال التطبيق (الهزاز) */
    public String code() { return code; }

    public interface AppListener { void onScreenMessage(String message); }
    private volatile AppListener listener;
    public void setAppListener(AppListener l) { listener = l; }

    public GigenServer(String shellHtml) {
        String flag = "<script>window.GL_LAN=true;</script>";
        int i = shellHtml.indexOf("</head>");
        String html = i < 0 ? flag + shellHtml : shellHtml.substring(0, i) + flag + shellHtml.substring(i);
        page = utf8(html);
    }

    /** يشغّل السيرفر على أول منفذ فاضي من 8080 إلى 8090 */
    public boolean lan() { return lan; }
    /** مفتوح للشبكة (استضافة المتصفح) */
    public synchronized int start(String roomCode) throws IOException { return open(roomCode, true); }
    /** داخلي فقط: يربط الجوال بشاشة HDMI بدون ما ينفتح على الشبكة */
    public synchronized int startLocal(String roomCode) throws IOException { return open(roomCode, false); }

    private int open(String roomCode, boolean wantLan) throws IOException {
        if (server != null) {
            if (lan || !wantLan) return server.getLocalPort();   // السيرفر شغّال: الرمز يبقى ثابت لكل الواجهات (الجوال وHDMI)
            stop();            // كان داخلي وطُلب فتحه للشبكة: نعيد فتحه بنفس الرمز والمكتبة
            roomCode = code;
        }
        code = roomCode;
        IOException last = null;
        for (int p = 8080; p <= 8090 && server == null; p++) {
            try {
                ServerSocket s = new ServerSocket();
                s.setReuseAddress(true);
                s.bind(wantLan ? new InetSocketAddress(p) : new InetSocketAddress(InetAddress.getLoopbackAddress(), p));
                server = s;
            } catch (IOException e) { last = e; }
        }
        if (server == null) throw last;
        lan = wantLan;
        final ServerSocket s = server;
        pool = Executors.newCachedThreadPool();
        pool.execute(() -> {
            while (!s.isClosed()) {
                try {
                    Socket c = s.accept();
                    if (sockets.size() >= MAX_CLIENTS * 2) { c.close(); continue; }
                    sockets.add(c);
                    pool.execute(() -> handle(c));
                } catch (Exception e) { /* أُغلق السيرفر */ }
            }
        });
        return s.getLocalPort();
    }

    public synchronized void stop() {
        if (server == null) return;
        try { server.close(); } catch (IOException ignored) {}
        server = null;
        for (Socket s : sockets) close(s);
        sockets.clear();
        clients.clear();
        pool.shutdownNow();
    }

    public void putGame(String id, String html) { games.put(id, utf8(html)); }
    public void setLibrary(String json) { library = json; }

    /** يسجّل ملف خارجي ثنائي (فيديو mp4/webm، صوت، صورة...) يصير متاح على GET /asset/<id>.
     *  mime مثل "video/mp4" أو "audio/mpeg" أو "image/png"؛ فاضي أو null = يُخمَّن من امتداد id. */
    public void putAsset(String id, byte[] bytes, String mime) {
        assets.put(id, bytes);
        assetMime.put(id, (mime == null || mime.isEmpty()) ? guessMime(id) : mime);
    }
    public void removeAsset(String id) { assets.remove(id); assetMime.remove(id); }

    private static String guessMime(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".mp4") || n.endsWith(".m4v")) return "video/mp4";
        if (n.endsWith(".webm")) return "video/webm";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".ogg") || n.endsWith(".oga")) return "audio/ogg";
        if (n.endsWith(".wav")) return "audio/wav";
        if (n.endsWith(".m4a") || n.endsWith(".aac")) return "audio/aac";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".svg")) return "image/svg+xml";
        if (n.endsWith(".woff2")) return "font/woff2";
        if (n.endsWith(".json")) return "application/json";
        return "application/octet-stream";
    }

    /** رسالة من جوال التطبيق إلى كل الشاشات */
    public void sendFromApp(String json) { toScreens("{\"from\":\"app\",\"m\":" + json + "}"); }

    public int port() { ServerSocket s = server; return s == null ? 0 : s.getLocalPort(); }
    public boolean running() { return server != null; }

    /** screens = شاشات المتصفح البعيدة، pads = جوالات التحكم، hdmi = عدد واجهات HDMI المتصلة كشاشة عرض */
    public String statusJson() {
        int s = 0, p = 0, h = 0;
        for (Client c : clients.values()) {
            if (c.local) { if (c.display) h++; continue; }
            if (c.screen) s++; else p++;
        }
        return "{\"running\":" + running() + ",\"lan\":" + lan + ",\"port\":" + port() + ",\"code\":\"" + code + "\",\"screens\":" + s + ",\"pads\":" + p + ",\"hdmi\":" + h + "}";
    }

    /** عناوين IPv4 المحلية (الواي فاي ونقطة الاتصال أولاً) */
    public static List<String> localAddresses() {
        List<String> first = new ArrayList<>(), rest = new ArrayList<>();
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || n.isLoopback()) continue;
                String name = n.getName();
                for (InetAddress a : Collections.list(n.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || !a.isSiteLocalAddress()) continue;
                    if (name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("eth"))
                        first.add(a.getHostAddress());
                    else if (!name.startsWith("rmnet") && !name.startsWith("tun")) rest.add(a.getHostAddress());
                }
            }
        } catch (Exception ignored) {}
        first.addAll(rest);
        return first;
    }

    /* ---------- HTTP ---------- */
    private void handle(Socket sock) {
        try {
            sock.setSoTimeout(10000);
            sock.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();
            String req = readLine(in);
            if (req == null) return;
            Map<String, String> h = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int c = line.indexOf(':');
                if (c > 0) h.put(line.substring(0, c).trim().toLowerCase(Locale.ROOT), line.substring(c + 1).trim());
                if (h.size() > 60) return;
            }
            String[] parts = req.split(" ");
            if (parts.length < 2 || !parts[0].equals("GET")) { respond(out, "405 Method Not Allowed", "text/plain", utf8("GET only")); return; }
            String target = parts[1];
            int q = target.indexOf('?');
            String path = q < 0 ? target : target.substring(0, q);
            String query = q < 0 ? "" : target.substring(q + 1);

            if (path.equals("/ws")) websocket(sock, in, out, h, query);
            else if (path.equals("/") || path.equals("/index.html")) respond(out, "200 OK", "text/html", page);
            else if (path.equals("/api/library")) respond(out, "200 OK", "application/json", utf8(library));
            else if (path.startsWith("/game/")) {
                byte[] g = games.get(URLDecoder.decode(path.substring(6), "UTF-8"));
                if (g == null) respond(out, "404 Not Found", "text/plain", utf8("not found"));
                else respond(out, "200 OK", "text/html", g);
            } else if (path.startsWith("/pkg/")) {
                servePackage(out, path.substring(5));
            } else if (path.startsWith("/asset/")) {
                String name = URLDecoder.decode(path.substring(7), "UTF-8");
                byte[] a = assets.get(name);
                if (a == null) { respond(out, "404 Not Found", "text/plain", utf8("not found")); return; }
                respondRanged(out, a, assetMime.get(name), h.get("range"));
            } else respond(out, "404 Not Found", "text/plain", utf8("not found"));
        } catch (Exception ignored) {
        } finally {
            close(sock);
            sockets.remove(sock);
        }
    }

    private static String mimeOf(String rel) {
        String e = rel.contains(".") ? rel.substring(rel.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT) : "";
        switch (e) {
            case "html": case "htm": return "text/html; charset=utf-8";
            case "js": case "mjs": return "text/javascript; charset=utf-8";
            case "css": return "text/css; charset=utf-8";
            case "json": return "application/json; charset=utf-8";
            case "txt": return "text/plain; charset=utf-8";
            case "png": return "image/png";
            case "jpg": case "jpeg": return "image/jpeg";
            case "gif": return "image/gif";
            case "webp": return "image/webp";
            case "svg": return "image/svg+xml";
            case "ico": return "image/x-icon";
            case "mp3": return "audio/mpeg";
            case "wav": return "audio/wav";
            case "ogg": return "audio/ogg";
            case "m4a": return "audio/mp4";
            case "mp4": return "video/mp4";
            case "webm": return "video/webm";
            case "wasm": return "application/wasm";
            case "glb": return "model/gltf-binary";
            case "gltf": return "model/gltf+json";
            case "woff": return "font/woff";
            case "woff2": return "font/woff2";
            case "ttf": return "font/ttf";
            case "otf": return "font/otf";
            default: return "application/octet-stream";
        }
    }

    /** /pkg/{id}/{مسار الملف}: يمرر الطلب لمزوّد الحزمة، ويرفض أي مسار فيه .. أو يبدأ بـ / */
    private void servePackage(OutputStream out, String rest) throws IOException {
        PackageProvider pp = pkgProvider;
        int sl = rest.indexOf('/');
        if (pp == null || sl <= 0) { respond(out, "404 Not Found", "text/plain", utf8("not found")); return; }
        String id = URLDecoder.decode(rest.substring(0, sl), "UTF-8");
        String rel = URLDecoder.decode(rest.substring(sl + 1), "UTF-8").replace('\\', '/');
        if (rel.isEmpty() || rel.startsWith("/") || rel.equals("..") || rel.startsWith("../") || rel.contains("/../") || rel.endsWith("/..") || rel.indexOf('\0') >= 0) {
            respond(out, "403 Forbidden", "text/plain", utf8("forbidden")); return;
        }
        InputStream in;
        try { in = pp.open(id, rel); } catch (IOException e) { in = null; }
        if (in == null) { respond(out, "404 Not Found", "text/plain", utf8("not found")); return; }
        try (InputStream src = in) {
            out.write(utf8("HTTP/1.1 200 OK\r\nContent-Type: " + mimeOf(rel) + "\r\nCache-Control: public, max-age=600\r\nConnection: close\r\n\r\n"));
            byte[] buf = new byte[65536]; int n;
            while ((n = src.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
        }
    }

    private static void respond(OutputStream out, String status, String type, byte[] body) throws IOException {
        boolean text = type.startsWith("text/") || type.equals("application/json");
        out.write(utf8("HTTP/1.1 " + status + "\r\nContent-Type: " + type + (text ? "; charset=utf-8" : "")
                + "\r\nContent-Length: " + body.length + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"));
        out.write(body);
        out.flush();
    }

    /** يرد فيديو/صوت/صور كبيرة مع دعم Range (206) عشان المتصفح يقدر يقدّم ويرجّع بالفيديو بدل ما يحمّله كامل. */
    private static void respondRanged(OutputStream out, byte[] body, String mime, String rangeHeader) throws IOException {
        long total = body.length, start = 0, end = total - 1;
        boolean partial = false;
        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            try {
                String spec = rangeHeader.substring(6);
                int dash = spec.indexOf('-');
                String s = spec.substring(0, dash), e = spec.substring(dash + 1);
                if (!s.isEmpty()) start = Long.parseLong(s);
                if (!e.isEmpty()) end = Long.parseLong(e);
                if (s.isEmpty() && !e.isEmpty()) { start = total - Long.parseLong(e); end = total - 1; }
                if (start < 0) start = 0;
                if (end > total - 1) end = total - 1;
                partial = start <= end;
            } catch (Exception ex) { partial = false; start = 0; end = total - 1; }
        }
        long len = end - start + 1;
        out.write(utf8("HTTP/1.1 " + (partial ? "206 Partial Content" : "200 OK")
                + "\r\nContent-Type: " + (mime == null ? "application/octet-stream" : mime)
                + "\r\nAccept-Ranges: bytes"
                + (partial ? "\r\nContent-Range: bytes " + start + "-" + end + "/" + total : "")
                + "\r\nContent-Length: " + len
                + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"));
        out.write(body, (int) start, (int) len);
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1 && c != '\n') {
            if (c != '\r') b.write(c);
            if (b.size() > 8192) throw new IOException("line too long");
        }
        return c == -1 && b.size() == 0 ? null : b.toString("UTF-8");
    }

    /* ---------- WebSocket ---------- */
    private static class Client {
        String id, slot = "null"; boolean screen, local, display; Socket sock;
        final BlockingQueue<byte[]> queue = new LinkedBlockingQueue<>(512);
        void send(int opcode, byte[] data) {
            ByteArrayOutputStream f = new ByteArrayOutputStream();
            f.write(0x80 | opcode);
            if (data.length < 126) f.write(data.length);
            else if (data.length < 65536) { f.write(126); f.write(data.length >> 8); f.write(data.length & 255); }
            else { f.write(127); for (int i = 7; i >= 0; i--) f.write((int) (((long) data.length >> (8 * i)) & 255)); }
            f.write(data, 0, data.length);
            if (!queue.offer(f.toByteArray())) close(sock);   // جهاز معلّق: افصله
        }
        void text(String s) { send(1, utf8(s)); }
        void binary(byte[] b) { send(2, b); }
    }

    private void websocket(Socket sock, InputStream in, OutputStream out, Map<String, String> h, String query) throws Exception {
        String key = h.get("sec-websocket-key");
        if (key == null) return;
        Map<String, String> q = new HashMap<>();
        for (String kv : query.split("&")) {
            int e = kv.indexOf('=');
            if (e > 0) q.put(kv.substring(0, e), URLDecoder.decode(kv.substring(e + 1), "UTF-8"));
        }
        byte[] sha = java.security.MessageDigest.getInstance("SHA-1").digest(utf8(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"));
        out.write(utf8("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + base64(sha) + "\r\n\r\n"));
        out.flush();

        final Client c = new Client();
        c.sock = sock;
        c.screen = "screen".equals(q.get("role"));
        // شاشة التطبيق نفسه (اتصال داخلي من نفس الجهاز فقط): تستقبل لو ما فيه متصفح/تلفزيون شاشة.
        // display=hdmi: واجهة شاشة HDMI، وتأخذ الأولوية على واجهة الجوال المخفية لأنها اللي تعرض فعلاً.
        c.local = c.screen && "1".equals(q.get("local")) && sock.getInetAddress().isLoopbackAddress();
        c.display = c.local && "hdmi".equals(q.get("display"));
        synchronized (this) { c.id = "c" + (nextId++); }
        Thread writer = new Thread(() -> {
            try {
                while (!sock.isClosed()) {
                    byte[] f = c.queue.poll(5, TimeUnit.SECONDS);
                    if (f == null) { c.send(9, new byte[0]); continue; }   // ping يبقي الاتصال حي
                    out.write(f);
                    out.flush();
                }
            } catch (Exception e) { close(sock); }
        });
        writer.start();
        try {
            if (!c.screen && !code.equals(q.get("code"))) {
                c.text("{\"t\":\"deny\"}");
                Thread.sleep(700);   // يبطّئ تخمين الرمز
                return;
            }
            sock.setSoTimeout(20000);
            String slot = q.get("slot");
            if (slot != null && slot.matches("[0-3]")) c.slot = slot;
            clients.put(c.id, c);
            if (!c.screen) {
                toScreens("{\"from\":\"" + c.id + "\",\"m\":{\"t\":\"peer\",\"slot\":" + c.slot + "}}");
            } else {
                // شاشة جديدة: عرّفها على الأيدي المتصلة من قبل
                for (Client p : clients.values()) if (!p.screen) c.text("{\"from\":\"" + p.id + "\",\"m\":{\"t\":\"peer\",\"slot\":" + p.slot + "}}");
            }
            DataInputStream d = new DataInputStream(in);
            while (true) {
                int b0 = d.readUnsignedByte(), b1 = d.readUnsignedByte();
                long len = b1 & 127;
                if (len == 126) len = d.readUnsignedShort();
                else if (len == 127) len = d.readLong();
                if ((b1 & 128) == 0 || len < 0 || len > MAX_FRAME) return;
                byte[] mask = new byte[4], data = new byte[(int) len];
                d.readFully(mask);
                d.readFully(data);
                for (int i = 0; i < data.length; i++) data[i] ^= mask[i & 3];
                int op = b0 & 15;
                if (op == 8) return;
                if (op == 9) { c.send(10, data); continue; }
                if (op == 2) {   // بيانات ثنائية (صوت/ملف صغير) — كانت تُرمى قبل كذا
                    if (c.screen) {
                        if (data.length < 1) continue;
                        int idLen = data[0] & 0xFF;
                        if (data.length < 1 + idLen) continue;
                        Client t = clients.get(new String(data, 1, idLen, "UTF-8"));
                        if (t != null) t.binary(Arrays.copyOfRange(data, 1 + idLen, data.length));
                    } else {
                        byte[] idb = utf8(c.id);
                        byte[] framed = new byte[1 + idb.length + data.length];
                        framed[0] = (byte) idb.length;
                        System.arraycopy(idb, 0, framed, 1, idb.length);
                        System.arraycopy(data, 0, framed, 1 + idb.length, data.length);
                        for (Client s : clients.values()) if (s.screen) s.binary(framed);
                    }
                    continue;
                }
                if (op != 1) continue;
                String msg = new String(data, "UTF-8");
                if (c.screen) {              // من الشاشة: "رقم_اليد|json"
                    if (msg.startsWith("app|")) { AppListener l = listener; if (l != null) l.onScreenMessage(msg.substring(4)); continue; }
                    int bar = msg.indexOf('|');
                    if (bar > 0) { Client t = clients.get(msg.substring(0, bar)); if (t != null) t.text(msg.substring(bar + 1)); }
                } else if (msg.startsWith("{") && msg.endsWith("}")) {
                    toScreens("{\"from\":\"" + c.id + "\",\"m\":" + msg + "}");
                }
            }
        } finally {
            if (clients.remove(c.id) != null && !c.screen) toScreens("{\"from\":\"" + c.id + "\",\"m\":{\"t\":\"gone\"}}");
            close(sock);
            writer.interrupt();
        }
    }

    /** الأولوية: شاشة متصفح بعيدة (تلفزيون) ثم واجهة HDMI ثم واجهة الجوال نفسه */
    private void toScreens(String s) {
        boolean sent = false;
        for (Client c : clients.values()) if (c.screen && !c.local) { c.text(s); sent = true; }
        if (sent) return;
        for (Client c : clients.values()) if (c.display) { c.text(s); sent = true; }
        if (sent) return;
        for (Client c : clients.values()) if (c.local) c.text(s);
    }

    private static void close(Socket s) { try { s.close(); } catch (Exception ignored) {} }

    private static byte[] utf8(String s) {
        try { return s.getBytes("UTF-8"); } catch (UnsupportedEncodingException e) { throw new RuntimeException(e); }
    }

    private static String base64(byte[] d) {
        String t = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < d.length; i += 3) {
            int n = (d[i] & 255) << 16 | (i + 1 < d.length ? (d[i + 1] & 255) << 8 : 0) | (i + 2 < d.length ? d[i + 2] & 255 : 0);
            b.append(t.charAt(n >> 18 & 63)).append(t.charAt(n >> 12 & 63))
             .append(i + 1 < d.length ? t.charAt(n >> 6 & 63) : '=').append(i + 2 < d.length ? t.charAt(n & 63) : '=');
        }
        return b.toString();
    }
}
