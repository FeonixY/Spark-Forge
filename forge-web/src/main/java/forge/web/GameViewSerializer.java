package forge.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.common.collect.Multiset;

import forge.card.CardType.CoreType;
import forge.card.CardType.Supertype;
import forge.card.MagicColor;
import forge.game.GameView;
import forge.game.card.CardView;
import forge.game.card.CardView.CardStateView;
import forge.game.card.CounterType;
import forge.game.phase.PhaseType;
import forge.game.player.PlayerView;
import forge.game.zone.ZoneType;

/**
 * Maps a Forge {@link GameView} to the Spark browser JSON contract consumed by
 * Spark-Web/battle.html. Pure and side-effect free so it can be unit-tested and
 * called from any thread that holds a consistent GameView snapshot.
 *
 * <p>Contract (see Spark-Web/mock_gameview.json):
 * <pre>
 * { you, turn, priority, phase, prompt,
 *   players:[{id,name,life,handCount,libraryCount,graveyardCount,mana{W,U,B,R,G,C},battlefield:[cardRef]}],
 *   hand:[cardRef], stack:[cardRef], actions:[{id,label,cardId?}] }
 * cardRef = {id,fid,name,zh,zone,tapped,types[],typeLine,colors[],manaCost,printedManaCost,
 *            rulesText,power,toughness,loyalty,counters[],art,img,imgen,(controller,note)}
 * </pre>
 *
 * <p>The bundled CardIndex resolves Scryfall image identity and Chinese names;
 * {@code fid} always retains the engine ID used by gameplay commands.
 */
public final class GameViewSerializer {
    private GameViewSerializer() {}

    /** Build the full contract object and serialize to a JSON string. */
    public static String serialize(GameView gv, PlayerView you, String prompt,
                                   List<Map<String, Object>> actions) {
        return Json.write(toMap(gv, you, prompt, actions));
    }

    /** Build the contract as a Map (useful for tests / inspection). */
    public static Map<String, Object> toMap(GameView gv, PlayerView you, String prompt,
                                            List<Map<String, Object>> actions) {
        List<PlayerView> players = new ArrayList<>();
        if (gv != null && gv.getPlayers() != null) {
            for (PlayerView pv : gv.getPlayers()) players.add(pv);
        }

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("you", playerId(you, players));
        root.put("turn", gv == null ? null : playerId(gv.getPlayerTurn(), players));
        root.put("priority", playerId(priorityPlayer(players), players));
        root.put("phase", phaseCode(gv == null ? null : gv.getPhase()));
        // Raw phase step (additive): lets the browser distinguish combat sub-steps
        // (declare-attackers vs declare-blockers) that phaseCode() collapses to "COMBAT".
        root.put("step", gv == null || gv.getPhase() == null ? "" : gv.getPhase().name());
        root.put("prompt", prompt == null ? "" : prompt);
        // End-of-game signals (additive): drive the browser's "next game / match over" UI.
        if (gv != null) {
            root.put("gameOver", gv.isGameOver());
            root.put("matchOver", gv.isMatchOver());
            if (gv.isGameOver()) root.put("winner", gv.getWinningPlayerName());
        }

        List<Object> playersJson = new ArrayList<>();
        for (PlayerView pv : players) {
            playersJson.add(playerToMap(pv, players, you));
        }
        root.put("players", playersJson);

        // Human hand (revealed to the controlling player).
        List<Object> hand = new ArrayList<>();
        if (you != null && you.getHand() != null) {
            for (CardView cv : you.getHand()) hand.add(visibleCardRef(cv, you));
        }
        root.put("hand", hand);
        Map<String,Object> related = new LinkedHashMap<>();
        java.util.Set<Integer> relatedVisited=new java.util.HashSet<>();
        for (PlayerView player : players) {
            for (ZoneType zone : List.of(ZoneType.Battlefield,ZoneType.Graveyard,ZoneType.Exile,ZoneType.Command)) {
                var cards=player.getCards(zone); if (cards==null) continue;
                for (CardView card : cards) {
                    collectRelated(related,card,you,relatedVisited);
                }
            }
        }
        if (!related.isEmpty()) root.put("relatedCards",related);

        // Stack (top-most last, matching Forge order). Each item carries its targets
        // (card + player names) so the browser can show what each spell/ability points at.
        List<Object> stack = new ArrayList<>();
        if (gv != null && gv.getStack() != null) {
            for (forge.game.spellability.StackItemView si : gv.getStack()) {
                CardView src = si.getSourceCard();
                Map<String, Object> ref = src != null ? visibleCardRef(src,you) : new LinkedHashMap<>();
                // Stack identity belongs to the spell/ability, not its source card.
                ref.put("stackId", String.valueOf(si.getId()));
                ref.put("presentationAbility",si.getAbilityId());
                ref.put("stackKind", si.isAbility() ? (si.isTrigger() ? "triggered" : "activated") : "spell");
                ref.put("controller", playerId(si.getActivatingPlayer(), players));
                if (si.getText() != null && !si.getText().isEmpty()) {
                    ref.put("note", si.getText());
                }
                List<Object> tgts = new ArrayList<>();
                if (si.getTargetCards() != null) {
                    for (CardView tc : si.getTargetCards()) {
                        String en = tc.canBeShownTo(you) && tc.canFaceDownBeShownTo(you)
                                ? (tc.getCurrentState() != null ? tc.getCurrentState().getName() : tc.getName()) : "Unknown";
                        CardImage ti = resolveImage(en, tc.getId());
                        Map<String, Object> t = new LinkedHashMap<>();
                        t.put("kind", "card");
                        t.put("name", (ti.zh != null && !ti.zh.isEmpty()) ? ti.zh : (en == null ? "?" : en));
                        t.put("fid", String.valueOf(tc.getId()));
                        if(tc.getZone()!=null)t.put("zone",tc.getZone().name());
                        t.put("owner",playerId(tc.getOwner(),players));
                        tgts.add(t);
                    }
                }
                if (si.getTargetPlayers() != null) {
                    for (PlayerView tp : si.getTargetPlayers()) {
                        Map<String, Object> t = new LinkedHashMap<>();
                        t.put("kind", "player");
                        t.put("name", tp.getName());
                        t.put("player", playerId(tp, players));
                        tgts.add(t);
                    }
                }
                if(si.getTargetSpellAbilityIds()!=null)for(Integer abilityId:si.getTargetSpellAbilityIds())
                    tgts.add(Map.of("kind","stack","abilityId",abilityId));
                // Each sub-instance has its own target list (multi-mode spells).
                for(var part=si.getSubInstance();part!=null;part=part.getSubInstance())
                    tgts.addAll(WebTargeting.stackTargets(part,players));
                if (!tgts.isEmpty()) ref.put("targets", tgts);
                stack.add(ref);
            }
        }
        root.put("stack", stack);

        // Combat (additive): straight from the engine's CombatView so BOTH players'
        // attackers/blockers and the who-attacks/blocks-whom relationships can be marked
        // in the browser. combat = { attackers:[{fid, defender, blockedBy:[fid]}] } or null.
        // defender = "p1"/"p2" for a player, or "card:<fid>" for a planeswalker.
        forge.game.combat.CombatView cv = gv != null ? gv.getCombat() : null;
        if (cv != null && cv.getNumAttackers() > 0) {
            List<Object> atks = new ArrayList<>();
            for (CardView atk : cv.getAttackers()) {
                if (atk == null) continue;
                Map<String, Object> a = new LinkedHashMap<>();
                a.put("fid", String.valueOf(atk.getId()));
                a.put("defender", entityId(cv.getDefender(atk), players));
                List<Object> bl = new ArrayList<>();
                var blockers = cv.getBlockers(atk);
                if (blockers != null) {
                    for (CardView b : blockers) if (b != null) bl.add(String.valueOf(b.getId()));
                }
                if (!bl.isEmpty()) a.put("blockedBy", bl);
                atks.add(a);
            }
            Map<String, Object> combat = new LinkedHashMap<>();
            combat.put("attackers", atks);
            root.put("combat", combat);
        } else {
            root.put("combat", null);
        }

        root.put("actions", actions == null ? new ArrayList<>() : actions);
        return root;
    }

    /** Map a combat defender to a wire id: "p1"/"p2" for a player, "card:&lt;fid&gt;" for a planeswalker. */
    private static String entityId(forge.game.GameEntityView e, List<PlayerView> players) {
        if (e == null) return null;
        if (e instanceof PlayerView) return playerId((PlayerView) e, players);
        if (e instanceof CardView) return "card:" + ((CardView) e).getId();
        return null;
    }

    private static Map<String, Object> playerToMap(PlayerView pv, List<PlayerView> players, PlayerView viewer) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("id", playerId(pv, players));
        p.put("name", pv.getName());
        p.put("fid", String.valueOf(pv.getId()));
        p.put("life", pv.getLife());
        p.put("handCount", pv.getZoneSize(ZoneType.Hand));
        p.put("libraryCount", pv.getZoneSize(ZoneType.Library));
        p.put("graveyardCount", pv.getZoneSize(ZoneType.Graveyard));
        p.put("exileCount", pv.getZoneSize(ZoneType.Exile));
        // Graveyard and exile are public zones — send their contents so the browser can
        // show them on demand (library stays count-only; hidden info is never serialized).
        p.put("graveyard", zoneRefs(pv, ZoneType.Graveyard, viewer));
        p.put("exile", zoneRefs(pv, ZoneType.Exile, viewer));
        // Command zone is public (emblems, commanders, companion + companion effect,
        // detached "this-turn" effect cards). The browser reads it for the left-column
        // companion/effect tab and the battlefield-side effect icons.
        p.put("command", zoneRefs(pv, ZoneType.Command, viewer));
        if (pv.equals(viewer)) p.put("sideboard", zoneRefs(pv,ZoneType.Sideboard,viewer));
        // Only continuous rules permissions expose exact slots here. Temporary search/choice
        // permission exposes faces in its decision, not library order. Persistent observed
        // positions are added by WebLibraryKnowledge, with pos = index from the top. Hidden
        // library cards are never serialized — the browser shows card backs for the rest.
        List<Object> libKnown = new ArrayList<>();
        var lib = pv.getCards(ZoneType.Library);
        if (lib != null) {
            int pos = 0;
            for (CardView cv : lib) {
                if (viewer != null && cv.mayPlayerLookLibraryPosition(viewer) && !cv.isFaceDown()) {
                    Map<String, Object> e = cardRef(cv);
                    e.put("pos", pos);
                    libKnown.add(e);
                }
                pos++;
            }
        }
        p.put("libraryKnown", libKnown);

        Map<String, Object> mana = new LinkedHashMap<>();
        mana.put("W", pv.getMana(MagicColor.WHITE));
        mana.put("U", pv.getMana(MagicColor.BLUE));
        mana.put("B", pv.getMana(MagicColor.BLACK));
        mana.put("R", pv.getMana(MagicColor.RED));
        mana.put("G", pv.getMana(MagicColor.GREEN));
        mana.put("C", pv.getMana(MagicColor.COLORLESS));
        p.put("mana", mana);

        List<Object> bf = new ArrayList<>();
        if (pv.getBattlefield() != null) {
            for (CardView cv : pv.getBattlefield()) bf.add(visibleCardRef(cv,viewer));
        }
        p.put("battlefield", bf);
        return p;
    }

    private static void collectRelated(Map<String,Object> graph,CardView source,PlayerView viewer,java.util.Set<Integer> visited) {
        if (viewer==null || !source.canBeShownTo(viewer) || (source.getZone()!=ZoneType.Battlefield&&!source.canFaceDownBeShownTo(viewer))
                || !visited.add(source.getId())) return;
        List<Object> groups=new ArrayList<>();
        relatedGroup(graph,groups,source,"attachment","附着的牌",source.getAttachedCards(),viewer,visited);
        relatedGroup(graph,groups,source,"mutate","合变组成",source.getMergedCardsCollection(),viewer,visited);
        // Imprinted cards are often also in ExiledCards. Show that physical card once,
        // with the more specific relationship, and retain its direct parent.
        List<CardView> exiled=new ArrayList<>();
        if(source.getExiledCards()!=null)for(CardView c:source.getExiledCards())
            if(source.getImprintedCards()==null || !source.getImprintedCards().contains(c))exiled.add(c);
        relatedGroup(graph,groups,source,"exile","放逐的牌",exiled,viewer,visited);
        relatedGroup(graph,groups,source,"imprint","压印的牌",source.getImprintedCards(),viewer,visited);
        if(!groups.isEmpty())graph.put(String.valueOf(source.getId()),groups);
    }

    private static void relatedGroup(Map<String,Object> graph,List<Object> groups,CardView source,String kind,String label,
                                     Iterable<CardView> cards,PlayerView viewer,java.util.Set<Integer> visited) {
        List<Object> visible=new ArrayList<>();int index=0;
        if(cards!=null)for(CardView card:cards) {
            // Forge's merged collection starts with the printed top card. The board
            // already displays that face. Lower pieces are presentation objects,
            // never independent engine targets, even when one shares the root's id.
            if(kind.equals("mutate") && index++==0)continue;
            boolean known=card.canBeShownTo(viewer)&&card.canFaceDownBeShownTo(viewer);
            Map<String,Object> ref=new LinkedHashMap<>();
            if(known) {
                CardView printed=kind.equals("mutate")&&card.getId()==source.getId()?card.getBackup():null;
                ref.putAll(visibleCardRef(printed==null?card:printed,viewer));
            } else if(kind.equals("attachment")&&card.getZone()==ZoneType.Battlefield&&card.canBeShownTo(viewer))ref.putAll(visibleCardRef(card,viewer));
            else ref.put("faceDown",true);
            if(kind.equals("mutate")) {
                ref.remove("fid");ref.put("displayOnly",true);
                ref.put("relatedKey",source.getId()+":mutate:"+(known?card.getId():"back:"+index));
            }
            visible.add(ref);
            if(!kind.equals("mutate")&&known)collectRelated(graph,card,viewer,visited);
        }
        if(!visible.isEmpty())groups.add(Map.of("kind",kind,"label",label,"sourceId",String.valueOf(source.getId()),
                "source",visibleCardRef(source,viewer),"cards",visible));
    }

    /** Serialize a public zone's cards to cardRefs (empty list if none/hidden). */
    private static List<Object> zoneRefs(PlayerView pv, ZoneType zone, PlayerView viewer) {
        List<Object> out = new ArrayList<>();
        var coll = pv.getCards(zone);
        if (coll != null) for (CardView cv : coll) out.add(visibleCardRef(cv,viewer));
        return out;
    }

    /** Build a cardRef per the contract. */
    public static Map<String, Object> cardRef(CardView cv) {
        return cardRef(cv, cv.getCurrentState());
    }

    /** Public facedown objects retain legal action ids/public stats, never their printed identity. */
    public static Map<String,Object> visibleCardRef(CardView card, PlayerView viewer) {
        if (card.canBeShownTo(viewer) && card.canFaceDownBeShownTo(viewer)) {
            CardStateView state = card.isFaceDown() && card.getAlternateState() != null ? card.getAlternateState() : card.getCurrentState();
            Map<String,Object> ref=cardRef(card,state);
            if(card.isFaceDown())ref.put("faceDownObject",true);
            return ref;
        }
        Map<String,Object> ref=new LinkedHashMap<>();
        ref.put("fid",String.valueOf(card.getId()));ref.put("faceDown",true);
        if(card.getZone()==ZoneType.Battlefield||card.getZone()==ZoneType.Stack) {
            Map<String,Object> publicState=cardRef(card);
            for(String key:List.of("tapped","zone","power","toughness","counters","types"))ref.put(key,publicState.get(key));
        }
        return ref;
    }

    private static Map<String,Object> cardRef(CardView cv, CardStateView st) {
        return cardRef(cv, st, true);
    }

    private static Map<String,Object> cardRef(CardView cv, CardStateView st, boolean presentation) {
        Map<String, Object> ref = new LinkedHashMap<>();

        String name = st != null ? st.getName() : cv.getName();
        // Resolve Scryfall id + Chinese name + mtgch image URLs from the bundled index.
        CardImage img = resolveImage(name, cv.getId());
        String artHalf = "";
        if (cv.isSplitCard() && cv.getLeftSplitState() != null && cv.getRightSplitState() != null) {
            String joined = cv.getLeftSplitState().getName() + " // " + cv.getRightSplitState().getName();
            CardImage printed = resolveImage(joined, cv.getId());
            if (!printed.imgen.isEmpty()) {
                img = new CardImage(printed.id, joined.equals(name) ? printed.zh : "", printed.img, printed.imgen);
                if (st == cv.getLeftSplitState()) artHalf = "left";
                if (st == cv.getRightSplitState()) artHalf = "right";
            }
        }
        ref.put("id", img.id);
        // Forge engine id (additive): the stable integer key the browser must send back
        // as {@code cardId} for select/play, since {@code id} above may be a Scryfall id.
        ref.put("fid", String.valueOf(cv.getId()));
        ref.put("name", name == null || name.isEmpty() ? "???" : name);
        ref.put("zh", img.zh);
        ref.put("tapped", cv.isTapped());
        ref.put("zone", cv.getZone() == null ? "" : cv.getZone().name());
        // The browser assembles ordinary card faces from art and live engine fields.
        ref.put("art", img.imgen.replace("/normal/", "/art_crop/"));
        if (!artHalf.isEmpty()) ref.put("artHalf", artHalf);
        ref.put("manaCost", st == null || st.getManaCost() == null ? "" : st.getManaCost().toString());
        ref.put("manaValue", st == null || st.getManaCost() == null ? 0 : st.getManaCost().getCMC());
        ref.put("printedManaCost", st == null || st.getOriginalManaCost() == null ? "" : st.getOriginalManaCost().toString());
        ref.put("typeLine", st == null || st.getType() == null ? "" : st.getType().toString());
        ref.put("rulesText", st == null ? "" : st.getOracleText());
        WebCardText.Text text = WebCardText.lookup(name);
        if (text != null && !cv.isFaceDown()) {
            if (img.zh == null || img.zh.isBlank()) ref.put("zh", text.name());
            if (!text.type().isBlank()) ref.put("typeLineZh", text.type());
            if (!text.rules().isBlank()) ref.put("rulesTextZh", text.rules());
        }
        ref.put("loyalty", st != null && st.isPlaneswalker() ? st.getLoyalty() : "");
        ref.put("defense", st != null && st.getType() != null && st.getType().isBattle() ? st.getDefense() : "");
        ref.put("faceState", st == null ? "Original" : st.getState().name());
        if (st != null && st.getType() != null) ref.put("subtypes", new ArrayList<>(st.getType().getSubtypes()));
        if (cv.getController() != null) ref.put("controllerId", String.valueOf(cv.getController().getId()));
        List<String> colors = new ArrayList<>();
        if (st != null && st.getColors() != null) {
            byte[] masks = {MagicColor.WHITE, MagicColor.BLUE, MagicColor.BLACK, MagicColor.RED, MagicColor.GREEN};
            String[] symbols = {"W", "U", "B", "R", "G"};
            for (int i = 0; i < masks.length; i++) if (st.getColors().hasAnyColor(masks[i])) colors.add(symbols[i]);
        }
        ref.put("colors", colors);
        // A land remains colorless as a game object; its frame reflects the mana it produces.
        List<String> producedManaColors = new ArrayList<>();
        if (st != null && !cv.isFaceDown()) {
            var produced = st.origProduceMana();
            byte[] masks = {MagicColor.WHITE, MagicColor.BLUE, MagicColor.BLACK, MagicColor.RED, MagicColor.GREEN};
            String[] symbols = {"W", "U", "B", "R", "G"};
            for (int i = 0; i < masks.length; i++) {
                if (st.origProduceAnyMana() || (produced != null && produced.hasAnyColor(masks[i])))
                    producedManaColors.add(symbols[i]);
            }
            if (producedManaColors.isEmpty() && produced != null && produced.isColorless()) producedManaColors.add("C");
        }
        ref.put("producedManaColors", producedManaColors);
        // Emblem flag (additive): drives the battlefield-side effect icon in the browser.
        if (cv.isEmblem()) ref.put("isEmblem", true);

        List<Object> types = new ArrayList<>();
        boolean isCreature = false;
        if (st != null && st.getType() != null) {
            for (Supertype s : st.getType().getSupertypes()) types.add(s.name());
            for (CoreType c : st.getType().getCoreTypes()) types.add(c.name());
            isCreature = st.getType().isCreature();
        }
        ref.put("types", types);

        // P/T only meaningful for creatures; contract uses "" otherwise.
        if (st != null && (isCreature || st.hasPrintedPT())) {
            ref.put("power", String.valueOf(st.getPower()));
            ref.put("toughness", String.valueOf(st.getToughness()));
        } else {
            ref.put("power", "");
            ref.put("toughness", "");
        }

        List<Object> counters = new ArrayList<>();
        Multiset<CounterType> ctrs = cv.getCounters();
        if (ctrs != null) {
            for (Multiset.Entry<CounterType> e : ctrs.entrySet()) {
                if (e.getCount() <= 0) continue;
                Map<String, Object> cm = new LinkedHashMap<>();
                cm.put("type", counterName(e.getElement()));
                cm.put("count", e.getCount());
                counters.add(cm);
            }
        }
        ref.put("counters", counters);

        ref.put("img", img.img);       // zhs (Chinese art) first
        ref.put("imgen", img.imgen);   // sf (English) fallback for the browser's onerror
        if (cv.isToken() && st != null && st.getState() != forge.card.CardStateName.FaceDown) {
            ref.put("isToken", true);
            String tokenImage = WebCardFace.tokenImage(st);
            if (!tokenImage.isEmpty()) {
                ref.put("img", tokenImage);ref.put("imgen", tokenImage);
                ref.put("art", tokenImage.replace("version=normal", "version=art_crop"));
            }
        }
        if (st != null && st.getState() != forge.card.CardStateName.FaceDown) {
            ref.put("presentation", WebCardFace.presentation(cv, st, ref));
        }
        if (presentation && st != null && st.getState() != forge.card.CardStateName.FaceDown) {
            List<Object> faces = new ArrayList<>();
            if (cv.isSplitCard()) {
                if (cv.getLeftSplitState() != null) faces.add(cardRef(cv, cv.getLeftSplitState(), false));
                if (cv.getRightSplitState() != null) faces.add(cardRef(cv, cv.getRightSplitState(), false));
            } else if (cv.getAlternateState() != null && !cv.isFlipCard()) {
                faces.add(cardRef(cv, cv.getAlternateState(), false));
            }
            if (!faces.isEmpty()) ref.put("faces", faces);
        }
        return ref;
    }

    // ---- image / id / zh resolution (shared with decision options) ----

    /** Resolved identity for a card: Scryfall id (or Forge id fallback), zh name, image URLs. */
    public static final class CardImage {
        public final String id, zh, img, imgen;
        CardImage(String id, String zh, String img, String imgen) {
            this.id = id; this.zh = zh; this.img = img; this.imgen = imgen;
        }
    }

    /**
     * Look up {@code englishName} in the bundled index. On a hit: id = Scryfall id,
     * zh = Chinese name, img/imgen = mtgch zhs/sf URLs. On a miss: id = the Forge
     * card id (as a stable key), zh/img/imgen empty.
     */
    public static CardImage resolveImage(String englishName, int forgeId) {
        CardIndex.Entry e = CardIndex.lookup(englishName);
        String scry = (e != null && e.id() != null && !e.id().isBlank()) ? e.id() : null;
        String id = scry != null ? scry : String.valueOf(forgeId);
        String zh = e != null ? e.zh() : "";
        String imgZhs = "", imgSf = "";
        if (scry != null && scry.length() >= 2) {
            imgZhs = mtgch("zhs", scry, e.face());
            imgSf = mtgch("sf", scry, e.face());
        }
        return new CardImage(id, zh, imgZhs, imgSf);
    }

    private static String mtgch(String lang, String scryId, String face) {
        return "https://images.mtgch.com/" + lang + "/normal/" + face + "/"
                + scryId.charAt(0) + "/" + scryId.charAt(1) + "/" + scryId + ".webp";
    }

    // ---- helpers ----

    private static String counterName(CounterType ct) {
        String n = ct.getName();
        if (n == null) return "";
        // Normalize the common P1P1 / M1M1 counters to the +1/+1 style the UI matches on.
        if (n.equalsIgnoreCase("P1P1")) return "+1/+1";
        if (n.equalsIgnoreCase("M1M1")) return "-1/-1";
        return n;
    }

    /** Stable "p1","p2",... id from position in the players list; human is whatever slot it occupies. */
    static String playerId(PlayerView pv, List<PlayerView> players) {
        if (pv == null) return null;
        for (int i = 0; i < players.size(); i++) {
            if (players.get(i) != null && players.get(i).getId() == pv.getId()) {
                return "p" + (i + 1);
            }
        }
        return "p" + (pv.getId());
    }

    private static PlayerView priorityPlayer(List<PlayerView> players) {
        for (PlayerView pv : players) {
            if (pv != null && pv.getHasPriority()) return pv;
        }
        return null;
    }

    /** Collapse Forge's granular phases into the 7-step contract vocabulary used by battle.html. */
    static String phaseCode(PhaseType phase) {
        if (phase == null) return "";
        switch (phase) {
            case UNTAP:  return "UNTAP";
            case UPKEEP: return "UPKEEP";
            case DRAW:   return "DRAW";
            case MAIN1:  return "MAIN1";
            case COMBAT_BEGIN:
            case COMBAT_DECLARE_ATTACKERS:
            case COMBAT_DECLARE_BLOCKERS:
            case COMBAT_FIRST_STRIKE_DAMAGE:
            case COMBAT_DAMAGE:
            case COMBAT_END:
                return "COMBAT";
            case MAIN2:  return "MAIN2";
            case END_OF_TURN:
            case CLEANUP:
                return "END";
            default:     return phase.name();
        }
    }
}
