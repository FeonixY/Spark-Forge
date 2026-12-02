package forge.web;

import forge.deck.Deck;
import forge.game.*;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.mulligan.LondonMulligan;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.input.InputConfirmMulligan;
import forge.gamemodes.match.input.InputLondonMulligan;
import forge.model.FModel;
import forge.player.LobbyPlayerHuman;
import forge.player.PlayerControllerHuman;
import org.testng.annotations.*;

import javax.swing.SwingUtilities;
import java.util.ArrayList;
import java.util.List;
import static org.testng.Assert.*;

/** Real London redraws and library movement, covering both compact and desktop clients. */
public class WebMulliganTest {
    private Game game;
    private Player player;
    private RecordingController controller;
    private WebGuiGame gui;

    @BeforeClass public void loadCards() { MatchBootstrap.ensureInitialized(); }

    @BeforeMethod public void createGame() {
        var lobby = new LobbyPlayerHuman("Mulligan test");
        List<RegisteredPlayer> seats = List.of(new RegisteredPlayer(new Deck()).setPlayer(lobby),
                new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("Opponent")));
        GameRules rules = new GameRules(GameType.Constructed);
        game = new Game(seats, rules, new Match(rules, seats, "Mulligan regression"));
        player = game.getPlayers().get(0);
        game.setAge(GameStage.Mulligan);
        controller = new RecordingController(game, player, lobby);
        player.dangerouslySetController(controller);
        gui = new WebGuiGame();
        gui.setGameView(game.getView());
        controller.setGui(gui);
        for (int i = 0; i < 30; i++) add("Forest", ZoneType.Library);
        for (int i = 0; i < 7; i++) add("Grizzly Bears", ZoneType.Hand);
    }

    @AfterMethod public void closeGui() { gui.stop(); }

    @Test public void redrawShowsSevenAndKeepBottomsExactlyOne() {
        LondonMulligan mulligan = new LondonMulligan(player, false);
        mulligan.mulligan();
        assertEquals(player.getCardsIn(ZoneType.Hand).size(), 7);
        assertTrue(controller.tuckCounts.isEmpty());
        Card expected = player.getCardsIn(ZoneType.Hand).get(0);
        mulligan.keep();
        assertEquals(controller.tuckCounts, List.of(1));
        assertEquals(player.getCardsIn(ZoneType.Hand).size(), 6);
        var library = player.getCardsIn(ZoneType.Library);
        assertEquals(library.get(library.size() - 1).getId(), expected.getId());
        assertEquals(library.size(), 31);
        assertTrue(mulligan.hasKept());
        mulligan.keep();
        assertEquals(controller.tuckCounts.size(), 1, "Keeping again must not bottom twice");
    }

    @Test public void repeatedRedrawsDoNotAskForDiscardedHandChoices() {
        LondonMulligan mulligan = new LondonMulligan(player, false);
        for (int i = 1; i <= 3; i++) {
            mulligan.mulligan();
            assertEquals(player.getCardsIn(ZoneType.Hand).size(), 7);
            assertEquals(mulligan.tuckCardsDuringMulligan(), i);
            assertTrue(controller.tuckCounts.isEmpty());
        }
        List<Card> expected = new ArrayList<>();
        for (int i = 0; i < 3; i++) expected.add(player.getCardsIn(ZoneType.Hand).get(i));
        mulligan.keep();
        assertEquals(controller.tuckCounts, List.of(3));
        assertEquals(player.getCardsIn(ZoneType.Hand).size(), 4);
        var library = player.getCardsIn(ZoneType.Library);
        for (int i = 0; i < 3; i++) assertEquals(library.get(library.size() - 3 + i).getId(), expected.get(i).getId());
        assertEquals(library.size() + player.getCardsIn(ZoneType.Hand).size(), 37);
    }

    @Test public void initialKeepHasNoBottomSelection() {
        new LondonMulligan(player, false).keep();
        assertEquals(player.getCardsIn(ZoneType.Hand).size(), 7);
        assertTrue(controller.tuckCounts.isEmpty());
    }

    @Test public void aFreeFirstMulliganKeepsSeven() {
        LondonMulligan mulligan = new LondonMulligan(player, true);
        mulligan.mulligan();
        assertEquals(mulligan.tuckCardsDuringMulligan(), 0);
        mulligan.keep();
        assertEquals(player.getCardsIn(ZoneType.Hand).size(), 7);
        assertTrue(controller.tuckCounts.isEmpty());
    }

    @Test public void secondRedrawAfterAFreeMulliganBottomsOne() {
        LondonMulligan mulligan = new LondonMulligan(player, true);
        mulligan.mulligan();
        mulligan.mulligan();
        assertTrue(controller.tuckCounts.isEmpty());
        mulligan.keep();
        assertEquals(controller.tuckCounts, List.of(1));
        assertEquals(player.getCardsIn(ZoneType.Hand).size(), 6);
    }

    @Test public void desktopStillTucksDuringEachRedraw() {
        controller.compact = false;
        LondonMulligan mulligan = new LondonMulligan(player, false);
        mulligan.mulligan();
        assertEquals(controller.tuckCounts, List.of(1));
        assertEquals(player.getCardsIn(ZoneType.Hand).size(), 6);
        mulligan.mulligan();
        assertEquals(controller.tuckCounts, List.of(1, 2));
        assertEquals(player.getCardsIn(ZoneType.Hand).size(), 5);
        mulligan.keep();
        assertEquals(controller.tuckCounts, List.of(1, 2));
    }

    @Test public void keepCountsAndStartingPlayerComeFromTheInput() {
        Player starter = game.getPlayers().get(1);
        InputConfirmMulligan input = new InputConfirmMulligan(controller, player, starter, 2);
        assertSame(input.getStartingPlayer(), starter);
        assertEquals(input.getKeepCount(), 5);
        assertEquals(input.getCardsToReturn(), 2);
        assertEquals(input.getNextCardsToReturn(), 3);
        assertFalse(input.isKeepHand());
        input.selectButtonOK();
        assertTrue(input.isKeepHand());
    }

    @Test public void brawlConsequenceAccountsForTheFreeRedraw() {
        game.getRules().setAppliedVariants(java.util.Set.of(GameType.Brawl));
        InputConfirmMulligan first = new InputConfirmMulligan(controller, player, player, 0);
        assertEquals(first.getNextCardsToReturn(), 0);
        player.getStats().notifyHasMulliganed();
        InputConfirmMulligan next = new InputConfirmMulligan(controller, player, player, 0);
        assertEquals(next.getNextCardsToReturn(), 1);
    }

    @Test public void bottomSelectionRequiresTheExactCountAndAllowsDeselecting() throws Exception {
        InputLondonMulligan input = new InputLondonMulligan(controller, player, 2);
        Card first = player.getCardsIn(ZoneType.Hand).get(0), second = player.getCardsIn(ZoneType.Hand).get(1);
        Card third = player.getCardsIn(ZoneType.Hand).get(2), foreign = add("Forest", ZoneType.Battlefield);
        SwingUtilities.invokeAndWait(() -> {
            input.showMessage();
            assertFalse(gui.isOkEnabled());
            assertFalse(input.selectCard(foreign, null, null));
            input.selectCard(first, null, null);
            assertFalse(gui.isOkEnabled());
            input.selectCard(second, null, null);
            assertTrue(gui.isOkEnabled());
            input.selectCard(third, null, null);
            assertEquals(input.getSelectedCards().size(), 2);
            input.selectCard(first, null, null);
            assertFalse(gui.isOkEnabled());
            input.selectCard(third, null, null);
            assertTrue(gui.isOkEnabled());
        });
        assertEquals(input.getCardsToReturn(), 2);
        assertEquals(List.copyOf(input.getSelectedCards()), List.of(second, third));
    }

    @Test public void atomicBottomSelectionValidatesBeforeChangingAnythingAndPreservesOrder() throws Exception {
        InputLondonMulligan input = new InputLondonMulligan(controller, player, 2);
        Card first = player.getCardsIn(ZoneType.Hand).get(0), second = player.getCardsIn(ZoneType.Hand).get(1);
        Card foreign = add("Forest", ZoneType.Battlefield);
        SwingUtilities.invokeAndWait(() -> {
            input.showMessage();
            assertTrue(input.setSelectedCardsForReturn(List.of(second, first)));
            assertEquals(List.copyOf(input.getSelectedCards()), List.of(second, first));
            for (List<Card> invalid : List.of(List.<Card>of(), List.of(first), List.of(first, first), List.of(first, foreign))) {
                assertFalse(input.setSelectedCardsForReturn(invalid));
                assertEquals(List.copyOf(input.getSelectedCards()), List.of(second, first));
            }
            assertTrue(gui.isOkEnabled());
        });
    }

    private Card add(String name, ZoneType zone) {
        Card card = Card.fromPaperCard(FModel.getMagicDb().getCommonCards().getCard(name), player);
        card.setGameTimestamp(game.getNextTimestamp());
        player.getZone(zone).add(card);
        return card;
    }

    private static class RecordingController extends PlayerControllerHuman {
        boolean compact = true;
        final List<Integer> tuckCounts = new ArrayList<>();
        RecordingController(Game game, Player player, LobbyPlayerHuman lobby) { super(game, player, lobby); }
        @Override public boolean deferMulliganTuckUntilKeep() { return compact && super.deferMulliganTuckUntilKeep(); }
        @Override public CardCollectionView tuckCardsViaMulligan(CardCollectionView hand, int count) {
            tuckCounts.add(count);
            CardCollection selected = new CardCollection();
            for (int i = 0; i < count; i++) selected.add(hand.get(i));
            return selected;
        }
    }
}
