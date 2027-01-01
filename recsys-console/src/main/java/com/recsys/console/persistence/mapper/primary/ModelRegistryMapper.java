package com.recsys.console.persistence.mapper.primary;

import java.util.*;

/** 版本清单只读。控制台只能变更核对阶段及追加命令回执。 */
public interface ModelRegistryMapper {
    record Key(String scope,String kind,String resource,String version) {}
    record Entry(String resource,String version,String strategy,String target,String state,long revision,
                 String digest,String manifest,String validator,String reviewer,String approval,String previous,
                 String proof,String policyRef,boolean fresh) {}
    record Receipt(UUID commandId,String actor,String kind,String payload,String state,long revision) {}

    List<Entry> list(String scope,String kind,String cursor,String state,String version,String artifact);
    Entry read(Key key);
    boolean uniqueDigest(Key key,String strategy,String target,String digest);
    boolean referenced(Key key);
    boolean lockScope(String scope);
    Receipt receipt(String scope,UUID command);
    int record(String scope,Receipt receipt);
    List<Entry> lane(Key key,String strategy,String target);
    int change(Key key,long revision,String next,String actor,String previous,String approval,String policyRef);
}
