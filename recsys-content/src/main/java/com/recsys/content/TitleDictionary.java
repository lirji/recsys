package com.recsys.content;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.common.query.TitleTerms;
import com.recsys.content.persistence.mapper.SearchPrefixMapper;
import com.recsys.content.persistence.model.CatalogTable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

/** 由内容所有者按完整文档维护受许可词典，读取只使用当前启用、未过期的代。 */
public final class TitleDictionary {
    public record Key(String scope,String generation) {
        public Key {
            require(scope!=null && scope.matches("[a-zA-Z0-9_-]{1,48}")
                    && generation!=null && generation.matches("[a-zA-Z0-9_-]{1,64}"));
        }
    }
    public record Head(String dataset,String approval,String tokenizer,long revision,String digest,boolean active,boolean valid) {}
    public record Word(String locale,String kind,String text,String reference,boolean suggest) {
        public Word {
            require(locale!=null && locale.matches("[a-z]{2}(-[A-Za-z]{2,8})?") && kind!=null
                    && Set.of("title","translation","alias","pinyin","initials").contains(kind)
                    && reference!=null && reference.matches("[a-zA-Z0-9_.:-]{1,128}") && text!=null && !text.isBlank()
                    && text.length()<=128 && text.equals(text.strip()) && !TitleTerms.normalize(text).isEmpty()
                    && text.codePoints().noneMatch(c->Character.isISOControl(c) || Character.getType(c)==Character.FORMAT));
        }
        /** 写读规范化共享同一代码。 */
        public String norm() { return TitleTerms.normalize(text); }
    }
    public record Document(long itemId,boolean deleted,List<Word> words) {
        public Document {
            require(itemId>0 && words!=null && words.size()<=32 && deleted==words.isEmpty());
            words=List.copyOf(words);
            require(words.stream().map(w->w.kind()+"/"+w.norm()).distinct().count()==words.size());
        }
    }
    public record Change(Key key,String dataset,String approval,long revision,String previous,List<Document> documents) {
        public Change {
            require(key!=null && dataset!=null && dataset.matches("[a-f0-9]{64}") && approval!=null && !approval.isBlank()
                    && revision>0 && previous!=null && previous.matches("[a-f0-9]{64}") && documents!=null
                    && !documents.isEmpty() && documents.size()<=500);
            documents=List.copyOf(documents);
            require(documents.stream().map(Document::itemId).distinct().count()==documents.size());
        }
    }
    public record Match(long itemId,String title,String category,String locale,String kind,String norm,String display,
                        double coverage,boolean suggest) {}
    public record Result(long revision,String digest,List<Match> matches) {
        public Result { matches=List.copyOf(matches); }
    }

    private final SearchPrefixMapper sql;
    private final TransactionTemplate tx;
    private final CatalogTable table;
    private final Key key;
    private final String dataset;

    /** 固定读取的目录来源、词典和语料，不允许参数覆盖。 */
    public TitleDictionary(SqlSessionTemplate sessions,CatalogTable table,Key key,String dataset) {
        this.sql=sessions.getMapper(SearchPrefixMapper.class);
        this.tx=new TransactionTemplate(new DataSourceTransactionManager(
                sessions.getSqlSessionFactory().getConfiguration().getEnvironment().getDataSource()));
        this.tx.setTimeout(20);
        this.table=Objects.requireNonNull(table);
        this.key=Objects.requireNonNull(key);
        require(dataset!=null && dataset.matches("[a-f0-9]{64}"));
        this.dataset=dataset;
    }

    /** 首次建库或中断恢复只能从同一外部清单已确认的前缀接续。水位在每批写入时再次带锁验证。 */
    public int checkpoint(String approval,List<String> chain) {
        var head=sql.head(key,false);
        require(compatible(head) && head.approval.equals(approval) && head.revision>=0 && head.revision<=chain.size()
                && head.digest.equals(head.revision==0?"0".repeat(64):chain.get((int)head.revision-1)));
        return (int)head.revision;
    }

    /** 单批顺序推进，重复同摘要返回 false，缺口或同号异文拒绝，删除后保留版本护栏。 */
    public boolean synchronize(Change batch,String digest) {
        require(batch!=null && key.equals(batch.key) && dataset.equals(batch.dataset)
                && digest!=null && digest.matches("[a-f0-9]{64}"));
        return Boolean.TRUE.equals(tx.execute(status->{
            var h=sql.head(key,true);
            require(compatible(h) && h.approval.equals(batch.approval));
            if(h.revision==batch.revision) {
                require(h.digest.equals(digest));
                return false;
            }
            require(h.revision+1==batch.revision && h.digest.equals(batch.previous) && !digest.equals(batch.previous));
            for(var row:batch.documents) {
                require(sql.document(key,batch.revision,row)==1);
                sql.clearTerms(key,row.itemId);
                if(!row.deleted) {
                    require(sql.words(key,batch.revision,row.itemId,row.words)==row.words.size());
                    var terms=row.words.stream().flatMap(w->TitleTerms.indexGrams(w.norm()).stream()).distinct().sorted().toList();
                    for(int start=0;start<terms.size();start+=512) {
                        var slice=terms.subList(start,Math.min(terms.size(),start+512));
                        require(sql.terms(key,row.itemId,slice)==slice.size());
                    }
                }
                sql.retire(key,batch.revision,row.itemId);
            }
            require(sql.advance(key,batch.revision,digest)==1);
            return true;
        }));
    }

    /** 读前和读后核对同一水位，不把撤权、变代或数据库故障误报为零结果。 */
    public Result candidates(String query,String locale,boolean prefix,int limit) {
        require(query!=null && query.length()<=128 && limit>0 && limit<=512
                && locale!=null && locale.matches("[a-z]{2}(-[A-Za-z]{2,8})?"));
        var before=current();
        var norm=TitleTerms.normalize(query);
        if(norm.isEmpty()) return new Result(before.revision,before.digest,List.of());
        var rows=sql.candidates(key,table,before.revision,norm,TitleTerms.grams(norm),prefix,locale,limit);
        if(!before.equals(current())) throw new IllegalStateException("词典在读取期间已变化");
        return new Result(before.revision,before.digest,rows);
    }

    /** 独立的受权版本检查也用于联想结果返回前。 */
    public Head current() {
        var h=sql.head(key,false);
        if(!compatible(h) || !h.active || h.revision==0) throw new IllegalStateException("词典尚未准入");
        return h;
    }

    private boolean compatible(Head h) {
        return h!=null && dataset.equals(h.dataset) && TitleTerms.VERSION.equals(h.tokenizer) && h.valid;
    }

    private static void require(boolean ok) {
        if(!ok) throw new PublicErrorException(ErrorCode.VALIDATION_FAILED);
    }
}
