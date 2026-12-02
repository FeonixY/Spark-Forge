package forge.web;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Small protobuf wire codec for battle.proto; no generated/runtime code shipped to browsers.
 * Conformance is checked against protobuf.js, independently of this implementation. */
public final class BattleWire {
    private BattleWire() {}
    public record Card(int template, Map<String,Object> dynamic) {}
    public record Patch(List<Object> path, boolean remove, Object value) {}
    public static final class Encoder {
        private final Map<String,Integer> keys = new LinkedHashMap<>();
        public void clear() { keys.clear(); }
        public int keyCount() { return keys.size(); }
        private int key(String name) { return keys.computeIfAbsent(name, k -> keys.size()+1); }
        public byte[] packet(String stream, int sequence, int base, boolean reset,
                Map<Integer,Object> templates, Object snapshot, List<Patch> patches,
                List<Object> events, Object message, int eventStart) {
            int before=keys.size();
            Writer w=new Writer(); w.uint(1,1);
            if (stream!=null) w.string(2,stream);
            w.uint(3,sequence); w.uint(4,base); if(reset) w.uint(5,1);
            for(var t:templates.entrySet()) { Writer d=new Writer();d.uint(1,t.getKey());d.bytes(2,value(t.getValue()));w.bytes(7,d.finish()); }
            if(snapshot!=null) w.bytes(8,value(snapshot));
            for(Patch p:patches) {
                Writer d=new Writer();
                for(Object part:p.path()) { Writer s=new Writer();s.uint(part instanceof String?1:2,part instanceof String?key((String)part):((Number)part).intValue());d.bytes(1,s.finish()); }
                if(p.remove()) d.uint(2,1); else d.bytes(3,value(p.value()));
                w.bytes(9,d.finish());
            }
            for(Object e:events) w.bytes(10,value(e));
            if(message!=null) w.bytes(11,value(message));
            w.uint(12,eventStart);
            // Keys can occur after values on the wire. Both decoders read the envelope first.
            keys.keySet().stream().skip(before).forEach(k->w.string(6,k));
            return w.finish();
        }
        private byte[] value(Object v) {
            Writer w=new Writer();
            if(v==null) w.uint(1,1);
            else if(v instanceof Boolean b) w.uint(2,b?1:0);
            else if(v instanceof Number n) {
                double d=n.doubleValue();
                if(d==Math.rint(d)&&d>=Integer.MIN_VALUE&&d<=Integer.MAX_VALUE) {
                    int i=(int)d;w.uint(8,(i<<1)^(i>>31));
                } else w.number(3,d);
            }
            else if(v instanceof String s) w.string(4,s);
            else if(v instanceof Card c) { Writer d=new Writer();d.uint(1,c.template());d.bytes(2,value(c.dynamic()));w.bytes(7,d.finish()); }
            else if(v instanceof Map<?,?> m) {
                Writer d=new Writer();
                for(var e:m.entrySet()) { Writer entry=new Writer();entry.uint(1,key((String)e.getKey()));entry.bytes(2,value(e.getValue()));d.bytes(1,entry.finish()); }
                w.bytes(5,d.finish());
            } else if(v instanceof List<?> list) { Writer d=new Writer();for(Object e:list)d.bytes(1,value(e));w.bytes(6,d.finish()); }
            else throw new IllegalArgumentException("Unsupported wire value: "+v.getClass());
            return w.finish();
        }
    }
    static final class Writer {
        final ByteArrayOutputStream out=new ByteArrayOutputStream();
        void varint(long n) { do { int b=(int)(n&127);n>>>=7;out.write(n==0?b:b|128); }while(n!=0); }
        void uint(int f,int n) { varint(f<<3);varint(Integer.toUnsignedLong(n)); }
        void string(int f,String s) { bytes(f,s.getBytes(StandardCharsets.UTF_8)); }
        void bytes(int f,byte[] b) { varint((f<<3)|2);varint(b.length);out.writeBytes(b); }
        void number(int f,double n) { varint((f<<3)|1);out.writeBytes(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putDouble(n).array()); }
        byte[] finish() { return out.toByteArray(); }
    }
    /** Commands have a fresh, packet-local dictionary, never the server's state dictionary. */
    @SuppressWarnings("unchecked")
    public static Map<String,Object> command(byte[] bytes) {
        if(bytes.length>2*1024*1024) throw new IllegalArgumentException("Command too large");
        Reader r=new Reader(bytes);List<String> keys=new ArrayList<>();byte[] message=null;int protocol=0;
        while(r.more()) { int tag=r.tag();switch(tag) {
            case 8: protocol=r.uint();break;
            case 50: keys.add(new String(r.bytes(),StandardCharsets.UTF_8));break;
            case 90: if(message!=null)throw new IllegalArgumentException("Duplicate command");message=r.bytes();break;
            default:r.skip(tag);
        }}
        if(protocol!=1||message==null)throw new IllegalArgumentException("Unsupported command protocol");
        Object value=readValue(message,keys,0);
        if(!(value instanceof Map))throw new IllegalArgumentException("Command must be an object");
        return (Map<String,Object>)value;
    }
    private static Object readValue(byte[] bytes,List<String> keys,int depth) {
        if(depth>64)throw new IllegalArgumentException("Command nesting too deep");
        Reader r=new Reader(bytes);Object value=null;boolean found=false;
        while(r.more()) { int tag=r.tag();switch(tag) {
            case 8:r.uint();value=null;found=true;break;
            case 16:value=r.uint()!=0;found=true;break;
            case 25:value=r.number();found=true;break;
            case 64:{int n=r.uint();value=(n>>>1)^-(n&1);found=true;break;}
            case 34:value=new String(r.bytes(),StandardCharsets.UTF_8);found=true;break;
            case 42: {
                Reader o=new Reader(r.bytes());Map<String,Object> m=new LinkedHashMap<>();
                while(o.more()) { int t=o.tag();if(t!=10){o.skip(t);continue;}Reader e=new Reader(o.bytes());int k=0;byte[] v=null;
                    while(e.more()){int et=e.tag();if(et==8)k=e.uint();else if(et==18)v=e.bytes();else e.skip(et);}
                    if(k<1||k>keys.size()||v==null)throw new IllegalArgumentException("Unknown key");
                    m.put(keys.get(k-1),readValue(v,keys,depth+1));
                }value=m;found=true;break;
            }
            case 50: {Reader a=new Reader(r.bytes());List<Object> list=new ArrayList<>();while(a.more()){int t=a.tag();if(t==10)list.add(readValue(a.bytes(),keys,depth+1));else a.skip(t);}value=list;found=true;break;}
            default:r.skip(tag);
        }}
        if(!found)throw new IllegalArgumentException("Value kind missing");return value;
    }
    static final class Reader {
        final byte[] data;int at;
        Reader(byte[] b){data=b;}
        boolean more(){return at<data.length;}
        int uint(){long n=0;for(int shift=0;shift<35;shift+=7){if(!more())throw new IllegalArgumentException("Truncated varint");int b=data[at++]&255;n|=(long)(b&127)<<shift;if((b&128)==0){if(n>0xffffffffL)throw new IllegalArgumentException("Varint overflow");return (int)n;}}throw new IllegalArgumentException("Varint overflow");}
        int tag(){int t=uint();if((t>>>3)==0)throw new IllegalArgumentException("Invalid tag");return t;}
        byte[] bytes(){int n=uint();if(n<0||n>data.length-at)throw new IllegalArgumentException("Truncated bytes");byte[] b=Arrays.copyOfRange(data,at,at+n);at+=n;return b;}
        double number(){if(data.length-at<8)throw new IllegalArgumentException("Truncated number");double n=ByteBuffer.wrap(data,at,8).order(ByteOrder.LITTLE_ENDIAN).getDouble();at+=8;if(!Double.isFinite(n))throw new IllegalArgumentException("Nonfinite number");return n;}
        void skip(int tag){switch(tag&7){case 0:for(int i=0;i<10;i++){if(!more())throw new IllegalArgumentException("Truncated field");if((data[at++]&128)==0)return;}throw new IllegalArgumentException("Varint overflow");case 1:advance(8);break;case 2:advance(uint());break;case 5:advance(4);break;default:throw new IllegalArgumentException("Invalid wire type");}}
        void advance(int n){if(n<0||n>data.length-at)throw new IllegalArgumentException("Truncated field");at+=n;}
    }
}
