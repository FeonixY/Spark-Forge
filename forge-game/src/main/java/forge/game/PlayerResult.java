package forge.game;

import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;

/** A public result, attributed to the player who performed the action. */
public record PlayerResult(Player player, String kind, String value) {
    public static String optionText(Object option) {
        if (option instanceof Player player) return player.getName();
        if (option instanceof Card card) return card.getTranslatedName();
        if (option instanceof SpellAbility ability) return ability.getDescription();
        return String.valueOf(option);
    }
}
