package com.recsys.query;

import com.recsys.common.query.TitleTerms;
import com.recsys.query.SearchRelevanceScorer.Phrase;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class SearchRelevanceScorerTest {
    private static Phrase row(long id,String kind,String word,boolean suggest) {
        return new Phrase(id,"片名","zh",kind,TitleTerms.normalize(word),word,1.0,suggest);
    }
    private static List<Long> ids(String q,Phrase... rows) {
        return SearchRelevanceScorer.rank(q,List.of(rows),10,false).stream().map(h->h.phrase().itemId()).toList();
    }

    @Test void originalTranslationsYearsAndDeduplication() {
        var a=row(10,"title","Blue Night (1993)",true);
        var b=row(9,"title","Blue Night (2002)",true);
        var c=row(9,"translation","蓝色的夜",true);
        var d=row(7,"alias","蓝色的夜晚",true);
        assertEquals(List.of(10L),ids("Ｂlue   night 1993",a,b,c));
        assertEquals(List.of(9L,10L),ids("Blue Night",a,b,c));
        assertEquals(List.of(9L,7L),ids("蓝色的夜",d,c,c));
        assertEquals(List.of(9L),ids("lsdy",row(9,"initials","LSDY",false)));
        assertEquals(List.of(9L),ids("lan se de ye",row(9,"pinyin","lansedeye",false)));
        assertEquals(List.of(),ids("1994",a,b));
        assertEquals(List.of(),ids("···",a,b));
        assertEquals(List.of(),ids("蓝",c));
        assertEquals(List.of(9L),ids("𠀀城",row(9,"title","𠀀城",true)));
        assertTrue(TitleTerms.indexGrams("𠀀长夜之城").contains("𠀀"));
    }

    @Test void sharedYearCannotSupplyTheTitleMatch() {
        var unrelated=row(1,"title","海上灯塔 (2001)",true);
        var exact=row(2,"translation","月 (2001)",true);
        assertEquals(List.of(2L),ids("月（２００１）",unrelated,exact,row(3,"title","月 (2002)",true)));
        // 年份不能把单字、纯数字变成允许纠错的长查询。
        assertTrue(SuggestionService.suggest("月 (2001)","zh",2,List.of(row(4,"title","星 (2001)",true)),true).isEmpty());
        assertTrue(SuggestionService.suggest("123 (2001)","zh",2,List.of(row(5,"title","124 (2001)",true)),true).isEmpty());
    }

    @Test void yearConstrainedPrefixAndCorrectionUseTheTitleOnly() {
        var correct=row(1,"title","月光岛 (2001)",true);
        var other=row(2,"title","月光岛 (2002)",true);
        var missing=row(3,"title","月光岛",true);
        assertEquals(List.of(1L),ids("月光 (2001)",correct,other,missing));
        assertTrue(ids("月广岛 (2001)",correct,other,missing).isEmpty());
        assertEquals(List.of(new SuggestionService.Suggestion("月光岛 (2001)","correction")),
                SuggestionService.suggest("月广岛 (2001)","zh",2,List.of(correct,other,missing),true));
    }

    @Test void duplicateTitlesCannotCrowdOutDistinctCorrections() {
        var words=new ArrayList<Phrase>();
        for(long id=1;id<=60;id++) words.add(row(id,"title","月光岛",true));
        words.add(row(61,"title","月桂岛",false));
        words.add(row(62,"title","月影岛",true));
        words.add(row(63,"title","月亮岛",true));
        assertEquals(List.of(new SuggestionService.Suggestion("月光岛","correction"),
                        new SuggestionService.Suggestion("月影岛","correction")),
                SuggestionService.suggest("月广岛","zh",2,words,true));
        assertTrue(SuggestionService.suggest("月广岛","zh",2,List.of(),true).isEmpty());
    }

    @Test void spellingNeedsConfirmationAndSuggestionsArePublicOnly() {
        var primary=row(7,"title","月光岛",true);
        var hidden=row(8,"title","月光亭",false);
        var all=List.of(hidden,primary,row(7,"translation","月 光 岛",true));
        assertTrue(ids("月广岛",primary).isEmpty());
        assertEquals(List.of(new SuggestionService.Suggestion("月光岛","correction")),
                SuggestionService.suggest("月广岛","zh",1,all,true));
        assertEquals(List.of(new SuggestionService.Suggestion("月光岛","title")),
                SuggestionService.suggest("月","zh",2,all,false));
        assertTrue(SuggestionService.suggest("月光亭","zh",1,all,false).isEmpty());
        assertTrue(SuggestionService.suggest("1234","en",1,List.of(row(8,"title","1235",true)),true).isEmpty());
        assertThrows(IllegalArgumentException.class,()->SuggestionService.suggest("月","zh",11,all,false));
        assertThrows(IllegalArgumentException.class,()->SearchRelevanceScorer.rank("月",Collections.nCopies(1025,primary),10,false));
    }
}
