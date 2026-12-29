package com.recsys.console.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.error.ErrorCode;
import com.recsys.console.persistence.mapper.primary.ExperimentContextMapper;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.file.*;
import java.security.*;
import java.util.HexFormat;

/** 精确绑定报表文件与该次运行的冻结投影，禁止用文件日期或当前实验配置补空档。 */
@RestController
@ConditionalOnProperty(name="recsys.console.experiment-context.enabled",havingValue="true")
public class ExperimentContextController {
    private final ExperimentContextMapper reports;
    private final ResourceAccess access;
    private final ObjectMapper json;
    private final Path root;

    public ExperimentContextController(ExperimentContextMapper reports,ResourceAccess access,ObjectMapper json,
            @Value("${recsys.console.eval-dir:../recsys-offline/eval}")String root) {
        this.reports=reports; this.access=access; this.json=json;
        this.root=Path.of(root).toAbsolutePath().normalize();
    }

    /** 同时要求报表与配置权限，回退目录中若出现同名异内容文件则拒绝关联。 */
    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping(value="/api/console/report/experiment-context",produces="application/json")
    public JsonNode read(@RequestParam String name) {
        if(name.length()>256 || !name.matches("ab-report-[A-Za-z0-9._-]+[.]csv") || name.contains(".."))
            throw new PublicHttpException(ErrorCode.BAD_REQUEST);
        if(!access.allows("report",name,"view") || !access.allows("experiment","current","view"))
            throw new PublicHttpException(ErrorCode.NOT_FOUND);
        try {
            var result=reports.context(access.scope(),name);
            if(result==null) throw new PublicHttpException(ErrorCode.NOT_FOUND);
            Path local=root.resolve(name);
            if(!Files.notExists(local,LinkOption.NOFOLLOW_LINKS)) {
                if(!Files.isRegularFile(local,LinkOption.NOFOLLOW_LINKS)) throw new IOException("无效回退文件");
                try(var in=Files.newInputStream(local,LinkOption.NOFOLLOW_LINKS)) {
                    byte[] bytes=in.readNBytes(4194305);
                    String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                    if(bytes.length>4194304 || !digest.equals(result.digest()))
                        throw new PublicHttpException(ErrorCode.CONFLICT);
                }
            }
            if(reports.audit(access.scope(),access.actor(),"report-context",name)!=1)
                throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
            return json.readTree(result.context());
        } catch(IOException | NoSuchAlgorithmException | DataAccessException e) {
            throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
        }
    }
}
