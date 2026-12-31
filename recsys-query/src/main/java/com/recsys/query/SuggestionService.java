package com.recsys.query;

import com.recsys.common.query.TitleTerms;
import com.recsys.query.SearchRelevanceScorer.Phrase;
import java.util.*;

/** 只使用来源批准的展示文字。不保留查询词、个人搜索历史或物品号。 */
public final class SuggestionService {
    private SuggestionService() {}
    public record Suggestion(String text,String kind) {}

    /** 在调用方完成授权、屏蔽与下架检查后去重，纠错与原词联想分开。 */
    public static List<Suggestion> suggest(String prefix,String locale,int limit,List<Phrase> eligible,boolean correct) {
        if(limit<1 || limit>10 || prefix==null || prefix.length()>64 || eligible.size()>512) {
            throw new IllegalArgumentException("联想请求超限");
        }
        String key=TitleTerms.normalize(prefix);
        if(key.isBlank()) return List.of();
        List<Phrase> selected;
        if(correct) {
            // 同名物品可能占满前几十位。先在已限制的候选集内排序，按展示词去重后再截断。
            if(eligible.isEmpty()) return List.of();
            selected=SearchRelevanceScorer.rank(prefix,eligible,eligible.size(),true).stream()
                    .map(SearchRelevanceScorer.Hit::phrase).toList();
        } else {
            selected=eligible.stream().filter(p->p.suggest() && p.norm().startsWith(key))
                    .sorted(Comparator.comparing((Phrase p)->!p.norm().equals(key))
                            .thenComparing(p->!p.locale().equals(locale))
                            .thenComparingInt(p->p.norm().codePointCount(0,p.norm().length()))
                            .thenComparingLong(Phrase::itemId).thenComparing(Phrase::kind).thenComparing(Phrase::norm)).toList();
        }
        var out=new LinkedHashMap<String,Suggestion>();
        for(var p:selected) {
            if(!p.suggest()) continue;
            out.putIfAbsent(p.norm(),new Suggestion(p.display(),correct?"correction":p.kind()));
            if(out.size()==limit) break;
        }
        return List.copyOf(out.values());
    }
}
