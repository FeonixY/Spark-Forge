package forge.web;

import java.util.*;

/** Per-viewer, per-socket lossless snapshot/delta projection. Never caches another viewer's data. */
public final class BattleTransport {
    private static final Set<String> STATIC=Set.of("name","zh","typeLine","typeLineZh","rulesText","rulesTextZh","printedManaCost","img","imgen","art");
    private final BattleWire.Encoder encoder=new BattleWire.Encoder();
    private final Map<Map<String,Object>,Integer> catalog=new LinkedHashMap<>();
    private final Map<Integer,Object> added=new LinkedHashMap<>();
    private Object previous;
    private String stream=UUID.randomUUID().toString(),eventStream;
    private int sequence,eventSequence;
    private int eventStart;
    private Map<String,Object> latest;
    private Map<String,Object> displayMessage;

    public synchronized byte[] resync() {
        reset();
        if(displayMessage!=null) {
            Object message=normalize(displayMessage);
            return encoder.packet(stream,0,0,true,added,null,List.of(),List.of(),message,0);
        }
        return latest==null?null:encode(latest);
    }
    private void reset() {
        encoder.clear();catalog.clear();added.clear();previous=null;sequence=0;
        stream=UUID.randomUUID().toString();eventStream=null;eventSequence=0;eventStart=0;
    }
    public synchronized byte[] encode(String json) {
        @SuppressWarnings("unchecked") Map<String,Object> value=(Map<String,Object>)Json.parse(json);
        return encode(value);
    }
    @SuppressWarnings("unchecked")
    public synchronized byte[] encode(Map<String,Object> raw) {
        // Dictionary growth is bounded over long BO3/replay sessions. A new stream is self-contained.
        if(raw.containsKey("players")&&(catalog.size()>2048||encoder.keyCount()>8192))reset();
        if(raw.containsKey("players")&&previous==null&&encoder.keyCount()>0)reset();
        added.clear();
        if(!raw.containsKey("players")) {
            if(Set.of("sideboard","waiting","opponent_left","you_left","error").contains(String.valueOf(raw.get("status"))))displayMessage=raw;
            Object message=normalize(raw);
            return encoder.packet(stream,sequence,sequence,false,added,null,List.of(),List.of(),message,0);
        }
        latest=raw;
        displayMessage=null;
        Map<String,Object> state=new LinkedHashMap<>(raw);
        List<Object> fresh=new ArrayList<>();int start=0;
        if(raw.get("presentation") instanceof Map<?,?> p) {
            Map<String,Object> journal=new LinkedHashMap<>((Map<String,Object>)p);
            String id=String.valueOf(p.get("streamId"));
            if(!Objects.equals(id,eventStream)){eventStream=id;eventSequence=0;}
            List<Object> events=(List<Object>)p.get("events");
            if(events!=null&&!events.isEmpty())start=((Number)((Map<?,?>)events.get(0)).get("sequence")).intValue();
            if(events!=null)for(Object event:events) {
                int n=((Number)((Map<?,?>)event).get("sequence")).intValue();
                if(n>eventSequence)fresh.add(normalize(event));
            }
            eventSequence=p.get("sequence") instanceof Number n?n.intValue():0;
            journal.put("events",List.of());state.put("presentation",journal);
        } else {eventStream=null;eventSequence=0;}
        Object next=normalize(state);
        List<BattleWire.Patch> patches=new ArrayList<>();
        boolean full=previous==null;
        if(!full)diff(previous,next,new ArrayList<>(),patches);
        // Exact duplicates contain no new information and need no frame or sequence increment.
        if(!full&&patches.isEmpty()&&fresh.isEmpty()&&start==eventStart)return null;
        int base=sequence++;
        byte[] bytes=encoder.packet(stream,sequence,base,full,added,full?next:null,patches,fresh,null,start);
        previous=next;
        eventStart=start;
        return bytes;
    }
    private Object normalize(Object value) {
        if(value instanceof Map<?,?> map) {
            Map<String,Object> result=new LinkedHashMap<>();
            for(var e:map.entrySet()) result.put((String)e.getKey(),normalize(e.getValue()));
            if(map.containsKey("fid")&&map.containsKey("name")) {
                Map<String,Object> fixed=new LinkedHashMap<>();
                for(String key:STATIC)if(result.containsKey(key))fixed.put(key,result.remove(key));
                Integer id=catalog.get(fixed);
                if(id==null){id=catalog.size()+1;catalog.put(fixed,id);added.put(id,fixed);}
                return new BattleWire.Card(id,result);
            }
            return result;
        }
        if(value instanceof List<?> list){List<Object> result=new ArrayList<>();for(Object v:list)result.add(normalize(v));return result;}
        return value;
    }
    private static void diff(Object old,Object next,List<Object> path,List<BattleWire.Patch> out) {
        if(Objects.equals(old,next))return;
        if(old instanceof Map<?,?> a&&next instanceof Map<?,?> b) {
            for(Object key:a.keySet())if(!b.containsKey(key))out.add(new BattleWire.Patch(child(path,key),true,null));
            for(var e:b.entrySet()) {
                List<Object> p=child(path,e.getKey());
                if(!a.containsKey(e.getKey()))out.add(new BattleWire.Patch(p,false,e.getValue()));
                else diff(a.get(e.getKey()),e.getValue(),p,out);
            }
        } else if(old instanceof List<?> a&&next instanceof List<?> b&&a.size()==b.size()) {
            for(int i=0;i<b.size();i++)diff(a.get(i),b.get(i),child(path,i),out);
        } else out.add(new BattleWire.Patch(new ArrayList<>(path),false,next));
    }
    private static List<Object> child(List<Object> path,Object key){List<Object> p=new ArrayList<>(path);p.add(key);return p;}
}
