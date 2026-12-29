package com.recsys.ad.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.ad.*;
import com.recsys.common.ad.VersionedAdCatalogEvent.*;
import com.recsys.common.ad.pilot.CampaignBook;
import com.recsys.common.ad.pilot.CampaignBook.*;

import java.time.Instant;
import java.util.*;

/** 独立目录范围，手工注入与权威投影同格式的字节，便于测试过期、改版和撤权。 */
final class CampaignPilotFixture {
    final UUID source=UUID.randomUUID();
    final PilotFixture f;
    final CampaignProjection books;
    final ObjectMapper json=new ObjectMapper().findAndRegisterModules();

    CampaignPilotFixture(PilotFixture f) {
        this.f=f;
        books=new CampaignProjection(f.store,source);
        f.jdbc.execute("TRUNCATE catalog_projection,catalog_projection_control");
        f.jdbc.update("INSERT INTO catalog_projection_control VALUES(true,?,'RUNNING',clock_timestamp()+interval '5 minutes',NULL)",source.toString());
    }

    static void catalog(org.springframework.jdbc.core.JdbcTemplate jdbc) {
        jdbc.execute("""
                CREATE TABLE catalog_projection_control(singleton boolean PRIMARY KEY,source_id text,state text,
                    lease_until timestamptz,error_code text);
                CREATE TABLE catalog_projection(ad_id bigint PRIMARY KEY,source_id text,aggregate_version bigint,
                    digest text,payload bytea,item_id bigint,deleted boolean)
                """);
    }

    void ad(long version,boolean active) throws Exception {ad(version,active,Charge.CPC);}

    void ad(long version,boolean active,Charge charge) throws Exception {
        var now=Instant.ofEpochMilli(f.time.get());
        var e=new VersionedAdCatalogEvent(1,CatalogEventType.AD_SNAPSHOT,source,1,VersionedAdCatalogEvent.TOPOLOGY,
                CatalogEventCodec.eventId(source,18,version),18,f.advertiser,version,1,UUID.randomUUID(),now,now,
                Lifecycle.PRESENT,active,new Ad(42,"title","/ad",1,active?"active":"paused","approved",null,charge.name(),charge==Charge.CPA?1d:null,null),
                "active",List.of(new Bidword(13,"movie","EXACT",5,"CPC")),List.of(),
                new Embedding(EmbeddingState.UNKNOWN,42L,null,null,now,EmbeddingReason.MISSING),true,null);
        CatalogEventCodec.validate(e);
        var body=json.writeValueAsBytes(e);
        f.jdbc.update("""
                INSERT INTO catalog_projection VALUES(18,?,?,?,?,42,false)
                ON CONFLICT(ad_id) DO UPDATE SET aggregate_version=excluded.aggregate_version,digest=excluded.digest,payload=excluded.payload
                """,source.toString(),version,CatalogEventCodec.digest(body),body);
    }

    PublisherMessage message(long version,Charge charge,State state,String account,String plan,String group) throws Exception {
        var id=UUID.randomUUID();
        var b=new CampaignBook(f.scope,source,f.advertiser,version,id,1,account,true,
                List.of(new Campaign(11,"计划",Objective.TRAFFIC,1,253402300799000L,"Asia/Shanghai",plan,state,version)),
                List.of(new Group(21,11,"组",null,charge,0,24,group,State.ACTIVE,version)),
                List.of(new Binding(18,21,42,3,1)));
        var bytes=json.writeValueAsBytes(b);
        return new PublisherMessage(f.scope,source,f.advertiser,version,id,CatalogEventCodec.digest(bytes),bytes);
    }
}
