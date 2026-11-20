package forge.web;

import forge.game.phase.PhaseType;

/** Priority only: forced choices and combat declarations never enter this policy. */
final class WebPriorityPolicy {
    private WebPriorityPolicy() { }

    static boolean shouldPass(boolean fullControl, boolean explicitStop, boolean floatingMana,
            boolean ownTurn, PhaseType phase, boolean stackEmpty, boolean ownStack, boolean hasActions) {
        if (fullControl || explicitStop || floatingMana || phase == null) return false;
        // Keep the main phase open even with no affordable action, so casting can
        // begin and pause at payment while the player generates mana.
        if (ownTurn && stackEmpty && (phase == PhaseType.MAIN1 || phase == PhaseType.MAIN2)) return false;
        return (!stackEmpty && ownStack) || !hasActions;
    }
}
