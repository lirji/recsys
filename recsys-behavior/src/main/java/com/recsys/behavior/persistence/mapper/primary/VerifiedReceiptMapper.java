package com.recsys.behavior.persistence.mapper.primary;

import com.recsys.common.personal.PersonalIdentity;
import com.recsys.common.personal.PersonalProof;
import org.apache.ibatis.annotations.Param;

/** 只允许按完整授权主体查询原号。曝光锁串行化同一资格上可能乱序的两类事件。 */
public interface VerifiedReceiptMapper {
    record Submit(PersonalIdentity p,String commandId,String receiptId,String exposureId,String kind,String intent,
                  Integer ratio,Integer duration,Boolean focused,Boolean visible,long now,String rejection) {}
    record Outcome(String commandId,String receiptId,String exposureId,String receiptRef,String policyVersion,
                   String kind,String intent,String rejection,Long acceptedMs,long expiresMs,String digest) {}
    record Fact(String scope,String exposureId,String kind,String receiptId,long observedMs,Long acceptedMs,
                Long behaviorId,String eventId) {}
    record Event(String eventId,String scope,String traffic,String aggregateId,String kind,String payload) {}

    long now();
    int reserve(@Param("proof") PersonalProof proof,@Param("digest") String digest);
    String lock(@Param("scope") String scope,@Param("exposure") String exposure);
    Outcome outcome(@Param("p") PersonalIdentity p,@Param("command") String command);
    int submit(Submit command);
    Fact fact(@Param("scope") String scope,@Param("exposure") String exposure,@Param("kind") String kind);
    int insert(Fact row);
    int acceptClick(Fact row);
    int emit(Event row);
    int audit(@Param("p") PersonalIdentity p,@Param("id") String command,@Param("op") String operation);
}
