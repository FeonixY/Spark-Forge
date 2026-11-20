# Versioned web interactions

The bridge publishes `protocolVersion: 2`, an interaction revision in `stateVersion`,
and a typed `interaction`. A revision changes when the active Input or actionable
constraints change. Cosmetic snapshots and translated prompt text do not invalidate
an otherwise legal command. Request IDs contain a per-session UUID.

```json
{
  "protocolVersion": 2,
  "stateVersion": 42,
  "interaction": {
    "requestId": "session-uuid:42",
    "version": 42,
    "kind": "payMana",
    "ready": true,
    "canConfirm": true,
    "canCancel": true,
    "legalCardIds": ["12", "18"],
    "playableCardIds": [],
    "selectedCardIds": [],
    "selectablePlayerIds": [],
    "sourceCardId": "27",
    "paymentPreview": {
      "sourceCardIds": ["12", "18"],
      "cost": "{1}{G}",
      "canAutoPay": true,
      "safeToAutomate": true
    },
    "policy": {"autoPay": "automatic", "control": "off", "passMode": "none"}
  }
}
```

Kinds include `waiting`, `priority`, `payMana`, `chooseTarget`, `attack`, `block`,
`mulligan`, `mulliganBottom`, `chooseStartingPlayer`, `select`, `yieldSuggestion`, and `decision`. `ready`
is gated on the Input finishing its initial display callbacks, not merely entering
InputProxy. Descriptors are captured on the EDT. Changed collections are retried;
a descriptor for an Input replaced during inspection is discarded.

Gameplay commands include `commandId`, `requestId`, and `stateVersion`:

```json
{"id":"play","cardId":"27","commandId":"client-uuid:1","requestId":"session-uuid:41","stateVersion":41}
```

Supported commands are `play`, `select`, `pass`/`ok`, `cancel`, `selectPlayer`,
`useMana`, `attack`, `block`, and `decide`. A block command carries the blocker
`cardId` and attacker `targetCardId`; an attack can carry a defender `player`.
These compound commands operate on the same captured Input. `useMana` carries
`color` W/U/B/R/G/C. Dialog answers retain `reqId`, `picks`, and `value`.

The bridge returns a separate event:

```json
{"status":"commandAck","commandId":"client-uuid:1","outcome":"accepted","reason":"","stateVersion":42}
```

`accepted` means the command was delivered to its validated Input, not that the
spell has resolved. Rejections include a user-facing reason. Completed results are
cached with bounded per-match history; duplicates in that history return the same
result. In-flight duplicates share completion. A dialog answer bypasses the input
worker because the command which opened it may be parked awaiting that answer.
The browser never retries gameplay commands automatically.

Policies are explicit messages, independent of gameplay requests:

```json
{"id":"policy","autoPay":"automatic","control":"off","passMode":"none"}
```

- `autoPay`: automatic / confirm / manual. Automatic confirmation uses cached
  engine payment information and is limited to ordinary land/mana-creature payments without X,
  life, non-mana spell costs, or non-tap/non-mana source costs. One automatic
  attempt per payment Input; selecting a source or pool shard disables that
  Input's automatic attempt. The engine's own payment lock remains in place.
- `control`: off / temporary / locked. Temporary expires on a phase transition.
  Full control disables auto payment and web/engine auto yields and enables
  supported Forge manual cost and pool choices.
- `passMode`: none / resolveAll / endTurn. Only confirms InputPassPriority, never
  dialog, targeting or combat inputs. Explicit phase stops take precedence.

`WebPriorityPolicy` preserves empty-stack main phases, affordable responses,
floating mana, explicit stops and Full Control. Other no-action windows and
responses to one's own stack automatically pass. Combat declarations and forced
decisions remain explicit. Desktop GUI defaults are unchanged.

The web controller permits starting a cast with missing resources. Payment
remains open until paid or cancelled. `playableCardIds` means a cast can start;
available-response scanning still checks actual costs and targets. Priority
descriptors also publish `canUndo` for the settings menu.

Automatic payment is scheduled 16ms after publishing its preview; automatic
priority uses 120ms. Visual timing belongs to the browser's presentation layer.

### Cast forecast

Before committing a drag, a browser may send
`{"id":"previewCast","requestId":"session:42","cardId":"27"}`.
The reply is a separate `status: "castPreview"` event carrying the same request
and card IDs, `available`, and `sourceCardIds`. It never consumes the Input or
executes payment. Only a visible, playable card in hand, graveyard, exile or
command at the same ready priority Input is eligible. Stale forecasts are discarded.

The forecast runs cost adjustment and the real mana solver under a temporary AI
controller scoped to the input worker using `Player.runWithControllerForCurrentThread`.
The game thread keeps its actual human controller throughout. Display estimates and
automatic payment use the same thread isolation. Ambiguous
spell choices, X, Phyrexian mana and additional/sacrifice costs retain the real
casting choice. The browser caches a forecast per request/card, highlights it
only inside the cast area, and clears it on cancellation or request change.

### Card face fields

Card references include `art` (artwork only), `manaCost`, `printedManaCost`,
`typeLine`, `rulesText`, `colors`, `producedManaColors`, `zone`, `loyalty` and optional `typeLineZh` /
`rulesTextZh`. Current `power` and `toughness` apply in all serialized zones;
vehicles also retain their printed stats. `fid` remains the gameplay identity.

`interaction.cardDisplay` maps visible viewer-owned card IDs to ordinary adjusted
`manaCost` estimates. Estimates never execute payment and omit choice-dependent
costs; the face cost remains the fallback. This data is captured on the EDT and
included in request revision checks. The client uses the same live fields for
hand, zone inspection, drag, stack and battlefield representations.

## Opening hand

`kind: "chooseStartingPlayer"` identifies the two-player play/draw Input without
matching localized labels. `startingPlayerChoice.reason` is `coinToss` for the
first game and `previousLoss` thereafter. `pass` selects play; `cancel` selects
draw. Confirmation behavior is shared with desktop through `InputConfirm`.

`kind: "mulligan"` adds typed opening-hand metadata:

```json
"mulligan": {"startingPlayer":"p1", "keepCount":5, "toBottom":2, "nextToBottom":3}
```

`keepCount` is the final hand size after keeping, `toBottom` is the pending
bottom count, and `nextToBottom` includes the consequence of another redraw,
accounting for a free first mulligan. `pass` keeps; `cancel` redraws.

For simplified web controllers, `LondonMulligan` defers bottom selection until
`keep()`: each redraw presents seven cards immediately. Keeping after paid
redraws opens `kind: "mulliganBottom"`, with `mulligan: {"toBottom":2}`.
`select` toggles a legal hand card; `canConfirm` becomes true at the exact count,
and `pass` completes selection. The browser exposes selection and confirmation.
It does not expose the engine's automatic-selection cancel shortcut.

Desktop and AI controllers retain their existing redraw behavior through the
default `deferMulliganTuckUntilKeep()` capability. The final London hand-size
penalty and library movement are still performed by Forge.

## Presentation history

Each snapshot may include a bounded, non-consuming journal:

```json
"presentation": {
  "streamId": "per-game-uuid",
  "sequence": 3,
  "manaEvents": true,
  "events": [
    {"sequence":1,"kind":"tap","player":"p1","card":{"fid":"12","name":"Forest","tapped":true}},
    {"sequence":2,"kind":"mana","player":"p1","mana":["G"],"card":{"fid":"12","name":"Forest"}},
    {"sequence":3,"kind":"cast","player":"p1","abilityId":27,"stackId":9,"isSpell":true,"targets":[],"card":{"fid":"18","name":"Grizzly Bears"}}
  ]
}
```

Kinds are `land`, `tap`, `mana`, `cast`, `resolve`, and `leaveStack`. Cast and stack-exit
events share `abilityId`; casts also carry a stack instance ID and public targets.
`resolve.fizzled` distinguishes failed resolution. A removal following resolution
does not play a second exit animation. Untaps use the regular snapshot.

`manaEvents: true` advertises actual production events. Each `mana` event groups
new pool units from one public source, preserving their colors and quantity:
`["G","G","U"]` means two green and one blue. Colorless is `"C"`. Tracking
uses unit identity so equal same-color mana is not collapsed. Existing pool
contents are baselined when the observer attaches. The browser uses these events
for animation; a plain tap does not imply mana production. Older journals without
the flag retain the legacy presentation fallback.

`WebPresentation` observes the game's event bus and freezes public card values at
event time, preserving short-lived stack changes even when GUI snapshots coalesce.
It never executes rules or payments. Hidden opponent cards are excluded. History
retains the last 128 entries; a new game receives a new stream ID.

The browser keeps the newest authoritative request separately from its displayed
board. It deduplicates sequence numbers, plays queued events, then displays the
latest snapshot. Command acknowledgements remain immediate. Gameplay input is
gated during playback. Initial/reconnect snapshots establish a baseline; missing
history, hidden tabs and reduced motion synchronize directly to current state.
Payment taps from the same player are grouped with their adjacent cast. Card
movement, all source taps and mana flights overlap; particles track the moving
card. A resolving permanent first reserves its actual DOM layout slot, then flies
there and becomes visible. Full Control and response requests remain engine-driven.

Legacy commands without commandId remain supported. Deploy the updated bridge
before publishing the updated browser, including its new JS/CSS files.

## Local verification

Build from the Spark-Forge directory (the Maven settings path is relative):

```bash
JAVA_HOME=/path/to/jdk17 mvn -B -pl forge-web -am package
java -Dspark.assetsDir=/path/to/Spark-Forge/forge-gui/ -Djava.awt.headless=true \
  -jar forge-web/target/forge-web-2.0.15-SNAPSHOT-shaded.jar 127.0.0.1 18999
```

Once the bridge reports that it is listening, use a Python environment with aiohttp:

```bash
python forge-web/tests/check_interactions.py ws://127.0.0.1:18999
```

This runs eight isolated scenarios, including two human controllers exchanging
Lightning Bolts. It checks automatic payment, cancellation/recasting, unpaid
casting, full-control payment and own-stack priority, releasing Full Control,
targeting, preserved opponent responses, duplicate results and stale requests.
The mulligan scenario redraws twice without intermediate bottom prompts, then
keeps five and verifies the selected two cards leave the hand.
The script refuses non-local endpoints.

`mvn -B -pl forge-web -am test` runs dependency-chain tests plus
`WebPriorityPolicyTest`, `WebEngineInteractionTest`, `WebMulliganTest` and
`WebPresentationTest` and `WebCastPreviewTest`, using real card scripts
and the real mana solver. Browser checks live in
`Spark-Web/tests/battle-interaction.test.cjs` and run with `npm run test:battle`.
