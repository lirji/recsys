package com.recsys.recengine.personal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.personal.PersonalSession;
import com.recsys.common.personal.Preferences;
import com.recsys.content.Item;
import com.recsys.recengine.rerank.RerankCandidate;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 服务层双设备对照，不将合成会话快照解释为浏览器签发。固定基础分，在正式 PersonalRanking 上核位置。 */
class SessionRankingIT {
    @Test void independentlyRankBothOrdersAndExpire() throws Exception {
        var block=new Preferences.Rule(UUID.randomUUID(),Preferences.Kind.BLOCK_ITEM,"3",0,null,1);
        var prefs=new Preferences.Snapshot(1,1,true,true,true,List.of(block));
        var items=Map.of(1L,new Item(1,"甲","A",List.of(),"",1),
                2L,new Item(2,"乙","B",List.of(),"",1),3L,new Item(3,"丙","A",List.of(),"",1));
        var candidates=List.of(new RerankCandidate(1,.8),new RerankCandidate(2,.83),new RerankCandidate(3,10));
        var evidence=new ArrayList<Object>();
        long base=System.currentTimeMillis();
        for (String device:List.of("AB","BA")) {
            var ref=UUID.randomUUID();
            var points=new ArrayList<PersonalSession.Point>();
            for(String mode:List.of("OFF","MISSING","EMPTY","ACTIVE","DECAY","TURN","EXPIRED","CLOSED")) {
                if(mode.equals("ACTIVE") || mode.equals("TURN")) {
                    int index=points.size();
                    String category=device.substring(index,index+1);
                    points.add(new PersonalSession.Point(category.equals("A")?"1":"2",PersonalSession.category(category),
                            base+120000L*index,true,15000*index,30000*index));
                }
                long now=base+switch(mode){case "DECAY","TURN" -> 120000;case "EXPIRED","CLOSED" -> 420000;default -> 0;};
                boolean active=!mode.equals("CLOSED");
                var state=new PersonalSession.Snapshot(PersonalSession.VERSION,"ISOLATED",ref,points.size()+1,
                        base,base+420000,base+PersonalSession.MAX_MS,active,active?points:List.of());
                var scorer=mode.equals("OFF")?SessionInterestScorer.NONE:
                        SessionInterestScorer.from(mode.equals("MISSING")?null:state,now);
                var ranking=new PersonalRanking(prefs,Set::copyOf,scorer);
                var result=ranking.apply(candidates,items);
                assertEquals(2,result.size());
                assertFalse(result.stream().anyMatch(item -> item.itemId()==3));
                if(device.equals("AB") && mode.equals("ACTIVE")) assertEquals(1L,result.getFirst().itemId());
                if(mode.equals("EXPIRED") || mode.equals("CLOSED"))assertEquals(2L,result.getFirst().itemId());
                evidence.add(Map.of("device",device,"mode",mode,"now",now,"snapshot",state,"ranking",result.stream()
                        .map(item -> List.of(item.itemId(),item.score())).toList()));
            }
        }
        String output=System.getenv("BATCH2_SESSION_OUTPUT");
        if(output!=null)new ObjectMapper().writeValue(Path.of(output).toFile(),evidence);
    }
}
