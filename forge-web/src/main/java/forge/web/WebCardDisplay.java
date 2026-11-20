package forge.web;

import forge.ai.ComputerUtilMana;
import forge.ai.ComputerUtilAbility;
import forge.game.cost.CostPayment;
import forge.ai.PlayerControllerAi;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** Read-only display estimates; payment and mode choices remain in the real cast. */
final class WebCardDisplay {
    private WebCardDisplay() {}

    /** Separate from permission to begin an unpaid cast. No payment is executed. */
    static boolean canCastNow(Card card, Player player) {
        if (card.isFaceDown()) return false;
        var castFrom = card.getCastFrom();
        AtomicReference<Boolean> result = new AtomicReference<>(false);
        try {
            player.runWithControllerForCurrentThread(() -> {
                for (SpellAbility ability : card.getAllPossibleAbilities(player, true)) {
                    if (ability.isLandAbility()) { result.set(true); return; }
                    if (ability.isManaAbility()) continue;
                    SpellAbility spell = ability.copy(player);
                    if (spell.getPayCosts() != null &&
                            (!ComputerUtilMana.canPayManaCost(spell, player, 0, false)
                             || !CostPayment.canPayAdditionalCosts(spell.getPayCosts(), spell, false, player))) continue;
                    if (ComputerUtilAbility.isFullyTargetable(spell)) { result.set(true); return; }
                }
            }, new PlayerControllerAi(player.getGame(), player, player.getOriginalLobbyPlayer()));
            return result.get();
        } finally { card.setCastFrom(castFrom); }
    }

    static String manaCost(Card card, Player player) {
        if (card.isLand() || card.isFaceDown()) return null;
        List<SpellAbility> spells = card.getAllPossibleAbilities(player, true).stream()
                .filter(SpellAbility::isSpell).toList();
        if (spells.size() != 1) return null;
        SpellAbility spell = spells.get(0).copy(player);
        if (spell.getPayCosts() == null || !spell.getPayCosts().isOnlyManaCost()
                || spell.getPayCosts().getTotalMana().countX() != 0
                || spell.getPayCosts().getTotalMana().hasPhyrexian()
                || spell.hasParam("Announce") || spell.isCastFaceDown()) return null;
        var castFrom = card.getCastFrom();
        AtomicReference<String> result = new AtomicReference<>();
        try {
            player.runWithControllerForCurrentThread(() -> result.set(ComputerUtilMana.calculateManaCost(
                    spell.getPayCosts(), spell, player, true, 0, false).toManaCost().toString()),
                    new PlayerControllerAi(player.getGame(), player, player.getOriginalLobbyPlayer()));
            return result.get();
        } finally {
            card.setCastFrom(castFrom);
        }
    }
}
