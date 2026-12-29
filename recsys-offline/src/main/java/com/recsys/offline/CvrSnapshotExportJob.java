package com.recsys.offline;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectReader;
import com.recsys.offline.persistence.mapper.primary.AdCvrInputMapper;
import com.recsys.offline.persistence.model.AdEventSource;
import com.recsys.rank.FeatureAssembler;
import org.springframework.boot.ApplicationArguments;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.mybatis.spring.SqlSessionTemplate;
import com.recsys.persistence.spring.SpringSqlSessions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.*;
import java.util.*;

import static com.recsys.offline.FrozenAdCvrSamples.*;

/** 仅物化事先逐行获准的来源。审批文件没有原始请求、用户或广告标识，缺少当时特征保留缺失。 */
public final class CvrSnapshotExportJob implements OfflineJob {
    static final String NAME="export-cvr-snapshot";
    private static final int MAX_BYTES=64*1024*1024;
    private static final ObjectReader PROOFS=JSON.readerFor(Proof.class)
            .with(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .without(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
    private final TransactionTemplate tx;
    private final AdCvrInputMapper input;

    record Slice(int partition,long first,long next) {}
    record Evidence(long id,String rowSha256,Instant visibleAt,Feature feature,int partition,long offset) {}
    record Proof(int schemaVersion,String mode,String approvalRef,String database,String schema,
                 Instant validUntil,Window window,List<String> featureOrder,Map<String,String> shardChecks,
                 List<Slice> slices,List<Evidence> events) {}
    record Receipt(String proofSha256,String snapshotSha256,int events,List<Slice> slices,Map<String,String> shardChecks) {}
    private record Position(int partition,long offset) {}

    /** 导出使用单独的只读连接。其他分片和默认离线写账号不参与初始化。 */
    @Autowired
    public CvrSnapshotExportJob() throws Exception {
        this(source());
    }

    private static DataSource source() {
        String url=System.getenv("DATASET_JDBC_URL");
        String user=System.getenv("DATASET_DB_USER");
        String password=System.getenv("DATASET_DB_PASSWORD");
        require(url!=null && url.startsWith("jdbc:postgresql://") && user!=null && !user.isBlank()
                && password!=null && !password.isBlank());
        return new DriverManagerDataSource(url,user,password);
    }

    private CvrSnapshotExportJob(DataSource ds) throws Exception {
        this(ds,new SqlSessionTemplate(SpringSqlSessions.create(ds,"classpath*:mapper/offline/primary/AdCvrInputMapper.xml"))
                .getMapper(AdCvrInputMapper.class));
    }

    /** 与已有核对使用相同的映射器，强制只读、可重复读事务。 */
    CvrSnapshotExportJob(DataSource ds,AdCvrInputMapper input) {
        this.input=input;
        this.tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        tx.setReadOnly(true);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        tx.setTimeout(120);
    }

    /** 受控执行器固定输入、输出和来源，不提供任意导出参数。 */
    @Override public String name() { return NAME; }

    /** 导出准入与后续训练快照的准入独立。汇总回执不含业务字段。 */
    @Override public void run(ApplicationArguments args) throws Exception {
        require(args.getOptionNames().stream().noneMatch(k->k.startsWith("cvr-") || k.equals("ad-event-table")));
        String root=System.getenv("RECSYS_CVR_EXPORT_DIR");
        require(root!=null && !root.isBlank());
        export(Path.of(root),System.getenv("RECSYS_CVR_EXPORT_SHA256"),System.getenv("RECSYS_CVR_SOURCE_ID"),Clock.systemUTC());
    }

    /** 工作目录由执行器单独分配，审批、快照和回执只有当前用户可读。 */
    Receipt export(Path root,String pin,String sourceId,Clock clock) throws Exception {
        require(root.isAbsolute() && Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS)
                && Files.getPosixFilePermissions(root).equals(PosixFilePermissions.fromString("rwx------"))
                && pin!=null && pin.matches("[a-f0-9]{64}") && sourceId!=null && !sourceId.isBlank());
        Path file=root.resolve("proof.json");
        require(Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS));
        byte[] bytes;
        try(var in=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)) { bytes=in.readNBytes(MAX_BYTES+1); }
        require(bytes.length<=MAX_BYTES && digest(bytes).equals(pin));
        Proof p=PROOFS.readValue(bytes);
        Window w=p.window();
        require(p.schemaVersion()==1 && Set.of("APPROVED","SYNTHETIC").contains(p.mode())
                && p.approvalRef()!=null && !p.approvalRef().isBlank() && clock.instant().isBefore(p.validUntil())
                && p.featureOrder().equals(FeatureAssembler.FEATURE_ORDER) && w!=null && sourceId.equals(w.sourceId())
                && w.snapshotId()!=null && !w.snapshotId().isBlank() && w.start().isBefore(w.split())
                && w.split().isBefore(w.cutoff()) && w.horizonSeconds()>0 && !w.watermark().isBefore(w.start())
                && w.gaps().isEmpty() && !p.events().isEmpty() && p.events().size()<=100_000
                && p.shardChecks().keySet().equals(Set.of("ds_0","ds_1"))
                && p.shardChecks().values().stream().allMatch(s->s.matches("[0-9a-f]{64}")));
        var source=AdEventSource.fromCode(w.source());
        var proofs=validateOffsets(p);
        var rows=tx.execute(status->read(p,source,proofs));
        var snapshot=new Snapshot(1,p.mode(),p.approvalRef(),w,p.featureOrder(),rows);
        byte[] data=JSON.writeValueAsBytes(snapshot);
        require(data.length<=MAX_BYTES && clock.instant().isBefore(p.validUntil()));
        var receipt=new Receipt(pin,digest(data),rows.size(),p.slices(),p.shardChecks());
        // 原子发布整个目录。独占目录避免两个执行者同时覆盖一批。
        Path target=root.resolve("frozen");
        require(!Files.exists(target,LinkOption.NOFOLLOW_LINKS));
        Path staging=Files.createDirectory(root.resolve(".writing"),PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString("rwx------")));
        boolean moved=false;
        try {
            Files.write(staging.resolve("snapshot.json"),data,StandardOpenOption.CREATE_NEW);
            Files.write(staging.resolve("receipt.json"),JSON.writeValueAsBytes(receipt),StandardOpenOption.CREATE_NEW);
            require(clock.instant().isBefore(p.validUntil()));
            Files.move(staging,target,StandardCopyOption.ATOMIC_MOVE);
            moved=true;
        } finally {
            if(!moved) {
                Files.deleteIfExists(staging.resolve("receipt.json"));
                Files.deleteIfExists(staging.resolve("snapshot.json"));
                Files.deleteIfExists(staging);
            }
        }
        return receipt;
    }

    /** 区间是源端在给定时窗及类型上签准的专用导出流位点，不能用业务最大 ID 代替。 */
    private Map<Long,Evidence> validateOffsets(Proof p) {
        var ranges=new HashMap<Integer,Slice>();
        long count=0;
        for(Slice s:p.slices()) {
            require(s.partition()>=0 && s.first()>=0 && s.next()>s.first() && ranges.put(s.partition(),s)==null);
            count=Math.addExact(count,s.next()-s.first());
        }
        require(count==p.events().size());
        var used=new HashSet<Position>();
        var proofs=new HashMap<Long,Evidence>();
        for(Evidence e:p.events()) {
            var s=ranges.get(e.partition());
            require(s!=null && e.offset()>=s.first() && e.offset()<s.next()
                    && used.add(new Position(e.partition(),e.offset())) && proofs.put(e.id(),e)==null);
        }
        return proofs;
    }

    /** 按事件时间和原始 ID 逐页取数，新增、漏项、晚到或同号换载荷均使整批无效。 */
    private List<Row> read(Proof p,AdEventSource source,Map<Long,Evidence> proofs) {
        var origin=input.origin(source);
        require(origin!=null && origin.readOnly() && origin.repeatableRead() && origin.databaseName().equals(p.database())
                && origin.schemaName().equals(p.schema()) && !input.hasUndated(source));
        var w=p.window();
        var zone=ZoneOffset.of(w.zone());
        var start=LocalDateTime.ofInstant(w.start(),zone);
        var end=LocalDateTime.ofInstant(w.cutoff(),zone);
        var rows=new ArrayList<Row>();
        AdCvrInputMapper.Event cursor=null;
        for(;;) {
            var page=input.page(source,start,end,cursor,1000);
            for(var e:page) {
                Instant at=e.ts().toInstant(zone);
                var r=proofs.remove(e.id());
                require(r!=null && r.visibleAt()!=null && !r.visibleAt().isBefore(at)
                        && (e.kind().equals("CLICK") || r.feature()==null));
                var row=new Row(e.id(),e.kind(),e.requestId(),e.userId(),e.adId(),at,r.visibleAt(),r.feature());
                require(rowHash(row).equals(r.rowSha256()));
                rows.add(row);
                cursor=e;
            }
            if(page.size()<1000) break;
        }
        require(proofs.isEmpty());
        return rows;
    }

    /** 使用固定列序的 UTF-8 JSON，区分 null、空串、数值与文本，时间统一为 UTC。 */
    static String rowHash(Row r) {
        try {
            return digest(JSON.writeValueAsBytes(Arrays.asList(r.id(),r.kind(),r.requestId(),r.userId(),r.adId(),r.at())));
        } catch(Exception invalid) {
            throw new IllegalArgumentException("事件不能按约定编码");
        }
    }
}
