package com.recsys.console.experience;

import com.recsys.console.persistence.mapper.primary.ExperienceMapper;
import com.recsys.platform.security.ResourceAccess;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 独立于上传开关，停收后继续回收，到期记录在物理清除前已从查询排除。 */
@Component
@EnableScheduling
@ConditionalOnProperty(name="recsys.console.experience.cleanup",havingValue="true")
public class ExperienceCleanup {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(ExperienceCleanup.class);
    private final ExperienceMapper mapper;
    private final ResourceAccess access;

    public ExperienceCleanup(ExperienceMapper mapper,ResourceAccess access) {
        this.mapper=mapper;
        this.access=access;
    }

    /** 每轮最多十批，避免积压时长期占有连接。 */
    @Scheduled(fixedDelayString="${recsys.console.experience.cleanup-ms:60000}")
    public void purge() {
        try {
            String scope=access.scope();
            if (mapper.overdue(scope)) LOG.error("体验汇总清理超出批准期限，接收已阻断");
            for (int i=0;i<10;i++) {
                var results=mapper.purge(scope);
                for (var result:results) {
                    LOG.info("体验清理 policy={} earliestExpiryMs={} deleted={}",
                            result.version(),result.earliestExpiryMs(),result.deleted());
                }
                if (results.stream().mapToInt(ExperienceMapper.Purge::deleted).sum()<1000) return;
            }
        } catch (RuntimeException failure) {
            LOG.error("体验清理失败 type={}",failure.getClass().getSimpleName());
        }
    }
}
