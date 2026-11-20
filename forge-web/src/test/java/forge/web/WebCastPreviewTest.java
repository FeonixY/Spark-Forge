package forge.web;

import forge.deck.Deck;
import forge.game.*;
import forge.game.card.Card;
import forge.game.cost.Cost;
import forge.game.phase.PhaseType;
import forge.game.player.*;
import forge.game.zone.ZoneType;
import forge.model.FModel;
import forge.player.LobbyPlayerHuman;
import org.testng.annotations.*;

import java.util.*;
import static org.testng.Assert.*;

public class WebCastPreviewTest {
    private Game game;
    private Player player;
    @BeforeClass public void loadCards() { MatchBootstrap.ensureInitialized(); }
    @BeforeMethod public void createGame() {
        var seats=List.of(new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("You")),
                new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("Opponent")));
        var rules=new GameRules(GameType.Constructed);
        game=new Game(seats,rules,new Match(rules,seats,"Cast preview"));player=game.getPlayers().get(0);
        game.setAge(GameStage.Play);game.getPhaseHandler().devModeSet(PhaseType.MAIN1,player);
        game.getPhaseHandler().onStackResolved();
    }
    @Test public void forecastsPaymentWithoutTappingMovingOrSpending() {
        Card bear=add("Grizzly Bears",ZoneType.Hand),a=add("Forest",ZoneType.Battlefield),b=add("Forest",ZoneType.Battlefield);
        var original=player.getController();
        var result=WebCastPreview.forCard(bear,player);
        assertEquals(result.get("available"),true);assertEquals(new HashSet<>((List<?>)result.get("sourceCardIds")),Set.of(""+a.getId(),""+b.getId()));
        assertSame(player.getController(),original);assertFalse(a.isTapped());assertFalse(b.isTapped());
        assertTrue(bear.isInZone(ZoneType.Hand));assertTrue(player.getManaPool().isEmpty());assertTrue(game.getStack().isEmpty());
    }
    @Test public void refusesAnUnaffordableSpellAndAColorMismatch() {
        Card bear=add("Grizzly Bears",ZoneType.Hand);add("Mountain",ZoneType.Battlefield);add("Mountain",ZoneType.Battlefield);
        assertEquals(WebCastPreview.forCard(bear,player).get("available"),false);
    }
    @Test public void excludesTappedSourcesAndSummoningSickCreatures() {
        Card bear=add("Grizzly Bears",ZoneType.Hand);add("Forest",ZoneType.Battlefield).setTapped(true);
        add("Llanowar Elves",ZoneType.Battlefield).setSickness(true);add("Forest",ZoneType.Battlefield);
        assertEquals(WebCastPreview.forCard(bear,player).get("available"),false);
    }
    @Test public void includesReadyManaCreatures() {
        Card bear=add("Grizzly Bears",ZoneType.Hand),forest=add("Forest",ZoneType.Battlefield),elf=add("Llanowar Elves",ZoneType.Battlefield);
        elf.setSickness(false);var result=WebCastPreview.forCard(bear,player);
        assertEquals(result.get("available"),true);
        assertEquals(new HashSet<>((List<?>)result.get("sourceCardIds")),Set.of(""+forest.getId(),""+elf.getId()));
        assertFalse(elf.isTapped());
    }
    @Test public void leavesXAndAdditionalCostsToTheRealCastingChoice() {
        Card fireball=add("Fireball",ZoneType.Hand);add("Mountain",ZoneType.Battlefield);
        assertEquals(WebCastPreview.forCard(fireball,player).get("available"),false);
        Card bolt=add("Lightning Bolt",ZoneType.Hand);
        bolt.getSpellAbilities().get(0).setPayCosts(new Cost("R Sac<1/Creature>",false));
        assertEquals(WebCastPreview.forCard(bolt,player).get("available"),false);
    }
    @Test public void sacrificeManaAndPhyrexianChoicesAreNotAutomaticPreviews() {
        Card bear=add("Grizzly Bears",ZoneType.Hand);add("Black Lotus",ZoneType.Battlefield);
        assertEquals(WebCastPreview.forCard(bear,player).get("available"),false);
        Card growth=add("Mutagenic Growth",ZoneType.Hand);add("Forest",ZoneType.Battlefield);
        assertEquals(WebCastPreview.forCard(growth,player).get("available"),false);
        assertEquals(player.getLife(),20);
    }
    @Test public void repeatedForecastsAreStableAndRestoreTheHumanController() {
        Card bear=add("Grizzly Bears",ZoneType.Hand);add("Forest",ZoneType.Battlefield);add("Forest",ZoneType.Battlefield);
        var original=player.getController();var first=WebCastPreview.forCard(bear,player);
        for(int i=0;i<5;i++)assertEquals(WebCastPreview.forCard(bear,player),first);
        assertSame(player.getController(),original);assertFalse(original.isAI());
    }
    private Card add(String name,ZoneType zone) {
        Card card=Card.fromPaperCard(FModel.getMagicDb().getCommonCards().getCard(name),player);
        card.setGameTimestamp(game.getNextTimestamp());player.getZone(zone).add(card);return card;
    }
}
