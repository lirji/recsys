package com.recsys.proto.pilot;

import com.google.protobuf.ByteString;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.common.ad.pilot.*;
import com.recsys.proto.pilot.v1.*;
import java.util.List;
import java.util.UUID;

/** 隔离交易的显式双向映射，不接受动态类型或任意序列化对象。 */
public final class PilotWire {
    private PilotWire() {}

    /** 拒绝可被缩写、大小写或别名重复表达的命令身份。 */
    public static UUID uuid(String raw) {
        var value=UUID.fromString(raw);
        if(!value.toString().equals(raw)) throw new IllegalArgumentException("无效命令编号");
        return value;
    }

    /** 原样保留 Identity 的标识、精度和可选值。 */
    public static Identity encode(PersonalIdentity v) {
        var out=Identity.newBuilder();
        out.setScope(v.scope());
        out.setSubject(v.subject());
        out.setSource(v.source());
        out.setDevice(v.device());
        return out.build();
    }

    /** 解码 Identity 时严格识别业务枚举和规范 UUID。 */
    public static PersonalIdentity decode(Identity p) {
        return new PersonalIdentity(
                p.getScope(),
                p.getSubject(),
                p.getSource(),
                p.getDevice());
    }

    /** 原样保留 PlacementRequest 的标识、精度和可选值。 */
    public static PlacementRequest encode(PilotDelivery.Request v) {
        var out=PlacementRequest.newBuilder();
        out.setPlacement(v.placement());
        out.setScene(v.scene());
        out.setSize(v.size());
        out.setContextRef(v.contextRef().toString());
        return out.build();
    }

    /** 解码 PlacementRequest 时严格识别业务枚举和规范 UUID。 */
    public static PilotDelivery.Request decode(PlacementRequest p) {
        return new PilotDelivery.Request(
                p.getPlacement(),
                p.getScene(),
                p.getSize(),
                uuid(p.getContextRef()));
    }

    /** 原样保留 OrganicContext 的标识、精度和可选值。 */
    public static OrganicContext encode(PilotDelivery.Context v) {
        var out=OrganicContext.newBuilder();
        out.addAllItems(v.items());
        out.setExpiresMs(v.expiresMs());
        return out.build();
    }

    /** 解码 OrganicContext 时严格识别业务枚举和规范 UUID。 */
    public static PilotDelivery.Context decode(OrganicContext p) {
        return new PilotDelivery.Context(
                List.copyOf(p.getItemsList()),
                p.getExpiresMs());
    }

    /** 原样保留 ProofRequest 的标识、精度和可选值。 */
    public static ProofRequest encode(PilotDelivery.ReceiptRequest v) {
        var out=ProofRequest.newBuilder();
        out.setQualificationRef(v.qualificationRef().toString());
        out.setKind(v.kind().name());
        out.setPosition(v.position());
        out.setRatioBps(v.ratioBps());
        out.setContinuousMs(v.continuousMs());
        out.setHidden(v.hidden());
        return out.build();
    }

    /** 解码 ProofRequest 时严格识别业务枚举和规范 UUID。 */
    public static PilotDelivery.ReceiptRequest decode(ProofRequest p) {
        return new PilotDelivery.ReceiptRequest(
                uuid(p.getQualificationRef()),
                PilotDelivery.Kind.valueOf(p.getKind()),
                p.getPosition(),
                p.getRatioBps(),
                p.getContinuousMs(),
                p.getHidden());
    }

    /** 原样保留 Slot 的标识、精度和可选值。 */
    public static Slot encode(PilotDelivery.Slot v) {
        var out=Slot.newBuilder();
        out.setPosition(v.position());
        out.setItemId(v.itemId());
        out.setSponsored(v.sponsored());
        if(v.title()!=null) out.setTitle(v.title());
        return out.build();
    }

    /** 解码 Slot 时严格识别业务枚举和规范 UUID。 */
    public static PilotDelivery.Slot decode(Slot p) {
        return new PilotDelivery.Slot(
                p.getPosition(),
                p.getItemId(),
                p.getSponsored(),
                p.hasTitle()?p.getTitle():null);
    }

    /** 原样保留 Delivery 的标识、精度和可选值。 */
    public static Delivery encode(PilotDelivery.Delivery v) {
        var out=Delivery.newBuilder();
        out.setOperationId(v.operationId().toString());
        out.setContextRef(v.contextRef().toString());
        out.setStatus(v.status().name());
        out.addAllSlots(v.slots().stream().map(PilotWire::encode).toList());
        if(v.qualificationRef()!=null) out.setQualificationRef(v.qualificationRef().toString());
        if(v.issuedMs()!=null) out.setIssuedMs(v.issuedMs());
        if(v.expiresMs()!=null) out.setExpiresMs(v.expiresMs());
        out.setVisible(v.visible());
        if(v.minRatioBps()!=null) out.setMinRatioBps(v.minRatioBps());
        if(v.minDurationMs()!=null) out.setMinDurationMs(v.minDurationMs());
        return out.build();
    }

    /** 解码 Delivery 时严格识别业务枚举和规范 UUID。 */
    public static PilotDelivery.Delivery decode(Delivery p) {
        return new PilotDelivery.Delivery(
                uuid(p.getOperationId()),
                uuid(p.getContextRef()),
                PilotDelivery.Status.valueOf(p.getStatus()),
                p.getSlotsList().stream().map(PilotWire::decode).toList(),
                p.hasQualificationRef()?uuid(p.getQualificationRef()):null,
                p.hasIssuedMs()?p.getIssuedMs():null,
                p.hasExpiresMs()?p.getExpiresMs():null,
                p.getVisible(),
                p.hasMinRatioBps()?p.getMinRatioBps():null,
                p.hasMinDurationMs()?p.getMinDurationMs():null);
    }

    /** 原样保留 ProofResult 的标识、精度和可选值。 */
    public static ProofResult encode(PilotDelivery.Receipt v) {
        var out=ProofResult.newBuilder();
        out.setCommandId(v.commandId().toString());
        out.setQualificationRef(v.qualificationRef().toString());
        out.setKind(v.kind().name());
        out.setAccepted(v.accepted());
        out.setStatus(v.status().name());
        if(v.settlementRef()!=null) out.setSettlementRef(v.settlementRef());
        out.setAcceptedMs(v.acceptedMs());
        return out.build();
    }

    /** 解码 ProofResult 时严格识别业务枚举和规范 UUID。 */
    public static PilotDelivery.Receipt decode(ProofResult p) {
        return new PilotDelivery.Receipt(
                uuid(p.getCommandId()),
                uuid(p.getQualificationRef()),
                PilotDelivery.Kind.valueOf(p.getKind()),
                p.getAccepted(),
                PilotDelivery.Status.valueOf(p.getStatus()),
                p.hasSettlementRef()?p.getSettlementRef():null,
                p.getAcceptedMs());
    }

    /** 原样保留 Book 的标识、精度和可选值。 */
    public static Book encode(CampaignBook.PublisherMessage v) {
        var out=Book.newBuilder();
        out.setScope(v.scope());
        out.setSourceId(v.sourceId().toString());
        out.setAdvertiserId(v.advertiserId());
        out.setVersion(v.version());
        out.setCommandId(v.commandId().toString());
        out.setDigest(v.digest());
        out.setSnapshot(ByteString.copyFrom(v.snapshot()));
        return out.build();
    }

    /** 解码 Book 时严格识别业务枚举和规范 UUID。 */
    public static CampaignBook.PublisherMessage decode(Book p) {
        return new CampaignBook.PublisherMessage(
                p.getScope(),
                uuid(p.getSourceId()),
                p.getAdvertiserId(),
                p.getVersion(),
                uuid(p.getCommandId()),
                p.getDigest(),
                p.getSnapshot().toByteArray());
    }

    /** 原样保留 Applied 的标识、精度和可选值。 */
    public static Applied encode(CampaignBook.Confirmation v) {
        var out=Applied.newBuilder();
        out.setAdvertiserId(v.advertiserId());
        out.setVersion(v.version());
        out.setCommandId(v.commandId().toString());
        out.setDigest(v.digest());
        return out.build();
    }

    /** 解码 Applied 时严格识别业务枚举和规范 UUID。 */
    public static CampaignBook.Confirmation decode(Applied p) {
        return new CampaignBook.Confirmation(
                p.getAdvertiserId(),
                p.getVersion(),
                uuid(p.getCommandId()),
                p.getDigest());
    }

    /** 原样保留 Peer 的标识、精度和可选值。 */
    public static Peer encode(PilotConversions.Client v) {
        var out=Peer.newBuilder();
        out.setSource(v.source());
        out.setOrganization(v.organization());
        out.setAdvertiserId(v.advertiserId());
        out.setCertificateSha(v.certificateSha());
        return out.build();
    }

    /** 解码 Peer 时严格识别业务枚举和规范 UUID。 */
    public static PilotConversions.Client decode(Peer p) {
        return new PilotConversions.Client(
                p.getSource(),
                p.getOrganization(),
                p.getAdvertiserId(),
                p.getCertificateSha());
    }

    /** 原样保留 ResultInput 的标识、精度和可选值。 */
    public static ResultInput encode(PilotConversions.Request v) {
        var out=ResultInput.newBuilder();
        out.setOrderRef(v.orderRef());
        if(v.orderLineRef()!=null) out.setOrderLineRef(v.orderLineRef());
        out.setSubjectRef(v.subjectRef());
        out.setObjective(v.objective());
        out.setOccurredAt(v.occurredAt());
        out.setValue(v.value());
        out.setCurrency(v.currency());
        if(v.deliveryProof()!=null) out.setDeliveryProof(v.deliveryProof().toString());
        if(v.adjustsEventId()!=null) out.setAdjustsEventId(v.adjustsEventId().toString());
        if(v.adjustment()!=null) out.setAdjustment(v.adjustment().name());
        return out.build();
    }

    /** 解码 ResultInput 时严格识别业务枚举和规范 UUID。 */
    public static PilotConversions.Request decode(ResultInput p) {
        return new PilotConversions.Request(
                p.getOrderRef(),
                p.hasOrderLineRef()?p.getOrderLineRef():null,
                p.getSubjectRef(),
                p.getObjective(),
                p.getOccurredAt(),
                p.getValue(),
                p.getCurrency(),
                p.hasDeliveryProof()?uuid(p.getDeliveryProof()):null,
                p.hasAdjustsEventId()?uuid(p.getAdjustsEventId()):null,
                p.hasAdjustment()?PilotConversions.Adjustment.valueOf(p.getAdjustment()):null);
    }

    /** 原样保留 ResultReceipt 的标识、精度和可选值。 */
    public static ResultReceipt encode(PilotConversions.Receipt v) {
        var out=ResultReceipt.newBuilder();
        out.setEventId(v.eventId().toString());
        out.setAcceptance(v.acceptance());
        out.setAttribution(v.attribution());
        out.setSettlement(v.settlement());
        if(v.nextCheckAt()!=null) out.setNextCheckAt(v.nextCheckAt());
        return out.build();
    }

    /** 解码 ResultReceipt 时严格识别业务枚举和规范 UUID。 */
    public static PilotConversions.Receipt decode(ResultReceipt p) {
        return new PilotConversions.Receipt(
                uuid(p.getEventId()),
                p.getAcceptance(),
                p.getAttribution(),
                p.getSettlement(),
                p.hasNextCheckAt()?p.getNextCheckAt():null);
    }

    /** 原样保留 Outcome 的标识、精度和可选值。 */
    public static Outcome encode(PilotConversions.Outcome v) {
        var out=Outcome.newBuilder();
        out.setTrial(v.trial());
        out.setSubjectRef(v.subjectRef());
        out.setObjective(v.objective());
        out.setPositive(v.positive());
        if(v.occurredAt()!=null) out.setOccurredAt(v.occurredAt());
        out.setWatermarkAt(v.watermarkAt());
        out.setEvidenceSha(v.evidenceSha());
        return out.build();
    }

    /** 解码 Outcome 时严格识别业务枚举和规范 UUID。 */
    public static PilotConversions.Outcome decode(Outcome p) {
        return new PilotConversions.Outcome(
                p.getTrial(),
                p.getSubjectRef(),
                p.getObjective(),
                p.getPositive(),
                p.hasOccurredAt()?p.getOccurredAt():null,
                p.getWatermarkAt(),
                p.getEvidenceSha());
    }

    /** 原样保留 AuditView 的标识、精度和可选值。 */
    public static AuditView encode(PilotConversions.View v) {
        var out=AuditView.newBuilder();
        out.setId(v.id().toString());
        out.setSourceLabel(v.sourceLabel());
        out.setObjective(v.objective());
        if(v.adjustment()!=null) out.setAdjustment(v.adjustment());
        out.setAcceptance(v.acceptance());
        out.setAttribution(v.attribution());
        out.setSettlement(v.settlement());
        out.setReason(v.reason());
        out.setOccurredAt(v.occurredAt());
        out.setAcceptedAt(v.acceptedAt());
        if(v.nextCheckAt()!=null) out.setNextCheckAt(v.nextCheckAt());
        return out.build();
    }

    /** 解码 AuditView 时严格识别业务枚举和规范 UUID。 */
    public static PilotConversions.View decode(AuditView p) {
        return new PilotConversions.View(
                uuid(p.getId()),
                p.getSourceLabel(),
                p.getObjective(),
                p.hasAdjustment()?p.getAdjustment():null,
                p.getAcceptance(),
                p.getAttribution(),
                p.getSettlement(),
                p.getReason(),
                p.getOccurredAt(),
                p.getAcceptedAt(),
                p.hasNextCheckAt()?p.getNextCheckAt():null);
    }

    /** 原样保留 Operator 的标识、精度和可选值。 */
    public static Operator encode(PilotFinance.Operator v) {
        var out=Operator.newBuilder();
        out.setPrincipalHash(v.principalHash());
        out.setRole(v.role().name());
        return out.build();
    }

    /** 解码 Operator 时严格识别业务枚举和规范 UUID。 */
    public static PilotFinance.Operator decode(Operator p) {
        return new PilotFinance.Operator(
                p.getPrincipalHash(),
                PilotFinance.Role.valueOf(p.getRole()));
    }

    /** 原样保留 FundRequest 的标识、精度和可选值。 */
    public static FundRequest encode(PilotFinance.Request v) {
        var out=FundRequest.newBuilder();
        out.setAction(v.action().name());
        out.setAccountId(v.accountId());
        out.setAmount(v.amount());
        out.setCurrency(v.currency());
        if(v.originalRef()!=null) out.setOriginalRef(v.originalRef());
        out.setExpectedVersion(v.expectedVersion());
        out.setReasonCode(v.reasonCode());
        if(v.targetCommandId()!=null) out.setTargetCommandId(v.targetCommandId().toString());
        if(v.conditionSha()!=null) out.setConditionSha(v.conditionSha());
        return out.build();
    }

    /** 解码 FundRequest 时严格识别业务枚举和规范 UUID。 */
    public static PilotFinance.Request decode(FundRequest p) {
        return new PilotFinance.Request(
                PilotFinance.Action.valueOf(p.getAction()),
                p.getAccountId(),
                p.getAmount(),
                p.getCurrency(),
                p.hasOriginalRef()?p.getOriginalRef():null,
                p.getExpectedVersion(),
                p.getReasonCode(),
                p.hasTargetCommandId()?uuid(p.getTargetCommandId()):null,
                p.hasConditionSha()?p.getConditionSha():null);
    }

    /** 原样保留 FundReceipt 的标识、精度和可选值。 */
    public static FundReceipt encode(PilotFinance.Receipt v) {
        var out=FundReceipt.newBuilder();
        out.setCommandId(v.commandId().toString());
        out.setAction(v.action().name());
        out.setAmount(v.amount());
        if(v.originalRef()!=null) out.setOriginalRef(v.originalRef());
        out.setReasonCode(v.reasonCode());
        out.setExpectedVersion(v.expectedVersion());
        out.setConditionSha(v.conditionSha());
        if(v.targetCommandId()!=null) out.setTargetCommandId(v.targetCommandId().toString());
        out.setState(v.state().name());
        out.setSubmittedMs(v.submittedMs());
        out.setUpdatedMs(v.updatedMs());
        out.setMine(v.mine());
        return out.build();
    }

    /** 解码 FundReceipt 时严格识别业务枚举和规范 UUID。 */
    public static PilotFinance.Receipt decode(FundReceipt p) {
        return new PilotFinance.Receipt(
                uuid(p.getCommandId()),
                PilotFinance.Action.valueOf(p.getAction()),
                p.getAmount(),
                p.hasOriginalRef()?p.getOriginalRef():null,
                p.getReasonCode(),
                p.getExpectedVersion(),
                p.getConditionSha(),
                p.hasTargetCommandId()?uuid(p.getTargetCommandId()):null,
                PilotFinance.State.valueOf(p.getState()),
                p.getSubmittedMs(),
                p.getUpdatedMs(),
                p.getMine());
    }

    /** 原样保留 Balance 的标识、精度和可选值。 */
    public static Balance encode(PilotFinance.Balance v) {
        var out=Balance.newBuilder();
        out.setAccountId(v.accountId());
        out.setCurrency(v.currency());
        out.setTraffic(v.traffic());
        out.setVersion(v.version());
        out.setAvailable(v.available());
        out.setHeld(v.held());
        out.setPosted(v.posted());
        out.setRefunding(v.refunding());
        out.setIncoming(v.incoming());
        if(v.closedThrough()!=null) out.setClosedThrough(v.closedThrough());
        out.setCreating(v.creating());
        out.setDispatching(v.dispatching());
        out.setDelivering(v.delivering());
        return out.build();
    }

    /** 解码 Balance 时严格识别业务枚举和规范 UUID。 */
    public static PilotFinance.Balance decode(Balance p) {
        return new PilotFinance.Balance(
                p.getAccountId(),
                p.getCurrency(),
                p.getTraffic(),
                p.getVersion(),
                p.getAvailable(),
                p.getHeld(),
                p.getPosted(),
                p.getRefunding(),
                p.getIncoming(),
                p.hasClosedThrough()?p.getClosedThrough():null,
                p.getCreating(),
                p.getDispatching(),
                p.getDelivering());
    }

    /** 原样保留 Entry 的标识、精度和可选值。 */
    public static Entry encode(PilotFinance.Entry v) {
        var out=Entry.newBuilder();
        out.setEntryId(v.entryId());
        out.setKind(v.kind());
        out.setAmount(v.amount());
        out.setDebit(v.debit());
        out.setCredit(v.credit());
        if(v.originalRef()!=null) out.setOriginalRef(v.originalRef());
        out.setDay(v.day());
        out.setAtMs(v.atMs());
        out.setVersion(v.version());
        return out.build();
    }

    /** 解码 Entry 时严格识别业务枚举和规范 UUID。 */
    public static PilotFinance.Entry decode(Entry p) {
        return new PilotFinance.Entry(
                p.getEntryId(),
                p.getKind(),
                p.getAmount(),
                p.getDebit(),
                p.getCredit(),
                p.hasOriginalRef()?p.getOriginalRef():null,
                p.getDay(),
                p.getAtMs(),
                p.getVersion());
    }

    /** 原样保留 Statement 的标识、精度和可选值。 */
    public static Statement encode(PilotFinance.Statement v) {
        var out=Statement.newBuilder();
        out.setDay(v.day());
        out.setOpening(v.opening());
        out.setInflow(v.inflow());
        out.setOutflow(v.outflow());
        out.setClosing(v.closing());
        out.setDifference(v.difference());
        out.setUnmatched(v.unmatched());
        out.setState(v.state());
        out.setCheckedMs(v.checkedMs());
        return out.build();
    }

    /** 解码 Statement 时严格识别业务枚举和规范 UUID。 */
    public static PilotFinance.Statement decode(Statement p) {
        return new PilotFinance.Statement(
                p.getDay(),
                p.getOpening(),
                p.getInflow(),
                p.getOutflow(),
                p.getClosing(),
                p.getDifference(),
                p.getUnmatched(),
                p.getState(),
                p.getCheckedMs());
    }

    /** 原样保留 EntryPage 的标识、精度和可选值。 */
    public static EntryPage encodeEntryPage(PilotFinance.Page<PilotFinance.Entry> v) {
        var out=EntryPage.newBuilder();
        out.addAllItems(v.items().stream().map(PilotWire::encode).toList());
        if(v.nextCursor()!=null) out.setNextCursor(v.nextCursor());
        return out.build();
    }

    /** 解码 EntryPage 时严格识别业务枚举和规范 UUID。 */
    public static PilotFinance.Page<PilotFinance.Entry> decode(EntryPage p) {
        return new PilotFinance.Page<PilotFinance.Entry>(
                p.getItemsList().stream().map(PilotWire::decode).toList(),
                p.hasNextCursor()?p.getNextCursor():null);
    }

    /** 原样保留 StatementPage 的标识、精度和可选值。 */
    public static StatementPage encodeStatementPage(PilotFinance.Page<PilotFinance.Statement> v) {
        var out=StatementPage.newBuilder();
        out.addAllItems(v.items().stream().map(PilotWire::encode).toList());
        if(v.nextCursor()!=null) out.setNextCursor(v.nextCursor());
        return out.build();
    }

    /** 解码 StatementPage 时严格识别业务枚举和规范 UUID。 */
    public static PilotFinance.Page<PilotFinance.Statement> decode(StatementPage p) {
        return new PilotFinance.Page<PilotFinance.Statement>(
                p.getItemsList().stream().map(PilotWire::decode).toList(),
                p.hasNextCursor()?p.getNextCursor():null);
    }

    /** 原样保留 FundReceiptPage 的标识、精度和可选值。 */
    public static FundReceiptPage encodeFundReceiptPage(PilotFinance.Page<PilotFinance.Receipt> v) {
        var out=FundReceiptPage.newBuilder();
        out.addAllItems(v.items().stream().map(PilotWire::encode).toList());
        if(v.nextCursor()!=null) out.setNextCursor(v.nextCursor());
        return out.build();
    }

    /** 解码 FundReceiptPage 时严格识别业务枚举和规范 UUID。 */
    public static PilotFinance.Page<PilotFinance.Receipt> decode(FundReceiptPage p) {
        return new PilotFinance.Page<PilotFinance.Receipt>(
                p.getItemsList().stream().map(PilotWire::decode).toList(),
                p.hasNextCursor()?p.getNextCursor():null);
    }

    /** 原样保留 AuditViewPage 的标识、精度和可选值。 */
    public static AuditViewPage encodeAuditViewPage(PilotFinance.Page<PilotConversions.View> v) {
        var out=AuditViewPage.newBuilder();
        out.addAllItems(v.items().stream().map(PilotWire::encode).toList());
        if(v.nextCursor()!=null) out.setNextCursor(v.nextCursor());
        return out.build();
    }

    /** 解码 AuditViewPage 时严格识别业务枚举和规范 UUID。 */
    public static PilotFinance.Page<PilotConversions.View> decode(AuditViewPage p) {
        return new PilotFinance.Page<PilotConversions.View>(
                p.getItemsList().stream().map(PilotWire::decode).toList(),
                p.hasNextCursor()?p.getNextCursor():null);
    }
}
