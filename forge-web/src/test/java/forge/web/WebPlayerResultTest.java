package forge.web;

import forge.deck.Deck;
import forge.game.*;
import forge.game.ability.*;
import forge.game.ability.effects.FlipCoinEffect;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.cost.CostRevealChosen;
import forge.game.phase.PhaseType;
import forge.game.player.*;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.input.InputBlock;
import forge.gamemodes.match.input.InputSyncronizedBase;
import forge.model.FModel;
import forge.player.*;
import forge.trackable.TrackableCollection;
import org.testng.annotations.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import static org.testng.Assert.*;

/** Resolves real effects through two human web clients and inspects recipient events. */
public class WebPlayerResultTest {
    private Game game;
    private Player a, b;
    private final List<WebGuiGame> guis = new ArrayList<>();
    private final List<List<Map<?,?>>> frames = new ArrayList<>();
    @BeforeClass public void initialize() { MatchBootstrap.ensureInitialized(); }
    @BeforeMethod public void setup() {
        var seats = List.of(new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("小火花")),
                new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("对面昵称")));
        var rules = new GameRules(GameType.Constructed);
        game = new Game(seats, rules, new Match(rules, seats, "Result bubbles"));
        a = game.getPlayers().get(0); b = game.getPlayers().get(1);
        game.setAge(GameStage.Play); game.getPhaseHandler().devModeSet(PhaseType.MAIN1, a);
        game.getPhaseHandler().onStackResolved();
        for (Player player : game.getPlayers()) {
            var gui = new WebGuiGame(); gui.setGameView(game.getView());
            var human = (PlayerControllerHuman)player.getController(); human.setGui(gui);
            gui.setGameController(player.getView(), human);
            var views = new TrackableCollection<PlayerView>(); views.add(player.getView()); gui.openView(views);
            List<Map<?,?>> messages = new CopyOnWriteArrayList<>();
            gui.setSink(json -> messages.add((Map<?,?>)Json.parse(json)));
            guis.add(gui); frames.add(messages);
        }
    }
    @AfterMethod public void close() {
        for (Player p : game.getPlayers()) {
            var input = ((PlayerControllerHuman)p.getController()).getInputQueue().getInput();
            if (input instanceof InputSyncronizedBase blocking) blocking.stop();
        }
        guis.forEach(g -> { g.answerPendingDefault(); g.stop(); }); guis.clear(); frames.clear();
    }
    private Card add(String name, Player owner, ZoneType zone) {
        var card = Card.fromPaperCard(FModel.getMagicDb().getCommonCards().getCard(name), owner);
        card.setGameTimestamp(game.getNextTimestamp()); owner.getZone(zone).add(card); return card;
    }
    private SpellAbility ability(String script, Player player) {
        var sa = AbilityFactory.getAbility(script, add("Opt", player, ZoneType.Hand)); sa.setActivatingPlayer(player); return sa;
    }
    private void waitFor(BooleanSupplier done) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!done.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
        assertTrue(done.getAsBoolean(), "Expected request/event did not arrive");
    }
    private List<Map<?,?>> events(int seat, String status) {
        return frames.get(seat).stream().filter(m -> status.equals(m.get("status"))).toList();
    }
    private List<Map<?,?>> results(int seat) { return events(seat, "playerResult"); }
    private void flush() throws Exception {
        String id = UUID.randomUUID().toString();
        for (var gui : guis) gui.sendInteractionEvent(Map.of("status", "testBarrier", "id", id));
        waitFor(() -> frames.stream().allMatch(f -> f.stream().anyMatch(m -> id.equals(m.get("id")))));
    }
    private void answer(int seat, int[] picks, String value) throws Exception {
        var gui = guis.get(seat); waitFor(() -> gui.pendingDescriptor() != null);
        gui.answerDecision(gui.pendingReqId(), picks, value);
    }
    @SuppressWarnings("unchecked") private Map<String,Object> request(int seat) {
        return (Map<String,Object>)((Map<?,?>)Json.parse(guis.get(seat).buildJson())).get("interaction");
    }
    private Map<?,?> command(int seat, String action) throws Exception {
        String id = UUID.randomUUID().toString(); var req = request(seat);
        guis.get(seat).submitCommand(Map.of("id", action, "commandId", id, "requestId", req.get("requestId"), "stateVersion", req.get("version")));
        waitFor(() -> events(seat, "commandAck").stream().anyMatch(m -> id.equals(m.get("commandId"))));
        return events(seat, "commandAck").stream().filter(m -> id.equals(m.get("commandId"))).findFirst().orElseThrow();
    }
    @Test public void resultsReachActorAndOpponentWithoutInterruptingPendingChoice() throws Exception {
        var pending = CompletableFuture.supplyAsync(() -> a.getController().chooseNumber(null, "number", 1, 9));
        waitFor(() -> guis.get(0).pendingDescriptor() != null); long id = guis.get(0).pendingReqId();
        game.getAction().notifyOfResult(null, b, "old text", b, b, "dice", "6"); flush();
        for (int seat = 0; seat < 2; seat++) {
            assertEquals(results(seat).size(), 1); assertEquals(results(seat).get(0).get("player"), "p2");
            assertEquals(results(seat).get(0).get("value"), "6"); assertTrue(events(seat, "information").isEmpty());
        }
        assertEquals(guis.get(0).pendingReqId(), id); assertFalse(pending.isDone());
        guis.get(0).answerDecision(id, new int[]{}, "4"); assertEquals(pending.get(8, TimeUnit.SECONDS).intValue(), 4);
    }
    @DataProvider public Object[][] publicEffects() {
        return new Object[][] {
                {"DB$ RollDice | Defined$ You | Amount$ 1 | Sides$ 6", "dice"},
                {"DB$ RollDice | Defined$ You | Amount$ 2 | Sides$ 6 | ChosenSVar$ Chosen", "diceChoice"},
                {"DB$ ChooseColor | Defined$ You | Choices$ Blue", "color"},
                {"DB$ ChooseType | Defined$ You | Type$ Creature | ValidTypes$ Human", "type"},
                {"DB$ ChooseEvenOdd | Defined$ You | Notify$ True", "evenOdd"},
                {"DB$ ChooseNumber | Defined$ You | Notify$ True | Min$ 3 | Max$ 3", "number"},
                {"DB$ ChooseNumber | Defined$ You | Random$ True | Min$ 7 | Max$ 7", "random"},
                {"DB$ Protection | Gains$ Choice | Choices$ AnyColor | Defined$ Self", "color"},
                {"DB$ ProtectionAll | Gains$ Choice | Choices$ AnyColor | ValidCards$ Permanent.YouCtrl", "color"}
        };
    }
    @Test(dataProvider="publicEffects") public void publicEffectResultsUseTheActorAndNeverOpenAnInformationDialog(String script, String expectedKind) throws Exception {
        var sa = ability(script, b);
        var future = CompletableFuture.runAsync(() -> AbilityUtils.resolve(sa));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!future.isDone() && System.nanoTime() < deadline) {
            var gui = guis.get(1);
            if (gui.pendingDescriptor() != null) {
                if ("input".equals(gui.pendingDescriptor().get("type"))) gui.answerDecision(gui.pendingReqId(), new int[]{}, "3");
                else gui.answerDecision(gui.pendingReqId(), new int[]{0}, null);
            } else if ("confirm".equals(request(1).get("kind")) && Boolean.TRUE.equals(request(1).get("ready"))) {
                assertEquals(command(1, "pass").get("outcome"), "accepted");
            }
            Thread.sleep(5);
        }
        future.get(1, TimeUnit.SECONDS); flush();
        for (int seat = 0; seat < 2; seat++) {
            assertTrue(results(seat).stream().anyMatch(r -> expectedKind.equals(r.get("kind"))), script);
            assertTrue(results(seat).stream().allMatch(r -> "p2".equals(r.get("player"))), script);
            assertTrue(events(seat, "information").isEmpty(), script);
        }
    }
    @Test public void publicModeChoiceUsesOnlyTheOptionTextForBothPlayers() throws Exception {
        var card = add("Monastery Siege", b, ZoneType.Battlefield);
        var sa = AbilityFactory.getAbility(card.getSVar("SiegeChoice"), card); sa.setActivatingPlayer(b);
        var future = CompletableFuture.runAsync(() -> AbilityUtils.resolve(sa));
        answer(1, new int[]{1}, null); future.get(8, TimeUnit.SECONDS); flush();
        for (int seat = 0; seat < 2; seat++) {
            assertEquals(results(seat).get(0).get("value"), "Dragons"); assertEquals(results(seat).get(0).get("player"), "p2");
            assertTrue(events(seat, "information").isEmpty());
        }
    }
    @Test public void publicVotesAreAnnouncedBeforeTheNextPlayerVotes() throws Exception {
        var card = add("Elrond of the White Council", a, ZoneType.Battlefield);
        var sa = AbilityFactory.getAbility("DB$ Vote | Defined$ Player | Choices$ Fellowship,AidPlus", card); sa.setActivatingPlayer(a);
        var future = CompletableFuture.runAsync(() -> AbilityUtils.resolve(sa));
        answer(0, new int[]{1}, null); waitFor(() -> guis.get(1).pendingDescriptor() != null); flush();
        assertEquals(results(0).size(), 1); assertEquals(results(1).size(), 1);
        assertEquals(results(0).get(0).get("value"), "Aid");
        answer(1, new int[]{1}, null); future.get(8, TimeUnit.SECONDS); flush(); assertEquals(results(0).size(), 2);
    }
    @Test public void coinResultIsActualSideEvenWhenCallerGuessesTails() throws Exception {
        var sa = ability("DB$ FlipCoin", a);
        var future = CompletableFuture.supplyAsync(() -> FlipCoinEffect.flipCoins(a, sa, 1));
        waitFor(() -> "confirm".equals(request(0).get("kind")) && Boolean.TRUE.equals(request(0).get("ready")));
        assertEquals(command(0, "cancel").get("outcome"), "accepted"); // Tails.
        int wins = future.get(8, TimeUnit.SECONDS); flush();
        assertEquals(results(0).get(0).get("kind"), "coin");
        assertEquals(results(0).get(0).get("value"), wins == 1 ? "Tails" : "Heads");
        assertEquals(results(1).get(0).get("value"), results(0).get(0).get("value"));
    }
    @Test public void secretNumbersArePublishedOnlyAfterEveryPlayerAnswers() throws Exception {
        var sa = ability("DB$ ChooseNumber | Defined$ Player | Min$ 1 | Max$ 9 | Secretly$ True | Notify$ True", a);
        var future = CompletableFuture.runAsync(() -> AbilityUtils.resolve(sa));
        answer(0, new int[]{}, "3"); waitFor(() -> guis.get(1).pendingDescriptor() != null); flush();
        assertTrue(results(0).isEmpty()); assertTrue(results(1).isEmpty());
        answer(1, new int[]{}, "8"); future.get(8, TimeUnit.SECONDS); flush();
        for (int seat = 0; seat < 2; seat++) {
            var actual = new HashMap<Object,Object>();
            for (var result : results(seat)) { assertEquals(result.get("kind"), "secretNumber"); actual.put(result.get("player"), result.get("value")); }
            assertEquals(actual, Map.of("p1", "3", "p2", "8"));
            assertTrue(events(seat, "information").isEmpty());
        }
    }
    @Test public void keepSecretNumberDoesNotEmitPublicResults() throws Exception {
        var sa = ability("DB$ ChooseNumber | Defined$ You | Min$ 3 | Max$ 3 | Secretly$ True | KeepSecret$ True | Notify$ True", a);
        AbilityUtils.resolve(sa); flush(); assertTrue(results(0).isEmpty()); assertTrue(results(1).isEmpty());
    }
    @Test public void secretGenericChoiceRevealsPlainOptionTextAtTheEnd() throws Exception {
        var card = add("Prisoner's Dilemma", a, ZoneType.Hand);
        var sa = AbilityFactory.getAbility("DB$ GenericChoice | Defined$ Player | Secretly$ True | Choices$ Silence,Snitch", card);
        sa.setActivatingPlayer(a); var future = CompletableFuture.runAsync(() -> AbilityUtils.resolve(sa));
        answer(0, new int[]{0}, null); waitFor(() -> guis.get(1).pendingDescriptor() != null); flush();
        assertTrue(results(0).isEmpty()); assertTrue(results(1).isEmpty());
        answer(1, new int[]{1}, null); future.get(8, TimeUnit.SECONDS); flush();
        assertEquals(results(0).stream().map(r -> r.get("value")).toList(), List.of("Silence", "Snitch"));
        assertEquals(results(0).stream().map(r -> r.get("player")).toList(), List.of("p1", "p2"));
    }
    @Test public void secretVotesWaitAndRevealOnlyTheSelectedOptions() throws Exception {
        var card = add("Elrond of the White Council", a, ZoneType.Battlefield);
        var sa = AbilityFactory.getAbility(card.getSVar("TrigVote"), card); sa.setActivatingPlayer(a);
        var future = CompletableFuture.runAsync(() -> AbilityUtils.resolve(sa));
        answer(0, new int[]{1}, null); waitFor(() -> guis.get(1).pendingDescriptor() != null); flush();
        assertTrue(results(0).isEmpty()); assertTrue(results(1).isEmpty());
        answer(1, new int[]{1}, null); future.get(8, TimeUnit.SECONDS); flush();
        assertEquals(results(0).size(), 2); assertEquals(results(1).size(), 2);
        assertEquals(results(0).stream().map(r -> r.get("player")).toList(), List.of("p1", "p2"));
        assertTrue(results(0).stream().allMatch(r -> "vote".equals(r.get("kind")) && "Aid".equals(r.get("value"))));
    }
    @Test public void nicknameAndChosenTypeRevealUseTheRevealingPlayersPortrait() throws Exception {
        var host = add("Emissary of Grudges", a, ZoneType.Battlefield);
        host.setSecretChosenPlayer(b); var sa = host.getFirstSpellAbility(); sa.setActivatingPlayer(a);
        new CostRevealChosen("Player", "player").payAsDecided(a, null, sa, false); flush();
        assertEquals(results(0).get(0).get("value"), "对面昵称"); assertEquals(results(0).get(0).get("player"), "p1");
        assertEquals(results(1).get(0).get("kind"), "revealChoice");
        var choose = ability("DB$ ChoosePlayer | Defined$ You | Choices$ Opponent", a); AbilityUtils.resolve(choose); flush();
        assertEquals(results(0).get(1).get("kind"), "player"); assertEquals(results(0).get(1).get("value"), "对面昵称");
    }
    @Test public void optionalWholeHandDiscardReportsBothDecisionsAndExecutesOnlyWhenAccepted() throws Exception {
        Card first = add("Forest", a, ZoneType.Hand), second = add("Island", b, ZoneType.Hand);
        var sa = ability("DB$ Discard | Defined$ Player | Mode$ Hand | Optional$ True", a);
        var future = CompletableFuture.runAsync(() -> AbilityUtils.resolve(sa));
        waitFor(() -> "confirm".equals(request(0).get("kind")) && Boolean.TRUE.equals(request(0).get("ready")));
        assertEquals(command(0, "pass").get("outcome"), "accepted");
        waitFor(() -> "confirm".equals(request(1).get("kind")) && Boolean.TRUE.equals(request(1).get("ready")));
        assertEquals(command(1, "cancel").get("outcome"), "accepted"); future.get(8, TimeUnit.SECONDS); flush();
        assertEquals(results(0).stream().map(r -> r.get("value")).toList(), List.of("true", "false"));
        assertEquals(first.getZone().getZoneType(), ZoneType.Graveyard); assertEquals(second.getZone().getZoneType(), ZoneType.Hand);
        assertTrue(events(0, "information").isEmpty()); assertTrue(events(1, "information").isEmpty());
    }
    @Test public void pileSelectionHasNoExtraWebNotice() throws Exception {
        Card first = add("Forest", a, ZoneType.Battlefield), second = add("Island", a, ZoneType.Battlefield);
        var sa = ability("DB$ TwoPiles | Defined$ You | Zone$ Battlefield | ValidCards$ Land | Separator$ Opponent", a);
        var future = CompletableFuture.runAsync(() -> AbilityUtils.resolve(sa));
        answer(1, new int[]{}, "0,1"); answer(0, new int[]{0}, null); future.get(8, TimeUnit.SECONDS); flush();
        assertTrue(results(0).isEmpty()); assertTrue(results(1).isEmpty());
        assertTrue(events(0, "information").isEmpty()); assertTrue(events(1, "information").isEmpty());
        assertEquals(first.getZone().getZoneType(), ZoneType.Battlefield); assertEquals(second.getZone().getZoneType(), ZoneType.Battlefield);
    }
    @Test public void menaceDisablesConfirmationUntilTheWholeBlockAssignmentIsLegal() throws Exception {
        Card attacker = add("Ruin Grinder", b, ZoneType.Battlefield);
        Card first = add("Grizzly Bears", a, ZoneType.Battlefield), second = add("Grizzly Bears", a, ZoneType.Battlefield);
        var combat = new Combat(b); combat.addAttacker(attacker, a);
        var input = new InputBlock((PlayerControllerHuman)a.getController(), a, combat);
        var future = CompletableFuture.runAsync(input::showAndWait);
        waitFor(() -> "block".equals(request(0).get("kind")) && Boolean.TRUE.equals(request(0).get("ready")));
        input.onCardSelected(first, null, null); waitFor(() -> !guis.get(0).isOkEnabled() && !Boolean.TRUE.equals(request(0).get("canConfirm")));
        assertFalse(Boolean.TRUE.equals(request(0).get("canConfirm")));
        assertEquals(command(0, "pass").get("outcome"), "rejected"); assertFalse(future.isDone());
        input.onCardSelected(second, null, null); waitFor(() -> guis.get(0).isOkEnabled());
        assertEquals(command(0, "pass").get("outcome"), "accepted"); future.get(8, TimeUnit.SECONDS); flush();
        assertTrue(events(0, "information").isEmpty());
    }
}
