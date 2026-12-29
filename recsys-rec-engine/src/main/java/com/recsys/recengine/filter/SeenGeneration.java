package com.recsys.recengine.filter;

/** 已看集合的原子标记。恢复重建须换纪元，旧代不能匹配同一物品数的新集合。 */
public record SeenGeneration(String epoch,long generation,long members,long changedMs) {
    public SeenGeneration {
        if(epoch==null || !java.util.UUID.fromString(epoch).toString().equals(epoch)
                || generation<0 || members<0 || changedMs<0 || (generation==0 && (members!=0 || changedMs!=0))
                || (generation>0 && changedMs==0)) throw new IllegalArgumentException("反馈代不完整");
    }

    /** 同一来源的新版本和恢复重建后的首代均使用独立键。 */
    public String keyPart() { return epoch+"/"+generation+"/"+members+"/"+changedMs; }
}
