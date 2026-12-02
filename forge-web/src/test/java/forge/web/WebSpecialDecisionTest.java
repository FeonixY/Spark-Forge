package forge.web;

import forge.deck.Deck;
import forge.game.*;
import forge.game.card.*;
import forge.game.phase.PhaseType;
import forge.game.player.*;
import forge.game.zone.ZoneType;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;
import forge.player.LobbyPlayerHuman;
import forge.player.PlayerControllerHuman;
import forge.trackable.TrackableCollection;
import org.testng.annotations.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import static org.testng.Assert.*;

/** Real human controller requests: no synthetic browser descriptors in these regressions. */
public class WebSpecialDecisionTest {
    private Game game;
    private Player player;
    private PlayerControllerHuman controller;
    private WebGuiGame gui;
    private String oldPreference;
    private Map<String,CompletableFuture<Map<?,?>>> acknowledgements;
    private List<Map<?,?>> revealedEvents;
    @BeforeClass public void initialize() { MatchBootstrap.ensureInitialized(); }
    @BeforeMethod public void setup() {
        var seats=List.of(new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("You")),
                new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("Opponent")));
        var rules=new GameRules(GameType.Constructed);
        game=new Game(seats,rules,new Match(rules,seats,"Special choices"));player=game.getPlayers().get(0);
        game.setAge(GameStage.Play);game.getPhaseHandler().devModeSet(PhaseType.MAIN1,player);game.getPhaseHandler().onStackResolved();
        controller=(PlayerControllerHuman)player.getController();gui=new WebGuiGame();gui.setGameView(game.getView());controller.setGui(gui);
        gui.setGameController(player.getView(),controller);var views=new TrackableCollection<PlayerView>();views.add(player.getView());gui.openView(views);
        acknowledgements=new ConcurrentHashMap<>();revealedEvents=new CopyOnWriteArrayList<>();gui.setSink(json->{var message=(Map<?,?>)Json.parse(json);if("revealCards".equals(message.get("status")))revealedEvents.add(message);if("commandAck".equals(message.get("status"))){var pending=acknowledgements.get(message.get("commandId"));if(pending!=null)pending.complete(message);}});
        oldPreference=FModel.getPreferences().getPref(FPref.UI_SELECT_FROM_CARD_DISPLAYS);
        FModel.getPreferences().setPref(FPref.UI_SELECT_FROM_CARD_DISPLAYS,true);
    }
    @AfterMethod public void close() { gui.answerPendingDefault();gui.stop();FModel.getPreferences().setPref(FPref.UI_SELECT_FROM_CARD_DISPLAYS,oldPreference); }
    private Card add(String name, Player owner, ZoneType zone) {
        Card c=Card.fromPaperCard(FModel.getMagicDb().getCommonCards().getCard(name),owner);c.setGameTimestamp(game.getNextTimestamp());owner.getZone(zone).add(c);return c;
    }
    @SuppressWarnings("unchecked") private Map<String,Object> state(){return (Map<String,Object>)Json.parse(gui.buildJson());}
    @SuppressWarnings("unchecked") private Map<String,Object> request(){return (Map<String,Object>)state().get("interaction");}
    private void waitFor(BooleanSupplier done) throws Exception {long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);while(!done.getAsBoolean()&&System.nanoTime()<deadline)Thread.sleep(5);assertTrue(done.getAsBoolean(),"Request did not become available");}
    private Map<?,?> command(Map<String,Object> action) throws Exception {
        for(int attempt=0;attempt<3;attempt++){
            var r=request();var m=new HashMap<>(action);String commandId=UUID.randomUUID().toString();var ack=new CompletableFuture<Map<?,?>>();acknowledgements.put(commandId,ack);
            m.put("requestId",r.get("requestId"));m.put("stateVersion",r.get("version"));m.put("commandId",commandId);gui.submitCommand(m);
            Map<?,?> answer=ack.get(8,TimeUnit.SECONDS);acknowledgements.remove(commandId);
            if("accepted".equals(answer.get("outcome"))||!"局面已更新，请重新选择".equals(answer.get("reason")))return answer;
        }
        throw new AssertionError("Selection request kept changing before command delivery");
    }
    private void selectAndConfirm(Card card) throws Exception {
        assertEquals(command(Map.of("id","select","cardId",String.valueOf(card.getId()))).get("outcome"),"accepted");
        waitFor(()->((List<?>)request().getOrDefault("selectedCardIds",List.of())).contains(String.valueOf(card.getId()))&&Boolean.TRUE.equals(request().get("canConfirm")));
        command(Map.of("id","pass"));
    }
    @Test public void optionalManaPaymentPublishesItsExactCostAndOriginalQuestionWithoutEffectDescription() throws Exception {
        var sa=ability("Mind Stone");
        var cost=new forge.game.cost.CostPartMana(new forge.card.mana.ManaCost("1 U"),null);
        var result=CompletableFuture.supplyAsync(()->controller.confirmPayment(cost,"Pay {1}{U}?\nDraw a card if you do.",sa));
        waitFor(()->"confirm".equals(request().get("kind"))&&Boolean.TRUE.equals(request().get("ready")));
        var r=request();assertEquals(r.get("browser"),"optional");
        assertEquals(((Map<?,?>)r.get("details")).get("ActionQuestion"),"是否支付 {1}{U}？");
        assertEquals(r.get("actionQuestion"),"Pay {1}{U}?");assertFalse(String.valueOf(r.get("actionQuestion")).contains("Draw"));
        assertEquals(command(Map.of("id","cancel")).get("outcome"),"accepted");assertFalse(result.get(8,TimeUnit.SECONDS));
        waitFor(()->gui.decisionContext().isEmpty());
    }
    @Test public void nonRepeatingModesAreSelectedTogetherWithTheirOriginalDescriptionsAndIndices() throws Exception {
        var sa=ability("Austere Command");
        var options=forge.game.ability.effects.CharmEffect.makePossibleOptions(sa);
        var result=CompletableFuture.supplyAsync(()->controller.chooseModeForAbility(sa,options,2,2,false));
        waitFor(()->gui.pendingDescriptor()!=null);
        var d=gui.pendingDescriptor();assertEquals(d.get("browser"),"mode");assertEquals(d.get("allowRepeat"),false);
        assertEquals(d.get("min"),2);assertEquals(d.get("max"),2);
        var presented=(List<?>)d.get("options");assertEquals(presented.size(),options.size());
        for(int i=0;i<options.size();i++) assertEquals(((Map<?,?>)presented.get(i)).get("label"),options.get(i).getView().getDescription());
        long req=gui.pendingReqId();
        for(int[] invalid:List.of(new int[]{0},new int[]{0,0},new int[]{0,1,2},new int[]{0,options.size()})){
            expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,invalid,null));assertFalse(result.isDone());
        }
        gui.answerDecision(req,new int[]{3,0},null);
        assertEquals(result.get(8,TimeUnit.SECONDS),List.of(options.get(3),options.get(0)));
        waitFor(()->gui.decisionContext().isEmpty());
    }
    @Test public void nonRepeatingModesEnforceTheirCombinedBudget() throws Exception {
        var sa=ability("Austere Command");
        var modes=forge.game.spellability.SpellAbilityView.getMap(forge.game.ability.effects.CharmEffect.makePossibleOptions(sa)).keySet().stream().limit(2).toList();
        var result=CompletableFuture.supplyAsync(()->gui.chooseModes("Choose modes",modes,1,2,false,List.of(2,1),2));
        waitFor(()->gui.pendingDescriptor()!=null);long req=gui.pendingReqId();
        expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{1,1},null));
        expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{0,1},null));
        gui.answerDecision(req,new int[]{0},null);assertEquals(result.get(8,TimeUnit.SECONDS),List.of(modes.get(0)));
    }
    @Test public void repeatedModesAreEditableUntilOneValidatedBatchIsSubmitted() throws Exception {
        var sa=ability("Planewide Celebration");
        var options=forge.game.ability.effects.CharmEffect.makePossibleOptions(sa);
        var result=CompletableFuture.supplyAsync(()->controller.chooseModeForAbility(sa,options,4,4,true));
        waitFor(()->gui.pendingDescriptor()!=null);
        var d=gui.pendingDescriptor();assertEquals(d.get("browser"),"repeat");assertEquals(d.get("allowRepeat"),true);
        assertEquals(d.get("min"),4);assertEquals(d.get("max"),4);assertEquals(((List<?>)d.get("options")).size(),options.size());
        assertFalse(d.containsKey("step"));assertFalse(result.isDone());long req=gui.pendingReqId();
        for(int[] invalid:List.of(new int[]{0},new int[]{0,0,0,0,0},new int[]{0,0,0,options.size()})){
            expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,invalid,null));assertFalse(result.isDone());
        }
        gui.answerDecision(req,new int[]{2,0,2,1},null);
        assertEquals(result.get(8,TimeUnit.SECONDS),List.of(options.get(2),options.get(0),options.get(2),options.get(1)));
        waitFor(()->gui.decisionContext().isEmpty());
    }
    @Test public void repeatedModeBudgetAndOptionalEmptyChoicesAreValidated() throws Exception {
        var sa=ability("Planewide Celebration");
        var modes=forge.game.spellability.SpellAbilityView.getMap(forge.game.ability.effects.CharmEffect.makePossibleOptions(sa)).keySet().stream().limit(2).toList();
        var result=CompletableFuture.supplyAsync(()->gui.chooseRepeatedModes("Choose modes",modes,0,3,List.of(2,1),3));
        waitFor(()->gui.pendingDescriptor()!=null);long req=gui.pendingReqId();
        expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{0,0},null));
        gui.answerDecision(req,new int[]{0,1},null);assertEquals(result.get(8,TimeUnit.SECONDS),List.of(modes.get(0),modes.get(1)));
        var empty=CompletableFuture.supplyAsync(()->gui.chooseRepeatedModes("Choose modes",modes,0,3,List.of(2,1),3));
        waitFor(()->gui.pendingDescriptor()!=null);gui.answerDecision(gui.pendingReqId(),new int[]{},null);assertTrue(empty.get(8,TimeUnit.SECONDS).isEmpty());
        expectThrows(IllegalArgumentException.class,()->WebDecisionValidator.validate(Map.of("type","choose","browser","mode","options",List.of("A","B"),"min",2,"max",2),new int[]{0,0},null));
    }
    @Test public void londonBottomIsSubmittedOnceWithAValidatedOrderedHandSelection() throws Exception {
        Card a=add("Forest",player,ZoneType.Hand),b=add("Island",player,ZoneType.Hand);
        Card foreign=add("Forest",game.getPlayers().get(1),ZoneType.Hand),field=add("Forest",player,ZoneType.Battlefield);
        var result=CompletableFuture.supplyAsync(()->controller.tuckCardsViaMulligan(player.getCardsIn(ZoneType.Hand),2));
        waitFor(()->"mulliganBottom".equals(request().get("kind"))&&Boolean.TRUE.equals(request().get("ready")));
        for (List<String> ids:List.of(List.<String>of(),List.of(String.valueOf(a.getId())),List.of(String.valueOf(a.getId()),String.valueOf(a.getId())),
                List.of(String.valueOf(a.getId()),String.valueOf(foreign.getId())),List.of(String.valueOf(a.getId()),String.valueOf(field.getId())))) {
            assertEquals(command(Map.of("id","pass","cardIds",ids)).get("outcome"),"rejected");
            assertFalse(result.isDone());assertTrue(((List<?>)request().get("selectedCardIds")).isEmpty());
        }
        assertEquals(command(Map.of("id","pass","cardIds",List.of(String.valueOf(b.getId()),String.valueOf(a.getId())))).get("outcome"),"accepted");
        assertEquals(List.copyOf(result.get(8,TimeUnit.SECONDS)),List.of(b,a));
    }

    @Test public void libraryChoiceIsVisibleAndRequiresExplicitConfirmation() throws Exception {
        Card forest=add("Forest",player,ZoneType.Library),island=add("Island",player,ZoneType.Library);
        var result=CompletableFuture.supplyAsync(()->controller.chooseSingleEntityForEffect(new CardCollection(forest),null,null,"Search for a Forest",true,null,null));
        waitFor(()->"chooseCards".equals(request().get("kind"))&&Boolean.TRUE.equals(request().get("ready")));
        assertEquals(((List<?>)request().get("cardChoices")).size(),1);
        assertTrue(((List<?>)request().get("legalCardIds")).contains(String.valueOf(forest.getId())));
        assertFalse(Json.write(request().get("cardChoices")).contains("Island"),"Unrelated hidden library card must not leak");
        command(Map.of("id","select","cardId",String.valueOf(forest.getId())));
        waitFor(()->Boolean.TRUE.equals(request().get("canConfirm")));assertFalse(result.isDone());command(Map.of("id","pass"));
        assertSame(result.get(8,TimeUnit.SECONDS),forest);
        waitFor(()->!request().containsKey("cardChoices"));
        assertFalse(island.getView().canBeShownTo(player.getView()));
    }
    @Test public void optionalSearchCanFailToFindWithoutChoosingAnArbitraryCard() throws Exception {
        Card forest=add("Forest",player,ZoneType.Library);
        var result=CompletableFuture.supplyAsync(()->controller.chooseSingleEntityForEffect(new CardCollection(forest),null,null,"Search",true,null,null));
        waitFor(()->"chooseCards".equals(request().get("kind"))&&Boolean.TRUE.equals(request().get("canCancel")));
        command(Map.of("id","cancel"));assertNull(result.get(8,TimeUnit.SECONDS));
    }
    @Test public void graveyardSelectionIncludesVisibleIneligibleCardsButDoesNotMakeThemLegal() throws Exception {
        Card bear=add("Grizzly Bears",player,ZoneType.Graveyard),bolt=add("Lightning Bolt",player,ZoneType.Graveyard);
        var result=CompletableFuture.supplyAsync(()->controller.chooseSingleEntityForEffect(new CardCollection(bear),null,null,"Return a creature",false,player,null));
        waitFor(()->"chooseCards".equals(request().get("kind"))&&Boolean.TRUE.equals(request().get("ready")));
        var selection=(Map<?,?>)request().get("selection");assertEquals(selection.get("zone"),"Graveyard");assertEquals(selection.get("owner"),"p1");
        assertTrue(Json.write(selection.get("cards")).contains("Lightning Bolt"));
        assertFalse(((List<?>)request().get("legalCardIds")).contains(String.valueOf(bolt.getId())));
        selectAndConfirm(bear);assertSame(result.get(8,TimeUnit.SECONDS),bear);
    }
    @Test public void oneLegalPlayerStillResolvesWithoutAnExtraConfirmation() {
        assertSame(controller.chooseSingleEntityForEffect(new forge.util.collect.FCollection<Player>(List.of(player)),null,null,"Chooser",false,null,null),player);
        assertNull(gui.pendingDescriptor());
    }
    @Test public void mandatorySingleCardStillWaitsAndSingleSelectionCanBeReplaced() throws Exception {
        Card forest=add("Forest",player,ZoneType.Hand),island=add("Island",player,ZoneType.Hand);
        var result=CompletableFuture.supplyAsync(()->controller.chooseSingleEntityForEffect(new CardCollection(List.of(forest,island)),null,null,"Choose one card",false,player,null));
        waitFor(()->"chooseCards".equals(request().get("kind"))&&Boolean.TRUE.equals(request().get("ready")));
        command(Map.of("id","select","cardId",String.valueOf(forest.getId())));waitFor(()->((List<?>)request().get("selectedCardIds")).contains(String.valueOf(forest.getId())));
        selectAndConfirm(island);assertSame(result.get(8,TimeUnit.SECONDS),island);
        var only=CompletableFuture.supplyAsync(()->controller.chooseSingleEntityForEffect(new CardCollection(forest),null,null,"Choose only card",false,player,null));
        waitFor(()->"chooseCards".equals(request().get("kind"))&&Boolean.TRUE.equals(request().get("ready"))&&((List<?>)request().get("cardChoices")).size()==1);
        assertFalse(only.isDone());selectAndConfirm(forest);assertSame(only.get(8,TimeUnit.SECONDS),forest);
    }
    @Test public void noLegalSearchCardsStillBrowsesOnlyAuthorizedCardsAndRequiresDismissal() throws Exception {
        Card bolt=add("Lightning Bolt",player,ZoneType.Library);add("Island",player,ZoneType.Library);
        var reveal=new DelayedReveal(List.of(bolt),ZoneType.Library,player.getView());
        var result=CompletableFuture.supplyAsync(()->controller.chooseSingleEntityForEffect(CardCollection.EMPTY,reveal,null,"Search a restricted portion",true,player,null));
        waitFor(()->gui.pendingDescriptor()!=null);
        var d=gui.pendingDescriptor();assertEquals(d.get("min"),0);assertEquals(d.get("max"),0);assertTrue(((List<?>)d.get("options")).isEmpty());
        assertTrue(Json.write(d.get("selection")).contains("Lightning Bolt"));assertFalse(Json.write(d).contains("Island"));assertFalse(result.isDone());
        gui.answerDecision(gui.pendingReqId(),new int[]{},null);assertNull(result.get(8,TimeUnit.SECONDS));assertFalse(bolt.getView().canBeShownTo(player.getView()));
    }
    @Test public void webCardSelectionDoesNotDependOnTheDesktopCardDisplayPreference() throws Exception {
        FModel.getPreferences().setPref(FPref.UI_SELECT_FROM_CARD_DISPLAYS,false);
        Card bear=add("Grizzly Bears",player,ZoneType.Graveyard);add("Lightning Bolt",player,ZoneType.Graveyard);
        var result=CompletableFuture.supplyAsync(()->controller.chooseSingleEntityForEffect(new CardCollection(bear),null,null,"Choose a creature",false,player,null));
        waitFor(()->"chooseCards".equals(request().get("kind"))&&Boolean.TRUE.equals(request().get("ready")));
        assertTrue(Json.write(request().get("selection")).contains("Lightning Bolt"));selectAndConfirm(bear);assertSame(result.get(8,TimeUnit.SECONDS),bear);
    }
    @Test public void limitedLibrarySearchIncludesExactlyAuthorizedFacesAndCleansPermissionsAfterConfirm() throws Exception {
        Card forest=add("Forest",player,ZoneType.Library),island=add("Island",player,ZoneType.Library),mountain=add("Mountain",player,ZoneType.Library);
        var reveal=new DelayedReveal(List.of(forest,island),ZoneType.Library,player.getView());
        var result=CompletableFuture.supplyAsync(()->controller.chooseSingleEntityForEffect(new CardCollection(forest),reveal,null,"Search a restricted portion",true,player,null));
        waitFor(()->"chooseCards".equals(request().get("kind"))&&Boolean.TRUE.equals(request().get("ready")));
        String payload=Json.write(request().get("selection"));assertTrue(payload.contains("Forest"));assertTrue(payload.contains("Island"));assertFalse(payload.contains("Mountain"));
        assertFalse(((List<?>)request().get("legalCardIds")).contains(String.valueOf(island.getId())));
        var other=opponentGui();try{assertFalse(other.buildJson().contains("\"selection\""));assertFalse(island.getView().canBeShownTo(game.getPlayers().get(1).getView()));}finally{other.stop();}
        selectAndConfirm(forest);assertSame(result.get(8,TimeUnit.SECONDS),forest);
        assertFalse(forest.getView().canBeShownTo(player.getView()));assertFalse(island.getView().canBeShownTo(player.getView()));assertFalse(mountain.getView().canBeShownTo(player.getView()));
    }
    @Test public void handSelectionRemainsEditableAtTheLimitAndCannotSelectTooMany() throws Exception {
        Card a=add("Forest",player,ZoneType.Hand),b=add("Island",player,ZoneType.Hand),c=add("Mountain",player,ZoneType.Hand),grey=add("Swamp",player,ZoneType.Hand);
        var sa=ability("Brainstorm");
        var result=CompletableFuture.supplyAsync(()->controller.chooseCardsForEffect(new CardCollection(List.of(a,b,c)),sa,"Choose two cards",2,2,false,null));
        waitFor(()->"chooseCards".equals(request().get("kind"))&&Boolean.TRUE.equals(request().get("ready")));
        assertTrue(Json.write(request().get("selection")).contains("Swamp"));
        command(Map.of("id","select","cardId",String.valueOf(a.getId())));waitFor(()->((List<?>)request().get("selectedCardIds")).size()==1);assertFalse(Boolean.TRUE.equals(request().get("canConfirm")));
        command(Map.of("id","select","cardId",String.valueOf(b.getId())));waitFor(()->((List<?>)request().get("selectedCardIds")).size()==2);assertFalse(result.isDone());
        command(Map.of("id","select","cardId",String.valueOf(c.getId())));
        assertEquals(((List<?>)request().get("selectedCardIds")).size(),2);
        command(Map.of("id","select","cardId",String.valueOf(a.getId())));waitFor(()->((List<?>)request().get("selectedCardIds")).size()==1);
        selectAndConfirm(c);assertEquals(new HashSet<>(result.get(8,TimeUnit.SECONDS)),Set.of(b,c));assertFalse(result.get().contains(grey));
    }
    @Test public void actualRampantGrowthSearchBrowsesTheWholeLibraryAndStillRequiresConfirmation() throws Exception {
        var sa=ability("Rampant Growth");Card forest=add("Forest",player,ZoneType.Library),bolt=add("Lightning Bolt",player,ZoneType.Library);add("Island",player,ZoneType.Library);
        var result=CompletableFuture.runAsync(()->forge.game.ability.AbilityUtils.resolve(sa));
        waitFor(()->"chooseCards".equals(request().get("kind"))&&Boolean.TRUE.equals(request().get("ready")));
        assertTrue(Json.write(request().get("selection")).contains("Lightning Bolt"));assertFalse(((List<?>)request().get("legalCardIds")).contains(String.valueOf(bolt.getId())));
        selectAndConfirm(forest);
        result.get(8,TimeUnit.SECONDS);assertNull(gui.pendingDescriptor());assertTrue(player.getCardsIn(ZoneType.Battlefield).stream().anyMatch(card->card.getName().equals("Forest")));assertFalse(bolt.getView().canBeShownTo(player.getView()));
    }
    @Test public void opponentHandShowsOnlyTheAuthorizedOptionsAndNeverToTheOtherGui() throws Exception {
        var opponent=game.getPlayers().get(1);Card bolt=add("Lightning Bolt",opponent,ZoneType.Hand),bear=add("Grizzly Bears",opponent,ZoneType.Hand);add("Island",opponent,ZoneType.Hand);
        var result=CompletableFuture.supplyAsync(()->controller.chooseSingleEntityForEffect(new CardCollection(List.of(bolt,bear)),null,null,"Choose a nonland card",false,opponent,null));
        waitFor(()->gui.pendingDescriptor()!=null||"chooseCards".equals(request().get("kind")));
        String payload=Json.write(gui.pendingDescriptor()!=null?gui.pendingDescriptor():request().get("cardChoices"));
        assertTrue(payload.contains("Lightning Bolt"));assertFalse(payload.contains("Island"));
        WebGuiGame other=new WebGuiGame();try {other.setGameView(game.getView());var views=new TrackableCollection<PlayerView>();views.add(player.getView());other.openView(views);assertNull(other.pendingDescriptor());assertFalse(other.buildJson().contains("cardChoices"));}finally{other.stop();}
        if(gui.pendingDescriptor()!=null)gui.answerDecision(gui.pendingReqId(),new int[]{0},null);else selectAndConfirm(bolt);
        assertSame(result.get(8,TimeUnit.SECONDS),bolt);
    }
    @Test public void scryPartitionsAndOrdersWithoutLosingOrDuplicatingCards() throws Exception { partition(false); }
    @Test public void surveilPartitionsAndOrdersWithoutLosingOrDuplicatingCards() throws Exception { partition(true); }
    private void partition(boolean surveil) throws Exception {
        Card a=add("Forest",player,ZoneType.Library),b=add("Island",player,ZoneType.Library),c=add("Mountain",player,ZoneType.Library);
        var cards=new CardCollection(List.of(a,b,c));
        var result=CompletableFuture.supplyAsync(()->surveil?controller.arrangeForSurveil(cards):controller.arrangeForScry(cards));
        waitFor(()->gui.pendingDescriptor()!=null);
        assertEquals(gui.pendingDescriptor().get("type"),"partition");assertEquals(gui.pendingDescriptor().get("destination"),surveil?"graveyard":"bottom");
        long req=gui.pendingReqId();
        expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{0,0},"1,2"));
        expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{0},"1"));
        assertFalse(result.isDone());
        gui.answerDecision(req,new int[]{2,0},"1");var answer=result.get(8,TimeUnit.SECONDS);
        assertEquals(new ArrayList<>(answer.getLeft()),List.of(c,a));assertEquals(new ArrayList<>(answer.getRight()),List.of(b));
        assertEquals(cards.size(),3,"Arranging must not mutate the engine's source collection");
    }
    @Test public void oneCardSurveilCanMoveToGraveyard() throws Exception {
        Card a=add("Forest",player,ZoneType.Library);var result=CompletableFuture.supplyAsync(()->controller.arrangeForSurveil(new CardCollection(a)));
        waitFor(()->gui.pendingDescriptor()!=null);gui.answerDecision(gui.pendingReqId(),new int[]{},"0");var answer=result.get(8,TimeUnit.SECONDS);
        assertTrue(answer.getLeft().isEmpty());assertEquals(answer.getRight().getFirst(),a);
    }
    @Test public void reorderUsesOneRequestAndRejectsMissingCards() throws Exception {
        var result=CompletableFuture.supplyAsync(()->gui.order("Order","First",List.of("A","B","C"),null));
        waitFor(()->gui.pendingDescriptor()!=null);assertEquals(gui.pendingDescriptor().get("type"),"reorder");long req=gui.pendingReqId();
        expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{2,0},null));
        gui.answerDecision(req,new int[]{2,0,1},null);assertEquals(result.get(8,TimeUnit.SECONDS),List.of("C","A","B"));
    }
    @DataProvider public Object[][] orderDestinations() {return new Object[][]{
            {ZoneType.Library,"0"}, {ZoneType.Library,"-1"}, {ZoneType.Library,"3"},
            {ZoneType.Graveyard,"0"}, {ZoneType.Exile,"0"}, {ZoneType.Battlefield,"0"}, {ZoneType.None,"0"}};}
    @Test(dataProvider="orderDestinations") public void orderingCarriesTypedDestinationAndPreservesEngineDirection(ZoneType zone,String position) throws Exception {
        Card a=add("Forest",player,ZoneType.Hand),b=add("Island",player,ZoneType.Hand),c=add("Mountain",player,ZoneType.Hand);
        var sa=forge.game.ability.AbilityFactory.getAbility("DB$ ReorderZone | Zone$ Graveyard | LibraryPosition$ "+position,a);sa.setActivatingPlayer(player);
        var result=CompletableFuture.supplyAsync(()->controller.orderMoveToZoneList(new CardCollection(List.of(a,b,c)),zone,sa));
        waitFor(()->gui.pendingDescriptor()!=null);
        var details=(Map<?,?>)gui.pendingDescriptor().get("details");assertEquals(details.get("OrderDestination"),zone.name());
        assertEquals(details.get("OrderPlacement"),zone==ZoneType.Library?(position.equals("-1")?"bottom":"top"):"first");
        if(zone==ZoneType.Library)assertEquals(details.get("OrderLibraryPosition"),position);
        long req=gui.pendingReqId();
        expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{2,0},null));
        expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{2,0,0},null));
        gui.answerDecision(req,new int[]{2,0,1},null);
        var ordered=new ArrayList<>(result.get(8,TimeUnit.SECONDS));
        assertEquals(ordered,zone==ZoneType.Library&&!position.equals("-1")?List.of(b,a,c):List.of(c,a,b));
        if(zone==ZoneType.Library){
            Card anchor=add("Plains",player,ZoneType.Library);
            for(Card next:ordered)game.getAction().moveToLibrary(next,position.equals("-1")?-1:0,sa);
            assertEquals(new ArrayList<>(player.getCardsIn(ZoneType.Library)),position.equals("-1")?List.of(anchor,c,a,b):List.of(c,a,b,anchor));
        }
        assertTrue(gui.decisionContext().isEmpty());
    }
    @Test public void actualIndexSortsOnlyTheAuthorizedTopCardsInTheSubmittedOrder() throws Exception {
        var sa=ability("Index");sa.getTargets().add(player);
        var cards=new ArrayList<Card>();for(String name:List.of("Forest","Island","Mountain","Swamp","Plains","Lightning Bolt"))cards.add(add(name,player,ZoneType.Library));
        var result=CompletableFuture.runAsync(()->forge.game.ability.AbilityUtils.resolve(sa));
        waitFor(()->gui.pendingDescriptor()!=null);
        assertEquals(((Map<?,?>)gui.pendingDescriptor().get("details")).get("OrderDestination"),"Library");
        assertEquals(((List<?>)gui.pendingDescriptor().get("options")).size(),5);
        assertFalse(Json.write(gui.pendingDescriptor()).contains("Lightning Bolt"));
        gui.answerDecision(gui.pendingReqId(),new int[]{3,0,4,1,2},null);result.get(8,TimeUnit.SECONDS);
        assertEquals(new ArrayList<>(player.getCardsIn(ZoneType.Library)),List.of(cards.get(3),cards.get(0),cards.get(4),cards.get(1),cards.get(2),cards.get(5)));
    }
    @Test public void revealPublishesANonblockingEventWithoutAConfirmationRequest() throws Exception {
        CompletableFuture.runAsync(()->gui.reveal("Revealed cards",List.of("A","B"))).get(8,TimeUnit.SECONDS);
        assertNull(gui.pendingDescriptor());waitFor(()->revealedEvents.size()==1);
        var event=revealedEvents.get(0);assertEquals(((List<?>)event.get("options")).size(),2);assertNotNull(event.get("revealId"));assertNotNull(event.get("streamId"));
        gui.reveal("Again",List.of("C"));waitFor(()->revealedEvents.size()==2);assertNotEquals(revealedEvents.get(1).get("revealId"),event.get("revealId"));
    }
    @Test public void revealCapturesAuthorizedFacesBeforeTemporaryVisibilityEnds() throws Exception {
        Card shown=add("Lightning Bolt",player,ZoneType.Library);add("Island",player,ZoneType.Library);
        CompletableFuture.runAsync(()->controller.reveal(List.of(shown.getView()),ZoneType.Library,player.getView(),"Revealed card",false)).get(8,TimeUnit.SECONDS);
        assertNull(gui.pendingDescriptor());assertFalse(shown.getView().canBeShownTo(player.getView()));waitFor(()->!revealedEvents.isEmpty());
        String payload=Json.write(revealedEvents);assertTrue(payload.contains("Lightning Bolt"),payload);assertFalse(payload.contains("Island"),payload);
        assertEquals(((Map<?,?>)((Map<?,?>)((List<?>)revealedEvents.get(0).get("options")).get(0)).get("card")).get("fid"),String.valueOf(shown.getId()));
    }
    @Test public void actualMulchRevealsFourCardsToBothPlayersAndFinishesWithoutAcknowledgement() throws Exception {
        var other=opponentGui();var opponentEvents=new CopyOnWriteArrayList<Map<?,?>>();
        other.setSink(json->{var event=(Map<?,?>)Json.parse(json);if("revealCards".equals(event.get("status")))opponentEvents.add(event);});
        try {
            var sa=ability("Mulch");Card forest=add("Forest",player,ZoneType.Library),bear=add("Grizzly Bears",player,ZoneType.Library),island=add("Island",player,ZoneType.Library),bolt=add("Lightning Bolt",player,ZoneType.Library);add("Shock",player,ZoneType.Library);
            CompletableFuture.runAsync(()->forge.game.ability.AbilityUtils.resolve(sa)).get(8,TimeUnit.SECONDS);
            assertNull(gui.pendingDescriptor());assertNull(other.pendingDescriptor());waitFor(()->!revealedEvents.isEmpty()&&!opponentEvents.isEmpty());
            for(var events:List.of(revealedEvents,opponentEvents)){
                String json=Json.write(events);assertTrue(json.contains("Forest"));assertTrue(json.contains("Island"));assertTrue(json.contains("Grizzly Bears"));assertTrue(json.contains("Lightning Bolt"));assertFalse(json.contains("Shock"));
                assertEquals(((List<?>)events.get(0).get("options")).size(),4);
            }
            assertTrue(player.getCardsIn(ZoneType.Hand).containsAll(List.of(forest,island)));assertTrue(player.getCardsIn(ZoneType.Graveyard).containsAll(List.of(bear,bolt)));
        } finally {other.stop();}
    }
    @Test public void handCardListsDoNotCreateARevealDecision() throws Exception {
        Card first=add("Forest",player,ZoneType.Hand),second=add("Island",player,ZoneType.Hand);
        CompletableFuture.runAsync(()->gui.reveal("Hand",List.of(first.getView(),second.getView()))).get(8,TimeUnit.SECONDS);
        assertNull(gui.pendingDescriptor());gui.message("Flush","");Thread.sleep(100);assertTrue(revealedEvents.isEmpty());
    }
    @Test public void actualGitaxianProbeShowsTheHandAndDrawsWithoutAcknowledgement() throws Exception {
        var other=opponentGui();
        try {
            var opponent=game.getPlayers().get(1);add("Lightning Bolt",opponent,ZoneType.Hand);add("Island",opponent,ZoneType.Hand);
            Card drawn=add("Forest",player,ZoneType.Library);
            var sa=ability("Gitaxian Probe");sa.getTargets().add(opponent);
            CompletableFuture.runAsync(()->forge.game.ability.AbilityUtils.resolve(sa)).get(8,TimeUnit.SECONDS);
            assertNull(gui.pendingDescriptor());assertTrue(player.getCardsIn(ZoneType.Hand).contains(drawn));
            var opponentRow=((List<?>)state().get("players")).stream().map(p->(Map<?,?>)p).filter(p->!p.get("id").equals(state().get("you"))).findFirst().orElseThrow();
            var known=(List<?>)opponentRow.get("hand");assertEquals(known.size(),2);
            assertTrue(known.stream().allMatch(c->Boolean.TRUE.equals(((Map<?,?>)c).get("known"))));
        } finally {other.stop();}
    }
    private forge.game.spellability.SpellAbility ability(String cardName) {
        Card source=add(cardName,player,ZoneType.Battlefield);
        var sa=source.getSpellAbilities().get(0);sa.setActivatingPlayer(player);return sa;
    }
    @DataProvider(name="libraryPositions") public Object[][] libraryPositions() { return new Object[][]{{0},{1}}; }

    @Test(dataProvider="libraryPositions") public void aetherGustUsesTheTargetCardAndRespectsBothLibraryPositions(int choice) throws Exception {
        add("Forest",player,ZoneType.Library);add("Island",player,ZoneType.Library);
        Card target=add("Grizzly Bears",player,ZoneType.Battlefield);
        var sa=ability("Aether Gust");sa.getTargets().add(target);
        var result=CompletableFuture.runAsync(()->forge.game.ability.AbilityUtils.resolve(sa));
        waitFor(()->gui.pendingDescriptor()!=null);
        var d=gui.pendingDescriptor();assertEquals(d.get("type"),"libraryPosition");assertEquals(d.get("positions"),List.of(0,-1));
        assertEquals(((Map<?,?>)((Map<?,?>)((List<?>)d.get("options")).get(0)).get("card")).get("fid"),String.valueOf(target.getId()));
        long req=gui.pendingReqId();
        for(String value:List.of("-1","2","not-a-position"))expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{0},value));
        expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{},"0"));
        expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{1},"0"));
        assertFalse(result.isDone());
        assertEquals(command(Map.of("id","decide","reqId",req,"picks",List.of(0),"value",String.valueOf(choice))).get("outcome"),"accepted");
        result.get(8,TimeUnit.SECONDS);
        var library=List.copyOf(player.getCardsIn(ZoneType.Library));
        assertEquals(library.get(choice==0?0:library.size()-1).getId(),target.getId());
    }

    @Test(dataProvider="libraryPositions") public void jacePlusTwoUsesOnlyTheLookedAtCardAndPreservesItsOwnersLibrary(int choice) throws Exception {
        Player opponent=game.getPlayers().get(1);
        Card target=add("Forest",opponent,ZoneType.Library),next=add("Island",opponent,ZoneType.Library),secret=add("Lightning Bolt",opponent,ZoneType.Library);
        Card jace=add("Jace, the Mind Sculptor",player,ZoneType.Battlefield);
        var sa=jace.getSpellAbilities().stream().filter(a->a.getApi()==forge.game.ability.ApiType.Dig).findFirst().orElseThrow();sa.setActivatingPlayer(player);sa.getTargets().add(opponent);
        var result=CompletableFuture.runAsync(()->forge.game.ability.AbilityUtils.resolve(sa));
        waitFor(()->gui.pendingDescriptor()!=null);
        var d=gui.pendingDescriptor();assertEquals(d.get("type"),"libraryPosition");assertEquals(d.get("positions"),List.of(-1,0));
        assertEquals(((List<?>)d.get("options")).size(),1);assertFalse(Json.write(d).contains("Lightning Bolt"));assertFalse(Json.write(d).contains("Island"));
        long req=gui.pendingReqId();gui.answerDecision(req,new int[]{0},String.valueOf(choice));result.get(8,TimeUnit.SECONDS);
        var library=opponent.getCardsIn(ZoneType.Library).stream().map(Card::getId).toList();
        assertEquals(library,choice==0?List.of(next.getId(),secret.getId(),target.getId()):List.of(target.getId(),next.getId(),secret.getId()));
        assertFalse(target.getView().canBeShownTo(player.getView()),"Temporary look permission must end with the choice");
    }

    @Test(dataProvider="libraryPositions") public void temporalCleansingLetsTheTargetsOwnerChooseSecondFromTopOrBottom(int choice) throws Exception {
        var other=opponentGui();
        try {
            Player opponent=game.getPlayers().get(1);
            Card first=add("Forest",opponent,ZoneType.Library),second=add("Island",opponent,ZoneType.Library);
            Card target=add("Grizzly Bears",opponent,ZoneType.Battlefield);
            var sa=ability("Temporal Cleansing");sa.getTargets().add(target);
            var result=CompletableFuture.runAsync(()->forge.game.ability.AbilityUtils.resolve(sa));
            waitFor(()->other.pendingDescriptor()!=null);
            assertNull(gui.pendingDescriptor(),"The caster must not choose for the target's owner");
            var d=other.pendingDescriptor();assertEquals(d.get("type"),"libraryPosition");assertEquals(d.get("positions"),List.of(1,-1));
            assertEquals(((Map<?,?>)((Map<?,?>)((List<?>)d.get("options")).get(0)).get("card")).get("fid"),String.valueOf(target.getId()));
            other.answerDecision(other.pendingReqId(),new int[]{0},String.valueOf(choice));result.get(8,TimeUnit.SECONDS);
            assertEquals(opponent.getCardsIn(ZoneType.Library).stream().map(Card::getId).toList(),
                    choice==0?List.of(first.getId(),target.getId(),second.getId()):List.of(first.getId(),second.getId(),target.getId()));
        } finally {other.answerPendingDefault();other.stop();}
    }

    @Test(dataProvider="libraryPositions") public void notForgottenUsesTheActualGraveyardCardAndItsOwnersLibrary(int choice) throws Exception {
        Player opponent=game.getPlayers().get(1);
        Card first=add("Forest",opponent,ZoneType.Library),target=add("Island",opponent,ZoneType.Graveyard);
        var sa=ability("Not Forgotten");sa.getTargets().add(target);
        var result=CompletableFuture.runAsync(()->forge.game.ability.AbilityUtils.resolve(sa));
        waitFor(()->gui.pendingDescriptor()!=null);
        var d=gui.pendingDescriptor();assertEquals(d.get("type"),"libraryPosition");assertEquals(d.get("positions"),List.of(0,-1));
        assertEquals(((Map<?,?>)((Map<?,?>)((List<?>)d.get("options")).get(0)).get("card")).get("fid"),String.valueOf(target.getId()));
        gui.answerDecision(gui.pendingReqId(),new int[]{0},String.valueOf(choice));result.get(8,TimeUnit.SECONDS);
        assertEquals(opponent.getCardsIn(ZoneType.Library).stream().map(Card::getId).toList(),choice==0?List.of(target.getId(),first.getId()):List.of(first.getId(),target.getId()));
        assertTrue(opponent.getCardsIn(ZoneType.Graveyard).isEmpty());
        assertTrue(player.getCardsIn(ZoneType.Battlefield).stream().anyMatch(c->c.isToken()),"The rest of the effect still resolves");
    }

    @Test(dataProvider="libraryPositions") public void hinderUsesTheCounteredSpellRatherThanTheCounterspell(int choice) throws Exception {
        Player opponent=game.getPlayers().get(1);
        Card first=add("Forest",opponent,ZoneType.Library);
        Card target=game.getAction().moveToStack(add("Grizzly Bears",opponent,ZoneType.Hand),null);
        var spell=target.getSpellAbilities().get(0);spell.setActivatingPlayer(opponent);game.getStack().add(spell);
        var sa=ability("Hinder");sa.getTargets().add(spell);
        var result=CompletableFuture.runAsync(()->forge.game.ability.AbilityUtils.resolve(sa));
        waitFor(()->gui.pendingDescriptor()!=null);
        var d=gui.pendingDescriptor();assertEquals(d.get("type"),"libraryPosition");assertEquals(d.get("positions"),List.of(-1,0));
        assertEquals(((Map<?,?>)((Map<?,?>)((List<?>)d.get("options")).get(0)).get("card")).get("fid"),String.valueOf(target.getId()));
        gui.answerDecision(gui.pendingReqId(),new int[]{0},String.valueOf(choice));result.get(8,TimeUnit.SECONDS);
        assertEquals(opponent.getCardsIn(ZoneType.Library).stream().map(Card::getId).toList(),choice==0?List.of(first.getId(),target.getId()):List.of(target.getId(),first.getId()));
        assertTrue(game.getStack().isEmpty());assertTrue(opponent.getCardsIn(ZoneType.Graveyard).isEmpty());
    }

    @Test(dataProvider="libraryPositions") public void clashTopOrBottomChoiceUsesTheSameInterfaceAndRevokesTemporaryLook(int choice) throws Exception {
        Card target=add("Island",player,ZoneType.Library);add("Forest",player,ZoneType.Library);
        var result=CompletableFuture.supplyAsync(()->controller.willPutCardOnTop(target));
        waitFor(()->gui.pendingDescriptor()!=null);
        var d=gui.pendingDescriptor();assertEquals(d.get("type"),"libraryPosition");assertEquals(d.get("positions"),List.of(0,-1));
        gui.answerDecision(gui.pendingReqId(),new int[]{0},String.valueOf(choice));
        assertEquals(result.get(8,TimeUnit.SECONDS),Boolean.valueOf(choice==0));
        assertFalse(target.getView().canBeShownTo(player.getView()));
    }

    @Test(dataProvider="libraryPositions") public void aetherGustAlsoUsesThePositionInterfaceForASpellOnTheStack(int choice) throws Exception {
        Card first=add("Forest",player,ZoneType.Library);
        Card target=game.getAction().moveToStack(add("Grizzly Bears",player,ZoneType.Hand),null);
        var spell=target.getSpellAbilities().get(0);spell.setActivatingPlayer(player);game.getStack().add(spell);
        var sa=ability("Aether Gust");sa.getTargets().add(spell);
        var result=CompletableFuture.runAsync(()->forge.game.ability.AbilityUtils.resolve(sa));
        waitFor(()->gui.pendingDescriptor()!=null);
        var d=gui.pendingDescriptor();assertEquals(d.get("type"),"libraryPosition");assertEquals(d.get("positions"),List.of(0,-1));
        assertEquals(((Map<?,?>)((Map<?,?>)((List<?>)d.get("options")).get(0)).get("card")).get("fid"),String.valueOf(target.getId()));
        gui.answerDecision(gui.pendingReqId(),new int[]{0},String.valueOf(choice));result.get(8,TimeUnit.SECONDS);
        assertEquals(player.getCardsIn(ZoneType.Library).stream().map(Card::getId).toList(),choice==0?List.of(target.getId(),first.getId()):List.of(first.getId(),target.getId()));
        assertTrue(game.getStack().isEmpty());
    }

    @Test public void positionInterfaceKeepsAnOpponentsFaceDownCardIdentityHidden() throws Exception {
        Card target=add("Lightning Bolt",game.getPlayers().get(1),ZoneType.Battlefield);target.turnFaceDown(true);
        var result=CompletableFuture.supplyAsync(()->gui.chooseLibraryPosition(target.getView(),0,-1));
        waitFor(()->gui.pendingDescriptor()!=null);
        var d=gui.pendingDescriptor();assertEquals(d.get("type"),"libraryPosition");
        String payload=Json.write(d.get("options"));assertFalse(payload.contains("Lightning Bolt"));assertFalse(payload.contains("imgen"));
        gui.answerDecision(gui.pendingReqId(),new int[]{0},"1");assertEquals(result.get(8,TimeUnit.SECONDS).intValue(),1);
        assertFalse(target.getView().canFaceDownBeShownTo(player.getView()));
    }

    @Test public void libraryPositionNeverPublishesAnUnseenCardAndUnsupportedPositionsKeepTheirOriginalFlow() {
        Card secret=add("Lightning Bolt",game.getPlayers().get(1),ZoneType.Library);
        assertNull(gui.chooseLibraryPosition(secret.getView(),0,-1));assertNull(gui.pendingDescriptor());
        Card visible=add("Forest",player,ZoneType.Battlefield);
        assertNull(gui.chooseLibraryPosition(visible.getView(),0,1));assertNull(gui.pendingDescriptor());
    }
    @Test public void mixedHandAndBattlefieldKeepTheirZonesAndSourceAndReleaseTheController() throws Exception {
        var opponent=game.getPlayers().get(1);
        Card hand=add("Lightning Bolt",opponent,ZoneType.Hand),creature=add("Grizzly Bears",opponent,ZoneType.Battlefield);
        add("Island",opponent,ZoneType.Hand);add("Forest",opponent,ZoneType.Battlefield);
        var sa=ability("Cloak and Dagger, Entwined");
        var result=CompletableFuture.supplyAsync(()->controller.chooseSingleEntityForEffect(new CardCollection(List.of(hand,creature)),null,sa,"Exile a card",false,opponent,null));
        waitFor(()->gui.pendingDescriptor()!=null||("chooseCards".equals(request().get("kind"))&&Boolean.TRUE.equals(request().get("ready"))));
        Map<String,Object> descriptor=gui.pendingDescriptor()!=null?gui.pendingDescriptor():request();
        assertEquals(descriptor.get("operation"),"cards");
        assertTrue(Json.write(descriptor).contains("Cloak and Dagger"));
        String payload=Json.write(descriptor);assertTrue(payload.contains("Battlefield"));assertTrue(payload.contains("Hand"));
        var selection=(Map<?,?>)descriptor.get("selection");var groups=(List<?>)selection.get("groups");assertEquals(groups.size(),2);
        assertTrue(Json.write(selection).contains("Forest"),"Visible ineligible cards belong in the region browser");assertFalse(Json.write(selection).contains("Island"),"Unrevealed hand cards must stay hidden");
        if(gui.pendingDescriptor()!=null)gui.answerDecision(gui.pendingReqId(),new int[]{1},null);else selectAndConfirm(creature);
        assertSame(result.get(8,TimeUnit.SECONDS),creature);
        waitFor(()->gui.decisionContext().isEmpty());
    }
    @Test public void multiRegionContextSeparatesOwnersAndNeverGrantsVisibility() {
        var opponent=game.getPlayers().get(1);
        Card own=add("Forest",player,ZoneType.Hand),otherOwn=add("Island",player,ZoneType.Hand),hidden=add("Lightning Bolt",opponent,ZoneType.Hand);
        Card grave=add("Grizzly Bears",opponent,ZoneType.Graveyard);add("Mountain",opponent,ZoneType.Library);
        var context=gui.cardSelectionContext(List.of(own.getView(),hidden.getView(),grave.getView()),null);
        var groups=(List<?>)context.get("groups");assertEquals(groups.size(),3);
        assertEquals(((Map<?,?>)groups.get(0)).get("owner"),"p1");assertEquals(((Map<?,?>)groups.get(1)).get("owner"),"p2");
        String payload=Json.write(context);assertTrue(payload.contains("Island"));assertTrue(payload.contains("Grizzly Bears"));assertFalse(payload.contains("Lightning Bolt"));assertFalse(payload.contains("Mountain"));
        assertTrue(otherOwn.getView().canBeShownTo(player.getView()));assertFalse(hidden.getView().canBeShownTo(player.getView()));
    }
    @Test public void crossRegionLibrarySearchKeepsPartialRevealPermissionsAndLegalIdsSeparate() throws Exception {
        Card forest=add("Forest",player,ZoneType.Library),island=add("Island",player,ZoneType.Library),hidden=add("Mountain",player,ZoneType.Library);
        Card grave=add("Grizzly Bears",player,ZoneType.Graveyard);add("Lightning Bolt",player,ZoneType.Graveyard);
        var reveal=new DelayedReveal(List.of(forest,island),ZoneType.Library,player.getView());
        var result=CompletableFuture.supplyAsync(()->controller.chooseSingleEntityForEffect(new CardCollection(List.of(forest,grave)),reveal,null,"Choose from library or graveyard",false,player,null));
        waitFor(()->"chooseCards".equals(request().get("kind"))&&Boolean.TRUE.equals(request().get("ready")));
        String payload=Json.write(request().get("selection"));assertTrue(payload.contains("Island"));assertTrue(payload.contains("Lightning Bolt"));assertFalse(payload.contains("Mountain"));
        assertFalse(((List<?>)request().get("legalCardIds")).contains(String.valueOf(island.getId())));
        selectAndConfirm(grave);assertSame(result.get(8,TimeUnit.SECONDS),grave);
        assertFalse(forest.getView().canBeShownTo(player.getView()));assertFalse(island.getView().canBeShownTo(player.getView()));assertFalse(hidden.getView().canBeShownTo(player.getView()));
    }
    @Test public void factOrFictionSplitGetsSemanticRoutingFromItsActualSubAbility() throws Exception {
        var sa=ability("Fact or Fiction").getSubAbility();assertEquals(sa.getApi().name(),"TwoPiles");
        Card a=add("Forest",player,ZoneType.Library),b=add("Island",player,ZoneType.Library);
        var result=CompletableFuture.supplyAsync(()->controller.chooseCardsForEffect(new CardCollection(List.of(a,b)),sa,"Separate piles",0,2,false,null));
        waitFor(()->gui.pendingDescriptor()!=null||("chooseCards".equals(request().get("kind"))&&Boolean.TRUE.equals(request().get("ready"))));
        var d=gui.pendingDescriptor()!=null?gui.pendingDescriptor():request();assertEquals(d.get("browser"),"split");
        assertEquals(d.get("type"),"split");assertEquals(d.get("pileCount"),2);
        gui.answerDecision(gui.pendingReqId(),new int[]{},"1,1");
        assertTrue(result.get(8,TimeUnit.SECONDS).isEmpty(),"An empty pile is a legal choice");
    }
    @Test public void completeMultiPilePartitionRejectsMissingAndInvalidDestinationsAndKeepsEmptyPiles() throws Exception {
        var sa=ability("Fact or Fiction").getSubAbility();
        Card a=add("Forest",player,ZoneType.Library),b=add("Island",player,ZoneType.Library),c=add("Mountain",player,ZoneType.Library);
        add("Lightning Bolt",player,ZoneType.Library);
        var source=new CardCollection(List.of(a,b,c));
        var result=CompletableFuture.supplyAsync(()->controller.divideCardsIntoPiles(source,sa,5));
        waitFor(()->gui.pendingDescriptor()!=null);var d=gui.pendingDescriptor();
        assertEquals(d.get("type"),"split");assertEquals(d.get("pileCount"),5);
        assertEquals(((List<?>)d.get("options")).size(),3);assertFalse(Json.write(d).contains("Lightning Bolt"));
        long req=gui.pendingReqId();
        for(String invalid : List.of("0,1", "0,1,2,3", "-1,1,2", "0,1,5", "0,,2", "0,1,1.5", "0,1,2,"))
            expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{},invalid));
        expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{0},"0,1,2"));
        expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{},null));
        assertFalse(result.isDone());gui.answerDecision(req,new int[]{},"4,0,4");
        var piles=result.get(8,TimeUnit.SECONDS);assertEquals(piles.size(),5);
        assertEquals(new ArrayList<>(piles.get(0)),List.of(b));assertEquals(new ArrayList<>(piles.get(4)),List.of(a,c));
        assertTrue(piles.get(1).isEmpty()&&piles.get(2).isEmpty()&&piles.get(3).isEmpty());assertEquals(source.size(),3);
        assertFalse(a.getView().canBeShownTo(player.getView()),"Temporary partition access must end");
    }
    @Test public void completeSplitDefaultAndEmptyPoolReleaseWithoutDroppingCards() throws Exception {
        var sa=ability("Fact or Fiction").getSubAbility();Card a=add("Forest",player,ZoneType.Library);
        var result=CompletableFuture.supplyAsync(()->controller.divideCardsIntoPiles(new CardCollection(a),sa,3));
        waitFor(()->gui.pendingDescriptor()!=null);gui.answerPendingDefault();var piles=result.get(8,TimeUnit.SECONDS);
        assertEquals(piles.size(),3);assertEquals(piles.get(0).getFirst(),a);assertTrue(piles.get(1).isEmpty()&&piles.get(2).isEmpty());
        var empty=controller.divideCardsIntoPiles(CardCollection.EMPTY,sa,4);assertEquals(empty.size(),4);
        assertTrue(empty.stream().allMatch(CardCollectionView::isEmpty));assertNull(gui.pendingDescriptor());
    }
    @Test public void multiplePilesEffectUsesOneCompletePartitionAndResolvesAllPiles() throws Exception {
        WebGuiGame opponentGui=new WebGuiGame();
        ((PlayerControllerHuman)game.getPlayers().get(1).getController()).setGui(opponentGui);
        try {
        Card source=add("Forest",player,ZoneType.Battlefield);
        Card a=add("Grizzly Bears",player,ZoneType.Battlefield),b=add("Llanowar Elves",player,ZoneType.Battlefield);
        var sa=forge.game.ability.AbilityFactory.getAbility("DB$ MultiplePiles | Piles$ 4 | Defined$ You | ValidCards$ Creature | RandomChosen$ True",source);
        sa.setActivatingPlayer(player);
        var result=CompletableFuture.runAsync(()->forge.game.ability.AbilityUtils.resolve(sa));
        waitFor(()->gui.pendingDescriptor()!=null);var d=gui.pendingDescriptor();
        assertEquals(d.get("pileCount"),4);assertEquals(d.get("browser"),"split");assertEquals(((List<?>)d.get("options")).size(),2);
        gui.answerDecision(gui.pendingReqId(),new int[]{},"3,0");result.get(8,TimeUnit.SECONDS);
        assertNull(gui.pendingDescriptor());assertEquals(a.getZone().getZoneType(),ZoneType.Battlefield);assertEquals(b.getZone().getZoneType(),ZoneType.Battlefield);
        } finally { opponentGui.stop(); }
    }
    @Test public void faceDownPileNeverSendsCardIdentityAndChoiceReturnsWholePile() throws Exception {
        var sa=ability("Fact or Fiction").getSubAbility();
        Card secret=add("Lightning Bolt",player,ZoneType.Library),visible=add("Forest",player,ZoneType.Library);
        var result=CompletableFuture.supplyAsync(()->controller.chooseCardsPile(sa,new CardCollection(secret),new CardCollection(visible),"One"));
        waitFor(()->gui.pendingDescriptor()!=null);var d=gui.pendingDescriptor();assertEquals(d.get("type"),"piles");
        String payload=Json.write(d.get("piles"));assertFalse(payload.contains("Lightning Bolt"));assertTrue(payload.contains("Forest"));
        expectThrows(IllegalArgumentException.class,()->gui.answerDecision(gui.pendingReqId(),new int[]{0,1},null));
        gui.answerDecision(gui.pendingReqId(),new int[]{1},null);assertFalse(result.get(8,TimeUnit.SECONDS));
    }
    @Test public void xAnnouncementUsesTheCornerPickerAndConfirmsAnInteger() throws Exception {
        var sa=ability("Fireball");
        var result=CompletableFuture.supplyAsync(()->controller.announceRequirements(sa,0,12,"X"));
        waitFor(()->gui.pendingDescriptor()!=null);var d=gui.pendingDescriptor();
        assertEquals(d.get("browser"),"xValue");assertEquals(d.get("canCancel"),true);assertEquals(d.get("valueMin"),0);assertEquals(d.get("valueMax"),12);
        assertNotNull(d.get("sourceCard"));long req=gui.pendingReqId();
        expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{},"13"));assertFalse(result.isDone());
        assertEquals(command(Map.of("id","decide","reqId",req,"picks",List.of(),"value","5")).get("outcome"),"accepted");
        assertEquals(result.get(8,TimeUnit.SECONDS).intValue(),5);waitFor(()->gui.decisionContext().isEmpty());
    }
    @Test public void cancellingXReturnsNullInsteadOfCommittingZeroOrTheMinimum() throws Exception {
        var sa=ability("Fireball");
        var result=CompletableFuture.supplyAsync(()->controller.announceRequirements(sa,1,12,"X"));
        waitFor(()->gui.pendingDescriptor()!=null);long req=gui.pendingReqId();
        assertEquals(command(Map.of("id","decide","reqId",req,"picks",List.of(),"value","cancel")).get("outcome"),"accepted");
        assertNull(result.get(8,TimeUnit.SECONDS));waitFor(()->gui.decisionContext().isEmpty());
    }
    @Test public void mandatoryXAndOrdinaryNumbersRejectCancellation() throws Exception {
        var sa=ability("Fireball");sa.getPayCosts().setMandatory(true);
        var result=CompletableFuture.supplyAsync(()->controller.announceRequirements(sa,0,12,"X"));
        waitFor(()->gui.pendingDescriptor()!=null);assertEquals(gui.pendingDescriptor().get("canCancel"),false);long req=gui.pendingReqId();
        expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{},"cancel"));assertFalse(result.isDone());
        gui.answerDecision(req,new int[]{},"2");assertEquals(result.get(8,TimeUnit.SECONDS).intValue(),2);
        waitFor(()->gui.pendingDescriptor()==null&&gui.decisionContext().isEmpty());
        var number=CompletableFuture.supplyAsync(()->controller.chooseNumber(sa,"Choose a number",0,12));
        waitFor(()->gui.pendingDescriptor()!=null);assertEquals(gui.pendingDescriptor().get("browser"),"number");long numberReq=gui.pendingReqId();
        expectThrows(IllegalArgumentException.class,()->gui.answerDecision(numberReq,new int[]{},"cancel"));
        gui.answerDecision(numberReq,new int[]{},"3");assertEquals(number.get(8,TimeUnit.SECONDS).intValue(),3);
    }
    @Test public void numericRangesAreBoundedWithoutAllocatingAListAndRejectOutOfRange() throws Exception {
        var sa=ability("Fireball");var result=CompletableFuture.supplyAsync(()->controller.chooseNumber(sa,"Choose X",2,Integer.MAX_VALUE));
        waitFor(()->gui.pendingDescriptor()!=null);var d=gui.pendingDescriptor();assertEquals(d.get("valueMin"),2);assertEquals(d.get("valueMax"),Integer.MAX_VALUE);assertFalse(d.containsKey("options"));
        long req=gui.pendingReqId();expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{},"1"));expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{},"2147483648"));
        gui.answerDecision(req,new int[]{},"123456");assertEquals(result.get(8,TimeUnit.SECONDS).intValue(),123456);
    }
    @Test public void colorsUseActualSymbolsAndRejectDuplicatePicks() throws Exception {
        var sa=ability("Prismatic Omen");
        var result=CompletableFuture.supplyAsync(()->controller.chooseColors("Choose colors",sa,1,2,forge.card.ColorSet.fromMask(forge.card.MagicColor.ALL_COLORS)));
        waitFor(()->gui.pendingDescriptor()!=null);assertEquals(gui.pendingDescriptor().get("browser"),"color");assertTrue(Json.write(gui.pendingDescriptor().get("options")).contains("\"symbol\":\"U\""));
        long req=gui.pendingReqId();expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{1,1},null));expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{0,1,2},null));
        gui.answerDecision(req,new int[]{1,4},null);assertEquals(result.get(8,TimeUnit.SECONDS).getColor(),(byte)(forge.card.MagicColor.BLUE|forge.card.MagicColor.GREEN));
    }
    @Test public void arrangementPreservesFixedAnchorsAndAllowedDestinations() throws Exception {
        Card a=add("Forest",player,ZoneType.Library),fixed=add("Island",player,ZoneType.Library),b=add("Mountain",player,ZoneType.Library);
        var result=CompletableFuture.supplyAsync(()->gui.manipulateCardList("Move",List.of(a.getView(),fixed.getView(),b.getView()),List.of(a.getView(),b.getView()),false,true,false));
        waitFor(()->gui.pendingDescriptor()!=null);assertEquals(gui.pendingDescriptor().get("type"),"arrange");long req=gui.pendingReqId();
        expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{0,1,2},null));
        gui.answerDecision(req,new int[]{1,2,0},null);assertEquals(result.get(8,TimeUnit.SECONDS),List.of(fixed.getView(),b.getView(),a.getView()));
    }
    @Test public void arbitraryPositionCannotReorderFixedCards() throws Exception {
        var views=List.of(add("Forest",player,ZoneType.Library).getView(),add("Island",player,ZoneType.Library).getView(),add("Mountain",player,ZoneType.Library).getView());
        var result=CompletableFuture.supplyAsync(()->gui.manipulateCardList("Position",views,List.of(views.get(0)),false,false,true));
        waitFor(()->gui.pendingDescriptor()!=null);long req=gui.pendingReqId();expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{2,0,1},null));
        gui.answerDecision(req,new int[]{1,0,2},null);assertEquals(result.get(8,TimeUnit.SECONDS),List.of(views.get(1),views.get(0),views.get(2)));
    }
    @Test public void manaCombinationsUseManaChoicesInsteadOfAmountAllocation() throws Exception {
        var sa=ability("Forest");
        var result=CompletableFuture.supplyAsync(()->controller.specifyManaCombo(sa,forge.card.ColorSet.fromNames("G","U"),3,false));
        for(int step=1;step<=3;step++) {
            final int expected=step;
            waitFor(()->gui.pendingDescriptor()!=null&&Integer.valueOf(expected).equals(((Map<?,?>)gui.pendingDescriptor().getOrDefault("details",Map.of())).get("step")));
            var d=gui.pendingDescriptor();assertEquals(d.get("browser"),"manaProduction");assertNotEquals(d.get("type"),"amount");
            var details=(Map<?,?>)d.get("details");assertEquals(details.get("steps"),3);assertEquals(details.get("manaAmount"),1);
            assertEquals(details.get("chosen"),Collections.nCopies(step-1,"G"));assertEquals(details.get("different"),false);
            var options=(List<?>)d.get("options");String symbol=step==3?"U":"G";int pick=-1;
            for(int i=0;i<options.size();i++)if(symbol.equals(((Map<?,?>)options.get(i)).get("symbol")))pick=i;
            assertTrue(pick>=0);gui.answerDecision(gui.pendingReqId(),new int[]{pick},null);
        }
        assertEquals(result.get(8,TimeUnit.SECONDS),Map.of(forge.card.MagicColor.GREEN,2,forge.card.MagicColor.BLUE,1));
    }
    @Test public void distinctManaCombinationsRemovePreviouslyChosenColors() throws Exception {
        var sa=ability("Forest");
        var result=CompletableFuture.supplyAsync(()->controller.specifyManaCombo(sa,forge.card.ColorSet.fromNames("W","U","G"),2,true));
        waitFor(()->gui.pendingDescriptor()!=null);var first=(Map<?,?>)((List<?>)gui.pendingDescriptor().get("options")).get(0);String symbol=String.valueOf(first.get("symbol"));
        long req=gui.pendingReqId();gui.answerDecision(req,new int[]{0},null);
        waitFor(()->gui.pendingDescriptor()!=null&&gui.pendingReqId()!=req);
        var options=(List<?>)gui.pendingDescriptor().get("options");assertEquals(options.size(),2);
        assertTrue(options.stream().noneMatch(o->symbol.equals(((Map<?,?>)o).get("symbol"))));gui.answerDecision(gui.pendingReqId(),new int[]{0},null);
        assertEquals(result.get(8,TimeUnit.SECONDS).size(),2);
    }
    @Test public void amountLimitsAndMinimumsAreEnforcedBeforeEngineResumes() throws Exception {
        var source=add("Forest",player,ZoneType.Battlefield).getView();Map<Object,Integer> targets=new LinkedHashMap<>();targets.put("A",2);targets.put("B",4);
        var result=CompletableFuture.supplyAsync(()->gui.assignGenericAmount(source,targets,4,true,"Counters"));waitFor(()->gui.pendingDescriptor()!=null);long req=gui.pendingReqId();
        for(String invalid:List.of("-1,5","0,4","3,1","1,1","2147483647,2147483647"))expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{},invalid));
        assertFalse(result.isDone());gui.answerDecision(req,new int[]{},"1,3");assertEquals(result.get(8,TimeUnit.SECONDS),Map.of("A",1,"B",3));
    }
    @Test public void savedTriggerOrderCanActuallyBeReordered() throws Exception {
        var result=CompletableFuture.supplyAsync(()->gui.order("Triggers","First",0,0,List.of(),List.of("A","B"),null,false,true));
        waitFor(()->gui.pendingDescriptor()!=null);assertEquals(gui.pendingDescriptor().get("type"),"reorder");gui.answerDecision(gui.pendingReqId(),new int[]{1,0},null);assertEquals(result.get(8,TimeUnit.SECONDS).ordered(),List.of("B","A"));
    }
    @Test public void stackKindsKeepMultipleAbilitiesSeparateFromTheirSourceAndFromSpells() {
        Card tome=add("Jayemdae Tome",player,ZoneType.Battlefield);
        var ability=tome.getSpellAbilities().stream().filter(a->!a.isSpell()).findFirst().orElseThrow();ability.setActivatingPlayer(player);
        game.getStack().add(ability);game.getStack().add(ability.copy());
        Card bear=add("Grizzly Bears",player,ZoneType.Hand);var spell=bear.getSpellAbilities().get(0);spell.setActivatingPlayer(player);game.getStack().add(spell);
        var stack=(List<?>)GameViewSerializer.toMap(game.getView(),player.getView(),"",List.of()).get("stack");
        var abilities=stack.stream().map(v->(Map<?,?>)v).filter(v->"activated".equals(v.get("stackKind"))).toList();
        assertEquals(abilities.size(),2);assertNotEquals(abilities.get(0).get("stackId"),abilities.get(1).get("stackId"));
        assertEquals(abilities.get(0).get("fid"),String.valueOf(tome.getId()));assertEquals(abilities.get(1).get("fid"),String.valueOf(tome.getId()));
        assertTrue(stack.stream().map(v->(Map<?,?>)v).anyMatch(v->"spell".equals(v.get("stackKind"))));
        assertEquals(tome.getZone().getZoneType(),ZoneType.Battlefield);
    }
    @Test public void abilityOrderCarriesIndependentFacesAndPreservesTheEngineIndices() throws Exception {
        Card tome=add("Jayemdae Tome",player,ZoneType.Battlefield);
        var a=tome.getSpellAbilities().stream().filter(sa->!sa.isSpell()).findFirst().orElseThrow();a.setActivatingPlayer(player);var b=a.copy();
        var result=CompletableFuture.supplyAsync(()->controller.orderSimultaneousSa(List.of(a,b)));
        waitFor(()->gui.pendingDescriptor()!=null);var options=(List<?>)gui.pendingDescriptor().get("options");
        for(int i=0;i<2;i++){var option=(Map<?,?>)options.get(i);assertEquals(option.get("idx"),i);var face=(Map<?,?>)option.get("ability");assertEquals(face.get("stackKind"),"activated");assertEquals(face.get("fid"),String.valueOf(tome.getId()));assertNotNull(face.get("note"));}
        gui.answerDecision(gui.pendingReqId(),new int[]{1,0},null);assertEquals(result.get(8,TimeUnit.SECONDS),List.of(b,a));
    }
    @Test public void actualTriggersCarryTriggerKindInBothOrderAndStack() throws Exception {
        Card soul=add("Soul Warden",player,ZoneType.Battlefield),essence=add("Elvish Visionary",player,ZoneType.Battlefield);
        var a=soul.getTriggers().get(0).ensureAbility();var b=essence.getTriggers().get(0).ensureAbility();a.setActivatingPlayer(player);b.setActivatingPlayer(player);
        a.setDescription("Soul Warden: gain 1 life");b.setDescription("Elvish Visionary: draw a card");
        var result=CompletableFuture.supplyAsync(()->controller.orderSimultaneousSa(List.of(a,b)));
        waitFor(()->gui.pendingDescriptor()!=null);for(var option:(List<?>)gui.pendingDescriptor().get("options"))assertEquals(((Map<?,?>)((Map<?,?>)option).get("ability")).get("stackKind"),"triggered");
        gui.answerDecision(gui.pendingReqId(),new int[]{1,0},null);assertEquals(result.get(8,TimeUnit.SECONDS),List.of(b,a));
        game.getStack().add(a);var stack=(List<?>)GameViewSerializer.toMap(game.getView(),player.getView(),"",List.of()).get("stack");assertEquals(((Map<?,?>)stack.get(0)).get("stackKind"),"triggered");
    }
    @Test public void readAheadUsesChapterContextFromTheSagaRules() throws Exception {
        Card saga=add("The Cruelty of Gix",player,ZoneType.Hand);
        var sa=forge.game.ability.AbilityFactory.getAbility("DB$ PutCounter | Defined$ Self | CounterType$ LORE | UpTo$ True | UpToMin$ 1 | CounterNum$ 3",saga);sa.setActivatingPlayer(player);
        var result=CompletableFuture.supplyAsync(()->controller.chooseNumber(sa,"Choose chapter",1,3));waitFor(()->gui.pendingDescriptor()!=null);
        assertEquals(gui.pendingDescriptor().get("browser"),"chapter");gui.answerDecision(gui.pendingReqId(),new int[]{},"2");assertEquals(result.get(8,TimeUnit.SECONDS).intValue(),2);
    }
    @Test public void trampleNeedsLethalDamageBeforeAssigningToTheDefender() throws Exception {
        CardView attacker=add("Colossal Dreadmaw",player,ZoneType.Battlefield).getView(),blocker=add("Grizzly Bears",game.getPlayers().get(1),ZoneType.Battlefield).getView();
        var result=CompletableFuture.supplyAsync(()->gui.assignCombatDamage(attacker,List.of(blocker),6,game.getPlayers().get(1).getView(),false,false));
        waitFor(()->gui.pendingDescriptor()!=null);var options=(List<?>)gui.pendingDescriptor().get("options");assertEquals(options.size(),2);
        var defender=(Map<?,?>)options.get(1);assertEquals(defender.get("playerId"),"p2");assertEquals(defender.get("life"),game.getPlayers().get(1).getLife());assertEquals(defender.get("defender"),true);long req=gui.pendingReqId();
        expectThrows(IllegalArgumentException.class,()->gui.answerDecision(req,new int[]{},"1,5"));gui.answerDecision(req,new int[]{},"2,4");var answer=result.get(8,TimeUnit.SECONDS);assertEquals(answer.get(blocker).intValue(),2);assertEquals(answer.get(null).intValue(),4);
    }

    private WebGuiGame opponentGui() {
        var opponent=game.getPlayers().get(1);var other=new WebGuiGame();other.setGameView(game.getView());
        var human=(PlayerControllerHuman)opponent.getController();human.setGui(other);other.setGameController(opponent.getView(),human);
        var views=new TrackableCollection<PlayerView>();views.add(opponent.getView());other.openView(views);return other;
    }
    @Test public void actualCloakAbilityRevealsThenOffersBothZonesAndExilesTheChosenCreature() throws Exception {
        var other=opponentGui();other.setDecisionTimeoutMs(5);
        try {
            Card source=add("Cloak and Dagger, Entwined",player,ZoneType.Battlefield);
            var opponent=game.getPlayers().get(1);add("Lightning Bolt",opponent,ZoneType.Hand);Card creature=add("Grizzly Bears",opponent,ZoneType.Battlefield);
            var sa=forge.game.ability.AbilityFactory.getAbility(source.getSVar("TrigRevealHand"),source);sa.setActivatingPlayer(player);sa.getTargets().add(opponent);sa.getSubAbility().getTargets().add(creature);
            var result=CompletableFuture.runAsync(()->forge.game.ability.AbilityUtils.resolve(sa));
            waitFor(()->result.isDone()||gui.pendingDescriptor()!=null||("chooseCards".equals(request().get("kind"))&&Boolean.TRUE.equals(request().get("ready"))));
            if(result.isDone())result.get(8,TimeUnit.SECONDS);
            var d=gui.pendingDescriptor()!=null?gui.pendingDescriptor():request();String json=Json.write(d);assertTrue(json.contains("Battlefield"));assertTrue(json.contains("Hand"));
            if(gui.pendingDescriptor()!=null){var opts=(List<?>)d.get("options");int index=-1;for(int i=0;i<opts.size();i++)if(Json.write(opts.get(i)).contains("Grizzly Bears"))index=i;assertTrue(index>=0);gui.answerDecision(gui.pendingReqId(),new int[]{index},null);}
            else selectAndConfirm(creature);
            result.get(8,TimeUnit.SECONDS);assertNull(gui.pendingDescriptor());assertTrue(opponent.getCardsIn(ZoneType.Exile).stream().anyMatch(c->c.getName().equals("Grizzly Bears")));
            assertEquals(opponent.getCardsIn(ZoneType.Hand).size(),1);
        } finally {other.answerPendingDefault();other.stop();}
    }
    @Test public void actualDungeonAbilitySelectsDungeonAndThenRoomAndAdvancesTheGame() throws Exception {
        var source=add("Dungeon Map",player,ZoneType.Battlefield);var sa=source.getSpellAbilities().stream().filter(a->a.getApi()==forge.game.ability.ApiType.Venture).findFirst().orElseThrow();sa.setActivatingPlayer(player);
        var result=CompletableFuture.runAsync(()->forge.game.ability.AbilityUtils.resolve(sa));waitFor(()->gui.pendingDescriptor()!=null);
        var d=gui.pendingDescriptor();assertEquals(d.get("browser"),"dungeon");
        var options=(List<?>)d.get("options");int lostMine=-1;for(int i=0;i<options.size();i++)if(Json.write(options.get(i)).contains("Lost Mine of Phandelver"))lostMine=i;assertTrue(lostMine>=0);
        gui.answerDecision(gui.pendingReqId(),new int[]{lostMine},null);result.get(8,TimeUnit.SECONDS);
        Card dungeon=player.getCardsIn(ZoneType.Command).stream().filter(c->c.getType().isDungeon()).findFirst().orElseThrow();assertEquals(dungeon.getCurrentRoom(),"Cave Entrance");
        var second=CompletableFuture.runAsync(()->forge.game.ability.AbilityUtils.resolve(sa));waitFor(()->gui.pendingDescriptor()!=null);assertEquals(gui.pendingDescriptor().get("browser"),"dungeonRoom");gui.answerDecision(gui.pendingReqId(),new int[]{1},null);second.get(8,TimeUnit.SECONDS);assertNotEquals(dungeon.getCurrentRoom(),"Cave Entrance");
    }
    @Test public void relatedGroupsFollowActualAttachmentsAndFilterFaceDownExileIdentities() {
        Card source=add("Grizzly Bears",player,ZoneType.Battlefield),equipment=add("Bonesplitter",player,ZoneType.Battlefield),hidden=add("Lightning Bolt",game.getPlayers().get(1),ZoneType.Exile);
        equipment.attachToEntity(source,null);hidden.turnFaceDown(true);source.addExiledCard(hidden);
        String json=Json.write(GameViewSerializer.toMap(game.getView(),player.getView(),"",List.of()).get("relatedCards"));
        assertTrue(json.contains("Bonesplitter"),json);assertTrue(json.contains("faceDown"),json);assertFalse(json.contains("Lightning Bolt"),json);
    }
    @Test public void relatedGraphRetainsDirectSourcesAndDeduplicatesImprintedExile() {
        Card source=add("Grizzly Bears",player,ZoneType.Battlefield),equipment=add("Bonesplitter",player,ZoneType.Battlefield);
        Card exiled=add("Forest",player,ZoneType.Exile),imprinted=add("Island",player,ZoneType.Exile);
        equipment.attachToEntity(source,null);equipment.addExiledCard(exiled);source.addExiledCard(imprinted);source.addImprintedCard(imprinted);
        var graph=(Map<?,?>)GameViewSerializer.toMap(game.getView(),player.getView(),"",List.of()).get("relatedCards");
        var root=(List<?>)graph.get(String.valueOf(source.getId()));
        assertEquals(root.size(),2);assertEquals(((Map<?,?>)root.get(0)).get("kind"),"attachment");
        assertEquals(((Map<?,?>)root.get(1)).get("kind"),"imprint");
        var nested=(Map<?,?>)((List<?>)graph.get(String.valueOf(equipment.getId()))).get(0);
        assertEquals(nested.get("sourceId"),String.valueOf(equipment.getId()));
        assertEquals(((Map<?,?>)nested.get("source")).get("name"),"Bonesplitter");
        assertEquals(((Map<?,?>)((List<?>)nested.get("cards")).get(0)).get("name"),"Forest");
    }
    @DataProvider public Object[][] mergePositions(){return new Object[][]{{true},{false}};}
    private void resolveMutate(Card host,Card target,boolean onTop) throws Exception {
        var sa=forge.game.ability.AbilityFactory.getAbility("AB$ Mutate | Cost$ 0 | ValidTgts$ Creature.YouCtrl",host);
        sa.setActivatingPlayer(player);sa.getTargets().add(target);
        var result=CompletableFuture.runAsync(()->new forge.game.ability.effects.MutateEffect().resolve(sa));
        waitFor(()->gui.pendingDescriptor()!=null||("chooseCards".equals(request().get("kind"))&&Boolean.TRUE.equals(request().get("ready"))));
        Card chosen=onTop?host:target;
        if(gui.pendingDescriptor()!=null){
            var options=(List<?>)gui.pendingDescriptor().get("options");int idx=-1;
            for(int i=0;i<options.size();i++)if(Json.write(options.get(i)).contains(chosen.getName()))idx=i;
            assertTrue(idx>=0,Json.write(gui.pendingDescriptor()));gui.answerDecision(gui.pendingReqId(),new int[]{idx},null);
        }else selectAndConfirm(chosen);
        result.get(8,TimeUnit.SECONDS);
        assertEquals(target.getMergedCards().getFirst(),onTop?host:target,"Actual mutate top choice");
    }
    @Test(dataProvider="mergePositions") public void actualMutatePublishesOnlyLowerPrintedPiecesWithoutActionIds(boolean onTop) throws Exception {
        Card target=add("Grizzly Bears",player,ZoneType.Battlefield),host=add("Gemrazer",player,ZoneType.Hand);
        resolveMutate(host,target,onTop);
        var graph=(Map<?,?>)GameViewSerializer.toMap(game.getView(),player.getView(),"",List.of()).get("relatedCards");
        var group=(Map<?,?>)((List<?>)graph.get(String.valueOf(target.getId()))).get(0);
        assertEquals(group.get("kind"),"mutate");var pieces=(List<?>)group.get("cards");assertEquals(pieces.size(),1);
        var piece=(Map<?,?>)pieces.get(0);assertEquals(piece.get("name"),onTop?"Grizzly Bears":"Gemrazer",Json.write(group));
        assertFalse(piece.containsKey("fid"));assertEquals(piece.get("displayOnly"),true);assertNotNull(piece.get("relatedKey"));
        assertEquals(((Map<?,?>)group.get("source")).get("name"),onTop?"Gemrazer":"Grizzly Bears");
        Card second=add("Migratory Greathorn",player,ZoneType.Hand);resolveMutate(second,target,onTop);
        graph=(Map<?,?>)GameViewSerializer.toMap(game.getView(),player.getView(),"",List.of()).get("relatedCards");
        group=(Map<?,?>)((List<?>)graph.get(String.valueOf(target.getId()))).get(0);pieces=(List<?>)group.get("cards");
        assertEquals(pieces.size(),2);assertEquals(pieces.stream().map(p->((Map<?,?>)p).get("name")).toList(),
                onTop?List.of("Gemrazer","Grizzly Bears"):List.of("Gemrazer","Migratory Greathorn"));
        assertEquals(pieces.stream().map(p->((Map<?,?>)p).get("relatedKey")).distinct().count(),2L);
        for(Object p:pieces)assertFalse(((Map<?,?>)p).containsKey("fid"));
    }
    @Test public void alternativeStartingHandsCanSelectTheThirdGroupWithoutCyclingOrMutatingIt() throws Exception {
        var hands=List.of(List.of(add("Forest",player,ZoneType.Hand).getView()),List.of(add("Island",player,ZoneType.Hand).getView()),List.of(add("Mountain",player,ZoneType.Hand).getView()));
        var result=CompletableFuture.supplyAsync(()->gui.chooseStartingHandGroup(hands));waitFor(()->gui.pendingDescriptor()!=null);assertEquals(((List<?>)gui.pendingDescriptor().get("piles")).size(),3);gui.answerDecision(gui.pendingReqId(),new int[]{2},null);assertEquals(result.get(8,TimeUnit.SECONDS).intValue(),2);assertEquals(hands.size(),3);
    }

    @Test public void actualAetherGustUsesPositionContextAndMovesTheCardToTheChosenLibraryEnd() throws Exception {
        var sa=ability("Aether Gust");Card creature=add("Grizzly Bears",player,ZoneType.Battlefield);add("Forest",player,ZoneType.Library);sa.getTargets().add(creature);
        var result=CompletableFuture.runAsync(()->forge.game.ability.AbilityUtils.resolve(sa));
        waitFor(()->gui.pendingDescriptor()!=null||("confirm".equals(request().get("kind"))&&Boolean.TRUE.equals(request().get("ready"))));
        var d=gui.pendingDescriptor()!=null?gui.pendingDescriptor():request();assertEquals(d.get("browser"),"position");assertTrue(Json.write(d.get("details")).contains("LibraryPositionAlternative"));
        if(gui.pendingDescriptor()!=null)gui.answerDecision(gui.pendingReqId(),new int[]{0},"1");else command(Map.of("id","cancel"));
        result.get(8,TimeUnit.SECONDS);var library=player.getCardsIn(ZoneType.Library);assertEquals(library.getLast().getName(),"Grizzly Bears");assertEquals(library.size(),2);
    }

    @Test public void realGraveyardTargetsPublishBothOwnersAndOnlyEngineLegalChoices() throws Exception {
        var sa=ability("Reanimate");var opponent=game.getPlayers().get(1);
        Card own=add("Grizzly Bears",player,ZoneType.Graveyard),foreign=add("Grizzly Bears",opponent,ZoneType.Graveyard);
        Card land=add("Forest",player,ZoneType.Graveyard),hidden=add("Lightning Bolt",opponent,ZoneType.Hand);
        var result=CompletableFuture.supplyAsync(()->controller.chooseTargetsFor(sa));
        waitFor(()->"chooseTarget".equals(request().get("kind"))&&Boolean.TRUE.equals(request().get("ready")));
        var r=request();assertEquals(((Number)r.get("min")).intValue(),1);assertEquals(((Number)r.get("max")).intValue(),1);
        assertEquals(((List<?>)r.get("legalCardIds")).size(),2);
        assertFalse(((List<?>)r.get("legalCardIds")).contains(String.valueOf(land.getId())));
        var selection=(Map<?,?>)r.get("selection");assertEquals(((List<?>)selection.get("groups")).size(),2);
        String json=Json.write(selection);assertTrue(json.contains("Forest"));assertFalse(json.contains("Lightning Bolt"));
        assertEquals(command(Map.of("id","select","cardId",String.valueOf(hidden.getId()))).get("outcome"),"rejected");
        assertFalse(result.isDone());
        assertEquals(command(Map.of("id","select","cardId",String.valueOf(foreign.getId()))).get("outcome"),"accepted");
        assertTrue(result.get(8,TimeUnit.SECONDS));assertEquals(sa.getTargetCard(),foreign);
        var targets=(List<?>)WebTargeting.describe(sa,player.getView(),game.getView()).get("targets");
        var target=(Map<?,?>)targets.get(0);assertEquals(target.get("zone"),"Graveyard");assertEquals(target.get("owner"),"p2");
        assertFalse(target.containsKey("name"));assertFalse(target.containsKey("img"));
    }

    @Test public void singleGraveyardTargetAndOrdinaryChoiceHaveDistinctDescriptors() throws Exception {
        var sa=ability("Regrowth");Card forest=add("Forest",player,ZoneType.Graveyard);add("Grizzly Bears",player,ZoneType.Graveyard);
        var result=CompletableFuture.supplyAsync(()->controller.chooseTargetsFor(sa));
        waitFor(()->"chooseTarget".equals(request().get("kind"))&&Boolean.TRUE.equals(request().get("ready")));
        assertEquals(((Map<?,?>)request().get("selection")).get("owner"),"p1");
        command(Map.of("id","select","cardId",String.valueOf(forest.getId())));assertTrue(result.get(8,TimeUnit.SECONDS));
        var choice=CompletableFuture.supplyAsync(()->gui.chooseSingleEntityForEffect("选择一张牌",List.of(forest.getView()),null,false));
        waitFor(()->gui.pendingDescriptor()!=null);var descriptor=gui.pendingDescriptor();
        assertNull(descriptor.get("targeting"));assertNotEquals(descriptor.get("operation"),"target");
        gui.answerDecision(gui.pendingReqId(),new int[]{0},null);assertEquals(choice.get(8,TimeUnit.SECONDS),forest.getView());
    }

    @Test public void actualCounterspellTargetCarriesStackIdentityAndTargetScope() throws Exception {
        Card source=game.getAction().moveToStack(add("Lightning Bolt",player,ZoneType.Hand),null);
        var bolt=source.getSpellAbilities().get(0);bolt.setActivatingPlayer(player);bolt.getTargets().add(game.getPlayers().get(1));game.getStack().add(bolt);
        Card other=game.getAction().moveToStack(add("Grizzly Bears",game.getPlayers().get(1),ZoneType.Hand),null);
        var otherSpell=other.getSpellAbilities().get(0);otherSpell.setActivatingPlayer(game.getPlayers().get(1));game.getStack().add(otherSpell);
        var counter=ability("Counterspell");
        var result=CompletableFuture.supplyAsync(()->controller.chooseTargetsFor(counter));
        waitFor(()->gui.pendingDescriptor()!=null);var descriptor=gui.pendingDescriptor();
        assertEquals(descriptor.get("targeting"),true);assertEquals(descriptor.get("browser"),"cards");
        var options=(List<?>)descriptor.get("options");int index=-1;
        for(int i=0;i<options.size();i++){var card=(Map<?,?>)((Map<?,?>)options.get(i)).get("card");if(card!=null&&Objects.equals(card.get("fid"),String.valueOf(source.getId())))index=i;}
        assertTrue(index>=0);var option=(Map<?,?>)options.get(index);
        int targetAbilityId=((Number)((Map<?,?>)option.get("target")).get("abilityId")).intValue();
        assertNotNull(((Map<?,?>)option.get("target")).get("stackId"));
        gui.answerDecision(gui.pendingReqId(),new int[]{index},null);assertTrue(result.get(8,TimeUnit.SECONDS));
        var view=new forge.game.spellability.SpellAbilityStackInstance(counter).getView();
        assertTrue(view.getTargetSpellAbilityIds().contains(targetAbilityId));
        assertEquals(WebTargeting.stackTargets(view,List.of(player.getView(),game.getPlayers().get(1).getView())).get(0).get("abilityId"),targetAbilityId);
    }

}

