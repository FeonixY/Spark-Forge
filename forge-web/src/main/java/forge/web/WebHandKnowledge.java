package forge.web;

import com.google.common.eventbus.Subscribe;
import forge.game.GameView;
import forge.game.card.CardView;
import forge.game.event.*;
import forge.game.player.PlayerView;
import forge.game.zone.ZoneType;
import java.util.*;

/** Per-connection, recipient-scoped hand memory. Hidden slots never carry engine identities. */
final class WebHandKnowledge {
    private record Seat(int viewer, int owner) {}
    private final Map<Seat, Set<Integer>> hands = new HashMap<>();
    private final Map<Seat, Map<Integer,String>> handles = new HashMap<>();
    private final GameView game;
    private final Runnable changed;
    private WebLibraryKnowledge library;
    void setLibraryKnowledge(WebLibraryKnowledge library) { this.library=library; }

    WebHandKnowledge(GameView game, Runnable changed) { this.game = game; this.changed = changed; }
    private Set<Integer> memory(Map<Seat, Set<Integer>> map, PlayerView viewer, PlayerView owner) {
        return map.computeIfAbsent(new Seat(viewer.getId(), owner.getId()), k -> new HashSet<>());
    }
    private static boolean publicZone(ZoneType zone) {
        return zone != null && switch (zone) {
            case Battlefield, Graveyard, Stack, Exile, Command, Ante -> true;
            default -> false;
        };
    }
    private static boolean visible(CardView card, ZoneType zone, PlayerView viewer) {
        return card != null && (publicZone(zone) || card.mayPlayerLook(viewer))
                && (!card.isFaceDown() || card.canFaceDownBeShownTo(viewer));
    }
    @Subscribe public synchronized void receive(GameEvent event) {
        if (event instanceof GameEventCardsRevealed e && e.viewer() != null && e.owner() != null
                && !e.viewer().equals(e.owner())) {
            Map<Seat, Set<Integer>> target = hands;
            // A revealed candidate pool does not identify a later private selection.
            if (e.zone() == ZoneType.Hand)
                for (CardView card : e.cards()) memory(target, e.viewer(), e.owner()).add(card.getId());
        } else if (event instanceof GameEventCardChangeZone e) {
            if (e.from() != null && e.to() != null) for (PlayerView observer : game.getPlayers()) {
                PlayerView from = e.from().player(), to = e.to().player();
                ZoneType origin = e.from().zoneType(), destination = e.to().zoneType();
                int id = e.card().getId();
                boolean originVisible = e.originViewers().contains(observer) || visible(e.originCard(), origin, observer);
                boolean destinationVisible = !e.destinationHidden() && visible(e.destinationCard(), destination, observer);
                if (origin == ZoneType.Hand && from != null && !observer.equals(from)) {
                    Set<Integer> known = memory(hands, observer, from);
                    // Removing only the secret engine id would tell the observer which card left.
                    Seat seat = new Seat(observer.getId(), from.getId());
                    if (!destinationVisible && !originVisible) { known.clear(); handles.remove(seat); }
                    else { known.remove(id); if (handles.containsKey(seat)) handles.get(seat).remove(id); }
                }
                boolean wasRevealed = e.identityViewers().contains(observer)
                        || library != null && library.knowsOrigin(observer,e);
                if (destination == ZoneType.Hand && to != null && !observer.equals(to)
                        && !e.destinationHidden() && (originVisible || wasRevealed)) memory(hands, observer, to).add(id);
            }
        } else if (event instanceof GameEventGameRestarted || event instanceof GameEventGameStarted) {
            hands.clear(); handles.clear();
        } else return;
        changed.run();
    }

    private boolean known(PlayerView observer, PlayerView owner, CardView card) {
        return observer != null && (card.canBeShownTo(observer)
                || memory(hands, observer, owner).contains(card.getId()));
    }

    @SuppressWarnings("unchecked") synchronized void enrich(Map<String, Object> root, PlayerView viewer) {
        if (viewer == null || game.getPlayers() == null) return;
        List<PlayerView> seats = new ArrayList<>(); game.getPlayers().forEach(seats::add);
        List<Map<String,Object>> rows = (List<Map<String,Object>>)(List<?>)root.get("players");
        for (PlayerView owner : seats) {
            var hand = owner.getHand(); if (hand == null) continue;
            // Prune departed instances even when setup/dev tools bypass ordinary zone events.
            Set<Integer> current = new HashSet<>(); hand.forEach(c -> current.add(c.getId()));
            for (var entry : hands.entrySet()) if (entry.getKey().owner() == owner.getId()) entry.getValue().retainAll(current);
            for (var entry : handles.entrySet()) if (entry.getKey().owner() == owner.getId()) entry.getValue().keySet().retainAll(current);
            if (owner.equals(viewer)) {
                List<Map<String,Object>> own = (List<Map<String,Object>>)(List<?>)root.get("hand");
                for (Map<String,Object> ref : own) {
                    int id = Integer.parseInt(String.valueOf(ref.get("fid")));
                    for (CardView card : hand) if (card.getId() == id) {
                        boolean shown = seats.stream().anyMatch(p -> p.isOpponentOf(owner) && known(p, owner, card));
                        ref.put("revealedToOpponent", shown);
                    }
                }
            } else {
                List<Map<String,Object>> cards = new ArrayList<>();
                // A remembered identity has no relationship to a hidden card's physical hand position.
                for (CardView card : hand) if (known(viewer, owner, card)) {
                    Map<String,Object> ref = GameViewSerializer.cardRef(card);
                    String handle = handles.computeIfAbsent(new Seat(viewer.getId(), owner.getId()), k -> new HashMap<>())
                            .computeIfAbsent(card.getId(), k -> "known:" + UUID.randomUUID());
                    // Read-only hand identities must not correlate with a later secret zone move.
                    if(String.valueOf(card.getId()).equals(String.valueOf(ref.get("id"))))ref.put("id",handle);
                    ref.put("fid", handle); ref.put("known", true); ref.put("key", handle); cards.add(ref);
                }
                cards.sort(Comparator.comparing(ref -> String.valueOf(ref.get("key"))));
                int unknown = hand.size() - cards.size();
                for (int i=0; i<unknown; i++) cards.add(Map.of("key", "back:" + i, "faceDown", true));
                String ownerId = GameViewSerializer.playerId(owner, seats);
                for (Map<String,Object> row : rows) if (ownerId.equals(row.get("id"))) row.put("hand", cards);
            }
        }
    }
}
