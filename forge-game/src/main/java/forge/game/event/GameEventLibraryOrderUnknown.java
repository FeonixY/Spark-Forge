package forge.game.event;

import forge.game.player.PlayerView;

/** End a private library operation whose resulting order cannot be inferred safely. */
public record GameEventLibraryOrderUnknown(PlayerView owner) implements GameEvent {
    @Override public <T> T visit(IGameEventVisitor<T> visitor) { return visitor.visit(this); }
}
