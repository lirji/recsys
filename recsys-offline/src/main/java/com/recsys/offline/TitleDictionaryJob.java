package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.content.TitleDictionary;
import com.recsys.content.persistence.model.CatalogTable;
import com.recsys.persistence.spring.SpringSqlSessions;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.IOException;
import java.nio.file.*;
import java.util.List;

/** 独立的词典写入入口。只服从部署指定范围和审批引用，不自动建表、创建授权或激活词典。 */
public final class TitleDictionaryJob implements OfflineJob {
    static final String NAME="title-dictionary";
    private final DriverManagerDataSource db;
    private final String scope;
    private final String approval;

    /** 由独立目录库受限写账号执行。 */
    public TitleDictionaryJob(@Value("${DATASET_JDBC_URL:}") String url,
                              @Value("${DATASET_DB_USER:}") String user,
                              @Value("${DATASET_DB_PASSWORD:}") String password,
                              @Value("${DICTIONARY_SCOPE:}") String scope,
                              @Value("${DICTIONARY_APPROVAL:}") String approval) {
        if(!url.startsWith("jdbc:postgresql://") || user.isBlank() || password.isBlank()
                || scope.isBlank() || approval.isBlank()) throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        db=new DriverManagerDataSource(url,user,password);
        this.scope=scope;
        this.approval=approval;
    }

    @Override public String name() { return NAME; }

    /** 先验证实际读取的完整字节和预期代，再开启事务。正向授权和有效期由内容库再次检查。 */
    @Override public void run(ApplicationArguments args) throws Exception {
        if(args.containsOption("chain-dir") || args.containsOption("chain-sha256")) {
            ReleaseAuditPlan.require(!args.containsOption("change") && !args.containsOption("change-sha256"));
            importChain(Path.of(JobArguments.text(args,"chain-dir","")),JobArguments.text(args,"chain-sha256",""),
                    new TitleDictionary.Key(scope,JobArguments.text(args,"generation","")),JobArguments.text(args,"dataset-id",""));
            return;
        }
        String pin=JobArguments.text(args,"change-sha256","");
        var change=read(Path.of(JobArguments.text(args,"change","")),pin);
        ReleaseAuditPlan.require(change.approval().equals(approval) && scope.equals(change.key().scope())
                && change.key().generation().equals(JobArguments.text(args,"generation",""))
                && change.dataset().equals(JobArguments.text(args,"dataset-id","")));
        var sql=new SqlSessionTemplate(SpringSqlSessions.create(db,"classpath*:mapper/content/primary/**/*.xml"));
        new TitleDictionary(sql,CatalogTable.OWNED,change.key(),change.dataset()).synchronize(change,pin);
    }

    record Chain(int schema,List<String> batches) {}

    /** 按外部摘要固定整条初建链。先校验全部文件与前后引用，提交时再按相同摘要逐批读取，失败从已提交水位恢复。 */
    private void importChain(Path dir,String pin,TitleDictionary.Key key,String dataset) throws Exception {
        Chain plan;
        try {
            plan=ReleaseAuditPlan.JSON.readValue(ReleaseAuditPlan.bytes(dir,pin),Chain.class);
        } catch(IOException invalid) {
            throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        }
        ReleaseAuditPlan.require(plan!=null && plan.schema==1 && !plan.batches.isEmpty() && plan.batches.size()<=512
                && plan.batches.stream().distinct().count()==plan.batches.size());
        String previous="0".repeat(64);
        int revision=0;
        for(String hash:plan.batches) {
            ReleaseAuditPlan.require(hash!=null && hash.matches("[0-9a-f]{64}"));
            var batch=read(dir.resolve(hash+".json"),hash);
            revision++;
            ReleaseAuditPlan.require(batch.key().equals(key) && approval.equals(batch.approval())
                    && dataset.equals(batch.dataset()) && batch.revision()==revision && previous.equals(batch.previous()));
            previous=hash;
        }
        var sql=new SqlSessionTemplate(SpringSqlSessions.create(db,"classpath*:mapper/content/primary/**/*.xml"));
        var dictionary=new TitleDictionary(sql,CatalogTable.OWNED,key,dataset);
        for(int index=dictionary.checkpoint(approval,plan.batches);index<plan.batches.size();index++) {
            String hash=plan.batches.get(index);
            dictionary.synchronize(read(dir.resolve(hash+".json"),hash),hash);
        }
        ReleaseAuditPlan.require(dictionary.checkpoint(approval,plan.batches)==plan.batches.size());
    }

    /** 拒绝符号链接、大文件、未固定来源、重复键、类型转换与缺失字段。错误消息不包含词典正文。 */
    static TitleDictionary.Change read(Path path,String pin) {
        final int limit=8*1024*1024;
        ReleaseAuditPlan.require(pin.matches("[0-9a-f]{64}") && path.isAbsolute()
                && Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS));
        try(var input=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) {
            var bytes=input.readNBytes(limit+1);
            ReleaseAuditPlan.require(bytes.length<=limit && JobRunService.hash(bytes).equals(pin));
            var change=ReleaseAuditPlan.JSON.readValue(bytes,TitleDictionary.Change.class);
            ReleaseAuditPlan.require(change!=null);
            return change;
        } catch(IOException|IllegalArgumentException e) {
            throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        }
    }
}
