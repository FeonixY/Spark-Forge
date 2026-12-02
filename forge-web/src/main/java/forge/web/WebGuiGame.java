package forge.web;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import forge.LobbyPlayer;
import forge.deck.CardPool;
import forge.game.GameEntityView;
import forge.game.GameState;
import forge.game.GameView;
import forge.game.card.CardView;
import forge.game.player.DelayedReveal;
import forge.game.player.IHasIcon;
import forge.game.player.PlayerView;
import forge.player.PlayerZoneUpdate;
import forge.player.PlayerZoneUpdates;
import forge.game.spellability.SpellAbilityView;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.AbstractGuiGame;
import forge.interfaces.IGameController;
import forge.item.PaperCard;
import forge.localinstance.skin.FSkinProp;
import forge.trackable.TrackableCollection;
import forge.util.FSerializableFunction;
import forge.util.ITriggerEvent;

/**
 * IGuiGame implementation that bridges a single human player to a browser over
 * WebSocket. Outbound: every state change rebuilds the {@link GameViewSerializer}
 * JSON contract and pushes it to the {@link Sink}. Inbound: {@link #submitAction}
 * translates a browser {id, cardId} action into {@link IGameController} calls
 * (pass priority / play / select), mirroring how RemoteClientGuiGame feeds the
 * engine from network messages.
 *
 * <p>Blocking dialog decisions (confirm/getChoices/chooseEntity/option/input/
 * ability/amount) do a real browser round-trip: the game thread parks in
 * {@link #awaitDecision} on a {@link CompletableFuture} after publishing a
 * {@code decision} object in the pushed JSON; the WS thread (or the headless
 * auto-pilot) completes the future via {@link #answerDecision} /
 * {@link #answerPendingDefault}. A null completion means "use the caller's safe
 * default", which keeps the headless SmokeTest able to finish a whole game.
 * Priority / attackers / blockers flow separately through the Input framework
 * (updateButtons/showPromptMessage/setSelectables -> submitAction). Bulk decisions
 * assignCombatDamage/assignGenericAmount/order/manipulateCardList do a real browser
 * round-trip (successive picks / amount CSV) with a safe default on timeout. The
 * London mulligan tuck reuses the {@code select} protocol via
 * {@link #addMulliganTuckActions} (the Input framework issues no setSelectables there).
 * Sideboarding and semantic special decisions also make a real browser round trip.
 */
public class WebGuiGame extends AbstractGuiGame {

    /** Receives serialized GameView JSON snapshots. */
    public interface Sink { void onState(String json); }

    private final WebInteraction interaction = new WebInteraction(this);
    private volatile Sink sink;
    private volatile PlayerView humanView;
    private volatile WebPresentation presentation;
    private final AtomicLong playerResultSequence = new AtomicLong();
    private final AtomicLong revealSequence = new AtomicLong();
    private volatile WebHandKnowledge handKnowledge;
    private volatile WebLibraryKnowledge libraryKnowledge;
    private forge.game.Game presentationGame;

    // Latest interaction state, folded into the "prompt"/"actions" of each push.
    private volatile String promptText = "";
    private volatile boolean okEnabled = false, cancelEnabled = false;
    private volatile String okLabel = "OK", cancelLabel = "Cancel";

    // Serializes inbound actions off the WS thread and onto a dedicated worker,
    // so engine callbacks never run on the network thread. Daemon so a lingering
    // session never keeps the JVM alive.
    private final ExecutorService inputExec =
            Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "web-input");
                t.setDaemon(true);
                return t;
            });

    // Builds+sends the JSON snapshot OFF the caller thread. Crucial: state callbacks
    // (updateButtons/showPromptMessage/updateCards...) run on the single shared Swing EDT,
    // and building the full GameView JSON there would hog the EDT — under back-to-back games
    // that starves the very input-registration the EDT must also do, so selects start failing.
    // Handing serialization to this per-connection thread keeps the EDT free and input
    // registration prompt. Single-thread => frames stay ordered.
    private final ExecutorService pushExec =
            Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "web-push");
                t.setDaemon(true);
                return t;
            });
    private final AtomicBoolean statePushQueued = new AtomicBoolean();
    private volatile boolean stopped = false;

    // Monotonic id bumped whenever a fresh "your turn to act" prompt appears,
    // letting an auto-pilot client answer each prompt exactly once.
    private final AtomicInteger inputEpoch = new AtomicInteger();

    // ---- "input ready" latch (event-driven select delivery) ----
    // Forge sets up its next Input on the EDT a beat AFTER it pushes the "you may act"
    // frame; a select/selectPlayer that lands in that window hits a stale/absent input and
    // is silently dropped. Rather than blind-poll a fixed window, we signal this monitor
    // from every Input.showMessage callback (updateButtons/showPromptMessage/setSelectables)
    // and have inbound actions park on it and retry the instant a fresh input appears.
    private final Object inputReadyMon = new Object();
    private volatile long inputReadyTick = 0;
    /** Ceiling for waiting out the input-registration race before giving up a select. */
    private static final long SELECT_TIMEOUT_MS = 2500;

    private void signalInputReady() {
        synchronized (inputReadyMon) { inputReadyTick++; inputReadyMon.notifyAll(); }
    }
    /** Block up to {@code ms} for the next input-ready signal (or a spurious wakeup). */
    private void waitInputReady(long ms) {
        synchronized (inputReadyMon) {
            try { inputReadyMon.wait(ms); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    private record ChoiceContext(String operation, String api, CardView source, Map<String,String> details) {}
    private volatile ChoiceContext choiceContext;
    @Override public DecisionScope beginDecision(String operation, String api, CardView source, Map<String,String> details) {
        ChoiceContext previous = choiceContext;
        choiceContext = new ChoiceContext(operation, api, source, Map.copyOf(details));
        return () -> choiceContext = previous;
    }
    Map<String, Object> decisionContext() {
        ChoiceContext c = choiceContext;
        if (c == null) return Map.of();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("operation", c.operation()); result.put("api", c.api());
        String browser = c.operation();
        if("target".equals(c.operation())) {
            browser="cards";result.put("targeting",true);
            result.put("sourceAbilityId",Integer.parseInt(c.details().get("SourceAbilityId")));
        }
        switch (c.api()) {
            case "TwoPiles", "MultiplePiles": browser = "pile".equals(c.operation()) ? "pile" : "split"; break;
            case "Mutate": browser = "mutate"; break;
            default: break;
        }
        if ("Library".equals(c.details().get("Destination")) && (c.details().containsKey("LibraryPosition") || c.details().containsKey("LibraryPositionAlternative"))
                && ("optional".equals(c.operation()) || "binary".equals(c.operation()))) browser = "position";
        result.put("browser", browser);
        if (!c.details().isEmpty()) {
            Map<String, Object> details = new LinkedHashMap<>(c.details());
            if ("manaProduction".equals(browser)) {
                details.put("manaProduction", true);
                for (String key : List.of("manaAmount", "step", "steps", "sourceAbilityId"))
                    if (c.details().containsKey(key)) details.put(key, Integer.parseInt(c.details().get(key)));
                if (c.details().containsKey("chosen")) details.put("chosen", Json.parse(c.details().get("chosen")));
                if (c.details().containsKey("different")) details.put("different", Boolean.parseBoolean(c.details().get("different")));
            }
            result.put("details", details);
        }
        if (c.source() != null && c.source().canBeShownTo(humanView)) {
            Map<String,Object> source=new LinkedHashMap<>(GameViewSerializer.visibleCardRef(c.source(),humanView));
            if("target".equals(c.operation()))source.put("stackKind",c.details().get("StackKind"));
            result.put("sourceCard",source);
        }
        return result;
    }

    /** Visible contents are separate from legal choices. Search permissions are
     * granted by the engine's DelayedReveal, never inferred from a browser request. */
    Map<String,Object> cardSelectionContext(List<CardView> choices, DelayedReveal reveal) {
        record Scope(ZoneType zone, PlayerView owner) {}
        Set<Scope> scopes = new LinkedHashSet<>();
        for (CardView card : choices) scopes.add(new Scope(card.getZone(),card.getOwner()));
        if (reveal != null) for (ZoneType zone : reveal.getZone()) scopes.add(new Scope(zone,reveal.getOwner()));
        List<PlayerView> players = new ArrayList<>(); if (getGameView()!=null) for (PlayerView player : getGameView().getPlayers()) players.add(player);
        List<Map<String,Object>> groups = new ArrayList<>();
        for (Scope scope : scopes) {
            ZoneType zone=scope.zone();PlayerView owner=scope.owner();
            if (owner == null || zone == null || !List.of(ZoneType.Hand,ZoneType.Library,ZoneType.Graveyard,ZoneType.Battlefield,ZoneType.Exile,ZoneType.Command,ZoneType.Sideboard).contains(zone)) continue;
            Map<Integer,CardView> authorized = new LinkedHashMap<>();
            for (CardView card : owner.getCards(zone)) if (card.canBeShownTo(humanView)) authorized.put(card.getId(),card);
            for (CardView card : choices) if (card.getZone()==zone && owner.equals(card.getOwner()) && card.canBeShownTo(humanView)) authorized.put(card.getId(),card);
            if (reveal != null) for (CardView card : reveal.getCards())
                if (card.getZone()==zone && owner.equals(card.getOwner()) && card.canBeShownTo(humanView)) authorized.put(card.getId(),card);
            List<Map<String,Object>> visible = new ArrayList<>();
            for (CardView card : authorized.values()) visible.add(GameViewSerializer.visibleCardRef(card,humanView));
            groups.add(Map.of("zone",zone.name(),"owner",GameViewSerializer.playerId(owner,players),"ownerName",owner.getName(),"cards",List.copyOf(visible)));
        }
        return groups.isEmpty() ? Map.of() : groups.size()==1 ? groups.get(0) : Map.of("groups",List.copyOf(groups));
    }

    // ---- dialog-decision round-trip state ----
    /** Answer from the browser: chosen option indices and/or a raw value (number/text/CSV). */
    public record Answer(int[] picks, String value) {}

    private static final class Decision {
        final long reqId;
        final Map<String, Object> descriptor;
        final CompletableFuture<Answer> future = new CompletableFuture<>();
        Decision(long reqId, Map<String, Object> descriptor) {
            this.reqId = reqId;
            this.descriptor = descriptor;
        }
    }

    private final AtomicLong reqSeq = new AtomicLong();
    private volatile Decision pending;
    /** 0 = wait forever (default, so a real human is never cut off). >0 = ms before falling back. */
    private volatile long decisionTimeoutMs = 0;

    // ---- between-games sideboard round-trip (no GameView; own frame) ----
    /** Non-null while a sideboard prompt is outstanding; pushState re-sends it verbatim. */
    private volatile String sideboardFrame;
    private volatile long sideboardReqId = -1;
    private volatile CompletableFuture<int[]> sideboardFuture;

    public void setSink(Sink s) { this.sink = s; pushState(); }
    public PlayerView getHumanView() { return humanView; }
    public boolean isOkEnabled() { return okEnabled; }
    public int getInputEpoch() { return inputEpoch.get(); }
    public void setDecisionTimeoutMs(long ms) { this.decisionTimeoutMs = ms; }
    public boolean hasPendingDecision() { return pending != null; }
    public long pendingReqId() { Decision d = pending; return d == null ? -1 : d.reqId; }

    /** First currently-selectable card id (for auto-pilot / forced selections), or null. */
    public String firstSelectableCardId() {
        for (CardView cv : selectableSnapshot()) return String.valueOf(cv.getId());
        return null;
    }

    // ------------------------------------------------------------------
    // Outbound: build + push the JSON contract
    // ------------------------------------------------------------------

    public String buildJson() {
        GameView gv = getGameView();
        PlayerView you = humanView != null ? humanView : getCurrentPlayer();
        Map<String, Object> root = GameViewSerializer.toMap(gv, you, promptText, buildActions());
        WebHandKnowledge knowledge = handKnowledge;
        if (knowledge != null) knowledge.enrich(root, you);
        WebLibraryKnowledge library = libraryKnowledge;
        if (library != null) library.enrich(root, you);
        Decision d = pending;
        if (d != null) {
            root.put("decision", d.descriptor);
        }
        WebInteraction.Snapshot request = interaction.snapshot();
        root.put("protocolVersion", 2);
        root.put("stateVersion", request.version());
        root.put("interaction", request.descriptor());
        WebPresentation visuals = presentation;
        if (visuals != null) root.put("presentation", visuals.snapshot());
        // Action labels remain available for older renderers; modern clients use the request.
        if (!Boolean.TRUE.equals(request.descriptor().get("ready")) || pending != null) root.put("actions", List.of());
        return Json.write(root);
    }

    Map<String, Object> pendingDescriptor() { Decision d = pending; return d == null ? null : d.descriptor; }
    boolean isCancelEnabled() { return cancelEnabled; }
    String okButtonLabel() { return okLabel; }
    String cancelButtonLabel() { return cancelLabel; }
    String prompt() { return promptText; }
    void executeInput(Runnable action) {
        if (!stopped) try { inputExec.execute(action); } catch (java.util.concurrent.RejectedExecutionException ignored) { }
    }
    void pushInteractionState() { enqueueStatePush(); }

    // Snapshots describe the latest state. Keep at most one pending build while
    // the writer is busy; the presentation journal retains ordered game events.
    private void enqueueStatePush() {
        if (sink == null || stopped || !statePushQueued.compareAndSet(false, true)) return;
        try {
            pushExec.execute(() -> {
                statePushQueued.set(false);
                if (!stopped) doPush();
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            statePushQueued.set(false);
        }
    }
    void sendInteractionEvent(Map<String, Object> event) {
        if (sink != null && !stopped) try { pushExec.execute(() -> {
            Sink s = sink; if (s != null && !stopped) s.onState(Json.write(event));
        }); } catch (java.util.concurrent.RejectedExecutionException ignored) { }
    }
    public void submitCommand(Map<String, Object> command) { interaction.submit(command); }
    public void setInteractionPolicy(Map<String, Object> policy) { interaction.setPolicy(policy); }
    public void previewCast(Map<String, Object> message) { interaction.previewCast(message); }
    @Override public boolean isFullControlEnabled() { return interaction.fullControl(); }
    @Override public boolean usesSimplifiedInteraction() { return true; }
    @Override public boolean requiresCardSelectionConfirmation() { return true; }

    @Override public boolean shouldAutoPassPriority(PlayerView turnPlayer, forge.game.phase.PhaseType phase,
            boolean stackEmpty, boolean ownStack, boolean hasActions, boolean floatingMana) {
        boolean mine = humanView != null && humanView.equals(turnPlayer);
        return WebPriorityPolicy.shouldPass(interaction.fullControl(), isExplicitStop(turnPlayer, phase),
                floatingMana, mine, phase, stackEmpty, ownStack, hasActions);
    }
    @Override public void onInputReady(forge.gamemodes.match.input.Input input) { interaction.inputReady(input); }

    // Hand serialization+send to the per-connection push thread so the calling thread —
    // usually the shared Swing EDT running a state callback — returns immediately and stays
    // free to register the next input. Never build the (heavy) JSON on the EDT.
    private void pushState() {
        interaction.requestRefresh();
        enqueueStatePush();
    }

    // Synchronized so the single push thread's writes never interleave (well-formed frames).
    private synchronized void doPush() {
        Sink s = sink;
        if (s == null) return;
        try {
            // While a sideboard prompt is outstanding there is no live GameView to
            // serialize; keep re-sending the sideboard frame so any stray push (or a
            // reconnect) still shows the sideboard screen rather than a blank board.
            String sb = sideboardFrame;
            WebPresentation visuals=presentation;
            long through=visuals==null?0:visuals.sequence();
            s.onState(sb != null ? sb : buildJson());
            if(sb==null&&visuals!=null)visuals.acknowledge(through);
        } catch (Exception e) {
            System.err.println("[WebGuiGame] push failed: " + e);
        }
    }

    /** Derive browser actions from the current buttons + selectable cards. */
    private List<Map<String, Object>> buildActions() {
        List<Map<String, Object>> actions = new ArrayList<>();
        if (okEnabled) {
            // Reflect the engine's real OK label when it carries meaning ("Auto" for
            // mana auto-pay, "Keep" for mulligan, "OK" to end combat), else the default
            // "pass priority" wording. Lets the browser button read correctly per phase.
            String ok = (okLabel != null && !okLabel.isBlank() && !okLabel.equalsIgnoreCase("OK"))
                    ? okLabel : "过优先权 / OK";
            actions.add(action("pass", ok, null));
        }
        if (cancelEnabled) {
            actions.add(action("cancel", cancelLabel == null ? "取消" : cancelLabel, null));
        }
        // Selectable cards -> play/select actions.
        PlayerView you = humanView;
        java.util.Set<Integer> handIds = new java.util.HashSet<>();
        if (you != null && you.getHand() != null) {
            for (CardView cv : you.getHand()) handIds.add(cv.getId());
        }
        for (CardView cv : selectableSnapshot()) {
            String name = cv.getCurrentState() != null ? cv.getCurrentState().getName() : cv.getName();
            if (handIds.contains(cv.getId())) {
                actions.add(action("play", "使用 " + name, String.valueOf(cv.getId())));
            } else {
                actions.add(action("select", name, String.valueOf(cv.getId())));
            }
        }
        addMulliganTuckActions(actions, you);
        return actions;
    }

    /**
     * London mulligan tuck step: {@code InputLondonMulligan} does NOT call
     * {@code setSelectables}, so the browser would otherwise have no labeled way to
     * choose <em>which</em> cards go to the bottom of the library — only the "Auto"
     * (cancel) button, which forces Forge to pick the first N. When the engine is in
     * the mulligan-return phase ({@code GameView.isMulligan()}), surface each hand card
     * as a plain {@code select} action so a click routes through
     * {@code doAction("select") -> IGameController.selectCard -> onCardSelected}, which
     * toggles that card into the tuck set. {@link #isHighlighted} reflects the cards the
     * engine has already flagged as picked (by id), so the label flips between add/remove.
     * Uses only the existing {@code select} protocol; no new browser message is required.
     */
    private void addMulliganTuckActions(List<Map<String, Object>> actions, PlayerView you) {
        GameView gv = getGameView();
        if (gv == null || !gv.isMulligan()) return;
        if (you == null || you.getHand() == null) return;
        for (CardView cv : you.getHand()) {
            String name = cv.getCurrentState() != null ? cv.getCurrentState().getName() : cv.getName();
            boolean picked = isHighlighted(cv);
            String label = (picked ? "取消放回：" : "放回牌库底：") + name;
            actions.add(action("select", label, String.valueOf(cv.getId())));
        }
    }

    private static Map<String, Object> action(String id, String label, String cardId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("label", label);
        if (cardId != null) m.put("cardId", cardId);
        return m;
    }

    // Track selectable CardViews (AbstractGuiGame keeps the set privately, so we mirror ids).
    private final java.util.Set<Integer> selectableIds = ConcurrentHashMap.newKeySet();

    private List<CardView> selectableSnapshot() {
        List<CardView> out = new ArrayList<>();
        GameView gv = getGameView();
        if (gv == null || selectableIds.isEmpty()) return out;
        for (Integer id : selectableIds) {
            CardView cv = findCard(id);
            if (cv != null) out.add(cv);
        }
        return out;
    }

    /**
     * Tear down this session's match: detach the sink, unblock any parked decision,
     * concede so the Forge game thread ends, then stop the input worker. Safe to call
     * on WS close or when the connection starts a new game.
     */
    public void stop() {
        if (stopped) return;
        stopped = true;
        sink = null;                 // no more sends to a closed connection
        answerPendingDefault();      // unblock a parked awaitDecision
        signalInputReady();          // wake any select/selectPlayer parked on the input-ready latch
        CompletableFuture<int[]> sf = sideboardFuture; // unblock a parked sideboard()
        if (sf != null) sf.complete(null);
        try {
            final IGameController c = firstController();
            inputExec.submit(() -> { try { if (c != null) c.concede(); } catch (Exception ignored) {} });
        } catch (Exception ignored) {}
        inputExec.shutdown();        // run the queued concede, then stop accepting work
        interaction.stop();
        pushExec.shutdownNow();      // drop any pending frame builds for this closed connection
    }

    public boolean isStopped() { return stopped; }

    IGameController firstController() {
        IGameController c = getGameController(humanView);
        return c != null ? c : getGameController();
    }

    // ------------------------------------------------------------------
    // Inbound: browser action -> engine
    // ------------------------------------------------------------------

    /** Feed a browser action into the engine. Runs asynchronously on the input worker. */
    public void submitAction(final String id, final String cardId) {
        if (stopped) return;
        inputExec.submit(() -> {
            try {
                doAction(id, cardId);
            } catch (Exception e) {
                System.err.println("[WebGuiGame] action '" + id + "' failed: " + e);
            }
        });
    }

    /**
     * Browser selected a player entity (attack target / spell target / defender choice).
     * {@code token} is a player handle: {@code "you"}, {@code "opp"}, or {@code "p1"/"p2"}
     * (the same ids GameViewSerializer emits). Routes to
     * {@code IGameController.selectPlayer}, which the active input (InputAttack /
     * InputSelectTargets / ...) interprets. Runs on the input worker.
     */
    public void submitSelectPlayer(final String token) {
        if (stopped) return;
        inputExec.submit(() -> {
            try {
                final PlayerView pv = resolvePlayer(token);
                if (pv == null) { System.err.println("[WebGuiGame] selectPlayer unresolved: " + token); return; }
                // selectPlayer() returns void and, on a TARGETING input (InputSelectTargets),
                // onPlayerSelected TOGGLES the player as a target — so re-sending is unsafe (it can
                // toggle a chosen target back off). We therefore send EXACTLY ONCE, but only after
                // the player-choosing input is actually live. The race the coordinator hit is a
                // too-early send (the input isn't registered yet, so the click is dropped), so we
                // park on the input-ready latch until the targeting/defender prompt is showing, then
                // send a single time. isSelecting() is false for a players-only target (Lightning
                // Bolt with no creatures -> empty card selectables), so we also accept the prompt as
                // the readiness signal (en-US: "...Select any target" / "...target..."/"defender").
                final long deadline = System.currentTimeMillis() + SELECT_TIMEOUT_MS;
                boolean ready = false;
                while (!stopped && System.currentTimeMillis() < deadline) {
                    if (targetInputReady()) { ready = true; break; }
                    waitInputReady(100);
                }
                IGameController ctrl = firstController();
                if (ctrl != null) ctrl.selectPlayer(pv, null);
                System.out.println("[WebGuiGame] selectPlayer " + token + " (pv=" + pv.getId()
                        + ") sent; inputReady=" + ready);
            } catch (Exception e) {
                System.err.println("[WebGuiGame] selectPlayer '" + token + "' failed: " + e);
            }
        });
    }

    /**
     * Browser's between-games decision after a game ends: continue to the next game of
     * the match ({@code cont=true}) or quit the match. Forge blocks the match on this
     * for human players (HostedMatch does not auto-advance when a human is present), so
     * without it G2 never starts. Sideboard is a keep-deck stub, so continue replays the
     * same deck. Runs on the input worker.
     */
    public void submitNextGame(final boolean cont) {
        if (stopped) return;
        inputExec.submit(() -> {
            try {
                IGameController ctrl = firstController();
                if (ctrl != null) {
                    ctrl.nextGameDecision(cont
                            ? forge.gamemodes.match.NextGameDecision.CONTINUE
                            : forge.gamemodes.match.NextGameDecision.QUIT);
                }
            } catch (Exception e) {
                System.err.println("[WebGuiGame] nextGame failed: " + e);
            }
        });
    }

    /**
     * True when an input that accepts a player selection is live: a card-target selection
     * (InputSelectTargets with card options -> isSelecting()), or — since a players-only
     * target sets an empty card list — the current prompt asks for a target/defender.
     * Used to hold a selectPlayer until the input is registered (en-US prompts).
     */
    private boolean targetInputReady() {
        var input = interaction.currentInput();
        return input instanceof forge.gamemodes.match.input.InputSelectTargets
                || input instanceof forge.gamemodes.match.input.InputAttack;
    }

    /** Map a browser player token ("you"/"opp"/"p1"/"p2") to a PlayerView. */
    PlayerView resolvePlayer(String token) {
        if (token == null) return null;
        GameView gv = getGameView();
        List<PlayerView> players = new ArrayList<>();
        if (gv != null && gv.getPlayers() != null) {
            for (PlayerView pv : gv.getPlayers()) players.add(pv);
        }
        if ("you".equalsIgnoreCase(token)) return humanView;
        if ("opp".equalsIgnoreCase(token)) {
            for (PlayerView pv : players) {
                if (humanView == null || pv.getId() != humanView.getId()) return pv;
            }
            return null;
        }
        if (token.length() >= 2 && (token.charAt(0) == 'p' || token.charAt(0) == 'P')) {
            try {
                int idx = Integer.parseInt(token.substring(1)) - 1;
                if (idx >= 0 && idx < players.size()) return players.get(idx);
            } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    private void doAction(String id, String cardId) {
        IGameController ctrl = getGameController(humanView);
        if (ctrl == null) ctrl = getGameController();
        if (ctrl == null) {
            System.err.println("[WebGuiGame] no controller for action " + id);
            return;
        }
        switch (id == null ? "" : id) {
            case "pass": case "ok":
                ctrl.selectButtonOk();
                break;
            case "cancel": case "endturn":
                ctrl.selectButtonCancel();
                break;
            case "concede":
                ctrl.concede();
                break;
            case "play": case "select": {
                CardView cv = cardId == null ? null : findCard(Integer.parseInt(cardId));
                if (cv != null) {
                    // Event-driven delivery: selectCard fails when the target Input (InputPassPriority
                    // / InputAttack / InputBlock / InputSelectTargets) isn't the active one yet — Forge
                    // registers it on the EDT a beat after publishing "you may act". Instead of a fixed
                    // poll window (too short on a loaded server), we retry the instant a fresh input
                    // appears (signalInputReady) and keep going up to a generous ceiling. onCardSelected
                    // only returns false when it changed NOTHING, so retrying can never double-apply.
                    boolean ok = false;
                    final long deadline = System.currentTimeMillis() + SELECT_TIMEOUT_MS;
                    while (!ok && !stopped && System.currentTimeMillis() < deadline) {
                        ok = ctrl.selectCard(cv, null, null);
                        if (ok) break;
                        waitInputReady(120); // wake immediately on the next input-ready signal
                        CardView cv2 = findCard(Integer.parseInt(cardId)); // tracker may swap the view
                        if (cv2 != null) cv = cv2;
                    }
                    System.out.println("[WebGuiGame] select id=" + cardId + " name="
                            + (cv.getCurrentState()!=null?cv.getCurrentState().getName():cv.getName())
                            + " -> selectCard=" + ok);
                } else {
                    System.err.println("[WebGuiGame] card not found: " + cardId);
                }
                break;
            }
            default:
                System.err.println("[WebGuiGame] unknown action: " + id);
        }
    }

    /** Locate a CardView by Forge id across all visible zones + the stack. */
    CardView findCard(int id) {
        GameView gv = getGameView();
        if (gv == null || gv.getPlayers() == null) return null;
        for (PlayerView pv : gv.getPlayers()) {
            for (ZoneType z : ZoneType.values()) {
                var coll = pv.getCards(z);
                if (coll == null) continue;
                for (CardView cv : coll) if (cv.getId() == id) return cv;
            }
        }
        if (gv.getStack() != null) {
            for (var si : gv.getStack()) {
                CardView cv = si.getSourceCard();
                if (cv != null && cv.getId() == id) return cv;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Dialog-decision round-trip (game thread parks; WS/auto-pilot answers)
    // ------------------------------------------------------------------

    /**
     * Publish a decision request and block the game thread until it is answered.
     * IMPORTANT: {@code future.get()} is called with NO lock held, and the
     * completing side ({@link #answerDecision}) takes no lock either, so there is
     * no deadlock against the {@code synchronized pushState()}.
     *
     * @return the browser's {@link Answer}, or {@code null} if it timed out or was
     *         answered with "use default" — the caller then applies a safe default.
     */
    private Answer awaitDecision(Map<String, Object> descriptor) {
        long id = reqSeq.incrementAndGet();
        descriptor.put("reqId", id);
        Decision d = new Decision(id, descriptor);
        pending = d;
        pushState(); // browser now sees root.decision
        Answer ans = null;
        try {
            long t = decisionTimeoutMs;
            ans = (t > 0) ? d.future.get(t, TimeUnit.MILLISECONDS) : d.future.get();
        } catch (Exception e) {
            // timeout / interrupt -> caller default
        } finally {
            if (pending == d) pending = null;
        }
        pushState(); // clear the decision from the view
        return ans;
    }

    /** Complete a pending decision from the browser. Safe from any thread. */
    public void answerDecision(long reqId, int[] picks, String value) {
        Decision d = pending;
        if (d != null && d.reqId == reqId) {
            WebDecisionValidator.validate(d.descriptor, picks, value);
            d.future.complete(new Answer(picks, value));
        }
    }

    /** Inbound {id:"decide"} entry from the WS server. */
    public void submitDecision(long reqId, int[] picks, String value) {
        answerDecision(reqId, picks, value);
    }

    /** Headless auto-pilot: answer the pending decision with the caller's default. */
    public void answerPendingDefault() {
        Decision d = pending;
        if (d != null) {
            d.future.complete(null); // null Answer -> each method falls back to its default
        }
    }

    // ---- descriptor builders ----

    @Override
    public List<List<CardView>> divideCardsIntoPiles(List<CardView> cards, int count) {
        if (count < 1) throw new IllegalArgumentException("至少需要一堆");
        List<List<CardView>> result = new ArrayList<>();
        for (int i = 0; i < count; i++) result.add(new ArrayList<>());
        if (cards.isEmpty()) return result;
        Map<String,Object> d = baseDesc("split", "分堆", "将下方的所有牌拖入上方的牌堆。", 0, cards.size(), false, false);
        d.put("browser", "split"); d.put("pileCount", count); d.put("options", optsFrom(cards, null));
        Answer answer = awaitDecision(d);
        if (answer == null) { result.get(0).addAll(cards); return result; }
        String[] destinations = answer.value().split(",");
        for (int i = 0; i < cards.size(); i++) result.get(Integer.parseInt(destinations[i].trim())).add(cards.get(i));
        return result;
    }

    @Override
    public LibraryArrangement arrangeLibraryCards(List<CardView> cards, boolean surveil) {
        if (cards.isEmpty()) return new LibraryArrangement(List.of(), List.of());
        Map<String, Object> d = baseDesc("partition", surveil ? "刺探" : "占卜",
                "选择每张牌的去向，并安排留在牌库顶的牌的抽取顺序。", 0, cards.size(), false, false);
        d.put("destination", surveil ? "graveyard" : "bottom");
        d.put("options", optsFrom(cards, null));
        Answer answer = awaitDecision(d);
        if (answer == null) return new LibraryArrangement(new ArrayList<>(cards), List.of());
        List<CardView> top = new ArrayList<>(), other = new ArrayList<>();
        for (int idx : answer.picks()) top.add(cards.get(idx));
        if (answer.value() != null && !answer.value().isBlank())
            for (String token : answer.value().split(",")) other.add(cards.get(Integer.parseInt(token)));
        return new LibraryArrangement(top, other);
    }

    private Map<String, Object> baseDesc(String type, String title, String prompt,
                                         int min, int max, boolean optional, boolean numeric) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("type", type);
        d.put("title", title == null ? "" : title);
        d.put("prompt", prompt == null ? "" : prompt);
        d.put("min", min);
        d.put("max", max);
        d.put("optional", optional);
        d.put("numeric", numeric);
        d.putAll(decisionContext());
        return d;
    }

    private List<Map<String, Object>> optsFromStrings(List<String> items) {
        List<Map<String, Object>> o = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("idx", i);
            m.put("label", items.get(i) == null ? "" : items.get(i));
            o.add(m);
        }
        return o;
    }

    private List<Map<String, Object>> optsFrom(List<?> items, Function<Object, String> label) {
        List<Map<String, Object>> o = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            Object it = items.get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("idx", i);
            m.put("label", label != null ? label.apply(it) : labelFor(it));
            if (it instanceof CardView cv) {
                Map<String,Object> ref=GameViewSerializer.visibleCardRef(cv,humanView);
                boolean visible=cv.canBeShownTo(humanView)&&cv.canFaceDownBeShownTo(humanView);
                if(visible) {
                    m.put("cardId",ref.get("id"));m.put("img",ref.get("img"));m.put("imgen",ref.get("imgen"));
                } else m.put("label","未知牌");
                m.put("card",ref);
                if (cv.getOwner() != null) m.put("zoneOwner", cv.getOwner().getName());
            }
            if (it instanceof SpellAbilityView sa && !sa.isSpell()) {
                var source = sa.getHostCard();
                Map<String,Object> ability = source == null ? new LinkedHashMap<>() : GameViewSerializer.visibleCardRef(source,humanView);
                boolean visible = source != null && source.canBeShownTo(humanView) && source.canFaceDownBeShownTo(humanView);
                ability.put("stackKind", sa.isTrigger() ? "triggered" : "activated");
                ability.put("abilityId", String.valueOf(sa.getId()));
                if (visible) ability.put("note", sa.getDescription());
                else m.put("label", "未知来源的异能");
                m.put("ability", ability);
                if ("dungeonRoom".equals(decisionContext().get("browser")) && visible) {
                    m.put("roomName", choiceContext.details().get("RoomName." + sa.getId()));
                }
            }
            if(it instanceof forge.game.spellability.StackItemView item) {
                Map<String,Object> ref=new LinkedHashMap<>(GameViewSerializer.visibleCardRef(item.getSourceCard(),humanView));
                ref.put("stackId",String.valueOf(item.getId()));ref.put("presentationAbility",item.getAbilityId());
                ref.put("stackKind",item.isAbility()?(item.isTrigger()?"triggered":"activated"):"spell");
                ref.put("note",item.getText());m.put("card",ref);m.put("cardId",ref.get("id"));
                m.put("target",Map.of("kind","stack","stackId",String.valueOf(item.getId()),"abilityId",item.getAbilityId()));
                if(item.isAbility())m.put("ability",ref);
            }
            if (it instanceof forge.card.MagicColor.Color color) {
                m.put("symbol", color.getShortName()); m.put("label", color.getTranslatedName());
            } else if (it instanceof forge.game.mana.Mana mana) {
                m.put("symbol", forge.card.MagicColor.toShortString(mana.getColor()));
            } else if (it instanceof forge.game.card.CardFaceView face) {
                m.put("faceName", face.getName()); m.put("label", face.getTranslatedName());
                if ("dungeon".equals(decisionContext().get("browser"))) {
                    var art = GameViewSerializer.resolveImage(face.getName(), 0);
                    m.put("cardId",art.id);m.put("img",art.img);m.put("imgen",art.imgen);
                }
            } else if (it instanceof PlayerView player) {
                m.put("entityId", player.getId());
                List<PlayerView> players = new ArrayList<>();
                if (getGameView() != null) for (PlayerView view : getGameView().getPlayers()) players.add(view);
                m.put("playerId", GameViewSerializer.playerId(player, players));
                m.put("life", player.getLife());
            }
            o.add(m);
        }
        return o;
    }

    private String labelFor(Object o) {
        if (o instanceof CardView cv) {
            var s = cv.getCurrentState();
            return s != null ? s.getName() : cv.getName();
        }
        if (o instanceof SpellAbilityView sa) {
            String s = sa.getDescription();
            return (s == null || s.isEmpty()) ? sa.toString() : s;
        }
        if (o instanceof GameEntityView g) {
            return g.getName();
        }
        return String.valueOf(o);
    }

    // ------------------------------------------------------------------
    // IGuiGame / AbstractGuiGame overrides — state push
    // ------------------------------------------------------------------

    @Override
    protected void updateCurrentPlayer(PlayerView player) { pushState(); }

    @Override
    public void setGameController(PlayerView player, IGameController controller) {
        super.setGameController(player, controller);
        configureWebController(controller);
    }

    @Override
    public void setOriginalGameController(PlayerView player, IGameController controller) {
        super.setOriginalGameController(player, controller);
        configureWebController(controller);
    }

    private void configureWebController(IGameController controller) {
        if (controller instanceof forge.player.PlayerControllerHuman human) {
            var yields = human.getYieldController();
            // Per-controller overrides: the web policy owns automated priority. Do not
            // inherit a desktop user's saved yields or sleeps into an online session.
            yields.setPref(forge.localinstance.properties.ForgePreferences.FPref.YIELD_AUTO_PASS_NO_ACTIONS, "false");
            yields.setPref(forge.localinstance.properties.ForgePreferences.FPref.YIELD_DECLINE_SCOPE_STACK_YIELD, "NEVER");
            yields.setPref(forge.localinstance.properties.ForgePreferences.FPref.YIELD_DECLINE_SCOPE_NO_ACTIONS, "NEVER");
            yields.setPref(forge.localinstance.properties.ForgePreferences.FPref.YIELD_SKIP_PHASE_DELAY, "true");
            yields.setPref(forge.localinstance.properties.ForgePreferences.FPref.YIELD_SKIP_RESOLVE_DELAY, "true");
        }
    }

    @Override
    public void setGameView(GameView gameView) {
        super.setGameView(gameView);
        if (gameView == null) {
            handKnowledge = null;
            libraryKnowledge = null;
            presentation = null;
            presentationGame = null;
        } else if (gameView.getGame() != null && gameView.getGame() != presentationGame) {
            presentationGame = gameView.getGame();
            handKnowledge = new WebHandKnowledge(gameView, this::pushState);
            presentationGame.subscribeToEvents(handKnowledge);
            libraryKnowledge = new WebLibraryKnowledge(gameView, this::pushState);
            handKnowledge.setLibraryKnowledge(libraryKnowledge);
            presentationGame.subscribeToEvents(libraryKnowledge);
            presentation = new WebPresentation(gameView, () -> humanView, this::pushState);
            presentationGame.subscribeToEvents(presentation);
        }
        pushState();
    }

    @Override
    public void openView(TrackableCollection<PlayerView> myPlayers) {
        if (myPlayers != null && !myPlayers.isEmpty()) {
            humanView = myPlayers.iterator().next();
            setCurrentPlayer(humanView);
        }
        pushState();
    }

    @Override
    public void showPromptMessage(PlayerView playerView, String message, CardView card) {
        this.promptText = message == null ? "" : message;
        signalInputReady(); // an Input is showing its message -> ready to accept selects
        pushState();
    }

    @Override
    public void updateButtons(PlayerView owner, String label1, String label2,
                              boolean enable1, boolean enable2, boolean focus1) {
        this.okLabel = label1;
        this.cancelLabel = label2;
        this.okEnabled = enable1;
        this.cancelEnabled = enable2;
        signalInputReady(); // a button set == an Input is live and ready for selects
        if (enable1) {
            // Bump on every OK-enabled prompt (not just false->true): consecutive
            // prompts (coin toss -> keep hand -> priority ...) can keep OK enabled
            // throughout, and an auto-pilot must be able to answer each one.
            inputEpoch.incrementAndGet();
        }

        // Typed payment requests and policy automation are published once the EDT
        // finishes this Input's callbacks; no matching of translated button labels.
        pushState();
    }

    @Override
    public void setSelectables(Iterable<CardView> cards, int min, int max) {
        super.setSelectables(cards, min, max);
        for (CardView cv : cards) selectableIds.add(cv.getId());
        inputEpoch.incrementAndGet();
        signalInputReady(); // a selection input (targeting/combat) just went live
        pushState();
    }

    @Override
    public void clearSelectables() {
        super.clearSelectables();
        selectableIds.clear();
        pushState();
    }

    @Override public void setWeaklySelectable(Iterable<CardView> cards) {
        super.setWeaklySelectable(cards); pushState();
    }
    @Override public void clearWeaklySelectable() { super.clearWeaklySelectable(); pushState(); }
    @Override public void setHighlighted(Iterable<GameEntityView> entities, boolean selected) {
        super.setHighlighted(entities, selected); pushState();
    }

    @Override public void showCombat() { pushState(); }
    @Override public void updateStack() { pushState(); }
    @Override public void updatePhase(boolean saveState) { interaction.phaseChanged(); pushState(); }
    @Override public void updateTurn(PlayerView player) { interaction.phaseChanged(); pushState(); }
    @Override public void updateCards(Iterable<CardView> cards) { pushState(); }
    @Override public void updateManaPool(Iterable<PlayerView> manaPoolUpdate) { pushState(); }
    @Override public void updateLives(Iterable<PlayerView> livesUpdate) { pushState(); }
    @Override public void updateShards(Iterable<PlayerView> shardsUpdate) { pushState(); }
    @Override public void showManaPool(PlayerView player) { }
    @Override public void hideManaPool(PlayerView player) { }

    @Override
    public void finishGame() {
        promptText = "对局结束 / Game over";
        okEnabled = cancelEnabled = false;
        pushState();
    }

    // ------------------------------------------------------------------
    // No-op UI plumbing
    // ------------------------------------------------------------------

    @Override public void flashIncorrectAction() {}
    @Override public void alertUser() {}
    @Override public void enableOverlay() {}
    @Override public void disableOverlay() {}
    @Override public void updatePlayerControl() {}
    @Override public void updateDayTime(String daytime) {}
    @Override public GameState getGamestate() { return null; }
    @Override public void setPanelSelection(CardView hostCard) {}
    @Override public void setCard(CardView card) {}
    @Override public void setPlayerAvatar(LobbyPlayer player, IHasIcon ihi) {}
    @Override public void message(String message, String title) {
        sendInteractionEvent(Map.of("status", "information", "title", title == null ? "对局信息" : title, "message", message == null ? "" : message));
    }
    @Override public boolean showPlayerResult(PlayerView actor, String kind, String value) {
        // Pile selection already has its own visual interface; no additional web notice.
        if ("pileSelection".equals(kind)) return true;
        List<PlayerView> players = new ArrayList<>();
        if (getGameView() != null) for (PlayerView player : getGameView().getPlayers()) players.add(player);
        sendInteractionEvent(Map.of("status", "playerResult", "player", GameViewSerializer.playerId(actor, players),
                "kind", kind, "value", value, "resultId", playerResultSequence.incrementAndGet(),
                "streamId", presentation == null ? "" : presentation.streamId()));
        return true;
    }
    @Override public void showErrorDialog(String message, String title) {
        sendInteractionEvent(Map.of("status", "information", "title", title == null ? "操作提示" : title, "message", message == null ? "" : message));
    }
    // ---- priority "stops" (auto-pass) config, sent by the browser ----
    // Explicit stops override automatic priority. Main phases and available responses
    // are handled by WebPriorityPolicy; declaring combat remains a separate engine input.
    private volatile java.util.Set<String> stopsMine = java.util.Set.of();
    private volatile java.util.Set<String> stopsOpp = java.util.Set.of();

    /** Browser sets which (phase, whose-turn) priority windows to stop at. Runs on any thread. */
    public void setStops(java.util.Set<String> mine, java.util.Set<String> opp) {
        this.stopsMine = mine == null ? java.util.Set.of() : java.util.Set.copyOf(mine);
        this.stopsOpp = opp == null ? java.util.Set.of() : java.util.Set.copyOf(opp);
        interaction.requestRefresh();
    }

    boolean isExplicitStop(PlayerView playerTurn, forge.game.phase.PhaseType phase) {
        if (phase == null) return false;
        boolean mine = humanView != null && playerTurn != null && playerTurn.getId() == humanView.getId();
        java.util.Set<String> stops = mine ? stopsMine : stopsOpp;
        return stops != null && stops.contains(phase.name());
    }

    @Override
    public boolean isUiSetToSkipPhase(PlayerView playerTurn, forge.game.phase.PhaseType phase) {
        // The game-thread priority policy above also considers available responses.
        return false;
    }

    @Override
    public Iterable<PlayerZoneUpdate> tempShowZones(PlayerView controller, Iterable<PlayerZoneUpdate> zonesToUpdate) {
        return zonesToUpdate;
    }
    @Override public void hideZones(PlayerView controller, Iterable<PlayerZoneUpdate> zonesToUpdate) {}
    @Override
    public PlayerZoneUpdates openZones(PlayerView controller, Collection<ZoneType> zones,
                                       Map<PlayerView, Object> players, boolean backupLastZones) {
        return null;
    }
    @Override public void restoreOldZones(PlayerView playerView, PlayerZoneUpdates playerZoneUpdates) {}

    // ------------------------------------------------------------------
    // Dialog decisions — real browser round-trip (default fallback keeps headless alive)
    // ------------------------------------------------------------------

    private static void todo(String what) {
        System.err.println("[WEB-TODO] default-stubbed decision: " + what);
    }

    @Override public List<SpellAbilityView> chooseRepeatedModes(String title, List<SpellAbilityView> choices,
            int min, int max, List<Integer> costs, int budget) {
        return chooseModes(title, choices, min, max, true, costs, budget);
    }
    @Override public List<SpellAbilityView> chooseModes(String title, List<SpellAbilityView> choices,
            int min, int max, boolean allowRepeat, List<Integer> costs, int budget) {
        if (choices.isEmpty() || max == 0) return List.of();
        Map<String,Object> d = baseDesc("choose", title, title, min, max, min == 0, false);
        d.put("browser", allowRepeat ? "repeat" : "mode"); d.put("allowRepeat", allowRepeat);
        d.put("options", optsFrom(choices, null)); d.put("modeCosts", costs); d.put("modeBudget", budget);
        Answer answer = awaitDecision(d);
        List<SpellAbilityView> result = new ArrayList<>();
        if (answer != null) {
            for (int idx : answer.picks()) result.add(choices.get(idx));
        } else {
            List<Integer> order = new ArrayList<>();
            for (int i = 0; i < choices.size(); i++) order.add(i);
            order.sort(Comparator.comparingInt(costs::get));
            long spent = 0;
            for (int i = 0; i < min && i < max && (allowRepeat || i < order.size()); i++) {
                int idx = order.get(allowRepeat ? 0 : i);
                spent += costs.get(idx); if (spent > budget) break;
                result.add(choices.get(idx));
            }
        }
        return result;
    }

    @Override
    public <T> List<T> getChoices(String message, int min, int max, List<T> choices,
                                  List<T> selected, FSerializableFunction<T, String> display) {
        List<T> res = new ArrayList<>();
        if (choices == null || choices.isEmpty()) return res;
        if (max < 0) {
            if (choices.stream().allMatch(c -> c instanceof CardView card && card.getZone() == ZoneType.Hand)) {
                pushState();
                return res;
            }
            // Serialize while temporary reveal permission is still granted. CardView
            // objects may move or become hidden before the queued event is delivered.
            sendInteractionEvent(Map.of("status", "revealCards", "options", optsFrom(choices, null),
                    "revealId", revealSequence.incrementAndGet(),
                    "streamId", presentation == null ? "" : presentation.streamId()));
            return res;
        }
        Map<String, Object> d = baseDesc("choose", message, message, Math.max(min, 0), max, min <= 0, false);
        final FSerializableFunction<T, String> disp = display;
        d.put("options", optsFrom(choices, disp != null ? (Object o) -> {
            try { @SuppressWarnings("unchecked") T t = (T) o; return disp.apply(t); }
            catch (Exception e) { return labelFor(o); }
        } : null));
        if ("dungeonRoom".equals(d.get("browser")) && choices.get(0) instanceof SpellAbilityView room) {
            CardView dungeon = room.getHostCard();
            if (dungeon != null && dungeon.canBeShownTo(humanView) && dungeon.canFaceDownBeShownTo(humanView)) {
                Map<String, Object> metadata = new LinkedHashMap<>();
                Map<String, Object> card = GameViewSerializer.visibleCardRef(dungeon, humanView);
                for (String key : List.of("name", "zh", "img", "imgen", "id")) metadata.put(key, card.get(key));
                metadata.put("currentRoom", dungeon.getCurrentRoom());
                d.put("dungeon", metadata);
            }
        }
        if (choices.stream().allMatch(c -> c instanceof CardView)) {
            var context=cardSelectionContext(choices.stream().map(c -> (CardView)c).toList(),null);
            if (!context.isEmpty()) d.put("selection",context);
        }
        Answer a = awaitDecision(d);
        if (a != null && a.picks() != null) {
            for (int idx : a.picks()) if (idx >= 0 && idx < choices.size()) res.add(choices.get(idx));
            if (res.size() >= Math.max(min, 0)) return res;
        }
        // default: first max(min,1) items
        res.clear();
        int want = Math.max(min, 0);
        if (want == 0) want = Math.min(1, max);
        for (int i = 0; i < choices.size() && res.size() < want; i++) res.add(choices.get(i));
        return res;
    }

    @Override
    public boolean confirm(CardView c, String question, boolean defaultIsYes, List<String> options) {
        List<String> opts = (options == null || options.isEmpty()) ? Arrays.asList("是", "否") : options;
        Map<String, Object> d = baseDesc("confirm", question, question, 1, 1, false, false);
        d.put("options", optsFromStrings(opts));
        if (c != null && c.canBeShownTo(humanView)) d.put("sourceCard", GameViewSerializer.visibleCardRef(c,humanView));
        Answer a = awaitDecision(d);
        if (a == null || a.picks() == null || a.picks().length == 0) return defaultIsYes;
        return a.picks()[0] == 0; // first option = affirmative
    }

    @Override
    public boolean showConfirmDialog(String message, String title, String yesButtonText,
                                     String noButtonText, boolean defaultYes) {
        Map<String, Object> d = baseDesc("confirm", title, message, 1, 1, false, false);
        d.put("options", optsFromStrings(Arrays.asList(yesButtonText, noButtonText)));
        Answer a = awaitDecision(d);
        if (a == null || a.picks() == null || a.picks().length == 0) return defaultYes;
        return a.picks()[0] == 0;
    }

    @Override
    public int showOptionDialog(String message, String title, FSkinProp icon,
                                List<String> options, int defaultOption) {
        if (options == null || options.isEmpty()) return defaultOption;
        Map<String, Object> d = baseDesc("option", title, message, 1, 1, false, false);
        d.put("options", optsFromStrings(options));
        Answer a = awaitDecision(d);
        if (a == null || a.picks() == null || a.picks().length == 0) return defaultOption;
        int p = a.picks()[0];
        return (p >= 0 && p < options.size()) ? p : defaultOption;
    }

    @Override public Integer getInteger(String message, int min, int max, boolean sortDesc) {
        if (min >= max) return min;
        Map<String, Object> d = baseDesc("input", "chapter".equals(decisionContext().get("operation")) ? "选择起始章节" : "选择数量", message, 0, 0, false, true);
        d.put("valueMin", min); d.put("valueMax", max); d.put("value", String.valueOf(min));
        boolean xValue = "xValue".equals(d.get("operation"));
        if (xValue) {
            d.put("browser", "xValue");
            d.put("title", "选择 X 的值");
            d.put("canCancel", Boolean.parseBoolean(String.valueOf(((Map<?,?>)d.getOrDefault("details", Map.of())).get("CanCancel"))));
        }
        Answer answer = awaitDecision(d);
        if (answer == null) return min;
        if (xValue && "cancel".equals(answer.value())) return null;
        return Integer.valueOf(answer.value());
    }
    @Override public Integer getInteger(String message, int min, int max, int cutoff) {
        return getInteger(message, min, max, false);
    }
    @Override public Integer chooseStartingHandGroup(List<List<CardView>> hands) {
        Map<String,Object> d = baseDesc("piles", "选择起手", "保留一整组起手牌；其余牌由引擎洗回牌库。", 1, 1, false, false);
        List<String> labels = new ArrayList<>(); List<Map<String,Object>> groups = new ArrayList<>();
        for (int i=0;i<hands.size();i++) { labels.add("起手 " + (i+1)); groups.add(Map.of("count",hands.get(i).size(),"cards",optsFrom(hands.get(i),null))); }
        d.put("options",optsFromStrings(labels)); d.put("piles",groups);
        Answer answer=awaitDecision(d); return answer==null?0:answer.picks()[0];
    }

    @Override public Boolean chooseCardPile(List<CardView> first, int firstSize, List<CardView> second, int secondSize) {
        Map<String, Object> d = baseDesc("piles", "选择一堆牌", "选择整堆；牌背表示未公开的牌。", 1, 1, false, false);
        d.put("options", optsFromStrings(List.of("第一堆", "第二堆")));
        d.put("piles", List.of(Map.of("count", firstSize, "cards", optsFrom(first, null)),
                Map.of("count", secondSize, "cards", optsFrom(second, null))));
        Answer answer = awaitDecision(d);
        return answer == null || answer.picks()[0] == 0;
    }

    @Override
    public String showInputDialog(String message, String title, FSkinProp icon,
                                  String initialInput, List<String> inputOptions, boolean isNumeric) {
        Map<String, Object> d = baseDesc("input", title, message, 0, 0, false, isNumeric);
        if (initialInput != null) d.put("value", initialInput);
        if (inputOptions != null && !inputOptions.isEmpty()) d.put("options", optsFromStrings(inputOptions));
        Answer a = awaitDecision(d);
        if (a == null) {
            if (initialInput != null) return initialInput;
            if (inputOptions != null && !inputOptions.isEmpty()) return inputOptions.get(0);
            return isNumeric ? "0" : "";
        }
        if (a.value() != null) return a.value();
        if (a.picks() != null && a.picks().length > 0 && inputOptions != null
                && a.picks()[0] >= 0 && a.picks()[0] < inputOptions.size()) {
            return inputOptions.get(a.picks()[0]);
        }
        return initialInput != null ? initialInput : (isNumeric ? "0" : "");
    }

    @Override
    public GameEntityView chooseSingleEntityForEffect(String title, List<? extends GameEntityView> optionList,
                                                       DelayedReveal delayedReveal, boolean isOptional) {
        if (optionList == null) return null;
        var context=optionList.stream().allMatch(c -> c instanceof CardView)
                ? cardSelectionContext(optionList.stream().map(c -> (CardView)c).toList(),delayedReveal) : Map.<String,Object>of();
        if (optionList.isEmpty() && context.isEmpty()) return null;
        Map<String, Object> d = baseDesc("chooseEntity", title, title, isOptional || optionList.isEmpty() ? 0 : 1, optionList.isEmpty() ? 0 : 1, isOptional, false);
        d.put("options", optsFrom(new ArrayList<GameEntityView>(optionList), null));
        if (!context.isEmpty()) d.put("selection",context);
        Answer a = awaitDecision(d);
        if (a != null && a.picks() != null && a.picks().length > 0) {
            int idx = a.picks()[0];
            if (idx >= 0 && idx < optionList.size()) return optionList.get(idx);
            return null; // explicit "none" from an optional prompt
        }
        return isOptional ? null : optionList.get(0);
    }

    @Override
    public List<GameEntityView> chooseEntitiesForEffect(String title, List<? extends GameEntityView> optionList,
                                                        int min, int max, DelayedReveal delayedReveal) {
        List<GameEntityView> res = new ArrayList<>();
        if (optionList == null || optionList.isEmpty()) return res;
        Map<String, Object> d = baseDesc("chooseEntities", title, title, Math.max(min, 0), max, min <= 0, false);
        d.put("options", optsFrom(new ArrayList<GameEntityView>(optionList), null));
        if (optionList.stream().allMatch(c -> c instanceof CardView)) {
            var context=cardSelectionContext(optionList.stream().map(c -> (CardView)c).toList(),delayedReveal);
            if (!context.isEmpty()) d.put("selection",context);
        }
        Answer a = awaitDecision(d);
        if (a != null && a.picks() != null) {
            for (int idx : a.picks()) if (idx >= 0 && idx < optionList.size()) res.add(optionList.get(idx));
            if (res.size() >= Math.max(min, 0)) return res;
        }
        res.clear();
        for (int i = 0; i < optionList.size() && res.size() < Math.max(min, 0); i++) res.add(optionList.get(i));
        return res;
    }

    @Override
    public Map<CardView, Integer> assignCombatDamage(CardView attacker, List<CardView> blockers,
                                                     int damage, GameEntityView defender,
                                                     boolean overrideOrder, boolean maySkip) {
        Map<CardView, Integer> res = new LinkedHashMap<>();
        if (blockers == null || blockers.isEmpty()) return res;
        boolean divide = attacker != null && attacker.getCurrentState().hasDivideDamage();
        boolean trample = defender != null && attacker != null && (attacker.getCurrentState().hasTrample() || (divide && overrideOrder));
        if (blockers.size() == 1 && !trample && !maySkip) { res.put(blockers.get(0), damage); return res; }
        List<Map<String, Object>> choices = optsFrom(blockers, null);
        List<Integer> lethal = new ArrayList<>();
        for (CardView blocker : blockers) lethal.add(attacker != null && attacker.getCurrentState().hasDeathtouch()
                ? Math.min(1, Math.max(0, blocker.getLethalDamage())) : Math.max(0, blocker.getLethalDamage()));
        if (trample) {
            Map<String,Object> choice = optsFrom(List.of(defender), null).get(0);
            choice.put("idx", blockers.size()); choice.put("defender", true); choices.add(choice);
        }
        Map<String, Object> d = baseDesc("amount", "分配战斗伤害", "分配伤害后确认；玩家伤害需要先为阻挡者分配致命伤害。", 0, 0, maySkip, true);
        d.put("amount", damage); d.put("options", choices); d.put("lethal", lethal);
        d.put("orderedDamage", !overrideOrder && !divide); d.put("requireLethalBeforeDefender", trample && !divide);
        d.put("maySkip", maySkip);
        if (attacker != null) d.put("sourceCard", GameViewSerializer.visibleCardRef(attacker,humanView));
        Answer answer = awaitDecision(d);
        if (answer == null) { res.put(blockers.get(0), damage); return res; }
        if ("skip".equals(answer.value())) return null;
        String[] parts = answer.value().split(",");
        for (int i = 0; i < parts.length; i++) {
            int amount = Integer.parseInt(parts[i].trim());
            if (amount > 0) res.put(i < blockers.size() ? blockers.get(i) : null, amount);
        }
        return res;
    }

    @Override
    public Map<Object, Integer> assignGenericAmount(CardView effectSource, Map<Object, Integer> target,
                                                    int amount, boolean atLeastOne, String amountLabel) {
        Map<Object, Integer> res = new LinkedHashMap<>();
        if (target == null || target.isEmpty()) return res;
        List<Object> keys = new ArrayList<>(target.keySet());


        Map<String, Object> d = baseDesc("amount", amountLabel == null ? "分配数量" : amountLabel,
                "总计 " + amount, keys.size(), keys.size(), false, true);
        d.put("amount", amount);
        d.put("options", optsFrom(keys, null));
        List<Integer> limits = new ArrayList<>();
        for (Object key : keys) limits.add(target.get(key) == null ? amount : target.get(key));
        d.put("limits", limits); d.put("atLeastOne", atLeastOne);
        if (effectSource != null && effectSource.canBeShownTo(humanView)) d.put("sourceCard", GameViewSerializer.visibleCardRef(effectSource,humanView));
        Answer a = awaitDecision(d);
        if (a != null && a.value() != null) {
            // value = CSV of amounts aligned to option idx
            String[] parts = a.value().split(",");
            if (parts.length == keys.size()) {
                int[] vals = new int[keys.size()];
                int sum = 0;
                boolean ok = true;
                for (int i = 0; i < parts.length && ok; i++) {
                    try { vals[i] = Integer.parseInt(parts[i].trim()); sum += vals[i]; }
                    catch (NumberFormatException e) { ok = false; }
                }
                if (ok && sum == amount) {
                    for (int i = 0; i < keys.size(); i++) if (vals[i] > 0) res.put(keys.get(i), vals[i]);
                    return res;
                }
            }
        }
        res.put(keys.get(0), amount); // default: all on the first target
        return res;
    }

    @Override
    public SpellAbilityView getAbilityToPlay(CardView hostCard, List<SpellAbilityView> abilities,
                                             ITriggerEvent triggerEvent) {
        if (abilities == null || abilities.isEmpty()) return null;
        if (abilities.size() == 1) return abilities.get(0);
        Map<String, Object> d = baseDesc("ability", "选择要使用的技能 / 模式", "", 1, 1, false, false);
        d.put("options", optsFrom(abilities, null));
        Answer a = awaitDecision(d);
        if (a != null && a.picks() != null && a.picks().length > 0) {
            int idx = a.picks()[0];
            if (idx >= 0 && idx < abilities.size()) return abilities.get(idx);
        }
        return abilities.get(0);
    }

    @Override
    public <T> OrderResult<T> order(String title, String top, int remainingObjectsMin, int remainingObjectsMax,
                                    List<T> sourceChoices, List<T> destChoices, CardView referenceCard,
                                    boolean sideboardingMode, boolean showRememberCheckbox) {
        List<T> ordered = new ArrayList<>();
        if (destChoices != null) ordered.addAll(destChoices);
        if (remainingObjectsMin == 0 && remainingObjectsMax == 0) {
            List<T> all = new ArrayList<>();
            if (sourceChoices != null) all.addAll(sourceChoices);
            if (destChoices != null) all.addAll(destChoices);
            if (all.size() <= 1) return new OrderResult<>(all, false);
            Map<String, Object> d = baseDesc("reorder", title == null ? "调整顺序" : title,
                    top == null ? "" : top, all.size(), all.size(), false, false);
            d.put("options", optsFrom(all, null));
            Answer answer = awaitDecision(d);
            if (answer == null) return new OrderResult<>(all, false);
            ordered.clear();
            for (int idx : answer.picks()) ordered.add(all.get(idx));
            return new OrderResult<>(ordered, false);
        }
        if (sourceChoices == null || sourceChoices.isEmpty()) return new OrderResult<>(ordered, false);
        List<T> pool = new ArrayList<>(sourceChoices);
        int remMin = Math.max(0, remainingObjectsMin);
        int remMax = remainingObjectsMax < 0 ? 0 : remainingObjectsMax;
        if (remMax < remMin) remMax = remMin;

        // Order by successive single picks (top -> bottom). Each pick is a "choose"
        // decision (max 1). Stop once the number of leftovers is within [remMin, remMax].
        int guard = pool.size() + 2;
        while (pool.size() > remMin && guard-- > 0) {
            boolean mustPick = pool.size() > remMax; // too many remain -> a pick is required
            Map<String, Object> d = baseDesc("choose",
                    title == null ? "排序" : title,
                    (top == null ? "" : top) + "（从上到下依次选择）",
                    mustPick ? 1 : 0, 1, !mustPick, false);
            d.put("options", optsFrom(pool, null));
            Answer a = awaitDecision(d);
            if (a != null && a.picks() != null && a.picks().length > 0) {
                int idx = a.picks()[0];
                if (idx >= 0 && idx < pool.size()) { ordered.add(pool.remove(idx)); continue; }
            }
            if (a != null && a.picks() != null && a.picks().length == 0 && !mustPick) {
                break; // user stopped; leftovers stay unselected
            }
            // default / timeout: take the top if a pick is required, else stop
            if (mustPick) ordered.add(pool.remove(0));
            else break;
        }
        return new OrderResult<>(ordered, false);
    }

    /** Client countdown for the sideboard screen (seconds); server grace is +20s beyond it. */
    private static final int SIDEBOARD_TIMER_SECONDS = 120;

    @Override
    public List<PaperCard> sideboard(CardPool sideboard, CardPool main, String message) {
        // Real between-games sideboard: publish the full 75 (main + side) to the browser
        // deck-builder and block until it returns the chosen main (by pool index), a real
        // round-trip like awaitDecision but on its own {status:"sideboard"} frame (there is
        // no live GameView between games). Timeout / disconnect / an under-min result keeps
        // the deck unchanged (return null), so the match never stalls here.
        List<PaperCard> pool = new ArrayList<>();
        List<PaperCard> mainList = main == null ? new ArrayList<>() : main.toFlatList();
        List<PaperCard> sideList = sideboard == null ? new ArrayList<>() : sideboard.toFlatList();
        pool.addAll(mainList);
        pool.addAll(sideList);
        int mainCount = mainList.size();
        if (pool.isEmpty() || sideList.isEmpty()) {
            // nothing to swap — keep the deck (mirrors PlayerControllerHuman's early-out)
            return null;
        }
        // Floor for the new main: keep at least the current main size (a legal deck's main
        // is already >= the format minimum, so this never drops below legal).
        int minMain = mainCount;

        List<Object> mainRefs = new ArrayList<>();
        List<Object> sideRefs = new ArrayList<>();
        for (int i = 0; i < pool.size(); i++) {
            boolean inMain = i < mainCount;
            (inMain ? mainRefs : sideRefs).add(sideboardCardRef(pool.get(i), i, inMain));
        }

        long id = reqSeq.incrementAndGet();
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("status", "sideboard");
        frame.put("reqId", id);
        frame.put("prompt", message == null ? "赛间换牌" : message);
        frame.put("minMain", minMain);
        frame.put("timer", SIDEBOARD_TIMER_SECONDS);
        frame.put("main", mainRefs);
        frame.put("side", sideRefs);

        CompletableFuture<int[]> fut = new CompletableFuture<>();
        sideboardReqId = id;
        sideboardFuture = fut;
        sideboardFrame = Json.write(frame);
        pushState(); // browser now shows the sideboard screen

        int[] chosen = null;
        try {
            chosen = fut.get(SIDEBOARD_TIMER_SECONDS + 20L, TimeUnit.SECONDS);
        } catch (Exception e) {
            // timeout / interrupt -> keep deck
        } finally {
            sideboardFrame = null;
            sideboardFuture = null;
            sideboardReqId = -1;
        }
        pushState(); // clear the sideboard frame (next real GameView follows for G2)

        if (chosen == null) return null; // keep the deck unchanged
        List<PaperCard> newMain = new ArrayList<>();
        boolean[] used = new boolean[pool.size()];
        for (int idx : chosen) {
            if (idx >= 0 && idx < pool.size() && !used[idx]) {
                used[idx] = true;
                newMain.add(pool.get(idx));
            }
        }
        if (newMain.size() < minMain) {
            System.out.println("[WebGuiGame] sideboard rejected: main " + newMain.size() + " < min " + minMain);
            return null; // under the floor -> keep the deck
        }
        System.out.println("[WebGuiGame] sideboard applied: main " + newMain.size()
                + " (was " + mainCount + "), pool " + pool.size());
        return newMain;
    }

    /** Complete a pending sideboard round-trip from the browser ({id:"sideboard"}). */
    public void submitSideboard(long reqId, int[] mainIdx) {
        CompletableFuture<int[]> f = sideboardFuture;
        if (f != null && reqId == sideboardReqId) {
            f.complete(mainIdx == null ? new int[0] : mainIdx);
        }
    }

    /** Card descriptor for the sideboard deck-builder: identity by pool index (fid). */
    private Map<String, Object> sideboardCardRef(PaperCard pc, int idx, boolean inMain) {
        Map<String, Object> m = new LinkedHashMap<>();
        String name = pc.getName();
        GameViewSerializer.CardImage img = GameViewSerializer.resolveImage(name, idx);
        m.put("fid", String.valueOf(idx));
        m.put("id", img.id);
        m.put("name", name == null || name.isEmpty() ? "???" : name);
        m.put("zh", img.zh);
        m.put("img", img.img);
        m.put("imgen", img.imgen);
        int cmc = 0;
        List<Object> types = new ArrayList<>();
        String colors = "";
        try {
            forge.card.CardRules r = pc.getRules();
            if (r != null) {
                if (r.getManaCost() != null) cmc = r.getManaCost().getCMC();
                if (r.getType() != null) {
                    for (forge.card.CardType.CoreType c : r.getType().getCoreTypes()) types.add(c.name());
                }
                forge.card.ColorSet cs = r.getColor();
                if (cs != null) {
                    StringBuilder sb = new StringBuilder();
                    if (cs.hasWhite()) sb.append('W');
                    if (cs.hasBlue()) sb.append('U');
                    if (cs.hasBlack()) sb.append('B');
                    if (cs.hasRed()) sb.append('R');
                    if (cs.hasGreen()) sb.append('G');
                    colors = sb.toString();
                }
            }
        } catch (Exception ignored) {}
        m.put("cmc", cmc);
        m.put("types", types);
        m.put("colors", colors);
        m.put("inMain", inMain);
        return m;
    }

    @Override public Integer chooseLibraryPosition(CardView card, int primaryPosition, int alternativePosition) {
        if (card == null || !card.canBeShownTo(humanView) || (primaryPosition < 0) == (alternativePosition < 0)) return null;
        Map<String, Object> d = baseDesc("libraryPosition", "选择牌库位置", "", 1, 1, false, false);
        d.put("browser", "position");
        d.put("options", optsFrom(List.of(card), null));
        d.put("positions", List.of(primaryPosition, alternativePosition));
        Answer answer = awaitDecision(d);
        return answer == null ? 0 : Integer.valueOf(answer.value());
    }

    @Override
    public List<CardView> manipulateCardList(String title, Iterable<CardView> cards, Iterable<CardView> manipulable,
                                             boolean toTop, boolean toBottom, boolean toAnywhere) {
        List<CardView> pool = new ArrayList<>();
        if (cards != null) for (CardView card : cards) pool.add(card);
        if (pool.size() <= 1) return pool;
        Set<CardView> movable = new HashSet<>();
        if (manipulable != null) for (CardView card : manipulable) movable.add(card);
        List<Integer> moving = new ArrayList<>();
        for (int i = 0; i < pool.size(); i++) if (movable.contains(pool.get(i))) moving.add(i);
        if (moving.isEmpty()) return pool;
        Map<String, Object> d = baseDesc("arrange", title, "调整可移动牌的位置；固定牌的相对顺序保持不变。", pool.size(), pool.size(), false, false);
        d.put("options", optsFrom(pool, null)); d.put("movable", moving);
        d.put("toTop", toTop); d.put("toBottom", toBottom); d.put("toAnywhere", toAnywhere);
        Answer answer = awaitDecision(d);
        if (answer == null) return pool;
        List<CardView> result = new ArrayList<>();
        for (int idx : answer.picks()) result.add(pool.get(idx));
        return result;
    }
}
