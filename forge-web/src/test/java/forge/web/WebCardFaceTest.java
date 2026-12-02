package forge.web;

import forge.card.CardStateName;
import forge.deck.Deck;
import forge.game.*;
import forge.game.card.Card;
import forge.game.player.*;
import forge.game.zone.ZoneType;
import forge.model.FModel;
import forge.player.LobbyPlayerHuman;
import org.testng.annotations.*;
import java.util.*;
import java.nio.file.*;
import static org.testng.Assert.*;

/** Real card scripts, live state changes, and visibility boundaries. */
public class WebCardFaceTest {
    private Player player;
    private Game game;
    @BeforeClass public void initialize() { MatchBootstrap.ensureInitialized(); }
    @BeforeMethod public void setup() {
        var seats=List.of(new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("You")),
                new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("Opponent")));
        var rules=new GameRules(GameType.Constructed);
        game=new Game(seats,rules,new Match(rules,seats,"Special card faces"));
        player=game.getPlayers().get(0);game.setAge(GameStage.Play);
    }
    private Card card(String name) {
        var paper=FModel.getMagicDb().getCommonCards().getCard(name);
        assertNotNull(paper,name);
        var c=Card.fromPaperCard(paper,player);c.setGameTimestamp(game.getNextTimestamp());
        player.getZone(ZoneType.Battlefield).add(c);return c;
    }
    @SuppressWarnings("unchecked") private Map<String,Object> presentation(Card c) {
        return (Map<String,Object>)GameViewSerializer.cardRef(c.getView()).get("presentation");
    }
    @DataProvider public Object[][] families() { return new Object[][] {
        {"Fable of the Mirror-Breaker","saga","transform"}, {"Wizard Class","class",""},
        {"Case of the Uneaten Feast","case",""},{"Student of Warfare","leveler",""},
        {"Invasion of Zendikar","battle","transform"},{"Bonecrusher Giant","normal","adventure"},
        {"Phyrexian Fleshgorger","normal",""},{"Commit // Memory","normal","aftermath"},
        {"Fire // Ice","normal","split"},{"Gemrazer","normal",""},
        {"Dollmaker's Shop // Porcelain Gallery","normal","room"},
        {"Valki, God of Lies","normal","modal"},{"Bruna, the Fading Light","normal","meld"},
        {"Jace, the Mind Sculptor","planeswalker",""},{"Eccentric Pestfinder","normal","prepare"}
    }; }
    @Test(dataProvider="families") public void realCardFamiliesHaveStructuredPresentation(String name,String kind,String linked) {
        Card c=card(name);var p=presentation(c);
        assertEquals(p.get("kind"),kind,name);assertEquals(p.get("linked"),linked,name);
        if(Set.of("saga","class","case","leveler","planeswalker").contains(kind))
            assertFalse(((List<?>)p.getOrDefault("sections",List.of())).isEmpty(),name);
        if(!linked.isEmpty()) assertFalse(((List<?>)GameViewSerializer.cardRef(c.getView()).get("faces")).isEmpty(),name);
        if(name.equals("Phyrexian Fleshgorger")) assertNotNull(p.get("prototype"));
        assertFalse(GameViewSerializer.cardRef(c.getView()).get("art").toString().isBlank(), name);
    }
    @Test public void classAndSolvedStateAreLive() {
        var cls=card("Wizard Class");cls.setClassLevel(3);assertEquals(presentation(cls).get("classLevel"),3);
        var c=card("Case of the Uneaten Feast");assertEquals(presentation(c).get("solved"),false);
        c.setSolved(true);assertEquals(presentation(c).get("solved"),true);
        c.setSolved(false);assertEquals(presentation(c).get("solved"),false);
    }
    @Test public void roomLocksAreNotInferredFromNameOrColor() {
        var c=card("Dollmaker's Shop // Porcelain Gallery");
        c.setUnlockedRooms(new HashSet<>(Set.of(CardStateName.LeftSplit)));c.updateRooms();
        assertEquals(presentation(c).get("unlockedRooms"),List.of("LeftSplit"));
        c.unlockRoom(player,CardStateName.RightSplit);
        assertEquals(presentation(c).get("unlockedRooms"),List.of("LeftSplit","RightSplit"));
        c.lockRoom(player,CardStateName.LeftSplit);
        assertEquals(presentation(c).get("unlockedRooms"),List.of("RightSplit"));
        assertTrue(Json.write(GameViewSerializer.cardRef(c.getView())).contains("\"unlockedRooms\":[\"RightSplit\"]"));
    }
    @Test public void transformedIdentityAndArtUseTheBackFace() {
        var c=card("Fable of the Mirror-Breaker");c.setState(CardStateName.Backside,true);
        var ref=GameViewSerializer.cardRef(c.getView());
        assertEquals(ref.get("name"),"Reflection of Kiki-Jiki");
        assertTrue(ref.get("art").toString().contains("/back/"),ref.toString());
        assertEquals(presentation(c).get("kind"),"normal");
    }
    @Test public void alternatePlaneswalkerShowsItsOwnStartingLoyalty() {
        var c=card("Valki, God of Lies");
        assertEquals(c.getView().getAlternateState().getLoyalty(),"5");
        var faces=(List<?>)GameViewSerializer.cardRef(c.getView()).get("faces");
        assertEquals(((Map<?,?>)faces.get(0)).get("loyalty"),"5");
    }
    @Test public void hiddenCardNeverIncludesSpecialStructureOrAlternateIdentity() {
        var c=card("Bonecrusher Giant");c.turnFaceDown(true);
        var ref=GameViewSerializer.visibleCardRef(c.getView(),game.getPlayers().get(1).getView());
        assertEquals(ref.get("faceDown"),true);
        for(String key:List.of("faces","presentation","name","rulesText","art","subtypes"))assertFalse(ref.containsKey(key),key);
    }
    private Card token() {
        var paper=forge.StaticData.instance().getAllTokens().getToken("incubator_c_0_0_a_phyrexian","MOM");
        assertNotNull(paper);
        var c=forge.game.card.CardFactory.getCard(paper,player,game);
        player.getZone(ZoneType.Battlefield).add(c);return c;
    }
    @Test public void doubleFacedTokenTracksCurrentFaceAndBothImages() {
        var c=token();var front=GameViewSerializer.cardRef(c.getView());
        assertEquals(presentation(c).get("linked"),"transform");
        assertTrue(front.get("art").toString().contains("art_crop"),front.toString());
        c.setState(CardStateName.Backside,true);var back=GameViewSerializer.cardRef(c.getView());
        assertEquals(back.get("name"),"Phyrexian Token");
        assertTrue(back.get("art").toString().contains("face=back"),back.toString());
    }
    @Test public void selectedSubspellPreservesItsFaceAndLinkedPreview() {
        var split=card("Fire // Ice");split.setState(CardStateName.RightSplit,true);
        assertEquals(GameViewSerializer.cardRef(split.getView()).get("name"),"Ice");
        var ice=GameViewSerializer.cardRef(split.getView());
        assertEquals(ice.get("artHalf"),"right");
        assertEquals(ice.get("art"),GameViewSerializer.resolveImage("Fire // Ice",split.getId()).imgen.replace("/normal/","/art_crop/"));
        assertFalse(ice.containsKey("rulesTextZh")); // blank translations must retain English rules
        var prepare=card("Eccentric Pestfinder");prepare.setState(CardStateName.PreparedSpell,true);
        assertEquals(presentation(prepare).get("linked"),"prepare");
        assertFalse(GameViewSerializer.cardRef(prepare.getView()).get("art").toString().isBlank());
    }
    @Test public void prototypedCreatureKeepsActualCostColorsAndPower() {
        var c=card("Phyrexian Fleshgorger");
        player.getZone(ZoneType.Battlefield).remove(c);
        player.getZone(ZoneType.Hand).add(c);
        var spell=c.getAllSpellAbilities().stream().filter(sa->sa.hasParam("Prototype")).findFirst().orElseThrow();
        spell.setActivatingPlayer(player);c.setSplitStateToPlayAbility(spell);
        c.updateStateForView();
        var ref=GameViewSerializer.cardRef(c.getView());
        assertEquals(ref.get("power"),"3");assertEquals(ref.get("toughness"),"3");
        assertEquals(ref.get("manaCost"),"{1}{B}{B}");assertEquals(ref.get("colors"),List.of("B"));
        assertNotNull(presentation(c).get("prototype"));
    }
    @Test public void exportRealEnginePreviewFixtures() throws Exception {
        List<Object> refs=new ArrayList<>();
        for(Object[] example:families()) {
            var c=card(example[0].toString());refs.add(GameViewSerializer.cardRef(c.getView()));
        }
        refs.add(GameViewSerializer.cardRef(token().getView()));
        Files.writeString(Path.of("target/special-card-fixtures.json"),Json.write(refs));
    }
}
