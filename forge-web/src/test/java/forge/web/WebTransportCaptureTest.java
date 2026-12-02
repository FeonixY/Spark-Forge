package forge.web;

import forge.deck.Deck;
import forge.game.*;
import forge.game.card.Card;
import forge.game.event.GameEventCardTapped;
import forge.game.player.*;
import forge.game.zone.ZoneType;
import forge.model.FModel;
import forge.player.LobbyPlayerHuman;
import org.testng.annotations.Test;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.testng.Assert.*;

/** Captures the original Forge serializer output beside its actual binary encoding.
 * Replayed and deep-compared by the JS protocol tests, independently of Java's codec. */
public class WebTransportCaptureTest {
    @Test public void serializeBothViewpointsAndEveryPublicZoneWithoutRevealingHiddenCards() throws Exception {
        MatchBootstrap.ensureInitialized();
        var seats=List.of(new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("Alice")),
                new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("Bob")));
        var rules=new GameRules(GameType.Constructed);
        Game game=new Game(seats,rules,new Match(rules,seats,"Transport capture"));
        List<String> lines=new ArrayList<>();
        for(Player owner:game.getPlayers())for(var zone:List.of(ZoneType.Hand,ZoneType.Library,ZoneType.Graveyard,ZoneType.Exile,ZoneType.Command,ZoneType.Battlefield)) {
            Card c=Card.fromPaperCard(FModel.getMagicDb().getCommonCards().getCard(zone==ZoneType.Battlefield?"Forest":"Grizzly Bears"),owner);
            c.setGameTimestamp(game.getNextTimestamp());owner.getZone(zone).add(c);
        }
        for(Player viewer:game.getPlayers()) {
            BattleTransport transport=new BattleTransport();
            WebPresentation journal=new WebPresentation(game.getView(),viewer::getView,()->{});
            for(int i=0;i<40;i++) {
                Card land=viewer.getCardsIn(ZoneType.Battlefield).iterator().next();land.setTapped(i%2==1);
                if(i>0)journal.receive(new GameEventCardTapped(land,true));
                viewer.setLife(20-i,null);
                Map<String,Object> original=GameViewSerializer.toMap(game.getView(),viewer.getView(),"真实局面 "+i,List.of());
                original.put("presentation",journal.snapshot());
                String json=Json.write(original);byte[] wire=transport.encode(json);
                assertNotNull(wire);
                lines.add(Json.write(Map.of("binary",Base64.getEncoder().encodeToString(wire),"expected",Json.parse(json))));
                @SuppressWarnings("unchecked") List<Object> hand=(List<Object>)original.get("hand");assertEquals(hand.size(),1);
                @SuppressWarnings("unchecked") List<Map<String,Object>> players=(List<Map<String,Object>>)original.get("players");
                assertEquals(players.size(),2);
                // Library identities are absent unless the rules explicitly make them visible.
                for(Map<String,Object> p:players)assertFalse(p.containsKey("library"));
                journal.acknowledge(journal.sequence());
            }
            lines.add("{\"newConnection\":true}");
        }
        Path target=Path.of("target","transport-engine.jsonl");Files.createDirectories(target.getParent());
        Files.write(target,lines,StandardCharsets.UTF_8);
    }
}
