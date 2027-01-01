package com.recsys.offline;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.AbEvidenceJob.*;
import com.recsys.offline.FrozenFeedback.*;
import com.recsys.offline.VerifiedExperimentJob.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** 两次各 400 个用户。先验登记、执行证据与可见事实分别冻结，统计真值由独立行号构造。 */
class VerifiedExperimentJobTest {
    static final ObjectMapper JSON=new ObjectMapper();
    static final String DATA="a".repeat(64), MODEL="b".repeat(64), LAYERS="c".repeat(64);
    static final long T=100_000_000;
    @TempDir Path root;
    final VerifiedExperimentJob job=new VerifiedExperimentJob();
    private final Map<String,ObjectNode> files=new HashMap<>();
    private boolean formal;

    private void setup(boolean formal) {
        this.formal=formal;
        String source=formal?"VERIFIED_VISIBLE":"SANDBOX";
        var aa=new Period("v1-aa",T,T+10000,"1".repeat(64));
        var ab=new Period("v2-ab",T+20000,T+30000,"2".repeat(64));
        var d=new Design(1,"trial","approval","test",source,"feed",T-86400000,DATA,"policy","base",MODEL,LAYERS,
                aa,ab,1,1000,20,.05,.8,.15,.05,0,5000,.25,1,.01,.12,100,.02,.8);
        files.put("design",JSON.valueToTree(d));
        files.put("trial",JSON.valueToTree(new Trial("",1,"run1",T+40000,stage(d,aa,true),stage(d,ab,false))));
    }

    private Execution stage(Design d,Period period,boolean aa) {
        var name=aa?"aa":"ab";
        var source=d.source();
        var p=new Plan("test",source,"feed",period.version(),"base",MODEL,period.start(),period.end(),1,
                1000,period.end()+1000,true,400,20,.05,.8,.15,.05,0);
        List<Visible> visible=new ArrayList<>();
        List<Action> actions=new ArrayList<>();
        List<Request> requests=new ArrayList<>();
        for(int i=0;i<400;i++) {
            var arm=i<200?"v1":aa?"placebo":"onnx";
            boolean model=arm.equals("onnx");
            boolean fallback=model && i==201;
            String subject="private-subject-"+i;
            for(boolean pre:List.of(true,false)) {
                String id=name+(pre?"-pre-":"-live-")+i;
                long at=period.start()+i+100-(pre?5000:0);
                var exposure=new Exposure(id,subject,"item",at,source,true,arm,p.version(),model?"onnx":"v1",
                        model && !fallback?"onnx":"rule",fallback?"not_ready":"ok",model && !fallback?MODEL:"base");
                var row=new Visible(p.scope(),p.scene(),d.policy(),at-5,at+100,true,exposure);
                visible.add(row);
                if(i==0 && !pre) visible.add(row);
                boolean clicked=pre?i%3==0:model?i%2==0:i%4==0;
                if(clicked) {
                    var event=new Action(p.scope(),p.scene(),d.policy(),p.version(),"CLICK",
                            new Click(id+"-click",id,subject,"item",at+1,source,true,arm));
                    actions.add(event);
                    if(i==0 && !pre) actions.add(event);
                }
                if(!pre) requests.add(new Request(name+i,subject,arm,p.version(),LAYERS,"node",at-10,5,true,List.of(id)));
            }
        }
        requests.add(requests.getFirst());
        files.put(name,JSON.valueToTree(new Snapshot(1,DATA,"approval","policy",p,visible,actions,List.of(),List.of())));
        return new Execution("",period.deployment(),p.start(),p.end(),400,List.of("node"),requests);
    }

    private String write(String file) throws Exception {
        var bytes=JSON.writeValueAsBytes(files.get(file));
        Files.write(root.resolve(file+".json"),bytes);
        return ExperimentReportBinding.digest(bytes);
    }

    private String prepare() throws Exception {
        var t=files.get("trial");
        t.put("design",write("design"));
        for(String stage:List.of("aa","ab")) ((ObjectNode)t.get(stage)).put("observations",write(stage));
        return write("trial");
    }

    private JsonNode execute() throws Exception {
        String pin=prepare();
        var t=files.get("trial");
        var auth=formal?new Authorization(pin,t.get("design").asText(),t.at("/aa/observations").asText(),
                t.at("/ab/observations").asText()):new Authorization(null,null,null,null);
        job.execute(root,pin,auth);
        job.execute(root,pin,auth);
        String raw=Files.readString(root.resolve("report.json"));
        assertFalse(raw.contains("private-subject-"));
        return JSON.readTree(raw);
    }

    @Test void diagnosticNeverPromotesAndReportsUserClusteredValues() throws Exception {
        setup(false);
        var report=execute();
        assertEquals("ISOLATED_ONLY",report.required("status").asText(),report.get("blockers").toString());
        assertEquals("WITHHELD",report.get("conclusion").asText());
        assertEquals(.25,report.at("/aa/placebo_ctr").asDouble());
        assertEquals(1,report.at("/ab/fallback").asInt());
        assertEquals(200,report.at("/ab/onnx_users").asInt());
        assertEquals(.25,report.at("/ab/raw_diff").asDouble());
        assertEquals(1,report.at("/ab/raw_lift").asDouble());
        assertEquals(1,report.at("/ab/request_replays").asInt());
        assertEquals(.375,report.at("/ab/visible_ctr").asDouble());
        assertEquals(1,report.at("/ab/receipt_replays").asInt());
        assertEquals(1,report.at("/ab/action_replays").asInt());
        assertTrue(report.at("/ab/cuped_p").isNumber());
        assertTrue(report.at("/ab/raw_lo").asDouble()>0);
        String target=System.getProperty("experiment.test.export");
        if(target!=null) {
            var out=Files.createDirectory(Path.of(target));
            for(String name:files.keySet()) Files.copy(root.resolve(name+".json"),out.resolve(name+".json"));
            Files.copy(root.resolve("report.json"),out.resolve("report.json"));
        }
    }

    @Test void signedReadoutBindsEveryInputAndCannotBeReplaced() throws Exception {
        setup(true);
        String pin=prepare();
        assertThrows(PublicErrorException.class,()->job.execute(root,pin,new Authorization(pin,null,null,null)));
        var report=execute();
        assertEquals("REVIEWABLE",report.get("status").asText());
        assertEquals("WITHHELD",report.get("conclusion").asText());
        files.get("trial").put("run","replacement");
        assertThrows(PublicErrorException.class,this::execute);
        assertEquals(report,JSON.readTree(root.resolve("report.json").toFile()));
    }

    @Test void invisibleFirstRequestStillDefinesTheAssignedArm() throws Exception {
        setup(false);
        var execution=(ObjectNode)files.get("trial").get("ab");
        var batch=(ArrayNode)execution.get("requests");
        var initial=((ObjectNode)batch.get(202)).deepCopy();
        initial.put("id","first").put("at",T+20000).put("arm","v1").putArray("exposures");
        batch.add(initial);
        execution.put("expectedRequests",401);
        var result=execute().get("ab");
        assertEquals(1,result.get("crossed_assigned_users").asInt());
        assertEquals(201,result.get("v1_assigned_users").asInt());
        assertEquals(201,result.get("v1_assigned_visible").asInt());
        assertEquals(51,result.get("v1_assigned_clicks").asInt());
        assertEquals(200,result.get("v1_users").asInt());
        assertEquals(50,result.get("v1_clicks").asInt());
        assertEquals(200,result.get("auditable_onnx").asInt());
        assertEquals(400,result.get("unique_visible").asInt());
    }

    @Test void foreignDeliveryCannotEnterEitherSideOfTheRatio() throws Exception {
        setup(false);
        ((ObjectNode)files.get("trial").at("/ab/requests/202")).put("user","other");
        var result=execute().get("ab");
        assertEquals(1,result.get("unbound_receipts").asInt());
        assertEquals(399,result.get("unique_visible").asInt());
        assertEquals(149,result.get("unique_clicked").asInt());
        assertEquals("INCOMPLETE",result.get("window_state").asText());
        assertTrue(result.get("visible_ctr").isNull());
        assertTrue(result.get("blockers").asText().contains("UNBOUND_EXPOSURE"));
    }

    @Test void duplicateRequestMustMatchAndTwoOwnersCannotClaimOneVisible() throws Exception {
        setup(false);
        var execution = (ObjectNode) files.get("trial").get("ab");
        var batch = (ArrayNode) execution.get("requests");
        var competing = ((ObjectNode) batch.get(202)).deepCopy().put("durationMs", 6);
        batch.add(competing);
        assertThrows(PublicErrorException.class, this::execute);
        assertFalse(Files.exists(root.resolve("report.json")));

        competing.put("id", "other-request");
        execution.put("expectedRequests", 401);
        var report = execute();
        assertEquals("BLOCKED", report.get("status").asText());
        assertEquals(1, report.at("/ab/unbound_receipts").asInt());
        assertTrue(report.at("/ab/visible_ctr").isNull());
    }

    @Test void maturityAssignmentMembershipAndUnlinkedDeliveryAllBlock() throws Exception {
        setup(true);
        ((ObjectNode)files.get("ab").get("plan")).put("watermark",T+30000);
        var batch=(ArrayNode)files.get("trial").at("/ab/requests");
        ((ObjectNode)batch.get(206)).put("member","unknown");
        ((ObjectNode)batch.get(207)).put("fixedLayers",DATA);
        ((ObjectNode)batch.get(208)).put("user","private-subject-7");
        for(int i=0;i<25;i++) ((ObjectNode)batch.get(i+10)).put("durationMs",120);
        var report=execute();
        var failures=report.get("blockers").toString();
        for(String key:List.of("AB_WINDOW","AB_EXECUTION_DRIFT","AB_UNBOUND_EXPOSURE","AB_GUARDRAIL","AB_ASSIGNMENT_DRIFT"))
            assertTrue(failures.contains(key),failures);
        assertEquals("WITHHELD",report.get("conclusion").asText());
        assertTrue(report.at("/ab/raw_lift").isMissingNode());
    }

    @Test void zeroBaseAndInsufficientPowerDoNotManufactureRelativeGain() throws Exception {
        setup(true);
        var clicks=(ArrayNode)files.get("ab").get("actions");
        for(int i=clicks.size()-1;i>=0;i--) if(clicks.get(i).at("/fact/arm").asText().equals("v1")
                && clicks.get(i).at("/fact/exposure").asText().contains("-live-")) clicks.remove(i);
        files.get("design").put("designEffect",30).put("treatmentBps",3000);
        var report=execute();
        assertTrue(report.at("/ab/raw_lift").isNull());
        assertTrue(report.get("blockers").toString().contains("AB_POWER"));
        assertTrue(report.get("blockers").toString().contains("AB_RATIO_MISMATCH"));
        assertEquals("BLOCKED",report.get("status").asText());
    }

    private ObjectNode exposure(String phase,String id) {
        for(var row:files.get(phase).get("visible")) {
            if(row.at("/fact/id").asText().equals(id)) return (ObjectNode)row.get("fact");
        }
        throw new AssertionError("未找到目标曝光");
    }

    @Test void crossedSubjectRemainsInFirstVisibleArmAndContaminationIsNotFiltered() throws Exception {
        setup(true);
        exposure("ab","ab-live-201").put("user","private-subject-5");
        ((ObjectNode)files.get("trial").at("/ab/requests/201")).put("user","private-subject-5");
        var report=execute();
        assertTrue(report.get("blockers").toString().contains("AB_CONTAMINATION"));
        assertEquals(201,report.at("/ab/v1_exposures").asInt());
        assertEquals(199,report.at("/ab/onnx_users").asInt());
        assertEquals(1,report.at("/ab/crossed_users").asInt());
        assertEquals(1,report.at("/ab/fallback").asInt());
    }

    @Test void nominallyEqualArmsMustMeetDeclaredEquivalenceMargin() throws Exception {
        setup(true);
        files.get("design").put("aaMargin",.001);
        var report=execute();
        assertEquals("BLOCKED",report.get("status").asText());
        assertTrue(report.get("blockers").toString().contains("AA_NOT_EQUIVALENT"));
    }

    @Test void failedPlaceboEvidenceAndTamperedPlanBlockJudgement() throws Exception {
        setup(false);
        exposure("aa","aa-live-201").put("requested","onnx");
        assertTrue(execute().get("blockers").toString().contains("AA_MISSING_EVIDENCE"));
        var separate=Files.createTempDirectory(root,"other");
        root=separate;
        setup(false);
        files.get("design").put("alpha",.1);
        assertThrows(PublicErrorException.class,this::execute);
        assertFalse(Files.exists(root.resolve("report.json")));
    }
}
