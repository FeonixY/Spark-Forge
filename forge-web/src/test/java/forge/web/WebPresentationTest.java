package forge.web;

import forge.deck.Deck;
import forge.card.MagicColor;
import forge.game.mana.Mana;
import forge.game.*;
import forge.game.card.Card;
import forge.game.event.*;
import forge.game.player.*;
import forge.game.spellability.*;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.input.InputChooseStartingPlayer;
import forge.model.FModel;
import forge.player.LobbyPlayerHuman;
import forge.player.PlayerControllerHuman;
import forge.trackable.TrackableCollection;
import org.testng.annotations.*;
import com.google.common.collect.HashMultimap;
import forge.game.phase.PhaseType;

import java.util.*;
import static org.testng.Assert.*;

public class WebPresentationTest {
    private Game game;
    private Player player;
    private WebGuiGame gui;
    private WebPresentation history;

    @BeforeClass public void loadCards() { MatchBootstrap.ensureInitialized(); }
    @BeforeMethod public void createGame() {
        var seats = List.of(new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("You")),
                new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerHuman("Opponent")));
        GameRules rules = new GameRules(GameType.Constructed);
        game = new Game(seats, rules, new Match(rules, seats, "Presentation regression"));
        player = game.getPlayers().get(0);
        gui = new WebGuiGame();gui.setGameView(game.getView());
        ((PlayerControllerHuman) player.getController()).setGui(gui);
        history = new WebPresentation(game.getView(), player::getView, () -> {});
    }
    @AfterMethod public void close() { gui.stop(); }

    @Test public void capturesOrderedManaCastResolutionAndRemovalWithoutMovingCards() {
        Card forest=add("Forest", player, ZoneType.Battlefield);
        Card bear=add("Grizzly Bears", player, ZoneType.Stack);
        SpellAbility spell=bear.getSpellAbilities().get(0);spell.setActivatingPlayer(player);
        var stack=new SpellAbilityStackInstance(spell);
        history.receive(new GameEventCardTapped(forest,true));
        history.receive(new GameEventSpellAbilityCast(spell,stack,0));
        history.receive(new GameEventSpellResolved(spell,false));
        history.receive(new GameEventSpellRemovedFromStack(spell.getView()));
        var events=events();
        assertEquals(events.stream().map(e->e.get("kind")).toList(),List.of("tap","cast","resolve","leaveStack"));
        assertEquals(events.stream().map(e->e.get("sequence")).toList(),List.of(1L,2L,3L,4L));
        assertEquals(events.get(1).get("abilityId"),events.get(2).get("abilityId"));
        assertEquals(events.get(1).get("player"),"p1");
        assertEquals(bear.getZone().getZoneType(),ZoneType.Stack);
        assertFalse(forest.isTapped(),"Presentation must never execute payment");
    }
    @Test public void eventCardValuesAreFrozenWhenTheEventOccurs() {
        Card forest=add("Forest",player,ZoneType.Battlefield);forest.setTapped(true);
        history.receive(new GameEventCardTapped(forest,true));
        var before=history.snapshot();forest.setTapped(false);
        assertEquals(((Map<?,?>)events().get(0).get("card")).get("tapped"),true);
        assertEquals(before,history.snapshot(),"Sending again must not consume or mutate history");
    }
    @Test public void activatedAbilitiesKeepTheirOwnStackIdentityAndDoNotBecomeSpellsInHistory() {
        Card tome=add("Jayemdae Tome",player,ZoneType.Battlefield);
        var ability=tome.getSpellAbilities().stream().filter(sa->!sa.isSpell()).findFirst().orElseThrow();ability.setActivatingPlayer(player);
        var first=new SpellAbilityStackInstance(ability);var second=new SpellAbilityStackInstance(ability.copy());
        history.receive(new GameEventSpellAbilityCast(ability,first,0));
        history.receive(new GameEventSpellAbilityCast(second.getSpellAbility(),second,1));
        history.receive(new GameEventSpellResolved(ability,false));
        history.receive(new GameEventSpellRemovedFromStack(ability.getView()));
        var events=events();assertEquals(events.size(),4);
        assertEquals(events.get(0).get("stackKind"),"activated");assertNotEquals(events.get(0).get("stackId"),events.get(1).get("stackId"));
        for(var event:events)assertEquals(event.get("isSpell"),false);
        assertEquals(tome.getZone().getZoneType(),ZoneType.Battlefield);
    }
    @Test public void nonbasicSourceUsesActualProducedColorsAndPreservesQuantity() {
        Card tower=add("Command Tower",player,ZoneType.Battlefield);
        player.getManaPool().addManaNoEvent(new Mana(MagicColor.GREEN,tower,null,player));
        player.getManaPool().addManaNoEvent(new Mana(MagicColor.GREEN,tower,null,player));
        player.getManaPool().addManaNoEvent(new Mana(MagicColor.BLUE,tower,null,player));
        history.receive(new GameEventManaPool(player,EventValueChangeType.Added,Set.of(MagicColor.Color.GREEN,MagicColor.Color.BLUE)));
        assertEquals(events().size(),1);
        assertEquals(events().get(0).get("kind"),"mana");
        var colors=(List<?>)events().get(0).get("mana");
        assertEquals(Collections.frequency(colors,"G"),2);
        assertEquals(Collections.frequency(colors,"U"),1);
        assertEquals(((Map<?,?>)events().get(0).get("card")).get("fid"),String.valueOf(tower.getId()));
        assertEquals(player.getManaPool().getAmountOfColor(MagicColor.GREEN),2,"Observing must not spend mana");
        history.receive(new GameEventManaPool(player,EventValueChangeType.Added,Set.of(MagicColor.Color.GREEN)));
        assertEquals(events().size(),1,"Repeated notifications must not duplicate an existing unit");
    }
    @Test public void sourcesAreSeparateAndColorlessIsExplicit() {
        Card wastes=add("Wastes",player,ZoneType.Battlefield),forest=add("Forest",player,ZoneType.Battlefield);
        player.getManaPool().addManaNoEvent(new Mana(MagicColor.COLORLESS,wastes,null,player));
        player.getManaPool().addManaNoEvent(new Mana(MagicColor.GREEN,forest,null,player));
        history.receive(new GameEventManaPool(player,EventValueChangeType.Added,Set.of(MagicColor.Color.COLORLESS,MagicColor.Color.GREEN)));
        assertEquals(events().size(),2);
        assertEquals(events().stream().map(e->e.get("mana")).toList().stream().flatMap(c->((List<?>)c).stream()).collect(java.util.stream.Collectors.toSet()),Set.of("C","G"));
        assertNotEquals(events().get(0).get("card"),events().get(1).get("card"));
    }
    @Test public void existingPoolDoesNotReplayWhenObserverIsAttached() {
        Card land=add("Forest",player,ZoneType.Battlefield);
        player.getManaPool().addManaNoEvent(new Mana(MagicColor.GREEN,land,null,player));
        history=new WebPresentation(game.getView(),player::getView,()->{});
        history.receive(new GameEventManaPool(player,EventValueChangeType.Added,Set.of(MagicColor.Color.GREEN)));
        assertTrue(events().isEmpty());
        player.getManaPool().addManaNoEvent(new Mana(MagicColor.GREEN,land,null,player));
        history.receive(new GameEventManaPool(player,EventValueChangeType.Added,Set.of(MagicColor.Color.GREEN)));
        assertEquals(events().size(),1);assertEquals(events().get(0).get("mana"),List.of("G"));
    }
    @Test public void hiddenOpponentCardsDoNotEnterPresentationHistory() {
        Card secret=add("Grizzly Bears",game.getPlayers().get(1),ZoneType.Hand);
        assertFalse(secret.getView().canBeShownTo(player.getView()));
        history.receive(new GameEventCardTapped(secret,true));
        assertTrue(events().isEmpty());
    }
    @Test public void historyIsBoundedAndKeepsMonotonicSequence() {
        Card land=add("Forest",player,ZoneType.Battlefield);
        for(int i=0;i<140;i++)history.receive(new GameEventCardTapped(land,true));
        assertEquals(events().size(),140,"Unsent events must survive a coalesced push");
        assertEquals(events().get(0).get("sequence"),1L);
        assertEquals(history.snapshot().get("sequence"),140L);
        history.acknowledge(140);
        assertEquals(events().size(),128);assertEquals(events().get(0).get("sequence"),13L);
    }
    @Test public void untapsAreNotReplayedAsPaymentsAndLandPlaysHaveTheirOwnEvent() {
        Card land=add("Forest",player,ZoneType.Battlefield);
        history.receive(new GameEventCardTapped(land,false));
        history.receive(new GameEventLandPlayed(player.getView(),land.getView()));
        assertEquals(events().size(),1);assertEquals(events().get(0).get("kind"),"land");
    }
    @Test public void combatDeclarationsPreserveAllPairsWithoutChangingRulesState() {
        Card attacker=add("Grizzly Bears",player,ZoneType.Battlefield);
        Player opponent=game.getPlayers().get(1);
        Card first=add("Grizzly Bears",opponent,ZoneType.Battlefield),second=add("Grizzly Bears",opponent,ZoneType.Battlefield);
        var attacks=HashMultimap.<GameEntityView,forge.game.card.CardView>create();attacks.put(opponent.getView(),attacker.getView());
        var blocks=HashMultimap.<forge.game.card.CardView,forge.game.card.CardView>create();blocks.put(attacker.getView(),first.getView());blocks.put(attacker.getView(),second.getView());
        history.receive(new GameEventAttackersDeclared(player.getView(),attacks));
        history.receive(new GameEventBlockersDeclared(opponent.getView(),Map.of(opponent.getView(),blocks)));
        assertEquals(events().stream().map(e->e.get("kind")).toList(),List.of("attacker","blocker","blocker"));
        assertEquals(events().get(0).get("defender"),"p2");
        assertEquals(events().subList(1,3).stream().map(e->e.get("attackerId")).toList(),List.of(String.valueOf(attacker.getId()),String.valueOf(attacker.getId())));
        assertFalse(attacker.isTapped());assertNull(game.getCombat());
    }
    @Test public void onlyActualCombatDamageProducesCollisionEvents() {
        Card attacker=add("Grizzly Bears",player,ZoneType.Battlefield);
        Player opponent=game.getPlayers().get(1);Card blocker=add("Grizzly Bears",opponent,ZoneType.Battlefield);
        var normal=new GameEventCardDamaged(blocker.getView(),attacker.getView(),2,GameEventCardDamaged.DamageType.Normal);
        assertFalse(normal.combat(),"Existing event callers remain non-combat by default");
        history.receive(normal);
        history.receive(new GameEventPlayerDamaged(opponent.getView(),attacker.getView(),2,false,false));
        history.receive(new GameEventPlayerDamaged(opponent.getView(),attacker.getView(),0,true,false));
        assertTrue(events().isEmpty());
        history.receive(new GameEventCardDamaged(blocker.getView(),attacker.getView(),2,GameEventCardDamaged.DamageType.Deathtouch,true));
        history.receive(new GameEventPlayerDamaged(opponent.getView(),attacker.getView(),1,true,true));
        assertEquals(events().size(),2);
        assertEquals(events().get(0).get("target"),"card:"+blocker.getId());assertEquals(events().get(0).get("damageType"),"Deathtouch");
        assertEquals(events().get(1).get("target"),"p2");assertEquals(events().get(1).get("infect"),true);
        assertEquals(opponent.getLife(),20);assertEquals(blocker.getDamage(),0,"Observing damage must not apply it");
    }
    @Test public void damageHistoryRetainsItsPhaseAndHidesPrivateCardTargets() {
        Card source=add("Grizzly Bears",player,ZoneType.Battlefield);
        Player opponent=game.getPlayers().get(1);Card hidden=add("Grizzly Bears",opponent,ZoneType.Hand);
        history.receive(new GameEventCardDamaged(hidden.getView(),source.getView(),1,GameEventCardDamaged.DamageType.Normal,true));
        assertTrue(events().isEmpty());
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_FIRST_STRIKE_DAMAGE,player);
        history.receive(new GameEventPlayerDamaged(opponent.getView(),source.getView(),1,true,false));
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DAMAGE,player);
        history.receive(new GameEventPlayerDamaged(opponent.getView(),source.getView(),2,true,false));
        assertEquals(events().get(0).get("damageStep"),"COMBAT_FIRST_STRIKE_DAMAGE");assertEquals(events().get(1).get("damageStep"),"COMBAT_DAMAGE");
    }
    @Test public void replacementGameUsesANewStream() {
        var next=new WebPresentation(game.getView(),player::getView,()->{});
        assertNotEquals(next.snapshot().get("streamId"),history.snapshot().get("streamId"));
        assertEquals(next.snapshot().get("sequence"),0L);
        assertEquals(next.snapshot().get("manaEvents"),true);
    }
    @Test public void targetIdentitySurvivesEvenWhenTheStackAlreadyResolved() {
        Card bolt=add("Lightning Bolt",player,ZoneType.Stack);
        SpellAbility spell=bolt.getSpellAbilities().get(0);spell.setActivatingPlayer(player);
        spell.getTargets().add(game.getPlayers().get(1));
        history.receive(new GameEventSpellAbilityCast(spell,new SpellAbilityStackInstance(spell),0));
        assertEquals(events().get(0).get("targets"),List.of(Map.of("kind","player","player","p2","name","Opponent")));
    }
    @Test public void guiObservesTheGameOnceAndPublishesItsEvents() {
        TrackableCollection<forge.game.player.PlayerView> views=new TrackableCollection<>();views.add(player.getView());gui.openView(views);
        gui.setGameView(game.getView());
        Card land=add("Forest",player,ZoneType.Battlefield);
        game.fireEvent(new GameEventCardTapped(land,true));
        Map<?,?> root=(Map<?,?>)Json.parse(gui.buildJson());Map<?,?> journal=(Map<?,?>)root.get("presentation");
        assertEquals(((Number)journal.get("sequence")).longValue(),1L);
        assertEquals(((List<?>)journal.get("events")).size(),1);
        gui.setGameView(null);assertFalse(((Map<?,?>)Json.parse(gui.buildJson())).containsKey("presentation"));
    }
    @Test public void playChoiceRetainsConfirmationSemantics() {
        var input=new InputChooseStartingPlayer((PlayerControllerHuman)player.getController(),"Play or draw?","Play","Draw",true);
        assertTrue(input.isFirstGame());input.selectButtonOK();assertTrue(input.getResult());
    }
    @Test public void drawChoiceAndPreviousLossRetainConfirmationSemantics() {
        var input=new InputChooseStartingPlayer((PlayerControllerHuman)player.getController(),"Play or draw?","Play","Draw",false);
        assertFalse(input.isFirstGame());input.selectButtonCancel();assertFalse(input.getResult());
    }
    @Test public void floatingManaAffordabilityChecksNeverReplayProduction() {
        game.setAge(GameStage.Play);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1,player);
        game.getPhaseHandler().onStackResolved();
        Card forest=add("Forest",player,ZoneType.Battlefield);
        forest.setTapped(true);
        Card elf=add("Llanowar Elves",player,ZoneType.Hand);
        Card bear=add("Grizzly Bears",player,ZoneType.Hand);
        var mana=new Mana(MagicColor.GREEN,forest,null,player);
        game.subscribeToEvents(history);
        player.getManaPool().addMana(mana);
        long sequence=((Number)history.snapshot().get("sequence")).longValue();
        assertEquals(sequence,1L,"The actual tap produces exactly one mana event");
        for(int i=0;i<8;i++) {
            assertTrue(WebCardDisplay.canCastNow(elf,player),"Pool fully pays G");
            assertFalse(WebCardDisplay.canCastNow(bear,player),"Pool cannot fully pay 1G");
            assertSame(player.getManaPool().iterator().next(),mana);
            assertEquals(player.getManaPool().totalMana(),1);
        }
        assertEquals(((Number)history.snapshot().get("sequence")).longValue(),sequence,
                "UI affordability simulation must not emit remove/refund production events");
        player.getManaPool().removeMana(mana);
        player.getManaPool().addMana(mana);
        assertEquals(((Number)history.snapshot().get("sequence")).longValue(),sequence+1,
                "A real refund still emits an event");
    }
    @SuppressWarnings("unchecked") private List<Map<String,Object>> events() {
        return (List<Map<String,Object>>)history.snapshot().get("events");
    }
    private Card add(String name,Player owner,ZoneType zone) {
        Card card=Card.fromPaperCard(FModel.getMagicDb().getCommonCards().getCard(name),owner);
        card.setGameTimestamp(game.getNextTimestamp());
        if(zone==ZoneType.Stack)game.getStackZone().add(card);else owner.getZone(zone).add(card);
        return card;
    }
}
