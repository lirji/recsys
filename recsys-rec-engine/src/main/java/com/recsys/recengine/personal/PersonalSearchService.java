package com.recsys.recengine.personal;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.common.personal.PreferenceAuthority;
import com.recsys.common.query.TitleTerms;
import com.recsys.content.Item;
import com.recsys.content.TitleDictionary;
import com.recsys.content.persistence.model.CatalogTable;
import com.recsys.platform.web.PublicHttpException;
import com.recsys.query.SuggestionService;
import com.recsys.recall.*;
import com.recsys.recall.execution.SearchExecution;
import com.recsys.recengine.content.ContentGateway;
import io.micrometer.core.instrument.MeterRegistry;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static com.recsys.platform.web.PersonalRequests.*;

/** 独立本人检索试验，和正式可见来源隔离。失效时不返回跨范围词条或将原文送入通用问答。 */
@Service
@ConditionalOnProperty(name="recsys.personal.search.enabled",havingValue="true")
public final class PersonalSearchService implements AutoCloseable {
    private static final DefaultRedisScript<Long> RATE=new DefaultRedisScript<>("""
            local n = redis.call('incr',KEYS[1])
            if n == 1 then redis.call('pexpire',KEYS[1],1000) end
            return n
            """,Long.class);
    private final PersonalDeliveryStore store;
    private final PreferenceAuthority users;
    private final ContentGateway content;
    private final StringRedisTemplate redis;
    private final String scope;
    private final String generation;
    private final TitleDictionary dictionary;
    private final SearchExecution workers;
    private final CrossEncoderReranker model;
    private final SearchPipeline pipeline;
    private final boolean suggestions;
    private final boolean admission;

    /** 两个独立的回退开关，模型校验失败时仍可使用词法与融合。词典或来源不符禁止开通。 */
    public PersonalSearchService(@Qualifier("sqlSessionTemplate") SqlSessionTemplate sql,
                                 PersonalDeliveryStore store,PreferenceAuthority users,ContentGateway content,
                                 StringRedisTemplate redis,MeterRegistry meters,ObjectProvider<PublishedVectorIndex> published,
                                 @Value("${recsys.integration.scope}") String scope,
                                 @Value("${recsys.personal.search.generation}") String generation,
                                 @Value("${recsys.personal.search.dataset}") String dataset,
                                 @Value("${recsys.content.item-source:db}") String source,
                                 @Value("${recsys.personal.verified:false}") boolean verified,
                                 @Value("${recsys.personal.admission:false}") boolean admission,
                                 @Value("${recsys.personal.search.suggestions:false}") boolean suggestions,
                                 @Value("${recsys.personal.search.semantic:false}") boolean semantic,
                                 @Value("${recsys.personal.search.similarity:0.64}") double minimum,
                                 @Value("${recsys.personal.search.rerank:false}") boolean pair,
                                 @Value("${recsys.personal.search.directory:}") String dir,
                                 @Value("${recsys.personal.search.sha256:}") String pin) {
        if(verified || !Double.isFinite(minimum) || minimum<0 || minimum>1) throw new IllegalArgumentException("检索试验配置不符");
        this.store=store;
        this.users=users;
        this.content=content;
        this.redis=redis;
        this.scope=scope;
        this.generation=generation;
        this.suggestions=suggestions;
        this.admission=admission;
        var table=switch(source) {
            case "db" -> CatalogTable.OWNED;
            case "replica" -> CatalogTable.REPLICA;
            default -> throw new IllegalArgumentException("检索目录来源不符");
        };
        dictionary=new TitleDictionary(sql,table,new TitleDictionary.Key(scope,generation),dataset);
        dictionary.current();
        var index=semantic?published.getIfAvailable():null;
        var vectors=index==null?null:new SearchPipeline.Semantic(index.revision().version(),(q,k)->
                index.byLocalQuery(q,k,scope,dataset,minimum).stream().map(i->i.itemId()).toList());
        CrossEncoderReranker loaded=null;
        if(pair) {
            try { loaded=CrossEncoderReranker.load(Path.of(dir),pin,scope,dataset); }
            catch(Exception invalid) { meters.counter("recsys.search.model","state","invalid").increment(); }
        }
        model=loaded;
        workers=new SearchExecution(meters);
        var reranker=model==null?null:new SearchPipeline.Reranker(model.pin(),model::predict);
        var weights=new SearchFusion.Policy(60,1,semantic?.8:0,1,100,pair?32:0);
        pipeline=new SearchPipeline(dictionary,workers,vectors,reranker,content,new SearchPipeline.Policy(weights,700,500,75));
    }

    private void authorize(PersonalIdentity p) {
        if(!admission || !scope.equals(p.scope())) throw denied();
        var policy=store.sql.policy(p,null);
        if(policy==null || !policy.allowSearch() || policy.revoked() || !"ISOLATED".equals(policy.traffic())) throw denied();
    }

    /** 上传前、推理后、搜索时、交付时及后台清理都从当前权威核对本人资格。 */
    void imagesAllowed(PersonalIdentity person) {
        authorize(person);
        users.read(person);
    }

    /** Redis 只记录短期、分 API 的主体计数。限额服务不可用时不旁路。 */
    void acquire(PersonalIdentity p,String operation,int maximum) {
        authorize(p);
        String key="me:search:"+PersonalIdentity.reference("search-limit",scope,p.source(),p.subject(),operation);
        Long count;
        try { count=redis.execute(RATE,List.of(key)); }
        catch(RuntimeException failure) { throw unavailable(); }
        if(count==null || count<1) throw unavailable();
        if(count>maximum) throw new PublicHttpException(ErrorCode.TOO_MANY_REQUESTS);
    }

    record Suggestions(List<SuggestionService.Suggestion> suggestions,String dictionaryVersion) {}

    /** 仅对经过公开词授权与当前内容复核的结果联想。无前缀命中时才尝试纠错，不触发交付。 */
    Suggestions suggest(PersonalIdentity p,String prefix,String locale,int limit) {
        if(!suggestions) throw denied();
        input(locale.matches("[a-z]{2}(-[A-Za-z]{2,8})?") && !TitleTerms.normalize(prefix).isEmpty());
        acquire(p,"suggest",8);
        var prefs=users.read(p);
        var ranking=new PersonalRanking(prefs,ids->store.permitted(p,ids));
        var end=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(450);
        try(var task=workers.submit(SearchExecution.Route.SUGGEST,end,()->{
            var head=dictionary.current();
            var found=permitted(ranking,dictionary.candidates(prefix,locale,true,100));
            boolean correct=found.isEmpty() && prefix.length()>=3;
            if(correct) found=permitted(ranking,dictionary.candidates(prefix,locale,false,160));
            var result=SuggestionService.suggest(prefix,locale,limit,found.stream().map(SearchPipeline::phrase).toList(),correct);
            var latest=users.read(p);
            if(latest.userId()!=prefs.userId() || latest.revision()!=prefs.revision() || !head.equals(dictionary.current()))
                throw conflict();
            var ids=found.stream().map(TitleDictionary.Match::itemId).distinct().toList();
            if(!store.permitted(p,ids).containsAll(ids)) throw conflict();
            authorize(p);
            return new Suggestions(result,generation+"/"+head.revision());
        })) {
            var result=task.await();
            if(!result.usable()) throw unavailable();
            return result.value();
        }
    }

    private List<TitleDictionary.Match> permitted(PersonalRanking ranking,TitleDictionary.Result result) {
        var ids=result.matches().stream().filter(TitleDictionary.Match::suggest).map(TitleDictionary.Match::itemId).distinct().toList();
        var allowed=ranking.eligible(ids);
        if(allowed.isEmpty()) return List.of();
        Map<Long,Item> items=content.requiredItems(List.copyOf(allowed));
        return result.matches().stream().filter(r->{
            var item=items.get(r.itemId());
            return r.suggest() && allowed.contains(r.itemId()) && item!=null && item.itemId()==r.itemId()
                    && r.title().equals(item.title()) && ranking.preferences().weight(item.itemId(),item.category())>0;
        }).toList();
    }

    /** 搜索不穿透原有推荐和问答通道，实际路径跟随同一交付进入审计。 */
    SearchPipeline.Decision search(PersonalIdentity p,String query,int size,String version,PersonalRanking ranking,
                                   SearchPipeline.Visual visual) {
        acquire(p,"delivery",4);
        return pipeline.search(query,size,version,ranking,visual);
    }

    /** 授权撤销后不再签发先前计算中的结果。 */
    void confirm(PersonalIdentity p,SearchPipeline.Decision decision) {
        authorize(p);
        pipeline.confirm(decision);
    }

    /** 先关闭工作线程，再释放模型。 */
    @Override public void close() throws Exception {
        workers.close();
        if(model!=null) model.close();
    }
}
