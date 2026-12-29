package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.primary.ExperimentReportMapper;
import com.recsys.offline.persistence.mapper.primary.ExperimentReportMapper.Run;
import com.recsys.offline.persistence.mapper.primary.ReportPublicationMapper;
import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 报表按固定统计窗口和同一数据库快照绑定。保留暂存原文，兼容文件落盘前退出。 */
@Component
@ConditionalOnProperty(name="recsys.offline.experiment-context.enabled",havingValue="true")
public class ExperimentReportBinding {
    static final String PREFIX="ab-report-bound-";
    static final int MAX_BYTES=4*1024*1024;
    private final ExperimentReportMapper mapper;
    private final ReportPublicationMapper reports;
    private final TransactionTemplate tx;
    private final String scope;
    private final ZoneId zone;

    public ExperimentReportBinding(ExperimentReportMapper mapper,ReportPublicationMapper reports,
            @Qualifier("dataSource") DataSource ds,@Value("${recsys.integration.scope}") String scope,
            @Value("${recsys.offline.experiment-context.zone}") String zone) {
        this.mapper=mapper;this.reports=reports;
        if(!scope.matches("[A-Za-z0-9_-]{1,48}")) throw new IllegalArgumentException("报表范围无效");
        this.scope=scope; this.zone=ZoneId.of(zone);
        tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        tx.setTimeout(120);
    }

    @FunctionalInterface interface Render {
        void write(String since,String until,Path file) throws Exception;
    }

    private long millis(String value) {
        try {
            var time=value.length()==10?LocalDate.parse(value).atStartOfDay():LocalDateTime.parse(value.replace(' ','T'));
            var offsets=zone.getRules().getValidOffsets(time);
            if(offsets.size()!=1 || time.getNano()%1000000!=0) throw new DateTimeException("模糊时间边界");
            return time.toInstant(offsets.getFirst()).toEpochMilli();
        } catch(DateTimeException e){ throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT); }
    }

    private String timestamp(long ms) { return Instant.ofEpochMilli(ms).atZone(zone).toLocalDateTime().toString(); }

    /** V22 仅绑定相同隔离范围的 UTC 窗口，不用宿主机时区推断边界。 */
    void generateEvidence(Path dir, AbEvidenceJob.Plan p, Render render) throws IOException {
        if (!scope.equals(p.scope()) || !zone.normalized().equals(ZoneOffset.UTC))
            throw new IllegalArgumentException("实验快照范围或时区冲突");
        generate(dir,p.source(),p.scene(),timestamp(p.start()),timestamp(p.end()),p.preDays(),render);
    }

    /** 不带 since 的全量旧作业由调用方保留旧格式，不生成虚构历史。 */
    void generate(Path directory,String source,String scene,String since,String until,int preDays,Render render) throws IOException {
        Files.createDirectories(directory);
        String id=UUID.randomUUID().toString();
        String name=PREFIX+java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(LocalDateTime.now(zone))+"-"+id+".csv";
        Path tmp=Files.createTempFile(directory,".ab-",".partial");
        try {
            tx.executeWithoutResult(t->{
                long cutoff=mapper.cutoff(zone.getId());
                long start=millis(since),end=until==null?cutoff:millis(until);
                if(start<0 || start>=end || end>cutoff || millis(timestamp(end))!=end)
                    throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
                try {
                    render.write(timestamp(start),timestamp(end),tmp);
                    byte[] bytes=content(tmp);
                    var run=new Run(scope,id,name,source,scene,zone.getId(),start,end,digest(bytes),bytes,preDays);
                    if(mapper.prepare(run)!=1) throw new IllegalStateException("报表登记失败");
                    mapper.capture(run);
                } catch(RuntimeException e){ throw e; }
                catch(Exception e){ throw new IllegalStateException("报表生成失败",e); }
            });
            // 数据库已提交后才公开成品名，硬链接创建遇同名文件原子失败。
            Files.createLink(directory.resolve(name),tmp);
        } finally { Files.deleteIfExists(tmp); }
    }

    /** 进程退出后重建未发布原文件，既有同名文件绝不覆盖。 */
    void recover(Path dir) throws IOException {
        for(var row:mapper.pending(scope)) {
            if(!row.fileName().matches("ab-report-bound-[0-9]{8}-[0-9]{6}-[0-9a-f-]{36}[.]csv")
                    || !digest(row.content()).equals(row.digest())) throw new IOException("暂存报表校验失败");
            var target=dir.resolve(row.fileName());
            if(Files.exists(target)) continue;
            var tmp=Files.createTempFile(dir,".ab-",".partial");
            try { Files.write(tmp,row.content()); Files.createLink(target,tmp); }
            finally { Files.deleteIfExists(tmp); }
        }
    }

    static byte[] content(Path p) throws IOException {
        try(var stream=Files.newInputStream(p,LinkOption.NOFOLLOW_LINKS)) {
            var bytes=stream.readNBytes(MAX_BYTES+1);
            if(bytes.length>MAX_BYTES) throw new IOException("报表超过绑定大小上限");
            return bytes;
        }
    }

    static String digest(byte[] content) {
        try {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));}
        catch(java.security.NoSuchAlgorithmException e){ throw new IllegalStateException(e); }
    }

    /** 同一文件对应一份结构化记录和一组冻结片段，重复发布只接受原内容。 */
    int publish(ReportPublicationMapper.Report report,byte[] content) {
        return tx.execute(t->{
            String state=mapper.lock(scope,report.name(),digest(content));
            if("PUBLISHED".equals(state)) return 0;
            if(!"READY".equals(state) || reports.publishIfAbsent(report)!=1 || mapper.publish(scope,report.name())!=1)
                throw new IllegalStateException("受管文件内容或身份冲突");
            return 1;
        });
    }
}
