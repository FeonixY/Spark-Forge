package forge.web;

import forge.deck.Deck;
import forge.game.*;
import forge.game.ability.*;
import forge.game.card.*;
import forge.game.event.*;
import forge.game.phase.PhaseType;
import forge.game.player.*;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.model.FModel;
import forge.player.*;
import forge.trackable.TrackableCollection;
import org.testng.annotations.*;
import java.util.*;
import java.util.concurrent.*;
import static org.testng.Assert.*;

/** Assertions inspect recipient JSON, not merely server memory or a visual card back. */
public class WebLibraryKnowledgeTest {
    private Game game;
    private Player a,b;
    private WebGuiGame ga,gb;
    private final List<WebGuiGame> guis=new ArrayList<>();
    private static final String[] NAMES={"Forest","Island","Mountain","Swamp","Plains","Lightning Bolt","Grizzly Bears","Opt","Counterspell","Ponder"};
    @BeforeClass public void initialize(){MatchBootstrap.ensureInitialized();}
    @BeforeMethod public void setup(){create(2);}
    private void create(int count){
        guis.forEach(WebGuiGame::stop);guis.clear();
        List<RegisteredPlayer> seats=new ArrayList<>();
        for(int i=0;i<count;i++)seats.add(new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("Seat"+i)));
        var rules=new GameRules(GameType.Constructed);game=new Game(seats,rules,new Match(rules,seats,"Library visibility"));
        a=game.getPlayers().get(0);b=game.getPlayers().get(1);game.setAge(GameStage.Play);
        game.getPlayers().forEach(Player::updateOpponentsForView);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1,a);game.getPhaseHandler().onStackResolved();
        for(Player player:game.getPlayers()){
            var gui=new WebGuiGame();gui.setGameView(game.getView());gui.setDecisionTimeoutMs(1);
            var controller=(PlayerControllerHuman)player.getController();controller.setGui(gui);gui.setGameController(player.getView(),controller);
            var views=new TrackableCollection<PlayerView>();views.add(player.getView());gui.openView(views);guis.add(gui);
        }
        ga=guis.get(0);gb=guis.get(1);
    }
    @AfterMethod public void close(){guis.forEach(g->{g.answerPendingDefault();g.stop();});guis.clear();}
    private Card add(String name,Player owner,ZoneType zone){
        Card c=Card.fromPaperCard(FModel.getMagicDb().getCommonCards().getCard(name),owner);
        c.setGameTimestamp(game.getNextTimestamp());owner.getZone(zone).add(c);return c;
    }
    private List<Card> deck(Player p,int count){List<Card> cards=new ArrayList<>();for(int i=0;i<count;i++)cards.add(add(NAMES[i%NAMES.length],p,ZoneType.Library));return cards;}
    @SuppressWarnings("unchecked") private Map<String,Object> state(WebGuiGame g){return (Map<String,Object>)Json.parse(g.buildJson());}
    @SuppressWarnings("unchecked") private Map<String,Object> row(WebGuiGame gui,Player owner){
        String id="p"+(game.getPlayers().indexOf(owner)+1);
        return ((List<Map<String,Object>>)(List<?>)state(gui).get("players")).stream().filter(p->id.equals(p.get("id"))).findFirst().orElseThrow();
    }
    @SuppressWarnings("unchecked") private List<Map<String,Object>> known(WebGuiGame gui,Player owner){return (List<Map<String,Object>>)(List<?>)row(gui,owner).get("libraryKnown");}
    private Map<Integer,String> faces(WebGuiGame gui,Player owner){Map<Integer,String> out=new TreeMap<>();known(gui,owner).forEach(c->out.put(((Number)c.get("pos")).intValue(),(String)c.get("name")));return out;}
    private void observe(Player viewer,Card... cards){game.getAction().revealLibraryPositions(Arrays.asList(cards),List.of(viewer));}
    private SpellAbility ability(String script,Player player){var sa=AbilityFactory.getAbility(script,add("Opt",player,ZoneType.Hand));sa.setActivatingPlayer(player);return sa;}
    private Card put(Card card,int pos,SpellAbility cause,Map<AbilityKey,Object> params){return game.getAction().moveToLibrary(card,pos,cause,params);}
    private void partition(Player player,int count,boolean surveil,int[] top,String other) throws Exception {
        WebGuiGame gui=guis.get(game.getPlayers().indexOf(player));gui.setDecisionTimeoutMs(8000);
        var sa=ability("DB$ Scry | ScryNum$ "+count,player);
        var future=CompletableFuture.runAsync(()->{if(surveil)player.surveil(count,sa,AbilityKey.newMap());else game.getAction().scry(List.of(player),count,sa);});
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        while(gui.pendingDescriptor()==null&&!future.isDone()&&System.nanoTime()<deadline)Thread.sleep(5);
        assertNotNull(gui.pendingDescriptor());gui.answerDecision(gui.pendingReqId(),top,other);future.get(8,TimeUnit.SECONDS);gui.setDecisionTimeoutMs(1);
    }
    @Test public void librariesAreHiddenFromOwnersAndOpponentsByDefault(){
        deck(a,10);deck(b,10);
        for(WebGuiGame g:guis)for(Player p:game.getPlayers()){
            assertTrue(known(g,p).isEmpty());assertEquals(((Number)row(g,p).get("libraryCount")).intValue(),10);
        }
    }
    @DataProvider public Object[][] placementCases(){List<Object[]> out=new ArrayList<>();for(int owner=0;owner<2;owner++)for(int viewer=0;viewer<2;viewer++)for(int pos:new int[]{0,2,-1})out.add(new Object[]{owner,viewer,pos});return out.toArray(Object[][]::new);}
    @Test(dataProvider="placementCases") public void exactKnownSlotsAreRecipientScoped(int ownerIndex,int viewerIndex,int pos){
        Player owner=game.getPlayers().get(ownerIndex),viewer=game.getPlayers().get(viewerIndex);deck(owner,5);
        Card card=add("Grizzly Bears",owner,ZoneType.Graveyard);put(card,pos,null,AbilityKey.newMap());
        int expected=pos<0?5:pos;
        for(WebGuiGame gui:guis)assertEquals(faces(gui,owner),Map.of(expected,"Grizzly Bears"));
        // A separate private reveal gives no other recipient any new slots.
        Card secret=owner.getCardsIn(ZoneType.Library).get(1);observe(viewer,secret);
        assertEquals(known(guis.get(viewerIndex),owner).size(),2);assertEquals(known(guis.get(1-viewerIndex),owner).size(),1);
        assertTrue(known(guis.get(viewerIndex),owner).stream().allMatch(c->String.valueOf(c.get("fid")).startsWith("library:")));
    }
    @Test public void revealingAnUnpositionedSearchResultDoesNotExposeItsActualSlot(){
        var cards=deck(b,7);a.getController().reveal(new CardCollection(cards.get(4)),ZoneType.Library,b);
        assertTrue(known(ga,b).isEmpty());assertTrue(known(gb,b).isEmpty());
    }
    @Test public void temporarySearchPermissionsExposeNoLibraryOrderAndDoNotPersist(){
        var cards=deck(b,8);var controller=(PlayerControllerHuman)a.getController();controller.tempShowCards(cards);
        assertTrue(cards.get(3).getView().canBeShownTo(a.getView()));assertTrue(known(ga,b).isEmpty());assertTrue(known(gb,b).isEmpty());
        controller.endTempShowCards();assertTrue(known(ga,b).isEmpty());
    }
    @Test public void continuousLookPermissionPersistsAsObservedPositionWhenItEnds(){
        var cards=deck(b,6);long grant=game.getNextTimestamp();cards.get(2).addMayLookAt(grant,List.of(a));
        assertEquals(faces(ga,b),Map.of(2,"Mountain"));assertTrue(known(gb,b).isEmpty());
        cards.get(2).removeMayLookAt(grant);assertEquals(faces(ga,b),Map.of(2,"Mountain"));
        game.fireEvent(new GameEventShuffle(b));assertTrue(known(ga,b).isEmpty());
    }
    @Test public void shuffleInvalidatesEvenWhenPhysicalOrderCoincidentallyMatches(){
        var cards=deck(b,1);observe(a,cards.get(0));game.fireEvent(new GameEventShuffle(b));assertTrue(known(ga,b).isEmpty());
    }
    @Test public void shuffleDoesNotOverrideAnActiveRulesLookPermission(){
        var cards=deck(b,3);cards.get(0).addMayLookAt(game.getNextTimestamp(),List.of(a));game.fireEvent(new GameEventShuffle(b));
        assertEquals(faces(ga,b),Map.of(0,"Forest"));
    }
    @Test public void privateThirdPlayerObservationDoesNotLeakToEitherOtherSeat(){
        create(3);var cards=deck(b,5);observe(a,cards.get(2));assertEquals(faces(ga,b),Map.of(2,"Mountain"));
        assertTrue(known(gb,b).isEmpty());assertTrue(known(guis.get(2),b).isEmpty());
    }
    @Test public void actualScryRetainsOrderedTopBottomAfterTemporaryLookEnds() throws Exception {
        var cards=deck(a,6);partition(a,3,false,new int[]{2,0},"1");
        assertEquals(faces(ga,a),Map.of(0,"Mountain",1,"Forest",5,"Island"));assertTrue(known(gb,a).isEmpty());
        for(Card card:cards)assertFalse(card.getView().mayPlayerLook(a.getView()));
    }
    @Test public void secondPrivateScryPreservesUnaffectedKnownSlotsForBothObservers() throws Exception {
        var cards=deck(b,8);observe(a,cards.get(0),cards.get(5),cards.get(7));observe(b,cards.get(5),cards.get(7));
        partition(b,3,false,new int[]{1},"2,0");
        assertEquals(faces(ga,b),Map.of(3,"Lightning Bolt",5,"Opt"));
        assertEquals(faces(gb,b),Map.of(0,"Island",3,"Lightning Bolt",5,"Opt",6,"Mountain",7,"Forest"));
    }
    @DataProvider public Object[][] singleScryCases(){return new Object[][]{{true},{false}};}
    @Test(dataProvider="singleScryCases") public void publicKnownSingleCardScryHasNoOrderAmbiguity(boolean keep) throws Exception {
        var cards=deck(b,4);observe(a,cards.get(0));partition(b,1,false,keep?new int[]{0}:new int[]{},keep?"":"0");
        assertEquals(faces(ga,b),Map.of(keep?0:3,"Forest"));
    }
    @Test public void surveilRemembersPrivateKeptOrderAndKeepsDistantPublicKnowledge() throws Exception {
        var cards=deck(b,6);observe(a,cards.get(5));partition(b,3,true,new int[]{2,0},"1");
        assertEquals(faces(gb,b),Map.of(0,"Mountain",1,"Forest"));assertEquals(faces(ga,b),Map.of(4,"Lightning Bolt"));
        assertEquals(b.getCardsIn(ZoneType.Graveyard).getFirst().getName(),"Island");
    }
    @Test public void knownDrawShiftsAllPositionsAndCarriesOnlyKnownIdentityToOpponentHand(){
        var cards=deck(b,6);observe(a,cards.get(0),cards.get(2),cards.get(5));b.drawCard();
        assertEquals(faces(ga,b),Map.of(1,"Mountain",4,"Lightning Bolt"));
        String hand=Json.write(row(ga,b).get("hand"));assertTrue(hand.contains("Forest"));assertFalse(hand.contains("Island"));
    }
    @Test public void unknownDrawDoesNotRevealIdentityButStillShiftsDeeperKnowledge(){
        var cards=deck(b,6);observe(a,cards.get(4));b.drawCard();assertEquals(faces(ga,b),Map.of(3,"Plains"));
        assertFalse(Json.write(row(ga,b).get("hand")).contains("Forest"));
    }
    @Test public void bottomDrawKeepsTopKnowledgeAndRemovesOnlyKnownBottom(){
        var cards=deck(b,6);observe(a,cards.get(0),cards.get(5));
        // Execute the same explicit fixed-origin move used by the draw replacement.
        b.addChangedKeywords(List.of("You draw cards from the bottom of your library instead of the top of your library."),List.of(),game.getNextTimestamp(),0);
        b.drawCard();assertEquals(faces(ga,b),Map.of(0,"Forest"));
        assertTrue(Json.write(row(ga,b).get("hand")).contains("Lightning Bolt"));
    }
    @Test public void actualMillShiftsKnownSlotsWithoutExposingRemainingUnknowns(){
        var cards=deck(b,6);observe(a,cards.get(3),cards.get(5));b.mill(2,ZoneType.Graveyard,ability("DB$ Mill | NumCards$ 2",a),AbilityKey.newMap());
        assertEquals(faces(ga,b),Map.of(1,"Swamp",3,"Lightning Bolt"));
    }
    @DataProvider public Object[][] hiddenChoices(){return new Object[][]{{0},{1},{2},{3}};}
    @Test(dataProvider="hiddenChoices") public void privateSelectionMustNotUseServerIdentityToPreserveKnowledge(int chosen){
        var cards=deck(b,6);observe(a,cards.get(0),cards.get(2),cards.get(5));
        var sa=ability("DB$ Dig | DigNum$ 4 | ChangeNum$ 1 | DestinationZone$ Hand | DestinationZone2$ Library | LibraryPosition2$ -1",b);
        game.getAction().moveTo(ZoneType.Hand,cards.get(chosen),sa,AbilityKey.newMap());
        assertTrue(known(ga,b).isEmpty());assertFalse(Json.write(row(ga,b).get("hand")).contains(NAMES[chosen]));
    }
    @Test public void priorWholeHandRevealDoesNotIdentifyASecretCardPutOnTop(){
        deck(b,4);var bolt=add("Lightning Bolt",b,ZoneType.Hand);var bear=add("Grizzly Bears",b,ZoneType.Hand);
        a.getController().reveal(new CardCollection(List.of(bolt,bear)),ZoneType.Hand,b);put(bolt,0,null,AbilityKey.newMap());
        assertTrue(known(ga,b).isEmpty());assertEquals(faces(gb,b),Map.of(0,"Lightning Bolt"));
    }
    @Test public void revealedCandidatePoolDoesNotIdentifyPrivateSelectionIntoHand(){
        var cards=deck(b,5);a.getController().reveal(new CardCollection(cards),ZoneType.Library,b);
        game.getAction().moveTo(ZoneType.Hand,cards.get(2),null,AbilityKey.newMap());
        assertFalse(Json.write(row(ga,b).get("hand")).contains("Mountain"));
    }
    @Test public void publicTargetPutOnChosenBottomIsKnownToBothPlayers() throws Exception {
        deck(b,4);var bear=add("Grizzly Bears",b,ZoneType.Battlefield);
        var sa=ability("DB$ ChangeZone | Origin$ Battlefield | Destination$ Library | LibraryPosition$ -1 | ValidTgts$ Creature",a);sa.getTargets().add(bear);AbilityUtils.resolve(sa);
        assertEquals(faces(ga,b),Map.of(4,"Grizzly Bears"));assertEquals(faces(gb,b),Map.of(4,"Grizzly Bears"));
    }
    @Test public void singleRevealedSearchToTopBecomesPublicOnlyAtExplicitReveal(){
        var cards=deck(b,5);Card target=cards.get(3);
        var params=AbilityKey.newMap();params.put(AbilityKey.LibraryDestinationKnown,true);
        put(target,0,ability("DB$ ChangeZone | Origin$ Library | Destination$ Library",b),params);
        assertTrue(known(ga,b).isEmpty());observe(a,target);assertEquals(faces(ga,b),Map.of(0,"Swamp"));
    }
    @Test public void privateReorderingMultiplePublicCardsMustNotPublishTheirSecretOrder(){
        deck(b,4);Card one=add("Lightning Bolt",b,ZoneType.Graveyard),two=add("Grizzly Bears",b,ZoneType.Graveyard);
        var sa=ability("DB$ ChangeZoneAll | Origin$ Graveyard | Destination$ Library | Reorder$ True",b);
        put(one,0,sa,AbilityKey.newMap());put(two,0,sa,AbilityKey.newMap());assertTrue(known(ga,b).isEmpty());
    }
    @Test public void knownFaceNeverReturnsAfterHiddenOperationAndUnrelatedDraw(){
        var cards=deck(b,6);observe(a,cards.get(3));
        var sa=ability("DB$ Dig | DigNum$ 3 | DestinationZone$ Hand",b);
        game.getAction().moveTo(ZoneType.Hand,cards.get(0),sa,AbilityKey.newMap());assertTrue(known(ga,b).isEmpty());
        b.drawCard();b.drawCard();assertTrue(known(ga,b).isEmpty());assertFalse(Json.write(row(ga,b).get("hand")).contains("Swamp"));
    }
    @Test public void reattachingRetainsMemoryButChangingGameDropsIt(){
        var cards=deck(b,4);observe(a,cards.get(1));ga.setGameView(game.getView());assertEquals(faces(ga,b),Map.of(1,"Island"));
        ga.setGameView(null);ga.setGameView(game.getView());assertTrue(known(ga,b).isEmpty());
    }
    @Test public void staleSlotIsNotRelocatedBySearchingTheHiddenLibrary(){
        var cards=deck(b,4);observe(a,cards.get(1));b.getZone(ZoneType.Library).remove(cards.get(0));
        assertTrue(known(ga,b).isEmpty());
    }
    @Test public void faceDownExileOmitsIdentityImagesAndRulesEvenForOwnerWithoutLookPermission(){
        var secret=add("Lightning Bolt",b,ZoneType.Exile);secret.turnFaceDown(true);
        for(WebGuiGame gui:guis){String json=Json.write(row(gui,b).get("exile"));assertFalse(json.contains("Lightning Bolt"));assertFalse(json.contains("imgen"));assertFalse(json.contains("rulesText"));assertTrue(json.contains("faceDown"));}
        secret.addMayLookAt(game.getNextTimestamp(),List.of(a));assertTrue(Json.write(row(ga,b).get("exile")).contains("Lightning Bolt"));assertFalse(Json.write(row(gb,b).get("exile")).contains("Lightning Bolt"));
    }
    private void resolveAndChoose(SpellAbility sa,WebGuiGame gui) throws Exception {
        gui.setDecisionTimeoutMs(8000);
        var future=CompletableFuture.runAsync(()->AbilityUtils.resolve(sa));
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(12);
        while(!future.isDone()&&System.nanoTime()<deadline){
            var d=gui.pendingDescriptor();
            if(d!=null) {
                int count=((List<?>)d.get("options")).size();
                if("reorder".equals(d.get("type")))gui.answerDecision(gui.pendingReqId(),java.util.stream.IntStream.range(0,count).toArray(),null);
                else {
                    int minimum=d.get("min") instanceof Number n?n.intValue():1;
                    gui.answerDecision(gui.pendingReqId(),java.util.stream.IntStream.range(0,Math.min(count,Math.max(1,minimum))).toArray(),null);
                }
            } else {
                if(gui.isOkEnabled())gui.submitAction("pass",null);
                else {
                    @SuppressWarnings("unchecked") var request=(Map<String,Object>)state(gui).get("interaction");
                    var selected=(List<?>)request.getOrDefault("selectedCardIds",List.of());
                    for(Object id:(List<?>)request.getOrDefault("legalCardIds",List.of()))if(!selected.contains(id)){gui.submitAction("select",String.valueOf(id));break;}
                }
            }
            Thread.sleep(10);
        }
        future.get(2,TimeUnit.SECONDS);gui.setDecisionTimeoutMs(1);
    }
    @Test public void actualAnticipateDoesNotRevealSecretChoiceAndRemembersChooserBottomCards() throws Exception {
        var cards=deck(b,7);observe(a,cards.get(0),cards.get(2));
        var source=game.getAction().moveTo(ZoneType.Stack,add("Anticipate",b,ZoneType.Hand),null,AbilityKey.newMap());var sa=source.getFirstSpellAbility();sa.setActivatingPlayer(b);
        resolveAndChoose(sa,gb);
        assertTrue(known(ga,b).isEmpty());
        assertFalse(Json.write(row(ga,b).get("hand")).contains("known"));
        assertEquals(known(gb,b).size(),2);
        assertTrue(faces(gb,b).keySet().stream().allMatch(pos->pos>=4));
    }
    @Test public void actualRestrictedDigRevealsChosenCardButNotUnchosenFaces() throws Exception {
        deck(b,5);var sa=ability("DB$ Dig | DigNum$ 3 | ChangeNum$ 1 | ChangeValid$ Land | DestinationZone$ Hand | DestinationZone2$ Library | LibraryPosition2$ -1",b);
        resolveAndChoose(sa,gb);
        String hand=Json.write(row(ga,b).get("hand"));assertTrue(hand.contains("known"));assertTrue(hand.contains("Forest"));
        assertTrue(known(ga,b).isEmpty());assertEquals(known(gb,b).size(),2);
    }
    @Test public void actualRearrangeOpponentLibraryExposesOrderOnlyToTheChooser() throws Exception {
        var cards=deck(b,6);observe(b,cards.get(0),cards.get(5));
        var sa=ability("DB$ RearrangeTopOfLibrary | NumCards$ 3 | ValidTgts$ Player",a);sa.getTargets().add(b);
        resolveAndChoose(sa,ga);
        assertEquals(known(ga,b).size(),3);assertEquals(faces(gb,b),Map.of(5,"Lightning Bolt"));
    }
    @Test public void mismatchedFixedOriginMetadataCannotRevealAPrivateReplacementChoice(){
        var cards=deck(b,5);observe(a,cards.get(0),cards.get(2));var params=AbilityKey.newMap();params.put(AbilityKey.LibraryPositionKnown,0);
        game.getAction().moveTo(ZoneType.Hand,cards.get(2),ability("DB$ Dig | DigNum$ 3 | DestinationZone$ Hand",b),params);
        assertTrue(known(ga,b).isEmpty());assertFalse(Json.write(row(ga,b).get("hand")).contains("Mountain"));
    }
    @Test public void hiddenDecisionOptionsContainNeitherCardNamesNorImages() throws Exception {
        var cards=deck(b,3);ga.setDecisionTimeoutMs(8000);
        var future=CompletableFuture.supplyAsync(()->ga.one("Blind choice",List.of(cards.get(0).getView(),cards.get(1).getView())));
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);while(ga.pendingDescriptor()==null&&System.nanoTime()<deadline)Thread.sleep(5);
        String payload=Json.write(ga.pendingDescriptor());assertFalse(payload.contains("Forest"));assertFalse(payload.contains("Island"));assertFalse(payload.contains("imgen"));assertFalse(payload.contains("manaCost"));
        ga.answerDecision(ga.pendingReqId(),new int[]{0},null);assertEquals(future.get(8,TimeUnit.SECONDS).getId(),cards.get(0).getId());
        assertTrue(known(ga,b).isEmpty());
    }
    @Test public void faceDownPermanentPresentationAndBoardExposeOnlyPublicState(){
        var bear=add("Grizzly Bears",b,ZoneType.Battlefield);bear.turnFaceDown(true);
        String board=Json.write(row(ga,b).get("battlefield"));assertFalse(board.contains("Grizzly Bears"));assertFalse(board.contains("imgen"));assertFalse(board.contains("rulesText"));assertTrue(board.contains("power"));
        var history=new WebPresentation(game.getView(),a::getView,()->{});history.receive(new GameEventCardTapped(bear,true));
        String fx=Json.write(history.snapshot());assertFalse(fx.contains("Grizzly Bears"));assertFalse(fx.contains("imgen"));assertTrue(fx.contains("faceDown"));
        String owner=Json.write(row(gb,b).get("battlefield"));assertTrue(owner.contains("Grizzly Bears"));assertTrue(owner.contains("faceDownObject"));
    }
    @Test public void persistentLookRemovedBeforeASecretChoiceDoesNotRemainAnAuthority(){
        var cards=deck(b,5);long grant=game.getNextTimestamp();cards.get(2).addMayLookAt(grant,List.of(a));assertEquals(faces(ga,b),Map.of(2,"Mountain"));
        cards.get(2).removeMayLookAt(grant);
        game.getAction().moveTo(ZoneType.Hand,cards.get(0),ability("DB$ Dig | DigNum$ 3 | DestinationZone$ Hand",b),AbilityKey.newMap());assertTrue(known(ga,b).isEmpty());
    }
    @Test public void subsequentSecretPlacementCannotReuseAPreviousPositionReveal(){
        var cards=deck(b,5);observe(a,cards.get(0));
        var hidden=add("Lightning Bolt",b,ZoneType.Hand);put(hidden,0,null,AbilityKey.newMap());
        assertEquals(faces(ga,b),Map.of(1,"Forest"));assertFalse(Json.write(known(ga,b)).contains("Lightning Bolt"));
    }
    @Test public void privateDigInvalidatesOnlyInspectedSlotsAndShiftsDistantKnownCards() throws Exception {
        var cards=deck(b,8);observe(a,cards.get(0),cards.get(2),cards.get(5),cards.get(7));
        var source=add("Anticipate",b,ZoneType.Hand);var sa=source.getFirstSpellAbility();sa.setActivatingPlayer(b);resolveAndChoose(sa,gb);
        assertEquals(faces(ga,b),Map.of(2,"Lightning Bolt",4,"Opt"));
        assertEquals(known(gb,b).size(),2);
        assertFalse(Json.write(row(ga,b).get("hand")).contains("known"));
    }
    @Test public void privateDigIntoGraveyardKeepsTheUnaffectedLibraryMiddle() throws Exception {
        var cards=deck(b,7);observe(a,cards.get(1),cards.get(5));
        var source=add("Strategic Planning",b,ZoneType.Hand);var sa=source.getFirstSpellAbility();sa.setActivatingPlayer(b);resolveAndChoose(sa,gb);
        assertEquals(faces(ga,b),Map.of(2,"Lightning Bolt"));assertEquals(b.getCardsIn(ZoneType.Graveyard).size(),2);
    }
    @Test public void faceDownExileMovedToLibraryDoesNotRevealUnknownIdentityToItsOwner(){
        deck(b,4);var secret=add("Lightning Bolt",b,ZoneType.Exile);secret.turnFaceDown(true);
        var sa=ability("DB$ ChangeZone | Origin$ Exile | Destination$ Library | LibraryPosition$ 0 | ValidTgts$ Card",a);sa.getTargets().add(secret);AbilityUtils.resolve(sa);
        assertTrue(known(ga,b).isEmpty());assertTrue(known(gb,b).isEmpty());
    }
    @DataProvider public Object[][] exileLookers(){return new Object[][]{{0},{1},{2}};}
    @Test(dataProvider="exileLookers") public void onlyAuthorizedObserverCanRememberAFaceDownExileCardReturnedToLibrary(int viewerIndex){
        create(3);Player viewer=game.getPlayers().get(viewerIndex);
        deck(b,4);var secret=add("Lightning Bolt",b,ZoneType.Exile);secret.turnFaceDown(true);secret.addMayLookAt(game.getNextTimestamp(),List.of(viewer));
        var sa=ability("DB$ ChangeZone | Origin$ Exile | Destination$ Library | LibraryPosition$ 0 | ValidTgts$ Card",a);sa.getTargets().add(secret);AbilityUtils.resolve(sa);
        for(int i=0;i<guis.size();i++)assertEquals(faces(guis.get(i),b),i==viewerIndex?Map.of(0,"Lightning Bolt"):Map.of(),"viewer="+i+", authorized="+viewerIndex);
    }
    @Test public void endingAnExileLookRetainsTheEnginesPermissionForTheSameExiledObject(){
        deck(b,4);var secret=add("Lightning Bolt",b,ZoneType.Exile);secret.turnFaceDown(true);long timestamp=game.getNextTimestamp();secret.addMayLookAt(timestamp,List.of(a));secret.removeMayLookAt(timestamp);
        // The engine retains mayLookFaceDownExile for the remainder of that exile stay.
        assertTrue(secret.mayPlayerLook(a));assertFalse(secret.mayPlayerLook(b));
        var sa=ability("DB$ ChangeZone | Origin$ Exile | Destination$ Library | LibraryPosition$ 0 | ValidTgts$ Card",a);sa.getTargets().add(secret);AbilityUtils.resolve(sa);
        assertEquals(faces(ga,b),Map.of(0,"Lightning Bolt"));assertTrue(known(gb,b).isEmpty());
    }
    @Test public void authorizedExileIdentityFollowsIntoHandWithoutRevealingItToAThirdSeat(){
        create(3);var secret=add("Lightning Bolt",b,ZoneType.Exile);secret.turnFaceDown(true);secret.addMayLookAt(game.getNextTimestamp(),List.of(a));
        var sa=ability("DB$ ChangeZone | Origin$ Exile | Destination$ Hand | ValidTgts$ Card",a);sa.getTargets().add(secret);AbilityUtils.resolve(sa);
        assertTrue(Json.write(row(ga,b).get("hand")).contains("Lightning Bolt"));assertFalse(Json.write(row(guis.get(2),b).get("hand")).contains("Lightning Bolt"));
    }
    @Test public void faceDownLibraryStateCannotReuseOldFaceMemory(){
        var cards=deck(b,3);observe(a,cards.get(0));assertEquals(known(ga,b).size(),1);
        cards.get(0).turnFaceDown(true);assertTrue(known(ga,b).isEmpty());cards.get(0).turnFaceUp(null);assertTrue(known(ga,b).isEmpty());
    }
    @Test public void privatelyOrderedKeptCardsBelongToTheOrderingOwnersKnowledge() throws Exception {
        deck(b,5);
        var sa=ability("DB$ Dig | DigNum$ 3 | ChangeNum$ 2 | DestinationZone$ Library | LibraryPosition$ 0 | DestinationZone2$ Hand | NoReveal$ True | ValidTgts$ Player",a);sa.getTargets().add(b);
        resolveAndChoose(sa,ga);
        assertTrue(known(ga,b).isEmpty(),"Inspecting a candidate pool doesn't reveal the owner's private ordering");
        assertEquals(known(gb,b).size(),2,"The owner actually ordered and saw those two cards");
    }
    @DataProvider public Object[][] randomSeeds(){Object[][] out=new Object[16][];for(int i=0;i<out.length;i++)out[i]=new Object[]{i};return out;}
    @Test(dataProvider="randomSeeds") public void seededOperationSequencesMatchIndependentObserverModel(int seed){
        Random random=new Random(seed);deck(b,8);Map<Integer,String> expected=new TreeMap<>();
        for(int step=0;step<80;step++){
            int size=b.getCardsIn(ZoneType.Library).size(),op=random.nextInt(5);
            if(size<2)op=1;
            if(op==0){int pos=random.nextInt(size);Card c=b.getCardsIn(ZoneType.Library).get(pos);observe(a,c);expected.put(pos,c.getName());}
            else if(op==1){int pos=random.nextInt(size+1);Card c=add(NAMES[random.nextInt(NAMES.length)],b,ZoneType.Graveyard);put(c,pos,null,AbilityKey.newMap());Map<Integer,String> next=new TreeMap<>();expected.forEach((p,n)->next.put(p>=pos?p+1:p,n));expected=next;expected.put(pos,c.getName());}
            else if(op==2){b.drawCard();Map<Integer,String> next=new TreeMap<>();expected.forEach((p,n)->{if(p>0)next.put(p-1,n);});expected=next;}
            else if(op==3){game.fireEvent(new GameEventShuffle(b));expected.clear();}
            else {Card c=b.getCardsIn(ZoneType.Library).get(random.nextInt(size));game.getAction().moveTo(ZoneType.Hand,c,ability("DB$ Dig | DigNum$ 3 | DestinationZone$ Hand",b),AbilityKey.newMap());expected.clear();}
            assertEquals(faces(ga,b),expected,"seed="+seed+", step="+step+", op="+op);
            // Reading another recipient never populates this recipient's memory.
            faces(gb,b);assertEquals(faces(ga,b),expected);
        }
    }
}
