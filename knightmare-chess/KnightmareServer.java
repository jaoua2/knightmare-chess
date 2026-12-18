// Knightmare Chess - local network server for your computer.
// No libraries: needs only a Java JDK 11 or newer. Start it with start.bat / start.sh.
// Options:  --port=8080   --react=20 (seconds a player gets to respond)   --selftest (bot matches)

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

public class KnightmareServer {
    public static void main(String[] args) throws Exception {
        int port = 8080;
        for (String a : args) {
            if (a.startsWith("--port=")) port = Integer.parseInt(a.substring(7));
            if (a.startsWith("--react=")) Engine.REACT_SECONDS = Integer.parseInt(a.substring(8));
            if (a.startsWith("--games=")) GAMES = Integer.parseInt(a.substring(8));
        }
        if (Arrays.asList(args).contains("--selftest")) { selfTest(); return; }
        Path page = Paths.get("index.html");
        Engine.Http.start(port, 1, () -> { try { return Files.readAllBytes(page); } catch (Exception e) { return null; } });
        System.out.println();
        System.out.println("  Knightmare Chess is running.");
        System.out.println("  On this computer:      http://localhost:" + Engine.PORT);
        for (String u : Engine.lanUrls()) System.out.println("  On your Wi-Fi network: " + u);
        System.out.println("  Players get " + Engine.REACT_SECONDS + "s to respond to reaction prompts.");
        System.out.println("  Press Ctrl+C to stop.");
        System.out.println();
        Thread.currentThread().join();
    }

    // bot-vs-bot matches, run with: start script with --selftest
    static int GAMES = 10;
    static void selfTest() {
        String[][] pairs = {{"easy", "medium"}, {"medium", "hard"}, {"easy", "hard"}};
        for (String[] pr : pairs) {
            int[] score = new int[3]; long[] maxMs = new long[2], totalMs = new long[2], steps = new long[2]; int[] cardsPlayed = new int[2]; int turns = 0;
            for (int game = 0; game < GAMES; game++) {
                boolean flip = game % 2 == 1;
                String w = flip ? pr[1] : pr[0], b = flip ? pr[0] : pr[1];
                Engine.Game g = new Engine.Game();
                for (int i = 0; i < 4000 && g.over == null && g.ply < 160; i++) {
                    char who = g.winOpen ? Engine.Game.opp(g.turn) : g.turn;
                    int before = g.logSeqSnapshot();
                    long t = System.nanoTime();
                    Engine.Bot.step(g, who, who == 'w' ? w : b);
                    long ms = (System.nanoTime() - t) / 1_000_000;
                    int k = (who == 'w' ? w : b).equals(pr[0]) ? 0 : 1;
                    int added = g.logSeqSnapshot() - before;
                    for (int j = 0; j < added && j < g.log.size(); j++) if (g.log.get(j)[0].contains(" plays ")) cardsPlayed[k]++;
                    maxMs[k] = Math.max(maxMs[k], ms); totalMs[k] += ms; steps[k]++;
                    if (g.logSeqSnapshot() == before && g.winOpen) g.closeWindow();
                }
                turns += (g.ply + 1) / 2;
                String winner = g.over == null ? "draw" : g.over.contains("White") ? w : g.over.contains("Black") ? b : "draw";
                score[winner.equals(pr[0]) ? 0 : winner.equals(pr[1]) ? 1 : 2]++;
            }
            System.out.printf("   cards played per game: %s %.1f, %s %.1f, game length avg %d turns%n", pr[0], cardsPlayed[0] / (double) GAMES, pr[1], cardsPlayed[1] / (double) GAMES, turns / GAMES);
            System.out.printf("%-6s vs %-6s : %d - %d, %d drawn/unfinished | %s thinks avg %d ms (max %d), %s avg %d ms (max %d)%n",
                    pr[0], pr[1], score[0], score[1], score[2], pr[0], totalMs[0] / Math.max(1, steps[0]), maxMs[0], pr[1], totalMs[1] / Math.max(1, steps[1]), maxMs[1]);
        }
    }
}
