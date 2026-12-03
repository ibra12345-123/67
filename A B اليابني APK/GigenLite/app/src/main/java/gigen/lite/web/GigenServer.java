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
    private final Map<String, Client> clients = new ConcurrentHashMap<>();
    private final Set<Socket> sockets = Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());
    private volatile String library = "[]";
    private volatile String code = "0000";
    private volatile ServerSocket server;
    private ExecutorService pool;
    private int nextId = 1;

    public GigenServer(String shellHtml) {
        String flag = "<script>window.GL_LAN=true;</script>";
        int i = shellHtml.indexOf("</head>");
        String html = i < 0 ? flag + shellHtml : shellHtml.substring(0, i) + flag + shellHtml.substring(i);
        page = utf8(html);
    }

    /** يشغّل السيرفر على أول منفذ فاضي من 8080 إلى 8090 */
    public synchronized int start(String roomCode) throws IOException {
        code = roomCode;
        if (server != null) return server.getLocalPort();
        IOException last = null;
        for (int p = 8080; p <= 8090 && server == null; p++) {
            try {
                ServerSocket s = new ServerSocket();
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(p));
                server = s;
            } catch (IOException e) { last = e; }
        }
        if (server == null) throw last;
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

    /** رسالة من جوال التطبيق إلى كل الشاشات */
    public void sendFromApp(String json) { toScreens("{\"from\":\"app\",\"m\":" + json + "}"); }

    public String statusJson() {
        int s = 0, p = 0;
        for (Client c : clients.values()) if (c.screen) s++; else p++;
        return "{\"screens\":" + s + ",\"pads\":" + p + "}";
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
            } else respond(out, "404 Not Found", "text/plain", utf8("not found"));
        } catch (Exception ignored) {
        } finally {
            close(sock);
            sockets.remove(sock);
        }
    }

    private static void respond(OutputStream out, String status, String type, byte[] body) throws IOException {
        out.write(utf8("HTTP/1.1 " + status + "\r\nContent-Type: " + type + "; charset=utf-8\r\nContent-Length: " + body.length
                + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"));
        out.write(body);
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
        String id, slot = "null"; boolean screen; Socket sock;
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
                if (op != 1) continue;
                String msg = new String(data, "UTF-8");
                if (c.screen) {              // من الشاشة: "رقم_اليد|json"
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

    private void toScreens(String s) { for (Client c : clients.values()) if (c.screen) c.text(s); }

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
