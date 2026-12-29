package com.recsys.common.personal;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** 本人偏好共享协议。内部用户号和授权只在可信服务之间传递，不能原样序列化给浏览器。 */
public final class Preferences {
    private Preferences() {}
    public static final int LIMIT=500;
    /** 稳定业务码，撤销必须指向原规则。 */
    public enum Kind { NOT_INTERESTED, LESS_CATEGORY, BLOCK_ITEM, REVOKE }

    /** 所有端一致使用整数千分比，避免零和未知被混淆。 */
    public record Rule(UUID ruleId,Kind kind,String target,int permille,Long expiresMs,long version) {
        public Rule {
            if (ruleId==null || kind==null || kind==Kind.REVOKE || version<1 || target==null || target.isBlank()
                    || target.length()>256 || target.chars().anyMatch(Character::isISOControl)
                    || kind!=Kind.LESS_CATEGORY && !target.matches("[1-9][0-9]{0,18}")
                    || permille<0 || permille>=1000 || (kind==Kind.BLOCK_ITEM)!=(permille==0)
                    || expiresMs!=null && expiresMs<=0) throw new IllegalArgumentException("偏好规则不完整");
        }

        /** 对准确目标生效，不展开模糊类目。 */
        public boolean matches(long item,String category) {
            return kind==Kind.LESS_CATEGORY?target.equals(category):target.equals(Long.toString(item));
        }
    }

    /** 一次受权一致读取的完整集合。只有已取得完整集合才允许继续推荐。 */
    public record Snapshot(long userId,long revision,boolean writable,boolean measure,boolean sessions,List<Rule> rules) {
        public Snapshot {
            rules=List.copyOf(rules);
            if(userId<=0 || revision<0 || rules.size()>LIMIT || rules.stream().anyMatch(r->r.version()>revision)
                    || rules.stream().map(Rule::ruleId).distinct().count()!=rules.size()) {
                throw new IllegalArgumentException("偏好集合不完整");
            }
        }
        /** 最终返回时再次检查，包括缓存和兜底候选。 */
        public boolean blocked(long item) {
            return rules.stream().anyMatch(r->r.kind()==Kind.BLOCK_ITEM && r.matches(item,null));
        }
        /** 多个软规则同时命中时取最严格的一条，避免重复累乘。 */
        public int weight(long item,String category) {
            return rules.stream().filter(r->r.matches(item,category)).mapToInt(Rule::permille).min().orElse(1000);
        }
    }

    /** category 来自交付服务冻结的内容快照，不能取客户端传来的类目。 */
    public record Change(UUID commandId,long expectedVersion,Kind kind,UUID deliveryId,Long itemId,String category,UUID ruleId) {
        public Change {
            if(commandId==null || expectedVersion<0 || kind==null
                    || (kind==Kind.REVOKE ? ruleId==null || deliveryId!=null || itemId!=null
                       : ruleId!=null || deliveryId==null || itemId==null || itemId<=0)
                    || (kind==Kind.LESS_CATEGORY)!=(category!=null)
                    || category!=null && (category.isBlank() || !category.equals(category.strip()) || category.length()>256
                       || category.chars().anyMatch(Character::isISOControl))) {
                throw new IllegalArgumentException("偏好意图不完整");
            }
        }
        /** 对外意图只含调用者可提交的字段，重放不依赖重新读取已过期的内容。 */
        public String intent() {
            return intent(expectedVersion,kind,deliveryId,itemId,ruleId);
        }

        /** 回查未明结果时不需要再次提取已过期或已屏蔽的物品。 */
        public static String intent(long version,Kind kind,UUID deliveryId,Long itemId,UUID ruleId) {
            return PersonalIdentity.reference("preference",Long.toString(version),kind.name(),
                    Objects.toString(deliveryId),Objects.toString(itemId),Objects.toString(ruleId));
        }
    }

    /** 含意图摘要的内部回执，浏览器视图去除摘要。 */
    public record Receipt(UUID commandId,String intent,Kind kind,UUID ruleId,long version) {
        public Receipt {
            if(commandId==null || intent==null || !intent.matches("[a-f0-9]{64}") || kind==null || ruleId==null || version<1) {
                throw new IllegalArgumentException("命令回执不完整");
            }
        }
    }
}
