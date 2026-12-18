// Knightmare Chess - shared game engine.
// Rules, the 20 cards, bots, tables and a small built-in web server.
// Used as-is by the computer server (KnightmareServer.java) and by the Android app.
// Plain Java 11, no libraries, so it runs on desktops and on Android.

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

public class Engine {
    public static int PORT = 8080;
    public static int REACT_SECONDS = 20;
    static final Map<String, Room> ROOMS = new ConcurrentHashMap<>();
    static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "game-timer"); t.setDaemon(true); return t; });

    public static List<String> lanUrls() {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses()))
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) out.add("http://" + a.getHostAddress() + ":" + PORT);
            }
        } catch (SocketException ignored) { }
        return out;
    }


    // small collection helpers (Java 8 compatible, so they work on every Android version)
    @SafeVarargs static <T> List<T> listOf(T... a) { return Collections.unmodifiableList(new ArrayList<>(Arrays.asList(a))); }
    @SafeVarargs static <T> Set<T> setOf(T... a) { return new HashSet<>(Arrays.asList(a)); }
    static Map<String, Object> om(Object... kv) { Map<String, Object> m = new LinkedHashMap<>(); for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]); return m; }
    static Map<String, String> sm(String... kv) { Map<String, String> m = new HashMap<>(); for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]); return m; }

    static String cleanRoom(String r) {
        r = r == null ? "" : r.toLowerCase().replaceAll("[^a-z0-9-]", "");
        return r.length() > 24 ? r.substring(0, 24) : r;
    }

    // ---------------- requests, independent of how they arrive ----------------
    static String error(String msg) { return Json.of(Collections.singletonMap("error", msg)); }

    public static String join(Map<String, String> p) {
        String room = cleanRoom(p.get("room"));
        if (room.isEmpty()) return error("Enter a room name");
        Room r = ROOMS.computeIfAbsent(room, Room::new);
        String name = clip(p.getOrDefault("name", ""));
        String mode = p.getOrDefault("bot", "");
        String bot = setOf("easy", "medium", "hard").contains(mode) ? mode : null;
        Map<String, Object> res = r.join(name.isEmpty() ? "Player" : name, p.get("token"), bot, mode.equals("hotseat"), clip(p.getOrDefault("name2", "")));
        r.broadcast();
        return Json.of(res);
    }

    static String clip(String s) { s = s.trim(); return s.length() > 20 ? s.substring(0, 20) : s; }

    public static String act(Map<String, String> p) {
        Room r = ROOMS.get(cleanRoom(p.get("room")));
        if (r == null) return error("No such room");
        String err = r.act(p.getOrDefault("token", ""), p);
        r.broadcast();
        return err == null ? "{\"ok\":true}" : error(err);
    }

    public static String rooms() {
        List<Room> list = new ArrayList<>(ROOMS.values());
        list.sort((a, b) -> Long.compare(b.lastActive, a.lastActive));
        List<Object> out = new ArrayList<>();
        for (Room r : list) out.add(r.summary());
        return Json.of(Collections.singletonMap("rooms", out));
    }

    public static String lan() { return Json.of(Collections.singletonMap("urls", lanUrls())); }

    // live updates: stream every new view of the table to this connection until it closes
    public static void stream(Map<String, String> p, OutputStream os) throws IOException {
        Room r = ROOMS.get(cleanRoom(p.get("room")));
        if (r == null) return;
        Client c = new Client(p.getOrDefault("token", ""));
        r.clients.add(c);
        r.broadcast();
        try {
            while (true) {
                String m = c.queue.poll(15, TimeUnit.SECONDS);
                os.write((m == null ? ": ping\n\n" : "data: " + m + "\n\n").getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        } catch (InterruptedException ignored) {
        } finally {
            r.clients.remove(c);
            r.broadcast();
        }
    }

    static void startCleanup() {
        TIMER.scheduleAtFixedRate(() -> ROOMS.values().removeIf(r -> r.clients.isEmpty() && System.currentTimeMillis() - r.lastActive > 2 * 3600_000L), 10, 10, TimeUnit.MINUTES);
    }

    // ---------------- a tiny HTTP server (plain sockets, works on Android too) ----------------
    public static class Http {
        final ServerSocket socket;
        final Supplier<byte[]> page;
        final ExecutorService pool = Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "http"); t.setDaemon(true); return t; });

        Http(ServerSocket s, Supplier<byte[]> page) { socket = s; this.page = page; }

        // listen on the first free port starting at `port`; `page` supplies index.html
        public static Http start(int port, int tries, Supplier<byte[]> page) throws IOException {
            IOException last = null;
            for (int i = 0; i < tries; i++) {
                try {
                    ServerSocket s = new ServerSocket();
                    s.setReuseAddress(true);
                    s.bind(new InetSocketAddress("0.0.0.0", port + i));
                    PORT = port + i;
                    Http h = new Http(s, page);
                    Thread t = new Thread(h::loop, "http-accept"); t.setDaemon(true); t.start();
                    startCleanup();
                    return h;
                } catch (IOException e) { last = e; }
            }
            throw last;
        }

        public int port() { return socket.getLocalPort(); }
        public void stop() { try { socket.close(); } catch (IOException ignored) { } pool.shutdownNow(); }

        void loop() {
            while (!socket.isClosed()) {
                try { Socket c = socket.accept(); pool.execute(() -> handle(c)); }
                catch (IOException e) { if (socket.isClosed()) return; }
            }
        }

        static String readLine(InputStream in) throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            int ch;
            while ((ch = in.read()) != -1 && ch != '\n') { if (ch != '\r') b.write(ch); if (b.size() > 8192) throw new IOException("line too long"); }
            if (ch == -1 && b.size() == 0) return null;
            return new String(b.toByteArray(), StandardCharsets.ISO_8859_1);
        }

        static void parse(String s, Map<String, String> m) throws UnsupportedEncodingException {
            for (String part : s.split("&")) {
                int i = part.indexOf('=');
                if (i > 0) m.put(URLDecoder.decode(part.substring(0, i), "UTF-8"), URLDecoder.decode(part.substring(i + 1), "UTF-8"));
            }
        }

        static void reply(OutputStream out, int code, String type, byte[] body) throws IOException {
            String head = "HTTP/1.1 " + code + (code == 200 ? " OK" : " Not Found") + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
                    + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
            out.write(head.getBytes(StandardCharsets.ISO_8859_1));
            out.write(body);
            out.flush();
        }

        void handle(Socket s) {
            try (Socket sock = s) {
                sock.setSoTimeout(20000);
                InputStream in = new BufferedInputStream(sock.getInputStream());
                OutputStream out = new BufferedOutputStream(sock.getOutputStream());
                String first = readLine(in);
                if (first == null) return;
                String[] parts = first.split(" ");
                if (parts.length < 2) return;
                int len = 0; String h;
                while ((h = readLine(in)) != null && !h.isEmpty())
                    if (h.toLowerCase().startsWith("content-length:")) len = Math.min(1 << 16, Integer.parseInt(h.substring(15).trim()));
                byte[] body = new byte[len];
                for (int got = 0; got < len; ) { int n = in.read(body, got, len - got); if (n < 0) break; got += n; }
                String target = parts[1];
                int q = target.indexOf('?');
                String path = q < 0 ? target : target.substring(0, q);
                Map<String, String> p = new HashMap<>();
                if (q >= 0) parse(target.substring(q + 1), p);
                parse(new String(body, StandardCharsets.UTF_8), p);
                String json = "application/json; charset=utf-8";
                switch (path) {
                    case "/api/join": reply(out, 200, json, join(p).getBytes(StandardCharsets.UTF_8)); break;
                    case "/api/act": reply(out, 200, json, act(p).getBytes(StandardCharsets.UTF_8)); break;
                    case "/api/rooms": reply(out, 200, json, rooms().getBytes(StandardCharsets.UTF_8)); break;
                    case "/api/lan": reply(out, 200, json, lan().getBytes(StandardCharsets.UTF_8)); break;
                    case "/api/events":
                        if (!ROOMS.containsKey(cleanRoom(p.get("room")))) { reply(out, 404, "text/plain", "No such room".getBytes(StandardCharsets.UTF_8)); break; }
                        sock.setSoTimeout(0);
                        out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nCache-Control: no-store\r\nConnection: keep-alive\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                        out.flush();
                        stream(p, out);
                        break;
                    case "/": case "/index.html": {
                        byte[] pg = page.get();
                        if (pg == null) reply(out, 404, "text/plain", "index.html not found".getBytes(StandardCharsets.UTF_8));
                        else reply(out, 200, "text/html; charset=utf-8", pg);
                        break;
                    }
                    default: reply(out, 404, "text/plain", "Not found".getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException | RuntimeException ignored) { }
        }
    }

    static class Client {
        final String token;
        final BlockingQueue<String> queue = new LinkedBlockingQueue<>();
        Client(String t) { token = t; }
    }

    // ---------------- Room: seats, actions, reaction timer ----------------
    static class Room {
        final String id;
        Game g = new Game();
        final String[] tok = new String[2];
        final String[] name = new String[2];
        final List<Client> clients = new CopyOnWriteArrayList<>();
        int scheduledWin = -1;
        String bot = null;
        boolean botBusy = false;
        volatile long lastActive = System.currentTimeMillis();

        Room(String id) { this.id = id; }

        synchronized Map<String, Object> summary() {
            int watchers = 0;
            for (Client c : clients) if (seat(c.token) < 0) watchers++;
            Map<String, Object> m = new HashMap<>();
            m.put("id", id); m.put("white", name[0]); m.put("black", name[1]); m.put("bot", bot); m.put("hotseat", hotseat);
            m.put("status", g.over != null ? "finished" : tok[0] == null || tok[1] == null ? "open" : "playing");
            m.put("turnNo", (g.ply + 1) / 2); m.put("watchers", watchers);
            m.put("whiteOn", online(0)); m.put("blackOn", online(1));
            return m;
        }

        boolean hotseat = false;

        synchronized Map<String, Object> join(String nm, String token, String botLevel, boolean pass, String nm2) {
            lastActive = System.currentTimeMillis();
            if (pass && tok[0] == null && tok[1] == null) {
                // pass and play: one device holds both seats
                hotseat = true; tok[0] = tok[1] = UUID.randomUUID().toString();
                name[0] = nm; name[1] = nm2.isEmpty() ? "Player 2" : nm2;
                g.log(name[0] + " (White) and " + name[1] + " (Black) share this device", ' ');
                return om("token", tok[0], "seat", "hotseat");
            }
            if (hotseat && token != null && token.equals(tok[0])) return om("token", tok[0], "seat", "hotseat");
            if (botLevel != null && tok[0] == null && tok[1] == null) {
                bot = botLevel; tok[1] = "bot-" + UUID.randomUUID();
                name[1] = Character.toUpperCase(botLevel.charAt(0)) + botLevel.substring(1) + " bot";
                g.log(name[1] + " sits down as Black", 'b');
            }
            for (int i = 0; i < 2; i++)
                if (token != null && token.equals(tok[i])) { name[i] = nm; return om("token", tok[i], "seat", Game.cs(Game.col(i))); }
            for (int i = 0; i < 2; i++)
                if (tok[i] == null) {
                    tok[i] = UUID.randomUUID().toString(); name[i] = nm;
                    g.log(nm + " sits down as " + Game.cn(Game.col(i)), Game.col(i));
                    return om("token", tok[i], "seat", Game.cs(Game.col(i)));
                }
            return om("token", "spectator-" + UUID.randomUUID(), "seat", "spectator");
        }

        int seat(String t) {
            if (hotseat && t.equals(tok[0])) return Game.ix(g.winOpen ? Game.opp(g.turn) : g.turn); // whoever must act now
            return t.equals(tok[0]) ? 0 : t.equals(tok[1]) ? 1 : -1;
        }

        synchronized String act(String token, Map<String, String> p) {
            int s = seat(token);
            if (s < 0) return "You are watching this game";
            String type = p.getOrDefault("type", "");
            lastActive = System.currentTimeMillis();
            if (type.equals("new")) { g = new Game(); g.log(name[s] + " started a new game", Game.col(s)); scheduledWin = -1; return null; }
            if (tok[0] == null || tok[1] == null) return "Waiting for a second player to join";
            String err;
            try { err = g.act(Game.col(s), type, p); }
            catch (RuntimeException e) { err = "Invalid request"; System.err.println("Rejected action: " + e); }
            armWindow();
            maybeBot();
            return err;
        }

        // start the response timer when a reaction window opens
        void armWindow() {
            if (g.winOpen && g.winId != scheduledWin) {
                final int id = g.winId;
                final Game game = g;
                scheduledWin = id;
                TIMER.schedule(() -> {
                    synchronized (Room.this) {
                        if (g == game && g.winOpen && g.winId == id) { g.log(Game.cn(Game.opp(g.turn)) + " lets it go (time ran out)", Game.opp(g.turn)); g.closeWindow(); }
                        maybeBot();
                    }
                    broadcast();
                }, REACT_SECONDS, TimeUnit.SECONDS);
            }
        }

        // let the bot take its next action after a short pause
        void maybeBot() {
            if (bot == null || botBusy || tok[0] == null || g.over != null) return;
            boolean need = g.winOpen ? Game.opp(g.turn) == 'b' : g.turn == 'b';
            if (!need) return;
            botBusy = true;
            TIMER.schedule(() -> {
                synchronized (Room.this) {
                    botBusy = false;
                    try { Bot.step(g, 'b', bot); }
                    catch (RuntimeException e) { System.err.println("Bot error: " + e); e.printStackTrace(); }
                    lastActive = System.currentTimeMillis();
                    armWindow();
                }
                broadcast();
                synchronized (Room.this) { maybeBot(); }
            }, 700, TimeUnit.MILLISECONDS);
        }

        void broadcast() {
            for (Client c : clients) {
                String v;
                synchronized (this) { v = Json.of(view(seat(c.token))); }
                c.queue.clear();
                c.queue.offer(v);
            }
        }

        boolean online(int i) { if (bot != null && i == 1) return true; for (Client c : clients) if (tok[i] != null && tok[i].equals(c.token)) return true; return false; }

        Map<String, Object> view(int seat) {
            Map<String, Object> v = g.view(seat < 0 ? 0 : Game.col(seat), seat >= 0);
            v.put("room", id);
            v.put("you", seat < 0 ? "spectator" : Game.cs(Game.col(seat)));
            Map<String, Object> names = new HashMap<>(), on = new HashMap<>();
            for (int i = 0; i < 2; i++) { names.put(Game.cs(Game.col(i)), name[i]); on.put(Game.cs(Game.col(i)), online(i)); }
            v.put("names", names);
            v.put("online", on);
            v.put("waiting", tok[0] == null || tok[1] == null);
            v.put("reactSeconds", REACT_SECONDS);
            v.put("bot", bot);
            v.put("hotseat", hotseat);
            return v;
        }
    }

    // ---------------- Tiny JSON writer ----------------
    static class Json {
        static String of(Object o) { StringBuilder sb = new StringBuilder(); w(sb, o); return sb.toString(); }
        static void w(StringBuilder sb, Object o) {
            if (o == null) sb.append("null");
            else if (o instanceof String) {
                sb.append('"');
                for (char ch : ((String) o).toCharArray()) {
                    if (ch == '"') sb.append("\\\"");
                    else if (ch == '\\') sb.append("\\\\");
                    else if (ch < 0x20) sb.append(String.format("\\u%04x", (int) ch));
                    else sb.append(ch);
                }
                sb.append('"');
            } else if (o instanceof Character) w(sb, String.valueOf(o));
            else if (o instanceof Number || o instanceof Boolean) sb.append(o);
            else if (o instanceof Map) {
                sb.append('{'); boolean first = true;
                for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) { if (!first) sb.append(','); first = false; w(sb, String.valueOf(e.getKey())); sb.append(':'); w(sb, e.getValue()); }
                sb.append('}');
            } else if (o instanceof Collection) {
                sb.append('['); boolean first = true;
                for (Object x : (Collection<?>) o) { if (!first) sb.append(','); first = false; w(sb, x); }
                sb.append(']');
            } else if (o instanceof int[]) {
                int[] a = (int[]) o;
                sb.append('['); for (int i = 0; i < a.length; i++) { if (i > 0) sb.append(','); sb.append(a[i]); } sb.append(']');
            } else w(sb, o.toString());
        }
    }

    // ================= BOTS =================
    static class Bot {
        static final Random R = new Random();

        static int val(char t) {
            switch (t) { case 'p': return 100; case 'n': return 310; case 'b': return 330; case 'r': return 500; case 'q': return 900; default: return 0; }
        }

        // material plus a little for central knights/bishops and advanced pawns, from me's point of view
        static int eval(Game g, char me) {
            int s = 0;
            for (int q = 0; q < 64; q++) {
                Piece p = g.B[q]; if (p == null) continue;
                int r = q >> 3, f = q & 7, v = val(p.t);
                if (p.clone) v /= 2;
                if (p.t == 'n' || p.t == 'b') v += (int) (12 - (Math.abs(3.5 - r) + Math.abs(3.5 - f)) * 3);
                if (p.t == 'p') v += (p.c == 'w' ? 6 - r : r - 1) * 6 + (f >= 2 && f <= 5 ? 6 : 0);
                if (p.t == 'k' && p.moved && (f == 2 || f == 6)) v += 25;
                s += p.c == me ? v : -v;
            }
            return s;
        }

        static Piece[] lite(Game g, Piece[] B, Mv m) {
            Piece[] n = B.clone(); Piece p = n[m.from].copy();
            Piece victim = B[m.ep >= 0 ? m.ep : m.to];
            p.moved = true; if (m.promo) p.t = 'q';
            if (m.ep >= 0) n[m.ep] = null;
            n[m.from] = null; n[m.to] = p;
            if (m.castle != 0) {
                int r = m.from >> 3, rf = m.castle == 'k' ? 7 : 0, rt = m.castle == 'k' ? 5 : 3;
                Piece rk = n[Game.at(r, rf)].copy(); rk.moved = true; n[Game.at(r, rt)] = rk; n[Game.at(r, rf)] = null;
            }
            if (p.clone) n[m.to] = null;
            if (victim != null && p.t != 'k' && g.fxOwnedBy("C04", victim.c)) n[m.to] = null; // Sacrificial Shield
            return n;
        }

        static int[] liteEp(Piece[] B, Mv m) {
            Piece p = B[m.from];
            return p.t == 'p' && !m.promo && Math.abs((m.to >> 3) - (m.from >> 3)) == 2 && (m.to & 7) == (m.from & 7) ? new int[]{(m.from + m.to) / 2, m.to} : null;
        }

        static int order(Game g, Mv m) {
            Piece t = g.B[m.ep >= 0 ? m.ep : m.to];
            return (t == null ? 0 : val(t.t) * 10 - val(g.B[m.from].t) / 10) + (m.promo ? 8000 : 0);
        }

        // negamax with alpha-beta; returns the score for `side`
        static int search(Game g, char side, int depth, int a, int b, char me) {
            if (depth == 0) return side == me ? eval(g, me) : -eval(g, me);
            List<Mv> ms = g.gen(side, true);
            if (ms.isEmpty()) {
                if (g.gen(side, false).isEmpty()) return g.inCheck(side) ? -100000 - depth : 0;
                return side == me ? eval(g, me) : -eval(g, me);
            }
            ms.sort((x, y) -> Integer.compare(order(g, y), order(g, x)));
            int best = -1_000_000;
            for (Mv m : ms) {
                Piece[] sb = g.B; int[] se = g.ep;
                int[] ne = liteEp(sb, m); g.B = lite(g, sb, m); g.ep = ne;
                int v = -search(g, Game.opp(side), depth - 1, -b, -a, me);
                g.B = sb; g.ep = se;
                if (v > best) best = v;
                if (v > a) a = v;
                if (a >= b) break;
            }
            return best;
        }

        static Mv bestMove(Game g, char me, int depth, int noise) {
            List<Mv> ms = g.legalNow(me);
            if (ms.isEmpty()) return null;
            ms.sort((x, y) -> Integer.compare(order(g, y), order(g, x)));
            Mv bm = null; int bv = Integer.MIN_VALUE;
            for (Mv m : ms) {
                Piece[] sb = g.B; int[] se = g.ep;
                int[] ne = liteEp(sb, m); g.B = lite(g, sb, m); g.ep = ne;
                int v = -search(g, Game.opp(me), depth - 1, -1_000_000, 1_000_000, me) + (noise > 0 ? R.nextInt(2 * noise + 1) - noise : 0);
                g.B = sb; g.ep = se;
                if (v > bv) { bv = v; bm = m; }
            }
            return bm;
        }

        // how good a (copied) position is for me, looking `depth` moves ahead
        static int value(Game g, char me, int depth) {
            if (g.over != null) return g.over.startsWith("Checkmate") ? (g.over.contains(Game.cn(me)) ? 100000 : -100000) : 0;
            boolean toMove = g.phase.equals("before") || g.phase.equals("move") || g.phase.equals("draw");
            char side = toMove ? g.turn : Game.opp(g.turn);
            int s = search(g, side, depth, -1_000_000, 1_000_000, me);
            return side == me ? s : -s;
        }

        static List<List<Integer>> targetSets(Game g, String id, char me) {
            List<List<Integer>> out = new ArrayList<>();
            int steps = CARDS.get(id).prompts().length;
            if (steps == 0) { out.add(listOf()); return out; }
            for (int a : g.cands(id, 0, me, listOf())) {
                if (steps == 1) out.add(listOf(a));
                else for (int b : g.cands(id, 1, me, listOf(a))) out.add(listOf(a, b));
            }
            Collections.shuffle(out, R);
            return out.size() > 30 ? out.subList(0, 30) : out;
        }

        static Map<String, String> cardParams(String id, List<Integer> t) {
            Map<String, String> m = new HashMap<>();
            m.put("card", id);
            StringBuilder sb = new StringBuilder();
            for (int x : t) { if (sb.length() > 0) sb.append(','); sb.append(x); }
            m.put("targets", sb.toString());
            return m;
        }

        // choose a card worth playing right now, or null
        // ---------- card strategy ----------

        // how much a card is worth keeping for later, in pawn-hundredths
        static int hold(String id) {
            switch (id) {
                case "C01": return 60;  case "C02": return 110; case "C03": return 35;  case "C04": return 80;
                case "C05": return 90;  case "C06": return 60;  case "C07": return 40;  case "C08": return 70;
                case "C09": return 50;  case "C10": return 30;  case "C11": return 50;  case "C12": return 40;
                case "C13": return 45;  case "C14": return 10;  case "C15": return -40; case "C16": return 90;
                case "C17": return 70;  case "C18": return 25;  case "C19": return 120; case "C20": return 250;
                default: return 30;
            }
        }
        // with a full hand, cards are about to be discarded anyway, so keeping them is worth less
        static int holdIn(Game g, char me, String id) {
            int h = hold(id);
            return g.hands.get(Game.ix(me)).size() >= 5 && h > 0 ? h / 2 : h;
        }
        static String worstCard(List<String> hand) {
            String w = hand.get(0);
            for (String id : hand) if (hold(id) < hold(w)) w = id;
            return w;
        }
        // cards the bot has not seen: still in the deck or in the opponent's hand
        static List<String> unseen(Game g, char me) {
            List<String> u = new ArrayList<>(CARDS.keySet());
            u.removeAll(g.hands.get(Game.ix(me)));
            u.removeAll(g.discard);
            return u;
        }
        static List<Map<String, String>> options(Game g, char me, String id, int cap) {
            List<Map<String, String>> out = new ArrayList<>();
            List<List<Integer>> ts = targetSets(g, id, me);
            for (int i = 0; i < ts.size() && i < cap; i++) out.add(cardParams(id, ts.get(i)));
            return out;
        }
        static Map<String, String> mv(Mv m) { return sm("from", "" + m.from, "to", "" + m.to); }

        // inside a simulation: end my turn and let the opponent start theirs, without peeking at the deck
        static void passTurn(Game s, char me) {
            if (s.over != null || s.turn != me) return;
            s.act(me, "end", sm());
            while (s.discarding && s.turn == me) s.act(me, "discard", sm("card", worstCard(s.hands.get(Game.ix(me)))));
            if (s.over == null && s.turn != me && s.phase.equals("draw")) s.act(s.turn, "skip", sm());
        }

        // the opponent (to move in t) plays its best move; then I may answer with a reaction from my real hand
        static int reply(Game t, char me, int depth) {
            if (t.over != null) return value(t, me, 0);
            char op = t.turn;
            if (op == me) return value(t, me, depth);
            Game u = t.copy();
            Mv m = bestMove(t.copy(), op, depth, 0);
            if (m == null) u.act(op, "pass", sm()); else u.act(op, "move", mv(m));
            int best = value(u, me, 1);
            for (String id : new ArrayList<>(u.hands.get(Game.ix(me)))) {
                if (!CARDS.get(id).timing().equals("opp") || !u.why(me, id).isEmpty()) continue;
                for (Map<String, String> o : options(u, me, id, 6)) {
                    Game x = u.copy();
                    if (x.act(me, "card", o) != null) continue;
                    best = Math.max(best, value(x, me, 1) - holdIn(x, me, id) / 2);
                }
            }
            return best;
        }

        // value for me once my turn (s, phase 'after') is over.
        // Medium: the opponent replies with its best move, and I count on my own reaction cards.
        // Hard: also weighs every unseen card the opponent might hold - reactions against this turn,
        //       and cards it could open its next turn with - by how likely it is to hold each one.
        static int afterTurn(Game s, char me, boolean hard) {
            if (s.over != null) return value(s, me, 0);
            char op = Game.opp(me);
            Game t = s.copy();
            passTurn(t, me);
            if (t.over != null) return value(t, me, 0);
            int base = reply(t, me, hard ? 2 : 1);
            if (!hard) return base;
            List<String> pool = unseen(s, me);
            int oppCards = s.hands.get(Game.ix(op)).size();
            if (pool.isEmpty() || oppCards == 0) return base;
            double p = Math.min(1.0, oppCards / (double) pool.size()), loss = 0, totalP = 0;
            for (String id : pool) {
                CardDef C = CARDS.get(id);
                boolean reaction = C.timing().equals("opp");
                if (!reaction && C.moment().equals("after")) continue;
                Game r = (reaction ? s : t).copy();
                r.hands.get(Game.ix(op)).add(id);
                if (!r.why(op, id).isEmpty()) continue;
                int worst = base;
                for (Map<String, String> o : options(r, op, id, reaction ? 6 : 4)) {
                    Game x = r.copy();
                    if (x.act(op, "card", o) != null) continue;
                    if (reaction) passTurn(x, me);
                    worst = Math.min(worst, x.over != null ? value(x, me, 0) : reply(x, me, 1));
                }
                loss += p * Math.max(0, base - worst);
                totalP += p;
            }
            if (totalP > 1) loss /= totalP;
            return (int) (base - loss);
        }

        // play the rest of my turn out in a simulation and score it
        static int finishTurn(Game s, char me, int depth, boolean hard) {
            if (s.phase.equals("before") || s.phase.equals("move")) {
                Mv m = bestMove(s.copy(), me, depth, 0);
                if (m == null) s.act(me, "pass", sm()); else s.act(me, "move", mv(m));
            }
            if (s.bonus != null) takeOrSkipBonus(s, me, Math.max(1, depth - 1));
            int best = afterTurn(s, me, hard);
            if (!s.card && s.over == null)
                for (String id : new ArrayList<>(s.hands.get(Game.ix(me)))) {
                    if (!CARDS.get(id).moment().equals("after") || !s.why(me, id).isEmpty()) continue;
                    for (Map<String, String> o : options(s, me, id, 6)) {
                        Game x = s.copy();
                        if (x.act(me, "card", o) != null) continue;
                        if (x.phase.equals("move")) { Mv m = bestMove(x.copy(), me, Math.max(1, depth - 1), 0); if (m == null) x.act(me, "pass", sm()); else x.act(me, "move", mv(m)); }
                        best = Math.max(best, afterTurn(x, me, false) - holdIn(x, me, id));
                    }
                }
            return best;
        }

        // before moving: compare "just move" with every card I could play now, as whole-turn plans
        static Map<String, String> planTurn(Game g, char me, String lvl) {
            boolean hard = lvl.equals("hard");
            int depth = hard ? 3 : 2;
            List<Map<String, String>> plans = new ArrayList<>();
            List<Integer> quick = new ArrayList<>();
            plans.add(null); quick.add(value(g.copy(), me, depth - 1));
            for (String id : new ArrayList<>(g.hands.get(Game.ix(me)))) {
                if (!g.why(me, id).isEmpty() || CARDS.get(id).timing().equals("opp")) continue;
                for (Map<String, String> o : options(g, me, id, 20)) {
                    Game x = g.copy();
                    if (x.act(me, "card", o) != null) continue;
                    plans.add(o); quick.add(value(x, me, depth - 1) - holdIn(g, me, id));
                }
            }
            // keep the most promising plans, always including "just move", and think them through fully
            List<Integer> idx = new ArrayList<>();
            for (int i = 0; i < plans.size(); i++) idx.add(i);
            idx.sort((a, b) -> Integer.compare(quick.get(b), quick.get(a)));
            List<Integer> keep = new ArrayList<>(idx.subList(0, Math.min(idx.size(), hard ? 4 : 3)));
            if (!keep.contains(0)) keep.add(0);
            Map<String, String> best = null; int bestV = Integer.MIN_VALUE;
            for (int i : keep) {
                Game x = g.copy();
                Map<String, String> o = plans.get(i);
                if (o != null && x.act(me, "card", o) != null) continue;
                int v = finishTurn(x, me, depth, hard) - (o == null ? 0 : holdIn(g, me, o.get("card")));
                if (o == null) v += 10; // slight preference for keeping cards
                if (v > bestV) { bestV = v; best = o; }
            }
            return best;
        }

        // after moving: play an after-move card only if it beats keeping it
        static Map<String, String> planAfter(Game g, char me, String lvl) {
            boolean hard = lvl.equals("hard");
            int depth = hard ? 3 : 2;
            int bestV = afterTurn(g.copy(), me, hard) + 10;
            Map<String, String> best = null;
            for (String id : new ArrayList<>(g.hands.get(Game.ix(me)))) {
                if (!CARDS.get(id).moment().equals("after") || !g.why(me, id).isEmpty()) continue;
                for (Map<String, String> o : options(g, me, id, 10)) {
                    Game x = g.copy();
                    if (x.act(me, "card", o) != null) continue;
                    if (x.phase.equals("move")) { Mv m = bestMove(x.copy(), me, depth - 1, 0); if (m == null) x.act(me, "pass", sm()); else x.act(me, "move", mv(m)); }
                    int v = afterTurn(x, me, hard) - holdIn(g, me, id);
                    if (v > bestV) { bestV = v; best = o; }
                }
            }
            return best;
        }

        // on the opponent's turn: react only if it beats letting it go, keeping the card's future value in mind
        static Map<String, String> planReaction(Game g, char me, String lvl) {
            int depth = lvl.equals("hard") ? 2 : 1;
            Game base = g.copy();
            base.act(me, "letgo", sm());
            int bestV = value(base, me, depth) + 15;
            Map<String, String> best = null;
            for (String id : new ArrayList<>(g.hands.get(Game.ix(me)))) {
                if (!CARDS.get(id).timing().equals("opp") || !g.why(me, id).isEmpty()) continue;
                for (Map<String, String> o : options(g, me, id, 20)) {
                    Game x = g.copy();
                    if (x.act(me, "card", o) != null) continue;
                    int v = value(x, me, depth) - holdIn(g, me, id) / 2;
                    if (v > bestV) { bestV = v; best = o; }
                }
            }
            return best;
        }

        // Easy: a playable card picked at random, now and then
        static Map<String, String> randomCard(Game g, char me) {
            if (R.nextInt(100) >= 30) return null;
            List<String> playable = new ArrayList<>();
            for (String id : g.hands.get(Game.ix(me))) if (g.why(me, id).isEmpty()) playable.add(id);
            if (playable.isEmpty()) return null;
            String id = playable.get(R.nextInt(playable.size()));
            List<Map<String, String>> o = options(g, me, id, 30);
            return o.isEmpty() ? null : o.get(R.nextInt(o.size()));
        }

        static boolean ok(String err) { return err == null; }

        // Empower's extra step is optional: take it only if it leaves a better position than staying put
        static void takeOrSkipBonus(Game g, char me, int depth) {
            Mv m = bestMove(g.copy(), me, depth, 0);
            if (m != null) {
                Game a = g.copy(); a.act(me, "skipbonus", sm());
                Game b = g.copy(); b.act(me, "move", mv(m));
                if (value(b, me, depth) > value(a, me, depth)) { g.act(me, "move", mv(m)); return; }
            }
            g.act(me, "skipbonus", sm());
        }

        // take exactly one action for the bot playing `me`
        static void step(Game g, char me, String lvl) {
            if (g.over != null) return;
            boolean easy = lvl.equals("easy"), hard = lvl.equals("hard");
            if (g.winOpen && Game.opp(g.turn) == me) {
                Map<String, String> c = easy ? randomCard(g, me) : planReaction(g, me, lvl);
                if (c != null && ok(g.act(me, "card", c))) return;
                g.act(me, "letgo", sm());
                return;
            }
            if (g.turn != me || g.winOpen) return;
            List<String> hand = g.hands.get(Game.ix(me));
            if (g.discarding) { g.act(me, "discard", sm("card", easy ? hand.get(R.nextInt(hand.size())) : worstCard(hand))); return; }
            switch (g.phase) {
                case "draw": g.act(me, "draw", sm()); return;
                case "before":
                    if (!g.card && g.inCheck(me) && g.legalNow(me).isEmpty()) {
                        // in check with no move: only a card can save the king
                        Map<String, String> c = g.escapeCard(me);
                        if (c != null && ok(g.act(me, "card", c))) return;
                    }
                    if (!g.card) {
                        Map<String, String> c = easy ? randomCard(g, me) : planTurn(g, me, lvl);
                        if (c != null && ok(g.act(me, "card", c))) return;
                    }
                    // fall through to moving
                case "move": {
                    if (g.bonus != null && !easy) { takeOrSkipBonus(g, me, hard ? 2 : 1); return; }
                    Mv m;
                    if (easy && R.nextInt(100) < 40) { List<Mv> ms = g.legalNow(me); m = ms.isEmpty() ? null : ms.get(R.nextInt(ms.size())); }
                    else m = bestMove(g.copy(), me, hard ? 3 : easy ? 1 : 2, hard ? 4 : easy ? 90 : 15);
                    if (m == null || !ok(g.act(me, "move", mv(m)))) g.act(me, "pass", sm());
                    return;
                }
                case "after":
                    if (!g.card) {
                        Map<String, String> c = easy ? randomCard(g, me) : planAfter(g, me, lvl);
                        if (c != null && ok(g.act(me, "card", c))) return;
                    }
                    g.act(me, "end", sm());
                    return;
                default:
            }
        }
    }

    // ================= GAME ENGINE =================
    static class Piece {
        String id; char t, c; boolean moved, clone;
        Piece(String id, char t, char c) { this.id = id; this.t = t; this.c = c; }
        Piece copy() { Piece p = new Piece(id, t, c); p.moved = moved; p.clone = clone; return p; }
    }

    static class Mv {
        int from, to, ep = -1; boolean promo; char castle = 0;
        Mv(int f, int t) { from = f; to = t; }
    }

    static class Fx {
        String card, until, target; char owner; int left;
        Fx(String card, char owner, String until, String target, int left) { this.card = card; this.owner = owner; this.until = until; this.target = target; this.left = left; }
        Fx copy() { return new Fx(card, owner, until, target, left); }
    }

    static class Last {
        final int from, to, ply; final String id;
        Last(int f, int t, String id, int ply) { from = f; to = t; this.id = id; this.ply = ply; }
    }

    static class Snap {
        Piece[] board; List<Fx> fx; int[] ep; List<List<Character>> cap; String phase;
        boolean extra; boolean[] skipDraw, capThis; Last[] lastBy; int[] lastMv;
    }

    static final class CardDef {
        private final String id, name, text, timing, moment, dur, scope; private final String[] prompts;
        CardDef(String id, String name, String text, String timing, String moment, String dur, String scope, String[] prompts) {
            this.id = id; this.name = name; this.text = text; this.timing = timing; this.moment = moment; this.dur = dur; this.scope = scope; this.prompts = prompts;
        }
        String id() { return id; } String name() { return name; } String text() { return text; } String timing() { return timing; }
        String moment() { return moment; } String dur() { return dur; } String scope() { return scope; } String[] prompts() { return prompts; }
    }

    static final Map<String, CardDef> CARDS = new LinkedHashMap<>();
    static void card(String id, String name, String text, String timing, String moment, String dur, String scope, String... prompts) {
        CARDS.put(id, new CardDef(id, name, text, timing, moment, dur, scope, prompts));
    }
    static {
        card("C01", "Warp Step", "Chosen piece moves as a knight this turn.", "you", "before", "Until turn end", "Piece", "Choose one of your pieces to warp.");
        card("C02", "Rewind", "Undo your opponent's move this turn.", "opp", "react", "Instant", "Board");
        card("C03", "Empower", "After the chosen piece moves this turn, it may take one more step of one square.", "you", "before", "Until turn end", "Piece", "Choose the piece to empower.");
        card("C04", "Sacrificial Shield", "This turn, the first enemy piece that captures one of yours is destroyed too.", "opp", "react", "Until turn end", "Player");
        card("C05", "Double Time", "Take one extra move this turn. Skip your next draw.", "you", "after", "Instant", "Player");
        card("C06", "Illusion", "One of your pawns moves as a queen this turn.", "you", "before", "Until turn end", "Piece", "Choose one of your pawns.");
        card("C07", "Phase Shift", "Your bishop, rook or queen may jump over one piece, yours or your opponent's, on its move this turn.", "you", "before", "Until turn end", "Piece", "Choose your bishop, rook or queen.");
        card("C08", "Blitz Counter", "Cancel the card your opponent just played.", "opp", "react", "Instant", "Rule");
        card("C09", "Mirror Move", "Copy your opponent's move this turn with one of your pieces.", "opp", "react", "Instant", "Piece", "Choose the piece that copies the move.");
        card("C10", "Frozen Tide", "Your opponent cannot move pawns on their next turn.", "you", "instead", "Lasting", "Rule");
        card("C11", "Armor of Fate", "A piece of yours cannot be captured until your next turn.", "you", "before", "Lasting", "Piece", "Choose one of your pieces (not the king).");
        card("C12", "Sudden Swap", "Swap the places of any two of your pieces.", "you", "instead", "Instant", "Piece", "Choose the first piece to swap.", "Choose the second piece.");
        card("C13", "Echo Strike", "Repeat your move: the same piece moves the same way again.", "you", "after", "Instant", "Board");
        card("C14", "Void Field", "No one may castle for 3 turns.", "you", "before", "Lasting", "Rule");
        card("C15", "Knight's Debt", "Permanent: whenever one of your knights is captured, draw 2 cards.", "you", "before", "Permanent", "Player");
        card("C16", "Temporal Anchor", "The board cannot change until your next turn: your opponent cannot move.", "opp", "react", "Lasting", "Board");
        card("C17", "Shadow Clone", "Copy a piece onto an empty square next to it. The clone vanishes after it moves.", "you", "before", "Until piece removed", "Piece", "Choose a piece to clone (not the king).", "Choose an empty square next to it.");
        card("C18", "Dispel Mist", "Remove all ongoing effects.", "you", "after", "Instant", "Board");
        card("C19", "Vengeance", "After one of your pieces is captured this turn, capture any enemy piece except the king.", "opp", "react", "Instant", "Player", "Choose the enemy piece to destroy.");
        card("C20", "Wild Growth", "Promote one of your pawns to a queen right now.", "you", "instead", "Instant", "Piece", "Choose one of your pawns.");
    }
    // cards whose own action changes the board: under the Checkmate Rule they may never give checkmate directly
    static final Set<String> DIRECT = setOf("C02", "C08", "C09", "C12", "C13", "C17", "C18", "C19", "C20");
    static final Set<String> BOARD_CHANGING = setOf("C02", "C05", "C09", "C12", "C13", "C17", "C19", "C20");

    static class Game {
        static final Map<Character, String> NAMES = new HashMap<>();
        static { NAMES.put('k', "King"); NAMES.put('q', "Queen"); NAMES.put('r', "Rook"); NAMES.put('b', "Bishop"); NAMES.put('n', "Knight"); NAMES.put('p', "Pawn"); }
        static final int[][] KO = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
        static final int[][] NO = {{1, 2}, {2, 1}, {-1, 2}, {-2, 1}, {1, -2}, {2, -1}, {-1, -2}, {-2, -1}};
        static final int[][] RD = Arrays.copyOfRange(KO, 0, 4), BD = Arrays.copyOfRange(KO, 4, 8);
        static final String ARROW = "\u2192";

        static String cn(char c) { return c == 'w' ? "White" : "Black"; }
        static String cs(char c) { return String.valueOf(c); }
        static char opp(char c) { return c == 'w' ? 'b' : 'w'; }
        static int ix(char c) { return c == 'w' ? 0 : 1; }
        static char col(int i) { return i == 0 ? 'w' : 'b'; }
        static String sqn(int q) { return "" + "abcdefgh".charAt(q & 7) + (8 - (q >> 3)); }
        static int at(int r, int f) { return r < 0 || r > 7 || f < 0 || f > 7 ? -1 : r * 8 + f; }

        Piece[] B = new Piece[64];
        char turn = 'w';
        int ply = 1, clones = 0;
        String phase = "draw", over = null;
        final List<List<String>> hands = listOf(new ArrayList<>(), new ArrayList<>());
        List<String> deck = new ArrayList<>(), discard = new ArrayList<>();
        List<Fx> fx = new ArrayList<>();
        int[] ep = null, lastMv = null;
        Last[] lastBy = new Last[2];
        List<List<Character>> cap = listOf(new ArrayList<>(), new ArrayList<>());
        boolean[] capThis = new boolean[2], skipDraw = new boolean[2];
        boolean card, react, extra, discarding, moved;
        String bonus = null;   // Empower: id of the piece that may take one more step
        Snap undo, cardSnap;
        final LinkedList<String[]> log = new LinkedList<>();
        boolean winOpen; int winId; long winEnds; String winThen, winWhy;

        boolean sim = false;

        Game() { this(true); }

        Game(boolean setup) {
            if (!setup) return;
            String back = "rnbqkbnr";
            for (int f = 0; f < 8; f++) {
                B[f] = new Piece("b" + back.charAt(f) + f, back.charAt(f), 'b');
                B[8 + f] = new Piece("bp" + f, 'p', 'b');
                B[48 + f] = new Piece("wp" + f, 'p', 'w');
                B[56 + f] = new Piece("w" + back.charAt(f) + f, back.charAt(f), 'w');
            }
            deck.addAll(CARDS.keySet());
            Collections.shuffle(deck);
            drawTo('w', 5); drawTo('b', 5);
            log("New game. Each player holds five cards. White to play.", ' ');
        }

        long logSeq = 0;
        int logSeqSnapshot() { return (int) logSeq; }
        void log(String t, char c) { logSeq++; log.addFirst(new String[]{t, c == ' ' ? "" : cs(c)}); while (log.size() > 80) log.removeLast(); }

        // ----- effects -----
        boolean has(String card, String id) { for (Fx e : fx) if (e.card.equals(card) && id.equals(e.target)) return true; return false; }
        boolean anyFx(String card) { for (Fx e : fx) if (e.card.equals(card)) return true; return false; }
        boolean fxOwnedBy(String card, char owner) { for (Fx e : fx) if (e.card.equals(card) && e.owner == owner) return true; return false; }
        boolean immune(Piece p) { return has("C11", p.id); }
        boolean frozen(char c) { return fxOwnedBy("C10", opp(c)); }
        boolean anchored(char c) { return fxOwnedBy("C16", opp(c)); }
        void removeFxOn(String id) { fx.removeIf(e -> id.equals(e.target)); }

        // ----- chess rules -----
        static boolean attacked(Piece[] B, int sq, char by) { return attacked(B, sq, by, true); }

        static boolean attacked(Piece[] B, int sq, char by, boolean pawns) {
            int r = sq >> 3, f = sq & 7;
            for (int[] o : NO) { int q = at(r + o[0], f + o[1]); if (q >= 0 && B[q] != null && B[q].c == by && B[q].t == 'n') return true; }
            for (int[] o : KO) { int q = at(r + o[0], f + o[1]); if (q >= 0 && B[q] != null && B[q].c == by && B[q].t == 'k') return true; }
            int pr = by == 'w' ? r + 1 : r - 1;
            if (pawns) for (int b : new int[]{-1, 1}) { int q = at(pr, f + b); if (q >= 0 && B[q] != null && B[q].c == by && B[q].t == 'p') return true; }
            for (int[] o : KO) {
                char sl = Math.abs(o[0]) + Math.abs(o[1]) == 1 ? 'r' : 'b';
                int rr = r + o[0], ff = f + o[1];
                while (true) {
                    int q = at(rr, ff); if (q < 0) break;
                    Piece p = B[q];
                    if (p != null) { if (p.c == by && (p.t == 'q' || p.t == sl)) return true; break; }
                    rr += o[0]; ff += o[1];
                }
            }
            return false;
        }
        static int kingSq(Piece[] B, char c) { for (int i = 0; i < 64; i++) if (B[i] != null && B[i].c == c && B[i].t == 'k') return i; return -1; }
        boolean inCheck(char c) { int k = kingSq(B, c); return k >= 0 && attackedNow(B, k, opp(c)); }

        void add(List<Mv> out, int from, int to, Piece p, boolean useFx) {
            Piece tp = B[to];
            if (tp != null && (tp.c == p.c || tp.t == 'k' || (useFx && immune(tp)))) return;
            Mv m = new Mv(from, to);
            m.promo = p.t == 'p' && (to >> 3) == (p.c == 'w' ? 0 : 7);
            out.add(m);
        }

        void pieceMoves(int q, Piece p, boolean useFx, List<Mv> out) {
            int r = q >> 3, f = q & 7, dir = p.c == 'w' ? -1 : 1, last = p.c == 'w' ? 0 : 7;
            char t = p.t;
            if (useFx) { if (has("C01", p.id)) t = 'n'; else if (t == 'p' && has("C06", p.id)) t = 'q'; }
            if (useFx && p.t == 'p' && frozen(p.c)) return;
            boolean emp = useFx && has("C03", p.id), ph = useFx && has("C07", p.id);
            if (t == 'n') {
                for (int[] o : NO) { int d = at(r + o[0], f + o[1]); if (d >= 0) add(out, q, d, p, useFx); }
                if (emp) for (int[] o : KO) { int d = at(r + o[0], f + o[1]); if (d >= 0) add(out, q, d, p, useFx); }
                return;
            }
            if (t == 'k') {
                for (int[] o : KO) { int d = at(r + o[0], f + o[1]); if (d >= 0) add(out, q, d, p, useFx); }
                if (emp) for (int[] o : KO) { int m = at(r + o[0], f + o[1]), d = at(r + 2 * o[0], f + 2 * o[1]); if (d >= 0 && B[m] == null) add(out, q, d, p, useFx); }
                if (p.t == 'k' && !p.moved && !(useFx && anyFx("C14")) && !attackedNow(B, q, opp(p.c))) {
                    for (char side : new char[]{'k', 'q'}) {
                        int rf = side == 'k' ? 7 : 0; Piece rk = B[at(r, rf)];
                        if (rk == null || rk.t != 'r' || rk.c != p.c || rk.moved) continue;
                        int st = side == 'k' ? 1 : -1; boolean ok = true;
                        for (int x = f + st; x != rf; x += st) if (B[at(r, x)] != null) ok = false;
                        if (ok && (attackedNow(B, at(r, f + st), opp(p.c)) || attackedNow(B, at(r, f + 2 * st), opp(p.c)))) ok = false;
                        if (ok) { Mv m = new Mv(q, at(r, f + 2 * st)); m.castle = side; out.add(m); }
                    }
                }
                return;
            }
            if (t == 'p') {
                int maxF = (p.moved ? 1 : 2) + (emp ? 1 : 0);
                for (int i = 1; i <= maxF; i++) {
                    int d = at(r + dir * i, f); if (d < 0 || B[d] != null) break;
                    Mv m = new Mv(q, d); m.promo = (d >> 3) == last; out.add(m);
                }
                for (int b : new int[]{-1, 1}) {
                    int d = at(r + dir, f + b); if (d < 0) continue;
                    if (B[d] != null) { if (B[d].c != p.c) add(out, q, d, p, useFx); }
                    else if (ep != null && ep[0] == d) {
                        Piece vp = B[ep[1]];
                        if (vp != null && vp.c != p.c && !(useFx && immune(vp))) { Mv m = new Mv(q, d); m.ep = ep[1]; out.add(m); }
                    }
                }
                return;
            }
            int[][] dirs = t == 'r' ? RD : t == 'b' ? BD : KO;
            for (int[] o : dirs) {
                int rr = r + o[0], ff = f + o[1], skip = ph ? 1 : 0;
                while (true) {
                    int d = at(rr, ff); if (d < 0) break;
                    if (B[d] == null) add(out, q, d, p, useFx);
                    else { if (B[d].c != p.c) add(out, q, d, p, useFx); if (skip > 0) skip--; else break; }
                    rr += o[0]; ff += o[1];
                }
            }
        }

        boolean leavesCheck(Mv m, char c) {
            Piece[] n = B.clone(); Piece p = n[m.from];
            n[m.to] = p; n[m.from] = null; if (m.ep >= 0) n[m.ep] = null;
            int k = p.t == 'k' ? m.to : kingSq(n, c);
            return k >= 0 && attackedNow(n, k, opp(c));
        }

        // the moves allowed right now: normally every legal move, or only the Empower bonus step
        List<Mv> legalNow(char c) { return bonus != null ? bonusMoves(c) : gen(c, true); }

        // Empower's bonus step: one square in any direction (pawns: one step forward, or a forward capture)
        List<Mv> bonusMoves(char c) {
            List<Mv> out = new ArrayList<>();
            if (anchored(c)) return out;
            int q = -1;
            for (int i = 0; i < 64; i++) if (B[i] != null && B[i].id.equals(bonus)) q = i;
            if (q < 0) return out;
            Piece p = B[q]; int r = q >> 3, f = q & 7;
            if (p.t == 'p') {
                if (frozen(c)) return out;
                int dir = p.c == 'w' ? -1 : 1, d = at(r + dir, f);
                if (d >= 0 && B[d] == null) { Mv m = new Mv(q, d); m.promo = (d >> 3) == (p.c == 'w' ? 0 : 7); out.add(m); }
                for (int b : new int[]{-1, 1}) { int x = at(r + dir, f + b); if (x >= 0 && B[x] != null && B[x].c != p.c) add(out, q, x, p, true); }
            } else for (int[] o : KO) { int d = at(r + o[0], f + o[1]); if (d >= 0) add(out, q, d, p, true); }
            out.removeIf(m -> leavesCheck(m, c));
            return out;
        }

        // where the piece on q could move if `card` were in effect on it (null = as it stands)
        List<Integer> destWith(String card, int q, char me) {
            List<Integer> out = new ArrayList<>();
            Piece p = B[q];
            if (p == null || anchored(me)) return out;
            Fx tmp = card == null ? null : new Fx(card, me, "turn", p.id, 0);
            if (tmp != null) fx.add(tmp);
            List<Mv> ms = new ArrayList<>();
            pieceMoves(q, p, true, ms);
            if (tmp != null) fx.remove(tmp);
            for (Mv m : ms) if (!leavesCheck(m, me)) out.add(m.to);
            return out;
        }
        // a movement card is only worth playing on a piece it actually helps
        boolean helps(String card, int q, char me) {
            List<Integer> with = destWith(card, q, me);
            if (card.equals("C03")) return !with.isEmpty();
            if (card.equals("C07")) { with.removeAll(destWith(null, q, me)); }
            return !with.isEmpty();
        }

        List<Mv> gen(char c, boolean useFx) {
            List<Mv> out = new ArrayList<>();
            if (useFx && anchored(c)) return out;
            for (int q = 0; q < 64; q++) if (B[q] != null && B[q].c == c) pieceMoves(q, B[q], useFx, out);
            out.removeIf(m -> leavesCheck(m, c));
            return out;
        }

        // would `victim` be in check on this board?
        boolean checkOn(Piece[] n, char victim) { int k = kingSq(n, victim); return k >= 0 && attackedNow(n, k, opp(victim)); }

        // Checkmate Rule: a piece cannot give check with a move a card has made impossible.
        // Pieces frozen by Temporal Anchor threaten nothing; pawns frozen by Frozen Tide threaten nothing.
        boolean attackedNow(Piece[] n, int sq, char by) {
            if (anchored(by)) return false;
            return attacked(n, sq, by, !frozen(by));
        }

        // ----- deck -----
        String pull() {
            if (deck.isEmpty()) {
                if (discard.isEmpty()) return null;
                deck = new ArrayList<>(discard); discard.clear(); Collections.shuffle(deck);
                log("Discard pile shuffled back into the deck", ' ');
            }
            return deck.remove(deck.size() - 1);
        }
        int drawTo(char c, int n) { int k = 0; for (int i = 0; i < n; i++) { String x = pull(); if (x != null) { hands.get(ix(c)).add(x); k++; } } return k; }

        // ----- snapshots -----
        Piece[] copyBoard() { Piece[] n = new Piece[64]; for (int i = 0; i < 64; i++) n[i] = B[i] == null ? null : B[i].copy(); return n; }
        List<List<Character>> copyCap() { return listOf(new ArrayList<>(cap.get(0)), new ArrayList<>(cap.get(1))); }
        Snap copySnap(Snap o) {
            if (o == null) return null;
            Snap s = new Snap();
            s.board = new Piece[64]; for (int i = 0; i < 64; i++) s.board[i] = o.board[i] == null ? null : o.board[i].copy();
            s.fx = new ArrayList<>(); for (Fx e : o.fx) s.fx.add(e.copy());
            s.ep = o.ep == null ? null : o.ep.clone(); s.cap = listOf(new ArrayList<>(o.cap.get(0)), new ArrayList<>(o.cap.get(1)));
            s.phase = o.phase; s.extra = o.extra; s.skipDraw = o.skipDraw.clone(); s.capThis = o.capThis.clone();
            s.lastBy = o.lastBy.clone(); s.lastMv = o.lastMv == null ? null : o.lastMv.clone();
            return s;
        }

        // independent copy used by the bots to try things out
        Game copy() {
            Game n = new Game(false);
            n.B = copyBoard(); n.turn = turn; n.ply = ply; n.clones = clones; n.phase = phase; n.over = over;
            for (int i = 0; i < 2; i++) n.hands.get(i).addAll(hands.get(i));
            n.deck = new ArrayList<>(deck); n.discard = new ArrayList<>(discard);
            for (Fx e : fx) n.fx.add(e.copy());
            n.ep = ep == null ? null : ep.clone(); n.lastMv = lastMv == null ? null : lastMv.clone(); n.lastBy = lastBy.clone();
            n.cap = copyCap(); n.capThis = capThis.clone(); n.skipDraw = skipDraw.clone();
            n.card = card; n.react = react; n.extra = extra; n.discarding = discarding; n.moved = moved; n.bonus = bonus;
            n.undo = copySnap(undo); n.cardSnap = copySnap(cardSnap);
            n.winOpen = winOpen; n.winThen = winThen; n.winId = winId; n.sim = true;
            return n;
        }

        Snap snap() {
            Snap s = new Snap();
            s.board = copyBoard(); s.fx = new ArrayList<>(); for (Fx e : fx) s.fx.add(e.copy());
            s.ep = ep == null ? null : ep.clone(); s.cap = copyCap(); s.phase = phase; s.extra = extra;
            s.skipDraw = skipDraw.clone(); s.capThis = capThis.clone(); s.lastBy = lastBy.clone(); s.lastMv = lastMv == null ? null : lastMv.clone();
            return s;
        }

        // ----- making a move -----
        void doMove(Mv m, boolean keepUndo) {
            Piece p = B[m.from]; char c = p.c;
            if (keepUndo) undo = snap();
            cardSnap = null;
            int cq = m.ep >= 0 ? m.ep : m.to; Piece taken = B[cq];
            B[cq] = null; B[m.from] = null; B[m.to] = p;
            if (m.castle != 0) {
                int r = m.from >> 3, rf = m.castle == 'k' ? 7 : 0, rt = m.castle == 'k' ? 5 : 3;
                Piece rk = B[at(r, rf)]; B[at(r, rt)] = rk; B[at(r, rf)] = null; rk.moved = true;
            }
            char was = p.t; p.moved = true; if (m.promo) p.t = 'q';
            ep = null;
            if (was == 'p' && !m.promo && Math.abs((m.to >> 3) - (m.from >> 3)) == 2 && (m.to & 7) == (m.from & 7)) ep = new int[]{(m.from + m.to) / 2, m.to};
            String msg = m.castle != 0 ? cn(c) + " castles " + (m.castle == 'k' ? "kingside" : "queenside")
                    : cn(c) + " " + NAMES.get(was) + (p.clone ? " (clone)" : "") + " " + sqn(m.from) + ARROW + sqn(m.to);
            if (taken != null) {
                msg += ", takes " + NAMES.get(taken.t) + (taken.clone ? " (clone)" : "");
                cap.get(ix(taken.c)).add(taken.t); capThis[ix(taken.c)] = true; removeFxOn(taken.id);
            }
            if (m.promo) msg += ", promotes to Queen";
            log(msg, c);
            if (taken != null) {
                Fx sh = null; for (Fx e : fx) if (e.card.equals("C04") && e.owner == taken.c) { sh = e; break; }
                if (sh != null && p.t != 'k' && B[m.to] == p) {
                    B[m.to] = null; cap.get(ix(c)).add(p.t); fx.remove(sh); removeFxOn(p.id);
                    log("Sacrificial Shield: the attacking " + NAMES.get(p.t) + " is destroyed", taken.c);
                }
                if (taken.t == 'n' && !taken.clone && fxOwnedBy("C15", taken.c)) {
                    int k = drawTo(taken.c, 2); log("Knight's Debt: " + cn(taken.c) + " draws " + k + " card" + (k == 1 ? "" : "s"), taken.c);
                }
            }
            if (p.clone && B[m.to] == p) { B[m.to] = null; removeFxOn(p.id); log("The shadow clone fades after moving", c); }
            lastBy[ix(c)] = new Last(m.from, m.to, p.id, ply); lastMv = new int[]{m.from, m.to};
            if (inCheck(opp(c))) log(cn(opp(c)) + " is in check", opp(c));
        }

        Mv vecMove(char me, int q, Last lb, int sign) {
            if (lb == null || lb.ply != ply) return null;
            int dr = (lb.to >> 3) - (lb.from >> 3), df = (lb.to & 7) - (lb.from & 7);
            int d = at((q >> 3) + sign * dr, (q & 7) + df);
            if (d < 0) return null;
            for (Mv m : gen(me, true)) if (m.from == q && m.to == d) return m;
            return null;
        }
        Mv mirrorMove(char me, int q) {
            Mv m = vecMove(me, q, lastBy[ix(opp(me))], -1);
            if (m == null) return null;
            Piece[] n = B.clone(); n[m.to] = n[m.from]; n[m.from] = null; if (m.ep >= 0) n[m.ep] = null;
            return checkOn(n, opp(me)) ? null : m;   // a reaction may not leave the opponent in check on their own turn
        }
        Mv echoMove(char me) {
            Last lb = lastBy[ix(me)]; if (lb == null) return null;
            for (int q = 0; q < 64; q++) if (B[q] != null && B[q].id.equals(lb.id)) return vecMove(me, q, lb, 1);
            return null;
        }

        // ----- cards -----
        boolean own(char me, int q) { return B[q] != null && B[q].c == me; }
        boolean typ(int q, String ts) { return B[q] != null && ts.indexOf(B[q].t) >= 0; }
        String pieceAt(int q) { return NAMES.get(B[q].t) + " on " + sqn(q); }
        boolean swapSafe(char me, int a, int b) { Piece[] n = B.clone(); Piece t = n[a]; n[a] = n[b]; n[b] = t; return !attackedNow(n, kingSq(n, me), opp(me)); }

        boolean targetOk(String id, int step, char me, int q, List<Integer> pk) {
            switch (id) {
                case "C01": return own(me, q) && helps("C01", q, me);
                case "C03": return own(me, q) && helps("C03", q, me);
                case "C06": return own(me, q) && typ(q, "p") && helps("C06", q, me);
                case "C20": return own(me, q) && typ(q, "p");
                case "C07": return own(me, q) && typ(q, "brq") && helps("C07", q, me);
                case "C09": return own(me, q) && mirrorMove(me, q) != null;
                case "C11": return own(me, q) && !typ(q, "k");
                case "C12": return own(me, q) && (step == 0 || (q != pk.get(0) && swapSafe(me, pk.get(0), q)));
                case "C17":
                    if (step == 0) return own(me, q) && !typ(q, "k");
                    int a = pk.get(0);
                    return B[q] == null && Math.max(Math.abs((q >> 3) - (a >> 3)), Math.abs((q & 7) - (a & 7))) == 1
                            && !(B[a].t == 'p' && ((q >> 3) == 0 || (q >> 3) == 7));
                case "C19": {
                    if (B[q] == null || B[q].c == me || B[q].t == 'k' || immune(B[q])) return false;
                    Piece[] n = B.clone(); n[q] = null;
                    return !checkOn(n, opp(me));   // may not expose the opponent's king during their turn
                }
                default: return false;
            }
        }
        List<Integer> cands(String id, int step, char me, List<Integer> pk) {
            List<Integer> out = new ArrayList<>();
            boolean twoStep = step == 0 && CARDS.get(id).prompts().length > 1;
            for (int q = 0; q < 64; q++)
                if (targetOk(id, step, me, q, pk) && (!twoStep || !cands(id, 1, me, listOf(q)).isEmpty())) out.add(q);
            return out;
        }

        String cond(String id, char me) {
            switch (id) {
                case "C02":
                    if (!moved || undo == null) return "Your opponent has not moved yet";
                    return checkOn(undo.board, turn) ? "That move got out of check, so it can't be rewound" : "";
                case "C04": case "C16": return moved ? "Play this before your opponent moves" : "";
                case "C08": return cardSnap != null ? "" : "Your opponent has no card to counter right now";
                case "C09": { Last lb = lastBy[ix(turn)]; return lb != null && lb.ply == ply ? "" : "Your opponent has not moved yet"; }
                case "C13": return echoMove(me) != null ? "" : "Your last move cannot be repeated";
                case "C15": return fxOwnedBy("C15", me) ? "Already in play for you" : "";
                case "C18": return fx.isEmpty() ? "There are no effects to dispel" : "";
                case "C19": return capThis[ix(me)] ? "" : "None of your pieces has been captured this turn";
                default: return "";
            }
        }

        String why(char me, String id) {
            CardDef C = CARDS.get(id);
            if (over != null) return "The game is over";
            boolean active = me == turn;
            if (discarding) return active ? "Choose cards to discard" : "Waiting for your opponent to discard";
            if (C.timing().equals("opp")) {
                if (active) return "Play on your opponent's turn";
                if (react) return "Reaction already used this turn";
            } else {
                if (!active) return "Play on your own turn";
                if (winOpen) return "Waiting for your opponent to respond";
                if (card) return "One card per turn - already played";
                if (C.moment().equals("after")) { if (!phase.equals("after")) return "Play after your move"; }
                else if (!phase.equals("before")) return phase.equals("draw") ? "Draw or skip the draw first" : "Play before your move";
            }
            if (BOARD_CHANGING.contains(id) && anyFx("C16")) return "Temporal Anchor holds the board";
            String w = cond(id, me);
            if (!w.isEmpty()) return w;
            if (C.prompts().length > 0 && cands(id, 0, me, listOf()).isEmpty()) return "No valid target";
            // in check, an instead-of-move card must be what gets the king out
            if (!trial && me == turn && C.moment().equals("instead") && inCheck(me) && !escapesCheck(me, id)) return "You are in check, and this card would not get you out";
            return "";
        }

        String apply(String id, char me, List<Integer> t) {
            switch (id) {
                case "C01": fx.add(new Fx(id, me, "turn", B[t.get(0)].id, 0)); return pieceAt(t.get(0)) + " moves as a knight";
                case "C02": {
                    Snap u = undo; B = u.board; ep = u.ep; cap = u.cap; lastBy = u.lastBy; lastMv = u.lastMv;
                    capThis = new boolean[2]; undo = null; return "the last move is undone";
                }
                case "C03": fx.add(new Fx(id, me, "turn", B[t.get(0)].id, 0)); return pieceAt(t.get(0)) + " is empowered";
                case "C04": fx.add(new Fx(id, me, "turn", null, 0)); return "the shield is raised";
                case "C05": extra = true; phase = "move"; skipDraw[ix(me)] = true; return "an extra move";
                case "C06": fx.add(new Fx(id, me, "turn", B[t.get(0)].id, 0)); return "the pawn on " + sqn(t.get(0)) + " moves as a queen";
                case "C07": fx.add(new Fx(id, me, "turn", B[t.get(0)].id, 0)); return pieceAt(t.get(0)) + " can phase";
                case "C08": {
                    Snap s = cardSnap; B = s.board; fx = s.fx; ep = s.ep; cap = s.cap; phase = s.phase; extra = s.extra;
                    skipDraw = s.skipDraw; lastBy = s.lastBy; lastMv = s.lastMv; capThis = s.capThis; cardSnap = null;
                    return "the opponent's card is cancelled";
                }
                case "C09": doMove(mirrorMove(me, t.get(0)), false); return "the move is mirrored";
                case "C10": fx.add(new Fx(id, me, "oppTurn", null, 0)); return cn(opp(me)) + "'s pawns are frozen";
                case "C11": fx.add(new Fx(id, me, "ownerStart", B[t.get(0)].id, 0)); return pieceAt(t.get(0)) + " is armoured";
                case "C12": {
                    int a = t.get(0), b = t.get(1); Piece x = B[a]; B[a] = B[b]; B[b] = x; B[a].moved = B[b].moved = true;
                    ep = null; lastMv = new int[]{a, b}; return sqn(a) + " and " + sqn(b) + " swap places";
                }
                case "C13": doMove(echoMove(me), true); return "the move echoes";
                case "C14": fx.add(new Fx(id, me, "turns", null, 3)); return "castling is blocked";
                case "C15": fx.add(new Fx(id, me, "perm", null, 0)); return "the debt is sworn";
                case "C16": fx.add(new Fx(id, me, "ownerStart", null, 0)); return "the board is anchored";
                case "C17": {
                    Piece o = B[t.get(0)]; Piece c = new Piece("x" + (++clones), o.t, me); c.moved = true; c.clone = true;
                    B[t.get(1)] = c; return "a clone appears on " + sqn(t.get(1));
                }
                case "C18": fx.clear(); return "every effect fades";
                case "C19": {
                    int q = t.get(0); Piece p = B[q]; String d = pieceAt(q); B[q] = null; cap.get(ix(p.c)).add(p.t); removeFxOn(p.id);
                    return d + " is destroyed";
                }
                case "C20": B[t.get(0)].t = 'q'; lastMv = new int[]{t.get(0), t.get(0)}; return "the pawn on " + sqn(t.get(0)) + " becomes a queen";
                default: return "";
            }
        }

        // ----- turn flow and reaction windows -----
        boolean reactorCanRespond() {
            char rc = opp(turn);
            for (String id : hands.get(ix(rc))) if (CARDS.get(id).timing().equals("opp") && why(rc, id).isEmpty()) return true;
            return false;
        }
        void openWindow(String reason, String then) {
            if (sim) { winOpen = false; if (then.equals("end")) finishEnd(); return; }
            if (over == null && !react && reactorCanRespond()) {
                winOpen = true; winId++; winWhy = reason; winThen = then;
                winEnds = System.currentTimeMillis() + Engine.REACT_SECONDS * 1000L;
            } else if (then.equals("end")) finishEnd();
        }
        void closeWindow() { winOpen = false; if ("end".equals(winThen)) finishEnd(); }

        void enterBefore() {
            phase = "before";
            mateCheck();
            if (over == null) openWindow("before " + cn(turn) + " moves", "continue");
        }

        // Checkmate: in check, no legal move, and no card left that could get the king out this turn.
        // Continuing effects (Frozen Tide, Temporal Anchor, Armor of Fate...) count, and may help mate.
        void mateCheck() {
            if (over != null || !(phase.equals("before") || phase.equals("move"))) return;
            char c = turn;
            if (!inCheck(c) || !legalNow(c).isEmpty()) return;
            if (!card && escapeCard(c) != null) return;
            over = "Checkmate - " + cn(opp(c)) + " wins";
            log(over, ' ');
        }

        boolean escapesCheck(char me, String id) {
            for (List<Integer> tg : targetCombos(id, me)) {
                Game x = copy(); x.trial = true;
                x.playCard(me, id, tg, true);
                if (!x.inCheck(me)) return true;
            }
            return false;
        }

        // every way of targeting a card
        List<List<Integer>> targetCombos(String id, char me) {
            List<List<Integer>> out = new ArrayList<>();
            int steps = CARDS.get(id).prompts().length;
            if (steps == 0) { out.add(new ArrayList<>()); return out; }
            for (int a : cands(id, 0, me, new ArrayList<>())) {
                if (steps == 1) out.add(listOf(a));
                else for (int b : cands(id, 1, me, listOf(a))) out.add(listOf(a, b));
            }
            return out;
        }

        // a card the player in check could play this turn to get out of check (or to make an escape move possible)
        Map<String, String> escapeCard(char c) {
            for (String id : new ArrayList<>(hands.get(ix(c)))) {
                CardDef C = CARDS.get(id);
                if (!C.timing().equals("you") || C.moment().equals("after") || !why(c, id).isEmpty()) continue;
                for (List<Integer> tg : targetCombos(id, c)) {
                    StringBuilder sb = new StringBuilder();
                    for (int x : tg) { if (sb.length() > 0) sb.append(','); sb.append(x); }
                    Map<String, String> p = sm("card", id, "targets", sb.toString());
                    Game x = copy();
                    if (x.act(c, "card", p) != null || x.over != null) continue;
                    if (!x.inCheck(c) || !x.legalNow(c).isEmpty()) return p;
                }
            }
            return null;
        }

        void begin() {
            char c = turn;
            fx.removeIf(e -> e.until.equals("ownerStart") && e.owner == c);
            card = react = extra = moved = false; bonus = null; capThis = new boolean[2]; undo = null; cardSnap = null; phase = "draw";
            boolean check = inCheck(c);
            if (!check && gen(c, false).isEmpty()) { over = "Stalemate - the game is drawn"; log(over, ' '); return; }
            if (check) log(cn(c) + " is in check", c);
            if (skipDraw[ix(c)]) { skipDraw[ix(c)] = false; log(cn(c) + " skips this draw (Double Time)", c); enterBefore(); }
        }

        void requestEnd() {
            if (hands.get(ix(turn)).size() > 5) { discarding = true; return; }
            openWindow("before " + cn(turn) + "'s turn ends", "end");
        }

        void finishEnd() {
            char c = turn;
            discarding = false;
            fx.removeIf(e -> {
                if (e.until.equals("turn")) return true;
                if (e.until.equals("oppTurn") && e.owner != c) return true;
                if (e.until.equals("turns")) { e.left--; return e.left <= 0; }
                return false;
            });
            log(cn(c) + " ends the turn", c);
            turn = opp(c); ply++; begin();
        }

        boolean trial = false;   // a copy used to test a card before it is really played

        void playCard(char me, String id, List<Integer> t, boolean active) {
            CardDef C = CARDS.get(id);
            Snap before = active ? snap() : null;
            hands.get(ix(me)).remove(id); discard.add(id);
            long n0 = logSeq;
            String d = apply(id, me, t);
            int at = (int) Math.min(logSeq - n0, log.size());
            logSeq++;
            log.add(at, new String[]{cn(me) + " plays " + C.name() + (d.isEmpty() ? "" : " - " + d), cs(me)});
            if (active) {
                cardSnap = before; card = true;
                if (C.moment().equals("instead")) phase = "after";
                mateCheck();
                if (over == null) openWindow("after " + cn(me) + "'s card", "continue");
            } else {
                react = true;
                if (winOpen) closeWindow();
                mateCheck();
            }
        }

        static int num(Map<String, String> p, String k) { return Integer.parseInt(p.getOrDefault(k, "-1")); }

        String act(char me, String type, Map<String, String> p) {
            if (over != null) return "The game is over - start a new game";
            boolean active = me == turn;
            switch (type) {
                case "letgo":
                    if (!winOpen || active) return "Nothing to respond to";
                    log(cn(me) + " lets it go", me); closeWindow(); return null;
                case "card": {
                    String id = p.getOrDefault("card", "");
                    if (!hands.get(ix(me)).contains(id)) return "That card is not in your hand";
                    CardDef C = CARDS.get(id);
                    String w = why(me, id); if (!w.isEmpty()) return w;
                    List<Integer> t = new ArrayList<>();
                    String raw = p.getOrDefault("targets", "");
                    if (!raw.isEmpty()) for (String s : raw.split(",")) t.add(Integer.parseInt(s.trim()));
                    if (t.size() != C.prompts().length) return "Choose " + C.prompts().length + " target(s)";
                    for (int i = 0; i < t.size(); i++) {
                        int q = t.get(i);
                        if (q < 0 || q > 63 || !targetOk(id, i, me, q, t.subList(0, i))) return "Not a valid target for " + C.name();
                    }
                    if (!trial) {
                        // try the card on a copy first, to apply the Checkmate Rule
                        Game x = copy(); x.trial = true;
                        x.playCard(me, id, t, active);
                        if (active && x.inCheck(me) && x.phase.equals("after")) return "That would leave your king in check";
                        if (DIRECT.contains(id) && x.inCheck(opp(me)) && x.legalNow(opp(me)).isEmpty()) {
                            // a card may not checkmate directly: it has no effect, still counts as played, and is replaced
                            hands.get(ix(me)).remove(id); discard.add(id);
                            int k = drawTo(me, 1);
                            log(cn(me) + " plays " + C.name() + " - it would give checkmate directly, so it has no effect" + (k > 0 ? "; " + cn(me) + " draws a new card" : ""), me);
                            if (active) card = true; else { react = true; if (winOpen) closeWindow(); }
                            mateCheck();
                            return null;
                        }
                    }
                    playCard(me, id, t, active);
                    return null;
                }
            }
            if (!active) return "It is not your turn";
            if (winOpen) return "Waiting for " + cn(opp(me)) + " to respond";
            switch (type) {
                case "draw": {
                    if (!phase.equals("draw")) return "You can only draw at the start of your turn";
                    String x = pull();
                    if (x != null) { hands.get(ix(me)).add(x); log(cn(me) + " draws a card", me); } else log("The deck is empty", ' ');
                    enterBefore(); return null;
                }
                case "skip":
                    if (!phase.equals("draw")) return "The draw is already over";
                    log(cn(me) + " skips the draw", me); enterBefore(); return null;
                case "move": {
                    if (discarding) return "Discard down to five cards first";
                    if (!phase.equals("before") && !phase.equals("move")) return phase.equals("draw") ? "Draw or skip the draw first" : "You have already moved";
                    int from = num(p, "from"), to = num(p, "to");
                    for (Mv m : legalNow(me)) if (m.from == from && m.to == to) {
                        boolean wasBonus = bonus != null;
                        doMove(m, true); moved = true; bonus = null;
                        Piece mp = B[to];
                        if (!wasBonus && mp != null && has("C03", mp.id)) {
                            fx.removeIf(e -> e.card.equals("C03") && mp.id.equals(e.target));
                            bonus = mp.id;
                            if (!bonusMoves(me).isEmpty()) { phase = "move"; return null; }
                            bonus = null;
                        }
                        phase = "after"; extra = false; return null;
                    }
                    return "That move is not allowed";
                }
                case "skipbonus":
                    if (bonus == null) return "There is no extra step to skip";
                    log(cn(me) + " skips the Empower step", me); bonus = null; phase = "after"; extra = false; return null;
                case "pass":
                    if (bonus != null) { bonus = null; phase = "after"; extra = false; return null; }
                    if ((!phase.equals("before") && !phase.equals("move")) || !gen(me, true).isEmpty()) return "You have a legal move";
                    if (inCheck(me)) return "You are in check: get out of it with a move or a card";
                    log(cn(me) + " has no legal move and passes", me); phase = "after"; extra = false; return null;
                case "end":
                    if (!phase.equals("after")) return "Make your move first";
                    if (discarding) return "Discard down to five cards first";
                    requestEnd(); return null;
                case "discard": {
                    if (!discarding) return "No need to discard";
                    String id = p.getOrDefault("card", "");
                    if (!hands.get(ix(me)).remove(id)) return "That card is not in your hand";
                    discard.add(id); log(cn(me) + " discards " + CARDS.get(id).name(), me);
                    if (hands.get(ix(me)).size() <= 5) { discarding = false; openWindow("before " + cn(me) + "'s turn ends", "end"); }
                    return null;
                }
                default: return "Unknown action";
            }
        }

        // ----- what a player is allowed to see -----
        Map<String, Object> view(char me, boolean seated) {
            Map<String, Object> v = new HashMap<>();
            List<Object> board = new ArrayList<>();
            for (int q = 0; q < 64; q++) {
                Piece p = B[q];
                if (p == null) { board.add(null); continue; }
                List<String> on = new ArrayList<>(); for (Fx e : fx) if (p.id.equals(e.target)) on.add(CARDS.get(e.card).name());
                board.add(om("t", cs(p.t), "c", cs(p.c), "clone", p.clone, "fx", on));
            }
            v.put("board", board);
            v.put("turn", cs(turn)); v.put("turnNo", (ply + 1) / 2); v.put("phase", phase);
            v.put("over", over); v.put("discarding", discarding); v.put("card", card); v.put("react", react); v.put("moved", moved);
            List<Integer> checks = new ArrayList<>(); for (char c : new char[]{'w', 'b'}) if (inCheck(c)) checks.add(kingSq(B, c));
            v.put("checks", checks);
            v.put("lastMv", lastMv);
            v.put("lost", om("w", cap.get(0), "b", cap.get(1)));
            v.put("deck", deck.size()); v.put("discard", discard.size());
            v.put("handCount", om("w", hands.get(0).size(), "b", hands.get(1).size()));
            List<Object> fxv = new ArrayList<>();
            for (Fx e : fx) {
                String on = "";
                if (e.target != null) for (int q = 0; q < 64; q++) if (B[q] != null && B[q].id.equals(e.target)) on = " on " + NAMES.get(B[q].t) + " " + sqn(q);
                String u;
                if (e.until.equals("turn")) u = "this turn";
                else if (e.until.equals("oppTurn")) u = "through the opponent's next turn";
                else if (e.until.equals("ownerStart")) u = "until " + cn(e.owner) + "'s next turn";
                else if (e.until.equals("turns")) u = e.left + " turn" + (e.left > 1 ? "s" : "") + " left";
                else u = "permanent";
                fxv.add(om("name", CARDS.get(e.card).name(), "detail", cn(e.owner) + on + " - " + u));
            }
            v.put("fx", fxv);
            List<Object> lg = new ArrayList<>(); for (String[] l : log) lg.add(om("t", l[0], "c", l[1]));
            v.put("log", lg);
            if (winOpen) v.put("window", om("why", winWhy, "reactor", cs(opp(turn)), "ms", Math.max(0, winEnds - System.currentTimeMillis())));
            boolean myMove = seated && me == turn && over == null && !winOpen && !discarding && (phase.equals("before") || phase.equals("move"));
            List<Object> mv = new ArrayList<>();
            if (myMove) for (Mv m : legalNow(me)) mv.add(new int[]{m.from, m.to});
            int bq = -1;
            if (bonus != null) for (int q = 0; q < 64; q++) if (B[q] != null && B[q].id.equals(bonus)) bq = q;
            v.put("bonusSq", bq);
            v.put("moves", mv);
            v.put("noMoves", myMove && mv.isEmpty());
            List<Object> hand = new ArrayList<>();
            if (seated) for (String id : hands.get(ix(me))) {
                CardDef C = CARDS.get(id);
                Map<String, Object> c = new HashMap<>();
                c.put("id", id); c.put("name", C.name()); c.put("text", C.text()); c.put("timing", C.timing());
                c.put("moment", C.moment()); c.put("dur", C.dur()); c.put("scope", C.scope());
                String w = why(me, id); c.put("why", w);
                List<Object> steps = new ArrayList<>();
                if (w.isEmpty()) for (int i = 0; i < C.prompts().length; i++) {
                    Map<String, Object> st = new HashMap<>(); st.put("p", C.prompts()[i]);
                    if (i == 0) st.put("cands", cands(id, 0, me, listOf()));
                    else { Map<String, Object> by = new HashMap<>(); for (int a : cands(id, 0, me, listOf())) by.put(String.valueOf(a), cands(id, 1, me, listOf(a))); st.put("by", by); }
                    steps.add(st);
                }
                c.put("steps", steps);
                hand.add(c);
            }
            v.put("hand", hand);
            return v;
        }
    }
}
