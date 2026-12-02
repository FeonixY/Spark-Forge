package forge.web;

import forge.game.GameView;
import forge.game.card.CardView;
import forge.game.player.PlayerView;
import forge.game.spellability.SpellAbility;
import java.util.*;

/** Identity-only target anchors; never grant permission to inspect a hidden card. */
final class WebTargeting {
    static Map<String,Object> describe(SpellAbility ability, PlayerView viewer, GameView game) {
        List<PlayerView> players=new ArrayList<>();
        if(game!=null && game.getPlayers()!=null) game.getPlayers().forEach(players::add);
        Map<String,Object> result=new LinkedHashMap<>();
        CardView source=ability.getHostCard().getView();
        result.put("sourceCardId",String.valueOf(source.getId()));
        result.put("sourceAbilityId",ability.getId());
        if(source.canBeShownTo(viewer)) {
            Map<String,Object> ref=new LinkedHashMap<>(GameViewSerializer.visibleCardRef(source,viewer));
            ref.put("stackKind",ability.isSpell()?"spell":ability.isTrigger()?"triggered":"activated");
            ref.put("presentationAbility",ability.getId());
            if(source.canFaceDownBeShownTo(viewer))ref.put("note",ability.toString());
            result.put("sourceCard",ref);
        }
        List<Map<String,Object>> targets=new ArrayList<>();
        // Sub-abilities can each target independently (e.g. different modes).
        for(SpellAbility part=ability;part!=null;part=part.getSubAbility()) {
            for(var card:part.getTargets().getTargetCards()) targets.add(cardAnchor(card.getView(),players));
            for(var player:part.getTargets().getTargetPlayers()) targets.add(Map.of("kind","player","player",GameViewSerializer.playerId(player.getView(),players)));
            for(var spell:part.getTargets().getTargetSpells()) {
                Map<String,Object> target=new LinkedHashMap<>(cardAnchor(spell.getHostCard().getView(),players));
                target.put("abilityId",spell.getId()); targets.add(target);
            }
        }
        result.put("targets",targets);
        return result;
    }
    static Map<String,Object> cardAnchor(CardView card,List<PlayerView> players) {
        Map<String,Object> target=new LinkedHashMap<>();
        target.put("kind","card"); target.put("fid",String.valueOf(card.getId()));
        if(card.getZone()!=null)target.put("zone",card.getZone().name());
        target.put("owner",GameViewSerializer.playerId(card.getOwner(),players));
        return target;
    }
    static List<Map<String,Object>> stackTargets(forge.game.spellability.StackItemView item,List<PlayerView> players) {
        List<Map<String,Object>> targets=new ArrayList<>();
        if(item.getTargetCards()!=null)for(var card:item.getTargetCards())targets.add(cardAnchor(card,players));
        if(item.getTargetPlayers()!=null)for(var player:item.getTargetPlayers())targets.add(Map.of("kind","player","player",GameViewSerializer.playerId(player,players),"name",player.getName()));
        if(item.getTargetSpellAbilityIds()!=null)for(Integer abilityId:item.getTargetSpellAbilityIds())targets.add(Map.of("kind","stack","abilityId",abilityId));
        return targets;
    }
}
