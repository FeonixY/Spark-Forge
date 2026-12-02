package forge.web;

import forge.card.MagicColor;
import forge.game.GameView;
import forge.game.card.Card;
import forge.game.card.CardView;
import forge.game.phase.PhaseType;
import forge.game.player.PlayerView;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.input.*;
import forge.gui.FThreads;
import forge.player.PlayerControllerHuman;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Publishes typed, versioned requests and delivers each browser command at most once.
 *  Descriptors are captured on the input worker after the EDT presents an Input. Commands retain
 *  that exact Input, so a late click can never accidentally answer the next prompt. */
final class WebInteraction {
    private final WebGuiGame gui;
    private final String session = UUID.randomUUID().toString();
    private final AtomicBoolean refreshQueued = new AtomicBoolean();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "web-interaction-policy"); t.setDaemon(true); return t;
    });
    private final Map<String, CompletableFuture<Map<String, Object>>> commands = new LinkedHashMap<>();
    private final Set<Input> manualPayments = Collections.newSetFromMap(new WeakHashMap<>());
    private final Set<Input> automatedPayments = Collections.newSetFromMap(new WeakHashMap<>());
    private volatile Snapshot published = new Snapshot(null, Map.of("kind", "waiting", "ready", false), 0);
    private volatile Input readyInput;
    private volatile String autoPay = "automatic", control = "off", passMode = "none";
    private volatile int passTurn = -1;
    private volatile PhaseType controlPhase;
    private String signature = "";
    private String scheduledKey;
    private long revision;
    private Input browserInput;
    private long browserSequence;

    record Snapshot(Input input, Map<String, Object> descriptor, long version) {}

    WebInteraction(WebGuiGame gui) { this.gui = gui; }

    PlayerControllerHuman controller() {
        return gui.firstController() instanceof PlayerControllerHuman p ? p : null;
    }

    Input currentInput() {
        PlayerControllerHuman p = controller();
        return p == null ? null : p.getInputProxy().getInput();
    }

    void requestRefresh() {
        // A card command may be parked in a modal dialog on inputExec. Its answer
        // must still be published, using UI data only, while that worker waits.
        if (gui.hasPendingDecision()) {
            FThreads.invokeInEdtLater(() -> {
                if (gui.isStopped()) return;
                if (gui.hasPendingDecision()) refresh(); else requestRefresh();
            });
            return;
        }
        if (gui.isStopped() || !refreshQueued.compareAndSet(false, true)) return;
        gui.executeInput(() -> {
            refreshQueued.set(false);
            if (gui.isStopped()) return;
            try { refresh(); } catch (ConcurrentModificationException changedDuringRead) {
                // Forge may advance a zone while a waiting descriptor is read.
                // Publish no partial descriptor; retry after that update has completed.
                if (!gui.isStopped()) scheduler.schedule(this::requestRefresh, 16, TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                System.err.println("[WebInteraction] refresh: " + e);
                e.printStackTrace();
            }
        });
    }

    void inputReady(Input input) { readyInput = input; requestRefresh(); }

    void previewCast(Map<String, Object> message) {
        String requestId = str(message.get("requestId")), cardId = str(message.get("cardId"));
        if (requestId == null || cardId == null) return;
        gui.executeInput(() -> {
            Snapshot before = snapshot();
            if (!requestId.equals(before.descriptor.get("requestId"))
                    || !Boolean.TRUE.equals(before.descriptor.get("ready"))
                    || !(before.input instanceof InputPassPriority) || before.input != currentInput()
                    || !((List<?>)before.descriptor.getOrDefault("playableCardIds", List.of())).contains(cardId)) return;
            PlayerControllerHuman human = controller();
            if (human == null) return;
            try {
                Card card = human.getCard(gui.findCard(Integer.parseInt(cardId)));
                if (card == null || !List.of(ZoneType.Hand, ZoneType.Graveyard, ZoneType.Exile, ZoneType.Command).contains(card.getView().getZone())
                        || !card.getView().canBeShownTo(gui.getHumanView())) return;
                Map<String, Object> preview = WebCastPreview.forCard(card, human.getPlayer());
                Snapshot after = snapshot();
                if (before.version != after.version || before.input != currentInput()) return;
                Map<String, Object> result = new LinkedHashMap<>(preview);
                result.put("status", "castPreview");result.put("requestId", requestId);result.put("cardId", cardId);
                gui.sendInteractionEvent(result);
            } catch (RuntimeException ignored) { /* A forecast never blocks a legal cast. */ }
        });
    }

    private static String kind(Input input) {
        if (input == null || input instanceof InputLockUI) return "waiting";
        if (input instanceof InputPayMana) return "payMana";
        if (input instanceof InputSelectTargets) return "chooseTarget";
        if (input instanceof InputAttack) return "attack";
        if (input instanceof InputBlock) return "block";
        if (input instanceof InputPassPriority p) return p.isShowingYieldSuggestion() ? "yieldSuggestion" : "priority";
        if (input instanceof InputConfirmMulligan) return "mulligan";
        if (input instanceof InputLondonMulligan) return "mulliganBottom";
        if (input instanceof InputChooseStartingPlayer) return "chooseStartingPlayer";
        if (input instanceof InputSelectEntitiesFromList<?> choices
                && choices.getValidChoices().stream().allMatch(entity -> entity instanceof Card)) return "chooseCards";
        if (input instanceof InputConfirm) return "confirm";
        return "select";
    }

    private synchronized void refresh() {
        Input input = currentInput();
        GameView gv = gui.getGameView();
        if ("temporary".equals(control) && gv != null && controlPhase != gv.getPhase()) control = "off";
        Map<String, Object> d = new LinkedHashMap<>();
        Map<String, Object> decision = gui.pendingDescriptor();
        String kind = decision == null ? kind(input) : "decision";
        boolean ready = decision != null || (!"waiting".equals(kind) && input == readyInput && gv != null && !gv.isGameOver()
                && !(input instanceof InputPayMana payment && payment.isActivatingManaAbility()));
        d.put("kind", kind); d.put("ready", ready);
        d.put("canConfirm", ready && decision == null && gui.isOkEnabled());
        d.put("canCancel", ready && decision == null && gui.isCancelEnabled());
        d.put("confirmLabel", gui.okButtonLabel());
        d.put("cancelLabel", gui.cancelButtonLabel());
        d.put("prompt", gui.prompt());
        if (ready && decision == null && ("chooseCards".equals(kind) || "confirm".equals(kind))) d.putAll(gui.decisionContext());
        if (input instanceof InputChooseStartingPlayer choice && decision == null) {
            d.put("startingPlayerChoice", Map.of("reason", choice.isFirstGame() ? "coinToss" : "previousLoss"));
        }
        List<String> legal = new ArrayList<>(), playable = new ArrayList<>(), selected = new ArrayList<>();
        PlayerControllerHuman p = controller();
        if (input != browserInput) { browserInput = input; browserSequence++; }
        if (ready && decision == null && "chooseCards".equals(kind) && input instanceof InputSelectEntitiesFromList<?> choices) {
            List<Map<String, Object>> cards = new ArrayList<>();
            List<CardView> choiceViews = new ArrayList<>();
            for (var entity : choices.getValidChoices()) {
                if (!(entity instanceof Card card) || !card.getView().canBeShownTo(gui.getHumanView())) continue;
                Map<String, Object> ref = new LinkedHashMap<>(GameViewSerializer.visibleCardRef(card.getView(),gui.getHumanView()));
                ref.put("zoneOwner", card.getOwner().getName()); cards.add(ref);
                choiceViews.add(card.getView());
                legal.add(String.valueOf(card.getId()));
            }
            for (var entity : choices.getSelected()) if (entity instanceof Card card)
                selected.add(String.valueOf(card.getId()));
            d.put("choiceId", session + ":" + browserSequence);
            d.put("cardChoices", List.copyOf(cards));
            d.put("min", choices.getMinChoices()); d.put("max", choices.getMaxChoices());
            var context=gui.cardSelectionContext(choiceViews,null);
            if (!context.isEmpty()) d.put("selection",context);
        }
        if (ready && decision == null && input instanceof InputConfirm confirm) {
            // Keep the action question independent from the detailed prompt preference.
            String question = confirm.getQuestion();
            if (question != null) {
                int end = question.indexOf('?');
                int chineseEnd = question.indexOf('？');
                if (chineseEnd >= 0 && (end < 0 || chineseEnd < end)) end = chineseEnd;
                String concise = end >= 0 ? question.substring(0, end + 1) : question.lines().findFirst().orElse("");
                d.put("actionQuestion", concise);
            }
            CardView card = confirm.getPromptCard();
            if (card != null && card.canBeShownTo(gui.getHumanView()))
                d.put("promptCard", GameViewSerializer.visibleCardRef(card,gui.getHumanView()));
        }
        if (ready && decision == null && p != null && gv.getPlayers() != null) {
            Set<Integer> seen = new HashSet<>();
            // Inspect only cards already visible to this player. getActivateAction is the
            // engine's read-only interaction predicate; the browser never infers legality.
            for (PlayerView player : gv.getPlayers().threadSafeIterable()) {
                for (ZoneType zone : List.of(ZoneType.Hand, ZoneType.Battlefield, ZoneType.Graveyard,
                        ZoneType.Exile, ZoneType.Command)) {
                    var cards = player.getCards(zone);
                    if (cards == null) continue;
                    for (CardView cv : cards.threadSafeIterable()) {
                        if (!seen.add(cv.getId()) || !cv.canBeShownTo(gui.getHumanView())) continue;
                        Card card = p.getCard(cv);
                        if (card == null) continue;
                        boolean allowed = "mulliganBottom".equals(kind) && cv.getZone() == ZoneType.Hand
                                && player.equals(gui.getHumanView());
                        if (!allowed) allowed = input.getActivateAction(card) != null
                                || (input instanceof InputBlock && gui.isWeaklySelectable(cv));
                        if (allowed) {
                            String id = String.valueOf(cv.getId()); if (!legal.contains(id)) legal.add(id);
                            if ("priority".equals(kind) && cv.getZone() != ZoneType.Battlefield) playable.add(id);
                        }
                        if (gui.isHighlighted(cv) && !selected.contains(String.valueOf(cv.getId()))) selected.add(String.valueOf(cv.getId()));
                    }
                }
            }
        }
        if (decision == null && input != currentInput()) { requestRefresh(); return; }
        d.put("legalCardIds", List.copyOf(legal)); d.put("playableCardIds", List.copyOf(playable));
        d.put("selectedCardIds", List.copyOf(selected));
        if (decision == null && input instanceof InputConfirmMulligan mulligan) {
            d.put("mulligan", Map.of("startingPlayer", playerId(mulligan.getStartingPlayer().getView()),
                    "keepCount", mulligan.getKeepCount(), "toBottom", mulligan.getCardsToReturn(),
                    "nextToBottom", mulligan.getNextCardsToReturn()));
        } else if (decision == null && input instanceof InputLondonMulligan mulligan) {
            d.put("mulligan", Map.of("toBottom", mulligan.getCardsToReturn()));
        }
        if (ready && decision == null && input instanceof InputPassPriority && p != null) {
            d.put("canUndo", p.canUndoLastAction());
        }
        List<String> players = new ArrayList<>();
        if (ready && decision == null && input instanceof InputSelectTargets targets) {
            for (PlayerView pv : targets.getSelectablePlayerViews()) players.add(playerId(pv));
            d.putAll(WebTargeting.describe(targets.getTargetingAbility(),gui.getHumanView(),gv));
            d.put("choiceId",session + ":" + browserSequence);
            d.put("min",targets.getMinimumTargets()); d.put("max",targets.getMaximumTargets());
            List<CardView> candidates=targets.getCandidateCardViews().stream()
                    .filter(card -> card.canBeShownTo(gui.getHumanView())).toList();
            d.put("cardChoices",candidates.stream().map(card -> GameViewSerializer.visibleCardRef(card,gui.getHumanView())).toList());
            var context=gui.cardSelectionContext(candidates,null);
            if(!context.isEmpty())d.put("selection",context);
        } else if (ready && decision == null && input instanceof InputSelectEntitiesFromList<?> choices) {
            for (var entity : choices.getValidChoices()) if (entity instanceof forge.game.player.Player player)
                players.add(playerId(player.getView()));
        } else if (ready && input instanceof InputAttack && gv != null) {
            for (PlayerView pv : gv.getPlayers().threadSafeIterable()) if (!pv.equals(gui.getHumanView())) players.add(playerId(pv));
        }
        if (ready && decision == null && input instanceof InputPayMana payment && payment.canPayWithLife())
            players.add(playerId(gui.getHumanView()));
        d.put("selectablePlayerIds", List.copyOf(players));
        if (ready && decision == null && input instanceof InputPayMana payment) {
            List<String> sources = new ArrayList<>();
            Iterable<CardView> views = payment.getAutoTapPreviewViews();
            if (views != null) for (CardView cv : views) sources.add(String.valueOf(cv.getId()));
            Collections.sort(sources);
            d.put("paymentPreview", Map.of("sourceCardIds", List.copyOf(sources),
                    "cost", payment.getRemainingManaCost(), "canAutoPay", payment.canAutoPayMana(),
                    "safeToAutomate", payment.isAutomaticPaymentSafe()));
            d.putAll(WebTargeting.describe(payment.getPaymentAbility(),gui.getHumanView(),gv));
        }
        if ("resolveAll".equals(passMode) && gv != null && (gv.getStack() == null || gv.getStack().isEmpty())) passMode = "none";
        if ("endTurn".equals(passMode) && gv != null && passTurn != gv.getTurn()) passMode = "none";
        if (decision != null) d.put("decisionId", decision.get("reqId"));
        d.put("policy", policy());
        // Cost prediction can touch the live tracker's delayed properties. Only
        // evaluate while the game is parked on our priority input, on the same
        // worker that serializes commands and forecasts. Never scan during AI
        // turns, transitions, or a modal decision.
        // Only the viewer's hand and public nonbattlefield cards can receive estimates.
        Map<String, Object> cardDisplay = new LinkedHashMap<>();
        List<String> affordable = new ArrayList<>();
        // A presented payment remains current while its automatic mana work runs
        // on a Game worker. Target/cost inputs likewise belong to an in-flight
        // cast. Forecasting then can mutate the same card/Tracker concurrently.
        if ("priority".equals(kind) && ready && p != null && gv != null && !gv.isGameOver() && decision == null
                && input == currentInput() && input == readyInput) {
            for (ZoneType zone : List.of(ZoneType.Hand, ZoneType.Graveyard, ZoneType.Exile, ZoneType.Command)) {
                var cards = p.getPlayer().getView().getCards(zone);
                if (cards == null) continue;
                for (CardView cv : cards.threadSafeIterable()) {
                    if (!cv.canBeShownTo(gui.getHumanView()) || cv.isFaceDown()) continue;
                    Card card = p.getCard(cv);
                    if (card == null) continue;
                    try {
                        String cost = WebCardDisplay.manaCost(card, p.getPlayer());
                        if (cost != null) cardDisplay.put(String.valueOf(cv.getId()), Map.of("manaCost", cost));
                        if ("priority".equals(kind) && playable.contains(String.valueOf(cv.getId()))
                                && WebCardDisplay.canCastNow(card, p.getPlayer())) affordable.add(String.valueOf(cv.getId()));
                    } catch (RuntimeException ignored) { /* Display falls back to the engine face cost. */ }
                }
            }
        }
        d.put("cardDisplay", Collections.unmodifiableMap(cardDisplay));
        d.put("affordableCardIds", List.copyOf(affordable));
        Map<String, Object> validity = new LinkedHashMap<>(d);
        // Translated labels and descriptive text do not invalidate a still-legal click.
        validity.remove("prompt"); validity.remove("confirmLabel"); validity.remove("cancelLabel");
        String next = Json.write(validity);
        Snapshot old = published;
        if (old.input != input || !signature.equals(next)) {
            signature = next;
            long v = ++revision;
            d.put("requestId", session + ":" + v); d.put("version", v);
            published = new Snapshot(input, Collections.unmodifiableMap(d), v);
            gui.pushInteractionState();
        } else {
            d.put("requestId", old.descriptor.get("requestId")); d.put("version", old.version);
            published = new Snapshot(input, Collections.unmodifiableMap(d), old.version);
        }
        scheduleAutomatic(published);
    }

    private String playerId(PlayerView player) {
        GameView gv = gui.getGameView(); int i = 1;
        if (gv != null && gv.getPlayers() != null) for (PlayerView pv : gv.getPlayers().threadSafeIterable()) {
            if (pv.equals(player)) return "p" + i; i++;
        }
        return "";
    }

    Snapshot snapshot() {
        Snapshot s = published;
        if (gui.pendingDescriptor() == null && (s.input != currentInput() || s.input != readyInput)) {
            Map<String, Object> d = new LinkedHashMap<>(s.descriptor);
            d.put("kind", "waiting"); d.put("ready", false);
            d.put("canConfirm", false); d.put("canCancel", false);
            d.put("legalCardIds", List.of()); d.put("playableCardIds", List.of());
            d.put("affordableCardIds", List.of());
            d.put("selectablePlayerIds", List.of()); d.remove("paymentPreview");
            d.remove("cardChoices"); d.remove("promptCard"); d.remove("sourceCard");
            d.remove("selection");
            d.remove("targets"); d.remove("sourceCardId"); d.remove("sourceAbilityId");
            d.remove("browser"); d.remove("operation"); d.remove("api"); d.remove("details");
            return new Snapshot(null, d, s.version);
        }
        return s;
    }

    Map<String, Object> policy() { return Map.of("autoPay", autoPay, "control", control, "passMode", passMode); }
    boolean fullControl() { return !"off".equals(control); }

    void setPolicy(Map<String, Object> values) {
        Object a = values.get("autoPay"), c = values.get("control"), mode = values.get("passMode");
        if (a instanceof String && List.of("automatic", "confirm", "manual").contains(a)) autoPay = (String) a;
        if (c instanceof String && List.of("off", "temporary", "locked").contains(c)) {
            control = (String) c;
            GameView gv = gui.getGameView(); controlPhase = gv == null ? null : gv.getPhase();
            if (fullControl()) passMode = "none";
        }
        if (!fullControl() && mode instanceof String && List.of("none", "resolveAll", "endTurn").contains(mode)) {
            passMode = (String) mode;
            GameView gv = gui.getGameView(); passTurn = gv == null ? -1 : gv.getTurn();
        }
        requestRefresh();
    }

    void phaseChanged() {
        GameView gv = gui.getGameView();
        if (gv != null) {
            if ("temporary".equals(control) && controlPhase != gv.getPhase()) control = "off";
            if ("endTurn".equals(passMode) && passTurn != gv.getTurn()) passMode = "none";
            if ("resolveAll".equals(passMode) && (gv.getStack() == null || gv.getStack().isEmpty())) passMode = "none";
        }
        requestRefresh();
    }

    private boolean shouldAutomate(Snapshot s) {
        if (gui.isStopped() || fullControl() || gui.hasPendingDecision() || !Boolean.TRUE.equals(s.descriptor.get("ready"))
                || !Boolean.TRUE.equals(s.descriptor.get("canConfirm")) || s.input != currentInput()) return false;
        if (s.input instanceof InputPayMana payment) {
            synchronized (manualPayments) {
                return "automatic".equals(autoPay) && !manualPayments.contains(s.input)
                        && !automatedPayments.contains(s.input) && payment.isAutomaticPaymentSafe();
            }
        }
        if (!(s.input instanceof InputPassPriority priority) || priority.isShowingYieldSuggestion()) return false;
        GameView gv = gui.getGameView();
        if (gv == null || gui.isExplicitStop(gv.getPlayerTurn(), gv.getPhase())) return false;
        if ("endTurn".equals(passMode)) return gv.getTurn() == passTurn;
        if ("resolveAll".equals(passMode) && gv.getStack() != null && !gv.getStack().isEmpty()) return true;
        PlayerControllerHuman p = controller();
        if (p == null) return false;
        var stack = p.getGame().getStack();
        return gui.shouldAutoPassPriority(gv.getPlayerTurn(), gv.getPhase(), stack.isEmpty(),
                !stack.isEmpty() && stack.peekAbility().getActivatingPlayer() == p.getPlayer(),
                p.getPlayer().getView().hasAvailableActions(), !p.getPlayer().getManaPool().isEmpty());
    }

    private void scheduleAutomatic(Snapshot s) {
        if (!shouldAutomate(s)) return;
        String key = String.valueOf(s.descriptor.get("requestId"));
        if (key.equals(scheduledKey)) return;
        scheduledKey = key;
        scheduler.schedule(() -> gui.executeInput(() -> {
            if (published.version != s.version || published.input != s.input || !shouldAutomate(published)) return;
            if (s.input instanceof InputPayMana) synchronized (manualPayments) { automatedPayments.add(s.input); }
            s.input.selectButtonOK();
            requestRefresh();
        }), s.input instanceof InputPayMana ? 16 : 120, TimeUnit.MILLISECONDS);
    }

    void submit(Map<String, Object> message) {
        String commandId = str(message.get("commandId"));
        if (commandId == null || commandId.isBlank() || commandId.length() > 128) return;
        CompletableFuture<Map<String, Object>> result;
        synchronized (commands) {
            result = commands.get(commandId);
            if (result != null) { result.thenAccept(gui::sendInteractionEvent); return; }
            // Preserve in-flight entries; completed history is bounded per match.
            if (commands.size() >= 256) commands.entrySet().removeIf(e -> e.getValue().isDone());
            if (commands.size() >= 256) {
                gui.sendInteractionEvent(ack(commandId, "rejected", "操作过多，请稍后再试")); return;
            }
            result = new CompletableFuture<>(); commands.put(commandId, result);
        }
        result.thenAccept(gui::sendInteractionEvent);
        CompletableFuture<Map<String, Object>> completion = result;
        Runnable run = () -> {
            try {
                Snapshot s = published;
                if (!Objects.equals(message.get("requestId"), s.descriptor.get("requestId"))
                        || number(message.get("stateVersion")) != s.version
                        || !Boolean.TRUE.equals(s.descriptor.get("ready"))) throw new IllegalArgumentException("局面已更新，请重新选择");
                String id = str(message.get("id"));
                if ("decide".equals(id)) {
                    if (number(message.get("reqId")) != gui.pendingReqId()) throw new IllegalArgumentException("该选择已结束");
                    gui.answerDecision(gui.pendingReqId(), picks(message.get("picks")), str(message.get("value")));
                } else {
                    if (gui.hasPendingDecision() || s.input != currentInput()) throw new IllegalArgumentException("当前操作已结束");
                    apply(s, message, id);
                }
                completion.complete(ack(commandId, "accepted", ""));
            } catch (Exception e) {
                completion.complete(ack(commandId, "rejected", e.getMessage() == null ? "操作未生效，请重试" : e.getMessage()));
            } finally { requestRefresh(); }
        };
        // A card command can be parked in a dialog. Its answer must never queue behind it.
        if ("decide".equals(message.get("id"))) run.run(); else gui.executeInput(run);
    }

    @SuppressWarnings("unchecked")
    private void apply(Snapshot s, Map<String, Object> m, String id) {
        Input input = s.input;
        PlayerControllerHuman p = controller();
        if (input == null || p == null) throw new IllegalArgumentException("当前无法操作");
        switch (id == null ? "" : id) {
            case "pass": case "ok":
                if (m.containsKey("cardIds")) {
                    if (!(input instanceof InputLondonMulligan mulligan) || !(m.get("cardIds") instanceof List<?> ids)
                            || ids.size() != mulligan.getCardsToReturn()) throw new IllegalArgumentException("请选择正确数量的置底卡牌");
                    List<Card> ordered = new ArrayList<>();
                    for (Object value : ids) {
                        if (!(value instanceof String fid) || !((List<String>) s.descriptor.get("legalCardIds")).contains(fid))
                            throw new IllegalArgumentException("这张牌当前不可置底");
                        CardView cv = gui.findCard(Integer.parseInt(fid));
                        Card card = cv == null ? null : p.getCard(cv);
                        if (card == null || ordered.contains(card)) throw new IllegalArgumentException("置底卡牌重复或已移区");
                        ordered.add(card);
                    }
                    if (!mulligan.setSelectedCardsForReturn(ordered)) throw new IllegalArgumentException("置底选择已失效");
                    input.selectButtonOK(); break;
                }
                if (!Boolean.TRUE.equals(s.descriptor.get("canConfirm"))) throw new IllegalArgumentException("当前无法确认");
                if (input instanceof InputPayMana) synchronized (manualPayments) { manualPayments.add(input); }
                input.selectButtonOK(); break;
            case "cancel":
                if (!Boolean.TRUE.equals(s.descriptor.get("canCancel"))) throw new IllegalArgumentException("当前无法取消");
                input.selectButtonCancel(); break;
            case "play": case "select": case "block": case "attack": {
                String fid = str(m.get("cardId"));
                if (!((List<String>) s.descriptor.get("legalCardIds")).contains(fid)) throw new IllegalArgumentException("这张牌当前不可操作");
                CardView cv = gui.findCard(Integer.parseInt(fid));
                Card card = cv == null ? null : p.getCard(cv);
                if (card == null) throw new IllegalArgumentException("卡牌已移区");
                if (input instanceof InputPayMana) synchronized (manualPayments) { manualPayments.add(input); }
                if ("block".equals(id)) {
                    if (!(input instanceof InputBlock)) throw new IllegalArgumentException("当前不是阻挡步骤");
                    String target = str(m.get("targetCardId"));
                    CardView targetView = target == null ? null : gui.findCard(Integer.parseInt(target));
                    Card attacker = targetView == null ? null : p.getCard(targetView);
                    if (attacker == null || input.getActivateAction(attacker) == null
                            || !input.selectCard(attacker, null, null)) throw new IllegalArgumentException("请选择进攻生物");
                }
                if ("attack".equals(id)) {
                    if (!(input instanceof InputAttack)) throw new IllegalArgumentException("当前不是进攻步骤");
                    String player = str(m.get("player"));
                    if (player != null) selectPlayer(s, player, p);
                }
                if (!input.selectCard(card, null, null)) throw new IllegalArgumentException("引擎未接受该操作");
                break;
            }
            case "selectPlayer": selectPlayer(s, str(m.get("player")), p); break;
            case "useMana": {
                if (!(input instanceof InputPayMana payment)) throw new IllegalArgumentException("当前不是付费步骤");
                String color = str(m.get("color"));
                if (color == null || !List.of("W", "U", "B", "R", "G", "C").contains(color)) throw new IllegalArgumentException("未知法术力");
                synchronized (manualPayments) { manualPayments.add(input); }
                payment.useManaFromPool("C".equals(color) ? MagicColor.COLORLESS : MagicColor.fromName(color));
                break;
            }
            default: throw new IllegalArgumentException("不支持的操作");
        }
    }

    @SuppressWarnings("unchecked")
    private void selectPlayer(Snapshot s, String token, PlayerControllerHuman p) {
        PlayerView pv = gui.resolvePlayer(token);
        if (pv == null || !((List<String>) s.descriptor.get("selectablePlayerIds")).contains(playerId(pv)))
            throw new IllegalArgumentException("该玩家不是合法目标");
        s.input.selectPlayer(p.getGame().getPlayer(pv), null);
    }

    private Map<String, Object> ack(String commandId, String outcome, String reason) {
        return Map.of("status", "commandAck", "commandId", commandId, "outcome", outcome,
                "reason", reason, "stateVersion", published.version);
    }
    private static String str(Object value) { return value == null ? null : String.valueOf(value); }
    private static long number(Object value) { return value instanceof Number n ? n.longValue() : -1; }
    private static int[] picks(Object value) {
        if (!(value instanceof List<?> list)) return new int[0];
        return list.stream().mapToInt(v -> v instanceof Number n ? n.intValue() : -1).toArray();
    }
    void stop() { scheduler.shutdownNow(); }
}
