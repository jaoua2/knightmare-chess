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
        Map<String, Object> res = r.join(name.isEmpty() ? "Player" : name, p.get("token"), bot, mode.equals("hotseat"), clip(p.getOrDefault("name2", "")), p);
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
        for (Room r : list) if (!r.hidden) out.add(r.summary());
        return Json.of(Collections.singletonMap("rooms", out));
    }

    // every rune, for the deck builder
    public static String cards() {
        List<Object> out = new ArrayList<>();
        for (CardDef C : CARDS.values()) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("id", C.id()); c.put("name", C.name()); c.put("school", C.school()); c.put("rarity", C.rarity()); c.put("cost", cost(C.id()));
            c.put("timing", C.timing()); c.put("moment", C.moment()); c.put("dur", C.dur()); c.put("text", C.text()); c.put("emp", C.emp());
            out.add(c);
        }
        return Json.of(om("cards", out, "schools", SCHOOLS, "opposite", OPPOSITE, "rules", om("size", DECK_SIZE, "points", DECK_POINTS, "ancients", DECK_ANCIENTS)));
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
                    case "/api/cards": reply(out, 200, json, cards().getBytes(StandardCharsets.UTF_8)); break;
                    case "/api/adventure": reply(out, 200, json, Adventure.list().getBytes(StandardCharsets.UTF_8)); break;
                    case "/api/kingdom": reply(out, 200, json, Kingdom.list().getBytes(StandardCharsets.UTF_8)); break;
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
        final String[] title = new String[2], skin = new String[2];   // bragging rights earned in the Kingdom, shown to the opponent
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
            m.put("mode", mode); m.put("attune", attuneOn);
            return m;
        }

        boolean hotseat = false;
        // Adventure: a puzzle table, or a boss battle; neither is listed with the other tables
        Adventure.Puzzle pz = null; String pzState = null; boolean hidden = false; List<String> bossPool = null;
        Adventure.Puzzle battleSpec = null; String battleArmy = ""; List<String> battleRunes = new ArrayList<>(); String battleDiff = null;

        // table rules, set by whoever opens the table
        String mode = "common"; boolean attuneOn = false;
        Draft draft = null;   // Alliance and War tables: the players draft whole schools before the game
        static boolean drafted(String m) { return m.equals("alliance2") || m.equals("alliance3") || m.equals("alliance4") || m.equals("war"); }

        // the draft: whole schools are banned and picked in a fixed order; each school brings its five runes
        static final class Draft {
            final List<String[]> steps = new ArrayList<>();   // {seat "w"/"b", "ban"/"pick"}
            int i = 0; final boolean war;
            final List<String> bans = new ArrayList<>(), w = new ArrayList<>(), b = new ArrayList<>();
            Draft(String mode) {
                war = mode.equals("war");
                String plan;
                switch (mode) {
                    // Alliance 2v2: White bans; Black bans and picks; White picks; Black bans; White picks and bans; Black picks
                    case "alliance2": plan = "wB bB bP wP bB wP wB bP"; break;
                    case "alliance3": plan = "wB bB bP wP bB wP wB bP wP bP"; break;
                    case "alliance4": plan = "wB bB bP wP wP bP bP wP wP bP"; break;
                    // War: all twelve schools. Every pick sends its opposite school to the other player: White 1, Black 2, White 2, Black 1
                    default: plan = "wP bP bP wP wP bP"; break;
                }
                for (String t : plan.split(" ")) steps.add(new String[]{t.substring(0, 1), t.charAt(1) == 'B' ? "ban" : "pick"});
            }
            boolean done() { return i >= steps.size(); }
            boolean taken(String sc) { return bans.contains(sc) || w.contains(sc) || b.contains(sc); }
            // Alliance: a team can't hold two opposite schools. A ban or pick is only allowed if the rest of the draft can still
            // be finished that way (if nothing is, anything free goes)
            boolean allowed(char who, String sc) {
                if (taken(sc)) return false;
                if (war || done()) return true;
                if (fits(who, sc)) return true;
                for (String x : SCHOOLS.keySet()) if (!taken(x) && fits(who, x)) return false;
                return true;
            }
            boolean fits(char who, String sc) {
                boolean pick = steps.get(i)[1].equals("pick");
                Set<String> nb = new HashSet<>(bans), nw = new HashSet<>(w), nbb = new HashSet<>(b);
                if (pick && (who == 'w' ? nw : nbb).contains(OPPOSITE.get(sc))) return false;
                if (!pick) nb.add(sc); else (who == 'w' ? nw : nbb).add(sc);
                int pw = 0, pb = 0, bn = 0;
                for (int k = i + 1; k < steps.size(); k++) { String[] st = steps.get(k); if (st[1].equals("ban")) bn++; else if (st[0].equals("w")) pw++; else pb++; }
                // count what is left: pairs with both schools free, and single free schools and who may take them
                int f2 = 0, both = 0, onlyW = 0, onlyB = 0, free = 0; Set<String> seen = new HashSet<>();
                for (String x : SCHOOLS.keySet()) {
                    if (seen.contains(x)) continue; String o = OPPOSITE.get(x); seen.add(x); seen.add(o);
                    boolean fx = !nb.contains(x) && !nw.contains(x) && !nbb.contains(x), fo = !nb.contains(o) && !nw.contains(o) && !nbb.contains(o);
                    if (fx && fo) { f2++; free += 2; continue; }
                    if (!fx && !fo) continue;
                    String held = fx ? o : x; free++;
                    if (nw.contains(held)) onlyB++; else if (nbb.contains(held)) onlyW++; else both++;
                }
                if (pw + pb + bn > free) return false;
                int needW = Math.max(0, pw - onlyW - f2), needB = Math.max(0, pb - onlyB - f2);
                return needW + needB <= both;
            }
            String apply(char who, String sc) {
                if (done()) return "The draft is over";
                String[] st = steps.get(i);
                if (st[0].charAt(0) != who) return "Wait for your opponent's choice";
                if (sc == null || !SCHOOLS.containsKey(sc)) return "Choose a school";
                if (taken(sc)) return "That school is already taken";
                if (!allowed(who, sc)) return st[1].equals("pick") && (who == 'w' ? w : b).contains(OPPOSITE.get(sc)) ? "Your team can't hold both " + SCHOOLS.get(sc) + " and its opposite, " + SCHOOLS.get(OPPOSITE.get(sc)) : "That would leave a team forced to take two opposite schools later. Choose another";
                if (st[1].equals("ban")) bans.add(sc); else (who == 'w' ? w : b).add(sc);
                if (war) { String o = OPPOSITE.get(sc); if (!taken(o)) (who == 'w' ? b : w).add(o); }   // its opposite goes to the other player
                i++;
                return null;
            }
            List<String> deck(char who) {
                List<String> d = new ArrayList<>();
                for (String sc : who == 'w' ? w : b) for (CardDef C : CARDS.values()) if (C.school().equals(sc)) d.add(C.id());
                return d;
            }
            Map<String, Object> view() {
                List<Object> st = new ArrayList<>();
                for (String[] x : steps) st.add(om("who", x[0], "act", x[1]));
                List<String> ok = new ArrayList<>();
                if (!done()) for (String x : SCHOOLS.keySet()) if (allowed(steps.get(i)[0].charAt(0), x)) ok.add(x);
                return om("steps", st, "i", i, "bans", bans, "w", w, "b", b, "war", war, "done", done(), "ok", ok);
            }
        }
        // the bot drafts: a preference order, shuffled a little on the easier levels
        void botDraft() {
            while (draft != null && !draft.done() && bot != null && draft.steps.get(draft.i)[0].equals("b")) {
                List<String> pref = new ArrayList<>(Arrays.asList("de", "ti", "vo", "dm", "bi", "pr", "nc", "sp", "bl", "tr", "si", "fo"));
                for (String x : SCHOOLS.keySet()) if (!pref.contains(x)) pref.add(x);
                if (!"hard".equals(bot)) { Collections.shuffle(pref); }
                String pick = null; for (String x : pref) if (draft.allowed('b', x)) { pick = x; break; }
                if (pick == null) for (String x : pref) if (!draft.taken(x)) { pick = x; break; }
                if (pick == null || draft.apply('b', pick) != null) break;
                g.log(name[1] + (draft.steps.get(draft.i - 1)[1].equals("ban") ? " bans " : " picks ") + SCHOOLS.get(pick) + (draft.war ? " (" + SCHOOLS.get(OPPOSITE.get(pick)) + " goes to " + name[0] + ")" : ""), 'b');
            }
            if (draft != null && draft.done()) beginDrafted();
        }
        void beginDrafted() {
            Draft d = draft;
            g = new Game(d.deck('w'), d.deck('b'), null, null);
            g.log("The draft is over. " + name[0] + ": " + names(d.w) + ". " + name[1] + ": " + names(d.b) + (d.bans.isEmpty() ? "." : ". Banned: " + names(d.bans) + "."), ' ');
            g.log(name[0] + " (White) against " + name[1] + " (Black)", ' ');
        }
        static String names(List<String> sc) { List<String> n = new ArrayList<>(); for (String x : sc) n.add(SCHOOLS.get(x)); return String.join(", ", n); }
        final List<List<String>> seatDeck = new ArrayList<>(Arrays.asList(null, null));
        final String[] seatSchool = new String[2];

        synchronized Map<String, Object> join(String nm, String token, String botLevel, boolean pass, String nm2, Map<String, String> p) {
            lastActive = System.currentTimeMillis();
            String ttl = clip(p.getOrDefault("title", "")), sk = "radiance".equals(p.get("skin")) ? "radiance" : null;
            if (hotseat && token != null && token.equals(tok[0])) return om("token", tok[0], "seat", "hotseat");
            for (int i = 0; i < 2; i++)
                if (token != null && token.equals(tok[i])) { name[i] = nm; title[i] = ttl.isEmpty() ? null : ttl; skin[i] = sk; return om("token", tok[i], "seat", Game.cs(Game.col(i))); }
            boolean fresh = tok[0] == null && tok[1] == null;
            if (fresh && p.get("puzzle") != null) {
                pz = Adventure.ALL.get(p.get("puzzle"));
                if (pz == null) pz = Kingdom.LESSONS.get(p.get("puzzle"));
                if (pz == null) pz = Adventure.PRACTICE.get(p.get("puzzle"));
                if (pz == null) return om("error", "No such puzzle");
                hidden = true; bot = "puzzle"; mode = "puzzle";
                tok[0] = UUID.randomUUID().toString(); name[0] = nm;
                tok[1] = "bot-" + UUID.randomUUID(); name[1] = "Puzzle";
                startGame(); maybeBot();
                return om("token", tok[0], "seat", "w");
            }
            if (fresh && p.get("battle") != null) {
                battleSpec = Kingdom.BATTLES.get(p.get("battle"));
                if (battleSpec == null) return om("error", "No such battle");
                battleArmy = p.getOrDefault("army", "");
                battleRunes = parseDeck(p.getOrDefault("runes", "")); battleDiff = p.get("diff");
                hidden = true; bot = Kingdom.level(battleSpec, p.get("diff")); mode = "battle";
                tok[0] = UUID.randomUUID().toString(); name[0] = nm;
                tok[1] = "bot-" + UUID.randomUUID(); name[1] = battleSpec.title;
                startGame(); maybeBot();
                return om("token", tok[0], "seat", "w");
            }
            if (fresh && p.get("boss") != null) {
                List<String> pool = parseDeck(p.getOrDefault("pool", ""));
                if (pool.size() < 5 || new HashSet<>(pool).size() != pool.size() || !CARDS.keySet().containsAll(pool)) return om("error", "Not enough runes for a boss battle");
                bossPool = pool; hidden = true; mode = "boss"; attuneOn = false;
            } else if (fresh) { String m = p.getOrDefault("mode", ""); mode = "decks".equals(m) ? "decks" : drafted(m) ? m : "common"; attuneOn = !drafted(mode) && "on".equals(p.get("attune")); }
            int free = tok[0] == null ? 0 : tok[1] == null ? 1 : -1;
            if (free < 0) return om("token", "spectator-" + UUID.randomUUID(), "seat", "spectator");
            String err = loadout(free, p.get("deck"), p.get("school"));
            if (err != null) return om("error", err);
            if (pass && fresh) {
                // pass and play: one device holds both seats
                err = loadout(1, p.getOrDefault("deck2", p.get("deck")), p.getOrDefault("school2", p.get("school")));
                if (err != null) return om("error", "Second player: " + err);
                hotseat = true; tok[0] = tok[1] = UUID.randomUUID().toString();
                name[0] = nm; name[1] = nm2.isEmpty() ? "Player 2" : nm2;
                startGame();
                g.log(name[0] + " (White) and " + name[1] + " (Black) share this device", ' ');
                return om("token", tok[0], "seat", "hotseat");
            }
            if (botLevel != null && fresh) {
                bot = botLevel; tok[1] = "bot-" + UUID.randomUUID();
                name[1] = Character.toUpperCase(botLevel.charAt(0)) + botLevel.substring(1) + " bot";
                seatDeck.set(1, mode.equals("decks") ? randomDeck() : mode.equals("boss") ? bossPool : null);
                seatSchool[1] = attuneOn ? favouriteSchool(seatDeck.get(1)) : null;
            }
            tok[free] = UUID.randomUUID().toString(); name[free] = nm; title[free] = ttl.isEmpty() ? null : ttl; skin[free] = sk;
            if (tok[0] != null && tok[1] != null) startGame();
            else g.log(nm + " sits down as " + Game.cn(Game.col(free)), Game.col(free));
            return om("token", tok[free], "seat", Game.cs(Game.col(free)));
        }

        String loadout(int i, String deck, String school) {
            if (mode.equals("boss")) { seatDeck.set(i, bossPool); seatSchool[i] = null; return null; }
            if (drafted(mode)) { seatDeck.set(i, null); seatSchool[i] = null; return null; }
            if (mode.equals("decks")) {
                List<String> d = parseDeck(deck); String e = checkDeck(d);
                if (e != null) return "This table uses personal decks: " + e + ".";
                seatDeck.set(i, d);
            } else seatDeck.set(i, null);
            if (attuneOn) {
                if (school == null || !SCHOOLS.containsKey(school)) return "This table uses Attunement: choose a school to attune to.";
                seatSchool[i] = school;
            } else seatSchool[i] = null;
            return null;
        }

        void startGame() {
            if (battleSpec != null) pz = Kingdom.muster(battleSpec, battleArmy, battleRunes, battleDiff);
            if (pz != null) { g = pz.battle ? Kingdom.start(pz) : Adventure.build(pz); pzState = null; scheduledWin = -1; return; }
            if (drafted(mode)) {
                draft = new Draft(mode); g = new Game();
                g.log((mode.equals("war") ? "War" : "Alliance") + ": draft your schools. " + name[0] + " goes first.", ' ');
                botDraft(); scheduledWin = -1; return;
            }
            g = new Game(seatDeck.get(0), seatDeck.get(1), seatSchool[0], seatSchool[1]);
            g.log(name[0] + " (White) against " + name[1] + " (Black)", ' ');
            scheduledWin = -1;
        }

        int seat(String t) {
            if (hotseat && t.equals(tok[0])) return Game.ix(g.pickCards != null ? g.pickBy : g.winOpen ? Game.opp(g.turn) : g.escaping != 0 ? g.escaping : g.turn); // whoever must act now
            return t.equals(tok[0]) ? 0 : t.equals(tok[1]) ? 1 : -1;
        }

        synchronized String act(String token, Map<String, String> p) {
            int s = seat(token);
            if (s < 0) return "You are watching this game";
            String type = p.getOrDefault("type", "");
            lastActive = System.currentTimeMillis();
            if (type.equals("new")) {
                if (tok[0] != null && tok[1] != null) startGame(); else g = new Game();
                if (pz == null) g.log(name[s] + " started a new game", Game.col(s));
                scheduledWin = -1; maybeBot(); return null;
            }
            if (tok[0] == null || tok[1] == null) return "Waiting for a second player to join";
            if (draft != null && !draft.done()) {
                if (!type.equals("draft")) return "Draft your schools first";
                char who = hotseat ? draft.steps.get(draft.i)[0].charAt(0) : Game.col(s);
                String e = draft.apply(who, p.get("school"));
                if (e == null) { String[] st = draft.steps.get(draft.i - 1); g.log(name[Game.ix(who)] + (st[1].equals("ban") ? " bans " : " picks ") + SCHOOLS.get(p.get("school")) + (draft.war ? " (" + SCHOOLS.get(OPPOSITE.get(p.get("school"))) + " goes to " + name[1 - Game.ix(who)] + ")" : ""), who); botDraft(); }
                return e;
            }
            String err;
            try { err = g.act(Game.col(s), type, p); }
            catch (RuntimeException e) { err = "Invalid request"; System.err.println("Rejected action: " + e); }
            puzzleTick();
            armWindow();
            maybeBot();
            return err;
        }

        // start the response timer when a reaction window opens
        // puzzles: draw for the player automatically, and decide when the puzzle is solved or failed
        void puzzleTick() {
            if (pz == null || pzState != null) return;
            // in a Kingdom battle drawing is your own choice, unless the deck is empty or the last turn has been survived
            boolean ask = pz.battle && !g.deckOf('w').isEmpty() && !(pz.turns > 0 && g.pzTurns > pz.turns);
            for (int i = 0; i < 4 && !ask && g.over == null && g.turn == 'w' && g.phase.equals("draw") && !g.winOpen && g.pickCards == null; i++) g.act('w', "draw", sm());
            String st = Adventure.status(g, pz);
            if (st == null) return;
            pzState = st;
            String msg = pz.battle ? (st.equals("won") ? "Victory!" : "Defeat.") : st.equals("won") ? "Puzzle solved!" : "Not this time. Try again.";
            if (g.over == null) g.over = msg;
            g.log(msg, ' ');
        }

        void armWindow() {
            if (pz != null) return;   // no clock in puzzles: take your time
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
            if (bot == null || botBusy || tok[0] == null || g.over != null || (draft != null && !draft.done())) return;
            boolean need = g.pickCards != null ? g.pickBy == 'b' : g.winOpen ? Game.opp(g.turn) == 'b' : g.escaping != 0 ? g.escaping == 'b' : g.turn == 'b';
            if (!need) return;
            botBusy = true;
            TIMER.schedule(() -> {
                synchronized (Room.this) {
                    botBusy = false;
                    try { if (pz != null && !pz.battle) Adventure.defend(g, pz); else Bot.step(g, 'b', bot); puzzleTick(); }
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
            Map<String, Object> titles = new HashMap<>(), skins = new HashMap<>();
            for (int i = 0; i < 2; i++) { titles.put(Game.cs(Game.col(i)), title[i]); skins.put(Game.cs(Game.col(i)), skin[i]); }
            v.put("titles", titles); v.put("skins", skins);
            v.put("online", on);
            v.put("waiting", tok[0] == null || tok[1] == null);
            v.put("reactSeconds", REACT_SECONDS);
            v.put("bot", bot);
            v.put("hotseat", hotseat);
            v.put("mode", mode); v.put("attuneOn", attuneOn);
            if (draft != null && !draft.done()) v.put("draft", draft.view());
            if (pz != null) {
                Map<String, Object> z = new LinkedHashMap<>(pz.info()); z.put("state", pzState); z.put("turn", Math.max(1, g.pzTurns));
                if (pz.battle) { z.put("lost", Kingdom.lost(g, pz)); z.put("level", bot); }
                v.put("puzzle", z);
            }
            return v;
        }
    }

    // ---------------- Adventure: one puzzle per rune, school by school ----------------
    static class Adventure {
        // the order the schools are discovered in, from simple to tricky
        static final List<String> PATH = listOf("de", "pr", "sp", "tr", "bi", "ti", "bl", "fo", "si", "vo", "dm", "nc");
        static final Map<String, Puzzle> ALL = new LinkedHashMap<>();
        // the bot each school's boss battle is played against
        static String bossLevel(String school) { int i = PATH.indexOf(school); return i < 3 ? "easy" : i < 7 ? "medium" : "hard"; }

        static class Puzzle {
            String rune, title, goal = "mate", board = "", intro = "", hint = "", attune = null, goalText = null;
            int turns = 1;
            List<String> hand = new ArrayList<>(), oppHand = new ArrayList<>(), deck = new ArrayList<>(), oppDeck = new ArrayList<>(), script = new ArrayList<>(), discard = new ArrayList<>();
            boolean battle = false, dummy = false; String level = "easy", chapter = null, aid = "";
            String base = null; int step = 0;   // practice puzzles: the rune they practise, and 1 to 3 (easy to hard)   // battles: a full game against a bot with your army
            Puzzle(String rune) { this.rune = rune; if (CARDS.containsKey(rune)) hand.add(rune); }
            Puzzle t(String x) { title = x; return this; }
            Puzzle goal(String g, int n) { goal = g; turns = n; return this; }
            Puzzle board(String b) { board = b; return this; }
            Puzzle hand(String... h) { hand = new ArrayList<>(Arrays.asList(h)); return this; }
            Puzzle opp(String... h) { oppHand = new ArrayList<>(Arrays.asList(h)); return this; }
            Puzzle deck(String... d) { if (battle) oppDeck = new ArrayList<>(Arrays.asList(d)); else deck = new ArrayList<>(Arrays.asList(d)); return this; }
            Puzzle discard(String... d) { discard = new ArrayList<>(Arrays.asList(d)); return this; }
            Puzzle script(String... a) { script = new ArrayList<>(Arrays.asList(a)); return this; }
            Puzzle attune(String a) { attune = a; return this; }
            Puzzle say(String i, String h) { intro = i; hint = h; return this; }
            String oppAttune = null;
            String fallen = "";   // pieces already lost before the puzzle starts: "P N" for White's, "p q" for Black's (the last is the most recent)
            Puzzle fallen(String f) { fallen = f; return this; }
            Puzzle oppAttune(String a) { oppAttune = a; return this; }
            boolean allRunes = false;   // all against all: both sides hold every rune of the first five schools
            Puzzle allRunes() { allRunes = true; return this; }
            List<String> shared = new ArrayList<>();   // useful runes that both sides bring to this battle
            // Sight and Void: the stolen runes know their king, and a copy of each one the enemy holds comes to you
            Puzzle echo() { shared = new ArrayList<>(oppHand); shared.addAll(oppDeck); return this; }
            Puzzle both(String... ids) { shared = new ArrayList<>(Arrays.asList(ids)); return this; }
            Puzzle dummy() { dummy = true; return this; }
            Puzzle text(String g) { goalText = g; return this; }
            String school() { return CARDS.containsKey(rune) ? CARDS.get(rune).school() : base != null ? CARDS.get(base).school() : chapter; }

            String describe() {
                if (goalText != null) return goalText + (goal.startsWith("reach:") ? " It counts once the piece is still standing there after the enemy's answer." : "");
                String when = turns == 0 ? "" : turns == 1 ? " this turn" : " within " + turns + " turns";
                if (goal.equals("mate")) return "Checkmate"+ when + ".";
                if (goal.equals("queen")) return "Get a new queen"+ when + ".";
                if (goal.equals("castle")) return "Castle"+ when + ".";
                if (goal.equals("rout")) return "Capture every enemy piece except the king" + when + ".";
                if (goal.startsWith("reach:")) {
                    String[] sp = goal.substring(6).split(">");
                    return "Bring your " + Game.NAMES.get(pieceAt(sp[0]).charAt(0)).toLowerCase() + " on " + sp[0] + " to " + String.join(" or ", sp[1].split(",")) + when + ", without losing it.";
                }
                if (goal.startsWith("take:")) {
                    List<String> names = new ArrayList<>();
                    for (String q : goal.substring(5).split(",")) names.add("the " + Game.NAMES.get(pieceAt(q).charAt(0)).toLowerCase() + " on " + q);
                    return "Remove " + String.join(" and ", names) + when + ".";
                }
                if (goal.startsWith("survive")) {
                    String t = "Survive " + (turns == 1 ? "your opponent's next turn" : "your opponent's next " + turns + " turns");
                    if (goal.length() > 8) {
                        List<String> names = new ArrayList<>();
                        for (String q : goal.substring(8).split(",")) names.add("your " + Game.NAMES.get(pieceAt(q).charAt(0)).toLowerCase() + " on " + q);
                        t += " without losing " + String.join(" or ", names);
                    }
                    return t + ".";
                }
                return goal;
            }
            // the piece letter (lower case) standing on a square at the start
            String pieceAt(String sq) {
                for (String tk : board.trim().split("\\s+")) if (tk.length() == 3 && tk.substring(1).equals(sq)) return "" + Character.toLowerCase(tk.charAt(0));
                throw new IllegalStateException(rune + ": no piece on " + sq);
            }
            Map<String, Object> info() {
                return om("id", rune, "school", school(), "title", title, "goal", describe(), "intro", intro, "hint", hint, "turns", turns,
                          "rune", CARDS.containsKey(rune) ? CARDS.get(rune).name() : base != null ? CARDS.get(base).name() : "", "battle", battle, "aid", aid,
                          "base", base == null ? "" : base, "step", step);
            }
        }
        static Puzzle P(String rune) { Puzzle p = new Puzzle(rune); ALL.put(rune, p); return p; }
        // three practice puzzles per rune, unlocked once the rune is won
        static final Map<String, Puzzle> PRACTICE = new LinkedHashMap<>();
        static Puzzle X(String base, int step) {
            Puzzle p = new Puzzle(base + "-" + step); p.base = base; p.step = step; p.hand = new ArrayList<>(listOf(base));
            PRACTICE.put(p.rune, p); return p;
        }

        static int sq(String n) { return (8 - (n.charAt(1) - '0')) * 8 + (n.charAt(0) - 'a'); }
        static String pid(char c, char t, int q) { return "" + c + t + q; }

        static Game build(Puzzle p) {
            Game g = new Game(false);
            g.puzzle = true;
            for (String tk : p.board.trim().split("\\s+")) {
                if (tk.isEmpty()) continue;
                char L = tk.charAt(0), c = Character.isUpperCase(L) ? 'w' : 'b', t = Character.toLowerCase(L);
                int q = sq(tk.substring(1));
                Piece pc = new Piece(pid(c, t, q), t, c);
                int home = c == 'w' ? 7 : 0;
                pc.moved = !((t == 'p' && (q >> 3) == (c == 'w' ? 6 : 1)) || (t == 'k' && q == home * 8 + 4) || (t == 'r' && (q == home * 8 || q == home * 8 + 7)));
                g.B[q] = pc;
            }
            g.hands.get(0).addAll(p.hand); g.hands.get(1).addAll(p.oppHand);
            List<String> dw = new ArrayList<>(p.deck), db = new ArrayList<>(p.oppDeck);
            Collections.reverse(dw); Collections.reverse(db);   // listed top first; cards are drawn from the end
            g.decks = Game.two(dw, db); g.discards = Game.two(new ArrayList<>(p.discard), new ArrayList<>());
            g.attune[0] = p.attune; g.attune[1] = p.oppAttune; g.dummy = p.dummy;
            for (String f : p.fallen.trim().split("\\s+")) if (f.length() == 1) { char c = Character.isUpperCase(f.charAt(0)) ? 'w' : 'b', t = Character.toLowerCase(f.charAt(0)); g.cap.get(Game.ix(c)).add(t); g.lastLost[Game.ix(c)] = t; }
            g.script = p.script;
            if (p.script.isEmpty()) { g.turn = 'w'; g.pzTurns = 1; } else { g.turn = 'b'; g.pzTurns = 0; }
            g.phase = p.script.isEmpty() ? "before" : "draw";
            g.log((p.battle ? "Battle: " : "Puzzle: ") + p.title + ". " + p.describe(), ' ');
            return g;
        }

        // "won", "lost", or null while the puzzle is still going
        static String status(Game g, Puzzle p) {
            if (g.over != null) {
                if (g.over.contains("White wins")) return "won";
                // a draw is not a checkmate: when the goal is to survive, holding out to a draw counts as surviving
                if (p.goal.startsWith("survive") && !g.over.contains("wins")) {
                    if (p.goal.startsWith("survive:")) { String sq0 = p.goal.substring(8); if (g.sqOf(pid('w', p.pieceAt(sq0).charAt(0), sq(sq0))) < 0) return "lost"; }
                    return "won";
                }
                return "lost";
            }
            if (p.goal.startsWith("take:")) {
                boolean all = true;
                // a target is gone once it is captured, or no longer the piece it was (petrified, charmed, ...)
                for (String q : p.goal.substring(5).split(",")) {
                    char t = p.pieceAt(q).charAt(0); int at = g.sqOf(pid('b', t, sq(q)));
                    if (at >= 0 && g.B[at].t == t && g.B[at].c == 'b') all = false;
                }
                if (all) return "won";
            }
            if (p.goal.equals("castle")) {
                int k = g.sqOf(pid('w', 'k', sq("e1")));
                if (k == sq("g1") || k == sq("c1")) return "won";
            }
            if (p.goal.equals("queen")) {
                int n = 0, n0 = 0;
                for (Piece x : g.B) if (x != null && x.c == 'w' && x.t == 'q') n++;
                for (String tk : p.board.trim().split("\\s+")) if (tk.startsWith("Q")) n0++;
                if (n > n0) return "won";
            }
            // rout: every enemy piece but the king is gone
            if (p.goal.equals("rout")) {
                boolean any = false;
                for (Piece x : g.B) if (x != null && x.c == 'b' && x.t != 'k') any = true;
                if (!any) return "won";
            }
            boolean there = false;
            // reach:d4>h8,g8 : bring the piece that started on d4 to one of the target squares; lost if it is captured
            if (p.goal.startsWith("reach:")) {
                String[] sp = p.goal.substring(6).split(">");
                int at = g.sqOf(pid('w', p.pieceAt(sp[0]).charAt(0), sq(sp[0])));
                if (at < 0) return g.turn == 'b' ? null : "lost";   // taken on Black's turn: you may still answer (Rewind) before it ends
                // arriving is not enough: it must still stand there when your next turn begins
                for (String t : sp[1].split(",")) if (at == sq(t)) { if (g.began != null && g.B[at].id.equals(g.began[at])) return "won"; there = true; }
            }
            boolean survive = p.goal.startsWith("survive");
            if (survive && p.goal.length() > 8)
                for (String q : p.goal.substring(8).split(",")) if (g.sqOf(pid('w', p.pieceAt(q).charAt(0), sq(q))) < 0) return g.turn == 'b' ? null : "lost";
            // (a survival is only safe once your next turn has begun, after any checkmate has been seen)
            if (p.turns > 0 && g.pzTurns > p.turns && !(survive && g.turn == 'w' && g.phase.equals("draw"))) return survive ? "won" : "lost";
            // your last turn is over and the opponent has drawn (so any checkmate has been seen): too late
            if (!survive && !there && p.turns > 0 && g.turn == 'b' && g.pzTurns >= p.turns && g.pzTurns > 0 && !g.phase.equals("draw") && g.pickCards == null) return "lost";
            return null;
        }

        static class Opt {
            final char who; final String type; final Map<String, String> p; boolean script, abandon;
            Opt(char who, String type, Map<String, String> p) { this.who = who; this.type = type; this.p = p; }
            public String toString() {
                if (type.equals("move")) return Game.sqn(Integer.parseInt(p.get("from"))) + "-" + Game.sqn(Integer.parseInt(p.get("to")));
                if (type.equals("card")) {
                    StringBuilder sb = new StringBuilder(CARDS.get(p.get("card")).name());
                    String t = p.getOrDefault("targets", "");
                    if (!t.isEmpty()) for (String x : t.split(",")) sb.append(' ').append(Game.sqn(Integer.parseInt(x)));
                    return sb.toString();
                }
                if (type.equals("pick") || type.equals("discard")) return type + " " + CARDS.get(p.get("card")).name();
                return type;
            }
        }

        static void cardOpts(Game g, char c, List<Opt> out, java.util.function.Predicate<CardDef> ok) {
            Set<String> seen = new HashSet<>();
            for (String id : new ArrayList<>(g.hands.get(Game.ix(c)))) {
                CardDef C = CARDS.get(id);
                if (!seen.add(id) || !ok.test(C) || !g.why(c, id).isEmpty()) continue;
                for (List<Integer> tg : g.targetCombos(id, c)) {
                    StringBuilder sb = new StringBuilder();
                    for (int x : tg) { if (sb.length() > 0) sb.append(','); sb.append(x); }
                    out.add(new Opt(c, "card", sm("card", id, "targets", sb.toString())));
                }
            }
        }

        static Opt parseScript(String a) {
            String[] w = a.trim().split("\\s+");
            if (w[0].equals("move")) return new Opt('b', "move", sm("from", "" + sq(w[1]), "to", "" + sq(w[2])));
            if (w[0].equals("card")) {
                StringBuilder sb = new StringBuilder();
                for (int i = 2; i < w.length; i++) { if (sb.length() > 0) sb.append(','); sb.append(sq(w[i])); }
                return new Opt('b', "card", sm("card", w[1], "targets", sb.toString()));
            }
            return new Opt('b', w[0], sm());
        }

        // every choice open to whoever must act now
        static List<Opt> options(Game g) {
            List<Opt> out = new ArrayList<>();
            if (g.pickCards != null) { for (String id : new LinkedHashSet<>(g.pickCards)) out.add(new Opt(g.pickBy, "pick", sm("card", id))); return out; }
            if (g.winOpen) {
                char r = Game.opp(g.turn);
                out.add(new Opt(r, "letgo", sm()));
                cardOpts(g, r, out, C -> C.timing().equals("opp"));
                return out;
            }
            if (g.escaping != 0) { for (Mv m : g.escapeMoves(g.escaping)) out.add(new Opt(g.escaping, "move", sm("from", "" + m.from, "to", "" + m.to))); return out; }
            char c = g.turn;
            if (g.discarding) { for (String id : new LinkedHashSet<>(g.hands.get(Game.ix(c)))) out.add(new Opt(c, "discard", sm("card", id))); return out; }
            if (g.phase.equals("draw")) { out.add(new Opt(c, "draw", sm())); return out; }
            if (c == 'b' && g.dummy && (g.phase.equals("before") || g.phase.equals("move")) && (g.script == null || g.scriptAt >= g.script.size())) {
                // a training dummy: the king steps aside if it can, otherwise the first legal move
                List<Mv> ms = g.legalNow('b'); Mv pick = null;
                for (Mv m : ms) if (g.B[m.from] != null && g.B[m.from].t == 'k' && g.B[m.to] == null) { pick = m; break; }
                if (pick == null && !ms.isEmpty()) pick = ms.get(0);
                out.add(pick == null ? new Opt('b', "pass", sm()) : new Opt('b', "move", sm("from", "" + pick.from, "to", "" + pick.to)));
                return out;
            }
            if (c == 'b' && g.script != null && g.scriptAt < g.script.size()) {
                Opt s = parseScript(g.script.get(g.scriptAt));
                Game x = g.copy(); x.sim = g.sim;
                if (x.act('b', s.type, s.p) == null) { s.script = true; out.add(s); return out; }
            }
            boolean abandon = c == 'b' && g.script != null && g.scriptAt < g.script.size();
            if (g.phase.equals("before")) cardOpts(g, c, out, C -> C.timing().equals("you") && !C.moment().equals("after"));
            if (g.phase.equals("before") || g.phase.equals("move")) {
                for (Mv m : g.legalNow(c)) out.add(new Opt(c, "move", sm("from", "" + m.from, "to", "" + m.to)));
                if (g.bonus != null) out.add(new Opt(c, "skipbonus", sm()));
                else if (g.legalNow(c).isEmpty() || g.mayStay(c)) out.add(new Opt(c, "pass", sm()));
            }
            if (g.phase.equals("after")) {
                cardOpts(g, c, out, C -> C.timing().equals("you") && C.moment().equals("after"));
                out.add(new Opt(c, "end", sm()));
            }
            if (abandon) for (Opt o : out) o.abandon = true;
            return out;
        }

        static Game apply(Game g, Opt o) {
            Game x = g.copy(); x.sim = g.sim;
            if (x.act(o.who, o.type, o.p) != null) return null;
            if (o.script) x.scriptAt++;
            if (o.abandon) x.scriptAt = x.script.size();
            return x;
        }

        static class Budget { long left; Budget(long n) { left = n; } }
        static class OutOfBudget extends RuntimeException { OutOfBudget() { super(null, null, false, false); } }

        // can White force the goal from here, whatever the opponent does?
        static boolean wins(Game g, Puzzle p, Budget b, List<String> line) {
            String st = status(g, p);
            if (st != null) return st.equals("won");
            if (--b.left < 0) throw new OutOfBudget();
            List<Opt> os = options(g);
            if (os.isEmpty()) return false;
            boolean mine = os.get(0).who == 'w';
            int tried = 0;
            for (Opt o : os) {
                Game x = apply(g, o);
                if (x == null) continue;
                tried++;
                List<String> sub = line == null ? null : new ArrayList<>();
                boolean w = wins(x, p, b, sub);
                if (mine && w) { if (line != null) { line.add("W " + o); line.addAll(sub); } return true; }
                if (!mine && !w) return false;
                if (!mine && line != null && line.isEmpty()) { line.add("B " + o); line.addAll(sub); }
            }
            return tried > 0 && !mine;
        }

        // the puzzle's opponent: follow the script, then pick a reply that stops White if there is one
        static void defend(Game g, Puzzle p) {
            List<Opt> os = options(g);
            if (os.isEmpty() || os.get(0).who != 'b') return;
            if (os.size() == 1) { Opt o = os.get(0); if (g.act('b', o.type, o.p) == null) { if (o.script) g.scriptAt++; if (o.abandon) g.scriptAt = g.script.size(); } return; }
            Opt best = null; long bestScore = Long.MIN_VALUE;
            for (Opt o : os) {
                Game x = apply(g, o);
                if (x == null) continue;
                long score;
                try { score = wins(x, p, new Budget(150_000), null) ? -1_000_000 : 0; }
                catch (OutOfBudget e) { score = -500_000; }
                score += Bot.eval(x, 'b');
                if (best == null || score > bestScore) { best = o; bestScore = score; }
            }
            if (best == null) return;
            if (g.act('b', best.type, best.p) == null) {
                if (best.script) g.scriptAt++;
                if (best.abandon) g.scriptAt = g.script.size();
            }
        }

        static String list() {
            List<Object> out = new ArrayList<>();
            for (Puzzle p : ALL.values()) out.add(p.info());
            Map<String, Object> boss = new LinkedHashMap<>();
            for (String s : PATH) boss.put(s, bossLevel(s));
            Map<String, Object> pr = new LinkedHashMap<>();
            for (Puzzle p : PRACTICE.values()) {
                @SuppressWarnings("unchecked") List<Object> l = (List<Object>) pr.computeIfAbsent(p.base, k -> new ArrayList<>());
                l.add(p.info());
            }
            return Json.of(om("path", PATH, "puzzles", out, "boss", boss, "practice", pr));
        }

        static { Puzzles.define(); Puzzles.practice(); }
    }


    // ---------------- Kingdom: army battles for the story campaign ----------------
    // The story, the map and the rewards live in the page; the engine referees the battles.
    static class Kingdom {
        static final Map<String, Adventure.Puzzle> BATTLES = new LinkedHashMap<>();
        static Adventure.Puzzle B(String id, String chapter, String level) {
            Adventure.Puzzle p = new Adventure.Puzzle(id);
            p.battle = true; p.chapter = chapter; p.level = level;
            BATTLES.put(id, p); return p;
        }
        static final String[] LEVELS = {"easy", "medium", "hard"};
        // the Kingdom's chapter order: five mirror chapters, then five where you face the opposite school
        static final List<String> ORDER = listOf("de", "sp", "tr", "ti", "fo", "pr", "bi", "si", "bl", "vo", "dm", "nc");
        static final int SECOND_HALF = 5;   // chapters from here on start after the traitor stole your runes
        static final int MAX_ARMY = 23;   // a full army is 15 pieces besides the king; extras stand on the third rank
        static final Map<String, Adventure.Puzzle> LESSONS = new LinkedHashMap<>();
        static Adventure.Puzzle L(String id) { Adventure.Puzzle p = new Adventure.Puzzle(id); p.chapter = "k0"; LESSONS.put(id, p); return p; }
        static int value(char t) { return t == 'p' ? 1 : t == 'n' || t == 'b' ? 3 : t == 'r' ? 5 : t == 'q' ? 9 : 0; }
        static int material(String board, boolean white) {
            int m = 0;
            for (String tk : board.trim().split("\\s+")) if (!tk.isEmpty() && Character.isUpperCase(tk.charAt(0)) == white) m += value(Character.toLowerCase(tk.charAt(0)));
            return m;
        }
        // the bot gets a step weaker on Easy and a step stronger on Hard
        static String level(Adventure.Puzzle b, String diff) {
            int i = Arrays.asList(LEVELS).indexOf(b.level);
            if ("easy".equals(diff)) i--; else if ("hard".equals(diff) || "nightmare".equals(diff)) i++;
            if (b.chapter.equals("dk")) i = 2;   // the Dark King is always the hard bot
            return LEVELS[Math.max(0, Math.min(2, i))];
        }

        // your army, e.g. "p3n1b1", set out on your side of the board with the king on e1
        static String place(String army) {
            Map<Character, Integer> n = new LinkedHashMap<>();
            for (char t : "qrbnp".toCharArray()) n.put(t, 0);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("([qrbnp])(\\d+)").matcher(army == null ? "" : army.toLowerCase());
            int total = 0;
            while (m.find()) { int k = Math.min(MAX_ARMY - total, Math.max(0, Integer.parseInt(m.group(2)))); n.put(m.group(1).charAt(0), n.get(m.group(1).charAt(0)) + k); total += k; }
            Map<Character, String[]> slots = new HashMap<>();
            slots.put('q', new String[]{"d1"}); slots.put('r', new String[]{"a1", "h1"}); slots.put('b', new String[]{"c1", "f1"});
            slots.put('n', new String[]{"b1", "g1"}); slots.put('p', new String[]{"d2", "e2", "c2", "f2", "b2", "g2", "a2", "h2"});
            String[] spare = {"d1", "c1", "f1", "b1", "g1", "a1", "h1", "d2", "e2", "c2", "f2", "b2", "g2", "a2", "h2", "d3", "e3", "c3", "f3", "b3", "g3", "a3", "h3"};
            Set<String> used = new HashSet<>(); used.add("e1");
            StringBuilder sb = new StringBuilder("Ke1");
            List<Character> extra = new ArrayList<>();
            for (char t : "qrbnp".toCharArray())
                for (int i = 0; i < n.get(t); i++) {
                    String q = null;
                    for (String x : slots.get(t)) if (!used.contains(x)) { q = x; break; }
                    if (q == null) { extra.add(t); continue; }
                    used.add(q); sb.append(' ').append(Character.toUpperCase(t)).append(q);
                }
            for (char t : extra)
                for (String x : spare) {
                    if (used.contains(x) || (t == 'p' && x.charAt(1) == '1')) continue;
                    used.add(x); sb.append(' ').append(Character.toUpperCase(t)).append(x); break;
                }
            return sb.toString();
        }

        static final String[] FOUND = {"C01", "C12", "C06", "C05"};
        // what the battle screen says in Nightmare: here the stolen runes do answer the Guardians
        static final Map<String, String[]> NIGHT = new HashMap<>();
        static {
            NIGHT.put("pr", new String[]{"A shade called Rampart has taken Dame Ysolde's body, and it plays her own Protection runes, every one of them empowered. You answer with Destruction, the first school you ever won.", "The Ward swallows your next two Destruction runes, so spend the small ones first. Empowered Sanctuary and Armor of Fate last two of your turns: hit something else until they fade."});
            NIGHT.put("bi", new String[]{"A shade called Bramble is wearing Old Thorn. The roots of Rootdeep obey it, empowered, and they are looking for you. You answer with Space.", "It roots, snares and silences. A piece that can jump is hard to pin down: keep Warp Step and Phase Shift for the moment it closes a line."});
            NIGHT.put("si", new String[]{"A shade called Blink is looking out of Seer Ilen's eyes. Her Sight is empowered: it looks into your hand and throws your best rune away. You answer with Transformation.", "Don't keep your best rune for later, because Blink will see it. Its Mirror Move copies whatever you do, so ask what your move would do for Blink before you make it."});
            NIGHT.put("bl", new String[]{"A shade called Tally has Marshal Vey, both his armies, and his own Blood runes, empowered. You answer with Fortune, and with four old runes that Fortune can find for you.", "Warp Step, Sudden Swap, Illusion and Double Time are waiting in your deck. Draw fast. And watch its knights and bishops: Blood Pact turns one into a queen, and Blood Price trades one for a piece of yours."});
            NIGHT.put("vo", new String[]{"A shade called Hush has Warden Nera, and the silence of the Void with her, empowered. You answer with Time.", "It cancels. Cast something you can afford to lose first, and once Blitz Counter and Absorb are gone, time is yours."});
            NIGHT.put("dk", new String[]{"The Dark King, without the scribe's hood. A full army, every rune in the world, the ancient and the forbidden ones too, and every one of them always empowered.", "You hold every rune as well, all sixty of them. Save your counters for the ancients: they are what he lacked the last time."});
        }
        // on Hard, every Guardian fights with a full army
        static final String FULL_ARMY = "ke8 qd8 ra8 rh8 nb8 ng8 bc8 bf8 pa7 pb7 pc7 pd7 pe7 pf7 pg7 ph7";
        static boolean guardian(Adventure.Puzzle b) { return b.rune.endsWith("-boss"); }
        static String enemy(Adventure.Puzzle b, String diff) {
            if (!("hard".equals(diff) || "nightmare".equals(diff)) || !guardian(b)) return b.board;
            StringBuilder sb = new StringBuilder(FULL_ARMY);
            for (String t : b.board.trim().split("\\s+")) if (!t.isEmpty() && Character.isUpperCase(t.charAt(0))) sb.append(' ').append(t);
            return sb.toString();
        }

        static Adventure.Puzzle muster(Adventure.Puzzle b, String army, List<String> runes) { return muster(b, army, runes, null); }

        // a playable copy of the battle: your army added, your runes shuffled, three in hand
        static Adventure.Puzzle muster(Adventure.Puzzle b, String army, List<String> runes, String diff) {
            String foe = enemy(b, diff);
            Adventure.Puzzle q = new Adventure.Puzzle(b.rune);
            q.battle = true; q.chapter = b.chapter; q.level = b.level; q.title = b.title; q.goal = b.goal; q.turns = b.turns;
            q.intro = b.intro; q.hint = b.hint; q.goalText = b.goalText; q.oppAttune = b.oppAttune;
            q.board = place(army) + " " + foe;
            q.oppHand = new ArrayList<>(b.oppHand); q.oppDeck = new ArrayList<>(b.oppDeck);
            // the enemy's opening hand is dealt at random too: he doesn't start with the same rune every time
            List<String> his = new ArrayList<>(q.oppHand); his.addAll(q.oppDeck); int n0 = q.oppHand.size(); Collections.shuffle(his);
            q.oppHand = new ArrayList<>(his.subList(0, n0)); q.oppDeck = new ArrayList<>(his.subList(n0, his.size()));
            List<String> r = new ArrayList<>();
            for (String id : runes) if (CARDS.containsKey(id) && !r.contains(id)) r.add(id);
            if (!b.shared.isEmpty()) {
                // Port Gilt: both sides bring the same few useful runes. Sight and Void: you hold a copy of every rune the enemy holds
                for (String id : b.shared) { if (!r.contains(id)) r.add(id); if (!q.oppHand.contains(id) && !q.oppDeck.contains(id)) q.oppDeck.add(id); }
                Collections.shuffle(q.oppDeck);
            }
            if (b.chapter.equals("dk") || "nightmare".equals(diff)) {
                // the Dark King and Nightmare: no shrines, no compensation. Runes are set here.
                r.clear(); List<String> foeRunes = new ArrayList<>();
                if (b.chapter.equals("dk")) {
                    // you hold every rune in the kingdom; he holds all but the ancients (in Nightmare, those too)
                    for (CardDef C : CARDS.values()) {
                        // Dominion and Necromancy are still sealed behind his throne: only the Nightmare battle has them
                        if (!"nightmare".equals(diff) && (C.school().equals("dm") || C.school().equals("nc"))) continue;
                        r.add(C.id()); if (!"ancient".equals(C.rarity()) || "nightmare".equals(diff)) foeRunes.add(C.id());
                    }
                } else {
                    // a shade of the Dark King plays the Guardian's own school, attuned to it.
                    // You answer with the school you lost and won back, attuned to that: the opposite one every time
                    String yours = OPPOSITE.get(b.chapter);
                    for (CardDef C : CARDS.values()) { if (C.school().equals(yours)) r.add(C.id()); if (C.school().equals(b.chapter)) foeRunes.add(C.id()); }
                    q.oppAttune = b.chapter; q.attune = yours;
                    // Fortune only finds other runes: against Marshal Vey you also bring some of your other old ones to find
                    if (yours.equals("fo")) r.addAll(listOf(FOUND));
                }
                Collections.shuffle(foeRunes); q.oppHand = new ArrayList<>(foeRunes.subList(0, Math.min(3, foeRunes.size())));
                q.oppDeck = new ArrayList<>(foeRunes.subList(q.oppHand.size(), foeRunes.size()));
                Collections.shuffle(r);
                q.hand = new ArrayList<>(r.subList(0, Math.min(5, r.size()))); q.deck = new ArrayList<>(r.subList(q.hand.size(), r.size()));
                if ("nightmare".equals(diff)) { String[] t = NIGHT.get(b.chapter); if (t != null) { q.intro = t[0]; q.hint = t[1]; } }
                q.aid = "nightmare".equals(diff) ? (b.chapter.equals("dk") ? "Nightmare: the Dark King holds the ancient runes too." : "Nightmare: the Guardian is attuned to " + SCHOOLS.get(b.chapter) + ". You are attuned to its opposite, " + SCHOOLS.get(OPPOSITE.get(b.chapter)) + ": your own old school.") : null;
                return q;
            }
            if (b.allRunes) {
                // the Dice Queen's last game: you bring every rune you have gathered, and so does she
                r.clear();
                for (CardDef C : CARDS.values()) { int i = ORDER.indexOf(C.school()); if (i >= 0 && i <= ORDER.indexOf(b.chapter)) r.add(C.id()); }
                q.oppHand = new ArrayList<>(); q.oppDeck = new ArrayList<>(r); Collections.shuffle(q.oppDeck);
                q.oppAttune = "hard".equals(diff) ? b.chapter : null;   // on Hard she is attuned to Fortune; nobody else is
            }
            // outnumbered? runes make up for it: extra runes of the school, a full opening hand, then attunement
            int deficit = material(foe, false) - material(q.board, true);
            List<String> extra = new ArrayList<>();
            if (deficit > 0) {
                List<String> pool = new ArrayList<>();
                int upto = ORDER.indexOf(b.chapter);
                for (CardDef C : CARDS.values()) if (C.school().equals(b.chapter) && !r.contains(C.id())) pool.add(C.id());
                Collections.shuffle(pool);
                List<String> older = new ArrayList<>();
                // the second half: your old runes were stolen, so only the chapter's own school can make up the difference
                if (upto < SECOND_HALF) for (CardDef C : CARDS.values()) { int i = ORDER.indexOf(C.school()); if (i >= 0 && i < upto && !r.contains(C.id())) older.add(C.id()); }
                Collections.shuffle(older); pool.addAll(older);
                // prefer runes your army can actually use (no Phase Shift for an army without bishops, rooks or queens)
                q.hand = new ArrayList<>(); q.deck = new ArrayList<>();
                Game tg = null; try { tg = start(q); } catch (RuntimeException ex) { tg = null; }
                if (tg != null) { final Game t0 = tg; pool.sort(Comparator.comparingInt(id -> t0.targetCombos(id, 'w').isEmpty() ? 1 : 0)); }
                for (String id : pool) { if (extra.size() >= Math.min(5, (deficit + 3) / 4)) break; extra.add(id); }
                r.addAll(extra);
            }
            Collections.shuffle(r);
            int opening = deficit >= 4 ? 5 : 3;
            q.hand = new ArrayList<>(r.subList(0, Math.min(opening, r.size())));
            q.deck = new ArrayList<>(r.subList(q.hand.size(), r.size()));
            if (deficit >= 8 && !b.chapter.equals("fo") && CARDS.values().stream().anyMatch(C -> C.school().equals(b.chapter))) q.attune = b.chapter;
            List<String> aid = new ArrayList<>();
            if (!extra.isEmpty()) aid.add(extra.size() + " extra rune" + (extra.size() > 1 ? "s" : ""));
            if (deficit >= 4) aid.add("a full opening hand");
            if (q.attune != null) aid.add("attunement to " + SCHOOLS.get(q.attune));
            if (deficit > 0) q.aid = "Outnumbered by " + deficit + " point" + (deficit > 1 ? "s" : "") + (aid.isEmpty() ? "." : ": you get " + String.join(", ", aid) + ".");
            // the forbidden schools have no Nightmare of their own: on Hard their Guardians already fight like one, attuned, and so are you
            if ("hard".equals(diff) && guardian(b) && (b.chapter.equals("dm") || b.chapter.equals("nc"))) {
                q.oppAttune = b.chapter; q.attune = b.chapter;
                q.aid = "Hard, as in Nightmare: the Guardian is attuned to " + SCHOOLS.get(b.chapter) + ". So are you." + (extra.isEmpty() ? "" : " You are outnumbered by " + deficit + " points, so you also get " + extra.size() + " extra rune" + (extra.size() > 1 ? "s" : "") + (deficit >= 4 ? " and a full opening hand." : "."));
            }
            return q;
        }

        // what the page shows before a battle: the enemy's pieces and runes, the goal, the bot
        static String list() {
            List<Object> out = new ArrayList<>();
            for (Adventure.Puzzle b : BATTLES.values()) {
                List<String> runes = new ArrayList<>();
                for (String id : b.oppHand) runes.add(id);
                for (String id : b.oppDeck) runes.add(id);
                out.add(om("id", b.rune, "title", b.title, "goal", b.describe(), "turns", b.turns,
                           "levels", om("easy", level(b, "easy"), "medium", level(b, "medium"), "hard", level(b, "hard")),
                           "enemy", Arrays.asList(b.board.trim().split("\\s+")), "runes", runes, "all", b.allRunes, "shared", b.shared, "bound", b.oppAttune,
                           "hardEnemy", guardian(b) ? Arrays.asList(enemy(b, "hard").trim().split("\\s+")) : null));
            }
            return Json.of(om("battles", out));
        }

        // set up a battle; an extra piece that would start by giving check is sent home instead
        static Game start(Adventure.Puzzle q) {
            Game g = Adventure.build(q);
            for (int pass = 0; pass < 24 && g.inCheck('b'); pass++) {
                for (int q2 = 40; q2 < 64 && g.inCheck('b'); q2++) {   // your third rank first, then the second and first
                    Piece x = g.B[q2];
                    if (x == null || x.c != 'w' || x.t == 'k') continue;
                    g.B[q2] = null;
                    if (g.inCheck('b')) g.B[q2] = x;
                    else q.board = q.board.replaceFirst("(^| )" + Character.toUpperCase(x.t) + Game.sqn(q2) + "( |$)", "$1").trim();
                }
            }
            return g;
        }

        // the kinds of your pieces (not the king) no longer on the board
        static List<String> lost(Game g, Adventure.Puzzle q) {
            List<String> out = new ArrayList<>();
            for (String tk : q.board.trim().split("\\s+")) {
                char L = tk.charAt(0);
                if (!Character.isUpperCase(L) || L == 'K') continue;
                char t = Character.toLowerCase(L);
                if (g.sqOf(Adventure.pid('w', t, Adventure.sq(tk.substring(1)))) < 0) out.add("" + t);
            }
            // a piece brought back by Resurrection stands in for one fallen piece of its kind
            for (Piece x : g.B) if (x != null && x.c == 'w' && x.id.startsWith("r") && x.id.substring(1).chars().allMatch(Character::isDigit)) out.remove("" + x.t);
            return out;
        }

        static {
            // ===== Chapter 0: The King's Lessons (plain chess, no runes) =====
            // the opponent here is a training dummy: its king shuffles aside and nothing fights back
            L("t-rook").t("The Rook").goal("take:d6,h6,h2", 3).board("Ke1 Rd1 ka8 pa7 pb7 pd6 ph6 ph2").dummy()
                .text("Capture the three black pawns with your rook within 3 turns.")
                .say("The rook moves any number of squares in a straight line: up, down, left or right. It cannot jump over pieces, and it captures by landing on an enemy piece.", "Down the d-file first, then along the sixth rank.");
            L("t-bishop").t("The Bishop").goal("take:g5,e7,b4", 3).board("Ke1 Bc1 ka8 pa7 pb7 pg5 pe7 pb4").dummy()
                .text("Capture the three black pawns with your bishop within 3 turns.")
                .say("The bishop moves any number of squares diagonally. It always stays on squares of the same colour.", "Start with the pawn on g5.");
            L("t-queen").t("The Queen").goal("take:d5,h5,e8", 3).board("Ke1 Qd1 ka8 pa7 pb7 pd5 ph5 ne8").dummy()
                .text("Capture the two pawns and the knight with your queen within 3 turns.")
                .say("The queen moves like a rook and a bishop together: any distance, straight or diagonal. She is your strongest piece.", "d5, then h5, then a diagonal.");
            L("t-knight").t("The Knight").goal("take:c3,e4,f6", 3).board("Ke1 Nb1 ka8 pa7 pb7 pc3 pe4 pf6").dummy()
                .text("Capture the three black pawns with your knight within 3 turns.")
                .say("The knight moves in an L: two squares one way, then one square to the side. It is the only piece that jumps over others.", "Each pawn is one jump from the last.");
            L("t-pawn").t("The Pawn").goal("queen", 3).board("Ke1 Pe5 ka8 pa7 pb7 pe6 pd6").dummy()
                .text("Turn your pawn into a queen within 3 turns.")
                .say("A pawn moves one square forward (two on its very first move), but it captures one square diagonally forward. A pawn that reaches the far side is promoted to a queen, rook, bishop or knight: you choose.", "Straight ahead is blocked. Capture your way around.");
            L("t-passant").t("En Passant").goal("take:d7", 1).board("Ke1 Pe5 ka8 pa7 pb7 pd7").script("move d7 d5").dummy()
                .text("Capture the pawn that just rushed past you.")
                .say("If an enemy pawn moves two squares and lands right beside your pawn, your pawn may capture it as if it had moved only one. This is called en passant, and you may only do it straight away.", "Move your pawn diagonally behind the black pawn.");
            L("t-check").t("Check").goal("take:e2", 1).board("Ke1 ka8 pa7 pb7 re2").dummy()
                .text("Your king is in check. Get out of check by capturing the rook.")
                .say("When a piece attacks the king, the king is in check. You must get out of check at once: move the king, block the attack, or capture the attacker. A king may never move into check.", "Your king can capture, as long as the rook is not protected.");
            L("t-castle").t("Castling").goal("castle", 1).board("Ke1 Ra1 Rh1 Pa2 Pb2 Pc2 Pf2 Pg2 Ph2 ka8 pa7 pb7 bg4").dummy()
                .text("Castle this turn.")
                .say("Castling moves your king two squares toward a rook, and the rook jumps to the other side of the king. You may castle only if neither piece has moved, the squares between them are empty, and your king is not in check, does not pass through an attacked square, and does not land on one.", "The bishop on g4 watches d1. Which side is still safe?");
            L("t-mate").t("Checkmate").goal("mate", 1).board("Kg1 Rd1 Pf2 Pg2 Ph2 kg8 pf7 pg7 ph7")
                .say("Checkmate is check that cannot be escaped: the king cannot move, the attack cannot be blocked, and the attacker cannot be captured. Checkmate wins the game.", "The black king is trapped behind its own pawns.");
            L("t-queenmate").t("The Queen's Kiss").goal("mate", 1).board("Kf6 Qb7 kh8")
                .say("A queen protected by her king, right next to the enemy king, is one of the most common checkmates.", "Your king guards g7.");
            L("t-stalemate").t("Stalemate").goal("mate", 1).board("Kg6 Qf5 kh8")
                .say("If the player to move is not in check but has no legal move, the game is a draw: stalemate. When you are winning, a careless move can throw it all away.", "Queen to f7 looks strong. Count the black king's moves after it.");
            B("k0-final", "k0", "easy").t("The Lone King").goal("mate", 25)
                .board("Ra1 Rh1 ke5")
                .text("Checkmate the lone king with your two rooks within 25 turns.")
                .say("Master Osric's final test: two rooks against a lone king.", "Climb a ladder: one rook cuts off a rank, the other checks on the next one, then they leapfrog. If the king attacks a rook, move that rook far away along its rank.");

            // ===== Chapter 2: The Shield City (Protection) =====
            B("pr-gate", "pr", "easy").t("The Outer Gate").goal("take:d8", 25)
                .board("kg8 rd8 pc7 pd7 pe7 pf7").opp("C26").deck("C25")
                .text("Capture the gate captain (the rook on d8) within 25 turns.")
                .say("The gate captain of Brannoch stands behind a wall of shields. Ysolde has armed her guards with the Destruction runes she gathered up after the eclipse.", "Sunder destroys a pawn or knight that has just moved. Move pieces they can't punish, or make every move count.");
            B("pr-drain", "pr", "easy").t("The Storm Drain").goal("reach:d3>f8,g8,h8,h7", 16)
                .board("Nd3 kb8 rc8 bf6 pe5 pg6 ph5 pa7 pb7").opp("C25").deck("C27")
                .text("Get the rider (your knight on d3) to f8, g8, h8 or h7 within 16 turns. If she is captured, you lose.")
                .say("The Warden's men guard the old storm drain, and they carry your twisted Destruction runes.", "The rook guards the whole back rank, but nobody guards h7. Take the long way round, and never stop on a square they attack.");
            B("pr-walls", "pr", "easy").t("The Walls").goal("queen", 22)
                .board("kg8 rb8 pf6 pg6 ph6").deck("C28")
                .text("Get one of your pawns over the wall (to the far side) within 22 turns.")
                .say("Prisoners are held on the far side of the inner wall. One soldier across, and the gate can be opened from within.", "Firestorm burns every pawn on a file. Push pawns on two different files.");
            B("pr-under", "pr", "easy").t("The Undercroft").goal("survive", 12)
                .board("ke8 qd8 nb8 ng8").opp("C25").deck("C27")
                .text("Hold the sewer gate: don't get checkmated for 12 turns.")
                .say("The Warden's patrol has found Tolliver's tunnels. Hold them off while the refugees slip through.", "Meteor strikes pawns in the centre. Shelter your king behind pawns on the wings.");
            B("pr-barracks", "pr", "medium").t("Corvin's Barracks").goal("take:a8,h8", 34)
                .board("kg8 ra8 rh8 nc6 pa7 pb7 pc7 pf7 pg7 ph7").opp("C27").deck("C26", "C19")
                .text("Capture both of Warden Corvin's siege rooks (on a8 and h8) within 34 turns.")
                .say("Warden Corvin keeps two siege towers in his barracks. Take them, and the keep has no walls left to hide behind.", "Lose a piece here and Vengeance may take one of yours in return. Trade only when you gain.");
            B("pr-boss", "pr", "hard").t("Ysolde's Keep").goal("mate", 0).oppAttune("pr")
                .board("ke8 qd8 rh8 nb8 ng8 bc8 bf8 pa7 pb7 pc7 pd7 pe7 pf7 pg7 ph7").opp("C19").deck("C25", "C27", "C26", "C28")
                .text("Checkmate Dame Ysolde. There is no turn limit.")
                .say("The Guardian of Protection faces you with her army (all of it on Hard). Her own runes fled her, so she fights with the twisted Destruction runes the traitor gave her: your runes. She is still bound to Protection at heart, so they are never empowered for her.", "Vengeance answers every loss. Make sure each capture you make is worth what it might cost you.");

            // ===== Chapter 3: The Folding Wastes (Space) =====
            B("sp-raiders", "sp", "easy").t("The Sand-Raiders").goal("rout", 24)
                .board("kh8 nc6 nd5 ne5 nf6").opp("C23").deck("C01")
                .text("Unhorse the Sand-Raiders: capture all four riders within 24 turns.")
                .say("Four Sand-Raiders ride out of the folds, on horses that can step through space itself. Unhorse every one of them.", "Knights hate being chased by pawns, and two knights guarding each other are hard to catch. Split them up.");
            B("sp-loop", "sp", "easy").t("The Looping Road").goal("reach:a3>h8", 12)
                .board("Na3 kd8 bc7 pe6 pg6").opp("C23").deck("C23", "C23")
                .text("Lead the scout on her camel (the knight on a3) to the end of the road on h8 within 12 turns, without losing her.")
                .say("Nadira's scouts ride camels, and the road keeps folding them back to where they started. Lead one of them to the end of the road, and the loop breaks.", "A Chasm can block the square your knight needs. Plan two routes to h8, and keep her away from the bishop.");
            B("sp-mirage", "sp", "easy").t("The Mirage Fort").goal("survive", 12)
                .board("ke8 qd8 ng8 bc8 bf8").opp("C07").deck("C01")
                .text("Hold out in the mirage fort: don't get checkmated for 12 turns.")
                .say("The fort is half real, half mirage, and its garrison has no foot soldiers at all: only phantoms that leap and slide. Hold on until the mirage fades.", "Their runes let pieces jump. Keep your king surrounded by your own pieces.");
            B("sp-legion", "sp", "medium").t("The Lost Legion").goal("mate", 32)
                .board("ke6 rf7 nd5 nf5 pc6 pg6 pe5").opp("C01").deck("C07", "C03")
                .text("Checkmate Captain Varn within 32 turns.")
                .say("The Lost Legion has marched in a circle for so long that it now stands in one: a ring of soldiers around its captain, in the middle of the field.", "A king in the middle of the board has many ways out. Close the ring from outside, one square at a time.");
            B("sp-boss", "sp", "medium").t("Oru's Labyrinth").goal("mate", 0)
                .board("ke8 qd8 ra8 rh8 nb8 ng8 bc8 bf8 pa7 pb7 pc7 pd7 pe7 pf7 pg7 ph7").opp("C01").deck("C07", "C03", "C23", "C12")
                .text("Checkmate Oru the Wayfarer. There is no turn limit.")
                .say("The Guardian of Space faces you with a full army, and every rune of his school.", "His pieces arrive from unexpected angles. Count knight jumps and leaps over pieces before you leave anything undefended.");

            // ===== Chapter 4: The Masquerade of Lys (Transformation) =====
            B("tr-bridge", "tr", "easy").t("The Bridge of Masks").goal("take:e6", 25)
                .board("kg8 pe6 nc6 pf7 pg7 ph7").opp("C06").deck("C06", "C06")
                .text("Capture the masked duellist (the pawn on e6) within 25 turns.")
                .say("The duellist on the Bridge of Masks is only a foot soldier, but her mask lets her fight like a queen: her runes make a pawn move as a queen for a turn.", "When she has an Illusion in hand, any of her pawns may strike like a queen. Count the long diagonals and files before you step onto them.");
            B("tr-canal", "tr", "easy").t("The Drowned Market").goal("reach:a3>a8,b8,c8,d8", 16)
                .board("Ra3 ke8 nc6 nd5 pa6 pb7").opp("C22").deck("C17")
                .text("Sail Lio's boat, the Swan (the rook on a3), to the far quay on a8, b8, c8 or d8 within 16 turns, without losing her.")
                .say("Smugglers hold the drowned market, and the Swan is moored behind their lines. Bring her out to the far quay and she's yours.", "The smugglers will block the a-file. A rook can switch files in one move: find an open one.");
            B("tr-theatre", "tr", "easy").t("The Masked Theatre").goal("survive", 12)
                .board("ke8 pa7 pb7 pc7 pd7 pe7 pf7 pg7 ph7").opp("C20").deck("C06", "C20", "C21")
                .text("Hold out on the stage: don't get checkmated for 12 turns.")
                .say("Every actor on the stage is an extra, a plain pawn in a grey mask. But their runes can turn a pawn into a queen, for one turn or for good.", "Capture pawns that come too far forward before Wild Growth crowns them. A pawn is cheap until suddenly it isn't.");
            B("tr-ball", "tr", "medium").t("The Masquerade Ball").goal("take:d5", 26)
                .board("kg8 qd5 rf8 nd7 pa7 pb7 pf7 pg7 ph7").opp("C17").deck("C06", "C21", "C17")
                .text("Catch the Harlequin (the queen on d5) within 26 turns.")
                .say("The Harlequin dances across the ballroom with his reflections beside him. Catch him, and the Ball is over.", "A queen is hard to corner. Take away her squares with pawns and minor pieces, and watch for shadow clones that block your lines.");
            B("tr-cellar", "tr", "easy").t("The Rat King's Cellar").goal("mate", 20)
                .board("kh8 rg8 pg7 ph7 nf6 bc6").opp("C22").deck("C06")
                .text("Checkmate the Rat King within 20 turns.")
                .say("The Rat King sits on his throne of trunks in the corner of the cellar, behind his rook and his pawns. His thieves will try to turn your knights and bishops to stone.", "A king in the corner behind his own pawns can be smothered. Open the long diagonal, or bring a rook to the edge.");
            B("tr-boss", "tr", "medium").t("The Palace of Mirrors").goal("mate", 0)
                .board("ke8 qd8 ra8 rh8 nb8 ng8 bc8 bf8 pa7 pb7 pc7 pd7 pe7 pf7 pg7 ph7").deck("C06", "C17", "C21", "C22", "C20")
                .text("Checkmate the Mirror Duchess. There is no turn limit.")
                .say("The Guardian of Transformation faces you with a full army, and every rune of her school.", "Any of her pawns might become a queen. Capture pawns that get too far forward, and keep your knights and bishops guarded.");

            // ===== Chapter 5: Rootdeep Forest (Binding) =====
            B("bi-thicket", "bi", "easy").t("The Poachers' Thicket").goal("take:c6", 25)
                .board("kg8 nc6 pa7 pf7 pg7 ph7").opp("C01").deck("C07")
                .text("Capture the poachers' leader (the knight on c6) within 25 turns.")
                .say("Poachers have strung snares all through the thicket, and their leader rides a horse that never seems to get caught. Old Thorn has bound the runes of Space to his forest, and they use them too.", "Warp Step lets any of their pieces jump like a knight once. Count those squares too.");
            B("bi-stream", "bi", "easy").t("The Frozen Stream").goal("take:a8,d6", 22)
                .board("kg8 ra8 nd6 pf6 ph6").opp("C23").deck("C12")
                .text("Capture the rook on a8 and the knight on d6 within 22 turns.")
                .say("The stream froze in the middle of summer, and two otter-hunters have made camp on the ice.", "Chasm closes a square for a few turns. Keep two ways open to every target.");
            B("bi-stag", "bi", "medium").t("The White Stag").goal("mate", 30)
                .board("Re3 kh8 rg8 ng6 pg7 ph7 pa6").opp("C01").deck("C07")
                .text("Checkmate the Poacher Lord within 30 turns. The white stag fights beside you: it is the rook on e3.")
                .say("The Poacher Lord has cornered the white stag. He uses your twisted Space runes like everyone in Rootdeep.", "His king is boxed in by his own pawns. Warp Step lets his pieces jump like knights to defend it, so count those squares too.");
            B("bi-grove", "bi", "easy").t("The Whispering Grove").goal("survive", 12)
                .board("ke8 qd8 nb8 ng8").opp("C07").deck("C01")
                .text("Hold out in the grove: don't get checkmated for 12 turns.")
                .say("The trees of the grove lean in, whispering, and the forest's guardians close around you. Hold on until the whispering stops.", "Their rooks and queen can jump one piece with Phase Shift. A wall alone won't keep them out.");
            B("bi-barrow", "bi", "medium").t("The Thorn Knights").goal("mate", 38)
                .board("kg8 rf8 nd7 pa7 pb7 pc7 pf7 pg7 ph7").opp("C01").deck("C07", "C03")
                .text("Checkmate Sir Bracken within 38 turns.")
                .say("Sir Bracken leads Old Thorn's knights, armoured in living bramble. He has sworn that nobody will pass the barrow.", "His pieces can jump, leap over yours and take an extra step. Leave nothing undefended.");
            B("bi-boss", "bi", "hard").t("The Heartwood").goal("mate", 0).oppAttune("bi")
                .board("ke8 qd8 rh8 ng8 bc8 bf8 pa7 pb7 pc7 pd7 pe7 pf7 pg7 ph7").opp("C01").deck("C07", "C12")
                .text("Checkmate Old Thorn. There is no turn limit.")
                .say("The Guardian of Binding faces you with his army (all of it on Hard). His own runes fled him, so he fights with the twisted Space runes the traitor gave him: your runes. He is still bound to Binding at heart, so they are never empowered for him.", "Bind his best pieces before they can jump. Root and Silence are your answers to his tricks.");

            // ===== Chapter 8: The Observatory (Sight). Seer Ilen holds the twisted Transformation runes =====
            B("si-switchback", "si", "easy").t("The Switchback").goal("take:d5", 24)
                .board("kg8 nd5 pg7 ph7").opp("C22").deck("C21").echo()
                .text("Capture the masked sentry (the knight on d5) within 24 turns.")
                .say("A sentry in a silver mask guards the mountain road. Since the traitor's gift reached the Observatory, everyone on the mountain fights with your twisted Transformation runes.", "Petrify can turn a knight or bishop into a pawn for good, and you both hold it. Use yours first.");
            B("si-orrery", "si", "easy").t("The Great Orrery").goal("reach:e1>d5,e5", 18)
                .board("kg8 rb8 nf6 pa7 pg7 ph7").opp("C17").deck("C22").echo()
                .text("Walk your king to the centre of the star map, d5 or e5, within 18 turns. Don't get checkmated on the way.")
                .say("The floor of the orrery is a map of the sky, and the great machine only turns when a king stands at its centre. Ilen's astronomers will not make it easy.", "Your king is the piece that must travel. Clear the way with the rest, and watch for Shadow Clones appearing next to his path.");
            B("si-library", "si", "easy").t("The Star Library").goal("rout", 28)
                .board("kh8 nc6 pa6 ph6").opp("C21").deck("C17").echo()
                .text("Clear the library: capture every enemy piece except the king within 28 turns.")
                .say("The librarians have rewritten every star chart to show the same ending, and they defend their lies with stolen runes.", "Mimic turns a pawn into a copy of an enemy piece standing next to it, and Shadow Clone doubles a piece. Chase the knight down first.");
            B("si-pilgrims", "si", "medium").t("The Pilgrims' Stair").goal("survive", 12)
                .board("ke8 qd8 nb8 rh8 pd7 pe7").opp("C06").deck("C17", "C21").echo()
                .text("Hold the stair: don't get checkmated for 12 turns.")
                .say("Ilen's pilgrims come down the last stair in a flood, every one of them sure they have seen how this ends.", "Illusion lets a pawn move like a queen for a turn. Keep your king away from open lines.");
            B("si-vision", "si", "easy").t("The Vision in the Stone").goal("queen", 18)
                .board("kh8 ng6 pe6 pf7 pb6").opp("C22").deck("C21").echo()
                .text("Make the vision come true: get one of your pawns to the far side of the board within 18 turns.")
                .say("The stone showed you a pawn crowned on the far side of a board, and a queen where a pawn had been. Ilen's watchers want that future smashed.", "Petrify their knight before it can catch your runner. And keep your pieces away from their pawns: Mimic copies what stands next to it.");
            B("si-boss", "si", "hard").t("The Observatory").goal("mate", 0).oppAttune("si")
                .board("ke8 qd8 rh8 bc8 bf8 pa7 pb7 pc7 pd7 pe7 pf7 pg7").opp("C22").deck("C06", "C17", "C21").echo()
                .text("Checkmate Seer Ilen. There is no turn limit.")
                .say("The Guardian of Sight faces you with her army (all of it on Hard). Her own runes fled her, so she fights with the twisted Transformation runes the traitor gave her: your runes. She is still bound to Sight at heart, so they are never empowered for her.", "Revelation ends her Transformation tricks, and Unveil shows you what she is holding. See her plan before she makes it.");

            // ===== Chapter 9: The Crimson Fields (Blood). Marshal Vey holds the twisted Fortune runes =====
            B("bl-ford", "bl", "easy").t("The Red Ford").goal("take:c5,f5", 22)
                .board("kg8 nc5 nf5 pf7 pg7 ph7").opp("C39").deck("C41")
                .text("Capture both outriders (the knights on c5 and f5) within 22 turns.")
                .say("Two outriders hold the ford across the river. On the Crimson Fields every soldier carries your twisted Fortune runes now, and luck has made them reckless.", "Tithe pays them a rune for every capture. Don't offer cheap trades.");
            B("bl-trench", "bl", "easy").t("The Long Trench").goal("rout", 26)
                .board("kg8 rd8 pc6 pd6 pe6 pf6").opp("C41").deck("C40")
                .text("Take the trench: capture every enemy piece except the king within 26 turns.")
                .say("A line of red-sashed soldiers has held the same trench for a month. They don't remember why. They only remember that they mustn't leave it.", "Their pawns stand shoulder to shoulder. Break the chain from the side, where only one of them guards another.");
            B("bl-standard", "bl", "medium").t("The Lost Standard").goal("reach:h3>h8,g8", 18)
                .board("Rh3 kb8 rc8 bg7 ne5 pa7 pb7 pf6").opp("C42").deck("C39")
                .text("Carry the standard: bring your rook on h3 to h8 or g8 within 18 turns. If it is captured, you lose.")
                .say("Somewhere in no man's land lies the old banner both armies fought under, before the war split them in two. Carry it to the hill, and both sides will see it.", "Their bishop watches h8 and their rook watches the back rank. Block one, chase the other.");
            B("bl-hospital", "bl", "easy").t("The Field Hospital").goal("survive:e3", 12)
                .board("Ne3 kg8 qd8 rf8 nc6 pf7 pg7 ph7").opp("C40").deck("C41")
                .text("Protect the surgeon, your knight on e3, for 12 turns, and don't get checkmated.")
                .say("Raiders are coming for the field hospital, and for Surgeon Ada, who has been patching up both armies for a month without asking whose side anyone was on.", "Gamble can hand them a whole new set of runes at once. Keep the surgeon guarded twice.");
            B("bl-deserters", "bl", "medium").t("The Deserters' Camp").goal("take:a8,h8", 26)
                .board("kg8 ra8 rh8 pa7 pf7 pg7 ph7").opp("C15").deck("C39")
                .text("Capture both deserter captains (the rooks on a8 and h8) within 26 turns.")
                .say("Deserters from both armies have dug in together in the old quarry, and they have their own captains now.", "Knight's Debt can leave you owing them a piece. Take the rooks before the debt comes due.");
            B("bl-boss", "bl", "hard").t("The Marshal's Hill").goal("mate", 0).oppAttune("bl")
                .board("ke8 qd8 ra8 rh8 nb8 bc8 bf8 pa7 pb7 pc7 pd7 pe7 pf7 pg7 ph7").opp("C40").deck("C39", "C41", "C42", "C15")
                .text("Checkmate Marshal Vey. There is no turn limit.")
                .say("The Guardian of Blood faces you with his army (all of it on Hard). His own runes fled him, so he fights with the twisted Fortune runes the traitor gave him: your runes. He is still bound to Blood at heart, so they are never empowered for him.", "Fortune refills his hand, again and again. Make every one of your sacrifices count for more than a card.");

            // ===== Chapter 10: The Hollow Throne (Void). Warden Nera holds the twisted Time runes, and Varrick Morne holds the throne =====
            B("vo-avenue", "vo", "easy").t("The Avenue of Kings").goal("rout", 28)
                .board("kh8 nc6 bf5 pa6").opp("C13").deck("C05").echo()
                .text("Clear the avenue: capture every enemy piece except the king within 28 turns.")
                .say("The great avenue of Highmere is lined with the statues of your ancestors, and Morne's guards hold it. They carry your twisted Time runes.", "Echo Strike lets a piece move twice the same way. Count every line two steps further.");
            B("vo-archive", "vo", "easy").t("The Burning Archive").goal("survive", 12)
                .board("ke8 qd8 ra8 nb8 pd7 pe7").opp("C05").deck("C13", "C02").echo()
                .text("Hold the archive: don't get checkmated for 12 turns.")
                .say("Morne's men are burning the royal archive, page by page, and they would like to burn you with it.", "Double Time gives them two moves in a turn. Leave no square two moves away from mate.");
            B("vo-bridge", "vo", "medium").t("The Bridge of Hours").goal("reach:d3>g8,h7", 18)
                .board("Bd3 kb8 rc8 nc6 be7 pa7 pb7 pf6 pg6").opp("C02").deck("C13", "C24").echo()
                .text("Get your bishop on d3 across the bridge, to g8 or h7, within 18 turns. If it is captured, you lose.")
                .say("Archmage Pellam, the last of the palace's rune-scholars, is your bishop on d3. He knows the old words that open the Rune Hall, and he must reach it alive.", "Rewind can undo your best move. Have a second route ready.");
            B("vo-treasury", "vo", "easy").t("The Royal Treasury").goal("take:b7,g7", 22)
                .board("kd8 bb7 bg7 pc6 pf6").opp("C24").deck("C13").echo()
                .text("Capture the two treasury wardens (the bishops on b7 and g7) within 22 turns.")
                .say("Two wardens guard what is left of the royal treasury. Morne has been paying his guards from it all month.", "Resurrection can bring back a warden you have already taken. Take them both, quickly.");
            B("vo-court", "vo", "medium").t("The Chancellor's Court").goal("mate", 44)
                .board("kg8 rf8 nd7 be7 pa7 pf7 pg7 ph7").opp("C02").deck("C05", "C24").echo()
                .text("Checkmate Chancellor Varrick Morne within 44 turns.")
                .say("Varrick Morne sits on your throne, surrounded by his court. He holds Time runes he was never meant to have.", "He will Rewind your best move and Resurrect his fallen. Strike when his hand is empty.");
            B("vo-boss", "vo", "hard").t("The Hollow Throne").goal("mate", 0).oppAttune("vo")
                .board("ke8 qd8 rh8 ng8 bc8 bf8 pa7 pb7 pc7 pd7 pe7 pf7 pg7 ph7").opp("C13").deck("C02", "C05", "C16", "C24").echo()
                .text("Checkmate Warden Nera. There is no turn limit.")
                .say("The Guardian of Void faces you with her army (all of it on Hard). Her own runes fled her, so she fights with the twisted Time runes the traitor gave her: your runes. She is still bound to Void at heart, so they are never empowered for her.", "Her Temporal Anchor can freeze every piece but your king for a whole turn. Absorb and Blitz Counter are your answer: cancel the rune that matters.");

            // ===== Chapter 11: The Court of Strings (Dominion), a mirror match against Queen Marisande =====
            B("dm-gate", "dm", "easy").t("The Marionette Gate").goal("take:d5", 22)
                .board("kg8 nd5 pf7 pg7 ph7").opp("C51").deck("C54")
                .text("Capture the gate puppet (the knight on d5) within 22 turns.")
                .say("A puppet knight on strings guards the gate of the Court. Marisande's servants fight with Dominion runes: they can move your pieces as if they were theirs.", "Charm can walk one of your pawns or knights out of place. Keep them guarded, so a charmed piece doesn't leave a hole.");
            B("dm-ballroom", "dm", "easy").t("The Endless Ball").goal("survive", 12)
                .board("ke8 qd8 nb8 rh8 pd7 pe7").opp("C54").deck("C51")
                .text("Keep dancing: don't get checkmated for 12 turns.")
                .say("The dancers of the Endless Ball have been dancing for a thousand years. They don't want you to stop either.", "Mass Hysteria swaps two of their pieces at once. A defender can become an attacker in a single turn.");
            B("dm-strings", "dm", "medium").t("Cutting the Strings").goal("reach:e4>c8,d8,e8,f8", 22)
                .board("Ne4 kb8 rh8 bd7 pa7 pb7 pc7 pf6").opp("C53").deck("C51")
                .text("Bring your knight on e4 to c8, d8, e8 or f8 within 22 turns. If it is captured, you lose.")
                .say("High above the stage, the strings of every puppet in the Court are tied to one great beam. Your knight is Pip, the puppet boy you cut loose, and he knows the way up.", "Their rook guards the whole top row, so deal with it before the last jump. And Puppet can drag your knight backwards: have two ways up.");
            B("dm-puppets", "dm", "easy").t("The Puppet Guard").goal("rout", 26)
                .board("kh8 nc6 pa6 pg6").opp("C52").deck("C51")
                .text("Cut every puppet loose: capture every enemy piece except the king within 26 turns.")
                .say("The Queen's guard are puppets on golden strings, and they never tire.", "Turncoat can steal a pawn, knight or bishop that stands next to two of their pieces. Don't crowd them.");
            B("dm-mirror", "dm", "easy").t("The Hall of Strings").goal("queen", 18)
                .board("kh8 ng6 pe6 pf7").opp("C51").deck("C54")
                .text("Get one of your pawns to the far side of the board within 18 turns.")
                .say("In the Hall of Strings the dancers' strings hang down to the floor. Walk a pawn through them to the far wall, and every string in the hall snaps.", "Charm can push your pawn the wrong way. Keep two pawns running.");
            B("dm-boss", "dm", "hard").t("The Puppet Throne").goal("mate", 0)
                .board("ke8 qd8 rh8 ng8 bc8 bf8 pa7 pb7 pc7 pd7 pe7 pf7 pg7 ph7").opp("C51").deck("C52", "C53", "C54", "C55")
                .text("Checkmate Queen Marisande. There is no turn limit.")
                .say("The Queen of Strings faces you with her army (all of it on Hard), and every rune of Dominion.", "She can take your pieces from you. Keep your king's neighbours few and well guarded, and save Crown of Command for when her queen comes close.");

            // ===== Chapter 12: The Barrowlands (Necromancy), a mirror match against the Bone Abbot =====
            B("nc-graveyard", "nc", "easy").t("The Restless Graveyard").goal("take:c6,f6", 26)
                .board("kg8 nc6 nf6 pg7").opp("C57").deck("C56")
                .text("Lay the two grave knights to rest (the knights on c6 and f6) within 26 turns.")
                .say("Two dead knights ride between the gravestones. The Abbot's servants fight with Necromancy: their dead come back, and walls of bone rise out of the ground.", "Bone Wall can block your attack for three turns. Go around it, or wait it out.");
            B("nc-ossuary", "nc", "easy").t("The Ossuary").goal("survive", 12)
                .board("ke8 qd8 rh8 nb8 pd7 pe7").opp("C56").deck("C57")
                .text("Hold out among the bones: don't get checkmated for 12 turns.")
                .say("The walls of the ossuary are made of skulls, and the skulls are watching.", "Every pawn that falls, on either side, can rise again for them. Don't feed them pawns.");
            B("nc-crypt", "nc", "easy").t("The Crypt of Kings").goal("rout", 26)
                .board("kh8 nd6 pa6 pg6").opp("C58").deck("C57")
                .text("Clear the crypt: capture every enemy piece except the king within 26 turns.")
                .say("Kings of the old Barrow Kingdom lie here, and the Abbot has woken their guards.", "Soul Harvest turns their captures into new pawns. Trade nothing you don't have to.");
            B("nc-procession", "nc", "medium").t("The Funeral Procession").goal("mate", 34)
                .board("kg8 rf8 nd7 pa7 pb7 pf7 pg7 ph7").opp("C59").deck("C56", "C57")
                .text("Checkmate the Sexton of the Dead within 34 turns.")
                .say("A procession of the dead winds through the Barrowlands, led by the Sexton, who has buried the same coffin every night for a thousand years.", "Army of the Dead can fill their second rank with pawns in a single turn. Strike before the dead close ranks.");
            B("nc-lantern", "nc", "easy").t("The Ghost Lantern").goal("reach:d3>g8,h7", 18)
                .board("Bd3 kb8 rc8 nc6 pa7 pb7 pf6 pg6").opp("C57").deck("C56")
                .text("Carry the ghost lantern: bring your bishop on d3 to g8 or h7 within 18 turns. If it is captured, you lose.")
                .say("Widow Ash's lantern can light the way out of the Barrowlands for every lost soul, if someone carries it to the top of the old watchtower.", "Bone Wall can close the bishop's diagonal. Keep a second line ready.");
            B("nc-boss", "nc", "hard").t("The Bone Cathedral").goal("mate", 0)
                .board("ke8 qd8 rh8 ng8 bc8 bf8 pa7 pb7 pc7 pd7 pe7 pf7 pg7 ph7").opp("C57").deck("C56", "C58", "C59", "C60")
                .text("Checkmate the Bone Abbot. There is no turn limit.")
                .say("The Bone Abbot faces you with his army (all of it on Hard), and every rune of Necromancy.", "Everything you lose, he can raise against you. Lose as little as you can, and win quickly.");

            // ===== The Dark King: a bonus for winning every chapter on Hard =====
            B("dk-boss", "dk", "hard").t("The Dark King").goal("mate", 0).oppAttune("all")
                .board("ke8 qd8 ra8 rh8 nb8 ng8 bc8 bf8 pa7 pb7 pc7 pd7 pe7 pf7 pg7 ph7")
                .text("Checkmate the Dark King. There is no turn limit.")
                .say("The traitor, at last, on a throne of black glass. A full army, every rune in the kingdom except the ancient ones, and every one of them always empowered.", "You hold every rune too, and the ancients are yours alone. Save Absorb and Blitz Counter for the runes that would end you.");

            // ===== Chapter 4: The Clockwork Abbey (Time), a mirror match =====
            B("ti-cloister", "ti", "easy").t("The Looping Cloister").goal("reach:c3>e8,f8,g8,h8", 18)
                .board("Nc3 kc8 rd8 bd6 pa7 pb7 pc7 pe6 pf7").opp("C13").deck("C02")
                .text("Lead the knight on c3 out of the loop: bring it to e8, f8, g8 or h8 within 18 turns. If it is captured, you lose.")
                .say("A sacristan has walked the cloister for a month, always on the same path, and so has everyone who followed him in. One of them is your knight. Break the loop: get him to the far corner of the cloister.", "Echo Strike repeats a move, so his rook can cover two lines in one turn. Plan your knight's route two jumps ahead.");
            B("ti-belfry", "ti", "easy").t("The Silent Belfry").goal("rout", 26)
                .board("kg8 ra8 bd6 pf6 ph6").opp("C02").deck("C05")
                .text("Drive every bell-ringer out of the tower: capture every enemy piece except the king within 26 turns.")
                .say("Two bell-ringers hold the belfry, and they've cut the bell ropes so the hours can never be rung. Take back the tower.", "They can Rewind one of your moves. Don't throw everything into a single blow.");
            B("ti-workshop", "ti", "medium").t("Brother Cog's Workshop").goal("survive:d3", 10)
                .board("Bd3 kg8 rf8 nb8 nd7 pf7 pg7 ph7").opp("C13").deck("C02")
                .text("Keep Brother Cog, your bishop on d3, alive for 10 turns, and don't get checkmated.")
                .say("Prior Tobias's men want the clockmaker, not you. Every morning for a month, they've found him.", "Echo Strike lets a knight repeat its jump in one turn. Look two equal jumps ahead, and take the knights when they come close.");
            B("ti-orchard", "ti", "easy").t("The Orchard of Hours").goal("survive", 12)
                .board("ke8 qd8 nb8 rh8").opp("C05").deck("C13")
                .text("Hold out in the orchard: don't get checkmated for 12 turns.")
                .say("In the abbey orchard the same apple falls from the same branch every minute, and the abbey's gardeners come at you with every tool they have. Hold on until the bell rings.", "Double Time gives them two moves in one turn. Leave no square that is two moves from mate.");
            B("ti-works", "ti", "medium").t("The Clockworks").goal("mate", 36)
                .board("kg8 rf8 nd7 pa7 pb7 pc7 pe6 pf7 pg7 ph7").opp("C13").deck("C05", "C02")
                .text("Checkmate the Clockwork Prior within 36 turns.")
                .say("Deep in the abbey the great clock turns, guarded by the Clockwork Prior and his brothers, all moving exactly in time.", "His moves can echo and double, and he can take back one of yours. Keep threats coming from more than one side.");
            B("ti-boss", "ti", "hard").t("The Clock Tower").goal("mate", 0)
                .board("ke8 qd8 rh8 ng8 bc8 bf8 pa7 pb7 pc7 pd7 pe7 pf7 pg7 ph7").opp("C13").deck("C05", "C02", "C24", "C16")
                .text("Checkmate Brother Hours. There is no turn limit.")
                .say("The Guardian of Time faces you with his army (all of it on Hard), and every rune of his school.", "He can freeze you for a turn, take back your moves and raise his fallen. Strike when his hand is empty.");

            // ===== Chapter 5: Port Gilt (Fortune), a mirror match. In the small battles both sides share a few useful runes; the Dice Queen is all against all =====
            B("fo-tables", "fo", "easy").t("The Card Tables").goal("take:c5,e5", 28)
                .board("kg8 bc5 ne5 pf7 pg7 ph7").opp("C39").deck("C41").both("C23", "C01", "C06", "C13")
                .text("Drive off the two card sharps (the bishop on c5 and the knight on e5) within 28 turns.")
                .say("Two card sharps run the tables on the quay, and they play for runes. Along with their Fortune runes they carry a few useful ones from other schools, and so do you.", "A sharp who draws two runes may suddenly have an answer. Don't hand them cheap captures.");
            B("fo-galley", "fo", "easy").t("The Debtors' Galley").goal("queen", 20)
                .board("kg7 nc6 pf6 pg6 ph6").opp("C41").deck("C39").both("C01", "C12", "C06", "C05")
                .text("Get one of your pawns to the far side of the board within 20 turns.")
                .say("The rowers chained in the Debtors' Galley owe the House more than they will ever earn. Break through the guards: one pawn across the deck, and the chains come off.", "The guards draw a rune whenever they capture. Don't hand them free captures on the way.");
            B("fo-auction", "fo", "easy").t("The Auction House").goal("survive", 12)
                .board("ke8 qd8 ng8 ra8").opp("C40").deck("C39", "C41").both("C26", "C23", "C17", "C02")
                .text("Hold out at the auction: don't get checkmated for 12 turns.")
                .say("At the Auction House everything is for sale, including you. The auctioneer's men come for you with everything they have. Hold out until the hammer falls.", "Gamble lets them trade a weak hand for a strong one. Keep your king covered, and don't count on them running out of runes.");
            B("fo-cove", "fo", "medium").t("The Smugglers' Cove").goal("rout", 26)
                .board("kh8 nb6 nd4 bf5 pa5 pg6").opp("C41").deck("C39").both("C25", "C01", "C21", "C13")
                .text("Clear out the smugglers: capture every enemy piece except the king within 26 turns.")
                .say("The smugglers owe the House everything they have, and they fight like it. Both sides carry the same few runes from other schools.", "Don't trade pieces cheaply: every capture feeds their hand. Go after the knights first: once they're gone, the rest can't run far.");
            B("fo-vault", "fo", "medium").t("The Counting House").goal("mate", 44)
                .board("kg8 rf8 nc6 pa7 pb7 pc7 pd6 pf7 pg7 ph7").opp("C39").deck("C42", "C41", "C15").both("C01", "C12", "C06", "C05")
                .text("Checkmate Croupier Lucan within 44 turns.")
                .say("Croupier Lucan guards the House's vault, where every wager in Port Gilt ends up. He also carries a few useful runes from other schools, the same ones you do.", "Knight's Debt can cost you a piece. Trade off his best pieces before his hand fills up.");
            B("fo-boss", "fo", "hard").t("The House of Chance").goal("mate", 0)
                .board("ke8 qd8 rh8 ng8 bc8 bf8 pa7 pb7 pc7 pd7 pe7 pf7 pg7 ph7").opp("C40").deck("C39", "C41", "C15", "C42", "C25", "C07", "C13").allRunes()
                .text("Checkmate the Dice Queen. There is no turn limit.")
                .say("All against all: you play with every rune you have gathered, from Destruction to Fortune, and so does the Dice Queen. Nobody is attuned, except on Hard, where she is attuned to Fortune and you are not. She faces you with her army (all of it on Hard).", "Both decks hold the same runes, so count what has been played. When she gambles, she may be holding anything.");

            // ===== Chapter 1: The Ashen Marches (Destruction) =====
            B("de-b1", "de", "easy").t("The Old Stone Bridge").goal("queen", 20)
                .board("kh8 pf6 pg6 ph6")
                .text("Get one of your pawns to the far side of the board within 20 turns.")
                .say("Gorran's bandits hold the bridge. Push past them: one pawn across, and the road is yours.", "Push your pawns together, so each protects the next.");
            B("de-mill", "de", "easy").t("The Old Mill").goal("take:c5,e5", 18)
                .board("kg8 nc5 ne5 pf7 pg7 ph7")
                .text("Drive off the two raiders (the knights on c5 and e5) within 18 turns.")
                .say("Two of Gorran's riders are looting what is left of Emberfall's mill.", "Knights can't fight a wall of pawns that protect each other.");
                        B("de-b2", "de", "easy").t("Wolf Ridge").goal("take:c6,f6", 20)
                .board("ke8 nc6 nf6 pd7 pe7")
                .text("Hunt down both ash wolves (the knights on c6 and f6) within 20 turns.")
                .say("Wolves made of cinder and smoke prowl the ridge. Two lead the pack.", "Knights hate being chased by pawns. Take away their squares.");
            B("de-b3", "de", "medium").t("Gorran's Camp").goal("take:a8", 25)
                .board("kg8 ra8 nb8 pa7 pb7 pf7 pg7 ph7")
                .text("Capture Gorran's war banner (the rook on a8) within 25 turns.")
                .say("The bandit chief Gorran Half-Coin guards his banner in the corner of his camp.", "Open a file toward a8, and use your runes on the pawns that shield it.");
            B("de-boss", "de", "medium").t("Kaelor's Forge").goal("mate", 0)
                .board("ke8 rh8 nb8 bf8 pa7 pb7 pc7 pd7 pe7").opp("C28").deck("C25", "C27")
                .text("Checkmate Kaelor the Ember-Warden. There is no turn limit.")
                .say("The Guardian of Destruction waits in his burning forge, with runes of his own.", "Trade pieces only when it opens his king.");
        }
    }

    // ---------------- The adventure's puzzles, one per rune, in discovery order ----------------
    // Boards: upper case = White (you), lower case = Black; letter + square (P = pawn). Hands and decks list rune ids.
    static class Puzzles {
        static Adventure.Puzzle P(String rune) { return Adventure.P(rune); }
        static Adventure.Puzzle X(String rune, int step) { return Adventure.X(rune, step); }

        // practice: easy, medium, hard for each rune
        static void practice() {
            // ----- Meteor -----
            X("C25", 1).t("Out of Reach").goal("take:e5", 1).board("Kg1 Pe4 kg8 pe5 pd6 pa7")
                .say("Your own pawn can't capture straight ahead. Meteor doesn't care.", "Meteor hits any enemy pawn on d4, e4, d5 or e5.");
            X("C25", 2).t("The Pawn Fork").goal("survive:d3,f3", 1).board("Kg1 Bd3 Nf3 Pa2 kg8 pe4 pd5 pa7")
                .say("One black pawn attacks both your bishop and your knight, and taking it loses a piece.", "Remove the fork itself.");
            X("C25", 3).t("Wider Strike").goal("survive:b2,d2", 1).board("Ke1 Rb2 Qd2 kh8 pc3 pd4 pb6 pg7 ph7 pa7").attune("de")
                .say("You are attuned to Destruction here, so Meteor is empowered: it reaches all sixteen central squares, c3 to f6.", "The forking pawn is outside the four centre squares, but not outside the sixteen.");
            // ----- Chain Blast -----
            X("C27", 1).t("Two for One").goal("take:d5,e5", 1).board("Kg1 Rd1 kg8 pd5 pe5 pa7")
                .say("Capture one pawn and the blast takes its neighbour.", "Take the d5 pawn.");
            X("C27", 2).t("Stop the Runner").goal("take:b2", 1).board("Kg1 Bf6 kh8 pb2 nc3 pg7 ph7 pa7")
                .say("A black pawn is one step from becoming a queen, and you can't reach it.", "What stands right next to it, that you can capture?");
            X("C27", 3).t("Clear the Nest").goal("take:c6,b6,c5,d6", 1).board("Kg1 Ba4 kh8 nc6 pb6 pc5 pd6 ph7").attune("de")
                .say("You are attuned to Destruction here: an empowered Chain Blast destroys every enemy pawn next to the captured square.", "Capture the knight in the middle.");
            // ----- Sunder -----
            X("C26", 1).t("Caught Moving").goal("take:g8", 1).board("Kg1 Pa2 kc8 ng8 pa7").script("move g8 f6")
                .say("Sunder destroys the pawn or knight your opponent just moved.", "Watch which piece moves.");
            X("C26", 2).t("Royal Fork").goal("survive:a1", 1).board("Ke1 Ra1 Pf2 kg8 nd4 pa7").script("move d4 c2")
                .say("A knight forks your king and rook. Escaping the check would cost the rook.", "A rune that removes the checking piece gets you out of check.");
            X("C26", 3).t("The Late Bishop").goal("mate", 1).board("Kg1 Rd1 Pf2 Pg2 Ph2 kg8 bb4 pf7 pg7 ph7").script("move b4 f8").attune("de")
                .say("You are attuned to Destruction here, so Sunder is empowered and can also destroy a bishop.", "Black's bishop rushed back to block your rook.");
            // ----- Firestorm -----
            X("C28", 1).t("Burn the File").goal("take:e5,e6", 1).board("Kg1 kg8 pe5 pe6 pa7")
                .say("Firestorm burns every pawn on one file.", "Both pawns share a file.");
            X("C28", 2).t("Pawn at the Gate").goal("take:f2", 1).board("Kg1 Pa2 kg8 pf2 qf8 pa7")
                .say("A black pawn checks your king, and the queen behind it stops you taking it.", "You may cast an instead-of-move rune in check, if it ends the check.");
            X("C28", 3).t("The Right File").goal("mate", 2).board("Kf1 Nc1 Rd1 Re1 Pd2 Pe2 Bc4 Ph6 kh8 ph7 pd7 pe7 nb6 pa7")
                .say("Two rooks, two blocked files. Burn the wrong one and Black will close it again.", "Which file can the black knight reach?");
            // ----- Vengeance -----
            X("C19", 1).t("Greedy Queen").goal("take:b4", 1).board("Kg1 Pb2 kg8 qb4 pa7").script("move b4 b2")
                .say("Black's queen is about to grab a pawn.", "Answer the capture straight away.");
            X("C19", 2).t("Last Line").goal("survive", 1).board("Kg1 Rd1 Pf2 Pg2 Ph2 kg8 rd8 rd7 pf7 pg7 ph7").script("move d7 d1")
                .say("Black takes your rook with check, and a second rook waits behind it.", "Remove the checking rook, then make sure the second one can't do the same.");
            X("C19", 3).t("The Wrong Target").goal("mate", 1).board("Kg1 Rd1 Pa2 Pf2 Pg2 Ph2 kg8 qa5 ne6 pf7 pg7 ph7").script("move a5 a2")
                .say("Black's queen takes a pawn. You may destroy any piece in return, and the queen is very tempting.", "Which black piece guards d8?");
            // ----- Guardian -----
            X("C30", 1).t("Close Ranks").goal("survive:f2,h2", 1).board("Kg1 Rf2 Bh2 Pa2 kh8 pg3 ph4 pf7 pg7 ph7 pa7")
                .say("A black pawn attacks two of your pieces, both standing next to your king.", "Keep them close to the king, and they're safe.");
            X("C30", 2).t("Untouchable").goal("mate", 1).board("Kf6 Qg1 kh8 ra7")
                .say("Queen to g7 would be mate, if the rook couldn't take her. Your king stands right beside g7.", "Pieces next to your king can't be captured.");
            X("C30", 3).t("The Long Reach").goal("survive:c1,g3", 1).board("Ke1 Rc1 Bg3 Pa2 kh8 ne2 pd3 pc7 pg7 ph7 pa7").attune("pr")
                .say("You are attuned to Protection here: an empowered Guardian protects your pieces within two squares of your king.", "Rook and bishop are both two squares from your king.");
            // ----- Ward -----
            X("C31", 1).t("Fireproof").goal("survive:e4,e5", 1).board("Ke1 Pe4 Pe5 Pa2 kg8 pa7").opp("C28")
                .say("Black holds a Firestorm, and both your pawns stand on the e-file.", "Raise your ward before Black's turn.");
            X("C31", 2).t("Two Threats").goal("survive:d4,f3", 1).board("Kg1 Pd4 Nf3 Pa2 kg8 pd5 pe4 pa7").opp("C25")
                .say("Black's pawn attacks your knight, and Black holds a Meteor for your d4 pawn.", "A ward before your move, then save the knight.");
            X("C31", 3).t("Double Ward").goal("survive:d4", 2).board("Ke1 Pd4 Pa2 kg8 pd5 pa7").opp("C25", "C28").attune("pr")
                .say("You are attuned to Protection here: an empowered Ward stops the next two Destruction runes. Black holds two, and has two turns to use them.", "One ward, cast once, is enough this time.");
            // ----- Armor of Fate -----
            X("C11", 1).t("Iron Queen").goal("mate", 1).board("Kg1 Qd1 Pf2 Pg2 Ph2 kh8 rb8 pg7 ph7")
                .say("Queen to d8 is check, but the black rook would take her.", "Make her impossible to capture first.");
            X("C11", 2).t("Fearless Knight").goal("take:a7", 2).board("Ke1 Nd4 Pa2 ke7 qa7 pd7 ph7")
                .say("One knight jump forks the king and queen, but a pawn guards that square.", "Armour the knight, then fork.");
            X("C11", 3).t("The Trapped Bishop").goal("survive:a7", 2).board("Kg1 Ba7 Pa2 kh8 ra8 pb6 pc7 pg7 ph7").attune("pr")
                .say("You are attuned to Protection here: an empowered Armor of Fate lasts through two of your opponent's turns. Your bishop is trapped.", "Nothing can rescue it. Make it last.");
            // ----- Sanctuary -----
            X("C29", 1).t("The Middle Ground").goal("survive:c4,e4", 1).board("Kg1 Nc4 Be4 Pd3 kg8 pd5 pc6 pf7 pg7 ph7")
                .say("A pawn forks your knight and bishop. They aren't next to each other, but something stands between them.", "Choose your centre carefully.");
            X("C29", 2).t("Holy Ground").goal("mate", 1).board("Kg1 Qd1 Pc7 Pf2 Pg2 Ph2 kh8 ra8 pg7 ph7")
                .say("Black's rook guards the back rank. Your pawn on c7 is closer than it looks.", "A sanctuary around c7 reaches d8 and c8.");
            X("C29", 3).t("Hold the Line").goal("survive:c3,d3,e3", 2).board("Kg1 Rc3 Nd3 Be3 Pa2 kg8 pd4 pc4 pe4 pf7 pg7 ph7").attune("pr")
                .say("You are attuned to Protection here: an empowered Sanctuary lasts two of your opponent's turns. Three of your pieces are surrounded.", "One centre can cover all three, if they stay close together.");
            // ----- Sacrificial Shield -----
            X("C04", 1).t("Bitter Prize").goal("take:f8", 1).board("Kg1 Nf3 Pa2 kg8 rf8 pa7").script("move f8 f3")
                .say("Black's rook wants your knight.", "Let Black take it. The shield is sprung afterwards, before Black's turn ends.");
            X("C04", 2).t("Shield, Then Sword").goal("mate", 1).board("Kg1 Rd1 Pf2 Pg2 Ph2 kg8 qb6 ng4 pf7 pg7 ph7").script("move b6 f2")
                .say("Black's queen, backed by the knight, is about to take your f2 pawn with check.", "If the queen never survives her capture, what is left to stop your rook?");
            X("C04", 3).t("Double Trouble").goal("take:c8,e8", 1).board("Kg1 Nc3 Ne3 Pa2 kg8 rc8 re8 pa7").opp("C05").script("move c8 c3", "card C05", "move e8 e3").attune("pr")
                .say("You are attuned to Protection here: an empowered Sacrificial Shield destroys every enemy piece that captured one of yours this turn. Black plans two captures in one turn.", "Wait until both captures are made.");

            // ===== Space =====
            // ----- Warp Step -----
            X("C01", 1).t("Over the Knight").goal("mate", 1).board("Kg1 Re6 Pa2 kg8 ne7 pf7 pg7 ph7")
                .say("Rook to e8 would be mate, but a black knight blocks the file.", "A rook that moves like a knight can reach the back rank another way.");
            X("C01", 2).t("The Bishop's Fork").goal("take:a8", 2).board("Kg1 Be3 Pa2 Pb2 kg8 ra8 pa6 pg7 ph7")
                .say("Your bishop can't reach the long diagonal in one move. A knight could.", "Land with check, and the rook in the corner can't run.");
            X("C01", 3).t("A Quiet Move First").goal("mate", 2).board("Ke1 Rd5 Be7 Nf7 kh7 nb5")
                .say("Two turns. The black king has only a few squares left.", "Guard g8 first. Then let the bishop leap there.");
            // ----- Phase Shift -----
            X("C07", 1).t("Through the Pawn").goal("mate", 1).board("Kc2 Rh2 Bf6 kg8 pf7 ph7 pf5")
                .say("Your bishop already guards g7 and h8. Only a pawn stands between your rook and the king.", "Jump the h-pawn.");
            X("C07", 2).t("The Trapped Rook").goal("survive:a7", 1).board("Kc2 Ra7 kb8 pa6 pb7 pc7 nf4 ng6")
                .say("Your rook has strayed into the black king's corner, and every way out is covered.", "Every way out except one: the way through.");
            X("C07", 3).t("The Crowded Diagonal").goal("mate", 1).board("Ke1 Qd5 kc8 pd7 pc6 pc7 nb4 nb7").attune("sp")
                .say("You are attuned to Space here: an empowered Phase Shift jumps over any number of pieces. The black king is shut in by its own army.", "The long diagonal ends in a corner next to the king.");
            // ----- Empower -----
            X("C03", 1).t("One Step Further").goal("mate", 1).board("Kg1 Pb6 Pf2 Pg2 Ph2 kg8 pf7 pg7 ph7")
                .say("The black king is stuck behind its own pawns. Your pawn is two squares from becoming a queen.", "Move it once, then take the extra step.");
            X("C03", 2).t("Hit and Run").goal("take:a7", 1).board("Kc1 Rb6 kc7 pc5 nh5 ba7")
                .say("The black bishop on a7 is out of your rook's reach.", "Check first, then step.");
            X("C03", 3).t("The Long Walk").goal("mate", 1).board("Kf2 Rd7 Pg7 kc8").attune("sp")
                .say("You are attuned to Space here: an empowered Empower gives two extra steps. Promoting on g8 isn't mate, because the king can take your rook.", "Promote, then walk your new queen to protect the rook.");
            // ----- Chasm -----
            X("C23", 1).t("No Way Out").goal("mate", 1).board("Kc2 Rg3 ka8 pa7 pb6")
                .say("Rook to g8 is check, but the king slips out on b7.", "Close the door before you knock.");
            X("C23", 2).t("Break the Ladder").goal("survive", 1).board("Ka1 Pg5 ka8 pa7 rb5 rb4")
                .say("Black's rooks are set for a ladder mate: next turn either one drops to the a-file, and your king has nowhere to run.", "Both rooks need the a-file. One square can stop them both.");
            X("C23", 3).t("The Closing Door").goal("mate", 2).board("Kc2 Ra5 Ba7 Bg6 kg8 ph6")
                .say("Two turns. Your own bishop stands in the rook's way, so Ra8 must wait a turn, and by then the king would slip out.", "A chasm lasts three turns. Close f8 now and send the bishop to guard g7 and h8. Next turn, the rook.");
            // ----- Sudden Swap -----
            X("C12", 1).t("Change of Guard").goal("survive:c5", 1).board("Kc2 Qc5 Be4 kb8 rc8 pb6")
                .say("Your queen is pinned: the rook on c8 is lined up with your king, so she can't leave the c-file. And the pawn on b6 is about to take her.", "Someone else can stand on c5 and block the rook.");
            X("C12", 2).t("Fork in the Road").goal("take:c8", 2).board("Kg1 Be7 Nb1 Pa2 kg8 qc8 pf7 pg7 ph7")
                .say("A knight on e7 would attack the king and the queen at once. Your knight is far away.", "Your bishop is already standing on the right square.");
            X("C12", 3).t("Make Way").goal("mate", 1).board("Kc5 Qg1 Rh7 ka8 pg2").attune("sp")
                .say("You are attuned to Space here: an empowered Sudden Swap lets you move as usual afterwards. Your own king stands in your queen's way on the long diagonal.", "Swap king and queen. From the king's square the queen reaches the back rank, and the rook guards the seventh.");

            // ===== Transformation =====
            // ----- Illusion -----
            X("C06", 1).t("Long Shot").goal("take:f5", 1).board("Kc1 Rh4 Pc2 kd8 pe7 qf5")
                .say("The black queen on f5 is out of your rook's reach. But she stands on the same diagonal as your pawn on c2.", "For one turn, that pawn moves like a queen.");
            X("C06", 2).t("The Long Diagonal").goal("mate", 1).board("Kd1 Rb3 Pd6 Ph3 kh8 ph6 ph7")
                .say("The black king is hemmed in by its own pawns. Your pawn on d6 can't get anywhere near it. Not as a pawn, anyway.", "As a queen it reaches f8 along the diagonal. Landing on the last rank promotes it: choose a queen.");
            X("C06", 3).t("Queen for Two Turns").goal("mate", 2).board("Ka2 Rd5 Pe3 kb8 pb7").attune("tr")
                .say("You are attuned to Transformation here: an empowered Illusion lets your pawn move as a queen this turn and next turn too.", "Take away the king's room on the first turn. Finish on the back rank on the second.");
            // ----- Shadow Clone -----
            X("C17", 1).t("Two Queens").goal("mate", 1).board("Kd1 Qh3 kh8 pg6 ph7")
                .say("Queen takes h7 would be check, but the king just takes her back.", "A clone behind her on the h-file would guard h7.");
            X("C17", 2).t("A Guard on the Seventh").goal("mate", 1).board("Kg1 Rf6 Pe2 kd8 pd6")
                .say("Rook to f8 is check, but the black king escapes along the seventh rank.", "Put a clone where it can watch the seventh rank.");
            X("C17", 3).t("The Lasting Shadow").goal("mate", 1).board("Kc2 Qa1 kh7").attune("tr")
                .say("You are attuned to Transformation here: an empowered clone doesn't fade after its first move, only after its second.", "Clone the queen next to her, then move the clone. The real queen guards it along the long diagonal.");
            // ----- Mimic -----
            X("C21", 1).t("Borrowed Crown").goal("mate", 1).board("Kg1 Rg2 Pg4 kh8 qf5")
                .say("Your rook guards the g-file from behind your pawn. A queen on g7 would be mate, if you had one.", "The black queen is standing right next to your pawn.");
            X("C21", 2).t("Borrowed Horse").goal("take:b8", 2).board("Ke2 Pb6 kf8 pg7 pe6 na5 bb8")
                .say("Your pawn on b6 has a black knight right beside it, and the black king and bishop are a knight's fork apart.", "Become a knight, then jump to d7 with check.");
            X("C21", 3).t("At Arm's Length").goal("mate", 1).board("Kh1 Pb2 Pa7 ka8 qd4").attune("tr")
                .say("You are attuned to Transformation here: an empowered Mimic copies a piece up to two squares away. Your pawn on a7 already guards b8.", "The black queen is two squares from your b2 pawn.");
            // ----- Petrify -----
            X("C22", 1).t("Stone Bishop").goal("survive:a2", 1).board("Kb1 Ba2 kd8 bd5 nb6")
                .say("The black bishop on d5 attacks your bishop on a2. Yours can't take it, because the knight guards d5, and it has nowhere else to go.", "A pawn on d5 wouldn't attack a2 at all.");
            X("C22", 2).t("Nothing in the Way").goal("mate", 2).board("Ka2 Re1 Qf7 kc8 bb6")
                .say("Rook to e8 is check, but the black bishop can block on d8.", "Petrify takes your whole turn. The mate comes on the next one.");
            X("C22", 3).t("Pinned to the Throne").goal("survive:e2", 1).board("Ke1 Qe2 ke8 re7").attune("tr")
                .say("You are attuned to Transformation here: an empowered Petrify turns a rook to stone as well. Your queen is pinned to your king by the rook on e7, and the black king guards it.", "Turn the rook into a pawn, and it no longer attacks your queen.");
            // ----- Wild Growth -----
            X("C20", 1).t("Bloom in Place").goal("mate", 2).board("Kg1 Rd5 Pf7 kh8 ph6")
                .say("Promoting on f8 gives check, but the king slips out to h7.", "A queen that appears on f7 guards g7 and h7. Then your rook can come to the back rank.");
            X("C20", 2).t("The Pinned Rook").goal("take:d4", 2).board("Ke1 Bf1 Pd2 kd7 rd4")
                .say("The black rook on d4 stands on the same file as its own king.", "A queen on d2 pins the rook: it can't leave the file, and taking her costs it its life.");
            X("C20", 3).t("Untouchable").goal("mate", 2).board("Kh2 Rb1 Pe4 ka8 pa7 rc4").attune("tr")
                .say("You are attuned to Transformation here: an empowered Wild Growth's queen can't be captured until your next turn. The black rook on c4 is waiting for anything that appears on e4.", "A queen on e4 gives check along the long diagonal. Black's only answer is to block.");

            // ===== Binding =====
            // ----- Root -----
            X("C32", 1).t("Hold the Knight").goal("mate", 1).board("Ka2 Re3 kh8 pg7 ph7 nc7")
                .say("Rook to e8 would be mate, but the black knight on c7 can jump in the way.", "Hold the knight where it stands.");
            X("C32", 2).t("The Queen's Guard").goal("mate", 1).board("Kf2 Bc5 Rb7 Rf7 kc8 qd8")
                .say("Rook to c7 would be mate, except the black queen would simply take it.", "A rooted queen can't take anything.");
            X("C32", 3).t("Two Turns of Stillness").goal("mate", 2).board("Kg1 Qg3 Rh5 ke8 qe5").attune("bi")
                .say("You are attuned to Binding here: an empowered Root holds a piece for two turns. Queen to g7, then rook to h8, would be mate, but the black queen on e5 guards g7.", "Hold the queen for both of your moves.");
            // ----- Frozen Tide -----
            X("C10", 1).t("No Air").goal("mate", 2).board("Ke1 Rd5 kc8 pa7 pb7 pc7")
                .say("The black king hides behind three pawns. Check it on d8 now and it just takes your rook. Wait a turn, and a pawn steps forward to give it air.", "Freeze the pawns. The king's only move is into the corner.");
            X("C10", 2).t("Rook in the Thicket").goal("survive:a6", 1).board("Kf2 Ra6 kb8 pa5 pb6 pb7 pc7")
                .say("Your rook on a6 is surrounded. The pawn on b7 is about to take it, and every square it could run to is guarded.", "Only pawns can take it.");
            X("C10", 3).t("Frozen Recapture").goal("mate", 1).board("Kh1 Qg6 Bh2 ka8 pa6 pb7").attune("bi")
                .say("You are attuned to Binding here: an empowered Frozen Tide still lets you make your move. Queen takes a6 would be mate, but the pawn on b7 would take her back.", "Freeze the pawns first.");
            // ----- Void Field -----
            X("C14", 1).t("No Castling Today").goal("mate", 2).board("Kd1 Qc1 Ra4 ke8 rh8 ph4")
                .say("Queen to c7 sets up rook to a8 and mate. But the black king would castle out of the way.", "Close the castle gates first.");
            X("C14", 2).t("The Locked Door").goal("mate", 2).board("Ka2 Rd3 Ra7 ke8 rh8 pf6 nh7")
                .say("Your rooks are ready to close in on the back rank, but the black king would castle away to safety.", "With castling forbidden, one rook cuts the king off and the other finishes.");
            X("C14", 3).t("Cut Off").goal("mate", 2).board("Ke1 Qb4 Rc1 Bh2 ke8 rh8 pd6 pe6 pf6")
                .say("Your queen and rook can build a mating net on the back rank, if the king stays where it is.", "Forbid castling, then use the queen to seal the seventh rank.");
            // ----- Snare -----
            X("C33", 1).t("Snared Knight").goal("mate", 1).board("Kc1 Qh5 Bd3 kg8 rf8 nd5 pf7 pg7").script("move d5 f6")
                .say("Your queen and bishop both aim at h7. Black is about to bring the knight to f6, where it guards that square.", "Snare is a reaction: cast it right after the knight lands. A rooted piece guards nothing.");
            X("C33", 2).t("Stopped at the Door").goal("survive", 1).board("Kg1 Pf2 Pg2 Ph2 kg8 ra8 pf7 pg7 ph7").script("move a8 a1")
                .say("The black rook is about to slide down to a1, and that is mate on your back rank.", "A rooted piece gives no check. Snare the rook, then use your move to give your king some air.");
            X("C33", 3).t("The Whole Net").goal("mate", 1).board("Kg1 Re1 Pc5 Pf2 Pg2 Ph2 kg8 ra5 nd6 pf7 pg7 ph7").script("move a5 a8").attune("bi")
                .say("You are attuned to Binding: an empowered Snare also roots every enemy piece next to one of your pawns, knights or bishops. Black's rook is coming home to guard e8, and the knight on d6 guards it too.", "Your little pawn on c5 is standing right next to that knight.");
            // ----- Silence -----
            X("C34", 1).t("No Take-Backs").goal("mate", 1).board("Ka1 Qe2 kh8 pg7 ph7").opp("C02")
                .say("Queen to e8 is mate. But Black holds Rewind, and would simply take your move back.", "Silence them first.");
            X("C34", 2).t("No Revenge").goal("mate", 1).board("Kc1 Qg5 Nh5 kh8 rg8 bh6").opp("C19")
                .say("Queen takes the bishop on h6 with mate. But Black holds Vengeance: lose a piece, and they destroy one of yours. Your queen, for instance.", "Silence them first.");
            X("C34", 3).t("Two Quiet Turns").goal("mate", 2).board("Kg2 Bd1 Qc7 ke8").opp("C02").attune("bi")
                .say("You are attuned to Binding here: an empowered Silence lasts through two of Black's turns. Bishop to h5 with check, then queen to f7, is mate. But Black holds Rewind.", "An ordinary Silence would only cover your first move.");

            // ===== Time =====
            // ----- Echo Strike -----
            X("C13", 1).t("Two Jumps").goal("take:d8", 1).board("Kh2 Qf2 Nf4 kh7 ph6 nd8")
                .say("The black knight on d8 is two knight-jumps away from yours.", "Jump to e6, then let the echo carry the knight the same way again.");
            X("C13", 2).t("Into the Back Rank").goal("mate", 2).board("Kb1 Qc4 Rc6 Ng1 kd8 pc7 pe7")
                .say("Your rook can take on c7, and the echo carries it one more square, to c8 with check.", "Echo Strike can never give checkmate itself. Let it drive the king out, then mate with your queen.");
            X("C13", 3).t("Around the Corner").goal("mate", 1).board("kh8 Kc1 pg6 ph7 Rh3 Rd7").attune("ti")
                .say("You are attuned to Time here: after your move, an empowered Echo Strike lets the same piece move again, any way it likes.", "The h-pawn stops your rook. Find an open file first, then climb it.");
            // ----- Double Time -----
            X("C05", 1).t("One More Move").goal("mate", 1).board("Kc2 Qa6 Rf7 ke8 na7 pc6 pf6")
                .say("Queen to c8 would be mate, but the black knight on a7 guards c8.", "Two moves this turn: remove the guard first.");
            X("C05", 2).t("Queen and Bishop").goal("mate", 1).board("Ka2 Qc4 Bc3 Nb1 kd8 bc8")
                .say("Queen to c6 and bishop to f6 would be mate. That's two moves.", "Double Time gives you both.");
            X("C05", 3).t("The Long Way Round").goal("mate", 1).board("Kc2 Qc4 Nf4 Nf5 kh7 pg5")
                .say("Queen to g7, guarded by your knight on f5, would be mate. But your queen can't reach g7 in one move.", "Find a square from which g7 is one move away.");
            // ----- Rewind -----
            X("C02", 1).t("Take That Back").goal("mate", 1).board("Ka1 Qh6 Rf7 Nc5 ka8 rf2").script("move f2 f7")
                .say("Queen to h8 is mate as long as your rook holds the seventh rank. Black is about to take it.", "Rewind is a reaction: cast it right after Black's move.");
            X("C02", 2).t("Not the Queen").goal("mate", 1).board("Kg1 Qe2 kh8 pg7 ph7 nc3").script("move c3 e2")
                .say("The black knight is about to take your queen, with check.", "Undo it, and your queen still has a back-rank mate.");
            X("C02", 3).t("Borrowed Time").goal("mate", 1).board("Kb1 Qc1 Rg2 kh8 pg6 pa5 ra2").script("move a2 g2").deck("C14", "C05").attune("ti")
                .say("You are attuned to Time here: an empowered Rewind also draws you a card. Black's rook is about to take yours. Your deck holds Void Field on top, then Double Time.", "With Double Time: rook takes g6, then queen to h6.");
            // ----- Resurrection -----
            X("C24", 1).t("Back to Block").goal("survive", 1).board("Kg1 Na4 Ne1 kf8 qa2 re8").script("move e8 e1")
                .say("The black rook is about to take your knight on e1 with check. With the queen guarding the second rank, your king will have nowhere to go.", "The knight can come back, on your back rank, between the rook and your king.");
            X("C24", 2).t("The Guard Returns").goal("survive", 1).board("Kd1 Re4 kd7 pf5 pe6 rg2 rh6").script("move f5 e4")
                .say("Black's pawn is about to take your rook on e4, the one that could still block on e1. Then the black rooks threaten rook to h1 and mate.", "Bring the rook back to guard your first rank.");
            X("C24", 3).t("Queen Again").goal("mate", 1).board("Kd1 Qa2 Re5 kf8 pf7 pg7 be6").script("move e6 a2").attune("ti")
                .say("You are attuned to Time here: an empowered Resurrection brings your piece back and then lets you move. Black's bishop is about to take your queen.", "She returns on b1, which is one move from b8.");
            // ----- Temporal Anchor -----
            X("C16", 1).t("Stay Where You Are").goal("mate", 1).board("Kg1 Qf6 Bh6 kg8 pf7 pg6 ph7 nc7 pa7").script("move c7 e8")
                .say("Queen to g7 is mate, guarded by your bishop. But the black knight is about to jump to e8 and cover that square.", "Temporal Anchor is cast before your opponent moves. The king can still walk, so look where he could go.");
            X("C16", 2).t("Frozen Bishop").goal("mate", 1).board("Kf2 Rb1 Rd4 ka8 bf7").script("move f7 b3")
                .say("Rook to a4 is mate while your other rook holds the b-file. Black's bishop is about to land on b3, where it spoils both.", "Freeze the bishop. The king may shuffle along the a-file, but does that save him?");
            X("C16", 3).t("Before She Arrives").goal("mate", 1).board("Kg2 Qg7 Bf3 Rd1 kb8 pa6 pa7 qc4 nc2").script("move c4 c6")
                .say("Queen to b7, guarded by your bishop, is mate. But the black queen is about to come to c6 to cover b7.", "Anchor them before the queen arrives.");

            // ---- Fortune (Chapter 5) ----
            X("C39", 1).t("Two From the Top").goal("mate", 2).board("Kc2 Ra3 Pc4 kh8 ph7").deck("C14", "C06", "C31")
                .say("Windfall draws 2 runes before your move. Your deck holds Void Field, then Illusion, then Ward.", "Draw, then put your rook on the seventh rank. Next turn, a pawn that moves like a queen finishes it.");
            X("C39", 2).t("Over the Crowd").goal("mate", 2).board("Kg2 Rh1 Rg1 Pe3 kb8").deck("C31", "C07", "C14")
                .say("Your deck holds Ward, then Phase Shift, then Void Field. Your own king stands in front of your rook.", "Draw, then rook to h7. Next turn the other rook jumps over your king.");
            X("C39", 3).t("Deep Pockets").goal("mate", 2).board("Kh1 Rf5 Rc6 ka8").deck("C31", "C14", "C35", "C01").attune("fo")
                .say("You are attuned to Fortune here: an empowered Windfall draws 3 runes, not 2. The one you need is fourth in your deck: Warp Step.", "Three from Windfall, one from your next draw. A rook that moves like a knight can still land on the back rank.");
            X("C40", 1).t("Fold and Redeal").goal("mate", 2).board("Kf2 Rd4 Pa3 ka8").hand("C40", "C31").deck("C14", "C06", "C32")
                .say("Gamble throws away your hand and draws that many runes plus one. You hold a useless Ward. Your deck holds Void Field, then Illusion.", "Trade the Ward in. A pawn that moves like a queen can cross the whole board on a diagonal.");
            X("C40", 2).t("All In").goal("mate", 2).board("Kb1 Rb7 Nc2 Pf6 kc8").hand("C40", "C31", "C32").deck("C35", "C14", "C01", "C31")
                .say("Your hand holds Gamble and two runes that won't help. Your deck holds Oracle, Void Field, then Warp Step.", "Throw away two runes, draw three. Then a pawn that jumps like a knight reaches the back rank.");
            X("C40", 3).t("Double or Nothing").goal("mate", 2).board("Kf2 Rb6 Ba7 Ra1 ke8").hand("C40", "C31").deck("C14", "C35", "C36", "C07").attune("fo")
                .say("Empowered, Gamble draws that many runes plus two. The rune you need, Phase Shift, is fourth in your deck.", "Gamble, then give check on the seventh rank. Next turn your rook jumps over your own bishop.");
            // ===== practice: Sight, Void, Blood, Dominion, Necromancy =====
            X("C09", 1).t("The Same Stride").goal("mate", 1).board("kg8 Kf2 Re1 Rd3 rh7").script("move h7 h3")
                .say("Black's rook drops four squares down the board. With Mirror Move, one of your pieces goes four squares up.", "Put a second rook on the seventh rank, then finish on the eighth.");
            X("C09", 2).t("The Queen's Reflection").goal("mate", 1).board("kf8 Kd2 pf7 pg7 Na7 Qe1 bb7").script("move b7 e4")
                .say("Black's bishop slides three squares down a diagonal. Your queen can slide three squares up one.", "From h4, the queen sees all the way to the back rank.");
            X("C09", 3).t("Borrowed Hooves").goal("mate", 1).board("ka8 Kb1 nc7 Rb3 Rc3 rb7 pa7").opp("C01").script("card C01 b7", "move b7 c5").attune("si")
                .say("Black casts Warp Step, and the rook jumps like a knight. Empowered, Mirror Move copies the rune too: any of your pieces can make the same jump.", "One rook already holds the b-file. The other one has to land on a file that is open.");
            X("C35", 1).t("Three Futures").goal("mate", 2).board("ka8 Kg1 pa7 Pd3 Qe2").deck("C31", "C14", "C06")
                .say("Your deck holds Ward, Void Field, then Illusion. Oracle shows you all three, and you keep one.", "A pawn that moves like a queen reaches the back rank in one leap.");
            X("C35", 2).t("The Star That Jumps").goal("take:c6", 2).board("ka7 Ka2 pa6 bc6 Nh1 Qd3").deck("C40", "C07", "C01")
                .say("Capture the bishop on c6 within two turns. Gamble, Phase Shift and Warp Step are the next three runes.", "Check first. Next turn, let a piece jump like a knight.");
            X("C35", 3).t("Two Stars at Once").goal("take:b8", 2).board("kd8 Kh1 bb8 na6 pa7 Rc3 Re2").deck("C33", "C10", "C01").attune("si")
                .say("Empowered, Oracle keeps two of the three runes: Snare, Frozen Tide and Warp Step. Capture the bishop within two turns.", "Keep Snare for Black's turn, so that whatever moves next can't move again.");
            X("C36", 1).t("The Hidden Snare").goal("mate", 1).board("kh8 Kh2 ph7 pg7 Qe6 Rd6").opp("C33", "C39", "C10").attune("si")
                .say("Black holds three runes, and one of them can root the piece that mates. Empowered, Unveil lets you throw it away.", "Which of those three can be cast on your turn?");
            X("C36", 2).t("The Hidden Chasm").goal("mate", 1).board("kg8 Kc1 pg7 rh7 Qf1 Re3").opp("C23", "C39", "C10").attune("si")
                .say("You can give mate along the back rank, unless Black breaks the line with a rune on the next turn.", "A hole in the board stops a rook. Get rid of the rune that digs it.");
            X("C36", 3).t("Glass Hands").goal("take:d7", 2).board("kd8 Kf1 qd7 Nb3 Qg2 Ra4").opp("C02", "C39", "C01").attune("si")
                .say("The queen on d7 is pinned as soon as your rook stands behind it. Black can undo your move, or jump away. Win the queen within two turns.", "Let the king run if it wants to. The pin must not be undone.");
            X("C37", 1).t("Only a Reflection").goal("mate", 1).board("kh8 Kf2 ph7 bg4 Re7 Qd3").opp("C17").script("card C17 h7 g7")
                .say("Your rook on e7 holds the seventh rank. Black drops a shadow pawn on g7 to hide the king behind it.", "Without the shadow, your rook guards g7 again. Then check on the back rank.");
            X("C37", 2).t("The Broken Shield").goal("mate", 1).board("kb8 Kf2 pa6 pa7 pb6 Rf7 Rh7 Na5").opp("C17").script("card C17 b6 c7")
                .say("Two rooks share the seventh rank, and Black has blocked it with a shadow pawn on c7.", "Make the shadow vanish. One rook holds the seventh, the other goes up.");
            X("C37", 3).t("Nothing There").goal("mate", 1).board("kd8 Kf1 pc6 Qa2 Qb7 pa7").opp("C23").script("card C23 d5").attune("si")
                .say("Empowered, Revelation ends Black's Space effects as well. The chasm on d5 cuts your queen's diagonal.", "Close the hole, then use the whole diagonal.");
            X("C38", 1).t("Through the Breastplate").goal("mate", 1).board("kh8 Kh2 Na4 Qa1 Rg2 pg7 pa7").opp("C11").script("card C11 g7")
                .say("Black put Armor of Fate on the pawn that guards the king. It thinks g7 is safe.", "Pierce the Veil, and take on g7 anyway.");
            X("C38", 2).t("The Armoured Knight").goal("mate", 1).board("ka8 Ke2 pb6 nc6 Rf7 Be5 Be4").opp("C11").script("card C11 c6")
                .say("Your bishop pins the knight on c6 to the king. Black gives the knight Armor of Fate, so it can't be captured.", "Your other bishop watches b8, and your rook watches the seventh rank. Only the armour is in the way.");
            X("C38", 3).t("Three Eyes on One Pawn").goal("mate", 1).board("ka8 Ka2 pa7 pb7 nf4 Qb5 Na6 Re1 Re7").opp("C11").script("card C11 b7")
                .say("Your queen and your rook both look at the b7 pawn, and Black has just armoured it.", "Pierce the Veil, and take it anyway. Whatever Black tried in the meantime, look at the long diagonal too.");
            X("C08", 1).t("The Seventh Guard").goal("mate", 1).board("kh8 Kd1 pg6 ph7 Rd3 Re4 Rc7").opp("C32").script("card C32 c7")
                .say("Your rook on c7 locks the king on the back rank. Black roots it, and a rooted rook guards nothing.", "Cancel the rune while you can. Then check on the back rank.");
            X("C08", 2).t("The Pinned Corner").goal("mate", 1).board("ka8 Ke1 pb7 pa7 Ra4 Bf5 Bh1 Nd7").opp("C32").script("card C32 d7")
                .say("Your knight on d7 is the only thing keeping the king out of b8, and Black roots it to the spot.", "Your bishop on h1 already pins the b-pawn. Keep the knight working, and look at the a-file.");
            X("C08", 3).t("The Hidden Diagonal").goal("mate", 1).board("kh8 Ka2 ph6 pg6 ph7 Na6 Rb3 Rg7 Ba1").opp("C32").script("card C32 a1")
                .say("Your bishop on a1 stands right behind the rook on g7, on the longest diagonal there is. Black roots the bishop.", "Save the bishop, and move the rook out of its way.");
            X("C18", 1).t("After the Fog").goal("take:c7", 1).board("kd8 Ke1 pd7 pc6 qc7 Ba5 Bd2").opp("C32").script("card C32 d2")
                .say("Your bishop on a5 pins the queen, and the bishop on d2 protects it. Black roots the protector, and a rooted piece guards nothing.", "If the queen dares to take on a5, clear the mist and take her back.");
            X("C18", 2).t("A Clear View").goal("mate", 1).board("kd8 Kh2 Ng1 Qh1 Qh7 pa7").opp("C23").script("card C23 d5")
                .say("A chasm on d5 cuts the longest diagonal on the board, and your queen stands at one end of it.", "When the hole is gone, look at the other end.");
            X("C18", 3).t("The Long Morning").goal("mate", 1).board("ke8 Kg2 pd7 pd6 bb8 rc7 Pa7 Bh4 Rg6 Rf2").opp("C32").script("card C32 g6")
                .say("Your bishop and your rook on f2 have closed every door around the king. The other rook only needs to reach the back rank, so Black roots it.", "Clear the board first. The g-file is still open.");
            X("C43", 1).t("Silence After Mate").goal("mate", 1).board("kb8 Kg2 Qf7 Re2").opp("C02")
                .say("Black holds Rewind, and will undo any mate you play.", "After your move, forbid every rune.");
            X("C43", 2).t("No Armour Today").goal("take:c8", 2).board("kh8 Ke2 nc8 Rf1").opp("C11")
                .say("Check the king, then take the knight. But Black holds Armor of Fate, and an armoured knight can't be taken.", "Check, and close the board to runes before Black can use one.");
            X("C43", 3).t("Pinned and Silent").goal("take:a7", 2).board("kb7 Kc1 pb6 pc5 pa6 nd7 ra7 Rd1").opp("C11")
                .say("Capture the rook on a7 within two turns. Black holds Armor of Fate.", "Take the knight with check. The king must step aside, and nothing can protect the rook.");
            X("C44", 1).t("Cut the Roots").goal("mate", 1).board("ka8 Kf1 Qc7 Qd1 pa7").opp("C32").script("card C32 d1")
                .say("One queen keeps the king in its corner. The other one would give mate, but Black rooted her to d1.", "Unravel the root, then use the long diagonal.");
            X("C44", 2).t("The Free Queen").goal("take:h4", 1).board("kd7 Kf2 pd5 pe6 pe5 nh4 Qh5").opp("C32").script("card C32 h5")
                .say("The knight on h4 has nowhere good to go, so Black roots your queen instead of moving it.", "Unravel the square she stands on.");
            X("C44", 3).t("Mend the Board").goal("mate", 1).board("ke8 Kd1 pf6 nb4 Qh4 Bd6 Rc7").opp("C23").script("card C23 h6")
                .say("Your queen wants to run up the h-file to the back rank. Black has dug a chasm on h6 to stop her.", "A chasm is an effect on a square. Unravel that square, and the road is whole again.");
            X("C45", 1).t("There and Back Again").goal("take:h5", 1).board("kh8 Kh2 bh5 Nd2 Pd6 Qf4 Be3").opp("C01").script("card C01 h5")
                .say("Black casts Warp Step on the bishop: it wants to jump to f4 and take your queen.", "Absorb puts Warp Step in your hand. The jump from h5 to f4 works in the other direction too.");
            X("C45", 2).t("The Stolen Crown").goal("mate", 1).board("ka8 Kg2 pb6 pb7 pa6 pa7 Be3 Bf6 Pd6").opp("C06").script("card C06 b6")
                .say("Black casts Illusion on the b6 pawn. As a queen, it could take either of your bishops.", "Take the rune, and give the crown to a pawn that has an open road.");
            X("C45", 3).t("The Same Road").goal("mate", 1).board("kd8 Kb1 pd6 pe7 re8 Rb6 Qg7 Rb7").opp("C01").script("card C01 e8")
                .say("Black casts Warp Step on the rook: from e8 it can jump to g7 and take your queen.", "Your rooks hold the b-file. With the rune in your hand, the queen can take that road herself.");
            X("C46", 1).t("A Pawn for a Road").goal("take:d4", 2).board("kb8 Kg1 pa6 pa7 rd4 Pb4 Qc2 Pa4").deck("C39", "C07")
                .say("Sacrifice destroys one of your pawns and draws two runes. Capture the rook on d4 within two turns: your deck holds Windfall, then Phase Shift.", "Think about which pawn is in your own way before you choose.");
            X("C46", 2).t("Paid in Pawns").goal("mate", 2).board("kh8 Kg2 ph6 pg6 Ra1 Rb3 Pa4").deck("C39", "C01")
                .say("One pawn blocks your rook's file, and it is worth two runes. Your deck holds Windfall, then Warp Step.", "Take the seventh rank with one rook. The other one needs the a-file.");
            X("C46", 3).t("The Last Standard").goal("mate", 2).board("kb7 Kb1 Pd7 Qe7 Pa4").deck("C39", "C01")
                .say("Your pawn on d7 is one step from the far side, and Black can stop it there. Warp Step is second in your deck.", "A pawn that jumps like a knight can promote with check.");
            X("C47", 1).t("Blood Crown").goal("mate", 2).board("kg8 Kc2 Rb7 Ne3 Pa4")
                .say("Blood Pact: give up a knight or a bishop, and a pawn becomes a queen. It takes the place of your move.", "Your rook already holds the seventh rank. Someone has to reach the eighth.");
            X("C47", 2).t("The Bishop's Gift").goal("take:d4", 2).board("kg8 Kg2 ba7 bd4 Bh1 Pc4")
                .say("Two bishops protect each other. Capture the one on d4 within two turns.", "A pawn on c4 is harmless. A queen on c4 is standing right next to the bishop.");
            X("C47", 3).t("Crowned in Battle").goal("mate", 1).board("kh8 Kb1 pg7 ph6 Bf4 Ng5 Pe4").attune("bl")
                .say("Empowered, the pact still leaves you your move.", "Keep the piece that guards the king's way out, and give up the other one.");
            X("C48", 1).t("The Price of a Knight").goal("take:f8", 1).board("kb8 Kd2 pb7 pb6 pc6 rh4 rf8 Bb4 Nd4 rd8").script("move d8 d4")
                .say("Black's rook takes your knight with check. Martyr roots whatever captured it, and a rooted piece gives no check.", "With the check gone, your bishop is free to take the other rook.");
            X("C48", 2).t("He Fell for This").goal("mate", 1).board("kg8 Kb1 pg7 Bg6 Na7 Rc1 Be2 re8").script("move e8 e2")
                .say("The rook leaves the back rank to take your bishop.", "Rooted on e2, it can never get back in time.");
            X("C48", 3).t("The Queen Is Caught").goal("survive:e4", 1).board("kc7 Kf2 pc6 ra7 Be4 Pd4 qd8").script("move d8 d4")
                .say("The queen takes your pawn with check, and attacks your bishop at the same time. Keep the bishop on the board.", "A rooted queen gives no check, and she takes nothing on her next turn either.");
            X("C49", 1).t("The Trapped Bishop").goal("survive:a4", 1).board("ka7 Kh1 pb5 pa6 Ba4 Nb3")
                .say("Blood Price: destroy one of your pieces, then an enemy piece of equal or lower value. Your bishop on a4 is attacked and has nowhere to go.", "The knight standing in its way can pay for the pawn that attacks it.");
            X("C49", 2).t("A Small Price").goal("mate", 2).board("ka7 Kh2 pa5 pb6 nh7 Rb5 Pe2 Ra2")
                .say("Two pawns protect Black's king. One of yours can pay for one of them.", "Remove the pawn that guards a5, and the king has to walk into it.");
            X("C49", 3).t("Queen for Queen").goal("mate", 1).board("kh8 Kc1 ph7 pg7 qd7 bf6 Qd3 Qe1").attune("bl")
                .say("Empowered, the price is paid and you still have your move. One queen guards e8.", "You have two queens. You only need one.");
            X("C50", 1).t("Two Steps in Anger").goal("take:h8", 1).board("ka8 Ke1 rh8 Rd4 Bc2 Ph3")
                .say("Frenzy: after your move, destroy one of your pawns to move again. Capture the rook this turn.", "Check first. The second move is the one that takes.");
            X("C50", 2).t("Double Charge").goal("mate", 1).board("kf8 Ka1 pf6 Re6 Re7 Pa4")
                .say("One rook move is not enough, but you have two of them.", "Offer a rook to nobody, then bring the other one up behind it.");
            X("C50", 3).t("No Time to Breathe").goal("mate", 1).board("kg8 Kf2 pg6 Bf6 Qd6 Pa4")
                .say("Your bishop guards g7, and your queen is two moves away from it.", "A quiet move first, then the loud one.");
            X("C51", 1).t("The Unwilling Shield").goal("survive:e5", 1).board("kb7 Ke1 pb6 pc6 qe7 Bc7 Be5 nd4")
                .say("Black's queen looks down the e-file at your bishop. The knight next to it can be charmed.", "The knight can stand between the queen and the bishop.");
            X("C51", 2).t("The Queens' Diagonal").goal("survive:d3", 1).board("kc8 Kb1 pc6 qg8 qh7 Qd3 nd4")
                .say("Two queens are aiming at yours, and behind her is your king. The knight on d4 is next to her.", "A charmed knight can block the diagonal from h7.");
            X("C51", 3).t("Dance, Little Horse").goal("mate", 1).board("kh8 Kh2 pg7 ph6 Be4 Rf7 nf6").attune("dm")
                .say("Empowered, you move the charmed piece and then still make your own move.", "That knight guards g8. Send it somewhere it only gets in the way.");
            X("C52", 1).t("Between Two Fires").goal("take:g5", 2).board("kb7 Kh2 pc6 ng5 Rf4 Nf5 nd5")
                .say("Turncoat: an enemy pawn, knight or bishop next to two of your pieces joins your army for good, and that counts as taking it.", "Two of your pieces are already standing next to the knight on g5.");
            X("C52", 2).t("One Guard Fewer").goal("mate", 2).board("ka8 Ka1 Rg5 Re7 nf6")
                .say("Your rooks want the eighth rank, and one knight is guarding it all.", "Turn the knight, then finish on the back rank.");
            X("C52", 3).t("The Bishop Listens").goal("mate", 1).board("ka7 Kd2 Qd6 Nc4 Rf6 be5").attune("dm")
                .say("Turncoat works on bishops too, and empowered, you still have your move.", "The bishop on e5 attacks your queen. It would rather work for you.");
            X("C53", 1).t("Pull the Rook Away").goal("survive:h1", 1).board("kc8 Kg2 pc7 rh4 Bh1")
                .say("Black's rook attacks your bishop in the corner, and your king stands in its way out.", "Move the rook yourself, to a square where it attacks nothing.");
            X("C53", 2).t("The Pawn That Stood Between").goal("take:h8", 2).board("kg7 Ka1 pf6 pg5 na7 qh8 Be5 Rc1 Ne7")
                .say("Your bishop aims at the king, and at the queen behind it. One pawn is in the way.", "Push their pawn forward, and the king has to step out of the line.");
            X("C53", 3).t("Pull the String").goal("mate", 1).board("kb8 Ka2 pa7 pb7 pb6 be5 rh6 Rf7 Rh5").attune("dm")
                .say("Empowered, the puppet can capture too, and then you make your own move.", "The rook on h6 is blocking the h-file. Give it something else to do.");
            X("C54", 1).t("Trading Places").goal("mate", 1).board("kd8 Kc1 pc7 bd7 Nd5 Rf3")
                .say("The bishop on d7 guards the back rank. The pawn next to it would not.", "Make them swap, and the back rank is open.");
            X("C54", 2).t("The Wrong Queue").goal("take:d8", 1).board("kg8 qd8 nd7 pc7 pf7 pg7 ph7 Kg1 Rd1 Pf2 Pg2 Ph2")
                .say("Black's queen hides behind her knight. Take the knight, and she takes your rook.", "Make the two of them swap places, and look at who is standing in front of your rook.");
            X("C54", 3).t("A Longer Panic").goal("mate", 1).board("kf8 Kc1 pe7 pf7 qg7 Nf2 Rh1").attune("dm")
                .say("Empowered, the two pieces can stand up to two squares apart. The queen guards h8.", "Swap the queen with a pawn that guards nothing back there.");
            X("C55", 1).t("A Queen Changes Sides").goal("mate", 2).board("kb8 Kg1 Qa5 Ra7 qh3 bf3").script("move h3 g2")
                .say("Checkmate, or so Black thinks: the queen on g2 is protected by a bishop. But she stands next to your king.", "Command her. Then look at your own attack.");
            X("C55", 2).t("Long Live the King").goal("mate", 2).board("kg8 pg6 Qa1 Rc7 Kg1 qh3 bf3").script("move h3 g2")
                .say("Mated again, with your own mate one move away.", "The Crown takes the queen, and Black gets only one move before you finish it.");
            X("C55", 3).t("From Across the Board").goal("mate", 1).board("kh8 ph6 pg7 ph7 Kg1 qa5 Pf2 Pg2 Ph2").script("move a5 e1").attune("dm")
                .say("Empowered, the Crown commands whichever piece gives check, from any distance, and you still have your move.", "She came all the way to your back rank. Send her to theirs.");
            X("C56", 1).t("One Small Grave").goal("survive:h1", 1).board("kg8 pf7 pg7 ph7 pa7 bb7 Kg1 Rh1 Ph2").fallen("P")
                .say("Black's bishop looks down the long diagonal at your rook, and your own king and pawn have shut it in.", "A pawn of yours has fallen, and it can rise anywhere on your second rank. Close the diagonal.");
            X("C56", 2).t("Between Two Rooks").goal("survive", 1).board("kg8 pf7 pg7 ph7 ra2 rb8 Kg1 Rh1 Ph2").fallen("P")
                .say("One rook holds your second rank. The other one comes down to b1 next turn, and that is checkmate.", "Which road does the second rook need? Someone could stand up in the middle of it.");
            X("C56", 3).t("The Door Closes").goal("mate", 1).board("kd8 Kh1 be5 bb7 Qh7 Rf3").fallen("p n").attune("nc")
                .say("Your rook is pinned: the bishop on b7 is aiming at your king through it. Empowered, a pawn rises and you still have your move.", "Put a pawn between your rook and your king.");
            X("C57", 1).t("A Wall for a Guard").goal("mate", 1).board("ka8 Kc2 qh4 Rb2 Rd3")
                .say("Your rook wants the a-file, but Black's queen on h4 guards a4 along the rank.", "Raise a wall somewhere on the fourth rank.");
            X("C57", 2).t("A Longer Way Home").goal("survive:h7", 1).board("kf7 Kh2 qh8 Bh7")
                .say("The queen attacks your bishop, which shields your king from her.", "With a wall on the h-file, the bishop is free to move.");
            X("C57", 3).t("Bones in Their Garden").goal("mate", 1).board("kh8 Kf1 ph7 bg5 Rc5 Bh6 Bh5").attune("nc")
                .say("Empowered, the wall can rise anywhere except the first and last ranks. Black's bishop guards d8.", "Block its diagonal, then use the eighth rank.");
            X("C58", 1).t("The Harvest Walks").goal("mate", 1).board("kc4 pf5 Kb1 pc3 Qc2 Bh2 Qb7")
                .say("Soul Harvest: whatever you capture rises as your pawn on your second rank, on d2 first. Black's king is out in the open.", "A new pawn on d2 guards c3 and e3.");
            X("C58", 2).t("Seeds and Swords").goal("mate", 1).board("ke4 nb5 Kb2 pd3 Bd2 Bf4 Qb3")
                .say("Black's king has walked right into your camp. Your second rank is empty except for d2, so the harvest rises on e2.", "Take the pawn. The queen needs a protector, and it is about to grow.");
            X("C58", 3).t("The Same Rook Twice").goal("mate", 1).board("kc8 pa7 rc4 Kg1 Rb1 Rh4").attune("nc")
                .say("Empowered, whatever you capture rises as itself. Black's king has the d-file to run to, and Black's rook is there to be taken.", "Take the rook with check. Where will it stand when it wakes up on your side?");
            X("C59", 1).t("Three Old Friends").goal("survive:b1", 1).board("ke8 ra5 bf5 pa6 pa7 Kc1 Rb1 Pb2").fallen("p p P")
                .say("Black's bishop attacks your rook, and the only square it could run to is watched by the other rook. The dead rise from the middle outwards: d2, then e2, then c2.", "One or two of them would miss the diagonal. Three won't.");
            X("C59", 2).t("The Whole Row").goal("survive", 1).board("kg8 rc8 rc5 pf7 pg7 ph7 Kb1 Ra1 Pa2 Pa3").fallen("p p p")
                .say("Two rooks stand behind each other on the c-file, and the first one is about to land on c1 with checkmate.", "Two pawns are not enough here. The third one stands on c2.");
            X("C59", 3).t("March at Midnight").goal("mate", 1).board("ka8 bg1 be5 pg7 pf4 Kd1 Qb1 Rc4").fallen("P p p P").attune("nc")
                .say("Your queen holds the b-file, and your rook would mate on the a-file, if Black's bishop on g1 couldn't come back to a7. Empowered, up to four pawns rise, and then you make your move.", "The fourth pawn rises on f2, right in the bishop's way.");
            X("C60", 1).t("A Rook with No Name").goal("survive:e4", 1).board("kb7 Kh1 qc6 Re4").fallen("p r")
                .say("The last piece Black lost was a rook. Yours is pinned to your king, and it is about to be taken.", "Raise their rook where it gives check. Then Black has no time to take yours.");
            X("C60", 2).t("Borrowed Tower").goal("mate", 2).board("kh8 Kf1 Rf3 Nf2").fallen("p r")
                .say("One rook is not enough to mate a king in the corner. Black lost a rook earlier.", "Put it on the g-file, and use the h-file with your own.");
            X("C60", 3).t("The Dead Queen Rises").goal("mate", 1).board("kc8 Kg1 pc6 pc7 Rd2 Nf1").fallen("q p n").attune("nc")
                .say("Empowered, you choose which of Black's fallen pieces rises, and you still have your move. Black lost a queen, a knight and a pawn.", "Your rook holds the d-file. Which corner sees the back rank?");
            // ===== end of practice, second half =====
            X("C41", 1).t("The Harbour Toll").goal("mate", 2).board("Kd2 Rc4 Pa6 kg8 pc7").deck("C31", "C06", "C14")
                .say("Tithe: this turn, draw a rune whenever you capture. Your deck holds Ward, then Illusion. Without Tithe you only draw the Ward in time.", "Take the pawn and draw. Then the a-pawn moves like a queen.");
            X("C41", 2).t("Pay As You Go").goal("mate", 2).board("Kd1 Rg5 Rg3 kh8 pg7 ph6").deck("C31", "C07", "C14")
                .say("Your deck holds Ward, then Phase Shift. A capture this turn draws one rune early.", "Take on g7, and draw. Next turn the back rook jumps over the front one.");
            X("C41", 3).t("Double Toll").goal("mate", 2).board("Kh2 Rb3 Be5 Rh1 ka7 pa5 pb5").deck("C31", "C14", "C05", "C35").attune("fo")
                .say("Empowered, Tithe draws two runes for every capture. Double Time is third in your deck.", "One capture now draws two. Your next draw brings Double Time: two rook moves in one turn.");
            X("C15", 1).t("Paid in Blood").goal("mate", 2).board("Kc1 Rh1 Ph2 Bc4 Nh4 kh8 pg7 ph7").deck("C31", "C14", "C07", "C32")
                .say("Knight's Debt: from now on, whenever you lose a knight, draw 2 runes. Phase Shift is third in your deck. Your own pawn blocks your rook.", "Check with the knight where only a pawn can take it. The h-file opens.");
            X("C15", 2).t("A Debt Collected").goal("mate", 2).board("Kf1 Pe6 Na6 ka8 pa7 pb7 pb6").deck("C31", "C14", "C01", "C32")
                .say("Black is nearly out of moves. Warp Step is third in your deck.", "Cast the rune, push the pawn, and let Black take the knight. Then a pawn that jumps like a knight.");
            X("C15", 3).t("The Bishop's Debt").goal("mate", 2).board("Kf1 Pe6 Ba6 Bh2 ka8 pa7 pb7 pb6").deck("C31", "C14", "C01", "C32").attune("fo")
                .say("You are attuned to Fortune: an empowered Knight's Debt also pays out when you lose a bishop. You have no knight this time.", "The same trap as before, with a bishop as the bait.");
            X("C42", 1).t("Two at Once").goal("mate", 1).board("ke8 Kg2 bg5 Bd4 Rd6 Be6").hand("C42", "C01", "C23").deck("C31").attune("fo")
                .say("Empowered Overflow lets you cast two more runes this turn. Warp Step and Chasm are in your hand.", "Close a door, then jump the rook to the back rank.");
            X("C42", 2).t("Every Door Shut").goal("mate", 1).board("ka8 Kg2 pb6 pb7 pg6 bf7 Bg4 Rb1 Be2").hand("C42", "C01", "C23").deck("C31").attune("fo")
                .say("Two runes in one turn again: Warp Step and Chasm.", "The king's last square is b8. Shut it, then the rook jumps close.");
            X("C42", 3).t("Flood Tide").goal("mate", 1).board("kb8 Ka2 pb7 Nb4 Na1 Qc6").hand("C42", "C23", "C01").deck("C31").attune("fo")
                .say("Overflow, Chasm and Warp Step. A queen that jumps like a knight can reach the back rank.", "Shut the king's corner first, then jump.");
        }
        static void define() {
            // ===== Destruction =====
            P("C25").t("Clear the Centre").goal("mate", 2)
                .board("Kc1 Ne1 Rd1 Be5 Pa6 ka8 pa7 pd5 pe6 ph7")
                .say("Meteor destroys an enemy pawn on one of the four centre squares. It is cast instead of your move, so it takes two turns to finish the job.",
                     "Your rook wants the back rank, but one pawn is in the way.");
            P("C27").t("Chain Reaction").goal("mate", 1)
                .board("Kb1 Pa2 Pb2 Qd4 Rg1 kh8 ra8 pf6 pg7 ph7")
                .say("Chain Blast: this turn, when you capture, an enemy pawn next to the captured square is destroyed too.",
                     "Capture right next to the pawn that shields the black king.");
            P("C26").t("Cut It Down").goal("mate", 1)
                .board("Kg1 Pf2 Pg2 Ph2 Qh5 Bd3 kh8 pg7 ph7 nd7").script("move d7 f6")
                .say("Sunder destroys the enemy pawn or knight that moved on your opponent's last turn.",
                     "Black's knight rushed in to defend h7. Make it regret that.");
            P("C28").t("Scorched File").goal("mate", 2)
                .board("Kc1 Ne1 Rd1 Pd2 Bc4 Ph6 kh8 ph7 pa7 pd7")
                .say("Firestorm burns every pawn on one file, yours and your opponent's, instead of your move.",
                     "Two pawns block the d-file. Burn them both.");
            P("C19").t("Blood for Blood").goal("mate", 1)
                .board("Kg1 Rd1 Pb2 Pf2 Pg2 Ph2 kg8 rc8 qb4 pf7 pg7 ph7").script("move b4 b2")
                .say("Vengeance is a reaction: after one of your pieces is lost on your opponent's turn, destroy any enemy piece except the king.",
                     "When the queen takes your pawn, answer at once. Which black piece guards the back rank?");
            // ===== Protection =====
            P("C30").t("The King's Guard").goal("survive:f2,h2", 1)
                .board("Kg1 Rf2 Qh2 Pa2 ka8 pa7 pb7 bb8 ng4 ph5 pe5")
                .say("Guardian: until your next turn, your pieces next to your king cannot be captured.",
                     "The knight forks two pieces that both stand beside your king.");
            P("C31").t("Hold the Line").goal("survive:d4", 1)
                .board("Ke1 Pd4 Pa2 kg8 pd5 pa7").opp("C25")
                .say("Ward: the next Destruction rune your opponent casts has no effect. Black is holding a Meteor.",
                     "Your d4 pawn sits on a centre square. Raise a ward before Black's turn.");
            P("C11").t("Armoured Queen").goal("survive:e2", 1)
                .board("Ke1 Qe2 Pa2 kg8 re3 pf4 bb5")
                .say("Armor of Fate: one of your pieces cannot be captured until your next turn.",
                     "Your queen is pinned and attacked twice. Make it untouchable.");
            P("C29").t("Safe Ground").goal("survive:d4,e5", 1)
                .board("Kg1 Rd4 Be5 kh8 pg7 ph7 nc6 pb7")
                .say("Sanctuary: your pieces on the chosen square and the eight around it cannot be captured until your next turn.",
                     "The knight forks your rook and bishop. They stand side by side.");
            P("C04").t("Poisoned Pawn").goal("take:d8", 1)
                .board("Kg1 Pd2 Pf2 Pg2 Ph2 kg8 qd8 pf7 pg7 ph7").script("move d8 d2")
                .say("Sacrificial Shield is a trap: after an enemy piece captures one of yours, cast it before your opponent's turn ends and the capturer is destroyed too. Your opponent never sees it coming.",
                     "Black's queen is eyeing your d2 pawn. Let her have it.");
            // ===== Space =====
            P("C01").t("Knight's Leap").goal("mate", 1)
                .board("Kb1 Rc6 Bc4 Ph6 kh8 ph7 pc7")
                .say("Warp Step: one of your pieces moves as a knight this turn.",
                     "The pawn on c7 blocks your rook. Jump.");
            P("C07").t("Through the Wall").goal("mate", 1)
                .board("Kg1 Rd1 Pd2 Pf2 Pg2 Ph2 kg8 pf7 pg7 ph7 pa7")
                .say("Phase Shift: your bishop, rook or queen may jump over one piece on its move this turn.",
                     "Your own pawn is in the way of your rook.");
            P("C03").t("One More Step").goal("mate", 1)
                .board("Kb1 Nd4 kh8 rg8 pg7 ph7")
                .say("Empower: after the chosen piece moves this turn, it may take one more step of one square.",
                     "The black king is walled in by its own pieces. Find the square that checks it.");
            P("C23").t("Close the Door").goal("mate", 1)
                .board("Kg1 Rd1 Pf2 Pg2 Ph2 kg8 pf7 pg7")
                .say("Chasm: an empty square becomes a chasm that no piece may enter or cross for 3 turns.",
                     "Rook to d8 is check, but the king slips out. Where to?");
            P("C12").t("Changing Places").goal("survive:f2", 1)
                .board("Kg1 Qf2 Pa2 kg8 bc5 ne4 pb6")
                .say("Sudden Swap: swap the places of two of your pieces, instead of your move.",
                     "Your queen is pinned and attacked. Let another piece take its place.");
            // ===== Transformation =====
            P("C06").t("Queen for a Turn").goal("mate", 1)
                .board("Ke1 Pb2 Bc4 Ph6 kh8 ph7 pa7")
                .say("Illusion: one of your pawns moves as a queen this turn.",
                     "Look along the long diagonal.");
            P("C17").t("Double Trouble").goal("mate", 1)
                .board("Kd1 Rb6 kh8")
                .say("Shadow Clone: copy one of your pieces onto an empty square next to it. The clone fades after its first move.",
                     "One rook alone cannot mate. Two rooks can.");
            P("C21").t("Borrowed Shape").goal("mate", 1)
                .board("Kb1 Pe5 kh8 rg8 pg7 ph7 nd4")
                .say("Mimic: one of your pawns becomes a copy of an enemy knight, bishop, rook or queen next to it.",
                     "The black king is smothered by its own pieces. A knight would finish it.");
            P("C22").t("Turn to Stone").goal("survive:d1", 1)
                .board("Kh1 Qd1 Bf1 Pg2 Ph2 kg8 nf2 pg7 ph7")
                .say("Petrify: an enemy knight or bishop turns into a pawn, instead of your move.",
                     "The knight checks your king and attacks your queen.");
            P("C20").t("Sudden Bloom").goal("mate", 2)
                .board("Kc1 Pa3 Bc4 Ph6 kh8 ph7 pa7")
                .say("Wild Growth: one of your pawns becomes a queen, instead of your move.",
                     "A new queen on a3 would see all the way to f8.");
            // ===== Binding =====
            P("C32").t("Rooted").goal("mate", 1)
                .board("Kg1 Rd1 Pf2 Pg2 Ph2 kg8 ra8 pf7 pg7 ph7")
                .say("Root: an enemy piece (not the king) cannot move on your opponent's next turn.",
                     "Rook to d8 would be mate, if the black rook could not take it.");
            P("C14").t("No Escape").goal("mate", 2)
                .board("Kc1 Ra1 Rb1 Ph5 ke8 rh8")
                .say("Void Field: no one may castle for 3 turns.",
                     "Build a ladder with your rooks. Black's only way out is to castle.");
            P("C10").t("Frozen Ranks").goal("mate", 1).attune("bi")
                .board("Kc1 Ra6 Bc4 kh8 pg7 pb7")
                .say("Frozen Tide: your opponent cannot move pawns on their next turn, and frozen pawns guard nothing. You are attuned to Binding here, so it is empowered: you still make your move.",
                     "Rook to h6 is check. Only a pawn could answer it.");
            P("C33").t("Caught in the Net").goal("mate", 1)
                .board("Kg1 Rd1 Pf2 Pg2 Ph2 kg8 ra5 pf7 pg7 ph7").script("move a5 a8")
                .say("Snare is a reaction: right after your opponent moves, the piece they moved is rooted. It gives no check, guards nothing, and can't move on their next turn.",
                     "Black's rook is running home to guard the back rank. Let it arrive, then catch it.");
            P("C34").t("Hush").goal("mate", 1)
                .board("Kg1 Rd1 Pf2 Pg2 Ph2 kg8 pf7 pg7 ph7").opp("C32")
                .say("Silence: your opponent cannot cast runes until your next turn. Black is holding a Root that would stop your rook.",
                     "Take away Black's answer before you strike.");
            // ===== Time =====
            P("C13").t("Echo").goal("take:c7", 1)
                .board("Ke1 Na3 kg8 qc7 ph7")
                .say("Echo Strike: after your move, the same piece moves the same way again. (Like every rune whose own action moves a piece, it can never give checkmate itself.)",
                     "The queen is two equal jumps away from your knight.");
            P("C05").t("Two Moves Ahead").goal("mate", 1)
                .board("Ke1 Ra1 Rb1 kh8")
                .say("Double Time: your turn starts again, with one more move and one more rune. You skip your next draw.",
                     "One rook cuts off the seventh rank, the other mates.");
            P("C02").t("Not So Fast").goal("mate", 1)
                .board("Kg1 Rd1 Pf2 Pg2 Ph2 kg8 pf7 pg7 ph7").script("move h7 h6")
                .say("Rewind is a reaction: undo your opponent's move this turn.",
                     "Black is about to make room for the king. Take that move back.");
            P("C16").t("Hold Still").goal("mate", 1)
                .board("Kg1 Rd1 Pf2 Pg2 Ph2 kh8 ra2 pf7 pg7 ph7").script("move a2 a8")
                .say("Temporal Anchor is a reaction, cast before your opponent moves: only their king can move until your next turn.",
                     "Black's rook wants to guard the back rank. Freeze the board first.");
            P("C24").t("Return of the Rook").goal("survive", 1)
                .board("Kg1 Rc1 Pf2 Pg2 Ph2 kg8 rc8 pf7 pg7 ph7").script("move c8 c1")
                .say("Resurrection: your last lost piece returns to an empty square on your back rank, instead of your move.",
                     "Your rook is gone and your king is in check. Bring it back where the king can protect it.");
            // ===== Blood =====
            // ===== Dominion =====
            P("C51").t("The Charmed Pawn").goal("survive", 1)
                .board("Ka3 Pa2 Pb2 kh8 bc6 nd4 pc5 pb5").script("move b5 b4")
                .say("Charm: instead of your move, move an enemy pawn or knight that stands next to one of your pieces, using its own moves. It can't capture.",
                     "The pawn that checks you stands right next to your king. Send it on its way.");
            P("C52").t("A Change of Heart").goal("survive", 1)
                .board("Kh1 Rg1 Pg2 Ph2 ka8 nd3").script("move d3 f2")
                .say("Turncoat: instead of your move, an enemy pawn, knight or bishop standing next to two or more of your pieces joins your army.",
                     "A smothered king. But the knight that smothers it is surrounded by your pieces.");
            P("C53").t("Strings Attached").goal("take:d8", 2)
                .board("kc7 Kc2 pd6 pb6 qd8 Qa5")
                .say("Puppet: instead of your move, move any enemy piece except the king, using its own moves. Win the queen on d8 within two turns.",
                     "Their king stands between your queen and theirs. Pull away the pawn that shields it.");
            P("C54").t("Panic in the Ranks").goal("mate", 1)
                .board("kh8 Ka2 pg6 ph7 ng7 Rh3 Rd3 Bc7")
                .say("Mass Hysteria: before your move, two enemy pieces standing next to each other swap places.",
                     "The knight guards the back rank. Swap it with its neighbour.");
            P("C55").t("The Crown Commands").goal("survive", 1)
                .board("Kh1 Pg2 Ph2 kh8 qe3 bc5").script("move e3 g1")
                .say("Crown of Command: instead of your move, an enemy piece next to your king joins your army. It works even when you are in check.",
                     "Checkmate? Not while the queen giving it is standing next to your king.");
            // ===== Necromancy =====
            P("C56").t("Out of the Grave").goal("survive", 1)
                .board("Kh1 Pa3 kb8 rg7 rc8").script("move c8 h8").fallen("P")
                .say("Raise Dead: instead of your move, a fallen pawn (yours or your opponent's) rises as your pawn on your second rank. One of your pawns has already fallen.",
                     "The rook checks you down the h-file. Put something in its way.");
            P("C57").t("A Wall of Bone").goal("mate", 1)
                .board("kg8 Kg2 pf6 ph7 pg7 bb7 Bg1 Qc6")
                .say("Bone Wall: before your move, raise a pawn of bone on your half of the board. It can't move, but it blocks.",
                     "Your queen wants e8, but the bishop guards it. Block the bishop's line.");
            P("C58").t("Harvest Time").goal("survive", 1)
                .board("Kh1 Ph2 Pg3 Nc6 ka8 ra2 rf8 bb5 pe5")
                .say("Soul Harvest: this turn, every enemy piece you capture rises as your pawn on your second rank. Black threatens Rf1, and checkmate.",
                     "The rook on a2 keeps your king off g2. A new pawn on your second rank would stand in its way.");
            P("C59").t("They Rise").goal("survive", 1)
                .board("Ke1 kh8 bb6 rd8 pg3 nd4 bh3 bh5").script("move b6 a5").fallen("P P p")
                .say("Army of the Dead: instead of your move, up to three fallen pawns rise as your pawns on your second rank, from the centre out. Three pawns have fallen.",
                     "The bishop checks you through d2. The dead fill the second rank from the centre.");
            P("C60").t("The Robber's Due").goal("survive", 1)
                .board("Kg1 Pf2 Pg2 Ph2 kh8 ra8").script("move a8 a1").fallen("n")
                .say("Grave Robber: instead of your move, the last piece your opponent lost rises on your side, on your back rank. Black lost a knight earlier.",
                     "A back-rank check. Their own dead knight can block it.");
            // ===== Blood =====
            P("C46").t("A Pawn's Price").goal("mate", 1)
                .board("Kc1 Ne1 Rd1 Pd4 Bc4 Ph6 kh8 ph7 pa7")
                .say("Sacrifice: destroy one of your pawns and draw 2 runes.",
                     "Your own pawn blocks the rook's file.");
            P("C48").t("Martyrdom").goal("mate", 1)
                .board("Kh1 Re1 Pc5 Pg2 Ph2 kg8 qa7 pf7 pg7 ph7").script("move a7 c5")
                .say("Martyr is a trap: after enemy pieces capture yours, cast it before your opponent's turn ends and each capturer is rooted for its next turn.",
                     "The black queen will grab your c5 pawn, and from there it could block on f8.");
            P("C50").t("Frenzy").goal("mate", 1)
                .board("Ke1 Ra1 Rb1 Pb2 kh8")
                .say("Frenzy: after your move, destroy one of your pawns to take one extra move.",
                     "Your b2 pawn blocks the second rook. It can serve better by vanishing.");
            P("C47").t("Pact in Blood").goal("mate", 1).attune("bl")
                .board("Kb1 Nc3 Pd4 kh8 pg7 ph7")
                .say("Blood Pact: destroy one of your knights or bishops to turn one of your pawns into a queen. You are attuned to Blood here, so it is empowered: you still make your move.",
                     "Trade the knight for a queen, then use it.");
            P("C49").t("Fair Trade").goal("mate", 2)
                .board("Kc1 Ne1 Rd1 Bc4 Ph6 kh8 ph7 pa7 nd6 pe7")
                .say("Blood Price: destroy one of your pieces, then an enemy piece of equal or lower value, instead of your move.",
                     "The black knight blocks the d-file. A knight for a knight.");
            // ===== Fortune =====
            P("C39").t("Windfall").goal("mate", 2)
                .board("Ke1 Pb2 Bc4 Ph6 kh8 ph7 pa7").deck("C31", "C06", "C14")
                .say("Windfall: before your move, draw 2 runes. The rune you need is the second one down.",
                     "Draw now, strike next turn.");
            P("C40").t("Roll the Dice").goal("mate", 2)
                .board("Ke1 Pb2 Bc4 Ph6 kh8 ph7 pa7").hand("C40", "C31", "C14").deck("C23", "C32", "C06", "C35")
                .say("Gamble: before your move, discard your hand and draw that many runes plus one. The rune you need is third in the deck.",
                     "Your hand is useless. Trade it in.");
            P("C41").t("Tithe").goal("mate", 2)
                .board("Ke1 Pb2 Be6 Ph6 Ne3 kh8 ph7 pa7 pd5").deck("C31", "C06", "C14")
                .say("Tithe: this turn, draw a rune whenever you capture. The rune you need is the second one down.",
                     "Capture something this turn.");
            P("C42").t("Overflowing").goal("mate", 1).attune("fo")
                .board("kf8 Kh2 pg6 bf7 ng8 Bc4 Rg5").hand("C42", "C01", "C23").deck("C31")
                .say("Overflow: you may cast two runes on your next turn. You are attuned to Fortune, so it is empowered: cast two more runes this very turn. You hold Warp Step and Chasm as well.",
                     "One rune lets the rook jump. The other closes the king's last door.");
            P("C15").t("A Knight's Debt").goal("mate", 2)
                .board("Ke1 Na4 Pa6 Pb2 Bd5 Ph6 kh8 ph7 pa7").deck("C31", "C06", "C14")
                .say("Knight's Debt: from now on, whenever one of your knights is lost, draw 2 runes. The rune you need is the second one down.",
                     "Black has almost no moves. Offer your knight where Black must take it.");
            // ===== Sight =====
            P("C35").t("Oracle").goal("mate", 2)
                .board("Ke1 Pb2 Bc4 Ph6 kh8 ph7 pa7").deck("C31", "C14", "C06")
                .say("Oracle: look at the top three runes of the deck and keep one. The others go to the bottom.",
                     "One of the top three runes wins.");
            P("C36").t("Unveil").goal("mate", 1).attune("si")
                .board("Kg1 Rd1 Pf2 Pg2 Ph2 kg8 pf7 pg7 ph7 pa7").opp("C39", "C02", "C10")
                .say("Unveil lets you see your opponent's hand. You are attuned to Sight here, so it is empowered: you also choose one of those runes and throw it away.",
                     "You have mate on the back rank, and one of Black's three runes could undo it.");
            P("C38").t("No Armour Holds").goal("take:c7", 1)
                .board("kb7 Kg2 pa5 pb6 nc7 Bh3 Rh7").opp("C11").script("card C11 c7")
                .say("Pierce the Veil: this turn your pieces may capture pieces protected by Armor of Fate, Sanctuary or Guardian.",
                     "Your rook pins the knight on c7 to the king. Black could only give it armour, and armour is not enough.");
            P("C37").t("Revelation").goal("mate", 1)
                .board("kb8 Kg1 pa7 Qh5 Rd7").opp("C17").script("card C17 a7 b7")
                .say("Revelation: your opponent's shadow clones vanish and their Transformation effects end.",
                     "That pawn on b7 is only a shadow, and it stands between your rook and the king.");
            P("C09").t("Mirror Image").goal("mate", 1)
                .board("Ke1 Ra2 Rb1 kh8 rh7").script("move h7 h2")
                .say("Mirror Move is a reaction: copy your opponent's move with one of your pieces, mirrored to your side of the board. Normally the piece must be able to move that way itself.",
                     "Black's rook drops five squares. Where would five squares up take one of yours?");
            // ===== Void =====
            P("C44").t("Unravel").goal("mate", 1)
                .board("ka8 Kf1 pa7 Qd2 Qd7 Rg4").opp("C23").script("card C23 g8")
                .say("Unravel: choose a square, and every effect on it, and on the piece standing there, ends.",
                     "Your rook was about to check on g8, so Black opened a chasm there.");
            P("C18").t("Clear Skies").goal("mate", 1)
                .board("Kc1 Ne1 Rd1 Bc4 Ph6 kh8 ph7 pa7").opp("C23").script("card C23 d4")
                .say("Dispel Mist: before your move, remove all lasting effects, yours and your opponent's. Black has opened a chasm in front of your rook.",
                     "Clear the board of magic first. The rest is just chess.");
            P("C43").t("Null Field").goal("mate", 1)
                .board("Kg1 Rd1 Pf2 Pg2 Ph2 kg8 pf7 pg7 ph7").opp("C02")
                .say("Null Field: after your move, no one may cast runes until the end of your opponent's next turn. Black is holding a Rewind.",
                     "Mate is easy. Keeping it is the trick.");
            P("C08").t("Counterspell").goal("mate", 1)
                .board("ka8 Kd1 pa6 Nc6 Re6 Rb4").opp("C32").script("card C32 b4")
                .say("Blitz Counter is a reaction: cancel the rune your opponent just cast.",
                     "Your rook on b4 keeps the king in its corner. Black tries to root it, and a rooted piece guards nothing.");
            P("C45").t("Absorb").goal("mate", 1)
                .board("kh8 Kf2 pg7 Pf3 Qg6").opp("C06").script("card C06 g7")
                .say("Absorb is a reaction: cancel the rune your opponent just cast and take it into your hand.",
                     "With Illusion, the g7 pawn could take your queen. In your hand, the same rune wins the game: look at your own pawn.");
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
            int s = 0; boolean wq = false, bq = false;
            for (Piece p : g.B) if (p != null && p.t == 'q' && !p.clone) { if (p.c == 'w') wq = true; else bq = true; }
            for (int q = 0; q < 64; q++) {
                Piece p = g.B[q]; if (p == null) continue;
                int r = q >> 3, f = q & 7, v = val(p.t);
                if (p.t == 'k' && (p.c == 'w' ? bq : wq)) v -= openDoor(g.B, q, p.c);
                if (p.clone) v /= 2;
                if (p.t == 'n' || p.t == 'b') v += (int) (12 - (Math.abs(3.5 - r) + Math.abs(3.5 - f)) * 3);
                if (p.t == 'p') v += (p.c == 'w' ? 6 - r : r - 1) * 6 + (f == 3 || f == 4 ? 12 : f == 2 ? 6 : 0);
                if (p.t == 'k' && p.moved && (f == 2 || f == 6)) v += 25;
                s += p.c == me ? v : -v;
            }
            return s;
        }

        // while the enemy queen is about, a king on his own back rank wants pawns in front of him. The f-pawn (with the king still
        // at home) is the one that opens the diagonal to him
        static int openDoor(Piece[] B, int q, char c) {
            int home = c == 'w' ? 7 : 0, r = q >> 3, f = q & 7, up = c == 'w' ? -1 : 1, bad = 0, men = 0;
            if (r != home) return 0;
            for (Piece x : B) if (x != null && x.c != c && x.t != 'p' && x.t != 'k') men++;
            if (men < 3) return 0;
            for (int k = Math.max(0, f - 1); k <= Math.min(7, f + 1); k++) {
                Piece a = B[(r + up) * 8 + k], b = B[(r + 2 * up) * 8 + k];
                boolean one = a != null && a.c == c && a.t == 'p', two = b != null && b.c == c && b.t == 'p';
                if (f == 3 || f == 4) { if (k == 5 && !one) bad += two ? 25 : 45; }   // centre pawns are meant to move
                else if (!one) bad += two ? 8 : 25;
            }
            return bad;
        }

        static Piece[] lite(Game g, Piece[] B, Mv m) {
            Piece[] n = B.clone(); Piece p = n[m.from].copy();
            Piece victim = B[m.ep >= 0 ? m.ep : m.to];
            p.moved = true; if (m.promo) p.t = m.into;
            if (m.ep >= 0) n[m.ep] = null;
            n[m.from] = null; n[m.to] = p;
            if (m.castle != 0) {
                int r = m.from >> 3, rf = m.castle == 'k' ? 7 : 0, rt = m.castle == 'k' ? 5 : 3;
                Piece rk = n[Game.at(r, rf)].copy(); rk.moved = true; n[Game.at(r, rt)] = rk; n[Game.at(r, rf)] = null;
            }
            if (p.clone) n[m.to] = null;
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
                // in check, and a rune holds every piece that could help: mate, as long as the rune is still there when the turn comes
                if (depth >= g.lookFrom && g.inCheck(side)) return -50000 - depth;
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
            List<Mv> ms = g.plainNow(me);
            if (ms.isEmpty()) ms = g.legalNow(me);
            if (ms.isEmpty()) return null;
            ms.sort((x, y) -> Integer.compare(order(g, y), order(g, x)));
            Mv bm = null; int bv = Integer.MIN_VALUE;
            g.lookFrom = Math.max(1, depth - 1);
            for (Mv m : ms) {
                Piece[] sb = g.B; int[] se = g.ep;
                int[] ne = liteEp(sb, m); g.B = lite(g, sb, m); g.ep = ne;
                int v = -search(g, Game.opp(me), depth - 1, -1_000_000, 1_000_000, me) + (noise > 0 ? R.nextInt(2 * noise + 1) - noise : 0);
                g.B = sb; g.ep = se;
                if (v > bv) { bv = v; bm = m; }
            }
            g.lookFrom = 99;
            return bm;
        }

        // ----- Hard: respect Armor of Fate -----
        // how likely the opponent is to have a rune ready on its next turn. The decks are known, the hands are not
        static double mayHold(Game g, char me, String id) {
            char op = Game.opp(me); int hand = g.hands.get(Game.ix(op)).size();
            if (g.shared()) {
                List<String> u = unseen(g, me);
                return u.contains(id) ? Math.min(1.0, (hand + 1) / (double) Math.max(1, u.size())) : 0;
            }
            if (!g.hands.get(Game.ix(op)).contains(id) && !g.deckOf(op).contains(id)) return 0;
            return Math.min(1.0, (hand + 1) / (double) Math.max(1, hand + g.deckOf(op).size()));
        }
        // the runes that turn a check into mate: Armor of Fate if only a capture answers it, Root if only one
        // piece can answer it, Temporal Anchor if the king himself has no way out
        static double[] mateRunes(Game g, char me) {
            return new double[]{mayHold(g, me, "C11"), mayHold(g, me, "C32"), mayHold(g, me, "C16")};
        }
        // the opponent is to move: how likely is it that one of its checks can be made mate with a rune like that?
        static double runeMate(Game g, char me, double[] p) {
            char op = Game.opp(me); double worst = 0;
            for (Mv m : g.gen(op, true)) {
                if (g.B[m.from].t == 'k') continue;
                Piece[] sb = g.B; int[] se = g.ep, ne = liteEp(sb, m); g.B = lite(g, sb, m); g.ep = ne;
                if (g.B[m.to] != null && g.inCheck(me)) {
                    boolean capture = true, king = false, single = true; int by = -1;
                    for (Mv r : g.gen(me, true)) {
                        if (r.to != m.to) capture = false;
                        if (g.B[r.from].t == 'k') { king = true; single = false; }
                        if (by >= 0 && by != r.from) single = false;
                        by = r.from;
                    }
                    double x = 0;
                    if (capture) x += p[0];
                    if (single) x += p[1];
                    if (!king) x += p[2];
                    worst = Math.max(worst, Math.min(1, x));
                }
                g.B = sb; g.ep = se;
            }
            return worst;
        }
        // the best move, steering away from moves that allow that mate
        static Mv waryMove(Game g, char me, int depth, int noise) {
            double[] p = mateRunes(g, me);
            if (p[0] + p[1] + p[2] <= 0 || g.bonus != null) return bestMove(g, me, depth, noise);
            List<Mv> ms = g.plainNow(me);
            if (ms.isEmpty()) return bestMove(g, me, depth, noise);
            Mv bm = null; int bv = Integer.MIN_VALUE;
            for (Mv m : ms) {
                Piece[] sb = g.B; int[] se = g.ep, ne = liteEp(sb, m); g.B = lite(g, sb, m); g.ep = ne;
                g.lookFrom = Math.max(1, depth - 1);
                int v = -search(g, Game.opp(me), depth - 1, -1_000_000, 1_000_000, me) + (noise > 0 ? R.nextInt(2 * noise + 1) - noise : 0);
                g.lookFrom = 99;
                if (v > bv && v < 40000) v -= (int) (3000 * runeMate(g, me, p));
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
            if (side == g.turn && g.noMove != null) {   // a rewound move can't be played again: look only at the others
                int best = -1_000_000;
                for (Mv m : g.plainNow(side)) {
                    Piece[] sb = g.B; int[] se = g.ep, ne = liteEp(sb, m); g.B = lite(g, sb, m); g.ep = ne;
                    best = Math.max(best, -search(g, Game.opp(side), Math.max(0, depth - 1), -1_000_000, 1_000_000, me));
                    g.B = sb; g.ep = se;
                }
                return side == me ? best : -best;
            }
            g.lookFrom = Math.max(1, depth - 1);
            int s = search(g, side, depth, -1_000_000, 1_000_000, me);
            g.lookFrom = 99;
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
            // a puppet has many strings: look first at the captures that cost the enemy most
            if (id.equals("C53")) out.sort(Comparator.comparingInt(t -> { Piece v = g.B[t.get(1)]; return v == null ? 0 : v.c == me ? 1 : -Game.worth(v.t) - Game.worth(g.B[t.get(0)].t); }));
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
                case "C21": return 120; case "C22": return 150; case "C23": return 20;  case "C24": return 200;
                case "C25": return 60;  case "C26": return 90;  case "C27": return 30;  case "C28": return 70;
                case "C29": return 50;  case "C30": return 40;  case "C31": return 40;  case "C32": return 45;
                case "C33": return 55;  case "C34": return 60;  case "C35": return -10; case "C36": return -5;
                case "C37": return 15;  case "C38": return 25;  case "C39": return -30; case "C40": return -5;
                case "C41": return 25;  case "C42": return 40; case "C43": return 50;  case "C44": return 30;
                case "C45": return 140; case "C46": return 0;   case "C47": return 120; case "C48": return 35;
                case "C49": return 110; case "C50": return 60;
                case "C51": return 70;  case "C52": return 140; case "C53": return 100; case "C54": return 40;
                case "C55": return 200; case "C56": return 60;  case "C57": return 30;  case "C58": return 40;
                case "C59": return 120; case "C60": return 220;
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
            u.removeAll(g.discOf('w')); u.removeAll(g.discOf('b'));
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

        // make the move; a king held by Temporal Anchor walks only if that is better than standing still
        static void moveOrStay(Game g, char me, Mv m) {
            if (m != null && g.mayStay(me)) {
                Game a = g.copy(), b = g.copy(); a.act(me, "pass", sm()); b.act(me, "move", mv(m));
                if (value(a, me, 1) >= value(b, me, 1)) m = null;
            }
            if (m == null || !ok(g.act(me, "move", mv(m)))) g.act(me, "pass", sm());
        }

        // the opponent (to move in t) plays its best move; then I may answer with a reaction from my real hand
        static int reply(Game t, char me, int depth) {
            if (t.over != null) return value(t, me, 0);
            char op = t.turn;
            if (op == me) return value(t, me, depth);
            Game u = t.copy();
            Mv m = bestMove(t.copy(), op, depth, 0);
            moveOrStay(u, op, m);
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
            if (t.turn != me) base -= (int) (3000 * runeMate(t.copy(), me, mateRunes(t, me)));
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
                Mv m = hard ? waryMove(s.copy(), me, depth, 0) : bestMove(s.copy(), me, depth, 0);
                moveOrStay(s, me, m);
            }
            if (s.bonus != null) takeOrSkipBonus(s, me, Math.max(1, depth - 1));
            int best = afterTurn(s, me, hard);
            if (!s.card && s.over == null)
                for (String id : new ArrayList<>(s.hands.get(Game.ix(me)))) {
                    if (!CARDS.get(id).moment().equals("after") || !s.why(me, id).isEmpty()) continue;
                    for (Map<String, String> o : options(s, me, id, 6)) {
                        Game x = s.copy();
                        if (x.act(me, "card", o) != null) continue;
                        if (x.phase.equals("move") || x.phase.equals("before")) { Mv m = bestMove(x.copy(), me, Math.max(1, depth - 1), 0); moveOrStay(x, me, m); }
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
                    if (x.phase.equals("move") || x.phase.equals("before")) { Mv m = bestMove(x.copy(), me, depth - 1, 0); moveOrStay(x, me, m); }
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
                if (g.inCheck(me)) { g.act(me, "move", mv(m)); return; }   // passing through check: the extra step is a must
                Game a = g.copy(); a.act(me, "skipbonus", sm());
                Game b = g.copy(); b.act(me, "move", mv(m));
                if (value(b, me, depth) > value(a, me, depth)) { g.act(me, "move", mv(m)); return; }
            }
            g.act(me, "skipbonus", sm());
        }

        // take exactly one action for the bot playing `me`
        static void step(Game g, char me, String lvl) {
            if (g.over != null) return;
            if (g.pickCards != null) {   // Oracle: keep the most valuable runes
                if (g.pickBy != me) return;
                String best = g.pickCards.get(0);
                for (String x : g.pickCards) if (hold(x) > hold(best)) best = x;
                g.act(me, "pick", sm("card", best));
                return;
            }
            boolean easy = lvl.equals("easy"), hard = lvl.equals("hard");
            if (g.escaping != 0 && !g.winOpen) {
                if (g.escaping != me) return;
                Mv best = null; int bs = Integer.MIN_VALUE;
                for (Mv m : g.escapeMoves(me)) {
                    Game x = g.copy(); x.act(me, "move", sm("from", "" + m.from, "to", "" + m.to));
                    int sc = eval(x, me) + (easy ? R.nextInt(200) : 0);
                    if (best == null || sc > bs) { best = m; bs = sc; }
                }
                if (best != null) g.act(me, "move", sm("from", "" + best.from, "to", "" + best.to));
                return;
            }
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
                    if (easy && R.nextInt(100) < 40) { List<Mv> ms = g.plainNow(me); m = ms.isEmpty() ? null : ms.get(R.nextInt(ms.size())); }
                    else m = hard ? waryMove(g.copy(), me, 3, 4) : bestMove(g.copy(), me, easy ? 1 : 2, easy ? 90 : 15);
                    moveOrStay(g, me, m);
                    return;
                }
                case "after":
                    if (!g.card && g.inCheck(me)) {   // left in check on purpose: cast the rune that saves the king
                        Map<String, String> c = g.rescueCard(me);
                        if (c != null && ok(g.act(me, "card", c))) return;
                    }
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
        String id; char t, c; boolean moved, clone; int lives;
        Piece(String id, char t, char c) { this.id = id; this.t = t; this.c = c; }
        Piece copy() { Piece p = new Piece(id, t, c); p.moved = moved; p.clone = clone; p.lives = lives; return p; }
    }

    static class Mv {
        int from, to, ep = -1; boolean promo; char castle = 0;
        char into = 'q';   // what a promoting pawn becomes: q, r, b or n
        Mv(int f, int t) { from = f; to = t; }
    }

    // a lasting effect of a rune. until: turn | oppTurn | ownerStart | turns | perm | use
    static class Fx {
        String card, until, target; char owner; int left, sq = -1; boolean emp;
        Fx(String card, char owner, String until, String target, int left) { this.card = card; this.owner = owner; this.until = until; this.target = target; this.left = left; }
        Fx copy() { Fx f = new Fx(card, owner, until, target, left); f.sq = sq; f.emp = emp; return f; }
    }

    static class Last {
        final int from, to, ply, over; final String id;   // over: how many pieces it passed over on a straight line (Phase Shift)
        Last(int f, int t, String id, int ply, int over) { from = f; to = t; this.id = id; this.ply = ply; this.over = over; }
    }

    static class Snap {
        Piece[] board; List<Fx> fx; int[] ep; List<List<Character>> cap; String phase;
        boolean extra; boolean[] skipDraw, capThis; String[] capBy; Last[] lastBy; int[] lastMv;
        List<List<String>> hands, decks, discards; char[] lastLost; boolean step;   // step: taken during an Empower step
    }

    // ================= THE RUNES =================
    static final class CardDef {
        private final String id, school, rarity, name, text, emp, timing, moment, dur; private final String[] prompts;
        CardDef(String id, String school, String rarity, String name, String timing, String moment, String dur, String text, String emp, String[] prompts) {
            this.id = id; this.school = school; this.rarity = rarity; this.name = name; this.timing = timing; this.moment = moment;
            this.dur = dur; this.text = text; this.emp = emp; this.prompts = prompts;
        }
        String id() { return id; } String school() { return school; } String rarity() { return rarity; } String name() { return name; }
        String text() { return text; } String emp() { return emp; } String timing() { return timing; } String moment() { return moment; }
        String dur() { return dur; } String[] prompts() { return prompts; }
    }

    static final Map<String, String> SCHOOLS = new LinkedHashMap<>();
    static {
        SCHOOLS.put("tr", "Transformation"); SCHOOLS.put("sp", "Space"); SCHOOLS.put("ti", "Time"); SCHOOLS.put("de", "Destruction");
        SCHOOLS.put("pr", "Protection"); SCHOOLS.put("bi", "Binding"); SCHOOLS.put("si", "Sight"); SCHOOLS.put("fo", "Fortune");
        SCHOOLS.put("vo", "Void"); SCHOOLS.put("bl", "Blood"); SCHOOLS.put("dm", "Dominion"); SCHOOLS.put("nc", "Necromancy");
    }

    static final Map<String, String> OPPOSITE = new HashMap<>();
    static {
        String[][] pairs = {{"de", "pr"}, {"sp", "bi"}, {"ti", "vo"}, {"tr", "si"}, {"fo", "bl"}, {"dm", "nc"}};
        for (String[] x : pairs) { OPPOSITE.put(x[0], x[1]); OPPOSITE.put(x[1], x[0]); }
    }

    // ----- deck building: 20 runes, no duplicates, at most 30 points (common 1, rare 2, ancient 4), at most 2 ancients -----
    public static final int DECK_SIZE = 20, DECK_POINTS = 30, DECK_ANCIENTS = 2;
    static int cost(String id) { String r = CARDS.get(id).rarity(); return r.equals("ancient") ? 4 : r.equals("rare") ? 2 : 1; }
    static List<String> parseDeck(String s) {
        List<String> d = new ArrayList<>();
        if (s != null) for (String x : s.split(",")) if (!x.trim().isEmpty()) d.add(x.trim());
        return d;
    }
    static String checkDeck(List<String> d) {
        if (d.isEmpty()) return "choose a deck first (build one in the deck builder)";
        Set<String> seen = new HashSet<>(); int pts = 0, anc = 0;
        for (String id : d) {
            if (!CARDS.containsKey(id)) return "the deck has an unknown rune";
            if (!seen.add(id)) return "the deck has " + CARDS.get(id).name() + " twice";
            pts += cost(id); if (CARDS.get(id).rarity().equals("ancient")) anc++;
        }
        if (d.size() != DECK_SIZE) return "a deck needs exactly " + DECK_SIZE + " runes (this one has " + d.size() + ")";
        if (pts > DECK_POINTS) return "the deck costs " + pts + " points (the limit is " + DECK_POINTS + ")";
        if (anc > DECK_ANCIENTS) return "the deck has " + anc + " ancient runes (the limit is " + DECK_ANCIENTS + ")";
        return null;
    }
    // a random legal deck, for the bots
    static List<String> randomDeck() {
        List<String> all = new ArrayList<>(CARDS.keySet()); Collections.shuffle(all);
        List<String> d = new ArrayList<>(); int pts = 0, anc = 0;
        for (String id : all) {
            if (d.size() == DECK_SIZE) break;
            int c = cost(id); boolean a = CARDS.get(id).rarity().equals("ancient");
            if (a && anc >= DECK_ANCIENTS) continue;
            if (pts + c + (DECK_SIZE - d.size() - 1) > DECK_POINTS) continue;
            d.add(id); pts += c; if (a) anc++;
        }
        return d;
    }
    static String favouriteSchool(List<String> d) {
        Map<String, Integer> n = new HashMap<>(); String best = null;
        for (String id : d == null ? new ArrayList<>(CARDS.keySet()) : d) { String s = CARDS.get(id).school(); n.put(s, n.getOrDefault(s, 0) + 1); if (best == null || n.get(s) > n.get(best)) best = s; }
        if (d == null) { List<String> k = new ArrayList<>(SCHOOLS.keySet()); return k.get(new Random().nextInt(k.size())); }
        return best;
    }

    static final Map<String, CardDef> CARDS = new LinkedHashMap<>();
    static void card(String id, String school, String rarity, String name, String timing, String moment, String dur, String text, String emp, String... prompts) {
        CARDS.put(id, new CardDef(id, school, rarity, name, timing, moment, dur, text, emp, prompts));
    }
    // timing: you | opp.  moment: before | after | instead | react.  rarity: common | rare | ancient
    static {
        // ---- Transformation ----
        card("C06", "tr", "common", "Illusion", "you", "before", "This turn",
            "One of your pawns moves as a queen this turn.",
            "One of your pawns moves as a queen this turn and on your next turn.", "Choose one of your pawns.");
        card("C20", "tr", "ancient", "Wild Growth", "you", "instead", "Instant",
            "Promote one of your pawns to a queen.",
            "Promote one of your pawns to a queen. It cannot be captured until your next turn.", "Choose one of your pawns.");
        card("C17", "tr", "rare", "Shadow Clone", "you", "before", "Until it moves",
            "Copy one of your pieces onto an empty square next to it. The clone fades after its first move.",
            "Copy one of your pieces onto an empty square next to it. The clone fades after its second move.",
            "Choose a piece to clone (not the king).", "Choose an empty square next to it.");
        card("C21", "tr", "rare", "Mimic", "you", "before", "Permanent",
            "One of your pawns becomes a copy of an enemy knight, bishop, rook or queen next to it.",
            "One of your pawns becomes a copy of an enemy knight, bishop, rook or queen within two squares of it.",
            "Choose one of your pawns.", "Choose the enemy piece to copy.");
        card("C22", "tr", "rare", "Petrify", "you", "instead", "Permanent",
            "An enemy knight or bishop turns into a pawn (not on your back rank).",
            "An enemy knight, bishop or rook turns into a pawn (not on your back rank).", "Choose the enemy piece to petrify.");
        // ---- Space ----
        card("C01", "sp", "common", "Warp Step", "you", "before", "This turn",
            "One of your pieces moves as a knight this turn.",
            "One of your pieces may move as a knight or normally this turn.", "Choose one of your pieces to warp.");
        card("C07", "sp", "common", "Phase Shift", "you", "before", "This turn",
            "Your bishop, rook or queen may jump over one piece on its move this turn.",
            "Your bishop, rook or queen may jump over any number of pieces on its move this turn.", "Choose your bishop, rook or queen.");
        card("C12", "sp", "rare", "Sudden Swap", "you", "instead", "Instant",
            "Swap the places of two of your pieces.",
            "Swap the places of two of your pieces, then make your move as usual.", "Choose the first piece to swap.", "Choose the second piece.");
        card("C03", "sp", "common", "Empower", "you", "before", "This turn",
            "After the chosen piece moves this turn, it may take one more step of one square.",
            "After the chosen piece moves this turn, it may take two more steps of one square.", "Choose the piece to empower.");
        card("C23", "sp", "common", "Chasm", "you", "before", "3 turns",
            "An empty square becomes a chasm: no piece may enter or cross it for 3 turns.",
            "An empty square becomes a chasm: no piece may enter or cross it for 6 turns.", "Choose an empty square.");
        // ---- Time ----
        card("C02", "ti", "rare", "Rewind", "opp", "react", "Instant",
            "Undo your opponent's move this turn.",
            "Undo your opponent's move this turn and draw a card.");
        card("C05", "ti", "rare", "Double Time", "you", "after", "Instant",
            "Your turn starts again: cast one more rune and make one more move. Skip your next draw.",
            "Your turn starts again: cast one more rune and make one more move.");
        card("C13", "ti", "common", "Echo Strike", "you", "after", "Instant",
            "Repeat your move: the same piece moves the same way again.",
            "The piece you just moved makes one more move, any legal move you like.");
        card("C16", "ti", "ancient", "Temporal Anchor", "opp", "react", "Until your next turn",
            "Your opponent can only move their king until your next turn.",
            "Your opponent can only move their king, and cannot cast runes, until your next turn.");
        card("C24", "ti", "ancient", "Resurrection", "you", "instead", "Instant",
            "Your last lost piece returns to an empty square on your back rank (a pawn: on your second rank).",
            "Your last lost piece returns to your back rank (a pawn: your second rank), then make your move as usual.", "Choose where it returns.");
        // ---- Destruction ----
        card("C19", "de", "ancient", "Vengeance", "opp", "react", "Instant",
            "After one of your pieces is lost this turn, destroy any enemy piece except the king.",
            "After one of your pieces is lost this turn, destroy any enemy piece except the king, and draw a card.", "Choose the enemy piece to destroy.");
        card("C25", "de", "common", "Meteor", "you", "instead", "Instant",
            "Destroy an enemy pawn on one of the four centre squares.",
            "Destroy an enemy pawn anywhere in the sixteen central squares.", "Choose the enemy pawn.");
        card("C26", "de", "rare", "Sunder", "you", "before", "Instant",
            "Destroy the enemy pawn or knight that moved on your opponent's last turn.",
            "Destroy the enemy pawn, knight or bishop that moved on your opponent's last turn.");
        card("C27", "de", "common", "Chain Blast", "you", "before", "This turn",
            "This turn, when you capture, also destroy one enemy pawn next to the captured square.",
            "This turn, when you capture, also destroy every enemy pawn next to the captured square.");
        card("C28", "de", "rare", "Firestorm", "you", "instead", "Instant",
            "Destroy every pawn on one file, yours and your opponent's.",
            "Destroy every enemy pawn on one file.", "Choose a pawn on the file to burn.");
        // ---- Protection ----
        card("C11", "pr", "common", "Armor of Fate", "you", "before", "Until your next turn",
            "One of your pieces cannot be captured until your next turn.",
            "One of your pieces cannot be captured during your opponent's next two turns.", "Choose one of your pieces (not the king).");
        card("C04", "pr", "rare", "Sacrificial Shield", "opp", "react", "Instant",
            "After an enemy piece captures one of yours this turn, destroy it too (not a king).",
            "Destroy every enemy piece that captured one of yours this turn (not a king).");
        card("C29", "pr", "rare", "Sanctuary", "you", "before", "Until your next turn",
            "Your pieces on the chosen square and the eight around it cannot be captured until your next turn.",
            "Your pieces on the chosen square and the eight around it cannot be captured during your opponent's next two turns.", "Choose one of your pieces as the centre.");
        card("C30", "pr", "common", "Guardian", "you", "before", "Until your next turn",
            "Your pieces next to your king cannot be captured until your next turn.",
            "Your pieces within two squares of your king cannot be captured until your next turn.");
        card("C31", "pr", "common", "Ward", "you", "before", "Until used",
            "The next Destruction rune your opponent casts has no effect.",
            "The next two Destruction runes your opponent casts have no effect.");
        // ---- Binding ----
        card("C10", "bi", "rare", "Frozen Tide", "you", "instead", "Opponent's next turn",
            "Your opponent cannot move pawns on their next turn.",
            "Your opponent cannot move pawns on their next turn. You still make your move.");
        card("C14", "bi", "common", "Void Field", "you", "before", "3 turns",
            "No one may castle for 3 turns.",
            "No one may castle for 6 turns.");
        card("C32", "bi", "common", "Root", "you", "before", "Opponent's next turn",
            "An enemy piece (not the king) cannot move on your opponent's next turn.",
            "An enemy piece (not the king) cannot move on your opponent's next two turns.", "Choose the enemy piece to root.");
        card("C33", "bi", "rare", "Snare", "opp", "react", "Opponent's next turn",
            "The piece your opponent just moved (not the king) is rooted: it gives no check, guards nothing, and cannot move on their next turn.",
            "The piece your opponent just moved (not the king) is rooted: it gives no check, guards nothing, and cannot move on their next turn. So is every enemy piece (not the king) next to one of your pawns, knights or bishops.");
        card("C34", "bi", "rare", "Silence", "you", "before", "Until your next turn",
            "Your opponent cannot cast runes until your next turn.",
            "Your opponent cannot cast runes during their next two turns.");
        // ---- Sight ----
        card("C09", "si", "rare", "Mirror Move", "opp", "react", "Instant",
            "Copy your opponent's move this turn with one of your pieces, if that piece could move that way.",
            "Any of your pieces (not the king) copies your opponent's move exactly as they made it, runes included.", "Choose the piece that copies the move.");
        card("C35", "si", "common", "Oracle", "you", "before", "Instant",
            "Look at the top three cards of the deck. Keep one; the others go to the bottom.",
            "Look at the top three cards of the deck. Keep two; the other goes to the bottom.");
        card("C36", "si", "common", "Unveil", "you", "before", "Until your next turn",
            "See your opponent's hand until your next turn.",
            "See your opponent's hand until your next turn, then choose one rune in it and throw it away.");
        card("C37", "si", "common", "Revelation", "you", "before", "Instant",
            "Your opponent's shadow clones vanish and their Transformation effects end.",
            "Your opponent's shadow clones vanish and their Transformation and Space effects end.");
        card("C38", "si", "common", "Pierce the Veil", "you", "before", "This turn",
            "This turn your pieces may capture pieces protected by Armor of Fate, Sanctuary or Guardian.",
            "This turn your pieces may capture protected pieces, and you see your opponent's hand.");
        // ---- Fortune ----
        card("C15", "fo", "common", "Knight's Debt", "you", "before", "Permanent",
            "Whenever one of your knights is lost, draw 2 cards.",
            "Whenever one of your knights or bishops is lost, draw 2 cards.");
        card("C39", "fo", "common", "Windfall", "you", "before", "Instant",
            "Draw 2 cards.",
            "Draw 3 cards.");
        card("C40", "fo", "common", "Gamble", "you", "before", "Instant",
            "Discard your hand, then draw that many cards plus one.",
            "Discard your hand, then draw that many cards plus two.");
        card("C41", "fo", "common", "Tithe", "you", "before", "This turn",
            "This turn, draw a card whenever you capture.",
            "This turn, draw two cards whenever you capture.");
        card("C42", "fo", "rare", "Overflow", "you", "before", "Next turn",
            "On your next turn you may cast two runes instead of one.",
            "Cast two more runes this turn.");
        // ---- Void ----
        card("C08", "vo", "rare", "Blitz Counter", "opp", "react", "Instant",
            "Cancel the rune your opponent just cast.",
            "Cancel the rune your opponent just cast, and draw a card.");
        card("C18", "vo", "common", "Dispel Mist", "you", "before", "Instant",
            "Remove all lasting effects, yours and your opponent's.",
            "Remove all of your opponent's lasting effects.");
        card("C43", "vo", "rare", "Null Field", "you", "after", "Opponent's next turn",
            "No one may cast runes until the end of your opponent's next turn.",
            "Your opponent may not cast runes until the end of their next turn.");
        card("C44", "vo", "common", "Unravel", "you", "before", "Instant",
            "Choose a square: every effect on it, and on the piece standing there, ends. A root, an armour, a chasm, a sanctuary, a shadow clone.",
            "Choose a square: every effect on it, and on the piece standing there, ends. So do all of your opponent's other lasting effects.", "Choose the square to unravel.");
        card("C45", "vo", "ancient", "Absorb", "opp", "react", "Instant",
            "Cancel the rune your opponent just cast and take it into your hand.",
            "Cancel the rune your opponent just cast, take it into your hand, and draw a card.");
        // ---- Blood ----
        card("C46", "bl", "common", "Sacrifice", "you", "before", "Instant",
            "Destroy one of your pawns: draw 2 cards.",
            "Destroy one of your pawns: draw 3 cards.", "Choose the pawn to sacrifice.");
        card("C47", "bl", "rare", "Blood Pact", "you", "instead", "Instant",
            "Destroy one of your knights or bishops: one of your pawns becomes a queen.",
            "Destroy one of your knights or bishops: one of your pawns becomes a queen. Then make your move as usual.",
            "Choose the knight or bishop to give up.", "Choose the pawn to crown.");
        card("C48", "bl", "common", "Martyr", "opp", "react", "Instant",
            "After enemy pieces capture yours this turn, each of them is rooted for its next turn.",
            "After enemy pieces capture yours this turn, each of them is rooted for its next two turns.");
        card("C49", "bl", "rare", "Blood Price", "you", "instead", "Instant",
            "Destroy one of your pieces, then an enemy piece of equal or lower value.",
            "Destroy one of your pieces, then an enemy piece of equal or lower value. Then make your move as usual.",
            "Choose your piece to give up.", "Choose the enemy piece to destroy.");
        card("C50", "bl", "common", "Frenzy", "you", "after", "Instant",
            "Destroy one of your pawns: take one extra move this turn.",
            "Destroy one of your pawns: take one extra move this turn, and draw a card.", "Choose the pawn to sacrifice.");
    }
    static {
        // ---- Dominion: bend the enemy's pieces to your will ----
        card("C51", "dm", "common", "Charm", "you", "instead", "Instant",
            "Instead of your move, move an enemy pawn or knight that stands next to one of your pieces, using its own moves. It can't capture.",
            "Move the charmed piece, then make your move as usual.", "Choose the enemy pawn or knight to charm.", "Choose where it goes.");
        card("C52", "dm", "rare", "Turncoat", "you", "instead", "Permanent",
            "Instead of your move, an enemy pawn, knight or bishop next to two or more of your pieces joins your army for good. So does a rook or queen, if your pieces fill every square around it.",
            "A rook or queen turns with only half the squares around it filled, and then you make your move as usual.", "Choose the enemy piece to turn.");
        card("C53", "dm", "rare", "Puppet", "you", "instead", "Instant",
            "Instead of your move, move any enemy piece except the king, using its own moves. It can't capture.",
            "The puppet can capture too, and then you make your move as usual. If it captures a piece of its own colour, both disappear.", "Choose the enemy piece to move.", "Choose where it goes.");
        card("C54", "dm", "common", "Mass Hysteria", "you", "before", "Instant",
            "Two enemy pieces standing next to each other (not the king) swap places.",
            "Two enemy pieces up to two squares apart (not the king) swap places.", "Choose the first enemy piece.", "Choose the piece it swaps with.");
        card("C55", "dm", "ancient", "Crown of Command", "you", "instead", "Permanent",
            "Instead of your move, an enemy piece next to your king (not their king) joins your army. It can get you out of check, even out of checkmate.",
            "The piece giving check joins you from wherever it stands, or any enemy piece next to your king; then make your move as usual.", "Choose the enemy piece to command.");
        // ---- Necromancy: the dead of both sides answer to you ----
        card("C56", "nc", "common", "Raise Dead", "you", "instead", "Instant",
            "Instead of your move, a fallen pawn, yours or your opponent's, rises as your pawn on an empty square of your second rank.",
            "Raise it, then make your move as usual.", "Choose where the pawn rises.");
        card("C57", "nc", "common", "Bone Wall", "you", "before", "3 turns",
            "Raise a pawn of bone on an empty square of your half of the board. It can't move or capture, but it blocks, and it can be captured. It crumbles after three turns.",
            "Raise it on any empty square except the first and last ranks; it stands for five turns.", "Choose where the wall rises.");
        card("C58", "nc", "common", "Soul Harvest", "you", "before", "This turn",
            "This turn, every enemy piece you capture rises again as your pawn on your second rank (if there is room).",
            "This turn, every enemy piece you capture rises again on your side as itself: a queen stays a queen.");
        card("C59", "nc", "rare", "Army of the Dead", "you", "instead", "Instant",
            "Instead of your move, up to three fallen pawns, yours or your opponent's, rise as your pawns on your second rank.",
            "Up to four rise, and then you make your move as usual.");
        card("C60", "nc", "ancient", "Grave Robber", "you", "instead", "Instant",
            "Instead of your move, the last piece your opponent lost rises on your side, on your back rank (a pawn on your second rank).",
            "Choose any piece your opponent has lost, then make your move as usual.", "Choose where it rises.");
    }
    // runes whose own action changes the board: under the Checkmate Rule they may never give checkmate directly
    // runes that may never give checkmate by their own action
    static final Set<String> DIRECT = setOf("C02", "C04", "C09", "C12", "C13", "C17", "C18", "C19", "C20", "C21", "C22", "C24", "C25",
            "C26", "C28", "C37", "C44", "C46", "C47", "C49", "C50", "C51", "C52", "C53", "C54", "C55", "C56", "C57", "C59", "C60");
    // runes Temporal Anchor stops, because they change the board
    static final Set<String> BOARD_CHANGING = setOf("C02", "C04", "C05", "C09", "C12", "C13", "C17", "C19", "C20", "C21", "C22", "C23", "C24",
            "C25", "C26", "C28", "C37", "C44", "C46", "C47", "C49", "C50", "C51", "C52", "C53", "C54", "C55", "C56", "C57", "C59", "C60");
    // instead-of-move runes that, when empowered, still let you move
    static final Set<String> EMP_KEEPS_MOVE = setOf("C10", "C12", "C24", "C47", "C49", "C51", "C52", "C53", "C55", "C56", "C59", "C60");

    static class Game {
        static final Map<Character, String> NAMES = new HashMap<>();
        static { NAMES.put('k', "King"); NAMES.put('q', "Queen"); NAMES.put('r', "Rook"); NAMES.put('b', "Bishop"); NAMES.put('n', "Knight"); NAMES.put('p', "Pawn"); NAMES.put('h', "Chasm"); }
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
        static int dist(int a, int b) { return Math.max(Math.abs((a >> 3) - (b >> 3)), Math.abs((a & 7) - (b & 7))); }
        static int worth(char t) { switch (t) { case 'p': return 1; case 'n': case 'b': return 3; case 'r': return 5; case 'q': return 9; default: return 100; } }

        Piece[] B = new Piece[64];
        char turn = 'w';
        int ply = 1, clones = 0, holes = 0;
        String phase = "draw", over = null;
        final List<List<String>> hands = listOf(new ArrayList<>(), new ArrayList<>());
        // each player's deck and discard pile; in common-deck mode both players share the same two lists
        List<List<String>> decks = two(new ArrayList<>(), null), discards = two(new ArrayList<>(), null);
        String[] attune = new String[2];   // Attunement mode: each player's chosen school
        static List<List<String>> two(List<String> a, List<String> b) { List<List<String>> r = new ArrayList<>(); r.add(a); r.add(b == null ? a : b); return r; }
        static List<List<String>> copyPair(List<List<String>> p) { List<String> x = new ArrayList<>(p.get(0)); return two(x, p.get(1) == p.get(0) ? null : new ArrayList<>(p.get(1))); }
        List<String> deckOf(char c) { return decks.get(ix(c)); }
        List<String> discOf(char c) { return discards.get(ix(c)); }
        boolean shared() { return decks.get(0) == decks.get(1); }
        List<Fx> fx = new ArrayList<>();
        int[] ep = null, lastMv = null, noMove = null;   // noMove: a rewound move that may not be played again this turn
        Last[] lastBy = new Last[2];
        List<List<Character>> cap = listOf(new ArrayList<>(), new ArrayList<>());
        boolean[] capThis = new boolean[2], skipDraw = new boolean[2]; String[] capBy = {"", ""};
        boolean card, react, extra, discarding, moved, doubled;   // doubled: Double Time was cast this turn
        int castsLeft = 1, castsBefore = 1; int[] nextCasts = new int[2], nextBefore = new int[2];   // Overflow: more than one rune in a turn
        String bonus = null; int bonusLeft = 0; boolean bonusFree = false;   // bonusFree: an empowered Echo Strike, any legal move of that piece
          // Empower: the piece that may take bonus steps, and how many
        Snap undo, cardSnap;
        Snap rescueSnap;                         // the board before a move that left the king in check (taken back if the rescue fails)
        String lastCard = null;                   // the rune the player to move cast this turn (for Blitz Counter / Absorb)
        String[] runeSchool = new String[2]; int[] runePly = {-99, -99};   // resonance
        char[] lastLost = new char[2];            // for Resurrection
        char pickBy = ' '; List<String> pickCards = null; int pickCount = 0; boolean pickResume = false, pickToss = false;   // Oracle; pickToss: an empowered Unveil throws away a rune of the opponent's
        boolean curEmp = false;
        final LinkedList<String[]> log = new LinkedList<>();
        boolean winOpen; int winId; long winEnds; String winThen, winWhy;
        char escaping = 0;   // a rune left this player's king in check on the opponent's turn: they move out of it first

        boolean sim = false;
        // Adventure puzzles: no reshuffling of discards, turns counted, the opponent's opening actions scripted
        boolean puzzle = false; int pzTurns = 0; String[] began = null;   // began: which piece stood where when White's turn began
        List<String> script = null; int scriptAt = 0;
        boolean dummy = false;   // a lesson's opponent: it only shuffles, never fights back
        // positions seen since the last capture or pawn move, for the repetition and fifty-move draws
        static final class Hist {
            final String key, pawns; final int pieces, quiet; final Hist prev;
            Hist(String key, String pawns, int pieces, int quiet, Hist prev) { this.key = key; this.pawns = pawns; this.pieces = pieces; this.quiet = quiet; this.prev = prev; }
        }
        Hist hist = null;

        Game() { this(true); }

        Game(boolean setup) { if (setup) init(null, null, null, null); }

        // personal decks (null = the common deck of all runes) and attuned schools (null = none)
        Game(List<String> dw, List<String> db, String aw, String ab) { init(dw, db, aw, ab); }

        void init(List<String> dw, List<String> db, String aw, String ab) {
            String back = "rnbqkbnr";
            for (int f = 0; f < 8; f++) {
                B[f] = new Piece("b" + back.charAt(f) + f, back.charAt(f), 'b');
                B[8 + f] = new Piece("bp" + f, 'p', 'b');
                B[48 + f] = new Piece("wp" + f, 'p', 'w');
                B[56 + f] = new Piece("w" + back.charAt(f) + f, back.charAt(f), 'w');
            }
            if (dw == null || db == null) { List<String> all = new ArrayList<>(CARDS.keySet()); Collections.shuffle(all); decks = two(all, null); discards = two(new ArrayList<>(), null); }
            else { List<String> a = new ArrayList<>(dw), b = new ArrayList<>(db); Collections.shuffle(a); Collections.shuffle(b); decks = two(a, b); discards = two(new ArrayList<>(), new ArrayList<>()); }
            attune[0] = aw; attune[1] = ab;
            drawTo('w', 5); drawTo('b', 5);
            log("New game" + (shared() ? " with the common deck" : " with personal decks") + ". Each player holds five runes. White to play.", ' ');
            for (int i = 0; i < 2; i++) if (attune[i] != null) log(cn(col(i)) + " is attuned to " + ("all".equals(attune[i]) ? "every school" : SCHOOLS.get(attune[i])), col(i));
        }

        long logSeq = 0;
        int logSeqSnapshot() { return (int) logSeq; }
        void log(String t, char c) { logSeq++; log.addFirst(new String[]{t, c == ' ' ? "" : cs(c)}); while (log.size() > 80) log.removeLast(); }
        // what a rune does, shown under its line in the log so nobody has to know the runes by heart
        static String runeText(CardDef C, boolean emp) { return emp ? C.text() + " Empowered: " + C.emp() : C.text(); }
        void withText(CardDef C) { String[] l = log.getFirst(); log.set(0, new String[]{l[0], l[1], runeText(C, false)}); }

        // ----- effects -----
        Fx fxOn(String card, String id) { for (Fx e : fx) if (e.card.equals(card) && id.equals(e.target)) return e; return null; }
        boolean has(String card, String id) { return fxOn(card, id) != null; }
        boolean held(Piece p) { return has("C32", p.id) || p.id.startsWith("bone"); }   // rooted, or a wall of bone
        boolean anyFx(String card) { for (Fx e : fx) if (e.card.equals(card)) return true; return false; }
        Fx owned(String card, char owner) { for (Fx e : fx) if (e.card.equals(card) && e.owner == owner) return e; return null; }
        boolean fxOwnedBy(String card, char owner) { return owned(card, owner) != null; }
        int sqOf(String id) { for (int i = 0; i < 64; i++) if (B[i] != null && B[i].id.equals(id)) return i; return -1; }
        boolean frozen(char c) { return fxOwnedBy("C10", opp(c)); }
        // Temporal Anchor holds every piece but the king, who may walk (not castle) or stay where he is
        boolean anchored(char c) { return fxOwnedBy("C16", opp(c)); }
        boolean mayStay(char c) { return anchored(c) && bonus == null && !inCheck(c); }
        boolean silenced(char c) {
            if (fxOwnedBy("C34", opp(c))) return true;
            for (Fx e : fx) if (e.card.equals("C43") && (!e.emp || e.owner != c)) return true;
            return false;
        }
        boolean sanctuaryAt(int q) { for (Fx f : fx) if (f.card.equals("C29") && dist(q, f.sq) <= 1) return true; return false; }
        void removeFxOn(String id) { fx.removeIf(e -> id.equals(e.target)); }

        // can this piece be captured right now?
        boolean immune(Piece p) {
            if (p.t == 'h') return true;
            if (turn != p.c && fxOwnedBy("C38", opp(p.c))) return false;   // Pierce the Veil
            if (has("C11", p.id)) return true;
            int s = -2;
            for (Fx e : fx) {
                if (e.owner != p.c) continue;
                if (e.card.equals("C29")) { if (s == -2) s = sqOf(p.id); if (s >= 0 && dist(s, e.sq) <= 1) return true; }
                if (e.card.equals("C30") && p.t != 'k') {
                    if (s == -2) s = sqOf(p.id);
                    int k = kingSq(B, p.c);
                    if (s >= 0 && k >= 0 && dist(s, k) <= (e.emp ? 2 : 1)) return true;
                }
            }
            return false;
        }

        // ----- chess rules -----
        static boolean attacked(Piece[] B, int sq, char by) { return attacked(B, sq, by, true, null); }

        static boolean attacked(Piece[] B, int sq, char by, boolean pawns, java.util.function.Predicate<Piece> skip) {
            int r = sq >> 3, f = sq & 7;
            for (int[] o : NO) { int q = at(r + o[0], f + o[1]); if (q >= 0 && B[q] != null && B[q].c == by && B[q].t == 'n' && (skip == null || !skip.test(B[q]))) return true; }
            for (int[] o : KO) { int q = at(r + o[0], f + o[1]); if (q >= 0 && B[q] != null && B[q].c == by && B[q].t == 'k' && (skip == null || !skip.test(B[q]))) return true; }
            int pr = by == 'w' ? r + 1 : r - 1;
            if (pawns) for (int b : new int[]{-1, 1}) { int q = at(pr, f + b); if (q >= 0 && B[q] != null && B[q].c == by && B[q].t == 'p' && (skip == null || !skip.test(B[q]))) return true; }
            for (int[] o : KO) {
                char sl = Math.abs(o[0]) + Math.abs(o[1]) == 1 ? 'r' : 'b';
                int rr = r + o[0], ff = f + o[1];
                while (true) {
                    int q = at(rr, ff); if (q < 0) break;
                    Piece p = B[q];
                    if (p != null) { if (p.c == by && (p.t == 'q' || p.t == sl) && (skip == null || !skip.test(p))) return true; break; }
                    rr += o[0]; ff += o[1];
                }
            }
            return false;
        }
        static int kingSq(Piece[] B, char c) { for (int i = 0; i < 64; i++) if (B[i] != null && B[i].c == c && B[i].t == 'k') return i; return -1; }
        boolean inCheck(char c) { int k = kingSq(B, c); return k >= 0 && attackedNow(B, k, opp(c)); }

        void add(List<Mv> out, int from, int to, Piece p, boolean useFx) {
            Piece tp = B[to];
            if (tp != null && (tp.c == p.c || tp.t == 'k' || tp.t == 'h' || (useFx && immune(tp)))) return;
            Mv m = new Mv(from, to);
            m.promo = p.t == 'p' && (to >> 3) == (p.c == 'w' ? 0 : 7);
            out.add(m);
        }

        void pieceMoves(int q, Piece p, boolean useFx, List<Mv> out) {
            if (p.t == 'h') return;
            if (useFx && has("C32", p.id)) return;   // Root
            if (p.id.startsWith("bone")) return;   // a wall of bone never moves
            Fx warp = useFx ? fxOn("C01", p.id) : null;
            boolean ill = useFx && p.t == 'p' && has("C06", p.id);
            // Frozen Tide stops pawns, but a later Illusion on a pawn wins (last continuing effect played takes precedence)
            if (useFx && p.t == 'p' && frozen(p.c) && !ill) return;
            Fx ph = useFx ? fxOn("C07", p.id) : null;
            char t = p.t;
            if (warp != null && !warp.emp) t = 'n'; else if (ill) t = 'q';
            movesAs(q, p, t, useFx, ph == null ? 0 : ph.emp ? 99 : 1, out);
            if (warp != null && warp.emp && t != 'n') movesAs(q, p, 'n', useFx, 0, out);
        }

        void movesAs(int q, Piece p, char t, boolean useFx, int jumps, List<Mv> out) {
            int r = q >> 3, f = q & 7, dir = p.c == 'w' ? -1 : 1, last = p.c == 'w' ? 0 : 7;
            if (t == 'n') { for (int[] o : NO) { int d = at(r + o[0], f + o[1]); if (d >= 0) add(out, q, d, p, useFx); } return; }
            if (t == 'k') {
                for (int[] o : KO) { int d = at(r + o[0], f + o[1]); if (d >= 0) add(out, q, d, p, useFx); }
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
                int maxF = !p.moved || r == (p.c == 'w' ? 6 : 1) ? 2 : 1;   // any pawn on its own starting rank may step two (also one brought back by a rune)
                for (int i = 1; i <= maxF; i++) {
                    int d = at(r + dir * i, f); if (d < 0 || B[d] != null) break;
                    Mv m = new Mv(q, d); m.promo = (d >> 3) == last; out.add(m);
                }
                for (int b : new int[]{-1, 1}) {
                    int d = at(r + dir, f + b); if (d < 0) continue;
                    if (B[d] != null) { if (B[d].c != p.c) add(out, q, d, p, useFx); }
                    else if (ep != null && ep[0] == d) {
                        Piece vp = B[ep[1]];
                        if (vp != null && vp.c == opp(p.c) && !(useFx && immune(vp))) { Mv m = new Mv(q, d); m.ep = ep[1]; out.add(m); }
                    }
                }
                return;
            }
            int[][] dirs = t == 'r' ? RD : t == 'b' ? BD : KO;
            for (int[] o : dirs) {
                int rr = r + o[0], ff = f + o[1], skip = jumps;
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
        // Rule: you may leave or put your own king in check if, the same turn, an after-move rune you hold
        // can then remove the check (for example Echo Strike capturing the checking piece).
        List<Mv> legalNow(char c) {
            if (bonus != null && c == turn) return bonusMoves(c);
            List<Mv> out = gen(c, true);
            if (c == turn && (phase.equals("before") || phase.equals("move"))) out.addAll(rescueMoves(c));
            if (c == turn && noMove != null) out.removeIf(m -> m.from == noMove[0] && m.to == noMove[1]);
            return out;
        }
        // the moves without that exception (what the bots use)
        List<Mv> plainNow(char c) {
            List<Mv> out = bonus != null && c == turn ? bonusMoves(c) : gen(c, true);
            if (c == turn && noMove != null) out.removeIf(m -> m.from == noMove[0] && m.to == noMove[1]);
            return out;
        }

        boolean holdsAfterRune(char c) {
            for (String id : hands.get(ix(c))) { CardDef C = CARDS.get(id); if (C.timing().equals("you") && C.moment().equals("after")) return true; }
            return false;
        }
        // moves that leave the king in check, but that an after-move rune in hand can then put right
        List<Mv> rescueMoves(char c) {
            List<Mv> out = new ArrayList<>();
            if (card || extra || pickCards != null || !holdsAfterRune(c)) return out;
            List<Mv> raw = new ArrayList<>();
            for (int q = 0; q < 64; q++) if (B[q] != null && B[q].c == c && !(anchored(c) && B[q].t != 'k')) pieceMoves(q, B[q], true, raw);
            if (anchored(c)) raw.removeIf(m -> m.castle != 0);
            for (Mv m : raw) {
                if (!leavesCheck(m, c)) continue;
                Game x = copy(); x.trial = true;
                x.doMove(m, true); x.moved = true; x.phase = "after"; x.extra = false;
                if (x.rescueCard(c) != null) out.add(m);
            }
            return out;
        }
        // an after-move rune that gets the king out of check now
        Map<String, String> rescueCard(char c) {
            for (String id : new ArrayList<>(hands.get(ix(c)))) {
                CardDef C = CARDS.get(id);
                if (!C.timing().equals("you") || !C.moment().equals("after") || !why(c, id).isEmpty()) continue;
                for (List<Integer> tg : targetCombos(id, c)) {
                    Game y = copy(); y.trial = true;
                    y.playCard(c, id, tg, true);
                    if (!y.inCheck(c) || (y.phase.equals("move") && !y.legalNow(c).isEmpty())) {
                        StringBuilder sb = new StringBuilder();
                        for (int t : tg) { if (sb.length() > 0) sb.append(','); sb.append(t); }
                        return sm("card", id, "targets", sb.toString());
                    }
                }
            }
            return null;
        }

        // Empower's bonus step: one square in any direction (pawns: one step forward, or a forward capture)
        List<Mv> bonusMoves(char c) {
            List<Mv> out = new ArrayList<>();
            int q = sqOf(bonus);
            if (q >= 0 && anchored(c) && B[q].t != 'k') return out;
            if (q >= 0 && bonusFree) { out = gen(c, true); out.removeIf(m -> m.from != q); return out; }
            if (q < 0) return out;
            Piece p = B[q]; int r = q >> 3, f = q & 7;
            if (has("C32", p.id)) return out;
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
            if (p == null || (anchored(me) && p.t != 'k')) return out;
            Fx tmp = card == null ? null : new Fx(card, me, "turn", p.id, 0);
            if (tmp != null) fx.add(tmp);
            List<Mv> ms = new ArrayList<>();
            pieceMoves(q, p, true, ms);
            if (tmp != null) fx.remove(tmp);
            for (Mv m : ms) if (!leavesCheck(m, me)) out.add(m.to);
            return out;
        }
        // a movement rune is only worth casting on a piece it actually helps
        boolean helps(String card, int q, char me) {
            List<Integer> with = destWith(card, q, me);
            if (card.equals("C03")) return !with.isEmpty();
            if (card.equals("C07")) { with.removeAll(destWith(null, q, me)); }
            return !with.isEmpty();
        }

        List<Mv> gen(char c, boolean useFx) {
            List<Mv> out = new ArrayList<>();
            boolean held = useFx && anchored(c);
            for (int q = 0; q < 64; q++) if (B[q] != null && B[q].c == c && !(held && B[q].t != 'k')) pieceMoves(q, B[q], useFx, out);
            if (held) out.removeIf(m -> m.castle != 0);
            out.removeIf(m -> leavesCheck(m, c) && !(useFx && empowerSaves(m, c)));
            // a chasm or other effect that ends with this turn can't be what keeps your king safe
            if (useFx && c == turn) { List<Fx> end = endingNow(c); end.removeIf(e -> e.card.equals("C03")); if (!end.isEmpty()) out.removeIf(m -> leavesCheckAfter(m, c, end) && !empowerSaves(m, c)); }
            return out;
        }

        // Empower: a move may pass through check if the piece's extra step can then bring the king to safety
        boolean empowerSaves(Mv m, char c) {
            Piece p = B[m.from]; if (p == null || bonus != null || has("C32", p.id)) return false;
            Fx ef = fxOn("C03", p.id); if (ef == null) return false;
            Piece[] n = B.clone(); n[m.to] = p; n[m.from] = null; if (m.ep >= 0) n[m.ep] = null;
            return stepSaves(n, m.to, p, c, ef.emp ? 2 : 1);
        }
        boolean stepSaves(Piece[] n, int q, Piece p, char c, int left) {
            int r = q >> 3, f = q & 7; List<Integer> ds = new ArrayList<>();
            if (p.t == 'p') {
                int dir = p.c == 'w' ? -1 : 1, d = at(r + dir, f); if (d >= 0 && n[d] == null) ds.add(d);
                for (int b : new int[]{-1, 1}) { int x = at(r + dir, f + b); if (x >= 0 && n[x] != null && n[x].c != p.c && n[x].t != 'k' && n[x].t != 'h') ds.add(x); }
            } else for (int[] o : KO) { int d = at(r + o[0], f + o[1]); if (d >= 0 && (n[d] == null || (n[d].c != p.c && n[d].t != 'k' && n[d].t != 'h'))) ds.add(d); }
            for (int d : ds) {
                Piece[] b = n.clone(); b[d] = p; b[q] = null;
                int k = kingSq(b, c); if (k < 0 || !attackedNow(b, k, opp(c))) return true;
                if (left > 1 && stepSaves(b, d, p, c, left - 1)) return true;
            }
            return false;
        }

        // effects that will be gone by the time the opponent can move: those ending with c's turn, and the opponent's own that end as their turn starts
        List<Fx> endingNow(char c) {
            List<Fx> out = new ArrayList<>();
            for (Fx e : fx) {
                if (e.until.equals("turn") || (e.until.equals("turns") && e.left <= 1) || (e.until.equals("oppTurn") && e.owner != c && e.left <= 1)
                    || (e.until.equals("ownerStart") && e.owner == opp(c) && e.left <= 1)) out.add(e);
            }
            return out;
        }
        // is c's king attacked on board n once the effects in `end` are gone?
        boolean attackedAfter(Piece[] n, char c, List<Fx> end) {
            Piece[] b = n.clone();
            for (int q = 0; q < 64; q++) if (b[q] != null && b[q].t == 'h') for (Fx e : end) if (b[q] != null && b[q].id.equals(e.target)) b[q] = null;
            List<Fx> keep = fx; fx = new ArrayList<>(fx); fx.removeAll(end);
            try { int k = kingSq(b, c); return k >= 0 && attackedNow(b, k, opp(c)); } finally { fx = keep; }
        }
        boolean leavesCheckAfter(Mv m, char c, List<Fx> end) {
            Piece[] n = B.clone(); Piece p = n[m.from];
            n[m.to] = p; n[m.from] = null; if (m.ep >= 0) n[m.ep] = null;
            return attackedAfter(n, c, end);
        }

        // would `victim` be in check on this board?
        boolean checkOn(Piece[] n, char victim) { int k = kingSq(n, victim); return k >= 0 && attackedNow(n, k, opp(victim)); }

        // Checkmate Rule: a piece cannot give check with a move a card has made impossible.
        // Pieces held by Temporal Anchor or Root, and pawns under Frozen Tide, threaten nothing.
        boolean attackedNow(Piece[] n, int sq, char by) {
            boolean anchor = anchored(by);   // only the king can still take
            return attacked(n, sq, by, !frozen(by), p -> held(p) || anchor && p.t != 'k');
        }

        // ----- deck -----
        String pull(char c) {
            List<String> d = deckOf(c), x = discOf(c);
            if (d.isEmpty()) {
                // only the shared common deck is reshuffled; a personal deck that runs out stays empty
                if (x.isEmpty() || puzzle || !shared()) return null;
                d.addAll(x); x.clear(); Collections.shuffle(d);
                log((shared() ? "The" : cn(c) + "'s") + " discard pile is shuffled back into the deck", ' ');
            }
            return d.remove(d.size() - 1);
        }
        int drawTo(char c, int n) { int k = 0; for (int i = 0; i < n; i++) { String x = pull(c); if (x != null) { hands.get(ix(c)).add(x); k++; } } return k; }

        // ----- snapshots -----
        Piece[] copyBoard() { Piece[] n = new Piece[64]; for (int i = 0; i < 64; i++) n[i] = B[i] == null ? null : B[i].copy(); return n; }
        List<List<Character>> copyCap() { return listOf(new ArrayList<>(cap.get(0)), new ArrayList<>(cap.get(1))); }
        Snap copySnap(Snap o) {
            if (o == null) return null;
            Snap s = new Snap();
            s.board = new Piece[64]; for (int i = 0; i < 64; i++) s.board[i] = o.board[i] == null ? null : o.board[i].copy();
            s.fx = new ArrayList<>(); for (Fx e : o.fx) s.fx.add(e.copy());
            s.ep = o.ep == null ? null : o.ep.clone(); s.cap = listOf(new ArrayList<>(o.cap.get(0)), new ArrayList<>(o.cap.get(1)));
            s.phase = o.phase; s.extra = o.extra; s.skipDraw = o.skipDraw.clone(); s.capThis = o.capThis.clone(); s.capBy = o.capBy.clone();
            s.lastBy = o.lastBy.clone(); s.lastMv = o.lastMv == null ? null : o.lastMv.clone();
            s.hands = listOf(new ArrayList<>(o.hands.get(0)), new ArrayList<>(o.hands.get(1)));
            s.decks = copyPair(o.decks); s.discards = copyPair(o.discards); s.lastLost = o.lastLost.clone(); s.step = o.step;
            return s;
        }

        // independent copy used by the bots to try things out
        Game copy() {
            Game n = new Game(false);
            n.B = copyBoard(); n.turn = turn; n.ply = ply; n.clones = clones; n.holes = holes; n.phase = phase; n.over = over;
            for (int i = 0; i < 2; i++) n.hands.get(i).addAll(hands.get(i));
            n.decks = copyPair(decks); n.discards = copyPair(discards); n.attune = attune.clone();
            for (Fx e : fx) n.fx.add(e.copy());
            n.ep = ep == null ? null : ep.clone(); n.lastMv = lastMv == null ? null : lastMv.clone(); n.noMove = noMove; n.lastBy = lastBy.clone();
            n.cap = copyCap(); n.capThis = capThis.clone(); n.capBy = capBy.clone(); n.skipDraw = skipDraw.clone();
            n.bonusFree = bonusFree; n.castsLeft = castsLeft; n.nextCasts = nextCasts.clone(); n.castsBefore = castsBefore; n.nextBefore = nextBefore.clone(); n.card = card; n.react = react; n.extra = extra; n.doubled = doubled; n.discarding = discarding; n.moved = moved; n.bonus = bonus; n.bonusLeft = bonusLeft;
            n.undo = copySnap(undo); n.cardSnap = copySnap(cardSnap); n.rescueSnap = copySnap(rescueSnap); n.lastCard = lastCard;
            n.runeSchool = runeSchool.clone(); n.runePly = runePly.clone(); n.lastLost = lastLost.clone();
            n.pickBy = pickBy; n.pickCards = pickCards == null ? null : new ArrayList<>(pickCards); n.pickCount = pickCount; n.pickResume = pickResume; n.pickToss = pickToss;
            n.winOpen = winOpen; n.winThen = winThen; n.winId = winId; n.sim = true; n.escaping = escaping;
            n.puzzle = puzzle; n.pzTurns = pzTurns; n.began = began; n.script = script; n.scriptAt = scriptAt; n.discarding = discarding;
            n.dummy = dummy; n.hist = hist; n.robPick = robPick;
            return n;
        }

        Snap snap() {
            Snap s = new Snap();
            s.board = copyBoard(); s.fx = new ArrayList<>(); for (Fx e : fx) s.fx.add(e.copy());
            s.ep = ep == null ? null : ep.clone(); s.cap = copyCap(); s.phase = phase; s.extra = extra;
            s.skipDraw = skipDraw.clone(); s.capThis = capThis.clone(); s.capBy = capBy.clone(); s.lastBy = lastBy.clone(); s.lastMv = lastMv == null ? null : lastMv.clone();
            s.hands = listOf(new ArrayList<>(hands.get(0)), new ArrayList<>(hands.get(1)));
            s.decks = copyPair(decks); s.discards = copyPair(discards); s.lastLost = lastLost.clone(); s.step = bonus != null && !bonusFree;
            return s;
        }

        void restore(Snap s) {
            B = s.board; fx = s.fx; ep = s.ep; cap = s.cap; phase = s.phase; extra = s.extra; skipDraw = s.skipDraw;
            lastBy = s.lastBy; lastMv = s.lastMv; capThis = s.capThis; capBy = s.capBy; lastLost = s.lastLost;
            for (int i = 0; i < 2; i++) { hands.get(i).clear(); hands.get(i).addAll(s.hands.get(i)); }
            decks = s.decks; discards = s.discards;
        }

        // a piece leaves the board (captured or destroyed)
        void lose(Piece t) {
            if (t == null || t.t == 'h') return;
            if (t.id.startsWith("bone")) { removeFxOn(t.id); return; }
            Fx sh = owned("C58", opp(t.c)); boolean reborn = false;
            if (sh != null) {   // Soul Harvest: the fallen rise again for the harvester
                char me = opp(t.c), as = sh.emp && !t.clone ? t.t : 'p';   // empowered, it rises as what it was
                int q = freeOnRow(me, me == 'w' ? 6 : 1);
                if (q < 0 && as != 'p') q = freeOnRow(me, me == 'w' ? 7 : 0);
                if (q >= 0) {
                    Piece r = new Piece("r" + (++clones), as, me); r.moved = true; B[q] = r; reborn = as != 'p';
                    log("Soul Harvest: the fallen " + NAMES.get(t.t).toLowerCase() + (reborn ? " rises for " + cn(me) : " rises as a pawn") + " on " + sqn(q), me);
                }
            }
            capThis[ix(t.c)] = true; removeFxOn(t.id);
            if (!reborn) {   // a piece that changed sides whole is not among the fallen: it can't be raised a second time
                cap.get(ix(t.c)).add(t.t);
                if (!t.clone) lastLost[ix(t.c)] = t.t;
            }
            Fx d = owned("C15", t.c);
            if (d != null && !t.clone && (t.t == 'n' || (d.emp && t.t == 'b'))) {
                int k = drawTo(t.c, 2); log("Knight's Debt: " + cn(t.c) + " draws " + k + " card" + (k == 1 ? "" : "s"), t.c);
            }
        }
        void destroy(int q) { Piece t = B[q]; B[q] = null; lose(t); }

        // a chasm stays only while its Chasm effect lasts
        // a pawn that a rune (a swap, a jump, a push) puts on the far side promotes, as if it had walked there
        void promoteStranded() {
            for (int q = 0; q < 64; q++) {
                Piece x = B[q];
                if (x != null && x.t == 'p' && (q >> 3) == (x.c == 'w' ? 0 : 7)) { x.t = 'q'; log(cn(x.c) + " pawn on " + sqn(q) + " reaches the far side and promotes to queen", x.c); }
            }
        }

        void syncTerrain() {
            for (int q = 0; q < 64; q++) if (B[q] != null && B[q].id.startsWith("bone") && fxOn("C57", B[q].id) == null) B[q] = null;   // the bone wall crumbles
            for (int q = 0; q < 64; q++) if (B[q] != null && B[q].t == 'h') {
                String hid = B[q].id; boolean live = false;
                for (Fx e : fx) if (hid.equals(e.target)) live = true;
                if (!live) B[q] = null;
            }
        }

        // ----- making a move -----
        void doMove(Mv m, boolean keepUndo) {
            Piece p = B[m.from]; char c = p.c; int over = passed(m.from, m.to);
            if (keepUndo) undo = snap();
            cardSnap = null; lastCard = null;
            int cq = m.ep >= 0 ? m.ep : m.to; Piece taken = B[cq];
            B[cq] = null; B[m.from] = null; B[m.to] = p;
            if (m.castle != 0) {
                int r = m.from >> 3, rf = m.castle == 'k' ? 7 : 0, rt = m.castle == 'k' ? 5 : 3;
                Piece rk = B[at(r, rf)]; B[at(r, rt)] = rk; B[at(r, rf)] = null; rk.moved = true;
            }
            char was = p.t; p.moved = true; if (m.promo) p.t = m.into;
            ep = null;
            if (was == 'p' && !m.promo && Math.abs((m.to >> 3) - (m.from >> 3)) == 2 && (m.to & 7) == (m.from & 7)) ep = new int[]{(m.from + m.to) / 2, m.to};
            String msg = m.castle != 0 ? cn(c) + " castles " + (m.castle == 'k' ? "kingside" : "queenside")
                    : cn(c) + " " + NAMES.get(was) + (p.clone ? " (clone)" : "") + " " + sqn(m.from) + ARROW + sqn(m.to);
            if (taken != null) msg += ", takes " + NAMES.get(taken.t) + (taken.clone ? " (clone)" : "");
            if (m.promo) msg += ", promotes to " + NAMES.get(m.into);
            log(msg, c);
            if (taken != null) {
                lose(taken);
                if (B[m.to] == p && p.t != 'k') capBy[ix(taken.c)] += p.id.replace(",", "") + ",";
                Fx cb = owned("C27", c);
                if (cb != null) for (int[] o : KO) {
                    int a = at((cq >> 3) + o[0], (cq & 7) + o[1]);
                    if (a >= 0 && B[a] != null && B[a].c == opp(c) && B[a].t == 'p' && !immune(B[a])) {
                        destroy(a); log("Chain Blast destroys the pawn on " + sqn(a), c);
                        if (!cb.emp) break;
                    }
                }
                Fx ti = owned("C41", c);
                if (ti != null) { int k = drawTo(c, ti.emp ? 2 : 1); log("Tithe: " + cn(c) + " draws " + k + " card" + (k == 1 ? "" : "s"), c); }
            }
            if (p.clone && B[m.to] == p) {
                p.lives--;
                if (p.lives <= 0) { B[m.to] = null; removeFxOn(p.id); log("The shadow clone fades after moving", c); }
            }
            lastBy[ix(c)] = new Last(m.from, m.to, p.id, ply, over); lastMv = new int[]{m.from, m.to};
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
        // pieces standing between two squares of one straight line (none for any other shape)
        int passed(int a, int b) {
            int dr = (b >> 3) - (a >> 3), df = (b & 7) - (a & 7), n = Math.max(Math.abs(dr), Math.abs(df)), k = 0;
            if (dr != 0 && df != 0 && Math.abs(dr) != Math.abs(df)) return 0;
            for (int i = 1; i < n; i++) if (B[at((a >> 3) + i * Integer.signum(dr), (a & 7) + i * Integer.signum(df))] != null) k++;
            return k;
        }
        // Mirror Move: the piece on q copies the opponent's move, mirrored. Empowered, it copies it exactly, whatever rune made that move possible
        Mv mirrorMove(char me, int q, boolean exact) {
            Last lb = lastBy[ix(opp(me))];
            Mv m = vecMove(me, q, lb, -1);
            Piece p = B[q];
            if (exact && m == null && lb != null && lb.ply == ply && p != null && p.t != 'k' && !p.id.startsWith("bone") && !anchored(me) && !has("C32", p.id) && !(p.t == 'p' && frozen(me))) {
                int dr = (lb.from >> 3) - (lb.to >> 3), df = (lb.to & 7) - (lb.from & 7), d = at((q >> 3) + dr, (q & 7) + df);
                if (d >= 0 && passed(q, d) <= lb.over && !(p.t == 'p' && df == 0 && Math.abs(dr) <= 2 && B[d] != null)) {
                    List<Mv> one = new ArrayList<>(); add(one, q, d, p, true);
                    if (!one.isEmpty() && !leavesCheck(one.get(0), me)) m = one.get(0);
                }
            }
            if (m == null) return null;
            Piece[] n = B.clone(); n[m.to] = n[m.from]; n[m.from] = null; if (m.ep >= 0) n[m.ep] = null;
            return checkOn(n, opp(me)) ? null : m;   // a reaction may not leave the opponent in check on their own turn
        }
        Mv echoMove(char me) {
            Last lb = lastBy[ix(me)]; if (lb == null) return null;
            int q = sqOf(lb.id);
            return q < 0 ? null : vecMove(me, q, lb, 1);
        }

        // ----- runes -----
        boolean own(char me, int q) { return B[q] != null && B[q].c == me; }
        boolean foe(char me, int q) { return B[q] != null && B[q].c == opp(me); }
        boolean typ(int q, String ts) { return B[q] != null && ts.indexOf(B[q].t) >= 0; }
        String pieceAt(int q) { return NAMES.get(B[q].t) + " on " + sqn(q); }
        boolean swapSafe(char me, int a, int b) { Piece[] n = B.clone(); Piece t = n[a]; n[a] = n[b]; n[b] = t; return !attackedNow(n, kingSq(n, me), opp(me)); }
        // squares of the enemy pieces that captured one of me's pieces this turn and are still on the board, in capture order
        List<Integer> capturers(char me) {
            List<Integer> out = new ArrayList<>();
            for (String t : capBy[ix(me)].split(",")) { 
                if (t.isEmpty()) continue;
                for (int q = 0; q < 64; q++) if (B[q] != null && t.equals(B[q].id) && B[q].c == opp(me) && B[q].t != 'k' && !out.contains(q)) out.add(q);
            }
            return out;
        }
        // what Sacrificial Shield destroys: the latest capturer (every capturer when empowered), never exposing the enemy king
        List<Integer> shieldTargets(char me, boolean all) {
            List<Integer> cs = capturers(me), out = new ArrayList<>(); Piece[] n = B.clone();
            for (int i = cs.size() - 1; i >= 0; i--) {
                int q = cs.get(i); if (immune(B[q])) continue;
                Piece keep = n[q]; n[q] = null;
                if (checkOn(n, opp(me))) { n[q] = keep; continue; }
                out.add(q); if (!all) break;
            }
            return out;
        }
        boolean safeRemove(char me, int q) { Piece[] n = B.clone(); n[q] = null; return !checkOn(n, me); }
        boolean anyFxOn(String id) { for (Fx e : fx) if (id.equals(e.target)) return true; return false; }

        // resonance: a rune is empowered when your last rune, cast since your previous turn began, was of the same school
        boolean resonant(char me, String id) {
            String s = CARDS.get(id).school(), a = attune[ix(me)];
            if ("all".equals(a)) return true;   // the Dark King: every school at once
            if (a != null) { if (s.equals(a)) return true; if (s.equals(OPPOSITE.get(a))) return false; }   // Attunement
            return s.equals(runeSchool[ix(me)]) && runePly[ix(me)] >= ply - 2;
        }
        String resonantSchool(char me) { return runePly[ix(me)] >= ply - 2 ? runeSchool[ix(me)] : null; }
        void castRune(char me, String id) { runeSchool[ix(me)] = CARDS.get(id).school(); runePly[ix(me)] = ply; }

        int resRow(char me) { char lt = lastLost[ix(me)]; return me == 'w' ? (lt == 'p' ? 6 : 7) : (lt == 'p' ? 1 : 0); }
        static boolean central(int q, boolean wide) {
            int r = q >> 3, f = q & 7;
            return wide ? r >= 2 && r <= 5 && f >= 2 && f <= 5 : r >= 3 && r <= 4 && f >= 3 && f <= 4;
        }
        int sunderTarget(char me, boolean e) {
            Last lb = lastBy[ix(opp(me))];
            if (lb == null || lb.ply != ply - 1) return -1;
            Piece p = B[lb.to];
            if (p == null || !p.id.equals(lb.id) || p.c != opp(me)) return -1;
            if (!(p.t == 'p' || p.t == 'n' || (e && p.t == 'b'))) return -1;
            return immune(p) ? -1 : lb.to;
        }
        // the first empty square of a row, from the centre out
        int freeOnRow(char me, int row) { for (int f : new int[]{3, 4, 2, 5, 1, 6, 0, 7}) if (B[row * 8 + f] == null) return row * 8 + f; return -1; }
        // where a piece of the opponent's could go under someone else's control: its own moves, no captures, no castling or promotion
        List<Integer> puppetDests(int q) {
            List<Mv> ms = new ArrayList<>(); Piece p = B[q]; if (p == null) return new ArrayList<>();
            pieceMoves(q, p, false, ms);
            List<Integer> out = new ArrayList<>();
            for (Mv m : ms) if (m.from == q && B[m.to] == null && m.castle == 0 && m.ep < 0 && !m.promo && !out.contains(m.to)) out.add(m.to);
            return out;
        }
        // what an empowered Puppet can be made to capture: your pieces, or its own side's (then both are gone); never a king
        List<Integer> puppetHits(int q) {
            List<Integer> out = new ArrayList<>(); Piece p = B[q]; if (p == null) return out;
            for (int x = 0; x < 64; x++) {
                Piece v = B[x]; if (x == q || v == null || v.t == 'k' || immune(v)) continue;
                if (v.c == p.c) { B[x] = v.copy(); B[x].c = opp(p.c); }   // for a moment its friend looks like an enemy
                List<Mv> ms = new ArrayList<>(); pieceMoves(q, p, false, ms); B[x] = v;
                for (Mv m : ms) if (m.to == x && m.castle == 0 && (v.c == p.c || !m.promo)) { out.add(x); break; }
            }
            return out;
        }
        List<Integer> puppetAll(int q, boolean e) { List<Integer> out = puppetDests(q); if (e) out.addAll(puppetHits(q)); return out; }
        // how many squares touch q: 8 in the open, 5 on the edge, 3 in a corner (the edge of the board holds a piece in, like a wall)
        static int around(int q) { int r = q >> 3, f = q & 7; boolean er = r == 0 || r == 7, ef = f == 0 || f == 7; return er && ef ? 3 : er || ef ? 5 : 8; }
        int nextTo(char me, int q) { int n = 0; for (int x = 0; x < 64; x++) if (own(me, x) && dist(x, q) == 1) n++; return n; }
        List<Character> fallen(char c) { return cap.get(ix(c)); }
        boolean anyFallenPawn() { return fallen('w').contains('p') || fallen('b').contains('p'); }
        char strongestLost(char c) { char best = 0; for (char t : fallen(c)) if (best == 0 || worth(t) > worth(best)) best = t; return best; }
        // Grave Robber: normally the last piece they lost. Empowered, any fallen piece the caster names (robPick); if none is named, the strongest that can stand on q
        int lookFrom = 99;   // bots only: how deep in a search the runes on the board now can still be counted on
        char robPick = 0;
        static int robRow(char me, char t) { return me == 'w' ? (t == 'p' ? 6 : 7) : (t == 'p' ? 1 : 0); }
        char robbed(char me, boolean e, int q) {
            if (!e) return lastLost[ix(opp(me))];
            char best = 0;
            for (char t : fallen(opp(me))) if ((robPick == 0 || t == robPick) && (q < 0 || (q >> 3) == robRow(me, t)) && (best == 0 || worth(t) > worth(best))) best = t;
            return best;
        }
        // the choices to show: each kind of fallen piece, and where it could rise
        List<Object> robChoices(char me) {
            List<Object> out = new ArrayList<>(); Set<Character> seen = new HashSet<>();
            for (char t : new char[]{'q', 'r', 'b', 'n', 'p'}) if (fallen(opp(me)).contains(t) && seen.add(t)) { robPick = t; List<Integer> c = cands("C60", 0, me, listOf()); robPick = 0; if (!c.isEmpty()) out.add(om("t", cs(t), "cands", c)); }
            return out;
        }
        boolean checking(char me, int q) { if (B[q] == null || !inCheck(me)) return false; Piece[] n = B.clone(); n[q] = null; return !attackedNow(n, kingSq(n, me), opp(me)); }
        boolean revealable(char me, boolean e) {
            for (int q = 0; q < 64; q++) if (B[q] != null && B[q].clone && B[q].c == opp(me)) return true;
            for (Fx f : fx) if (f.owner == opp(me)) { String s = CARDS.get(f.card).school(); if (s.equals("tr") || (e && s.equals("sp"))) return true; }
            return false;
        }

        boolean targetOk(String id, int step, char me, int q, List<Integer> pk) {
            boolean e = resonant(me, id);
            switch (id) {
                case "C01": return own(me, q) && helps("C01", q, me);
                case "C03": return own(me, q) && helps("C03", q, me);
                case "C06": return own(me, q) && typ(q, "p") && helps("C06", q, me);
                case "C20": return own(me, q) && typ(q, "p");
                case "C07": return own(me, q) && typ(q, "brq") && helps("C07", q, me);
                case "C09": return own(me, q) && mirrorMove(me, q, resonant(me, id)) != null;
                case "C11": return own(me, q) && !typ(q, "k");
                case "C12": return own(me, q) && (step == 0 || (q != pk.get(0) && (e || swapSafe(me, pk.get(0), q))));   // empowered, your move follows: it may pass through check if that move gets out
                case "C17": {
                    if (step == 0) return own(me, q) && !typ(q, "k");
                    int a = pk.get(0);
                    return B[q] == null && dist(q, a) == 1 && !(B[a].t == 'p' && ((q >> 3) == 0 || (q >> 3) == 7));
                }
                case "C19": {
                    if (!foe(me, q) || B[q].t == 'k' || immune(B[q])) return false;
                    Piece[] n = B.clone(); n[q] = null;
                    return !checkOn(n, opp(me));   // may not expose the opponent's king during their turn
                }
                case "C21": {
                    int range = e ? 2 : 1;
                    if (step == 0) {
                        if (!own(me, q) || !typ(q, "p")) return false;
                        for (int x = 0; x < 64; x++) if (foe(me, x) && typ(x, "nbrq") && dist(x, q) <= range) return true;
                        return false;
                    }
                    return foe(me, q) && typ(q, "nbrq") && dist(q, pk.get(0)) <= range;
                }
                case "C22": return foe(me, q) && typ(q, e ? "nbr" : "nb") && (q >> 3) != (me == 'w' ? 7 : 0) && !immune(B[q]);   // not on your back rank, where the new pawn would promote at once
                case "C23": return B[q] == null;
                case "C24": return B[q] == null && lastLost[ix(me)] != 0 && (q >> 3) == resRow(me);
                case "C25": return foe(me, q) && typ(q, "p") && central(q, e) && !immune(B[q]);
                case "C28": return B[q] != null && B[q].t == 'p' && (!e || B[q].c == opp(me));
                case "C29": return own(me, q);
                case "C32": return foe(me, q) && !typ(q, "k");
                case "C44": return B[q] != null && (B[q].clone || anyFxOn(B[q].id)) || sanctuaryAt(q);
                case "C46": case "C50": return own(me, q) && typ(q, "p") && safeRemove(me, q);
                case "C51":
                    if (step == 0) return foe(me, q) && typ(q, "pn") && !immune(B[q]) && nextTo(me, q) > 0 && !puppetDests(q).isEmpty();
                    return puppetDests(pk.get(0)).contains(q);
                case "C53":
                    if (step == 0) return foe(me, q) && !typ(q, "k") && !immune(B[q]) && !puppetAll(q, e).isEmpty();
                    return puppetAll(pk.get(0), e).contains(q);
                case "C52": return foe(me, q) && !immune(B[q]) && (typ(q, "pnb") ? nextTo(me, q) >= 2 : typ(q, "rq") && nextTo(me, q) * (e ? 2 : 1) >= around(q));
                case "C54": {
                    if (!foe(me, q) || typ(q, "k") || immune(B[q])) return false;
                    if (step == 0) { for (int x = 0; x < 64; x++) if (x != q && targetOk(id, 1, me, x, listOf(q))) return true; return false; }
                    int a = pk.get(0);
                    if (q == a || dist(q, a) > (e ? 2 : 1)) return false;
                    // a pawn may not be swapped onto the first or last rank
                    if (B[a].t == 'p' && ((q >> 3) == 0 || (q >> 3) == 7)) return false;
                    if (B[q].t == 'p' && ((a >> 3) == 0 || (a >> 3) == 7)) return false;
                    return true;
                }
                case "C55": {
                    if (!foe(me, q) || typ(q, "k") || immune(B[q])) return false;
                    int k = -1; for (int x = 0; x < 64; x++) if (B[x] != null && B[x].c == me && B[x].t == 'k') k = x;
                    return (k >= 0 && dist(q, k) == 1) || (e && checking(me, q));
                }
                case "C56": return B[q] == null && (q >> 3) == (me == 'w' ? 6 : 1);
                case "C57": {
                    if (B[q] != null || (q >> 3) == 0 || (q >> 3) == 7) return false;
                    if (e) return true;
                    int r = q >> 3; return me == 'w' ? r >= 4 : r <= 3;
                }
                case "C60": { char t = robbed(me, e, e ? q : -1); return B[q] == null && t != 0 && (q >> 3) == robRow(me, t); }
                case "C47":
                    if (step == 0) return own(me, q) && typ(q, "nb") && safeRemove(me, q);
                    return own(me, q) && typ(q, "p");
                case "C49":
                    if (step == 0) return own(me, q) && !typ(q, "k") && safeRemove(me, q);
                    return foe(me, q) && !typ(q, "k") && !immune(B[q]) && worth(B[q].t) <= worth(B[pk.get(0)].t);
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

        // can c still draw a rune? (only the shared common deck is reshuffled)
        boolean canDraw(char c) { return !deckOf(c).isEmpty() || (!discOf(c).isEmpty() && !puzzle && shared()); }

        // where the piece moved this turn stands now, or -1 (no move yet, or it is gone)
        int justMoved() { Last lb = lastBy[ix(turn)]; int q = lb != null && lb.ply == ply ? sqOf(lb.id) : -1; return q >= 0 && B[q] != null && B[q].c == turn ? q : -1; }
        // what Snare catches: the piece that just moved; empowered, also every enemy piece next to a pawn, knight or bishop of mine
        List<Integer> snared(char me, boolean e) {
            List<Integer> out = new ArrayList<>(); int mv = justMoved();
            for (int q = 0; q < 64; q++) {
                if (!foe(me, q) || B[q].t == 'k' || has("C32", B[q].id)) continue;
                boolean hit = q == mv;
                if (!hit && e) for (int x = 0; x < 64 && !hit; x++) hit = own(me, x) && typ(x, "pnb") && dist(x, q) == 1;
                if (hit) out.add(q);
            }
            return out;
        }
        static final String ONLY_WAY = "That was the only way out of check, so it can't be rewound";
        // rewinding a move that got out of check: is there another move that gets the king out?
        boolean otherWayOut() {
            if (undo == null || undo.step || lastMv == null) return false;
            Game x = copy(); x.takeMoveBack();
            List<Mv> ms = x.gen(turn, true); ms.removeIf(m -> m.from == x.noMove[0] && m.to == x.noMove[1]);
            return !ms.isEmpty();
        }
        // undo the last move; if that leaves its player in check, they must find another move
        boolean takeMoveBack() {
            Snap u = undo; int[] mv = lastMv; boolean again = checkOn(u.board, turn);
            B = u.board; ep = u.ep; cap = u.cap; lastBy = u.lastBy; lastMv = u.lastMv; lastLost = u.lastLost;
            capThis = new boolean[2]; capBy = new String[]{"", ""}; undo = null;
            if (again) { noMove = mv.clone(); phase = "move"; moved = false; bonus = null; bonusLeft = 0; rescueSnap = null; }
            return again;
        }

        String cond(String id, char me) {
            boolean e = resonant(me, id);
            switch (id) {
                case "C39": case "C40": return canDraw(me) ? "" : "Your deck is empty: there is nothing to draw";
                case "C02":
                    if (!moved || undo == null) return "Your opponent has not moved yet";
                    return !checkOn(undo.board, turn) || otherWayOut() ? "" : ONLY_WAY;
                case "C33":
                    if (justMoved() < 0) return "Your opponent has not moved yet";
                    return snared(me, e).isEmpty() ? (B[justMoved()].t == 'k' ? "Kings can't be snared" : "That piece is already rooted") : "";
                case "C16": return moved ? "Play this before your opponent moves" : "";
                case "C04": if (capturers(me).isEmpty()) return "No enemy piece has captured one of yours this turn"; return shieldTargets(me, true).isEmpty() ? "The piece that captured yours can't be destroyed" : "";
                case "C48": return capturers(me).isEmpty() ? "No enemy piece has captured one of yours this turn" : "";
                case "C08": case "C45": return cardSnap != null && lastCard != null ? "" : "Your opponent has no rune to counter right now";
                case "C05": return doubled ? "Only one Double Time per turn" : "";
                case "C09": { Last lb = lastBy[ix(turn)]; return lb != null && lb.ply == ply ? "" : "Your opponent has not moved yet"; }
                case "C13": {
                    if (!e) return echoMove(me) != null ? "" : "Your last move cannot be repeated";
                    Last lb = lastBy[ix(me)]; int q = lb != null && lb.ply == ply ? sqOf(lb.id) : -1;
                    if (q >= 0) for (Mv m : gen(me, true)) if (m.from == q) return "";
                    return "The piece you moved has no other move";
                }
                case "C15": return fxOwnedBy("C15", me) ? "Already in play for you" : "";
                case "C18": {
                    if (!e) return fx.isEmpty() ? "There are no effects to dispel" : "";
                    for (Fx f : fx) if (f.owner == opp(me)) return "";
                    return "Your opponent has no effects to dispel";
                }
                case "C19": return capThis[ix(me)] ? "" : "None of your pieces has been lost this turn";
                case "C24": return lastLost[ix(me)] != 0 ? "" : "You have not lost a piece yet";
                case "C26": return sunderTarget(me, e) >= 0 ? "" : "Your opponent's last move was not by a pawn or knight you can reach";
                case "C31": return fxOwnedBy("C31", me) ? "Your ward is already up" : "";
                case "C35": return deckOf(me).size() + (shared() ? discOf(me).size() : 0) > 0 ? "" : "The deck is empty";
                case "C37": return revealable(me, e) ? "" : "Your opponent has nothing to reveal";
                case "C56": case "C59": return anyFallenPawn() ? "" : "No pawn has fallen yet, on either side";
                case "C60": return robbed(me, e, -1) != 0 ? "" : "Your opponent has not lost a piece yet";
                default: return "";
            }
        }

        String why(char me, String id) {
            CardDef C = CARDS.get(id);
            if (over != null) return "The game is over";
            if (pickCards != null) return "Waiting for a choice";
            boolean active = me == turn;
            if (discarding) return active ? "Choose cards to discard" : "Waiting for your opponent to discard";
            if (C.timing().equals("opp")) {
                if (active) return "Cast on your opponent's turn";
                if (react) return "Reaction already used this turn";
            } else {
                if (!active) return "Cast on your own turn";
                if (winOpen) return "Waiting for your opponent to respond";
                if (card) return castsLeft < 0 ? "No more runes this turn" : "One rune per turn - already cast";
                if (C.moment().equals("after")) { if (!phase.equals("after")) return "Cast after your move"; }
                else if (!phase.equals("before")) return phase.equals("draw") ? "Draw or skip the draw first" : "Cast before your move";
            }
            if (silenced(me)) return "You are silenced: no runes for now";
            if (BOARD_CHANGING.contains(id) && anyFx("C16")) return "Temporal Anchor holds the board";
            String w = cond(id, me);
            if (!w.isEmpty()) return w;
            if (C.prompts().length > 0 && cands(id, 0, me, listOf()).isEmpty()) return "No valid target";
            // in check, an instead-of-move rune must be what gets the king out
            if (!trial && me == turn && C.moment().equals("instead") && !(resonant(me, id) && EMP_KEEPS_MOVE.contains(id))
                    && inCheck(me) && !escapesCheck(me, id)) return "You are in check, and this rune would not get you out";
            return "";
        }

        // put the board back as it was before the opponent's rune, and send the rune to the discard (or to my hand)
        void counterRune(char me, String counterId, boolean take) {
            String lc = lastCard; char by = opp(me);
            restore(cardSnap);
            hands.get(ix(by)).remove(lc);
            hands.get(ix(me)).remove(counterId); discOf(me).add(counterId);
            if (take) hands.get(ix(me)).add(lc); else discOf(by).add(lc);
            // a cancelled Double Time or Overflow gives no extra runes
            castsLeft = castsBefore - 1; nextCasts = nextBefore.clone(); card = castsLeft <= 0; if (lc.equals("C05")) doubled = false; bonus = null; bonusLeft = 0;
            cardSnap = null; lastCard = null;
        }

        Fx put(String card, char me, String until, String target, int left) { Fx f = new Fx(card, me, until, target, left); f.emp = curEmp; fx.add(f); return f; }

        String apply(String id, char me, List<Integer> t) {
            boolean e = curEmp;
            int q0 = t.isEmpty() ? -1 : t.get(0), q1 = t.size() > 1 ? t.get(1) : -1;
            switch (id) {
                case "C01": put(id, me, "turn", B[q0].id, 0); return pieceAt(q0) + (e ? " may move as a knight or normally" : " moves as a knight");
                case "C02": {
                    boolean again = takeMoveBack();
                    if (e) drawTo(me, 1);
                    return "the last move is undone" + (again ? "; " + cn(opp(me)) + " must get out of check another way" : "") + (e ? "; " + cn(me) + " draws a card" : "");
                }
                case "C03": put(id, me, "turn", B[q0].id, 0); return pieceAt(q0) + " is empowered";
                case "C04": {
                    List<Integer> qs = shieldTargets(me, e); List<String> ds = new ArrayList<>();
                    for (int q : qs) { ds.add(pieceAt(q)); destroy(q); }
                    return String.join(", ", ds) + (ds.size() == 1 ? " is" : " are") + " destroyed";
                }
                case "C05": extra = true; doubled = true; castsLeft++; phase = "before"; if (!e) skipDraw[ix(me)] = true; return "a second turn: one more rune and one more move";
                case "C06": put(id, me, e ? "ownerStart" : "turn", B[q0].id, e ? 2 : 0); return "the pawn on " + sqn(q0) + " moves as a queen";
                case "C07": put(id, me, "turn", B[q0].id, 0); return pieceAt(q0) + " can phase";
                case "C08": counterRune(me, id, false); if (e) drawTo(me, 1); return "the opponent's rune is cancelled";
                case "C09": doMove(mirrorMove(me, q0, e), false); return "the move is mirrored";
                case "C10": put(id, me, "oppTurn", null, 1); return cn(opp(me)) + "'s pawns are frozen";
                case "C11": put(id, me, "ownerStart", B[q0].id, e ? 2 : 1); return pieceAt(q0) + " is armoured";
                case "C12": {
                    Piece x = B[q0]; B[q0] = B[q1]; B[q1] = x; B[q0].moved = B[q1].moved = true;
                    ep = null; lastMv = new int[]{q0, q1}; return sqn(q0) + " and " + sqn(q1) + " swap places";
                }
                case "C13":
                    if (!e) { doMove(echoMove(me), true); return "the move echoes"; }
                    bonus = lastBy[ix(me)].id; bonusLeft = 1; bonusFree = true; phase = "move";
                    return pieceAt(sqOf(bonus)) + " may move again";
                case "C14": put(id, me, "turns", null, e ? 6 : 3); return "castling is blocked";
                case "C15": put(id, me, "perm", null, 0); return "the debt is sworn";
                case "C16": put(id, me, "ownerStart", null, 1); if (e) put("C34", me, "ownerStart", null, 1); return "the board is anchored";
                case "C17": {
                    Piece o = B[q0]; Piece c = new Piece("x" + (++clones), o.t, me); c.moved = true; c.clone = true; c.lives = e ? 2 : 1;
                    B[q1] = c; return "a clone appears on " + sqn(q1);
                }
                case "C18": if (e) fx.removeIf(f -> f.owner == opp(me)); else fx.clear(); return e ? cn(opp(me)) + "'s effects fade" : "every effect fades";
                case "C19": { String d = pieceAt(q0); destroy(q0); if (e) drawTo(me, 1); return d + " is destroyed"; }
                case "C20": {
                    B[q0].t = 'q'; lastMv = new int[]{q0, q0};
                    if (e) put("C11", me, "ownerStart", B[q0].id, 1);
                    return "the pawn on " + sqn(q0) + " becomes a queen";
                }
                case "C21": { char nt = B[q1].t; B[q0].t = nt; return "the pawn on " + sqn(q0) + " becomes a " + NAMES.get(nt); }
                case "C22": { String d = pieceAt(q0); B[q0].t = 'p'; B[q0].moved = true; return d + " turns to a pawn"; }
                case "C23": {
                    Piece h = new Piece("hole" + (++holes), 'h', 'x'); B[q0] = h;
                    put(id, me, "turns", h.id, e ? 6 : 3); return "a chasm opens on " + sqn(q0);
                }
                case "C24": {
                    char lt = lastLost[ix(me)]; Piece r = new Piece("r" + (++clones), lt, me); r.moved = true; B[q0] = r;
                    cap.get(ix(me)).remove((Character) lt); lastLost[ix(me)] = 0;
                    return "the " + NAMES.get(lt) + " returns on " + sqn(q0);
                }
                case "C25": { String d = pieceAt(q0); destroy(q0); return d + " is destroyed"; }
                case "C26": { int s = sunderTarget(me, e); String d = pieceAt(s); destroy(s); return d + " is destroyed"; }
                case "C27": put(id, me, "turn", null, 0); return "captures blast nearby pawns";
                case "C28": {
                    int f = q0 & 7, n = 0;
                    for (int r = 0; r < 8; r++) { int s = r * 8 + f; if (B[s] != null && B[s].t == 'p' && (!e || B[s].c == opp(me)) && !immune(B[s])) { destroy(s); n++; } }
                    return n + " pawn" + (n == 1 ? "" : "s") + " burn on the " + "abcdefgh".charAt(f) + "-file";
                }
                case "C29": { Fx f = put(id, me, "ownerStart", null, e ? 2 : 1); f.sq = q0; return "a sanctuary around " + sqn(q0); }
                case "C30": put(id, me, "ownerStart", null, 1); return "the king's guard stands";
                case "C31": put(id, me, "use", null, e ? 2 : 1); return "a ward is raised";
                case "C32": put(id, me, "oppTurn", B[q0].id, e ? 2 : 1); return pieceAt(q0) + " is rooted";
                case "C33": {
                    List<String> ds = new ArrayList<>();
                    for (int q : snared(me, e)) { put("C32", me, "oppTurn", B[q].id, 2); ds.add(pieceAt(q)); }
                    return String.join(", ", ds) + (ds.size() == 1 ? " is" : " are") + " rooted";
                }
                case "C34": put(id, me, "ownerStart", null, e ? 2 : 1); return cn(opp(me)) + " is silenced";
                case "C35": {
                    pickCards = new ArrayList<>();
                    for (int i = 0; i < 3; i++) { String x = pull(me); if (x != null) pickCards.add(x); }
                    pickCount = Math.min(e ? 2 : 1, pickCards.size()); pickBy = me; pickKept = 0;
                    if (pickCards.isEmpty()) pickCards = null;
                    return cn(me) + " looks at the top of the deck";
                }
                case "C36":
                    put(id, me, "ownerStart", null, 1);
                    if (e && !hands.get(ix(opp(me))).isEmpty()) { pickCards = new ArrayList<>(hands.get(ix(opp(me)))); pickCount = 1; pickBy = me; pickKept = 0; pickToss = true; }
                    return cn(opp(me)) + "'s hand is revealed";
                case "C37": {
                    int n = 0;
                    for (int q = 0; q < 64; q++) if (B[q] != null && B[q].clone && B[q].c == opp(me)) { removeFxOn(B[q].id); B[q] = null; n++; }
                    fx.removeIf(f -> { if (f.owner != opp(me)) return false; String s = CARDS.get(f.card).school(); return s.equals("tr") || (e && s.equals("sp")); });
                    return n > 0 ? n + " clone" + (n == 1 ? "" : "s") + " vanish" + (n == 1 ? "es" : "") : "hidden effects end";
                }
                case "C38": put(id, me, "turn", null, 0); if (e) put("C36", me, "turn", null, 0); return "protections are pierced";
                case "C39": { int k = drawTo(me, e ? 3 : 2); return cn(me) + " draws " + k; }
                case "C40": {
                    List<String> h = hands.get(ix(me)); int n = h.size();
                    discOf(me).addAll(h); h.clear();
                    int k = drawTo(me, n + (e ? 2 : 1)); return cn(me) + " discards " + n + " and draws " + k;
                }
                case "C41": put(id, me, "turn", null, 0); return "captures pay a tithe";
                case "C42": {
                    if (e) { castsLeft += 2; card = false; return cn(me) + " may cast two more runes this turn"; }
                    nextCasts[ix(me)]++; return cn(me) + " may cast two runes next turn";
                }
                case "C51": case "C53": {
                    Piece p = B[q0], v = B[q1]; String d = pieceAt(q0);
                    if (v != null) {
                        String w = pieceAt(q1); boolean own = v.c == p.c; destroy(q1);
                        if (own) { destroy(q0); return d + " is made to strike " + w + ", and both are gone"; }
                        B[q1] = p; B[q0] = null; p.moved = true; return d + " is made to take " + w;
                    }
                    B[q1] = p; B[q0] = null; p.moved = true;
                    return d + " is moved to " + sqn(q1);
                }
                case "C52": case "C55": {
                    Piece p = B[q0]; String d = pieceAt(q0); removeFxOn(p.id); p.c = me; if (p.t == 'p') p.moved = true;
                    return d + " joins " + cn(me);
                }
                case "C54": { Piece a = B[q0]; B[q0] = B[q1]; B[q1] = a; return "the pieces on " + sqn(q0) + " and " + sqn(q1) + " swap places"; }
                case "C56": {
                    if (!fallen(me).remove((Character) 'p')) fallen(opp(me)).remove((Character) 'p');
                    Piece r = new Piece("r" + (++clones), 'p', me); r.moved = true; B[q0] = r; return "a fallen pawn rises on " + sqn(q0);
                }
                case "C57": {
                    Piece w = new Piece("bone" + (++clones), 'p', me); w.moved = true; B[q0] = w;
                    put(id, me, "turns", w.id, e ? 5 : 3); return "a wall of bone rises on " + sqn(q0);
                }
                case "C58": put(id, me, "turn", null, 0); return "the fallen will rise for " + cn(me);
                case "C59": {
                    int n = 0, want = e ? 4 : 3, row = me == 'w' ? 6 : 1;
                    while (n < want) {
                        int q = freeOnRow(me, row); if (q < 0) break;
                        if (!fallen(me).remove((Character) 'p') && !fallen(opp(me)).remove((Character) 'p')) break;
                        Piece r = new Piece("r" + (++clones), 'p', me); r.moved = true; B[q] = r; n++;
                    }
                    return n + " fallen pawn" + (n == 1 ? " rises" : "s rise");
                }
                case "C60": {
                    char rt = robbed(me, e, e ? q0 : -1); fallen(opp(me)).remove((Character) rt); if (lastLost[ix(opp(me))] == rt) lastLost[ix(opp(me))] = 0;
                    Piece r = new Piece("r" + (++clones), rt, me); r.moved = true; B[q0] = r;
                    return "the fallen " + NAMES.get(rt).toLowerCase() + " rises for " + cn(me) + " on " + sqn(q0);
                }
                case "C43": put(id, me, "oppTurn", null, 1); return e ? cn(opp(me)) + " cannot cast runes" : "no one may cast runes";
                case "C44": {
                    Piece p = B[q0]; String d = p == null ? sqn(q0) : pieceAt(q0);
                    if (p != null) { removeFxOn(p.id); if (p.clone) B[q0] = null; }
                    fx.removeIf(f -> f.card.equals("C29") && dist(q0, f.sq) <= 1);
                    if (e) fx.removeIf(f -> f.owner == opp(me));
                    return d + " is unravelled";
                }
                case "C45": counterRune(me, id, true); if (e) drawTo(me, 1); return "the opponent's rune is absorbed";
                case "C46": { destroy(q0); int k = drawTo(me, e ? 3 : 2); return "a pawn is given up; " + cn(me) + " draws " + k; }
                case "C47": { String d = pieceAt(q0); destroy(q0); B[q1].t = 'q'; lastMv = new int[]{q1, q1}; return d + " is given up; the pawn on " + sqn(q1) + " becomes a queen"; }
                case "C48": {
                    List<String> ds = new ArrayList<>();
                    for (int q : capturers(me)) { fx.add(new Fx("C32", me, "oppTurn", B[q].id, e ? 3 : 2)); ds.add(pieceAt(q)); }
                    return String.join(", ", ds) + (ds.size() == 1 ? " is" : " are") + " rooted";
                }
                case "C49": { String a = pieceAt(q0), b = pieceAt(q1); destroy(q0); destroy(q1); return a + " is given up; " + b + " is destroyed"; }
                case "C50": { destroy(q0); extra = true; phase = "move"; if (e) drawTo(me, 1); return "a pawn is given up for an extra move"; }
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
            } else {
                // against the bot, say why Rewind stayed silent
                if (puzzle && over == null && !react && moved && turn == 'b' && then.equals("end") && hands.get(0).contains("C02") && why('w', "C02").equals(ONLY_WAY)) log("Rewind can't be cast: that was Black's only way out of check", ' ');
                if (then.equals("end")) finishEnd();
            }
        }
        void closeWindow() { winOpen = false; if ("end".equals(winThen)) finishEnd(); }

        void enterBefore() {
            phase = "before";
            mateCheck();
            if (over == null) openWindow("before " + cn(turn) + " moves", "continue");
        }

        // Checkmate: in check, no legal move, and no rune left that could get the king out this turn.
        // the rune that was meant to save the king was cancelled (or can't be cast any more):
        // the move is taken back, runes spent stay spent, and the player must now move out of check
        boolean takeBack() {
            char c = turn;
            if (rescueSnap == null || over != null || !phase.equals("after") || !inCheck(c) || rescueCard(c) != null) return false;
            List<List<String>> h = listOf(new ArrayList<>(hands.get(0)), new ArrayList<>(hands.get(1)));
            List<List<String>> d = decks, ds = discards;
            restore(rescueSnap);
            for (int i = 0; i < 2; i++) { hands.get(i).clear(); hands.get(i).addAll(h.get(i)); }
            decks = d; discards = ds;
            rescueSnap = null; moved = false; bonus = null; bonusLeft = 0; card = true; phase = "move";
            syncTerrain();
            log(cn(c) + "'s move is taken back: the king must get out of check", ' ');
            mateCheck();
            return true;
        }

        // the moves that get c's king out of a check a rune gave on the opponent's turn (and don't check the opponent back)
        List<Mv> escapeMoves(char c) {
            List<Mv> all = gen(c, true), out = new ArrayList<>();
            for (Mv m : all) {
                Piece[] n = B.clone(); n[m.to] = n[m.from]; n[m.from] = null; if (m.ep >= 0) n[m.ep] = null;
                if (!checkOn(n, opp(c))) out.add(m);
            }
            return out.isEmpty() ? all : out;
        }
        void startEscape(char c, String rune) {
            if (escapeMoves(c).isEmpty()) { over = "Checkmate - " + cn(opp(c)) + " wins"; log(over, ' '); return; }
            escaping = c;
            log(rune + " leaves " + cn(c) + "'s king in check: " + cn(c) + " moves out of check first", c);
        }

        void mateCheck() {
            if (over != null || !(phase.equals("before") || phase.equals("move"))) return;
            char c = turn;
            // no move keeps the king safe once an expiring effect ends: that is checkmate too
            boolean shielded = !inCheck(c) && attackedAfter(B, c, endingNow(c));
            if (!(inCheck(c) || shielded) || !legalNow(c).isEmpty()) return;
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

        // every way of targeting a rune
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

        // a rune the player in check could cast this turn to get out of check (or to make an escape move possible)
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

        // the other draws: too little left to mate, the same position three times, fifty quiet moves each
        String drawn(char c) {
            StringBuilder key = new StringBuilder().append(c), pawns = new StringBuilder();
            int pieces = 0, minors = 0, others = 0;
            for (int q = 0; q < 64; q++) {
                Piece x = B[q];
                if (x == null) { key.append('.'); continue; }
                key.append(x.c == 'x' ? '#' : x.c == 'w' ? Character.toUpperCase(x.t) : x.t);
                if (x.c == 'x') continue;
                pieces++;
                if (x.t == 'p') pawns.append(q).append(',');
                else if (x.t == 'n' || x.t == 'b') minors++;
                else if (x.t != 'k') others++;
            }
            int quiet = hist != null && hist.pieces == pieces && hist.pawns.equals(pawns.toString()) ? hist.quiet + 1 : 0;
            hist = new Hist(key.toString(), pawns.toString(), pieces, quiet, hist);
            if (pawns.length() == 0 && others == 0 && minors <= 1 && !runeAnywhere("C24")) return "Draw - neither side has enough pieces left to checkmate";
            int same = 0;
            for (Hist h = hist; h != null; h = h.prev) { if (h.key.equals(hist.key)) same++; if (h.quiet == 0) break; }
            if (same >= 3) return "Draw - the same position came up three times";
            if (quiet >= 100) return "Draw - fifty moves each without a capture or a pawn move";
            return null;
        }
        boolean runeAnywhere(String id) {
            for (int i = 0; i < 2; i++) if (hands.get(i).contains(id) || decks.get(i).contains(id) || discards.get(i).contains(id)) return true;
            return false;
        }

        void begin() {
            char c = turn;
            fx.removeIf(e -> { if (e.until.equals("ownerStart") && e.owner == c) { e.left--; return e.left <= 0; } return false; });
            syncTerrain();
            if (puzzle && c == 'w') { pzTurns++; began = new String[64]; for (int q = 0; q < 64; q++) if (B[q] != null) began[q] = B[q].id; }
            castsLeft = 1 + nextCasts[ix(c)]; nextCasts[ix(c)] = 0;
            noMove = null; card = react = extra = moved = doubled = bonusFree = false; bonus = null; bonusLeft = 0; capThis = new boolean[2]; capBy = new String[]{"", ""}; undo = null; cardSnap = null; rescueSnap = null; lastCard = null; phase = "draw";
            boolean check = inCheck(c);
            if (!check && gen(c, false).isEmpty()) { over = "Stalemate - the game is drawn"; log(over, ' '); return; }
            String draw = drawn(c);
            if (draw != null) { over = draw; log(over, ' '); return; }
            if (check) log(cn(c) + " is in check", c);
            if (skipDraw[ix(c)]) { skipDraw[ix(c)] = false; log(cn(c) + " skips this draw (Double Time)", c); enterBefore(); }
            // a personal deck that has run out: nothing to draw, straight on with the turn
            else if (!shared() && !puzzle && deckOf(c).isEmpty()) enterBefore();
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
                if (e.until.equals("oppTurn") && e.owner != c) { e.left--; return e.left <= 0; }
                if (e.until.equals("turns")) { e.left--; return e.left <= 0; }
                return false;
            });
            syncTerrain();
            log(cn(c) + " ends the turn", c);
            turn = opp(c); ply++; begin();
        }

        boolean trial = false;   // a copy used to test a rune before it is really cast

        void playCard(char me, String id, List<Integer> t, boolean active) {
            CardDef C = CARDS.get(id);
            Snap before = active ? snap() : null;
            if (active) { castsBefore = castsLeft; nextBefore = nextCasts.clone(); }
            curEmp = resonant(me, id);
            hands.get(ix(me)).remove(id); discOf(me).add(id);
            long n0 = logSeq;
            String d = apply(id, me, t);
            int at = (int) Math.min(logSeq - n0, log.size());
            logSeq++;
            log.add(at, new String[]{cn(me) + " casts " + C.name() + (curEmp ? " (empowered)" : "") + (d.isEmpty() ? "" : " - " + d), cs(me), runeText(C, curEmp)});
            boolean emp = curEmp; curEmp = false;
            castRune(me, id);
            syncTerrain();
            if (active) {
                if (!id.equals("C08") && !id.equals("C45")) { cardSnap = before; lastCard = id; }
                castsLeft--; card = castsLeft <= 0;
                if (C.moment().equals("instead") && !(emp && EMP_KEEPS_MOVE.contains(id))) phase = "after";
                if (pickCards != null && (sim || trial)) autoPick();
                if (pickCards != null) { pickResume = true; return; }
                afterActiveCard(me);
            } else {
                react = true;
                if (noMove != null) winOpen = false;   // Rewind: the turn goes on, with another move to find
                else if (winOpen) closeWindow();
                takeBack();
                mateCheck();
            }
        }
        void afterActiveCard(char me) { mateCheck(); if (over == null) openWindow("after " + cn(me) + "'s rune", "continue"); }

        int pickKept = 0;
        void takePick(String id) {
            if (pickToss) {
                char by = pickBy, op = opp(by); hands.get(ix(op)).remove(id); discOf(op).add(id);
                log(cn(by) + " throws away " + cn(op) + "'s " + CARDS.get(id).name(), by);
                pickToss = false; pickCards = null; pickBy = ' '; pickCount = 0;
                if (pickResume) { pickResume = false; afterActiveCard(by); }
                return;
            }
            pickKept++; pickCards.remove(id); hands.get(ix(pickBy)).add(id); pickCount--; if (pickCount <= 0 || pickCards.isEmpty()) finishPick(); }
        void finishPick() {
            for (String x : pickCards) deckOf(pickBy).add(0, x);
            log(cn(pickBy) + " keeps " + pickKept + " rune" + (pickKept == 1 ? "" : "s") + " and puts " + pickCards.size() + " at the bottom of the deck", pickBy);
            char by = pickBy; pickCards = null; pickBy = ' '; pickCount = 0;
            if (pickResume) { pickResume = false; afterActiveCard(by); }
        }
        void autoPick() {
            while (pickCards != null) {
                String best = pickCards.get(0);
                for (String x : pickCards) if (Bot.hold(x) > Bot.hold(best)) best = x;
                takePick(best);
            }
        }

        static int num(Map<String, String> p, String k) { return Integer.parseInt(p.getOrDefault(k, "-1")); }

        String act(char me, String type, Map<String, String> p) {
            String k = type.equals("card") ? p.getOrDefault("piece", "") : ""; robPick = k.isEmpty() ? 0 : k.charAt(0);   // Grave Robber's choice lasts for this one cast
            String r = act0(me, type, p); robPick = 0; syncTerrain(); promoteStranded(); return r;
        }

        String act0(char me, String type, Map<String, String> p) {
            if (over != null) return "The game is over - start a new game";
            if (pickCards != null) {
                if (!type.equals("pick")) return "Waiting for " + cn(pickBy) + " to choose";
                if (me != pickBy) return "Nothing to choose";
                String id = p.getOrDefault("card", "");
                if (!pickCards.contains(id)) return "Not one of the choices";
                takePick(id);
                return null;
            }
            if (escaping != 0 && !winOpen) {
                if (me != escaping) return "Waiting for " + cn(escaping) + " to move out of check";
                if (!type.equals("move")) return "Your king is in check: move out of it first";
                int from = num(p, "from"), to = num(p, "to");
                for (Mv m : escapeMoves(me)) if (m.from == from && m.to == to) {
                    if (m.promo) { String pr = p.getOrDefault("promo", "q"); m.into = pr.length() == 1 && "qrbn".contains(pr) ? pr.charAt(0) : 'q'; }
                    escaping = 0;
                    doMove(m, false);
                    mateCheck();   // stepping out of check may leave the other king with no way out
                    return null;
                }
                return "That move does not get your king out of check";
            }
            boolean active = me == turn;
            switch (type) {
                case "letgo":
                    if (!winOpen || active) return "Nothing to respond to";
                    log(cn(me) + " lets it go", me); closeWindow(); return null;
                case "card": {
                    String id = p.getOrDefault("card", "");
                    if (!hands.get(ix(me)).contains(id)) return "That rune is not in your hand";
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
                    // Ward: the next Destruction rune of the opponent has no effect
                    Fx ward = C.school().equals("de") ? owned("C31", opp(me)) : null;
                    if (ward != null) {
                        ward.left--; if (ward.left <= 0) fx.remove(ward);
                        hands.get(ix(me)).remove(id); discOf(me).add(id); castRune(me, id);
                        log(cn(me) + " casts " + C.name() + " - " + cn(opp(me)) + "'s Ward blocks it", me); withText(C);
                        if (active) { castsLeft--; card = castsLeft <= 0; mateCheck(); } else { react = true; if (winOpen) closeWindow(); }   // the rune that would have saved the king is gone
                        return null;
                    }
                    if (!trial) {
                        // try the rune on a copy first, to apply the Checkmate Rule
                        Game x = copy(); x.trial = true;
                        x.playCard(me, id, t, active);
                        if (active && x.inCheck(me) && (x.phase.equals("after") || x.legalNow(me).isEmpty())) return "That would leave your king in check";
                        if (DIRECT.contains(id) && !(x.bonus != null && x.bonusFree) && x.inCheck(opp(me)) && x.legalNow(opp(me)).isEmpty()) {
                            // a rune may not checkmate by itself: it isn't cast, you keep it, and you are told why
                            // (Blitz Counter and Absorb may: they only take away the rune that was hiding a check your own move gave)
                            return C.name() + " would be checkmate, and only your own move can give checkmate. You keep the rune";
                        }
                    }
                    boolean wasCheck = inCheck(opp(me));
                    playCard(me, id, t, active);
                    // only when the caster still has a move to make this turn: otherwise the opponent's own turn comes next anyway
                    if (active && over == null && escaping == 0 && !wasCheck && inCheck(opp(me)) && (phase.equals("before") || phase.equals("move"))) startEscape(opp(me), C.name());
                    return null;
                }
            }
            if (!active) return "It is not your turn";
            if (winOpen) return "Waiting for " + cn(opp(me)) + " to respond";
            switch (type) {
                case "draw": {
                    if (!phase.equals("draw")) return "You can only draw at the start of your turn";
                    String x = pull(me);
                    if (x != null) {
                        hands.get(ix(me)).add(x); log(cn(me) + " draws a rune", me);
                        if (!shared() && !puzzle && deckOf(me).isEmpty()) log("That was " + cn(me) + "'s last rune: no more draws from now on, the rest is chess", ' ');
                    } else if (!puzzle) log(shared() ? "The deck is empty" : cn(me) + "'s deck is empty: no more runes to draw, the rest is chess", ' ');
                    enterBefore(); return null;
                }
                case "skip":
                    if (!phase.equals("draw")) return "The draw is already over";
                    log(cn(me) + " skips the draw", me); enterBefore(); return null;
                case "move": {
                    if (discarding) return "Discard down to five runes first";
                    if (!phase.equals("before") && !phase.equals("move")) return phase.equals("draw") ? "Draw or skip the draw first" : "You have already moved";
                    int from = num(p, "from"), to = num(p, "to");
                    for (Mv m : legalNow(me)) if (m.from == from && m.to == to) {
                        if (m.promo) { String pr = p.getOrDefault("promo", "q"); if (pr.length() == 1 && "qrbn".contains(pr)) m.into = pr.charAt(0); }
                        boolean wasBonus = bonus != null;
                        if (!wasBonus && leavesCheck(m, me)) rescueSnap = snap();
                        doMove(m, true); moved = true; noMove = null;
                        Piece mp = B[to];
                        if (wasBonus) {
                            bonusLeft--;
                            if (bonusLeft > 0 && mp != null && mp.id.equals(bonus) && !bonusMoves(me).isEmpty()) { phase = "move"; return null; }
                            bonus = null; bonusLeft = 0;
                        } else if (mp != null) {
                            Fx ef = fxOn("C03", mp.id);
                            if (ef != null) {
                                fx.remove(ef); bonus = mp.id; bonusLeft = ef.emp ? 2 : 1; bonusFree = false;
                                if (!bonusMoves(me).isEmpty()) { phase = "move"; return null; }
                                bonus = null; bonusLeft = 0;
                            }
                        }
                        phase = "after"; extra = false; return null;
                    }
                    return "That move is not allowed";
                }
                case "skipbonus":
                    if (bonus == null) return "There is no extra step to skip";
                    if (inCheck(me)) return "Your king is in check: take the extra step to get out of it";
                    log(cn(me) + (bonusFree ? " skips the second move" : " skips the Empower step"), me); bonus = null; bonusLeft = 0; phase = "after"; extra = false; return null;
                case "pass":
                    if (bonus != null) { if (inCheck(me)) return "Your king is in check: take the extra step to get out of it"; bonus = null; bonusLeft = 0; phase = "after"; extra = false; return null; }
                    if ((!phase.equals("before") && !phase.equals("move")) || !gen(me, true).isEmpty() && !mayStay(me)) return "You have a legal move";
                    if (inCheck(me)) return "You are in check: get out of it with a move or a rune";
                    log(cn(me) + (anchored(me) ? " is anchored, and stays put" : " has no legal move and passes"), me); phase = "after"; extra = false; return null;
                case "end":
                    if (!phase.equals("after")) return "Make your move first";
                    if (inCheck(me)) {
                        Map<String, String> r = rescueCard(me);
                        if (r != null) return "Your king is in check: cast " + CARDS.get(r.get("card")).name() + " to save it";
                        if (takeBack()) return null;
                        over = "Checkmate - " + cn(opp(me)) + " wins (the king was left in check)"; log(over, ' ');
                        return null;
                    }
                    if (discarding) return "Discard down to five runes first";
                    requestEnd(); return null;
                case "discard": {
                    if (!discarding) return "No need to discard";
                    String id = p.getOrDefault("card", "");
                    if (!hands.get(ix(me)).remove(id)) return "That rune is not in your hand";
                    discOf(me).add(id); log(cn(me) + " discards " + CARDS.get(id).name(), me);
                    if (hands.get(ix(me)).size() <= 5) { discarding = false; openWindow("before " + cn(me) + "'s turn ends", "end"); }
                    return null;
                }
                default: return "Unknown action";
            }
        }

        // ----- what a player is allowed to see -----
        Map<String, Object> cardInfo(String id, char me, boolean playable) {
            CardDef C = CARDS.get(id);
            Map<String, Object> c = new HashMap<>();
            c.put("id", id); c.put("name", C.name()); c.put("text", C.text()); c.put("emp", C.emp()); c.put("timing", C.timing());
            c.put("moment", C.moment()); c.put("dur", C.dur()); c.put("school", C.school()); c.put("rarity", C.rarity());
            c.put("empNow", resonant(me, id));
            if (!playable) return c;
            String w = why(me, id); c.put("why", w);
            List<Object> steps = new ArrayList<>();
            if (w.isEmpty()) for (int i = 0; i < C.prompts().length; i++) {
                Map<String, Object> st = new HashMap<>(); st.put("p", C.prompts()[i]);
                if (i == 0) st.put("cands", cands(id, 0, me, listOf()));
                else { Map<String, Object> by = new HashMap<>(); for (int a : cands(id, 0, me, listOf())) by.put(String.valueOf(a), cands(id, 1, me, listOf(a))); st.put("by", by); }
                steps.add(st);
            }
            c.put("steps", steps);
            if (id.equals("C60") && w.isEmpty() && resonant(me, id)) c.put("picks", robChoices(me));   // empowered Grave Robber: you name the piece
            return c;
        }

        Map<String, Object> view(char me, boolean seated) {
            Map<String, Object> v = new HashMap<>();
            List<Object> board = new ArrayList<>();
            for (int q = 0; q < 64; q++) {
                Piece p = B[q];
                if (p == null) { board.add(null); continue; }
                List<Object> on = new ArrayList<>();
                for (Fx e : fx) if (p.id.equals(e.target) && p.t != 'h') on.add(om("n", CARDS.get(e.card).name(), "s", CARDS.get(e.card).school()));
                board.add(om("t", cs(p.t), "c", cs(p.c), "clone", p.clone, "fx", on));
            }
            v.put("board", board);
            v.put("turn", cs(turn)); v.put("turnNo", (ply + 1) / 2); v.put("phase", phase);
            v.put("over", over); v.put("discarding", discarding); v.put("card", card); v.put("react", react); v.put("moved", moved);
            List<Integer> checks = new ArrayList<>(); for (char c : new char[]{'w', 'b'}) if (inCheck(c)) checks.add(kingSq(B, c));
            v.put("checks", checks);
            v.put("lastMv", lastMv);
            v.put("lost", om("w", cap.get(0), "b", cap.get(1)));
            v.put("deck", deckOf(me).size()); v.put("discard", discOf(me).size()); v.put("shared", shared());
            v.put("attune", om("w", attune[0], "b", attune[1]));
            v.put("handCount", om("w", hands.get(0).size(), "b", hands.get(1).size()));
            v.put("schools", SCHOOLS);
            v.put("resonance", om("w", resonantSchool('w'), "b", resonantSchool('b')));
            List<Object> fxv = new ArrayList<>();
            for (Fx e : fx) {
                String on = "";
                if (e.target != null) { int q = sqOf(e.target); if (q >= 0) on = " on " + NAMES.get(B[q].t) + " " + sqn(q); }
                if (e.sq >= 0) on = " around " + sqn(e.sq);
                String u;
                if (e.until.equals("turn")) u = "this turn";
                else if (e.until.equals("oppTurn")) u = e.left > 1 ? e.left + " opponent turns" : "through the opponent's next turn";
                else if (e.until.equals("ownerStart")) u = "until " + cn(e.owner) + "'s next turn";
                else if (e.until.equals("turns")) u = e.left + " turn" + (e.left > 1 ? "s" : "") + " left";
                else if (e.until.equals("use")) u = e.left + " use" + (e.left > 1 ? "s" : "") + " left";
                else u = "permanent";
                fxv.add(om("id", e.card, "name", CARDS.get(e.card).name(), "s", CARDS.get(e.card).school(), "emp", e.emp, "by", cs(e.owner), "detail", cn(e.owner) + on + " - " + u));
            }
            v.put("fx", fxv);
            List<Object> lg = new ArrayList<>();
            for (String[] l : log) lg.add(l.length > 2 && l[2] != null ? om("t", l[0], "c", l[1], "d", l[2]) : om("t", l[0], "c", l[1]));
            v.put("log", lg);
            if (winOpen) v.put("window", om("why", winWhy, "reactor", cs(opp(turn)), "ms", Math.max(0, winEnds - System.currentTimeMillis())));
            if (pickCards != null) {
                if (seated && pickBy == me) { List<Object> pc = new ArrayList<>(); for (String x : pickCards) pc.add(cardInfo(x, pickToss ? opp(me) : me, false)); v.put("pick", om("cards", pc, "count", pickCount, "toss", pickToss)); }
                else v.put("picking", cs(pickBy));
            }
            boolean escape = seated && escaping == me && over == null && !winOpen;
            boolean myMove = seated && me == turn && escaping == 0 && over == null && !winOpen && !discarding && pickCards == null && (phase.equals("before") || phase.equals("move"));
            List<Object> mv = new ArrayList<>();
            if (myMove) for (Mv m : legalNow(me)) mv.add(new int[]{m.from, m.to});
            if (escape) for (Mv m : escapeMoves(me)) mv.add(new int[]{m.from, m.to});
            v.put("escape", escaping == 0 ? null : cs(escaping));
            v.put("bonusSq", bonus == null ? -1 : sqOf(bonus)); v.put("bonusFree", bonus != null && bonusFree);
            v.put("moves", mv);
            v.put("noMoves", myMove && mv.isEmpty()); v.put("mayStay", myMove && !mv.isEmpty() && mayStay(me));
            if (seated && me == turn && phase.equals("after") && over == null && inCheck(me)) { Map<String, String> r = rescueCard(me); v.put("rescue", r == null ? "" : CARDS.get(r.get("card")).name()); }
            v.put("blocked", !seated ? null : anchored(me) ? "Temporal Anchor holds the board: only your king can move this turn."
                    : frozen(me) ? "Frozen Tide: your pawns cannot move this turn." : null);
            List<Object> hand = new ArrayList<>();
            if (seated) for (String id : hands.get(ix(me))) hand.add(cardInfo(id, me, true));
            v.put("hand", hand);
            if (seated && fxOwnedBy("C36", me)) { List<Object> oh = new ArrayList<>(); for (String id : hands.get(ix(opp(me)))) oh.add(cardInfo(id, opp(me), false)); v.put("oppHand", oh); }
            return v;
        }
    }
}
