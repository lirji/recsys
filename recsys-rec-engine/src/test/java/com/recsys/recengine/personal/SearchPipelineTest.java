package com.recsys.recengine.personal;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.personal.Preferences;
import com.recsys.content.*;
import com.recsys.platform.web.PublicHttpException;
import com.recsys.recengine.content.ContentGateway;
import com.recsys.recall.SearchFusion;
import com.recsys.recall.execution.SearchExecution;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.*;
import java.util.*;

import static com.recsys.recengine.personal.SearchPipeline.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SearchPipelineTest {
    final SimpleMeterRegistry metrics=new SimpleMeterRegistry();
    final SearchExecution pool=new SearchExecution(metrics);
    final TitleDictionary dictionary=mock(TitleDictionary.class);
    final ContentGateway content=mock(ContentGateway.class);
    final PersonalRanking personal=new PersonalRanking(new Preferences.Snapshot(1,0,true,true,false,List.of()),
            ids->Set.of(1L,2L,4L));
    static final String VERSION="v1";
    static final String SHA="d".repeat(64);

    @BeforeEach void data() {
        var matches=new ArrayList<TitleDictionary.Match>();
        var live=new HashMap<Long,Item>();
        for(long i=1;i<=4;i++) {
            String title="海上灯塔"+i;
            matches.add(new TitleDictionary.Match(i,title,"人文","zh","title",title,title,1,true));
            if(i!=4) live.put(i,new Item(i,title,"人文",List.of(),"",1));
        }
        when(dictionary.current()).thenReturn(new TitleDictionary.Head(SHA,"approval","title-grams-v1",1,SHA,true,true));
        when(dictionary.candidates(anyString(),anyString(),eq(false),anyInt())).thenReturn(new TitleDictionary.Result(1,SHA,matches));
        when(content.requiredItems(anyList())).thenAnswer(call->{
            assertThat(call.<List<Long>>getArgument(0)).doesNotContain(3L);
            return live;
        });
    }
    @AfterEach void close(){pool.close();metrics.close();}

    SearchPipeline pipeline(TextRoute sem,Model model) {
        return new SearchPipeline(dictionary,pool,sem==null?null:new Semantic(SHA,sem),
                model==null?null:new Reranker(SHA,model),content,
                new Policy(new SearchFusion.Policy(60,1,.7,1,50,10),1500,1000,100));
    }

    @Test void filterBeforeModelAndPreserveSeparateRanks() {
        var p=pipeline((q,k)->List.of(3L,2L,1L,4L),(q,t)->{
            assertThat(t).containsExactly("海上灯塔1","海上灯塔2");
            return List.of(.1,.9);
        });
        var d=p.search("海上",5,VERSION,personal,null);
        assertThat(d.result().response().items()).extracting("itemId").containsExactly(2L,1L);
        assertThat(d.ranks().get(2L).semanticRank()).isEqualTo(2);
        assertThat(d.image()).isEqualTo("OFF");
        assertThat(d.rerank()).isEqualTo("OK");
        assertThat(d.ranks()).doesNotContainKeys(3L,4L);
        when(dictionary.current()).thenThrow(new IllegalStateException());
        assertThatThrownBy(()->p.confirm(d)).isInstanceOf(IllegalStateException.class);
    }

    @Test void explicitYearCannotBeSatisfiedByVectorSimilarityAlone() {
        var p=pipeline((q,k)->List.of(1L,2L),null);
        var result=p.search("海上灯塔 (2001)",5,VERSION,personal,null);
        assertThat(result.result().response().items()).isEmpty();
        when(dictionary.candidates(anyString(),anyString(),eq(false),anyInt())).thenThrow(new IllegalStateException());
        assertThatThrownBy(()->p.search("海上灯塔 (2001)",5,VERSION,personal,null)).isInstanceOf(PublicHttpException.class);
    }

    @Test void matchingYearAloneCannotAdmitAnUnrelatedSemanticCandidate() {
        var words=List.of(
                new TitleDictionary.Match(1,"海上灯塔1","人文","zh","translation","海上灯塔2001","海上灯塔 (2001)",1,true),
                new TitleDictionary.Match(2,"海上灯塔2","人文","zh","translation","月2001","月 (2001)",1,true));
        when(dictionary.candidates(anyString(),anyString(),eq(false),anyInt()))
                .thenReturn(new TitleDictionary.Result(1,SHA,words));
        var result=pipeline((q,k)->List.of(1L,2L),null).search("月（２００１）",5,VERSION,personal,null);
        assertThat(result.result().response().items()).extracting("itemId").containsExactly(2L);
        assertThat(result.ranks().get(2L).semanticRank()).isEqualTo(2);
    }

    @Test void timeoutFallsBackToFusionAndEmptyIsDifferentFromUnavailable() {
        var p=pipeline((q,k)->{throw new IllegalStateException();},(q,t)->{Thread.sleep(3000);return List.of();});
        var d=p.search("海上",5,VERSION,personal,null);
        assertThat(d.result().response().items()).extracting("itemId").containsExactly(1L,2L);
        assertThat(d.semantic()).isEqualTo("FAILED");
        assertThat(d.rerank()).isEqualTo("TIMEOUT");
        assertThat(d.result().scoring().served()).isEqualTo("search-v1+lex");
        assertThat(p.search("不存在",5,VERSION,personal,null).result().response().items()).isEmpty();
        when(dictionary.candidates(anyString(),anyString(),eq(false),anyInt())).thenThrow(new IllegalStateException());
        assertThatThrownBy(()->p.search("海上",5,VERSION,personal,null)).isInstanceOf(PublicHttpException.class);
        var d2=pipeline((q,k)->List.of(2L),null).search("海上",5,VERSION,personal,null);
        assertThat(d2.result().scoring().served()).isEqualTo("search-v1+sem");
    }

    @Test void slowAuthorizationCannotTurnAnExpiredSearchIntoSuccess() {
        var slow=new PersonalRanking(personal.preferences(),ids->{
            try { Thread.sleep(120); }
            catch(InterruptedException interrupted) { throw new AssertionError(interrupted); }
            return Set.of(1L);
        });
        var p=new SearchPipeline(dictionary,pool,null,null,content,
                new Policy(new SearchFusion.Policy(60,1,0,1,50,0),100,90,10));
        var image=new Visual(SHA,()->List.of(1L),()->{});
        assertThatThrownBy(()->p.search(null,5,VERSION,slow,image))
                .isInstanceOfSatisfying(PublicHttpException.class,e->assertThat(e.errorCode()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE));
        assertThat(metrics.get("recsys.search.attempt").tags("route","VISUAL","outcome","OK").counter().count()).isOne();
        verifyNoInteractions(content);
    }

    @Test void changedDictionaryOrDeletedImageBlocksSigningAfterCandidateSelection() {
        var p=pipeline(null,null);
        var check=mock(Runnable.class);
        var image=new Visual(SHA,()->List.of(1L),check);
        var decision=p.search("海上",5,VERSION,personal,image);
        p.confirm(decision);
        verify(check,times(2)).run();
        doThrow(new IllegalStateException("已删除")).when(check).run();
        assertThatThrownBy(()->p.confirm(decision)).isInstanceOf(IllegalStateException.class);
        when(dictionary.current()).thenReturn(new TitleDictionary.Head(SHA,"approval","title-grams-v1",2,"e".repeat(64),true,true));
        assertThatThrownBy(()->p.confirm(decision)).isInstanceOf(PublicHttpException.class);
        assertThatThrownBy(()->p.search("海上",5,VERSION,personal,null)).isInstanceOf(PublicHttpException.class);
    }
}
