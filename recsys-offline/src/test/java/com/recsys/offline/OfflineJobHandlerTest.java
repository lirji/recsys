package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.xxl.job.core.context.XxlJobContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 调度回执、配置白名单和计划摘要校验。 */
class OfflineJobHandlerTest {
    static final String PIN="f".repeat(64);
    @TempDir Path dir;
    @AfterEach void cleanup() { XxlJobContext.setXxlJobContext(null); }

    XxlJobContext context(String params) {
        var ctx=new XxlJobContext(1,params,12,0,"",0,1);
        XxlJobContext.setXxlJobContext(ctx);
        return ctx;
    }

    @Test void successOnlyAfterDurableResultAndFailuresHaveNoSecrets() throws Exception {
        var job=mock(ReleaseAuditJob.class);
        var handler=new OfflineJobHandler(job);
        var bad=context("import-items --job=dag");
        handler.audit();
        verifyNoInteractions(job);
        assertEquals(XxlJobContext.HANDLE_CODE_FAIL,bad.getHandleCode());
        var run=UUID.randomUUID();
        when(job.execute("RUN",PIN,0,"xxl/1/12")).thenReturn(
                new ReleaseAuditJob.Receipt("SUCCEEDED",run,2,true,List.of("ONNX")),
                new ReleaseAuditJob.Receipt("SUCCEEDED",run,2,false,List.of()))
                .thenThrow(new IllegalStateException("sensitive"));
        var ok=context(PIN);
        handler.audit();
        assertEquals(XxlJobContext.HANDLE_CODE_SUCCESS,ok.getHandleCode());
        assertTrue(ok.getHandleMsg().contains(run.toString()));
        var blocked=context(PIN);
        handler.audit();
        assertEquals(XxlJobContext.HANDLE_CODE_FAIL,blocked.getHandleCode());
        var failure=context(PIN);
        handler.audit();
        assertEquals(ErrorCode.JOB_EXECUTION_FAILED.code(),failure.getHandleMsg());
    }

    @Test void preflightNeverNeedsCredentialsAndRejectsSubstitutionBeforeRuntime() throws Exception {
        var env=new MockEnvironment().withProperty("JOBS_PLAN_DIR",dir.toString()).withProperty("JOBS_SCOPE","a");
        var job=new ReleaseAuditJob(env);
        var plan=new ReleaseAuditPlan(1,"RELEASE_AUDIT","a","test",30,1,"release-v1",
                PIN,20,"a:"+UUID.randomUUID(),PIN,"none","none","none","none","none");
        var bytes=ReleaseAuditPlan.JSON.writeValueAsBytes(plan);
        var pin=JobRunService.hash(bytes);
        var file=dir.resolve(pin+".json");
        Files.write(file,bytes);
        job.run(new DefaultApplicationArguments("--job=release-audit","--plan-sha256="+pin));
        assertThrows(PublicErrorException.class,()->job.run(new DefaultApplicationArguments("--plan-sha256="+pin,"--x=1")));
        assertThrows(PublicErrorException.class,()->job.execute("RUN","../../outside",0,"xxl"));
        assertThrows(PublicErrorException.class,()->job.execute("REGISTER",pin,0,"xxl"));
        assertThrows(PublicErrorException.class,()->job.execute("CANCEL",pin,0,"cli"));
        var wrong=new ReleaseAuditJob(env.withProperty("JOBS_SCOPE","b"));
        assertThrows(PublicErrorException.class,()->wrong.execute("VALIDATE",pin,0,"cli"));
        Files.writeString(file,"{}");
        assertThrows(PublicErrorException.class,()->job.execute("VALIDATE",pin,0,"cli"));
        Files.delete(file);
        var target=dir.resolve("other");
        Files.write(target,bytes);
        Files.createSymbolicLink(file,target);
        assertThrows(PublicErrorException.class,()->job.execute("VALIDATE",pin,0,"cli"));
    }
}
