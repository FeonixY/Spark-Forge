package forge.web;

import forge.deck.Deck;
import forge.ai.AvailableActions;
import forge.game.*;
import forge.game.card.Card;
import forge.game.cost.Cost;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.PlayerController.FullControlFlag;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.input.InputPayMana;
import forge.gamemodes.match.input.InputPassPriority;
import forge.gamemodes.match.input.InputSelectTargets;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;
import forge.player.LobbyPlayerHuman;
import forge.player.PlayerControllerHuman;
import forge.trackable.TrackableCollection;
import org.testng.annotations.*;

import javax.swing.SwingUtilities;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.testng.Assert.*;

/** Real cards, costs and the real mana solver, without a network or an AI match. */
public class WebEngineInteractionTest {
    private Game game;
    private Player player;
    private PlayerControllerHuman controller;
    private WebGuiGame gui;

    @BeforeClass public void loadCards() { MatchBootstrap.ensureInitialized(); }

    @BeforeMethod public void createGame() {
        List<RegisteredPlayer> seats = List.of(
                new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("Test")),
                new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("Opponent")));
        GameRules rules = new GameRules(GameType.Constructed);
        game = new Game(seats, rules, new Match(rules, seats, "Interaction regression"));
        player = game.getPlayers().get(0);
        game.setAge(GameStage.Play);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, player);
        game.getPhaseHandler().onStackResolved();
        gui = new WebGuiGame();
        gui.setGameView(game.getView());
        TrackableCollection<forge.game.player.PlayerView> views = new TrackableCollection<>();
        views.add(player.getView());
        gui.openView(views);
        controller = (PlayerControllerHuman) player.getController();
        controller.setGui(gui);
    }

    @AfterMethod public void closeGui() { if (gui != null) gui.stop(); }

    @Test public void unpaidManaCastingDoesNotBypassOtherCostsOrChangeDesktopFlags() {
        assertFalse(controller.isFullControl(FullControlFlag.AllowPaymentStartWithMissingResources));
        assertFalse(controller.isFullControl(FullControlFlag.ChooseManaPoolShard));
        Card bear = add("Grizzly Bears", ZoneType.Hand);
        InputPassPriority priority = new InputPassPriority(controller);
        assertNotNull(priority.getActivateAction(bear));
        Card forest = add("Forest", ZoneType.Battlefield);
        forest.setTapped(true);
        assertNull(priority.getActivateAction(forest), "A tapped mana source cannot activate again");
        Card elf = add("Llanowar Elves", ZoneType.Battlefield);
        elf.setSickness(true);
        assertNull(priority.getActivateAction(elf), "Summoning sickness must still prevent tap abilities");
        WebGuiGame desktop = new WebGuiGame() {
            @Override public boolean usesSimplifiedInteraction() { return false; }
        };
        try {
            controller.setGui(desktop);
            assertFalse(controller.isFullControl(FullControlFlag.AllowPaymentStartWithMissingResources));
        } finally { controller.setGui(gui); desktop.stop(); }
    }

    @Test public void payableActionsAndStartingAnUnpaidCastUseDifferentPredicates() {
        Card bear = add("Grizzly Bears", ZoneType.Hand);
        InputPassPriority input = new InputPassPriority(controller);
        assertNotNull(input.getActivateAction(bear), "Casting may start before the mana is available");
        assertFalse(AvailableActions.compute(player, 1500), "An unpaid spell is not an available response");
        add("Forest", ZoneType.Battlefield);
        assertFalse(AvailableActions.compute(player, 1500));
        add("Forest", ZoneType.Battlefield);
        assertTrue(AvailableActions.compute(player, 1500));
        assertSame(player.getController(), controller, "Action scans must restore the human controller");
    }

    @Test public void manaAbilitiesAloneDoNotStopPriorityAndSorceryTimingStillApplies() {
        add("Forest", ZoneType.Battlefield);
        add("Forest", ZoneType.Battlefield);
        assertFalse(AvailableActions.compute(player, 1500));
        Card bear = add("Grizzly Bears", ZoneType.Hand);
        game.getPhaseHandler().devModeSet(PhaseType.UPKEEP, game.getPlayers().get(1));
        assertNull(new InputPassPriority(controller).getActivateAction(bear));
        assertFalse(AvailableActions.compute(player, 1500));
        add("Giant Growth", ZoneType.Hand);
        assertFalse(AvailableActions.compute(player, 1500), "No creature can be targeted");
        add("Grizzly Bears", ZoneType.Battlefield);
        assertTrue(AvailableActions.compute(player, 1500), "A payable instant with a target preserves priority");
    }

    @Test public void desktopNoActionPreferenceCannotSkipWebMainPhase() {
        String previous = FModel.getPreferences().getPref(FPref.YIELD_AUTO_PASS_NO_ACTIONS);
        try {
            FModel.getPreferences().setPref(FPref.YIELD_AUTO_PASS_NO_ACTIONS, true);
            player.getView().setHasAvailableActions(false);
            assertFalse(controller.mayAutoPass());
            assertFalse(gui.shouldAutoPassPriority(player.getView(), PhaseType.MAIN1, true, false, false, false));
        } finally { FModel.getPreferences().setPref(FPref.YIELD_AUTO_PASS_NO_ACTIONS, previous); }
    }

    @Test public void targetPreviewUsesTheEnginePlayerRestrictionsWithoutSelecting() {
        SpellAbility bolt = payment("Lightning Bolt").sa();
        InputSelectTargets targets = new InputSelectTargets(controller, List.of(), bolt, false, null, null, null, false);
        assertEquals(targets.getSelectablePlayerViews().size(), 2);
        assertTrue(bolt.getTargets().isEmpty(), "Preview must not choose a target");
        var opponent = game.getPlayers().get(1);
        InputSelectTargets filtered = new InputSelectTargets(controller, List.of(), bolt, false, null, null, o -> o == opponent, false);
        assertEquals(filtered.getSelectablePlayerViews(), List.of(opponent.getView()));
        InputSelectTargets mustChooseCard = new InputSelectTargets(controller, List.of(), bolt, false, null, null, null, true);
        assertTrue(mustChooseCard.getSelectablePlayerViews().isEmpty());
        SpellAbility growth = payment("Giant Growth").sa();
        assertTrue(new InputSelectTargets(controller, List.of(), growth, false, null, null, null, false)
                .getSelectablePlayerViews().isEmpty());
    }

    @Test public void aSingleTargetCompletesWithoutAnotherConfirmAndCannotBeSelectedTwice() throws Exception {
        SpellAbility bolt = payment("Lightning Bolt").sa();
        InputSelectTargets targets = new InputSelectTargets(controller, List.of(), bolt, false, null, null, null, false);
        Player opponent = game.getPlayers().get(1);
        SwingUtilities.invokeAndWait(() -> targets.selectPlayer(opponent, null));
        assertTrue(targets.hasPressedOk());
        assertEquals(bolt.getTargets().size(), 1);
        SwingUtilities.invokeAndWait(() -> targets.selectPlayer(opponent, null));
        assertEquals(bolt.getTargets().size(), 1);
    }

    @Test public void webPriorityRespectsTurnStopsAndFullControl() {
        assertFalse(gui.shouldAutoPassPriority(player.getView(), PhaseType.MAIN1, true, false, false, false));
        var opponent = game.getPlayers().get(1).getView();
        assertTrue(gui.shouldAutoPassPriority(opponent, PhaseType.UPKEEP, true, false, false, false));
        assertFalse(gui.shouldAutoPassPriority(opponent, PhaseType.UPKEEP, true, false, true, false));
        gui.setStops(Set.of(), Set.of("UPKEEP"));
        assertFalse(gui.shouldAutoPassPriority(opponent, PhaseType.UPKEEP, true, false, false, false));
        gui.setStops(Set.of(), Set.of());
        gui.setInteractionPolicy(Map.of("control", "locked"));
        assertFalse(gui.shouldAutoPassPriority(opponent, PhaseType.UPKEEP, true, false, false, false));
        assertFalse(controller.mayAutoPass());
        assertTrue(controller.isFullControl(FullControlFlag.ChooseManaPoolShard));
    }

    @Test public void forestPaymentIsSafeAndPreviewDoesNotTapOrSpend() throws Exception {
        Card source = add("Forest", ZoneType.Battlefield);
        Payment payment = payment("Llanowar Elves");
        payment.prepare();
        assertTrue(payment.canAutoPayMana());
        assertTrue(payment.isAutomaticPaymentSafe());
        assertFalse(source.isTapped());
        assertTrue(player.getManaPool().isEmpty());
        assertEquals(payment.getAutoTapPreviewViews().iterator().next().getId(), source.getId());
    }

    @Test public void manaCreaturesCanPayWithoutExtraConfirmation() throws Exception {
        Card source = add("Llanowar Elves", ZoneType.Battlefield);
        source.setSickness(false);
        Payment payment = payment("Llanowar Elves");
        payment.prepare();
        assertTrue(payment.canAutoPayMana());
        assertTrue(payment.isAutomaticPaymentSafe());
        assertFalse(source.isTapped());
    }

    @Test public void unaffordablePaymentRemainsOpen() throws Exception {
        Payment payment = payment("Grizzly Bears");
        assertFalse(payment.canAutoPayMana(), "Uncomputed payments must not automate");
        payment.prepare();
        assertFalse(payment.canAutoPayMana());
        assertFalse(payment.isAutomaticPaymentSafe());
        assertFalse(payment.isPaid());
    }

    @Test public void sacrificeSourcesRequireConfirmation() throws Exception {
        add("Black Lotus", ZoneType.Battlefield);
        Payment payment = payment("Grizzly Bears");
        payment.prepare();
        assertFalse(payment.isAutomaticPaymentSafe());
    }

    @Test public void phyrexianManaRequiresAChoiceEvenWithGreenManaAvailable() throws Exception {
        add("Forest", ZoneType.Battlefield);
        Payment payment = payment("Mutagenic Growth");
        payment.prepare();
        assertTrue(payment.canPayWithLife());
        assertFalse(payment.isAutomaticPaymentSafe());
        assertEquals(player.getLife(), 20);
    }

    @Test public void xCostsAndAdditionalCostsRequireAChoice() throws Exception {
        add("Mountain", ZoneType.Battlefield);
        Payment x = payment("Fireball");
        x.prepare();
        assertFalse(x.isAutomaticPaymentSafe());
        Payment extra = payment("Lightning Bolt");
        extra.sa().setPayCosts(new Cost("R Sac<1/Creature>", false));
        extra.prepare();
        assertFalse(extra.isAutomaticPaymentSafe());
    }

    private Card add(String name, ZoneType zone) {
        Card card = Card.fromPaperCard(FModel.getMagicDb().getCommonCards().getCard(name), player);
        assertNotNull(card, name);
        card.setGameTimestamp(game.getNextTimestamp());
        player.getZone(zone).add(card);
        return card;
    }

    private Payment payment(String name) {
        Card card = add(name, ZoneType.Hand);
        SpellAbility spell = card.getSpellAbilities().get(0);
        spell.setActivatingPlayer(player);
        return new Payment(controller, spell, player);
    }

    private static final class Payment extends InputPayMana {
        Payment(PlayerControllerHuman controller, SpellAbility spell, Player player) {
            super(controller, spell, player, false);
            manaCost = new ManaCostBeingPaid(spell.getPayCosts().getTotalMana());
        }
        void prepare() throws Exception { SwingUtilities.invokeAndWait(this::updateMessage); }
        SpellAbility sa() { return saPaidFor; }
        @Override protected void done() { }
        @Override protected String getMessage() { return "Payment unit test"; }
    }
}
