package com.recsys.query;

import com.recsys.common.query.TitleTerms;
import java.util.*;
import java.util.regex.Pattern;

/** 隔离标题相关性，避免把热度、个人画像或其他召回的候选当作原词命中。 */
public final class SearchRelevanceScorer {
    private static final Pattern YEAR=Pattern.compile("(?<=.)(18[89][0-9]|19[0-9]{2}|20[0-9]{2})$");
    public static final String VERSION="title-relevance-v1";
    private SearchRelevanceScorer() {}

    /** 明确指定年份时，向量相似本身无法证明版本匹配，必须由同一词条核对。 */
    public static boolean requiresYear(String raw) {
        return YEAR.matcher(TitleTerms.normalize(raw)).find();
    }

    public record Phrase(long itemId,String title,String locale,String kind,String norm,String display,
                         double coverage,boolean suggest) {
        public Phrase {
            if(itemId<=0 || title==null || title.isBlank() || locale==null || kind==null
                    || norm==null || norm.isEmpty() || !norm.equals(TitleTerms.normalize(display))
                    || !Double.isFinite(coverage) || coverage<0 || coverage>1.000001) {
                throw new IllegalArgumentException("词典候选无效");
            }
        }
    }
    public record Hit(Phrase phrase,double score,boolean correction) {}
    private static final Comparator<Hit> ORDER=Comparator.comparingDouble(Hit::score).reversed()
            .thenComparingLong(h->h.phrase.itemId).thenComparing(h->h.phrase.kind).thenComparing(h->h.phrase.norm);

    /** 先保留每件物品最可信词条，再稳定取前 K。纠错仅提供建议，必须主动确认后才能成为新的检索。 */
    public static List<Hit> rank(String query,List<Phrase> phrases,int limit,boolean corrections) {
        if(limit<1 || limit>512 || phrases.size()>1024) throw new IllegalArgumentException("查询候选超限");
        String q=TitleTerms.normalize(query);
        if(q.isBlank()) return List.of();
        // 年份是版本限制。先剥离再分词，否则同年标题只靠四位数字就能超过片段覆盖阈值。
        var suffix=YEAR.matcher(q);
        String year=suffix.find()?suffix.group():null;
        if(year!=null) q=q.substring(0,suffix.start());
        var terms=TitleTerms.grams(q);
        Map<Long,Hit> best=new HashMap<>();
        for(var row:phrases) {
            Hit hit=match(q,year,terms,row);
            if(hit!=null && hit.correction==corrections && (!corrections || row.suggest)) {
                best.merge(row.itemId,hit,(a,b)->ORDER.compare(a,b)<=0?a:b);
            }
        }
        return best.values().stream().sorted(ORDER).limit(limit).toList();
    }

    private static Hit match(String q,String year,List<String> terms,Phrase row) {
        double priority=switch(row.kind) {
            case "title" -> 1d;
            case "translation" -> .98;
            case "alias" -> .95;
            case "pinyin" -> .89;
            case "initials" -> .84;
            default -> throw new IllegalArgumentException("未知词条类型");
        };
        var key=row.norm;
        var titleYear=YEAR.matcher(key);
        if(year!=null) {
            // 同一词条必须明确含有指定年份，前缀、短词限制和编辑距离只比较片名部分。
            if(!titleYear.find() || !year.equals(titleYear.group())) return null;
            key=key.substring(0,titleYear.start());
        } else if(titleYear.find() && key.substring(0,titleYear.start()).equals(q)) {
            return new Hit(row,priority*.965,false);
        }
        if(q.equals(key)) return new Hit(row,priority,false);
        int n=q.codePointCount(0,q.length());
        if(n<2) return null;
        int length=key.codePointCount(0,key.length());
        if(key.startsWith(q)) return new Hit(row,priority*(.68+.14*n/length),false);
        if(!row.kind.equals("initials") && key.contains(q)) {
            return new Hit(row,priority*(.48+.17*n/length),false);
        }
        // 单字符、数字和首字母缩写不自动做近似纠正，避免把同音或年份当成原题。
        if(n<3 || row.kind.equals("initials") || q.codePoints().allMatch(Character::isDigit)) return null;
        int cap=n<=8?1:2;
        if(Math.abs(n-length)<=cap) {
            int distance=distance(q,key);
            if(distance<=cap) return new Hit(row,priority*(.46+.25*(1d-(double)distance/Math.max(n,length))),true);
        }
        // 使用当前词条的连续片段校验同一文档其他别名贡献的 IDF，禁止跨词条拼出一个匹配。
        if(n<5 || row.coverage<.5) return null;
        long matched=terms.stream().filter(key::contains).count();
        double ratio=(double)matched/terms.size();
        if(ratio<.64) return null;
        return new Hit(row,priority*(.28*ratio+.16*Math.min(1,row.coverage)),false);
    }

    /** 按码点计算编辑距离，宽度由受限词典与查询长度共同限制。 */
    static int distance(String a,String b) {
        int[] left=a.codePoints().toArray(),right=b.codePoints().toArray();
        int[] cost=new int[right.length+1];
        for(int j=0;j<cost.length;j++) cost[j]=j;
        for(int i=1;i<=left.length;i++) {
            int diagonal=cost[0];cost[0]=i;
            for(int j=1;j<cost.length;j++) {
                int old=cost[j];
                cost[j]=Math.min(Math.min(cost[j-1]+1,old+1),diagonal+(left[i-1]==right[j-1]?0:1));
                diagonal=old;
            }
        }
        return cost[right.length];
    }
}
