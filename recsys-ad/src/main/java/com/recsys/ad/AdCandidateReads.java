package com.recsys.ad;

import com.pgvector.PGvector;
import com.recsys.ad.persistence.mapper.addb.*;
import com.recsys.ad.persistence.mapper.derived.AdUserEmbeddingMapper;
import com.recsys.common.ad.*;
import io.micrometer.core.instrument.MeterRegistry;
import javax.sql.DataSource;
import java.time.Instant;
import java.util.*;

/** 有截止的纯读路径与旧 AdRepository 分开，避免共享连接、无期限锁或吞错后变成合法空集。 */
public final class AdCandidateReads implements AutoCloseable {
    final AdReadPool ads,derived;
    final int redisMs;

    AdCandidateReads(DataSource owner,DataSource users,AdProperties.Lanes config,MeterRegistry metrics) throws Exception {
        redisMs=config.getRedisMs();
        ads=new AdReadPool(owner,"addb",config.getConnections()-1,config.getSqlMs(),metrics);
        try {
            derived=new AdReadPool(users,"derived",1,config.getSqlMs(),metrics);
        } catch(Exception failure) {
            ads.close();
            throw failure;
        }
    }

    /** 使用原 owner 数据库的时钟和频控语句，不在读压力下跨库寻找备用结论。 */
    public Instant now() {return ads.read(PreparationMapper.class,m->m.now().toInstant());}

    public Set<Long> eligible(long user,List<FeedCandidateMapper.Target> targets,int perAd,int perOwner) {
        return ads.read(FeedCandidateMapper.class,m->Set.copyOf(m.eligible(user,targets,perAd,perOwner)));
    }

    List<AdCandidate> words(Set<String> keywords,Set<String> exact,int limit) {
        var rows=ads.read(AdCandidateMapper.class,m->m.words(List.copyOf(keywords),limit));
        return rows.stream().map(row->new AdCandidate(row.adId(),row.itemId(),row.advertiserId(),row.wordId(),
                row.bid(),exact.contains(row.keyword())?AdChannel.KW_EXACT:AdChannel.KW_BROAD,row.bid(),row.quality())).toList();
    }

    List<AdCandidate> hot(int limit) {
        var rows=ads.read(AdCandidateMapper.class,m->m.details(null,limit));
        return rows.stream().map(row->new AdCandidate(row.adId(),row.itemId(),row.advertiserId(),0,
                row.quality()*row.bid(),AdChannel.HOT_AD,row.bid(),row.quality())).toList();
    }

    List<AdCandidate> personal(long user,int limit) {
        var vectors=derived.read(AdUserEmbeddingMapper.class,m->m.userEmbedding(user));
        if(vectors.isEmpty() || vectors.getFirst()==null) return List.of();
        try {
            return nearest(new PGvector(vectors.getFirst()),limit,AdChannel.U2A);
        } catch(java.sql.SQLException e) {throw new IllegalArgumentException("用户向量格式错误",e);}
    }

    List<AdCandidate> nearest(PGvector vector,int limit,AdChannel channel) {
        var matches=ads.read(AdEmbeddingMapper.class,m->m.nearestAds(vector,limit));
        if(matches.isEmpty()) return List.of();
        var ids=matches.stream().map(AdEmbeddingMapper.AdMatch::adId).toArray(Long[]::new);
        var details=new HashMap<Long,AdCandidateMapper.Row>();
        ads.read(AdCandidateMapper.class,m->m.details(ids,limit)).forEach(row->details.put(row.adId(),row));
        var result=new ArrayList<AdCandidate>();
        for(var match:matches) {
            var row=details.get(match.adId());
            if(row!=null) result.add(new AdCandidate(row.adId(),row.itemId(),row.advertiserId(),0,
                    match.similarity(),channel,row.bid(),row.quality()));
        }
        return result;
    }

    @Override public void close() {try {derived.close();} finally {ads.close();}}
}
