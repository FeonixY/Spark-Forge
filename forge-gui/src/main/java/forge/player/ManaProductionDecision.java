package forge.player;

import java.util.Map;

import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.trigger.WrappedAbility;

/** Semantic context for production choices, independent of translated prompt text. */
final class ManaProductionDecision {
    private ManaProductionDecision() { }

    static boolean isProduction(SpellAbility sa) {
        return producingAbility(sa) != null;
    }

    private static SpellAbility producingAbility(SpellAbility sa) {
        if (sa == null) return null;
        if (sa.getApi() == ApiType.Mana || sa.getApi() == ApiType.ManaReflected
                || sa.getApi() == ApiType.ReplaceMana) return sa;
        // Only an immediate dependency qualifies. A separate future trigger (e.g.
        // Utopia Sprawl) must keep its ordinary persistent color setup browser.
        SpellAbility next = sa.getSubAbility();
        if (sa.getApi() == ApiType.ChooseColor && next != null && next.getApi() == ApiType.Mana
                && "Chosen".equals(next.getParam("Produced"))) return next;
        return null;
    }

    static void addDetails(SpellAbility sa, Map<String, String> details) {
        details.put("manaProduction", "true");
        details.put("manaAnchor", "source");
        if (sa == null) return;
        SpellAbility root = sa.getRootAbility();
        details.put("sourceAbilityId", String.valueOf(root.getId()));
        Card source = sa.getHostCard();
        if (source != null) {
            if (source.getZone() != null) details.put("sourceZone", source.getZone().getZoneType().name());
            SpellAbilityStackInstance instance = source.getGame().getStack().getInstanceMatchingSpellAbilityID(root);
            if (instance == null) {
                // Trigger wrappers have their own presentation ID. Match their
                // actual wrapped ability, never another ability from this card.
                for (SpellAbilityStackInstance candidate : source.getGame().getStack()) {
                    SpellAbility ability = candidate.getSpellAbility();
                    while (ability instanceof WrappedAbility wrapped) ability = wrapped.getWrappedAbility();
                    if (ability.getRootAbility().getId() == root.getId()) {
                        instance = candidate;
                        break;
                    }
                }
            }
            if (instance != null) {
                details.put("manaAnchor", "stack");
                details.put("sourceStackId", String.valueOf(instance.getId()));
                details.put("sourceAbilityId", String.valueOf(instance.getSpellAbility().getId()));
            }
        }
        Integer amount = fixedManaAmount(producingAbility(sa));
        if (amount != null) details.put("manaAmount", String.valueOf(amount));
    }

    /** Output in the selected color for this reply, before later replacements. */
    private static Integer fixedManaAmount(SpellAbility sa) {
        if (sa == null) return null;
        if (sa.getApi() == ApiType.ReplaceMana) {
            return "Any".equals(sa.getParam("ReplaceMana")) ? 1 : null;
        }
        String produced = sa.getParamOrDefault("Produced", "");
        if (sa.getApi() != ApiType.ManaReflected && !"Any".equals(produced)
                && !"Chosen".equals(produced) && !produced.startsWith("Combo ")) return null;
        String amount = sa.getParamOrDefault("Amount", "1");
        String each = sa.getParamOrDefault("Each", "1");
        String output = produced.startsWith("Combo ") ? each : amount;
        if (!output.matches("[0-9]+")) return null;
        try {
            return Integer.parseInt(output);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
