package com.recsys.recall;

import java.util.*;

/** 只融合各来源的独立顺序，不对不同向量空间的原始数值做加法。 */
public final class SearchFusion {
    private SearchFusion() {}
    public record Policy(int k,double lexicalWeight,double semanticWeight,double visualWeight,int topK,int rerankTop) {
        public Policy {
            if(k<1 || k>1000 || !weight(lexicalWeight) || !weight(semanticWeight) || !weight(visualWeight)
                    || lexicalWeight+semanticWeight+visualWeight==0 || topK<1 || topK>512 || rerankTop<0
                    || rerankTop>64 || rerankTop>topK) throw new IllegalArgumentException("检索融合配置不合法");
        }
        private static boolean weight(double value) { return Double.isFinite(value) && value>=0 && value<=1; }
    }
    public record Candidate(long itemId,int lexicalRank,int semanticRank,int visualRank,double score) {
        /** 只保留实际提供候选的通道。 */
        public List<String> sources() {
            var result=new ArrayList<String>(3);
            if(lexicalRank!=0) result.add("LEXICAL");
            if(semanticRank!=0) result.add("SEMANTIC");
            if(visualRank!=0) result.add("VISUAL");
            return List.copyOf(result);
        }
    }

    /** 先对各路按出现顺序去重再编号，缺失路贡献恒为零，分数相同时物品号小者在前。 */
    public static List<Candidate> combine(Policy p,List<Long> lexical,List<Long> semantic,List<Long> visual) {
        Map<Long,int[]> ranks=new HashMap<>();
        if(p.lexicalWeight>0) collect(ranks,lexical,0,p.topK);
        if(p.semanticWeight>0) collect(ranks,semantic,1,p.topK);
        if(p.visualWeight>0) collect(ranks,visual,2,p.topK);
        List<Candidate> rows=new ArrayList<>(ranks.size());
        ranks.forEach((id,r)->rows.add(new Candidate(id,r[0],r[1],r[2],
                term(p.k,p.lexicalWeight,r[0])+term(p.k,p.semanticWeight,r[1])+term(p.k,p.visualWeight,r[2]))));
        rows.sort(Comparator.comparingDouble(Candidate::score).reversed().thenComparingLong(Candidate::itemId));
        return List.copyOf(rows);
    }

    private static void collect(Map<Long,int[]> ranks,List<Long> ids,int channel,int limit) {
        if(ids==null || ids.size()>2048) throw new IllegalArgumentException("检索通道数量越界");
        int rank=0;
        for(var id:ids) {
            if(id==null || id<=0) throw new IllegalArgumentException("候选号无效");
            var entry=ranks.computeIfAbsent(id,k->new int[3]);
            if(entry[channel]==0) entry[channel]=++rank;
            if(rank>=limit) break;
        }
    }

    private static double term(int k,double weight,int rank) { return rank==0?0:weight/(k+rank); }

    /** 模型只能排序现有头部，原始 RRF 和各路名次保留，尾段不参与排序。 */
    public static List<Candidate> rerank(List<Candidate> rows,int count,List<Double> scores) {
        return rerank(rows,count,scores,Set.of());
    }

    /** 受审核词典确认的全词精确命中不能排在头部其他模糊候选之后，同分仍按原融合序。 */
    public static List<Candidate> rerank(List<Candidate> rows,int count,List<Double> scores,Set<Long> exact) {
        if(count<1 || count>64 || count>rows.size() || scores.size()!=count
                || scores.stream().anyMatch(v->v==null || !Double.isFinite(v) || v<0 || v>1)) {
            throw new IllegalArgumentException("精排结果不完整");
        }
        var indices=new ArrayList<Integer>(count);
        for(int i=0;i<count;i++) indices.add(i);
        indices.sort(Comparator.comparing((Integer i)->!exact.contains(rows.get(i).itemId()))
                .thenComparing(Comparator.comparingDouble((Integer i)->scores.get(i)).reversed()));
        var output=new ArrayList<Candidate>(rows.size());
        for(int i:indices) output.add(rows.get(i));
        output.addAll(rows.subList(count,rows.size()));
        return List.copyOf(output);
    }
}
