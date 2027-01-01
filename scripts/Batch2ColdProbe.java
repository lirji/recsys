package com.recsys.recengine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.content.ItemCatalogReader;
import com.recsys.content.DbItemCatalogReader;
import com.recsys.content.persistence.mapper.ItemCatalogMapper;
import com.recsys.recall.RecallProperties;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import java.lang.reflect.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** 专项 08 独立 JVM。仅连接本次临时库，读取生产 Mapper XML，锁等待发生在 PostgreSQL。 */
public final class Batch2ColdProbe {
    public static void main(String[] args) throws Exception {
        String mode=args[0], sample=args[1];
        String url="jdbc:postgresql://127.0.0.1:"+Integer.parseInt(System.getenv("PGPORT"))+
                "/postgres?connectTimeout=2&socketTimeout=9&currentSchema=rx_cold";
        var source=new UnpooledDataSource("org.postgresql.Driver",url,"postgres",System.getenv("PGPASSWORD"));
        var config=new Configuration(new Environment("probe",new JdbcTransactionFactory(),source));
        for (String name : List.of("ItemMapper","ItemCatalogMapper")) {
            String path="mapper/content/primary/"+name+".xml";
            try (var stream=Batch2ColdProbe.class.getClassLoader().getResourceAsStream(path)) {
                new XMLMapperBuilder(stream,config,path,config.getSqlFragments()).parse();
            }
        }
        var factory=new SqlSessionFactoryBuilder().build(config);
        var reads=new AtomicInteger();
        var active=new AtomicInteger();
        var peak=new AtomicInteger();
        var catalog=(ItemCatalogReader)Proxy.newProxyInstance(Batch2ColdProbe.class.getClassLoader(),
                new Class<?>[]{ItemCatalogReader.class},(proxy,method,values)->{
                    reads.incrementAndGet();
                    peak.accumulateAndGet(active.incrementAndGet(),Math::max);
                    try (var session=factory.openSession()) {
                        return method.invoke(new DbItemCatalogReader(session.getMapper(ItemCatalogMapper.class)),values);
                    } finally {active.decrementAndGet();}
                });
        var gate=new ColdCatalogInitialization(catalog,new RecallProperties(),mode.equals("initialize"),mode.equals("require"));
        var record=new LinkedHashMap<String,Object>();
        record.put("mode",mode);
        record.put("sample",sample);
        record.put("pid",ProcessHandle.current().pid());
        try (var lock=source.getConnection(); var statement=lock.createStatement()) {
            lock.setAutoCommit(false);
            if (sample.equals("timeout")) statement.execute("LOCK TABLE item IN ACCESS EXCLUSIVE MODE");
            long start=System.nanoTime();
            gate.afterSingletonsInstantiated();
            var health=gate.health();
            record.put("elapsedMs",(System.nanoTime()-start)/1000000);
            record.put("state",health.getDetails().get("catalog"));
            record.put("health",health.getStatus().toString());
            for (int i=0;i<20;i++) gate.health();
            record.put("reads",reads.get());
            record.put("peak",peak.get());
            lock.rollback();
        }
        // 等迟到查询实际退出，再检查超时状态未回写。
        long deadline=System.nanoTime()+10_000_000_000L;
        while (active.get()!=0 && System.nanoTime()<deadline) Thread.sleep(10);
        record.put("active",active.get());
        record.put("settled",gate.health().getDetails().get("catalog"));
        if (!sample.equals("missing") && gate.health().getStatus().getCode().equals("UP")) {
            var quota=new RecallProperties().getQuota();
            for (String field:List.of("first","second")) {
                var values=catalog.coldStartByCategory(quota.getColdPerCategory(),quota.getCold());
                record.put(field,values.stream().map(ItemCatalogReader.ColdItem::itemId).toList());
            }
        }
        Files.writeString(Path.of(args[2]),new ObjectMapper().writeValueAsString(record),
                java.nio.file.StandardOpenOption.CREATE_NEW);
    }
}
