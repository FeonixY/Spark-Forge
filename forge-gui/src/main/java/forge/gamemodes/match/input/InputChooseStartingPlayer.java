package forge.gamemodes.match.input;

import forge.player.PlayerControllerHuman;

/** A play/draw choice with the normal confirmation semantics on every GUI. */
public final class InputChooseStartingPlayer extends InputConfirm {
    private static final long serialVersionUID = 1L;
    private final boolean firstGame;

    public InputChooseStartingPlayer(PlayerControllerHuman controller, String prompt,
            String playLabel, String drawLabel, boolean firstGame) {
        super(controller, prompt, playLabel, drawLabel, true);
        this.firstGame = firstGame;
    }

    public boolean isFirstGame() { return firstGame; }
}
