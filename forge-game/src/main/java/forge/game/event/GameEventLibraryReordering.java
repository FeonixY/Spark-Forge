package forge.game.event;

import forge.game.player.PlayerView;

/** Start an atomic private top-of-library operation; intermediate engine moves aren't observations. */
public record GameEventLibraryReordering(PlayerView owner, int count) implements GameEvent {
    @Override public <T> T visit(IGameEventVisitor<T> visitor) { return visitor.visit(this); }
}
