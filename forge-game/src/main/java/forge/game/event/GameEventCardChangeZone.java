package forge.game.event;

import forge.game.card.Card;
import forge.game.card.CardView;
import forge.game.zone.Zone;
import forge.game.zone.ZoneView;
import forge.util.TextUtil;

public record GameEventCardChangeZone(CardView card, ZoneView from, ZoneView to,
        CardView originCard, CardView destinationCard, boolean destinationHidden,
        Integer libraryOriginPosition, Integer libraryDestinationPosition,
        boolean libraryOriginKnown, boolean libraryDestinationKnown,
        java.util.List<forge.game.player.PlayerView> identityViewers,
        java.util.List<forge.game.player.PlayerView> originViewers) implements GameEvent {

    public GameEventCardChangeZone {
        identityViewers = java.util.List.copyOf(identityViewers);
        originViewers = java.util.List.copyOf(originViewers);
    }

    public GameEventCardChangeZone(CardView card, ZoneView from, ZoneView to,
            CardView originCard, CardView destinationCard, boolean destinationHidden) {
        this(card, from, to, originCard, destinationCard, destinationHidden, null, null, false, false, java.util.List.of(), java.util.List.of());
    }

    public GameEventCardChangeZone(CardView card, ZoneView from, ZoneView to) {
        this(card, from, to, card, card, card.isFaceDown());
    }

    public GameEventCardChangeZone(Card card, Zone zoneFrom, Zone zoneTo) {
        this(CardView.get(card),
             zoneFrom == null ? null : zoneFrom.getView(),
             zoneTo == null ? null : zoneTo.getView());
    }

    @Override
    public <T> T visit(IGameEventVisitor<T> visitor) {
        return visitor.visit(this);
    }

    /* (non-Javadoc)
     * @see java.lang.Object#toString()
     */
    @Override
    public String toString() {
        final String fromStr = from != null ? "" + from.zoneType() : "null";
        final String toStr = to != null ? "" + to.zoneType() : "null";
        return TextUtil.concatWithSpace("" + card, ":", TextUtil.enclosedBracket(fromStr), "->", TextUtil.enclosedBracket(toStr));
    }
}
