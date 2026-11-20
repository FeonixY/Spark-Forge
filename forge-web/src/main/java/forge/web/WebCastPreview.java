package forge.web;

import forge.ai.ComputerUtilMana;
import forge.ai.PlayerControllerAi;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;

import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

/** A read-only forecast using the same cost adjustment and solver as payment. */
final class WebCastPreview {
    static Map<String, Object> forCard(Card card, Player player) {
        List<SpellAbility> spells = card.getAllPossibleAbilities(player, true).stream()
                .filter(SpellAbility::isSpell).toList();
        // A choice of spell faces/modes/costs needs the real casting decision first.
        if (spells.size() != 1) return Map.of("sourceCardIds", List.of(), "available", false);
        SpellAbility spell = spells.get(0).copy(player);
        if (spell.getPayCosts() == null || !spell.getPayCosts().isOnlyManaCost()
                || spell.getPayCosts().getTotalMana().countX() != 0
                || spell.getPayCosts().getTotalMana().hasPhyrexian())
            return Map.of("sourceCardIds", List.of(), "available", false);
        AtomicReference<CardCollection> sources = new AtomicReference<>();
        player.runWithControllerForCurrentThread(() -> {
            var cost = ComputerUtilMana.calculateManaCost(spell.getPayCosts(), spell, player, true, 0, false);
            sources.set(ComputerUtilMana.getManaSourcesToPayCost(cost, spell, player, false));
        }, new PlayerControllerAi(player.getGame(), player, player.getOriginalLobbyPlayer()));
        CardCollection payment = sources.get();
        if (payment != null) for (Card source : payment) for (SpellAbility ability : source.getManaAbilities()) {
            if (ability.getPayCosts() == null) continue;
            if (ability.getPayCosts().getCostParts().stream().anyMatch(part ->
                    !(part instanceof forge.game.cost.CostTap) && !(part instanceof forge.game.cost.CostPartMana)))
                return Map.of("sourceCardIds", List.of(), "available", false);
        }
        return Map.of("sourceCardIds", payment == null ? List.of() : payment.stream()
                        .map(c -> String.valueOf(c.getId())).distinct().sorted().toList(),
                "available", payment != null);
    }
}
