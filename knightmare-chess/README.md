# Knightmare Chess

Chess where cards bend the rules. Play it three ways:

- **On your Wi-Fi:** one computer runs the server, and everyone plays in their own browser on a phone, tablet or laptop. Each player sees only their own cards.
- **On an Android phone, with no computer:** play against the Easy, Medium or Hard bot, or pass-and-play on one screen.
- **From the Android app, on your network:** join tables on your computer's server, or host tables on the phone for friends on the same Wi-Fi.

---

## Part 1 — The server on your computer

### Install Java (once)

You need a Java **JDK, version 11 or newer**. Check with:

```
javac -version
```

If that fails or shows a version below 11, install the free Temurin JDK from https://adoptium.net (pick the latest LTS). No other installs are needed: no Maven, no Spring, no Node.

### Start it

- **Windows:** double-click `start.bat`
- **Mac / Linux:** open a terminal in this folder and run `./start.sh` (first time: `chmod +x start.sh`)

The script compiles the game (a few seconds), then prints the addresses to use, for example:

```
  On this computer:      http://localhost:8080
  On your Wi-Fi network: http://192.168.1.23:8080
```

Keep that window open while you play. Ctrl+C stops it.

**Windows firewall:** the first time, Windows asks whether to allow Java on networks. Tick **Private networks** and allow it, or other devices won't be able to connect.

### Options

```
start.bat --port=9000 --react=30
./start.sh --port=9000 --react=30
```

- `--port` changes the port (default 8080)
- `--react` sets the seconds a player gets to respond to a reaction prompt (default 20)
- `--selftest` plays bot-versus-bot matches and prints the results instead of starting the server (`--games=4` sets how many per pairing)

---

## Part 2 — The Android app

The app runs the same game server inside the phone, so it plays fully offline.

### Build it without installing anything (GitHub)

1. Create a free account at https://github.com, then click **+ → New repository**. Name it `knightmare-chess`, choose **Private**, and click **Create repository**.
2. On the new repository's page, click **uploading an existing file**. Open your unzipped `knightmare-chess` folder, select everything inside it (including the `.github` folder), drag it onto the page, and click **Commit changes**.
3. Open the **Actions** tab. A run called *Build Android APK* starts by itself and takes about 5 to 10 minutes. When it shows a green tick, click it and download **knightmare-chess-apk** under *Artifacts*.
4. Unzip that download to get `app-debug.apk`, and copy it to your phone.

Every time you upload changed files, GitHub builds a fresh APK.

### Or build it with Android Studio

1. Install **Android Studio** (free, from https://developer.android.com/studio).
2. In Android Studio choose **Open** and select the `android` folder inside this project. Keep it inside this project: the app copies `Engine.java` and `index.html` from the folder above it every time it builds, so the phone and the computer always play by the same rules.
3. Wait for the first **Gradle sync** to finish. It downloads the Android build tools once, which takes a few minutes. If Android Studio offers to upgrade the Android Gradle Plugin, accepting is fine.
4. Install it on your phone:
   - **With a cable:** turn on **Developer options → USB debugging** on the phone, plug it in, pick it from the device list at the top of Android Studio, and press **Run ▶**.
   - **As a file:** choose **Build → Build App Bundle(s) / APK(s) → Build APK(s)**. Android Studio shows a link to the `.apk` (it lands in `android/app/build/outputs/apk/debug/`). Copy it to the phone, open it, and allow installing apps from that source when asked.

It needs Android 8.0 or newer.

### Using the app

- **Against a bot:** start a table, pick Easy, Medium or Hard, and play. No Wi-Fi needed.
- **Pass and play:** pick *Pass and play on this device* and type the second player's name. Between turns a cover screen hides the cards and tells you who to hand the phone to. The same happens when the game pauses so the other player can react.
- **Join your computer's server:** type its address (for example `192.168.1.23:8080`) in the **Another server** box on the first page. The back button returns to the phone's own tables.
- **Host on the phone:** tables you start on the phone can be joined by friends on the same Wi-Fi. When a seat is open, the game shows the phone's address to send them.

Games live in the app's memory: if Android closes the app completely, the game in progress is lost.

---

## Playing

### Tables

The first page lists every table on the server: who is sitting where, whether a seat is open, and how far the game has got. Several games can run at once.

- **Join** takes the open seat (you play Black when someone else started the table).
- **Watch** opens a full table as a spectator; spectators see the board but no one's cards.
- **Rejoin** appears on tables where you already hold a seat on this device. Closing the tab or app is fine: reopen it on the same device and you get your seat back.
- To start your own, type a room name, pick an opponent and press **Sit down**. You play White.

Empty tables nobody has touched for two hours are cleared away.

### A turn

1. Draw one card, or skip. Hand limit is five at the end of your turn.
2. Before moving, you may play one card marked *Before move* or *Instead of move*.
3. Move a piece (drag it, or tap it and then tap a square) unless you played an *Instead* card.
4. If you have not played a card yet, you may play one *After move* card.
5. End the turn. Effects that last "this turn" expire.

### Check and checkmate

Normal chess rules apply, with these additions for cards:

- **Cards can give check, but a card's own action can never give checkmate.** Cards that move or change pieces themselves (Sudden Swap, Wild Growth, placing a Shadow Clone, Echo Strike, Mirror Move, Vengeance, Rewind, Blitz Counter, Dispel Mist) are tested first. If the result would be checkmate, the card has no effect, still counts as your card for the turn, and you draw a replacement. You still get your move, and that move may deliver mate.
- **Moves you make yourself can mate, even when a card powers them:** Warp Step, Illusion, Phase Shift, the Empower step and the Double Time extra move.
- **Lasting effects can help checkmate.** Frozen Tide, Temporal Anchor and Armor of Fate stay in force when a king is in check. If they leave no way out, that is checkmate.
- **A piece cannot give check with a move a card has made impossible.** Pawns frozen by Frozen Tide, and pieces held by Temporal Anchor, threaten nothing while the effect lasts.
- **You may be in check during your turn only if you get out of it that same turn.** Your move must escape check, or you can play a card that does. An instead-of-move card played while in check must be the thing that gets you out. If you are in check with no legal move, it is only checkmate once no card in your hand could save you.
- **No one ends a turn in check because of a reaction.** Rewind cannot undo a move that got out of check. Mirror Move cannot give check, and Vengeance cannot expose a king, during the opponent's turn.

### Reactions and the response timer

Red-topped cards are reactions, played on your opponent's turn (one per turn). When you hold a reaction you can use right now, the game pauses at three moments and asks you:

- after your opponent draws, before they move (Sacrificial Shield, Temporal Anchor)
- right after your opponent plays a card (Blitz Counter)
- when your opponent tries to end their turn (Rewind, Mirror Move, Vengeance)

You can play a card or press **Let it go**. If you don't answer within 20 seconds, the turn carries on. You can also play a reaction at any other moment during the opponent's turn.

Note: because the pause only happens when you hold a usable reaction, an attentive opponent can guess that you have one.

### Bots

The bot plays Black, draws, plays cards and reacts on your turn like a human would.

- **Easy** looks one move ahead, often plays a random move, and plays cards at random.
- **Medium** plays around its own hand. Every card has a "keep it for later" value, so it only spends a card when this turn gains more than saving it would. It plans whole turns (which card, when, and with which move), looks at your best reply, and counts on its own reaction cards as a safety net: a bot holding Rewind or Vengeance will accept risks a bot without them would not. With a full hand it uses cards more freely and discards its least useful ones.
- **Hard** does all of that, then thinks about your cards too. It knows all 20 cards, remembers which have been played, and works out how likely you are to hold each unseen one. Before committing to a plan it asks what each of those cards would do to it: a Rewind on its big capture, Vengeance after a trade, a Warp Step fork on your next turn. It then weighs those risks by their odds. It looks three moves ahead rather than two and knows when an active Sacrificial Shield makes a capture a bad trade.

Both strategic bots see only what a human would: their own hand, the board, the effects in play and the discard pile. They never peek at your hand or at the order of the deck.

In bot-versus-bot test matches of ten games each, Medium beat Easy 9–1, Hard beat Medium 7–3 and Hard beat Easy 10–0. Each decision takes well under a second.

---

## Files

- `Engine.java` — the game itself, shared by the computer and the phone: chess rules, all 20 cards, the bots, tables and seats, and a small built-in web server. It is the referee: browsers only send requests, and every move and card is checked here.
- `KnightmareServer.java` — starts the engine on your computer and runs the bot self-test.
- `index.html` — the game page every player sees, in a browser or inside the app.
- `android/` — the Android Studio project. Its own code is just `MainActivity.java`, which starts the engine and shows the page.
- `start.bat`, `start.sh` — compile and start the computer server.

## Adding a card

All in `Engine.java`:

1. Add a `card(...)` line in the `static { ... }` block with a new id (e.g. `C21`), its name, text, timing (`you` or `opp`), moment (`before`, `after`, `instead`, `react`), duration, scope, and one prompt per target the player must click.
2. If it needs targets, add a `case` in `targetOk` saying which squares are valid.
3. If it has a condition (e.g. "only after a capture"), add a `case` in `cond`.
4. Add its effect in `apply`. Lasting effects add an `Fx` entry; movement rules read effects in `pieceMoves`.
5. Give it a "keep it for later" value in `Bot.hold`, so the strategic bots know how much to save it.
6. Restart the server, and rebuild the app to put the new card on the phone. The deck picks up every card automatically, and the Medium and Hard bots try out every playable card before choosing.

Keep `Engine.java` to Java 8 library calls (for example `new ArrayList<>()` rather than `List.of(...)`) so it still runs on older Android phones. The helpers `listOf`, `setOf`, `om` and `sm` at the top of the file cover the common cases.

## Playing over the internet later

This edition is built for one home network. To play with someone elsewhere, the same server can run on a rented cloud machine, or behind a tunnelling service, without code changes; you'd want to add passwords for rooms first.
