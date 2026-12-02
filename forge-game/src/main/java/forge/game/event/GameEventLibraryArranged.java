package forge.game.event;

import java.util.List;
import forge.game.card.CardView;
import forge.game.player.PlayerView;

/** Recipient-scoped, ordered result of a completed scry. Never broadcast as presentation data. */
public record GameEventLibraryArranged(PlayerView viewer, PlayerView owner,
        List<CardView> top, List<CardView> bottom, int lookedCount) implements GameEvent {
    public GameEventLibraryArranged(PlayerView viewer, PlayerView owner, List<CardView> top, List<CardView> bottom) {
        this(viewer, owner, top, bottom, top.size() + bottom.size());
    }
    public GameEventLibraryArranged { top = List.copyOf(top); bottom = List.copyOf(bottom); }
    @Override public <T> T visit(IGameEventVisitor<T> visitor) { return visitor.visit(this); }
}
