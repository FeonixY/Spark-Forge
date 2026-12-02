package forge.web;

import java.io.*;
import java.util.*;

/** Cross-language test harness. Only protocol classes are needed; no Forge runtime. */
public final class BattleTransportFixture {
    public static void main(String[] args) throws Exception {
        BattleTransport transport=new BattleTransport();
        try(BufferedReader in=new BufferedReader(new InputStreamReader(System.in,java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while((line=in.readLine())!=null) {
                try {
                    @SuppressWarnings("unchecked") Map<String,Object> input=(Map<String,Object>)Json.parse(line);
                    if(input.containsKey("command")) {
                        byte[] bytes=Base64.getDecoder().decode((String)input.get("command"));
                        System.out.println(Json.write(BattleWire.command(bytes)));continue;
                    }
                    if(input.containsKey("fresh"))transport=new BattleTransport();
                    byte[] bytes=input.containsKey("resync")?transport.resync():transport.encode(input.get("state") instanceof Map?Json.write(input.get("state")):line);
                    System.out.println(bytes==null?"null":"\""+Base64.getEncoder().encodeToString(bytes)+"\"");
                }catch(Exception e){System.out.println(Json.write(Map.of("error",e.toString())));}
            }
        }
    }
}
