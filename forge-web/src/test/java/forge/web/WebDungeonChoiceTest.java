package forge.web;

import forge.StaticData;
import forge.card.GamePieceType;
import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameStage;
import forge.game.GameType;
import forge.game.Match;
import forge.game.ability.AbilityFactory;
import forge.game.ability.AbilityUtils;
import forge.game.card.Card;
import forge.game.card.CardFactory;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.model.FModel;
import forge.player.LobbyPlayerHuman;
import forge.player.PlayerControllerHuman;
import forge.trackable.TrackableCollection;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.testng.Assert.*;

/** Dungeon choices use the real engine graph and preserve its option order. */
public class WebDungeonChoiceTest {
    private Game game;
    private Player player;
    private WebGuiGame gui;
    private SpellAbility venture;

    @BeforeClass public void initialize() { MatchBootstrap.ensureInitialized(); }

    @BeforeMethod public void setup() {
        var seats = List.of(new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("You")),
                new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("Opponent")));
        var rules = new GameRules(GameType.Constructed);
        game = new Game(seats, rules, new Match(rules, seats, "Dungeon choices"));
        player = game.getPlayers().get(0);
        game.setAge(GameStage.Play);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, player);
        game.getPhaseHandler().onStackResolved();
        var controller = (PlayerControllerHuman) player.getController();
        gui = new WebGuiGame();
        gui.setGameView(game.getView());
        controller.setGui(gui);
        gui.setGameController(player.getView(), controller);
        var views = new TrackableCollection<PlayerView>();
        views.add(player.getView());
        gui.openView(views);
        Card source = Card.fromPaperCard(FModel.getMagicDb().getCommonCards().getCard("Dungeon Map"), player);
        source.setGameTimestamp(game.getNextTimestamp());
        player.getZone(ZoneType.Battlefield).add(source);
        venture = source.getSpellAbilities().stream().filter(a -> a.getApi() == forge.game.ability.ApiType.Venture)
                .findFirst().orElseThrow();
        venture.setActivatingPlayer(player);
    }

    @AfterMethod public void close() { gui.answerPendingDefault(); gui.stop(); }

    private CompletableFuture<Void> resolve(SpellAbility ability) {
        return CompletableFuture.runAsync(() -> AbilityUtils.resolve(ability));
    }

    private Map<String, Object> decision(CompletableFuture<?> result) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (gui.pendingDescriptor() == null && !result.isDone() && System.nanoTime() < deadline) Thread.sleep(5);
        if (result.isDone()) result.get(8, TimeUnit.SECONDS);
        assertNotNull(gui.pendingDescriptor(), "Expected a dungeon choice");
        return gui.pendingDescriptor();
    }

    private Card dungeon(String script, String room) {
        String edition = script.equals("undercity") ? "CLB" : "AFR";
        Card card = CardFactory.getCard(StaticData.instance().getAllTokens().getToken(script, edition), player, game);
        card.setGamePieceType(GamePieceType.DUNGEON);
        game.getAction().moveToCommand(card, venture);
        card.setCurrentRoom(room);
        return card;
    }

    @Test public void ordinaryEntryOffersExactlyTheThreeNormalDungeonsAndDirectIndices() throws Exception {
        var result = resolve(venture);
        var d = decision(result);
        assertEquals(d.get("browser"), "dungeon");
        assertEquals(d.get("operation"), "dungeon");
        assertFalse(d.containsKey("dungeon"));
        var options = (List<?>) d.get("options");
        assertEquals(options.size(), 3);
        assertEquals(options.stream().map(o -> ((Map<?, ?>) o).get("faceName")).collect(java.util.stream.Collectors.toSet()),
                Set.of("Dungeon of the Mad Mage", "Lost Mine of Phandelver", "Tomb of Annihilation"));
        for (int i = 0; i < options.size(); i++) {
            var option = (Map<?, ?>) options.get(i);
            assertEquals(option.get("idx"), i);
            for (String key : List.of("cardId", "img", "imgen")) assertTrue(option.containsKey(key));
        }
        var chosen = (Map<?, ?>) options.get(2);
        gui.answerDecision(gui.pendingReqId(), new int[]{2}, null);
        result.get(8, TimeUnit.SECONDS);
        Card entered = player.getCardsIn(ZoneType.Command).stream().filter(c -> c.getType().isDungeon()).findFirst().orElseThrow();
        assertEquals(entered.getName(), chosen.get("faceName"));
        assertEquals(entered.getCurrentRoom(), "Trapped Entry");
        assertTrue(gui.decisionContext().isEmpty());
    }

    @DataProvider public Object[][] branches() {
        return new Object[][]{
                {"lost_mine_of_phandelver", "Cave Entrance", List.of("Goblin Lair", "Mine Tunnels")},
                {"lost_mine_of_phandelver", "Goblin Lair", List.of("Storeroom", "Dark Pool")},
                {"lost_mine_of_phandelver", "Mine Tunnels", List.of("Dark Pool", "Fungi Cavern")},
                {"dungeon_of_the_mad_mage", "Dungeon Level", List.of("Goblin Bazaar", "Twisted Caverns")},
                {"dungeon_of_the_mad_mage", "Lost Level", List.of("Runestone Caverns", "Muiral's Graveyard")},
                {"tomb_of_annihilation", "Trapped Entry", List.of("Veils of Fear", "Oubliette")},
                {"undercity", "Secret Entrance", List.of("Forge", "Lost Well")},
                {"undercity", "Forge", List.of("Trap!", "Arena")},
                {"undercity", "Lost Well", List.of("Arena", "Stash")},
                {"undercity", "Arena", List.of("Archive", "Catacombs")}
        };
    }

    @Test(dataProvider = "branches")
    public void roomMetadataComesFromTheDungeonAndOnlyLegalSuccessorsAreOffered(String script, String currentRoom,
                                                                               List<String> nextRooms) throws Exception {
        Card dungeon = dungeon(script, currentRoom);
        var result = resolve(venture);
        var d = decision(result);
        assertEquals(d.get("browser"), "dungeonRoom");
        assertEquals(d.get("operation"), "dungeonRoom");
        var metadata = (Map<?, ?>) d.get("dungeon");
        assertNotNull(metadata);
        assertEquals(metadata.keySet(), Set.of("name", "zh", "img", "imgen", "id", "currentRoom"));
        assertEquals(metadata.get("name"), dungeon.getName());
        assertEquals(metadata.get("currentRoom"), currentRoom);
        assertEquals(((Map<?, ?>) d.get("sourceCard")).get("name"), "Dungeon Map");
        var image = GameViewSerializer.resolveImage(dungeon.getName(), dungeon.getId());
        assertEquals(metadata.get("id"), image.id);
        assertEquals(metadata.get("img"), image.img);
        assertEquals(metadata.get("imgen"), image.imgen);
        var options = (List<?>) d.get("options");
        assertEquals(options.size(), nextRooms.size());
        for (int i = 0; i < options.size(); i++) {
            var option = (Map<?, ?>) options.get(i);
            assertEquals(option.get("idx"), i);
            assertEquals(option.get("roomName"), nextRooms.get(i));
        }
        // These public fields must survive actual JSON serialization, too.
        var wire = (Map<?, ?>) Json.parse(gui.buildJson());
        assertEquals(((Map<?, ?>) wire.get("decision")).get("dungeon"), metadata);
        long request = gui.pendingReqId();
        for (int[] invalid : List.of(new int[]{}, new int[]{-1}, new int[]{nextRooms.size()}, new int[]{0, 1})) {
            expectThrows(IllegalArgumentException.class, () -> gui.answerDecision(request, invalid, null));
            assertFalse(result.isDone());
            assertEquals(dungeon.getCurrentRoom(), currentRoom);
        }
        gui.answerDecision(request, new int[]{1}, null);
        result.get(8, TimeUnit.SECONDS);
        assertEquals(dungeon.getCurrentRoom(), nextRooms.get(1));
        assertTrue(gui.decisionContext().isEmpty());
    }

    @Test public void forcedUndercityEntryHasNoDungeonSelection() throws Exception {
        var forced = AbilityFactory.getAbility("DB$ Venture | Dungeon$ Undercity", venture.getHostCard());
        forced.setActivatingPlayer(player);
        resolve(forced).get(8, TimeUnit.SECONDS);
        assertFalse(gui.hasPendingDecision());
        Card entered = player.getCardsIn(ZoneType.Command).stream().filter(c -> c.getType().isDungeon()).findFirst().orElseThrow();
        assertEquals(entered.getName(), "Undercity");
        assertEquals(entered.getCurrentRoom(), "Secret Entrance");
    }

    @Test public void forcedUndercityVentureContinuesAnExistingNormalDungeon() throws Exception {
        Card existing = dungeon("dungeon_of_the_mad_mage", "Yawning Portal");
        var forced = AbilityFactory.getAbility("DB$ Venture | Dungeon$ Undercity", venture.getHostCard());
        forced.setActivatingPlayer(player);
        resolve(forced).get(8, TimeUnit.SECONDS);
        assertFalse(gui.hasPendingDecision());
        assertEquals(existing.getCurrentRoom(), "Dungeon Level");
        assertEquals(player.getCardsIn(ZoneType.Command).stream().filter(c -> c.getType().isDungeon()).count(), 1L);
    }

    @Test public void aSingleNextRoomAutomaticallyAdvancesWithoutAnyDecision() throws Exception {
        Card existing = dungeon("lost_mine_of_phandelver", "Dark Pool");
        resolve(venture).get(8, TimeUnit.SECONDS);
        assertFalse(gui.hasPendingDecision());
        assertEquals(existing.getCurrentRoom(), "Temple of Dumathoin");
    }
}
