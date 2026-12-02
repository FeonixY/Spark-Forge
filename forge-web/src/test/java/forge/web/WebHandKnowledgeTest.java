package forge.web;

import forge.deck.Deck;
import forge.game.*;
import forge.game.card.*;
import forge.game.event.GameEventShuffle;
import forge.game.phase.PhaseType;
import forge.game.player.*;
import forge.game.zone.ZoneType;
import forge.model.FModel;
import forge.player.LobbyPlayerHuman;
import forge.player.PlayerControllerHuman;
import forge.trackable.TrackableCollection;
import org.testng.annotations.*;
import java.util.*;
import static org.testng.Assert.*;

public class WebHandKnowledgeTest {
    private Game game;
    private Player a,b;
    private WebGuiGame ga,gb;
    @BeforeClass public void initialize(){MatchBootstrap.ensureInitialized();}
    @BeforeMethod public void setup(){
        var seats=List.of(new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("A")),new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("B")));
        var rules=new GameRules(GameType.Constructed);game=new Game(seats,rules,new Match(rules,seats,"Hand knowledge"));
        a=game.getPlayers().get(0);b=game.getPlayers().get(1);game.setAge(GameStage.Play);
        a.updateOpponentsForView();b.updateOpponentsForView();
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1,a);game.getPhaseHandler().onStackResolved();
        ga=gui(a);gb=gui(b);
    }
    private WebGuiGame gui(Player p){
        var gui=new WebGuiGame();gui.setGameView(game.getView());gui.setDecisionTimeoutMs(1);
        var controller=(PlayerControllerHuman)p.getController();controller.setGui(gui);gui.setGameController(p.getView(),controller);
        var views=new TrackableCollection<PlayerView>();views.add(p.getView());gui.openView(views);return gui;
    }
    @AfterMethod public void close(){ga.stop();gb.stop();}
    private Card add(String name,Player p,ZoneType zone){
        var card=Card.fromPaperCard(FModel.getMagicDb().getCommonCards().getCard(name),p);
        card.setGameTimestamp(game.getNextTimestamp());p.getZone(zone).add(card);return card;
    }
    @SuppressWarnings("unchecked") private Map<String,Object> state(WebGuiGame gui){return (Map<String,Object>)Json.parse(gui.buildJson());}
    @SuppressWarnings("unchecked") private List<Map<String,Object>> own(WebGuiGame gui){return (List<Map<String,Object>>)(List<?>)state(gui).get("hand");}
    @SuppressWarnings("unchecked") private List<Map<String,Object>> opponent(WebGuiGame gui){
        var state=state(gui);for(Object row:(List<?>)state.get("players")){var p=(Map<String,Object>)row;if(!p.get("id").equals(state.get("you")))return (List<Map<String,Object>>)(List<?>)p.get("hand");}throw new AssertionError();
    }
    private long known(WebGuiGame gui){return opponent(gui).stream().filter(c->Boolean.TRUE.equals(c.get("known"))).count();}
    private void reveal(Player viewer,Player owner,Card... cards){viewer.getController().reveal(new CardCollection(Arrays.asList(cards)),ZoneType.Hand,owner);}
    private Card move(Card c,ZoneType zone){return game.getAction().moveTo(zone,c,null,forge.game.ability.AbilityKey.newMap());}

    @Test public void unknownSlotsHaveNoIdentity(){
        var secret=add("Lightning Bolt",b,ZoneType.Hand);add("Island",b,ZoneType.Hand);
        assertEquals(opponent(ga).size(),2);for(var ref:opponent(ga))assertEquals(ref.keySet(),Set.of("key","faceDown"));
        assertFalse(Json.write(opponent(ga)).contains("Lightning Bolt"));assertEquals(known(ga),0L);
    }
    @Test public void fullRevealPersistsAfterTemporaryPermissionsEndAndMarksOwner(){
        var bolt=add("Lightning Bolt",b,ZoneType.Hand);var island=add("Island",b,ZoneType.Hand);reveal(a,b,bolt,island);
        assertFalse(bolt.getView().canBeShownTo(a.getView()));assertEquals(known(ga),2L);
        assertTrue(opponent(ga).stream().noneMatch(c->Set.of(String.valueOf(bolt.getId()),String.valueOf(island.getId())).contains(String.valueOf(c.get("fid")))));
        assertTrue(own(gb).stream().allMatch(c->Boolean.TRUE.equals(c.get("revealedToOpponent"))));
        assertEquals(known(gb),0L);
    }
    @Test public void partialRevealAndNewDrawDoNotRevealTheRest(){
        var bolt=add("Lightning Bolt",b,ZoneType.Hand);add("Island",b,ZoneType.Hand);reveal(a,b,bolt);
        move(add("Mountain",b,ZoneType.Library),ZoneType.Hand);
        assertEquals(known(ga),1L);assertEquals(opponent(ga).size(),3);assertEquals(own(gb).stream().filter(c->Boolean.TRUE.equals(c.get("revealedToOpponent"))).count(),1L);
    }
    @Test public void publicDiscardOnlyRemovesTheDepartingKnownCard(){
        var bolt=add("Lightning Bolt",b,ZoneType.Hand);var island=add("Island",b,ZoneType.Hand);reveal(a,b,bolt,island);
        move(bolt,ZoneType.Graveyard);assertEquals(known(ga),1L);assertEquals(opponent(ga).get(0).get("name"),"Island");
    }
    @Test public void hiddenDepartureOfAnUnknownCardAlsoInvalidatesKnownCards(){
        var bolt=add("Lightning Bolt",b,ZoneType.Hand);var island=add("Island",b,ZoneType.Hand);reveal(a,b,bolt);
        move(island,ZoneType.Library);assertEquals(known(ga),0L);assertFalse(Boolean.TRUE.equals(own(gb).get(0).get("revealedToOpponent")));
    }
    @Test public void hiddenDepartureOfAKnownCardDoesNotExposeItsIdentity(){
        var bolt=add("Lightning Bolt",b,ZoneType.Hand);var island=add("Island",b,ZoneType.Hand);reveal(a,b,bolt,island);
        move(bolt,ZoneType.Library);assertEquals(known(ga),0L);
    }
    @Test public void faceDownExitInvalidatesMemory(){
        var bolt=add("Lightning Bolt",b,ZoneType.Hand);var island=add("Island",b,ZoneType.Hand);reveal(a,b,bolt,island);
        var ability=forge.game.ability.AbilityFactory.getAbility("DB$ ChangeZone | Origin$ Hand | Destination$ Exile | ValidTgts$ Card | ExileFaceDown$ True",island);
        ability.setActivatingPlayer(b);ability.getTargets().add(bolt);
        // Same ordering as ChangeZoneEffect: zone event first, face-down update second.
        game.getAction().exile(bolt,ability,forge.game.ability.AbilityKey.newMap()).turnFaceDown(true);
        assertEquals(b.getCardsIn(ZoneType.Exile).size(),1);assertEquals(known(ga),0L);
    }
    @Test public void libraryShuffleDoesNotForgetTheHand(){
        var bolt=add("Lightning Bolt",b,ZoneType.Hand);reveal(a,b,bolt);game.fireEvent(new GameEventShuffle(b));assertEquals(known(ga),1L);
    }
    @Test public void aPublicReturnToHandIsKnown(){
        move(add("Grizzly Bears",b,ZoneType.Battlefield),ZoneType.Hand);assertEquals(known(ga),1L);assertTrue(Boolean.TRUE.equals(own(gb).get(0).get("revealedToOpponent")));
    }
    @Test public void faceDownPermanentLeavingIsRevealedByTheRules(){
        var bear=add("Grizzly Bears",b,ZoneType.Battlefield);bear.turnFaceDown(true);move(bear,ZoneType.Hand);assertEquals(known(ga),1L);
    }
    @Test public void unpositionedLibraryRevealDoesNotIdentifyASubsequentPrivateChoice(){
        var forest=add("Forest",b,ZoneType.Library);a.getController().reveal(new CardCollection(forest),ZoneType.Library,b);move(forest,ZoneType.Hand);assertEquals(known(ga),0L);
        var island=add("Island",b,ZoneType.Library);a.getController().reveal(new CardCollection(island),ZoneType.Library,b);game.fireEvent(new GameEventShuffle(b));move(island,ZoneType.Hand);assertEquals(known(ga),0L);
    }
    @Test public void openHandPermissionSurvivesMemoryInvalidation(){
        var bolt=add("Lightning Bolt",b,ZoneType.Hand);var island=add("Island",b,ZoneType.Hand);
        bolt.addMayLookAt(game.getNextTimestamp(),List.of(a));reveal(a,b,island);move(island,ZoneType.Library);assertEquals(known(ga),1L);
    }
    @Test public void endingALookPermissionKeepsTheIdentityUntilAHiddenMove(){
        var bolt=add("Lightning Bolt",b,ZoneType.Hand);var island=add("Island",b,ZoneType.Hand);
        long grant=game.getNextTimestamp();bolt.addMayLookAt(grant,List.of(a));assertEquals(known(ga),1L);
        bolt.removeMayLookAt(grant);assertEquals(known(ga),1L);assertTrue(Boolean.TRUE.equals(own(gb).get(0).get("revealedToOpponent")));
        move(island,ZoneType.Library);assertEquals(known(ga),0L);
    }
    @Test public void reattachingViewDoesNotLoseKnowledgeButNewGameDoes(){
        var bolt=add("Lightning Bolt",b,ZoneType.Hand);reveal(a,b,bolt);ga.setGameView(game.getView());assertEquals(known(ga),1L);
        ga.setGameView(null);ga.setGameView(game.getView());assertEquals(known(ga),0L);
    }
    @Test public void privateLookDoesNotRevealTheHandToAThirdPlayer(){
        ga.stop();gb.stop();
        var seats=List.of(new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("A")),new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("B")),new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("C")));
        var rules=new GameRules(GameType.Constructed);game=new Game(seats,rules,new Match(rules,seats,"Private look"));a=game.getPlayers().get(0);b=game.getPlayers().get(1);game.setAge(GameStage.Play);
        game.getPlayers().forEach(Player::updateOpponentsForView);ga=gui(a);gb=gui(b);var gc=gui(game.getPlayers().get(2));
        try {
            add("Lightning Bolt",b,ZoneType.Hand);var source=add("Peek",a,ZoneType.Hand);
            var ability=forge.game.ability.AbilityFactory.getAbility("DB$ RevealHand | ValidTgts$ Player | Look$ True",source);ability.setActivatingPlayer(a);ability.getTargets().add(b);forge.game.ability.AbilityUtils.resolve(ability);
            assertEquals(known(ga),1L);String json=Json.write(state(gc).get("players"));assertFalse(json.contains("Lightning Bolt"),json);
            assertTrue(Boolean.TRUE.equals(own(gb).get(0).get("revealedToOpponent")));
        } finally {gc.stop();}
    }
    @Test public void showingCardsToAiMarksOurHandForBothControllerOverloads(){
        ga.stop();gb.stop();
        var seats=List.of(new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("A")),new RegisteredPlayer(new Deck()).setPlayer(new forge.ai.LobbyPlayerAi("AI",Set.of())));
        var rules=new GameRules(GameType.Constructed);game=new Game(seats,rules,new Match(rules,seats,"AI reveal"));a=game.getPlayers().get(0);b=game.getPlayers().get(1);game.setAge(GameStage.Play);game.getPlayers().forEach(Player::updateOpponentsForView);ga=gui(a);
        var first=add("Forest",a,ZoneType.Hand);var second=add("Island",a,ZoneType.Hand);
        b.getController().reveal(new CardCollection(first),ZoneType.Hand,a);
        b.getController().reveal(List.of(second.getView()),ZoneType.Hand,a.getView(),null,true);
        assertEquals(own(ga).stream().filter(c->Boolean.TRUE.equals(c.get("revealedToOpponent"))).count(),2L);
    }
    @Test public void actualLandGrantAlternativeCostRevealsWholeHand(){
        var grant=add("Land Grant",b,ZoneType.Hand);add("Lightning Bolt",b,ZoneType.Hand);add("Grizzly Bears",b,ZoneType.Hand);
        var spell=grant.getFirstSpellAbility();spell.setActivatingPlayer(b);
        var alternative=forge.game.staticability.StaticAbilityAlternativeCost.alternativeCosts(spell,grant,b).stream().filter(sa->sa.getPayCosts().getCostParts().stream().anyMatch(c->c instanceof forge.game.cost.CostReveal)).findFirst().orElseThrow();
        var cost=(forge.game.cost.CostReveal)alternative.getPayCosts().getCostParts().stream().filter(c->c instanceof forge.game.cost.CostReveal).findFirst().orElseThrow();
        cost.payAsDecided(b,forge.game.cost.PaymentDecision.card(b.getCardsIn(ZoneType.Hand)),alternative,false);
        assertEquals(known(ga),3L);move(grant,ZoneType.Stack);assertEquals(known(ga),2L);
        assertTrue(own(gb).stream().allMatch(c->Boolean.TRUE.equals(c.get("revealedToOpponent"))));
    }
    @Test public void normalLandGrantSearchDoesNotRevealTheOtherHandCards() throws Exception {
        var grant=move(add("Land Grant",b,ZoneType.Hand),ZoneType.Stack);add("Lightning Bolt",b,ZoneType.Hand);var forest=add("Forest",b,ZoneType.Library);
        var spell=grant.getFirstSpellAbility();spell.setActivatingPlayer(b);
        // The normal spell has no reveal-hand cost; resolve its actual scripted search.
        assertFalse(spell.getPayCosts().getCostParts().stream().anyMatch(c->c instanceof forge.game.cost.CostReveal));
        var result=java.util.concurrent.CompletableFuture.runAsync(()->forge.game.ability.AbilityUtils.resolve(spell));
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(8);
        Set<Object> sent=new HashSet<>();
        while(!result.isDone()&&System.nanoTime()<deadline){
            var request=(Map<?,?>)state(gb).get("interaction");
            if(Boolean.TRUE.equals(request.get("ready"))&&"chooseCards".equals(request.get("kind"))&&sent.add(request.get("requestId"))){
                var command=new HashMap<String,Object>();command.put("requestId",request.get("requestId"));command.put("stateVersion",request.get("version"));command.put("commandId",UUID.randomUUID().toString());
                if(((List<?>)request.get("selectedCardIds")).isEmpty()){command.put("id","select");command.put("cardId",String.valueOf(forest.getId()));}
                else {command.put("id","pass");assertTrue(Boolean.TRUE.equals(request.get("canConfirm")));}
                gb.submitCommand(command);
            }
            Thread.sleep(25);
        }
        result.get(1,java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(b.getCardsIn(ZoneType.Hand).size(),2);assertEquals(known(ga),1L);assertEquals(opponent(ga).get(0).get("name"),forest.getName());
    }
}
