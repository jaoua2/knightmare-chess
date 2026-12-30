# Runic Chess

Chess where runes bend the rules. Play it three ways:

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
3. Open the **Actions** tab. A run called *Build Android APK* starts by itself and takes about 5 to 10 minutes. When it shows a green tick, click it and download **runic-chess-apk** under *Artifacts*.
4. Unzip that download to get the `.apk`, and copy it to your phone.

Every time you upload changed files, GitHub builds a fresh APK.

**Release or test build?** With the signing key saved as the repository secret `RUNIC_SIGNING` (*Settings → Secrets and variables → Actions → New repository secret*), you get the real release, plus a `runic-chess-google-play` bundle for Google Play. Without it you get a test build, which installs as a separate app. Never put the key in the repository, and keep a copy somewhere safe: only an app signed with the same key can update one that is already installed.

**Ads and "Remove ads".** The app can show an ad when you leave a finished battle from chapter 6 on, and after a game against another person, at most once every three minutes. It never does so in puzzles, bot games or pass-and-play, or before a story film. A one-time purchase removes them. To earn from it, fill in your two AdMob ids in `android/gradle.properties` (until then the app shows Google's test ads) and create a one-time product called `remove_ads` in Play Console. The code is in `Money.java`.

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


Games are drawn by stalemate, when neither side has enough pieces left to checkmate (king against king, or against king and one knight or bishop, unless a Resurrection rune could still bring a piece back), when the same position comes up three times, or after fifty moves each with no capture and no pawn move.

When a rune is cast, the game log shows what it does right under the line, including the empowered effect when it was empowered.

A pawn that reaches the far side is promoted: a small window lets you choose a queen, rook, bishop or knight.

When your move is made and you hold no rune you could still cast, your turn ends by itself. Untick *End my turn by itself* under the board to end it yourself instead.
### The runes

Every card is a rune from one of twelve schools. The school sets the card's colour and glyph, and a piece under a rune's effect glows in that colour.

| School | What it does | Runes |
|---|---|---|
| Transformation | changes what a piece is | Illusion, Wild Growth, Shadow Clone, Mimic, Petrify |
| Space | bends paths and the board | Warp Step, Phase Shift, Sudden Swap, Empower, Chasm |
| Time | rewinds, repeats or stops the turn | Rewind, Double Time, Echo Strike, Temporal Anchor, Resurrection |
| Destruction | removes pieces | Vengeance, Meteor, Sunder, Chain Blast, Firestorm |
| Protection | makes pieces hard to capture | Armor of Fate, Sacrificial Shield, Sanctuary, Guardian, Ward |
| Binding | freezes and forbids moves | Frozen Tide, Void Field, Root, Snare, Silence |
| Sight | reveals and copies | Mirror Move, Oracle, Unveil (empowered: throw away a rune from their hand), Revelation, Pierce the Veil |
| Fortune | cards and draws | Knight's Debt, Windfall, Gamble, Tithe, Overflow |
| Void | cancels runes and effects | Blitz Counter, Dispel Mist, Null Field, Unravel, Absorb |
| Blood | pay with your own pieces | Sacrifice, Blood Pact, Martyr, Blood Price, Frenzy |
| Dominion | moves and steals enemy pieces | Charm, Turncoat, Puppet, Mass Hysteria, Crown of Command |
| Necromancy | raises the fallen of both sides | Raise Dead, Bone Wall, Soul Harvest, Army of the Dead, Grave Robber |

Dominion and Necromancy are the two forbidden schools, and each other's opposite. **Overflow** (Fortune) lets you cast two runes on your next turn; empowered, you cast two more runes this very turn. A few notes on the new runes:
- *Crown of Command* (ancient) turns an enemy piece next to your king to your side, and can save you from checkmate. Empowered, it can take the piece giving check from anywhere.
- *Bone Wall* raises a pawn of bone that can't move or capture but blocks, and can be captured. It crumbles after three turns.
- *Grave Robber* (ancient) raises your opponent's last fallen piece on your side (empowered, any fallen piece you choose); *Army of the Dead* raises up to three fallen pawns of either side.

**Resonance.** Every rune has a regular effect and a stronger *empowered* effect. A rune is empowered when the last rune you cast, on your previous turn or as a reaction since then, was of the same school. The game shows your current resonance above your hand, and empowered runes glow with an *Empowered* badge.

**Rarity.** The ring around a glyph shows rarity: no ring for common, one ring for rare, two rings for ancient.

### Table rules: deck and Attunement

Whoever opens a table picks its rules in the *Table rules* box:

- **Common deck:** both players draw from one shared deck holding one copy of each of the 60 runes. When it runs out, the discard pile is shuffled to make a new deck.
- **Personal decks:** each player brings their own 20-rune deck and has their own draw and discard piles. A personal deck is never reshuffled: once yours runs out, you stop drawing and the rest of the game is plain chess (you can still cast the runes left in your hand).
- **Attunement** (can be added to either): each player picks a school before the game. Runes of that school are always empowered; runes of its opposite school never are. The opposite pairs are Destruction–Protection, Space–Binding, Time–Void, Transformation–Sight and Fortune–Blood.

Your deck and attuned school are chosen in the *Your runes* box on the first page, and are used both when you open a table and when you join one. Bots bring a random legal deck and attune to the school they hold most of.


### Alliance and War

Two more table rules, for a bot or a human opponent (on two devices or pass-and-play). Instead of a deck, the players draft whole schools: each school picked brings its five runes to that player's deck. Banned schools are out of the game. In Alliance a team can't pick two opposite schools (for example Destruction and Protection), unless nothing else is left. Attunement is not used.

- **Alliance 2v2** (two schools each, 10 runes): White bans; Black bans and picks; White picks; Black bans; White picks and bans; Black picks.
- **Alliance 3v3** (three schools each, 15 runes): the 2v2 order, then White picks, then Black picks.
- **Alliance 4v4** (four schools each, 20 runes): White bans; Black bans and picks; White picks two; Black picks two; White picks two; Black picks.
- **War** (all twelve schools, six each, 30 runes): every pick sends its opposite school to the other player, so there are six choices: White picks one, Black picks two, White picks two, Black picks the last pair.

The draft screen shows every step, whose choice it is, and which schools are banned or taken. The bot drafts too: the Hard bot prefers the strongest schools, the others choose more loosely.

### Kingdom (the story campaign)

Open the Kingdom from the first page. In the kingdom of Elderhaven, Chancellor Varrick Morne has shattered the Great Rune (with a hammer someone else put in his hand) and driven the ten Guardians mad. You are the king who escaped, alone.

- **Chapter 0, *The King's Lessons*:** for beginners, and optional. Master Osric teaches plain chess with no runes: how each piece moves (including en passant and castling), check, checkmate, and how games are drawn, each followed by a small exercise on the board. It ends with a test: checkmating a lone king with two rooks.
- **Chapters:** each chapter is one school of runes. You start it as a lone king, with no army and no gold. The ten chapters come in two halves, and each school is paired with its attunement opposite:
  - **Chapters 1 to 5 are mirror matches.** You win the school's runes at its shrines, and the Guardian and his soldiers fight with that same school: 1 *The Ashen Marches* (Destruction, Kaelor), 2 *The Folding Wastes* (Space, Oru), 3 *The Masquerade of Lys* (Transformation, Seraphine), 4 *The Clockwork Abbey* (Time, Brother Hours), 5 *Port Gilt* (Fortune, the Dice Queen).
  - **Chapters 6 to 10 fight the opposite school,** which you already learned in the first half: 6 *The Shield City* (Protection against Destruction, Ysolde), 7 *Rootdeep Forest* (Binding against Space, Old Thorn), 8 *The Observatory* (Sight against Transformation, Seer Ilen), 9 *The Crimson Fields* (Blood against Fortune, Marshal Vey), 10 *The Hollow Throne* (Void against Time, Varrick Morne, the finale).

  **Hard difficulty:** every Guardian, in all ten chapters, fights with a full army of 16 pieces, and the bot is a step stronger on Hard. On Easy and Medium the Guardians keep smaller, tuned armies. If you are outnumbered, the usual help applies (extra runes, a full opening hand, attunement).

  **The traitor.** Chapter 5 ends in a betrayal. In the Dice Queen's last game both sides play *all against all*: every rune of the first five schools, and nobody is attuned (except on Hard, where she is attuned to Fortune and you are not). The Dice Queen plays fair and loses fair. As she kneels with her sigil, Wren (the young scribe who has guided you since you woke in Ember Watch) strikes the king from behind, takes his rune purse and her Fortune runes, and walks out. Only Wren's shadow on the wall, horned and tailed, hints at what Wren really is; the story only ever calls Wren the traitor. Wren had been using the king all along to free the Guardians and gather their runes, just as Varrick Morne was only a pawn who was handed the black-glass hammer. A few quiet hints in chapters 1 to 4 point at this on a second play. From Chapter 6 on, the Dice Queen travels with you as your guide.

  The story of the second half: the traitor twisted your stolen runes and handed them out as gifts, each school to the Guardian of its opposite (your Destruction runes to Ysolde, your Space runes to Old Thorn, and so on). The twisted runes bend their minds, and their own runes could not bear it: they fled to the shrines, where you find them. Only a Guardian's own runes can call them back, so in Chapters 6 to 10 you fight with that chapter's runes only (even the help you get when outnumbered comes from that school alone). The Guardians are still bound to their own school at heart, so the stolen runes are never empowered for them. When you beat them they come back to their senses, thank you, apologise, and hand you back your runes, gone dark and grey: the traitor laid a curse on them. The curse breaks, and your old runes wake, only when every rune in the kingdom is gathered again (all ten schools, at the end of Chapter 10). Until then you can't use them, and only a Guardian's own runes can wake that Guardian.

  **The Dark King (bonus after Chapter 10):** once every chapter from 1 to 10 has been won on Hard, a door of black glass opens below the chapter list. Behind it is the traitor on a throne of black glass. (The Dark King is Wren, though the game never quite says so.) He has a full army, is attuned to every school at once (all his runes are always empowered), holds every rune except the ancient ones, and is always played by the hard bot. You bring a full army and every rune in the kingdom, ancients included. Beating him earns the title *Kingslayer* and opens Nightmare.

  **Nightmare mode, unlocked by beating the Dark King:** a harder rematch of the second half (Chapters 6 to 10), meant to be beyond most players. Each Nightmare is only its Guardian fight, against a shade of the Dark King wearing the Guardian's body (he left a piece of himself in every rune he twisted): it plays the Guardian's own school, always empowered, with a full army and the hard bot. The Dark King gets a Nightmare fight too, holding the ancient and the forbidden runes as well, once all five Nightmare Guardians are broken **and Chapters 11 and 12 are won on Hard**. Those two have no Nightmare of their own: on Hard, Queen Marisande and the Bone Abbot already fight like one, attuned to their own school (and so are you).

  - **Your side in Nightmare:** a full army (all 16 pieces) and the five runes of the opposite school, empowered for you (Destruction against Ysolde, Space against Old Thorn, Transformation against Ilen, Fortune against Vey, Time against Nera). Fortune only finds other runes, so against Vey you also bring Warp Step, Sudden Swap, Illusion and Double Time.
  - **Rewards:** each Nightmare Guardian you beat gives you an obsidian sigil and a title: *Wallbreaker* (Ysolde), *Thornwalker* (Old Thorn), *Starblind* (Seer Ilen), *Bloodsworn* (Marshal Vey) and *Voidtouched* (Warden Nera). Beating all five gives the title *Nightwalker*.
  - **Beating the Nightmare Dark King** gives the title *Dark Radiant* and the rune skin *Dark Radiance*: your rune cards glow gold and violet with a slow shimmer. It can be switched on and off below the chapter list.
  - **Bragging rights in multiplayer:** pick one of your titles below the chapter list. It follows you into every multiplayer game: the opponent sees it next to your name, and if *Dark Radiance* is on, your runes glow on their screen too (your hand's card backs and the effects you cast). Each player's device sends its title and skin when it sits down, and the server passes them to everyone at the table. Progress is saved on each device, so this is a matter of honour rather than proof.

  **Chapters 11 and 12, the forbidden schools:** these open only after you beat the Dark King, which itself needs all ten chapters won on Hard. When Wren falls, two doors behind the throne of black glass crack open: Dominion and Necromancy, sealed away a thousand years ago for trying to rule the world. (Their runes can still be discovered in the Rune Trials like any other school.) Their lords were the traitor's partners. Each meant to eliminate everyone else and then betray the other and rule alone.
  - **11, *The Court of Strings* (Dominion):** Queen Marisande rules the living like puppets. The map hangs from a great beam like a mobile, and a freed puppet boy, Pip, offers either a hidden hall of strings or the catwalks over the Court.
  - **12, *The Barrowlands* (Necromancy):** the Bone Abbot raises the dead under the hills. The map is a maze of catacomb tunnels, and the gravedigger Mags offers either the ghost lantern or the bone road. When he falls, the Abbot admits that Wren never meant to share anything with either of them.

  Both are mirror matches: you win the school's runes at its shrines and fight its own soldiers with them. Beating the Dark King opens both Nightmare mode and Chapter 11; Chapter 12 opens after Chapter 11.

  All twelve chapters are playable. The chapter screen shows which school a second-half chapter fights against, and each ending's animation uses the runes that were really fought with. Chapter 10 ends with the curse breaking: every rune in the kingdom is gathered again, and your old runes wake up.

  **Chapter 5, Port Gilt (Fortune):** every game in the harbour is rigged so the House always wins. So in the small battles both sides also bring the same four useful runes from the first four schools, and Fortune is how you find them. The battle screen lists them. Only the Dice Queen's last game is all against all. Its 15 practice puzzles are all about getting the right rune into your hand in time: draw it, gamble for it, earn it with a capture, get it back from your discard pile, or be paid it when you lose a knight.

  **Chapters 8 to 10:**
  - **8, *The Observatory* (Sight, against Transformation):** Seer Ilen sits blindfolded under a cracked dome, wearing the masks the traitor gave her. The map is a switchback road climbing the mountain under the stars. A fork with two seeing-stones lets you choose between a hidden battle (make a vision come true by crowning a pawn) and a rope skyway to the top. In the Great Orrery your own king has to walk to the centre of the star map.
  - **9, *The Crimson Fields* (Blood, against Fortune):** Marshal Vey's two armies, the Red and White Sashes, have fought each other since the eclipse. The map runs across two trench lines and a river. Choosing which sash to wear opens either a sap tunnel under no man's land or a hidden deserters' camp. Other battles: protect the field surgeon, and carry the old standard of both armies up the hill.
  - **10, *The Hollow Throne* (Void, against Time):** the capital, Highmere, drained of colour. The map is the shattered Great Rune, with a shrine at each point of the broken star and the Rune Hall in the middle. You fight Varrick Morne in the throne room, where he admits Wren gave him the hammer, and then Warden Nera, who has held the moment of the eclipse still for a month. A market keeper's gossip opens either a secret passage to the throne room or the royal treasury.
- **Every chapter has its own map** shaped like its place (the Folding Wastes is a spiral of roads winding in toward Oru's Labyrinth), its own board and piece colours in battle, and its own mix of places and battles. Besides stories, shrines, battles and markets there are:
  - **Events:** a choice with real consequences (shelter from the sandstorm and heal your wounded, or push through for a buried strongbox and lose a soldier).
  - **Inns:** rest, and your injured pieces heal for free.
  - **Folds:** dashed shortcuts between far-apart places, some only revealed by a choice.
  - **Hidden places and keyed gates** that open once you have been somewhere else first.
  - **Chapters 8 and 10 (Sight and Void):** these schools only help or cancel other runes. But the runes the enemy holds were stolen from you, and they recognise you: in every battle you also hold a copy of each rune the enemy holds. A short scene tells this before your first battle there. From chapter 8 on, your first village gives you 3 pawns and a knight.
  - **Bring-a-piece-there missions:** arriving is not enough. The piece must still be standing on the target square after the enemy's answer.
  - **Enemy hands are dealt at random** from the runes the battle screen lists, and a piece you must protect is never attacked at the start.
  - **Drawing is your choice** at the start of each turn in a battle: draw, or skip and save your deck. (Puzzles draw for you.)
  - **The Dark King has two endings:** the first time he escapes ("Till we meet again") and leaves the obsidian doors and the two forbidden doors open behind him; in Nightmare he dies. Both can be watched again from the chapter screen.
  - **Nightmare films:** *The Oath* plays once when Nightmare opens: five shades wake inside the runes, take the Guardians' bodies and kneel to the Dark King. Each fight ends with the shade killed for good by the opposite school, and its Guardian alive: Rampart (Ysolde) burns to ash, Bramble (Old Thorn) falls through a fold in Space until it closes, Blink (Ilen) becomes a frog and eats a star, Tally (Vey) is buried under a jackpot, and Hush (Nera) is rewound to before it existed. All can be watched again from the chapter screen.
  - **Map shapes:** the Wastes are a spiral, Lys follows its Grand Canal, the Clockwork Abbey is laid out round a clock face with the tower at its centre, Port Gilt is a harbour with piers running out to sea, the Shield City is three rings of walls, Rootdeep is a coiled path into the Heartwood, the Observatory a switchback road up a mountain, the Crimson Fields two trench lines facing each other, and Highmere the shattered Great Rune.
  - **New battle goals:** rout an enemy (capture everything but the king), or bring a particular piece to a square without losing it.
- **The map:** travel between places on the chapter's map. Stories move the plot, sometimes with a choice to make. Shrines hold the school's rune puzzles. Battles are full games against a bot using *your* army. Markets sell pieces. Gifts are never spares: if you already have two knights, the next one comes as a bishop (and the other way round), or as gold when there is no room. The Guardian's lair opens once you have all five runes.
- **Your army:** villagers, rescued travellers and defeated enemies join as pieces. Your army is set out on your side of the board for each battle, and the runes you have won in the chapter are dealt to you as your deck.
- **Difficulty**, chosen when you start a chapter:
  - **Easy:** captured pieces come back after the battle. The bots are a step weaker.
  - **Medium:** captured pieces are injured. They sit out the next battle and then recover, or you can heal them at an inn for 10 gold each.
  - **Hard:** captured pieces are lost for good. The bots are a step stronger.
- **Before every battle** you see both armies set out on a small board, the enemy's runes, the goal, the turn limit and which bot you face. You can still back out with *Not yet*. Guardian battles have no turn limit: you play until someone is checkmated, or the game is drawn (a draw counts as not winning, so you can try again).
- **Scenes** show portraits of whoever you are talking to. Runes you win and soldiers who join you are shown as they arrive.
- **Gold is limited.** Missions pay fixed rewards, once. If you do them all, Chapter 1 gives enough to complete a full army before the Guardian, and no more: 260 gold on Easy, about 285 on Medium (a little extra for the inn) and about 330 on Hard (a little extra to replace some losses). Spend it carefully. Armies can hold up to 23 pieces besides the king; extras start on your third rank.
- **Outnumbered?** Runes make up for it. Before each battle the game adds up both armies (pawn 1, knight and bishop 3, rook 5, queen 9). For every 4 points you are behind you get an extra rune of the chapter's school (up to 5); 4 or more behind, you start with every rune in hand; 8 or more behind, you are attuned to the school, so its runes are always empowered. The battle preview tells you exactly what you get.
- Battles you have won can be replayed from their place on the map, for fun: no rewards and no losses. You can retreat from a battle at any time, which counts as a defeat. *Restart chapter* starts it over with a fresh army.
- **Every rune has its own sigil** (Meteor a falling star, Armor of Fate a helm, Temporal Anchor an anchor…), drawn in its school's colour with rings for rare and ancient runes. It's on the cards, in the deck builder, on the maps and in the effects list.
- **When you win a rune**, a short animation shows it: its sigil draws itself in light, rings spread and particles shaped for its school fly out (flames for Destruction, small shields for Protection…), then its name and both of its effects appear. This happens in the Kingdom and the Rune Trials alike.
- **When you defeat a Guardian**, an animated ending plays (about 25 seconds): the king walks in and duels the Guardian, casting each of the chapter's runes in turn, with the characters striking, staggering and finally kneeling (in Chapter 1, Meteor raining down, Chain Blast exploding, Firestorm turning Kaelor's own fire on him; in Chapter 6, Ysolde calling down Kaelor's meteors on a Guardian's shield dome, Ward snuffing out a stolen fire rune, Sacrificial Shield turning her last blow back on her). It can be skipped, and watched again from the chapter list.
- Runes won at the Kingdom's shrines also count as discovered for the Rune Trials and the deck builder.

### Rune Trials

Open the Rune Trials from the first page to play the 60 rune puzzles on their own and discover the runes one at a time. Each rune has a puzzle that can only be solved with it: checkmate, win a piece, or survive your opponent's turn. The bot defends as well as it can.

- The schools open in a fixed order, from simple to tricky: Destruction, Protection, Space, Transformation, Binding, Time, Blood, Fortune, Sight, Void. Inside a school, the five puzzles open one after another.
- Solving a puzzle discovers its rune. You earn 3 stars for solving it first try with no hint, 2 after a retry, and 1 if you used the hint. You can replay any puzzle to improve your stars.
- When a school's five runes are solved, its guardian opens: a full game against a bot (Easy for the first three schools, Medium for the next four, Hard for the last three), where both sides draw from the runes you have discovered so far. Beat it to open the next school.
- Puzzles have no reaction timer, so take your time.

**Practice:** once you win a rune, three practice puzzles open for it: easy, medium and hard. They are optional and earn stars. They appear under the rune in the Rune Trials, at its shrine in the Kingdom, and as a button right after you win the rune; your practice stars are shared between the two. Practice is ready for the Destruction, Protection, Space, Transformation, Binding and Time runes so far; the other schools follow.

Personal decks can only use runes you have discovered, so you need 20 before you can build one. Common-deck tables, bots and pass-and-play always use all 60 runes.

Every puzzle has been checked by a solver: it can be won against any defence, and it cannot be won without its rune.

### Progress and codes

Your progress and decks are saved on your device. In the Android app they are kept in the app itself, so they stay the same whichever server you open from it. In a browser they are kept per server address.

- **Backup code:** on the Kingdom and Rune Trials screens. It holds your Rune Trials, practice stars, every Kingdom chapter you have won (and on which difficulty), the Dark King and your Nightmare wins. Older, shorter backup codes still work.
- **Progress code:** at the bottom of the Rune Trials screen. Copy it, then paste it into *Restore* on another device to carry your discovered runes, stars and guardians across. Restoring only adds progress; it never removes any.
- **Deck code:** in the deck builder, *Make code* turns the current deck into a short code like `D-AM2BS-NF7EZ-C`; *Load code* reads one back. Share them with friends.
- *Unlock everything (for testing)* and *Start over* are at the bottom of the Rune Trials screen. Each asks you to click twice.

### Deck building

Open the deck builder from the first page. A deck must have:

- exactly 20 runes, with no duplicates;
- a cost of at most 30 points: common 1, rare 2, ancient 4;
- at most 2 ancient runes.

Filter by school, tap a rune to add or remove it, or use *Fill randomly* to complete a deck. The counters turn red when a rule is broken, and runes that no longer fit say why. Decks are saved on your device. Runes you have not discovered yet are greyed out. Three starter decks are included: Timekeeper (Time, Void and Fortune), Warlord (Destruction, Protection and Blood) and Trickster (Transformation, Space and Sight). They become playable once you have discovered their runes.

A few runes need a moment of explanation:
- **Chasm** turns an empty square into a pit for a few turns. Nothing can land on it or slide across it.
- **Root** and **Snare** hold a piece in place, and a held piece gives no check. Root is cast on your own turn, on any piece but the king; Snare is a reaction that catches the piece your opponent just moved. Empowered, Snare also roots every enemy piece (not the king) next to one of your pawns, knights or bishops.
- **Oracle** shows you the top cards of the deck; tap the ones you keep.
- **Ward** blocks your opponent's next Destruction rune. The rune still counts as cast.

### Check and checkmate

Normal chess rules apply, with these additions for cards:

- **Cards can give check, but a card's own action can never give checkmate.** Runes that move, change, create or destroy pieces themselves (for example Sudden Swap, Wild Growth, Mimic, Petrify, Meteor, Firestorm, Resurrection, Blood Price, Vengeance) are tested first. If the result would be checkmate, the game tells you so, the card isn't cast and you keep it. You still get your move, and that move may deliver mate. Blitz Counter and Absorb are the exception: if your own move gave the check and your opponent only escaped with a rune, cancelling that rune is checkmate.
- **A rune that leaves the enemy king in check before your move gives them an escape move first.** If you cast a rune on your turn that puts or leaves the opponent's king in check (for example Sunder removing a piece that blocked a check) and you still have your move to make, the game pauses: the opponent makes one move to get out of check (a move that does not check you back), then your turn carries on. If they have no way out, it is checkmate. When the rune replaced your move, or you cast it after moving, there is no extra step: their own turn comes next, and they get out of check then.
- **An effect that ends with your turn can't be what keeps your king safe.** If a chasm, a Root or any other effect is about to run out when your turn ends, your move must leave your king safe without it. If no move does, it is checkmate.
- **Empower's extra step counts:** an empowered piece (even the king) may move into check if its extra step then takes it to safety, for example capturing a piece and stepping back. While your king is in check, the extra step can't be skipped.
- **A pawn that a rune puts on the far side promotes to a queen,** just as if it had walked there (for example after Sudden Swap).
- **Echo Strike, empowered:** the piece you just moved makes one more move, any legal one. You make that move yourself, so it can give checkmate.
- **Double Time is a second turn:** after it you may cast one more rune (before or after the extra move). There is no second draw, and only one Double Time per turn.
- **Moves you make yourself can mate, even when a card powers them:** Warp Step, Illusion, Phase Shift, the Empower step and the Double Time extra move.
- **Temporal Anchor holds every piece except the king.** He may walk (no castling) or stay put, and he is the only piece that can still capture. If he is in check and can't get out on his own, it is checkmate.
- **Lasting effects can help checkmate.** Frozen Tide, Temporal Anchor and Armor of Fate stay in force when a king is in check. If they leave no way out, that is checkmate.
- **A piece cannot give check with a move a card has made impossible.** Pawns frozen by Frozen Tide, and pieces held by Temporal Anchor, threaten nothing while the effect lasts.
- **You may be in check during your turn only if you get out of it that same turn.** Your move must escape check, or you can play a card that does. An instead-of-move card played while in check must be the thing that gets you out. If you are in check with no legal move, it is only checkmate once no card in your hand could save you.
- **A move may leave your king in check if a rune saves it right after.** If you hold an after-move rune (Echo Strike, for example) that would then remove the check, that move is allowed, and you must cast the rune before ending your turn. If your opponent cancels it with a reaction (Blitz Counter, Absorb), the move is taken back: both runes stay spent, and you must make an ordinary move that gets out of check. If none exists, that is checkmate.
- **No one ends a turn in check because of a reaction.** If Rewind undoes a move that got out of check, that player must get out of check with a different move; if there was no other way out, Rewind can't be cast. Mirror Move needs a piece that could move that way itself; empowered, any piece but the king copies the move exactly, whatever rune made it possible (a jump with Warp Step, a flight with Illusion). It cannot give check, and Vengeance and Sacrificial Shield cannot expose a king, during the opponent's turn.

### Reactions and the response timer

Red-topped cards are reactions, played on your opponent's turn (one per turn). When you hold a reaction you can use right now, the game pauses at three moments and asks you:

- after your opponent draws, before they move (Temporal Anchor)
- right after your opponent plays a card (Blitz Counter)
- when your opponent tries to end their turn (Rewind, Mirror Move, Snare, Vengeance, and the traps Sacrificial Shield and Martyr)

Sacrificial Shield and Martyr are traps: nothing shows before the capture, so your opponent can't play around them. Once an enemy piece has captured one of yours, you spring the trap before their turn ends. The Shield destroys the capturer (empowered: every capturer that turn), and Martyr roots it.

You can play a card or press **Let it go**. If you don't answer within 20 seconds, the turn carries on. You can also play a reaction at any other moment during the opponent's turn.

Note: because the pause only happens when you hold a usable reaction, an attentive opponent can guess that you have one.

### Bots

The bot plays Black, draws, plays cards and reacts on your turn like a human would.

- **Easy** looks one move ahead, often plays a random move, and plays cards at random.
- **Medium** plays around its own hand. Every card has a "keep it for later" value, so it only spends a card when this turn gains more than saving it would. It plans whole turns (which card, when, and with which move), looks at your best reply, and counts on its own reaction cards as a safety net: a bot holding Rewind or Vengeance will accept risks a bot without them would not. With a full hand it uses cards more freely and discards its least useful ones.
- **Hard** does all of that, then thinks about your cards too. It knows all 60 runes, remembers which have been played, and works out how likely you are to hold each unseen one. Before committing to a plan it asks what each of those cards would do to it: a Rewind on its big capture, Vengeance after a trade, a Warp Step fork on your next turn. It then weighs those risks by their odds. It looks three moves ahead rather than two and knows when an active Sacrificial Shield makes a capture a bad trade. It also respects Armor of Fate: as long as that rune could still be in your deck or hand, it avoids moves that would let an armoured piece give checkmate.

Both strategic bots see only what a human would: their own hand, the board, the effects in play and the discard pile. They never peek at your hand or at the order of the deck.

With the 50 runes, in bot-versus-bot test matches of six games each, Medium beat Easy 6–0, Hard beat Medium 5–1 and Hard beat Easy 6–0. Each decision takes well under a second.

---

## Files

- `Engine.java` — the game itself, shared by the computer and the phone: chess rules, all 60 runes, the bots, the Rune Trials puzzles and their solver, the Kingdom's battles, tables and seats, and a small built-in web server. It is the referee: browsers only send requests, and every move and card is checked here.
- `KnightmareServer.java` — starts the engine (the file keeps its old name so your GitHub setup still works) on your computer and runs the bot self-test.
- `index.html` — the game page every player sees, in a browser or inside the app.
- `android/` — the Android Studio project. Its own code is just `MainActivity.java`, which starts the engine, shows the page, and stores your progress and decks in the app.
- `start.bat`, `start.sh` — compile and start the computer server.

## Adding a rune

All in `Engine.java`:

1. Add a `card(...)` line in the `static { ... }` block: a new id (e.g. `C51`), its school (`tr`, `sp`, `ti`, `de`, `pr`, `bi`, `si`, `fo`, `vo`, `bl`), rarity (`common`, `rare`, `ancient`), name, timing (`you` or `opp`), moment (`before`, `after`, `instead`, `react`), duration label, regular text, empowered text, and one prompt per target the player must click.
2. If it needs targets, add a `case` in `targetOk` saying which squares are valid. `resonant(me, id)` tells you whether it is empowered.
3. If it has a condition (e.g. "only after a capture"), add a `case` in `cond`.
4. Add its effect in `apply`, where `e` is true when it is empowered. Lasting effects use `put(...)` to add an effect; movement rules read effects in `pieceMoves`.
5. If its own action changes the board, add its id to `DIRECT` (it may never give checkmate directly) and `BOARD_CHANGING` (Temporal Anchor stops it). If it is an instead-of-move rune that keeps your move when empowered, add it to `EMP_KEEPS_MOVE`.
6. Give it a "keep it for later" value in `Bot.hold`, and its school's glyph and colour already come from the school.
7. Restart the server, and rebuild the app to put the new rune on the phone.

8. Give it practice puzzles too: `X("C51", 1)`, `X("C51", 2)` and `X("C51", 3)` in `Puzzles.practice()`, easy to hard. The solver check below covers them the same way (run it over `Adventure.PRACTICE` with the base rune removed from the hand).
9. Give it a Rune Trials puzzle: add a `P("C51")...` entry in the `Puzzles` class, in its school's place. A board is a list like `"Kg1 Rd1 Pf2 kg8 pf7"` (upper case White, lower case Black; P is a pawn). Goals are `mate`, `take:<square>` (remove the black piece that starts there), `queen`, or `survive` / `survive:<squares>`, with a number of turns. `script(...)` gives Black's opening actions (needed for reactions), `opp(...)` Black's runes, `deck(...)` and `discard(...)` your cards, and `attune(...)` makes your runes empowered. Then run the solver check (see below) to prove the puzzle needs its rune.

To check every puzzle, compile and run this small program next to the engine. It prints OK for each puzzle that can be won with its rune and cannot be won without it:

```java
public class Check { public static void main(String[] a) {
  for (Engine.Adventure.Puzzle p : Engine.Adventure.ALL.values()) {
    Engine.Game g = Engine.Adventure.build(p), h = Engine.Adventure.build(p); h.hands.get(0).remove(p.rune);
    boolean with = Engine.Adventure.wins(g, p, new Engine.Adventure.Budget(3_000_000), null);
    boolean without = Engine.Adventure.wins(h, p, new Engine.Adventure.Budget(3_000_000), null);
    System.out.println((with && !without ? "OK  " : "BAD ") + p.rune + " " + p.title);
  } } }
```

Keep `Engine.java` to Java 8 library calls (for example `new ArrayList<>()` rather than `List.of(...)`) so it still runs on older Android phones. The helpers `listOf`, `setOf`, `om` and `sm` at the top of the file cover the common cases.

## Playing over the internet later

This edition is built for one home network. To play with someone elsewhere, the same server can run on a rented cloud machine, or behind a tunnelling service, without code changes; you'd want to add passwords for rooms first.

## Adding a Kingdom chapter

- **Lessons** (Chapter 0) are puzzles in `Kingdom.LESSONS`, added with `L("t-...")`. `.dummy()` makes the opponent a training dummy whose king only shuffles aside.
- **Battles** go in the `Kingdom` class in `Engine.java`: `B("pr-b1", "pr", "easy")` with a title, a goal (as for puzzles), a turn limit (0 for none), and the enemy's pieces in lower case (your army is placed automatically). `opp(...)` and `deck(...)` give the enemy runes.
- **The story and the map** go in `index.html`, in the `KD` list: one entry per chapter with its places (`nodes`), each with a position on the map, its links, its kind (`story`, `shrine`, `battle`, `market`, `boss`), its scenes (`intro`, `outro`), and its reward (`gold` and `army`). Speakers are listed in `CAST`. Set `ready:true` to open the chapter. Its ending cinematic goes in `CINE` (also in `index.html`): a backdrop (`CBG`), the Guardian's figure (`CF`: colours, headgear, weapon, shield), and a `run` script that moves the actors with `tw` (tween any property: position, arm angles, lean, crouch, glow), `wait`, `rune` and `sigil` (show a rune being cast), `burst` and `spawn` (particles), `shake`, `flashS`, `hit` and `say` (subtitle).

## Roadmap

- **Phase 3 — Rune Trials (done):** 50 puzzles, 10 guardians, progress and deck codes, decks limited to discovered runes.
- **Kingdom (done):** all twelve chapters, the Dark King and Nightmare.
- **Alliance and War (done):** school drafts for 2v2, 3v3, 4v4 and War.
- **Later:** a game server on the internet. Its address goes in `HOME_SERVER` near the top of the lobby code in `index.html`; the first page then offers it with one tap.
- **Phase 4 — Online play:** host the server on the internet, with real accounts and sign-in. Progress and decks then live on the server, so they follow you anywhere and can't be edited by hand. Today they are kept on each device, and the progress code is the way to move them.
