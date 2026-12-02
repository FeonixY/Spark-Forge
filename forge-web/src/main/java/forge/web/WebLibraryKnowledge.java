package forge.web;

import com.google.common.eventbus.Subscribe;
import forge.game.GameView;
import forge.game.card.CardView;
import forge.game.event.*;
import forge.game.player.PlayerView;
import forge.game.zone.ZoneType;
import java.util.*;

/** Recipient-scoped exact positions, derived from observations rather than hidden engine order. */
final class WebLibraryKnowledge {
    private record Seat(int viewer, int owner) {}
    private record Reordering(int count, Map<Seat, TreeMap<Integer,Integer>> before) {}
    private final GameView game;
    private final Runnable changed;
    private final Map<Seat, TreeMap<Integer,Integer>> known = new HashMap<>();
    private final Map<Integer, Reordering> reordering = new HashMap<>();
    private final Map<Seat, Map<Integer,String>> handles = new HashMap<>();

    WebLibraryKnowledge(GameView game, Runnable changed) { this.game=game; this.changed=changed; }
    private TreeMap<Integer,Integer> slots(Seat seat) { return known.computeIfAbsent(seat,k->new TreeMap<>()); }
    private void forget(int owner) {
        known.keySet().removeIf(k->k.owner()==owner);
        handles.keySet().removeIf(k->k.owner()==owner);
    }
    private void begin(PlayerView owner, int count) {
        Map<Seat, TreeMap<Integer,Integer>> before=new HashMap<>();
        known.forEach((seat,slots)->{if(seat.owner()==owner.getId())before.put(seat,new TreeMap<>(slots));});
        forget(owner.getId());reordering.put(owner.getId(),new Reordering(count,before));
    }
    private void shift(Seat seat, int position, boolean insertion) {
        TreeMap<Integer,Integer> next=new TreeMap<>();
        slots(seat).forEach((p,id)->{if(insertion)next.put(p>=position?p+1:p,id);else if(p!=position)next.put(p>position?p-1:p,id);});
        known.put(seat,next);
    }
    private static boolean face(CardView card, ZoneType zone, PlayerView viewer) {
        if(card==null||viewer==null||zone==null||card.isFaceDown()&&!card.canFaceDownBeShownTo(viewer))return false;
        // LKI views can have no zone. canBeShownTo() treats that as public, which is unsafe here.
        return switch(zone) {
            case Battlefield, Graveyard, Stack, Exile, Command, Ante -> true;
            case Hand, Sideboard -> viewer.equals(card.getController())||card.mayPlayerLook(viewer);
            default -> card.mayPlayerLook(viewer);
        };
    }
    synchronized boolean knowsOrigin(PlayerView viewer, GameEventCardChangeZone e) {
        if(e.from()==null||e.from().player()==null||e.from().zoneType()!=ZoneType.Library
                ||!e.libraryOriginKnown()||e.libraryOriginPosition()==null)return false;
        return Objects.equals(slots(new Seat(viewer.getId(),e.from().player().getId()))
                .get(e.libraryOriginPosition()),e.card().getId());
    }
    @Subscribe public synchronized void receive(GameEvent event) {
        if(event instanceof GameEventLibraryPositionsKnown e) {
            if(!reordering.containsKey(e.owner().getId()))
                e.cards().forEach((pos,card)->{if(pos>=0&&!card.isFaceDown())slots(new Seat(e.viewer().getId(),e.owner().getId())).put(pos,card.getId());});
        } else if(event instanceof GameEventScry e) {
            begin(e.player(),e.toTop()+e.toBottom());
        } else if(event instanceof GameEventLibraryReordering e) {
            begin(e.owner(),e.count());
        } else if(event instanceof GameEventLibraryArranged e) {
            Reordering operation=reordering.remove(e.owner().getId());
            // A shuffle/restart during resolution cancels this operation's authority.
            if(operation==null)return;
            int looked=e.lookedCount(),size=e.owner().getZoneSize(ZoneType.Library);
            if(operation!=null)for(var entry:operation.before().entrySet()) {
                TreeMap<Integer,Integer> next=slots(entry.getKey());
                entry.getValue().forEach((pos,id)->{
                    if(pos>=looked)next.put(pos-looked+e.top().size(),id);
                    // A single inspected card has no private ordering or subset ambiguity.
                    else if(looked==1) {
                        if(e.top().size()==1)next.put(0,id);
                        else if(e.bottom().size()==1)next.put(size-1,id);
                    }
                });
            }
            if(e.viewer()==null){changed.run();return;}
            TreeMap<Integer,Integer> next=slots(new Seat(e.viewer().getId(),e.owner().getId()));
            for(int i=0;i<e.top().size();i++)next.put(i,e.top().get(i).getId());
            for(int i=0;i<e.bottom().size();i++)next.put(size-e.bottom().size()+i,e.bottom().get(i).getId());
        } else if(event instanceof GameEventCardChangeZone e) {
            boolean from=e.from()!=null&&e.from().zoneType()==ZoneType.Library;
            boolean to=e.to()!=null&&e.to().zoneType()==ZoneType.Library;
            if(!from&&!to)return;
            for(PlayerView viewer:game.getPlayers()) {
                if(from&&e.from().player()!=null&&!reordering.containsKey(e.from().player().getId())) {
                    Seat seat=new Seat(viewer.getId(),e.from().player().getId());
                    Integer pos=e.libraryOriginPosition();
                    if(!e.libraryOriginKnown()) {
                        // A publicly identified departure may be located in this viewer's own memory.
                        // A secret choice must never be correlated with the actual departing engine id.
                        pos=null;
                        if(!e.destinationHidden()&&(e.originViewers().contains(viewer)||face(e.originCard(),e.from().zoneType(),viewer)||face(e.destinationCard(),e.to()==null?null:e.to().zoneType(),viewer)
                                ||e.identityViewers().contains(viewer)))
                            for(var item:slots(seat).entrySet())if(item.getValue()==e.card().getId()){pos=item.getKey();break;}
                    }
                    if(pos!=null&&pos>=0)shift(seat,pos,false);else known.remove(seat);
                }
                if(to&&e.to().player()!=null&&!reordering.containsKey(e.to().player().getId())) {
                    Seat seat=new Seat(viewer.getId(),e.to().player().getId());
                    Integer pos=e.libraryDestinationPosition();
                    if(e.libraryDestinationKnown()&&pos!=null&&pos>=0) {
                        shift(seat,pos,true);
                        if(!e.destinationHidden()&&(e.originViewers().contains(viewer)||face(e.originCard(),e.from()==null?null:e.from().zoneType(),viewer)||e.identityViewers().contains(viewer)))
                            slots(seat).put(pos,e.card().getId());
                    } else known.remove(seat);
                }
            }
        } else if(event instanceof GameEventLibraryOrderUnknown e) {
            forget(e.owner().getId());reordering.remove(e.owner().getId());
        } else if(event instanceof GameEventShuffle e) {
            forget(e.player().getId());reordering.remove(e.player().getId());
        } else if(event instanceof GameEventGameStarted||event instanceof GameEventGameRestarted) {
            known.clear();reordering.clear();handles.clear();
        } else return;
        changed.run();
    }

    @SuppressWarnings("unchecked") synchronized void enrich(Map<String,Object> root,PlayerView viewer) {
        if(viewer==null||game.getPlayers()==null)return;
        List<PlayerView> players=new ArrayList<>();game.getPlayers().forEach(players::add);
        List<Map<String,Object>> rows=(List<Map<String,Object>>)(List<?>)root.get("players");
        for(PlayerView owner:players) {
            String ownerId=GameViewSerializer.playerId(owner,players);
            for(Map<String,Object> row:rows)if(ownerId.equals(row.get("id"))) {
                TreeMap<Integer,Map<String,Object>> refs=new TreeMap<>();
                Seat seat=new Seat(viewer.getId(),owner.getId());
                // Continuous rules look permissions expose position. Temporary search permissions do not.
                var library=owner.getCards(ZoneType.Library);if(library==null)continue;
                Map<Integer,Integer> memory=slots(seat);
                int pos=0;
                for(CardView card:library) {
                    boolean authorized=card.mayPlayerLookLibraryPosition(viewer)&&!card.isFaceDown();
                    if(authorized)memory.put(pos,card.getId());
                    // Validate only an already-known slot. Never search for a remembered card's new slot.
                    if(!card.isFaceDown()&&(authorized||Objects.equals(memory.get(pos),card.getId()))) {
                        Map<String,Object> ref=GameViewSerializer.cardRef(card);
                        String handle=handles.computeIfAbsent(seat,k->new HashMap<>()).computeIfAbsent(card.getId(),k->"library:"+UUID.randomUUID());
                        if(String.valueOf(card.getId()).equals(String.valueOf(ref.get("id"))))ref.put("id",handle);
                        ref.put("fid",handle);ref.put("pos",pos);refs.put(pos,ref);
                    }
                    pos++;
                }
                // A bypassed setup/dev move must not let stale identity memory reappear later.
                memory.entrySet().removeIf(entry->!refs.containsKey(entry.getKey()));
                Set<Integer> live=new HashSet<>(memory.values());
                if(handles.containsKey(seat))handles.get(seat).keySet().retainAll(live);
                row.put("libraryKnown",new ArrayList<>(refs.values()));
            }
        }
    }
}
