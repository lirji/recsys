package com.recsys.console.registry;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.feature.FeatureSchema;
import com.recsys.console.registry.ModelRegistryController.Manifest;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.*;

/** 用真实清单协议登记特征和模型，额外版本用于反证摘要过滤。 */
public class RegistryLab {
    public static void seed(JdbcTemplate db, ModelRegistryController registry) throws Exception {
        var schema = new FeatureSchema(FeatureSchema.BASIC.stream().map(k -> new FeatureSchema.Field(
                k,"item","FLOAT",0,0.001,100,10,50,"db","v1","public",List.of())).toList());
        for (String code : List.of("b","c","d")) {
            boolean model = !code.equals("b");
            var hashes = new HashMap<String,String>();
            for (String key : model ? List.of("sample","code","parameters","model","vocabulary","evaluation")
                    : List.of("generation","calculation")) hashes.put(key,code.repeat(64));
            var manifest = new Manifest("owner", List.of("rank"),List.of("engine-a"),schema,
                    model?"rank":"",model?"b":"",model?registry.detail("features","rank","b").row().digest():"",hashes);
            db.update("INSERT INTO ml_version(scope,kind,resource,version,strategy,target,manifest) VALUES('a',?,'rank',?,'dfm','lab',?)",
                    model?"models":"features",code,new ObjectMapper().writeValueAsString(manifest));
        }
    }
}
