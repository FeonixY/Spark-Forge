package forge.game.event;

import java.util.List;
import forge.game.card.CardView;
import forge.game.player.PlayerView;
import forge.game.zone.ZoneType;

/** An explicit rules reveal/look, addressed to one recipient (not a broadcast permission). */
public record GameEventCardsRevealed(PlayerView viewer, PlayerView owner, ZoneType zone,
        List<CardView> cards) implements GameEvent {
    public GameEventCardsRevealed { cards = List.copyOf(cards); }
    @Override public <T> T visit(IGameEventVisitor<T> visitor) { return visitor.visit(this); }
}
