package forge.web;

import forge.deck.Deck;
import forge.game.*;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.*;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.input.InputPassPriority;
import forge.gamemodes.match.input.InputPayManaOfCostPayment;
import forge.game.mana.ManaCostBeingPaid;
import forge.model.FModel;
import forge.player.LobbyPlayerHuman;
import forge.player.PlayerControllerHuman;
import forge.trackable.TrackableCollection;
import org.testng.annotations.*;

import javax.swing.SwingUtilities;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import static org.testng.Assert.*;

/** Regression for live cost scans racing the game's Tracker.unfreeze(). */
public class WebRefreshConcurrencyTest {
    private Game game;
    private Player player;
    private PlayerControllerHuman controller;
    private WebGuiGame gui;
    private ProbeCard probe;

    @BeforeClass public void loadCards() { MatchBootstrap.ensureInitialized(); }
    @BeforeMethod public void setup() {
        var seats=List.of(new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("You")),
                new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("Opponent")));
        var rules=new GameRules(GameType.Constructed);
        game=new Game(seats,rules,new Match(rules,seats,"Refresh concurrency"));
        player=game.getPlayers().get(0);controller=(PlayerControllerHuman)player.getController();
        game.setAge(GameStage.Play);game.getPhaseHandler().devModeSet(PhaseType.MAIN1,player);
        game.getPhaseHandler().onStackResolved();
        gui=new WebGuiGame();gui.setGameView(game.getView());controller.setGui(gui);gui.setGameController(player.getView(),controller);
        var views=new TrackableCollection<PlayerView>();views.add(player.getView());gui.openView(views);
        probe=new ProbeCard(game);probe.setOwner(player);probe.setName("Refresh probe");player.getZone(ZoneType.Hand).add(probe);
    }
    @AfterMethod public void close() { gui.answerPendingDefault();gui.stop(); }

    @Test public void noLiveCardScansWhileTheGameIsRunningOrTrackerIsFrozen() throws Exception {
        drain();probe.scans.clear();
        game.getTracker().freeze();probe.setTapped(true);
        var delayed=game.getTracker().getDelayedPropsFor(probe.getView());
        try {
            for(int i=0;i<50;i++)gui.setInteractionPolicy(Map.of("autoPay",i%2==0?"manual":"automatic"));
            drain();
            assertTrue(probe.scans.isEmpty(),"No cost or ability prediction outside a ready input");
            assertTrue(game.getTracker().isFrozen());
            assertEquals(game.getTracker().getDelayedPropsFor(probe.getView()),delayed);
        } finally { game.getTracker().unfreeze(); }
    }

    @Test public void presentedInputScansShareTheCommandWorkerAndCannotOverlapIt() throws Exception {
        var input=new InputPassPriority(controller);controller.getInputQueue().setInput(input);
        await(()->Boolean.TRUE.equals(descriptor().get("ready")));drain();
        assertFalse(probe.scans.isEmpty());
        assertTrue(probe.scans.stream().allMatch("web-input"::equals),"EDT must not inspect live card costs");
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        gui.executeInput(()->{entered.countDown();try{release.await(5,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}});
        assertTrue(entered.await(5,TimeUnit.SECONDS));int scans=probe.scans.size();
        try {
            gui.setInteractionPolicy(Map.of("autoPay","manual"));
            SwingUtilities.invokeAndWait(()->{});
            assertEquals(probe.scans.size(),scans,"A queued refresh must wait until the in-flight input returns");
        } finally { release.countDown(); }
        drain();assertTrue(probe.scans.size()>scans);
        input.stop();drain();probe.scans.clear();
        gui.setInteractionPolicy(Map.of("autoPay","automatic"));drain();
        assertTrue(probe.scans.isEmpty(),"The retired input must not scan cards while the next step runs");
    }

    @Test public void modalDecisionPublishesAndAcceptsAnAnswerWhileTheInputWorkerIsParked() throws Exception {
        // A prequeued ordinary refresh must not suppress the modal's publication.
        var answer=new CompletableFuture<Boolean>();
        gui.executeInput(()->{gui.setInteractionPolicy(Map.of("autoPay","manual"));
            answer.complete(gui.confirm(null,"Continue?",true,List.of("Yes","No")));});
        await(()->"decision".equals(descriptor().get("kind")));
        Map<String,Object> d=descriptor();
        gui.submitCommand(Map.of("id","decide","commandId","modal-answer","requestId",d.get("requestId"),
                "stateVersion",d.get("version"),"reqId",gui.pendingReqId(),"picks",List.of(0)));
        assertTrue(answer.get(5,TimeUnit.SECONDS));drain();
        assertFalse(gui.hasPendingDecision());assertTrue(probe.scans.isEmpty());
    }

    @Test public void paymentRefreshNeverScansLiveSpellsWhileAutoPaymentCanRun() throws Exception {
        gui.setInteractionPolicy(Map.of("autoPay","manual"));drain();probe.scans.clear();
        Card ranger=Card.fromPaperCard(FModel.getMagicDb().getCommonCards().getCard("Quirion Ranger"),player);
        player.getZone(ZoneType.Hand).add(ranger);
        SpellAbility spell=ranger.getFirstSpellAbility();spell.setActivatingPlayer(player);
        var payment=new InputPayManaOfCostPayment(controller,
                new ManaCostBeingPaid(spell.getPayCosts().getTotalMana()),spell,player,null,false);
        controller.getInputQueue().setInput(payment);
        await(()->"payMana".equals(descriptor().get("kind"))&&Boolean.TRUE.equals(descriptor().get("ready")));
        drain();
        try {
            for(int i=0;i<20;i++)gui.setInteractionPolicy(Map.of("autoPay","manual"));
            drain();
            assertTrue(probe.scans.isEmpty(),"Payment callbacks can run on a game worker: UI refresh must not inspect live costs");
            assertTrue(((Map<?,?>)descriptor().get("cardDisplay")).isEmpty());
            assertTrue(ranger.isInZone(ZoneType.Hand));assertTrue(game.getStack().isEmpty());
        } finally { payment.stop(); }
    }

    @Test public void activeManaWorkCannotPublishAnotherReadyPaymentOrScanLegalActions() throws Exception {
        gui.setInteractionPolicy(Map.of("autoPay","manual"));drain();
        Card ranger=Card.fromPaperCard(FModel.getMagicDb().getCommonCards().getCard("Quirion Ranger"),player);
        player.getZone(ZoneType.Hand).add(ranger);
        SpellAbility spell=ranger.getFirstSpellAbility();spell.setActivatingPlayer(player);
        var scans=new java.util.concurrent.atomic.AtomicInteger();
        var payment=new InputPayManaOfCostPayment(controller,
                new ManaCostBeingPaid(spell.getPayCosts().getTotalMana()),spell,player,null,false) {
            @Override public boolean isActivatingManaAbility() { return true; }
            @Override public String getActivateAction(Card card) { scans.incrementAndGet();return null; }
        };
        controller.getInputQueue().setInput(payment);
        await(()->"payMana".equals(descriptor().get("kind")));drain();
        try {
            Map<String,Object> request=descriptor();
            assertEquals(request.get("ready"),false);assertEquals(request.get("canConfirm"),false);
            assertEquals(request.get("canCancel"),false);assertEquals(scans.get(),0);
            assertTrue(((List<?>)request.get("legalCardIds")).isEmpty());
        } finally { payment.stop(); }
    }

    @Test public void slowStateWriterCoalescesBurstsAndKeepsTheLatestSnapshot() throws Exception {
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        var writes=new java.util.concurrent.atomic.AtomicInteger();
        var latest=new java.util.concurrent.atomic.AtomicReference<String>();
        gui.setSink(json->{
            latest.set(json);
            if(writes.incrementAndGet()==1){entered.countDown();try{release.await(5,TimeUnit.SECONDS);}
                catch(InterruptedException e){Thread.currentThread().interrupt();}}
        });
        assertTrue(entered.await(5,TimeUnit.SECONDS));
        try { for(int i=0;i<10000;i++)gui.pushInteractionState(); }
        finally { release.countDown(); }
        await(()->writes.get()>=2);
        // The following event is a FIFO barrier on the same writer.
        var done=new CountDownLatch(1);
        gui.setSink(json->{latest.set(json);writes.incrementAndGet();if(json.contains("push-barrier"))done.countDown();});
        gui.sendInteractionEvent(Map.of("status","push-barrier"));
        assertTrue(done.await(5,TimeUnit.SECONDS));
        assertTrue(writes.get()<=4,"A 10,000-update burst must not enqueue 10,000 snapshots");
    }

    @SuppressWarnings("unchecked") private Map<String,Object> descriptor() {
        return (Map<String,Object>)((Map<?,?>)Json.parse(gui.buildJson())).get("interaction");
    }
    private void drain() throws Exception {
        SwingUtilities.invokeAndWait(()->{});var drained=new CountDownLatch(1);gui.executeInput(drained::countDown);
        assertTrue(drained.await(5,TimeUnit.SECONDS));
    }
    private static void await(BooleanSupplier ready) throws Exception {
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while(!ready.getAsBoolean()&&System.nanoTime()<until)Thread.sleep(5);
        assertTrue(ready.getAsBoolean(),"Interaction was not published");
    }
    private static final class ProbeCard extends Card {
        final List<String> scans=new CopyOnWriteArrayList<>();
        ProbeCard(Game game){super(game.nextCardId(),FModel.getMagicDb().getCommonCards().getCard("Grizzly Bears"),game);}
        @Override public List<SpellAbility> getAllPossibleAbilities(Player player,boolean removeUnplayable){
            scans.add(Thread.currentThread().getName());return List.of();
        }
    }
}
