package forge.web;

import com.google.common.eventbus.Subscribe;
import forge.game.GameView;
import forge.game.card.CardView;
import forge.game.event.*;
import forge.game.player.PlayerView;
import forge.game.mana.Mana;
import forge.card.MagicColor;

import java.util.*;
import java.util.function.Supplier;

/** Immutable visual history: fast engine events survive coalesced GUI snapshots. */
public final class WebPresentation {
    private final String streamId = UUID.randomUUID().toString();
    String streamId() { return streamId; }
    private final Deque<Map<String, Object>> events = new ArrayDeque<>();
    private final GameView game;
    private final Supplier<PlayerView> viewer;
    private final Runnable changed;
    private long sequence;
    private long delivered;
    private final Map<Integer, Set<Mana>> knownMana = new HashMap<>();

    WebPresentation(GameView game, Supplier<PlayerView> viewer, Runnable changed) {
        this.game = game;
        this.viewer = viewer;
        this.changed = changed;
        if (game.getGame() != null && game.getPlayers() != null) {
            for (PlayerView player : game.getPlayers()) rememberMana(player, false);
        }
    }

    @Subscribe public void receive(GameEvent event) {
        if (event instanceof GameEventCardTapped e && e.tapped()) {
            record("tap", e.card(), Map.of());
        } else if (event instanceof GameEventManaPool e) {
            rememberMana(e.player(), e.mode() == EventValueChangeType.Added);
        } else if (event instanceof GameEventSpellAbilityCast e) {
            record("cast", e.sa().getHostCard(), Map.of("abilityId", e.sa().getId(),
                    "stackId", e.si().getId(), "isSpell", e.sa().isSpell(), "targets", targets(e),
                    "stackKind", e.sa().isSpell() ? "spell" : e.si().isTrigger() ? "triggered" : "activated",
                    "note", e.si().getText() == null ? "" : e.si().getText()));
        } else if (event instanceof GameEventSpellResolved e) {
            record("resolve", e.spell().getHostCard(), Map.of("abilityId", e.spell().getId(),
                    "fizzled", e.hasFizzled(), "isSpell", e.spell().isSpell()));
        } else if (event instanceof GameEventSpellRemovedFromStack e) {
            record("leaveStack", e.sa().getHostCard(), Map.of("abilityId", e.sa().getId(), "isSpell", e.sa().isSpell()));
        } else if (event instanceof GameEventLandPlayed e) {
            record("land", e.land(), Map.of());
        } else if (event instanceof GameEventAttackersDeclared e) {
            for (var entry : e.attackersMap().entries()) {
                String target = entityId(entry.getKey());
                if (target != null) record("attacker", entry.getValue(), Map.of("defender", target));
            }
        } else if (event instanceof GameEventBlockersDeclared e) {
            for (var group : e.blockers().values()) for (var entry : group.entries()) {
                record("blocker", entry.getValue(), Map.of("attackerId", String.valueOf(entry.getKey().getId())));
            }
        } else if (event instanceof GameEventPlayerDamaged e && e.combat() && e.amount() > 0) {
            String target = entityId(e.target());
            if (target != null) record("combatDamage", e.source(), Map.of("target", target, "amount", e.amount(), "infect", e.infect(), "damageStep", damageStep()));
        } else if (event instanceof GameEventCardDamaged e && e.combat() && e.amount() > 0
                && e.card() != null && viewer.get() != null && e.card().canBeShownTo(viewer.get())) {
            record("combatDamage", e.source(), Map.of("target", "card:" + e.card().getId(), "amount", e.amount(), "damageType", e.type().name(), "damageStep", damageStep()));
        }
    }

    private String damageStep() {
        var phase = game.getGame() == null ? null : game.getGame().getPhaseHandler().getPhase();
        return phase == null ? "COMBAT_DAMAGE" : phase.name();
    }

    private String entityId(forge.game.GameEntityView entity) {
        if (entity instanceof CardView card) return "card:" + card.getId();
        if (!(entity instanceof PlayerView player)) return null;
        List<PlayerView> players = new ArrayList<>();
        if (game.getPlayers() != null) game.getPlayers().forEach(players::add);
        return GameViewSerializer.playerId(player, players);
    }

    /** Observe actual newly produced mana; equality intentionally uses object identity.
     * Two same-color units from one source can compare equal in the rules engine.
     */
    private synchronized void rememberMana(PlayerView view, boolean emit) {
        if (game.getGame() == null) return;
        var player = game.getGame().getPlayer(view);
        if (player == null) return;
        Set<Mana> previous = knownMana.getOrDefault(view.getId(), Collections.emptySet());
        Set<Mana> current = Collections.newSetFromMap(new IdentityHashMap<>());
        Map<Integer, List<String>> colors = new LinkedHashMap<>();
        Map<Integer, CardView> sources = new LinkedHashMap<>();
        for (Mana mana : player.getManaPool()) {
            current.add(mana);
            if (!emit || previous.contains(mana) || mana.getSourceCard() == null) continue;
            CardView card = mana.getSourceCard().getView();
            sources.putIfAbsent(card.getId(), card);
            String color = MagicColor.toShortString(mana.getColor());
            colors.computeIfAbsent(card.getId(), ignored -> new ArrayList<>()).add(color.isEmpty() ? "C" : color);
        }
        knownMana.put(view.getId(), current);
        List<PlayerView> players = new ArrayList<>();
        if (game.getPlayers() != null) game.getPlayers().forEach(players::add);
        for (var entry : colors.entrySet()) {
            record("mana", sources.get(entry.getKey()), Map.of("mana", List.copyOf(entry.getValue()),
                    "player", GameViewSerializer.playerId(view, players)));
        }
    }

    private List<Map<String, Object>> targets(GameEventSpellAbilityCast event) {
        List<PlayerView> players = new ArrayList<>();
        if (game.getPlayers() != null) game.getPlayers().forEach(players::add);
        List<Map<String,Object>> targets=new ArrayList<>();
        for(var part=event.si();part!=null;part=part.getSubInstance())targets.addAll(WebTargeting.stackTargets(part,players));
        return List.copyOf(targets);
    }

    private void record(String kind, CardView card, Map<String, Object> details) {
        PlayerView you = viewer.get();
        if (card == null || you == null || !card.canBeShownTo(you)) return;
        Map<String, Object> entry = new LinkedHashMap<>(details);
        entry.put("kind", kind);
        entry.put("card", Collections.unmodifiableMap(GameViewSerializer.visibleCardRef(card,you)));
        List<PlayerView> players = new ArrayList<>();
        if (game.getPlayers() != null) game.getPlayers().forEach(players::add);
        entry.putIfAbsent("player", GameViewSerializer.playerId(card.getController(), players));
        synchronized (this) {
            entry.put("sequence", ++sequence);
            events.addLast(Collections.unmodifiableMap(entry));
            trimDelivered();
        }
        changed.run();
    }

    synchronized Map<String, Object> snapshot() {
        return Map.of("streamId", streamId, "sequence", sequence, "events", List.copyOf(events), "manaEvents", true);
    }

    synchronized long sequence() { return sequence; }
    synchronized void acknowledge(long through) { delivered=Math.max(delivered,through);trimDelivered(); }
    private void trimDelivered() {
        // Preserve unsent events even when >128 occur before a coalesced state push.
        while(events.size()>128 && ((Number)events.getFirst().get("sequence")).longValue()<=delivered)events.removeFirst();
    }
}
