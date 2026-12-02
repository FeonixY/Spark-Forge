package forge.web;

import forge.card.ColorSet;
import forge.card.MagicColor;
import forge.card.mana.ManaAtom;
import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameStage;
import forge.game.GameType;
import forge.game.Match;
import forge.game.ability.AbilityFactory;
import forge.game.ability.AbilityKey;
import forge.game.ability.AbilityUtils;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.mana.Mana;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.game.player.RegisteredPlayer;
import forge.game.replacement.ReplacementHandler;
import forge.game.spellability.SpellAbility;
import forge.game.trigger.WrappedAbility;
import forge.game.zone.ZoneType;
import forge.model.FModel;
import forge.player.LobbyPlayerHuman;
import forge.player.PlayerControllerHuman;
import forge.trackable.TrackableCollection;
import org.testng.annotations.*;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.testng.Assert.*;

/** Production semantics and anchor identities through the real human/web bridge. */
public class WebManaProductionTest {
    private Game game;
    private Player player;
    private PlayerControllerHuman controller;
    private WebGuiGame gui;
    private WebGuiGame opponentGui;

    @BeforeClass public void initialize() { MatchBootstrap.ensureInitialized(); }

    @BeforeMethod public void setup() {
        var seats = List.of(new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("You")),
                new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("Opponent")));
        var rules = new GameRules(GameType.Constructed);
        game = new Game(seats, rules, new Match(rules, seats, "Mana production"));
        player = game.getPlayers().get(0);
        game.setAge(GameStage.Play);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, player);
        game.getPhaseHandler().onStackResolved();
        controller = (PlayerControllerHuman)player.getController();
        gui = new WebGuiGame();
        gui.setGameView(game.getView());
        controller.setGui(gui);
        gui.setGameController(player.getView(), controller);
        var views = new TrackableCollection<PlayerView>();
        views.add(player.getView());
        gui.openView(views);
        opponentGui = new WebGuiGame();
        opponentGui.setGameView(game.getView());
        var opponent = game.getPlayers().get(1);
        var opponentController = (PlayerControllerHuman)opponent.getController();
        opponentController.setGui(opponentGui);
        opponentGui.setGameController(opponent.getView(), opponentController);
        var opponentViews = new TrackableCollection<PlayerView>();
        opponentViews.add(opponent.getView());
        opponentGui.openView(opponentViews);
    }

    @AfterMethod public void close() { gui.answerPendingDefault(); gui.stop(); opponentGui.answerPendingDefault(); opponentGui.stop(); }

    private Card add(String name, ZoneType zone) {
        Card card = Card.fromPaperCard(FModel.getMagicDb().getCommonCards().getCard(name), player);
        card.setGameTimestamp(game.getNextTimestamp());
        if (zone == ZoneType.Stack) game.getStackZone().add(card);
        else player.getZone(zone).add(card);
        return card;
    }

    private SpellAbility ability(Card card, ApiType api) {
        var sa = card.getSpellAbilities().stream().filter(a -> a.getApi() == api).findFirst().orElseThrow();
        sa.setActivatingPlayer(player);
        return sa;
    }

    private Map<String,Object> await(CompletableFuture<?> work, long previous) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while ((gui.pendingDescriptor() == null || gui.pendingReqId() == previous) && System.nanoTime() < deadline) {
            if (work.isDone()) work.get(1, TimeUnit.SECONDS);
            Thread.sleep(5);
        }
        assertNotNull(gui.pendingDescriptor(), "No mana decision");
        assertNotEquals(gui.pendingReqId(), previous);
        return gui.pendingDescriptor();
    }

    private void pick(String symbol) {
        var options = (List<?>)gui.pendingDescriptor().get("options");
        for (Object item : options) {
            var option = (Map<?,?>)item;
            if (symbol.equals(option.get("symbol"))) {
                gui.answerDecision(gui.pendingReqId(), new int[]{((Number)option.get("idx")).intValue()}, null);
                return;
            }
        }
        fail("Missing legal symbol " + symbol);
    }

    private Map<?,?> production(Map<String,Object> d, Card source) {
        assertEquals(d.get("browser"), "manaProduction");
        assertEquals(((Map<?,?>)d.get("sourceCard")).get("fid"), String.valueOf(source.getId()));
        var details = (Map<?,?>)d.get("details");
        assertEquals(details.get("manaProduction"), true);
        assertFalse(details.containsKey("manaCanCancel"));
        assertEquals(d.get("min"), 1);
        assertEquals(d.get("max"), 1);
        var options = (List<?>)d.get("options");
        for (int i = 0; i < options.size(); i++) {
            var option = (Map<?,?>)options.get(i);
            assertEquals(option.get("idx"), i);
            assertTrue(List.of("W", "U", "B", "R", "G", "C").contains(option.get("symbol")));
        }
        return details;
    }

    @Test public void anyColorManaReportsTheWholeFixedOutputAndRejectsCancellation() throws Exception {
        Card source = add("Gilded Lotus", ZoneType.Battlefield);
        var sa = ability(source, ApiType.Mana);
        var work = CompletableFuture.runAsync(() -> AbilityUtils.resolve(sa));
        var details = production(await(work, -1), source);
        assertEquals(details.get("manaAmount"), 3);
        assertEquals(details.get("manaAnchor"), "source");
        assertEquals(details.get("sourceZone"), "Battlefield");
        assertEquals(details.get("sourceAbilityId"), sa.getId());
        expectThrows(IllegalArgumentException.class, () -> gui.answerDecision(gui.pendingReqId(), new int[]{}, null));
        assertFalse(work.isDone());
        pick("G"); work.get(8, TimeUnit.SECONDS);
        assertEquals(player.getManaPool().getAmountOfColor(MagicColor.GREEN), 3);
        assertTrue(gui.decisionContext().isEmpty());
    }

    @DataProvider(name="devotion") public Object[][] devotion() {
        return new Object[][]{{"Nykthos, Shrine to Nyx"}, {"Nyx Lotus"}};
    }

    @Test(dataProvider="devotion") public void immediateChosenColorProductionUsesTheWheel(String name) throws Exception {
        Card source = add(name, ZoneType.Battlefield);
        add("Grizzly Bears", ZoneType.Battlefield);
        var sa = ability(source, ApiType.ChooseColor);
        var work = CompletableFuture.runAsync(() -> AbilityUtils.resolve(sa));
        var details = production(await(work, -1), source);
        assertEquals(details.get("manaAnchor"), "source");
        assertFalse(details.containsKey("manaAmount"), "Devotion is unresolved until a color is chosen");
        pick("G"); work.get(8, TimeUnit.SECONDS);
        assertEquals(player.getManaPool().getAmountOfColor(MagicColor.GREEN), 1);
        assertTrue(gui.decisionContext().isEmpty());
    }

    @Test public void persistentSetupRemainsAColorDecision() throws Exception {
        Card source = add("Utopia Sprawl", ZoneType.Battlefield);
        var sa = AbilityFactory.getAbility(source.getSVar("ChooseColor"), source);
        sa.setActivatingPlayer(player);
        var work = CompletableFuture.runAsync(() -> AbilityUtils.resolve(sa));
        var d = await(work, -1);
        assertEquals(d.get("browser"), "color");
        assertFalse(((Map<?,?>)d.getOrDefault("details", Map.of())).containsKey("manaProduction"));
        pick("U"); work.get(8, TimeUnit.SECONDS);
        assertEquals(source.getChosenColor(), "blue");
    }

    @Test public void reflectedManaRetainsAbilityContextAndAllowsCanonicalColorless() throws Exception {
        Card source = add("Reflecting Pool", ZoneType.Battlefield);
        add("Forest", ZoneType.Battlefield); add("Wastes", ZoneType.Battlefield);
        var sa = ability(source, ApiType.ManaReflected);
        var work = CompletableFuture.runAsync(() -> AbilityUtils.resolve(sa));
        var d = await(work, -1);
        var details = production(d, source);
        assertEquals(d.get("api"), "ManaReflected");
        assertEquals(details.get("manaAmount"), 1);
        assertEquals(details.get("sourceAbilityId"), sa.getId());
        pick("C"); work.get(8, TimeUnit.SECONDS);
        assertEquals(player.getManaPool().getAmountOfColor((byte)ManaAtom.COLORLESS), 1);
        assertTrue(gui.decisionContext().isEmpty());
    }

    @Test public void manaReplacementPublishesProductionContext() throws Exception {
        Card source = add("Harvest Mage", ZoneType.Battlefield);
        var sa = AbilityFactory.getAbility(source.getSVar("HarvestProduce"), source);
        sa.setActivatingPlayer(player);
        sa.setReplacementEffect(ReplacementHandler.parseReplacement(source.getSVar("HarvestReplacement"), source, false));
        var replaced = AbilityKey.newMap();
        sa.setReplacingObject(AbilityKey.OriginalParams, replaced);
        sa.setReplacingObject(AbilityKey.Mana, "C C");
        var work = CompletableFuture.runAsync(() -> AbilityUtils.resolve(sa));
        var d = await(work, -1);
        var details = production(d, source);
        assertEquals(d.get("api"), "ReplaceMana"); assertEquals(details.get("manaAmount"), 1);
        pick("R"); work.get(8, TimeUnit.SECONDS);
        assertEquals(replaced.get(AbilityKey.Mana), "R");
    }

    @Test public void specialManaColorlessChoicesMatchTheirTriggerWrapperOnTheStack() throws Exception {
        Card source = add("Elemental Resonance", ZoneType.Battlefield);
        Card enchanted = add("Reaper King", ZoneType.Battlefield);
        source.attachToEntity(enchanted, null);
        assertEquals(source.getEnchantingCard(), enchanted);
        var sa = AbilityFactory.getAbility(source.getSVar("TrigMana"), source);
        sa.setActivatingPlayer(player);
        var wrapper = new WrappedAbility(source.getTriggers().get(0), sa, null);
        game.getStack().add(wrapper);
        var stack = game.getStack().peek();
        var work = CompletableFuture.runAsync(() -> game.getStack().resolveStack());
        long previous = -1;
        for (int i = 0; i < 5; i++) {
            var d = await(work, previous);
            var details = production(d, source);
            assertEquals(details.get("manaAnchor"), "stack");
            assertEquals(details.get("sourceAbilityId"), stack.getView().getAbilityId());
            assertEquals(details.get("sourceStackId"), String.valueOf(stack.getId()));
            assertFalse(details.containsKey("manaAmount"), "Hybrid choices have an unresolved total");
            previous = gui.pendingReqId(); pick("C");
        }
        work.get(8, TimeUnit.SECONDS);
        assertEquals(player.getManaPool().getAmountOfColor((byte)ManaAtom.COLORLESS), 10);
        assertTrue(gui.decisionContext().isEmpty());
    }

    @Test public void manaSpellMatchesTheExactSerializedStackIdentityAcrossSequentialPicks() throws Exception {
        Card source = add("Manamorphose", ZoneType.Stack);
        add("Forest", ZoneType.Library);
        var sa = ability(source, ApiType.Mana);
        game.getStack().add(sa);
        var stack = game.getStack().peek();
        var work = CompletableFuture.runAsync(() -> game.getStack().resolveStack());
        var d = await(work, -1);
        var details = production(d, source);
        assertEquals(details.get("manaAnchor"), "stack");
        assertEquals(details.get("sourceZone"), "Stack");
        assertEquals(details.get("sourceStackId"), String.valueOf(stack.getId()));
        var state = (Map<?,?>)Json.parse(gui.buildJson());
        var visibleStack = (Map<?,?>)((List<?>)state.get("stack")).get(0);
        assertEquals(((Number)details.get("sourceAbilityId")).intValue(), ((Number)visibleStack.get("presentationAbility")).intValue());
        assertEquals(details.get("sourceStackId"), visibleStack.get("stackId"));
        assertEquals(details.get("step"), 1); assertEquals(details.get("steps"), 2);
        assertEquals(details.get("chosen"), List.of()); assertEquals(details.get("manaAmount"), 1);
        long first = gui.pendingReqId(); pick("G");
        details = production(await(work, first), source);
        assertEquals(details.get("step"), 2); assertEquals(details.get("chosen"), List.of("G"));
        assertEquals(details.get("sourceStackId"), String.valueOf(stack.getId()));
        pick("U"); work.get(8, TimeUnit.SECONDS);
        assertEquals(player.getManaPool().getAmountOfColor(MagicColor.GREEN), 1);
        assertEquals(player.getManaPool().getAmountOfColor(MagicColor.BLUE), 1);
        assertTrue(gui.decisionContext().isEmpty());
    }

    @Test public void unrelatedAbilityFromTheSamePermanentNeverClaimsAStackAnchor() throws Exception {
        Card source = add("Mind Stone", ZoneType.Battlefield);
        var draw = ability(source, ApiType.Draw);
        game.getStack().add(draw);
        var mana = AbilityFactory.getAbility("AB$ Mana | Cost$ T | Produced$ Any", source);
        mana.setActivatingPlayer(player);
        var work = CompletableFuture.supplyAsync(() -> controller.chooseColor("Not a localized mana prompt", mana, ColorSet.WUBRG));
        var details = production(await(work, -1), source);
        assertEquals(details.get("manaAnchor"), "source");
        assertFalse(details.containsKey("sourceStackId"));
        assertEquals(details.get("sourceAbilityId"), mana.getId());
        pick("B"); assertEquals(work.get(8, TimeUnit.SECONDS).byteValue(), MagicColor.BLACK);
    }

    @Test public void existingPoolManaIsNeverProduction() throws Exception {
        Card source = add("Forest", ZoneType.Battlefield);
        var green = new Mana(MagicColor.GREEN, source, null, player);
        var blue = new Mana(MagicColor.BLUE, source, null, player);
        var work = CompletableFuture.supplyAsync(() -> controller.chooseManaFromPool(List.of(green, blue)));
        var d = await(work, -1);
        assertEquals(d.get("browser"), "mana");
        assertFalse(((Map<?,?>)d.getOrDefault("details", Map.of())).containsKey("manaProduction"));
        pick("U"); assertSame(work.get(8, TimeUnit.SECONDS), blue);
        assertTrue(gui.decisionContext().isEmpty());
    }

    @Test public void legacyColorlessChoiceKeepsItsSourceWithoutClaimingProduction() throws Exception {
        Card source = add("Reflecting Pool", ZoneType.Battlefield);
        var work = CompletableFuture.supplyAsync(() -> controller.chooseColorAllowColorless("Choose", source, ColorSet.fromNames("G")));
        var d = await(work, -1);
        assertEquals(d.get("browser"), "color");
        assertEquals(((Map<?,?>)d.get("sourceCard")).get("fid"), String.valueOf(source.getId()));
        pick("C"); assertEquals(work.get(8, TimeUnit.SECONDS).byteValue(), MagicColor.COLORLESS);
    }
}
