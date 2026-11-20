package forge.web;

import forge.deck.Deck;
import forge.game.*;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.*;
import forge.game.zone.ZoneType;
import forge.model.FModel;
import forge.player.LobbyPlayerHuman;
import org.testng.annotations.*;
import java.util.*;
import static org.testng.Assert.*;

public class WebCardDisplayTest {
    private Game game;
    private Player player;
    @BeforeClass public void loadCards() { MatchBootstrap.ensureInitialized(); }
    @BeforeMethod public void createGame() {
        var seats = List.of(new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("You")),
                new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("Opponent")));
        var rules = new GameRules(GameType.Constructed);
        game = new Game(seats, rules, new Match(rules, seats, "Card display"));
        player = game.getPlayers().get(0);
        game.setAge(GameStage.Play);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, player);
        game.getPhaseHandler().onStackResolved();
    }
    @Test public void serializesLiveCharacteristicsInHandGraveyardAndExile() {
        for (ZoneType zone : List.of(ZoneType.Hand, ZoneType.Graveyard, ZoneType.Exile)) {
            Card goyf = add("Tarmogoyf", zone);
            game.getAction().checkStaticAbilities(false);
            var before = GameViewSerializer.cardRef(goyf.getView());
            Card land = add("Forest", ZoneType.Graveyard);
            Card instant = add("Lightning Bolt", ZoneType.Graveyard);
            game.getAction().checkStaticAbilities(false);
            var after = GameViewSerializer.cardRef(goyf.getView());
            assertEquals(after.get("power"), String.valueOf(goyf.getNetPower()));
            assertEquals(after.get("toughness"), String.valueOf(goyf.getNetToughness()));
            assertNotEquals(after.get("power"), before.get("power"));
            assertEquals(after.get("zone"), zone.name());
            assertTrue(after.get("rulesText").toString().contains("graveyards"));
            assertTrue(after.get("art").toString().contains("/art_crop/"));
            player.getZone(ZoneType.Graveyard).remove(land);
            player.getZone(ZoneType.Graveyard).remove(instant);
            player.getZone(zone).remove(goyf);
        }
    }
    @Test public void exposesVehicleStatsAndSeparateFaceFields() {
        Card vehicle = add("Smuggler's Copter", ZoneType.Hand);
        var ref = GameViewSerializer.cardRef(vehicle.getView());
        assertEquals(ref.get("power"), "3"); assertEquals(ref.get("toughness"), "3");
        assertTrue(ref.get("typeLine").toString().contains("Vehicle"));
        assertFalse(ref.get("manaCost").toString().isEmpty());
        assertEquals(ref.get("manaCost"), ref.get("printedManaCost"));
        var land = GameViewSerializer.cardRef(add("Forest", ZoneType.Hand).getView());
        assertEquals(land.get("power"), ""); assertEquals(land.get("toughness"), "");
    }
    @Test public void showsReductionsAndTaxesWithoutMutatingTheGame() {
        Card spell = add("Divination", ZoneType.Hand);
        var original = player.getController(); var castFrom = spell.getCastFrom();
        String normal = WebCardDisplay.manaCost(spell, player);
        Card reducer = add("Goblin Electromancer", ZoneType.Battlefield);
        String reduced = WebCardDisplay.manaCost(spell, player);
        assertNotEquals(reduced, normal);
        Card tax = add("Thalia, Guardian of Thraben", ZoneType.Battlefield);
        assertEquals(WebCardDisplay.manaCost(spell, player), normal);
        for (int i = 0; i < 5; i++) assertEquals(WebCardDisplay.manaCost(spell, player), normal);
        assertSame(player.getController(), original); assertSame(spell.getCastFrom(), castFrom);
        assertTrue(spell.isInZone(ZoneType.Hand)); assertTrue(game.getStack().isEmpty());
        assertTrue(player.getManaPool().isEmpty()); assertFalse(reducer.isTapped()); assertFalse(tax.isTapped());
        assertEquals(player.getLife(), 20);
    }
    @Test public void retainsChoiceDependentCostsForTheCastingDecision() {
        assertNull(WebCardDisplay.manaCost(add("Fireball", ZoneType.Hand), player));
        assertNull(WebCardDisplay.manaCost(add("Mutagenic Growth", ZoneType.Hand), player));
        assertNull(WebCardDisplay.manaCost(add("Forest", ZoneType.Hand), player));
        assertTrue(player.getManaPool().isEmpty()); assertEquals(player.getLife(), 20);
        assertTrue(game.getStack().isEmpty());
    }
    @Test public void castableHighlightRequiresEnoughManaOfTheRightColorAndAvailableSources() {
        Card bear=add("Grizzly Bears",ZoneType.Hand),forest=add("Forest",ZoneType.Battlefield);
        assertFalse(WebCardDisplay.canCastNow(bear,player),"One green cannot pay 1G");
        Card second=add("Mountain",ZoneType.Battlefield);
        assertTrue(WebCardDisplay.canCastNow(bear,player));
        forest.setTapped(true);assertFalse(WebCardDisplay.canCastNow(bear,player));
        forest.setTapped(false);second.setTapped(true);
        Card elf=add("Llanowar Elves",ZoneType.Battlefield);elf.setSickness(true);
        assertFalse(WebCardDisplay.canCastNow(bear,player));elf.setSickness(false);
        assertTrue(WebCardDisplay.canCastNow(bear,player));
        assertFalse(forest.isTapped());assertFalse(elf.isTapped());assertTrue(bear.isInZone(ZoneType.Hand));
        assertTrue(player.getManaPool().isEmpty());assertTrue(game.getStack().isEmpty());
    }
    @Test public void castableHighlightFollowsCostModifiersAdditionalCostsAndTargets() {
        Card spell=add("Divination",ZoneType.Hand);add("Island",ZoneType.Battlefield);add("Mountain",ZoneType.Battlefield);
        assertFalse(WebCardDisplay.canCastNow(spell,player));
        Card reducer=add("Goblin Electromancer",ZoneType.Battlefield);
        assertTrue(WebCardDisplay.canCastNow(spell,player));
        add("Thalia, Guardian of Thraben",ZoneType.Battlefield);assertFalse(WebCardDisplay.canCastNow(spell,player));
        player.getZone(ZoneType.Hand).remove(spell);
        Card growth=add("Giant Growth",ZoneType.Hand);add("Forest",ZoneType.Battlefield);
        assertTrue(WebCardDisplay.canCastNow(growth,player),"The reducer is a legal creature target");
        player.getZone(ZoneType.Battlefield).remove(reducer);
        Card fling=add("Fling",ZoneType.Hand);
        for(Card c:new ArrayList<>(player.getCardsIn(ZoneType.Battlefield)))if(c.isCreature())player.getZone(ZoneType.Battlefield).remove(c);
        assertFalse(WebCardDisplay.canCastNow(growth,player),"No legal target");
        assertFalse(WebCardDisplay.canCastNow(fling,player),"No creature for the sacrifice cost");
    }
    @Test public void castableHighlightChecksLandTimingAndNeverExposesTheTemporaryController() {
        Card land=add("Forest",ZoneType.Hand);var human=player.getController();
        assertTrue(WebCardDisplay.canCastNow(land,player));
        game.getPhaseHandler().devModeSet(PhaseType.UPKEEP,game.getPlayers().get(1));
        assertFalse(WebCardDisplay.canCastNow(land,player));
        assertSame(player.getController(),human);assertFalse(human.isAI());assertTrue(land.isInZone(ZoneType.Hand));
    }
    @Test public void providesChineseFaceTextWithoutChangingTheEngineLanguage() {
        var card = GameViewSerializer.cardRef(add("Tarmogoyf", ZoneType.Hand).getView());
        assertEquals(card.get("zh"), "塔莫耶夫");
        assertTrue(card.get("typeLineZh").toString().contains("生物"));
        assertTrue(card.get("rulesTextZh").toString().contains("力量"));
        assertTrue(card.get("rulesText").toString().contains("power"));
        var land = GameViewSerializer.cardRef(add("Forest", ZoneType.Hand).getView());
        assertTrue(land.get("rulesTextZh").toString().contains("{G}"));
    }
    @Test public void landFramesUseProducedManaWithoutChangingTheCardsColor() {
        Map<String, List<String>> cases = Map.of("Forest", List.of("G"), "Wastes", List.of("C"),
                "Breeding Pool", List.of("U", "G"), "Raugrin Triome", List.of("W", "U", "R"),
                "City of Brass", List.of("W", "U", "B", "R", "G"));
        cases.forEach((name, expected) -> {
            var ref = GameViewSerializer.cardRef(add(name, ZoneType.Battlefield).getView());
            assertEquals(ref.get("producedManaColors"), expected, name);
            assertEquals(ref.get("colors"), List.of(), name + " is still colorless in the rules");
        });
    }
    @Test public void previewControllerIsThreadLocalNestedAndRestoredAfterFailure() throws Exception {
        var original = player.getController();
        var temporary = new forge.ai.PlayerControllerAi(game, player, player.getOriginalLobbyPlayer());
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread worker = new Thread(() -> {
            try {
                player.runWithControllerForCurrentThread(() -> {
                    assertSame(player.getController(), temporary);
                    entered.countDown();
                    try { assertTrue(release.await(5, java.util.concurrent.TimeUnit.SECONDS)); }
                    catch (InterruptedException e) { throw new RuntimeException(e); }
                    player.runWithControllerForCurrentThread(() -> assertSame(player.getController(), original), original);
                    assertSame(player.getController(), temporary);
                }, temporary);
                assertSame(player.getController(), original);
            } catch (Throwable e) { failure.set(e); entered.countDown(); }
        });
        worker.start();
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertSame(player.getController(), original, "The game thread must never see the preview AI");
            assertFalse(player.isControlled());
        } finally { release.countDown(); worker.join(5000); }
        assertFalse(worker.isAlive());
        if (failure.get() != null) throw new AssertionError(failure.get());
        assertThrows(IllegalStateException.class, () -> player.runWithControllerForCurrentThread(
                () -> { throw new IllegalStateException("test"); }, temporary));
        assertSame(player.getController(), original);
    }
    private Card add(String name, ZoneType zone) {
        Card card = Card.fromPaperCard(FModel.getMagicDb().getCommonCards().getCard(name), player);
        card.setGameTimestamp(game.getNextTimestamp()); player.getZone(zone).add(card); return card;
    }
}
