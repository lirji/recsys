package com.recsys.query;

import com.recsys.common.query.TitleTerms;
import com.recsys.query.SearchRelevanceScorer.Phrase;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** 独立合成词族。只评测候选内的词法排序和联想，不把构造标签视为人工盲评。 */
class SearchHoldoutTest {
    private static final String[] FIRST={"春","南","西","北","花","秋","雨","冬"};
    private static final String[] SPELL={"chun","nan","xi","bei","hua","qiu","yu","dong"};
    private static final String[] LAST={"峰","谷","海","桥","林"};
    private static final String[] SOUND={"feng","gu","hai","qiao","lin"};

    private record Intent(long id,String query,String display,String kind) {
        Phrase phrase(boolean suggest) {
            return new Phrase(id,display,"zh",kind,TitleTerms.normalize(display),display,1,suggest);
        }
    }

    /** 预先给各组不同的主题，保证同一个物品及其拼写变体不会跨组。 */
    private static Intent intent(int group,int i,int j) {
        String key=FIRST[i]+LAST[j];
        long id=group*200L+20L*i+j+16;
        return switch(group) {
            case 0 -> new Intent(id,key+"寻路",key+"寻路","title");
            case 1 -> new Intent(id,key+"歸鄉",key+"歸鄉","alias");
            case 2 -> new Intent(id,SPELL[i]+" "+SOUND[j]+" yue guang",SPELL[i]+SOUND[j]+"yueguang","pinyin");
            case 3 -> {
                String initials=SPELL[i].substring(0,1)+SOUND[j].charAt(0)+"ty";
                yield new Intent(id,initials.toUpperCase(Locale.ROOT),initials,"initials");
            }
            case 4 -> new Intent(id,key+"新城",key+"新城","title");
            case 5 -> new Intent(id,key+"回声 2007",key+"回声 (2007)","title");
            case 6 -> new Intent(id,"Lost "+SPELL[i]+" "+SOUND[j],"Lost "+SPELL[i]+" "+SOUND[j]+" Nights","title");
            case 7 -> new Intent(id,"远行在"+key+"的尽头","远行在"+key+"的尽头","translation");
            default -> throw new IllegalArgumentException();
        };
    }

    @Test void fixedFamiliesExactAndAmbiguousQueries() {
        List<Phrase> pool=new ArrayList<>();
        List<Intent> queries=new ArrayList<>();
        Set<String> families=new HashSet<>();
        for(int g=0;g<8;g++) for(int i=0;i<8;i++) for(int j=0;j<5;j++) {
            Intent item=intent(g,i,j);
            assertTrue(families.add(TitleTerms.normalize(item.query())));
            queries.add(item);
            pool.add(item.phrase(true));
            // 同音且物品号更小、同名不同年份的干扰项。不能靠物品号碰巧过关。
            if(g==4 || g==5) {
                String other=item.display().replace("新城","星辰").replace("2007","2006");
                pool.add(new Intent(item.id()-15,other,other,"title").phrase(true));
            }
        }
        assertEquals(320,queries.size());
        Collections.shuffle(pool,new Random(20261230));
        for(var q:queries) {
            var result=SearchRelevanceScorer.rank(q.query(),pool,10,false);
            assertFalse(result.isEmpty());
            assertEquals(q.id(),result.getFirst().phrase().itemId());
            assertEquals(result.size(),result.stream().map(r->r.phrase().itemId()).distinct().count());
        }
        for(int i=0;i<8;i++) for(int j=0;j<5;j++) {
            var q=intent(5,i,j);
            assertTrue(SearchRelevanceScorer.rank(q.query().replace("2007","1992"),pool,10,false).isEmpty());
        }
    }

    @Test void spellingRecoveryRequiresExplicitConfirmationAndPublicTerms() {
        for(int i=0;i<8;i++) for(int j=0;j<5;j++) {
            var q=intent(0,i,j);
            String typo=q.query().replace("寻路","寻陆");
            var phrases=List.of(q.phrase(true));
            assertTrue(SearchRelevanceScorer.rank(typo,phrases,10,false).isEmpty());
            assertTrue(SuggestionService.suggest(typo,"zh",6,phrases,false).isEmpty());
            var suggestion=SuggestionService.suggest(typo,"zh",6,phrases,true);
            assertEquals(List.of(new SuggestionService.Suggestion(q.display(),"correction")),suggestion);
            assertTrue(SuggestionService.suggest(typo,"zh",6,List.of(q.phrase(false)),true).isEmpty());
            var confirmed=SearchRelevanceScorer.rank(suggestion.getFirst().text(),phrases,10,false);
            assertEquals(q.id(),confirmed.getFirst().phrase().itemId());
        }
    }
}
