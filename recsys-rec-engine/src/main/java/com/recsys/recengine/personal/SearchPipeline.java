package com.recsys.recengine.personal;

import com.recsys.common.dto.RecommendItem;
import com.recsys.common.dto.RecommendResponse;
import com.recsys.common.query.TitleTerms;
import com.recsys.content.Item;
import com.recsys.content.TitleDictionary;
import com.recsys.query.SearchRelevanceScorer;
import com.recsys.query.SearchRelevanceScorer.Phrase;
import com.recsys.rank.RankRouter;
import com.recsys.recall.SearchFusion;
import com.recsys.recall.SearchFusion.Candidate;
import com.recsys.recall.execution.SearchExecution;
import com.recsys.recall.execution.SearchExecution.*;
import com.recsys.recengine.RecommendOrchestrator.NaturalCandidates;
import com.recsys.recengine.content.ContentGateway;

import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

import static com.recsys.platform.web.PersonalRequests.*;

/** 搜索与首页分开执行。合法零命中只提供明确的恢复选项，不混入热门或个人历史。 */
final class SearchPipeline {
    record Policy(SearchFusion.Policy weights,int totalMs,int retrievalMs,int rerankMs) {
        Policy {
            if(totalMs<10 || totalMs>3000 || retrievalMs<1 || retrievalMs>totalMs || rerankMs<1
                    || rerankMs>totalMs || weights.topK()>128 || weights.lexicalWeight()==0)
                throw new IllegalArgumentException("搜索策略不完整");
        }
    }
    record Semantic(String version,TextRoute reader) {}
    record Visual(String version,Callable<List<Long>> reader,Runnable check) {}
    record Reranker(String digest,Model model) {}
    interface Model { List<Double> predict(String q,List<String> titles) throws Exception; }
    interface TextRoute { List<Long> apply(String q,int limit); }
    record Decision(NaturalCandidates result,TitleDictionary.Head head,Visual visual,
                    String lexical,String semantic,String image,String rerank,
                    String vectorVersion,String imageVersion,String modelVersion,
                    Map<Long,Candidate> ranks) {}
    private record Lookup(TitleDictionary.Result words,List<Long> ids,Map<Long,Phrase> selected) {}
    private final TitleDictionary dictionary;
    private final SearchExecution workers;
    private final Semantic vectors;
    private final Reranker reranker;
    private final ContentGateway content;
    private final Policy policy;

    SearchPipeline(TitleDictionary dictionary,SearchExecution workers,Semantic vectors,Reranker reranker,
                   ContentGateway content,Policy policy) {
        this.dictionary=dictionary;
        this.workers=workers;
        this.vectors=vectors;
        this.reranker=reranker;
        this.content=content;
        this.policy=policy;
    }

    /** 供词法召回与联想共享经规范化、核验过的候选。 */
    static Phrase phrase(TitleDictionary.Match row) {
        return new Phrase(row.itemId(),row.title(),row.locale(),row.kind(),row.norm(),row.display(),
                row.coverage(),row.suggest());
    }

    private Lookup lexical(String q,int limit) {
        var words=dictionary.candidates(q,"zh",false,Math.min(512,4*limit));
        var rows=words.matches().stream().map(SearchPipeline::phrase).toList();
        var selected=new LinkedHashMap<Long,Phrase>();
        SearchRelevanceScorer.rank(q,rows,limit,false).forEach(hit->selected.put(hit.phrase().itemId(),hit.phrase()));
        return new Lookup(words,List.copyOf(selected.keySet()),Map.copyOf(selected));
    }

    /** 无法取得当前授权、用户中断或完全失效均停止。健康通道返回空时保留真实的空集。 */
    Decision search(String query,int size,String experiment,PersonalRanking person,Visual image) {
        input(size>0 && size<=50 && (query!=null || image!=null));
        if(query!=null) input(!TitleTerms.normalize(query).isEmpty());
        var w=policy.weights;
        boolean text=query!=null;
        boolean semantic=text && w.semanticWeight()>0;
        if(image!=null && w.visualWeight()==0) throw denied();
        long start=System.nanoTime();
        long deadline=start+TimeUnit.MILLISECONDS.toNanos(policy.totalMs);
        long retrieval=start+TimeUnit.MILLISECONDS.toNanos(policy.retrievalMs);
        Result<Lookup> lex;
        Result<List<Long>> sem,vis;
        try(var l=workers.<Lookup>submit(Route.LEXICAL,retrieval,text?()->lexical(query,w.topK()):null);
            var s=workers.<List<Long>>submit(Route.SEMANTIC,retrieval,semantic?()->{
                if(vectors==null) throw unavailable();
                return vectors.reader.apply(query,w.topK());
            }:null);
            var v=workers.<List<Long>>submit(Route.VISUAL,retrieval,image==null?null:image.reader)) {
            lex=l.await();
            sem=s.await();
            vis=v.await();
        }
        requireBudget(deadline);
        if(!lex.usable() && !sem.usable() && !vis.usable()) throw unavailable();
        if(image!=null) image.check.run();
        requireBudget(deadline);
        boolean explicitYear=text && SearchRelevanceScorer.requiresYear(query);
        if(explicitYear && !lex.usable()) throw unavailable();
        var selected=lex.usable()?lex.value().selected:Map.<Long,Phrase>of();
        var matches=lex.usable()?lex.value().words:null;
        TitleDictionary.Head head=matches==null?null:dictionary.current();
        if(head!=null && (head.revision()!=matches.revision() || !head.digest().equals(matches.digest()))) throw conflict();
        var fused=SearchFusion.combine(w,lex.usable()?lex.value().ids:List.of(),sem.usable()?sem.value():List.of(),
                vis.usable()?vis.value():List.of());

        // 在批量读取标题和调用模型前做授权交集。目录变化时不使用旧标题解释新内容。
        requireBudget(deadline);
        var allowed=person.eligible(fused.stream().map(Candidate::itemId).toList());
        var ids=fused.stream().map(Candidate::itemId).filter(allowed::contains).toList();
        requireBudget(deadline);
        Map<Long,Item> live=ids.isEmpty()?Map.of():content.requiredItems(ids);
        requireBudget(deadline);
        var filtered=fused.stream().filter(c->{
            if(!allowed.contains(c.itemId()) || explicitYear && c.lexicalRank()==0) return false;
            var item=live.get(c.itemId());
            return item!=null && item.itemId()==c.itemId() && item.title()!=null && !item.title().isBlank()
                    && (c.lexicalRank()==0 || item.title().equals(selected.get(c.itemId()).title()))
                    && person.preferences().weight(c.itemId(),item.category())>0;
        }).toList();

        int n=text?Math.min(filtered.size(),w.rerankTop()):0;
        boolean requested=n>1;
        long end=Math.min(deadline,System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(policy.rerankMs));
        Result<List<Candidate>> order;
        try(var task=workers.<List<Candidate>>submit(Route.RERANK,end,requested?()->{
            if(reranker==null) throw unavailable();
            // 片名或译名命中时使用同一获准词条，避免把中文精确查询与无对应文字的外文展示名直接比较。
            var pairs=filtered.subList(0,n).stream().map(c->{
                var entry=selected.get(c.itemId());
                return entry==null?live.get(c.itemId()).title():entry.display();
            }).toList();
            String key=TitleTerms.normalize(query);
            Set<Long> exact=new HashSet<>();
            selected.forEach((id,entry)->{if(key.equals(entry.norm())) exact.add(id);});
            return SearchFusion.rerank(filtered,n,reranker.model.predict(query,pairs),exact);
        }:null)) {
            order=task.await();
        }
        requireBudget(deadline);
        var ranked=order.usable()?order.value():filtered;
        var ranks=new LinkedHashMap<Long,Candidate>();
        var items=new ArrayList<RecommendItem>();
        for(var c:ranked) {
            if(items.size()==size) break;
            ranks.put(c.itemId(),c);
            items.add(new RecommendItem(c.itemId(),c.score(),c.sources(),null));
        }
        String wanted=path(text,semantic,image!=null,requested);
        String served=path(lex.usable(),sem.usable(),vis.usable(),order.usable());
        String model=order.usable()?reranker.digest:null;
        String artifact=model!=null?model:head!=null?head.digest():sem.usable()?vectors.version:image.version;
        var scoring=new RankRouter.Decision(List.of(),wanted,served,wanted.equals(served)?"ok":"degraded",artifact);
        var response=new RecommendResponse(person.preferences().userId(),"search",List.copyOf(items),null);
        var result=new NaturalCandidates(response,"search-isolated",experiment,scoring);
        requireBudget(deadline);
        return new Decision(result,head,image,lex.status().name(),sem.status().name(),vis.status().name(),order.status().name(),
                sem.usable()?vectors.version:null,vis.usable()?image.version:null,model,Map.copyOf(ranks));
    }

    /** 同步的授权、目录与图片复核也消耗总预算。返回后超时则拒绝，不再发起下一次读取或交付。 */
    private static void requireBudget(long deadline) {
        if(Thread.currentThread().isInterrupted() || System.nanoTime()>=deadline) throw unavailable();
    }

    /** 签发前与实际来源再核对，撤销后不把旧引用带入新交付。 */
    void confirm(Decision decision) {
        if(decision.head!=null && !decision.head.equals(dictionary.current())) throw conflict();
        if(decision.visual!=null) decision.visual.check.run();
    }

    private static String path(boolean lex,boolean sem,boolean image,boolean reranked) {
        return "search-v1"+(lex?"+lex":"")+(sem?"+sem":"")+(image?"+image":"")+(reranked?"+pair":"");
    }
}
