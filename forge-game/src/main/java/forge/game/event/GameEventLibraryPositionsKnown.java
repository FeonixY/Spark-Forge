package forge.game.event;

import java.util.Map;
import forge.game.card.CardView;
import forge.game.player.PlayerView;

/** Only emit when this recipient knows both the identities and their exact positions. */
public record GameEventLibraryPositionsKnown(PlayerView viewer, PlayerView owner,
        Map<Integer, CardView> cards) implements GameEvent {
    public GameEventLibraryPositionsKnown { cards = Map.copyOf(cards); }
    @Override public <T> T visit(IGameEventVisitor<T> visitor) { return visitor.visit(this); }
}
