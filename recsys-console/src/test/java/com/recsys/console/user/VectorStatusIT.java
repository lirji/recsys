package com.recsys.console.user;

import com.recsys.console.persistence.mapper.primary.UserProfileMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** 使用独立状态账号和公开样本固定用户，对照控制台与已发布画像。 */
@EnabledIfEnvironmentVariable(named = "PROBE_CATALOG_ONLY", matches = "true")
class VectorStatusIT {
    @Test void readsOnlyPublishedStatus() {
        new ApplicationContextRunner().withUserConfiguration(VectorStatusStore.class)
                .withPropertyValues("recsys.console.vectors.enabled=true")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    var mapper = mock(UserProfileMapper.class);
                    var service = new UserProfileService(mapper, null, "", ctx.getBean(VectorStatusStore.class));
                    assertThat(service.get(1).hasEmbedding()).isTrue();
                    assertThat(service.get(442).hasEmbedding()).isFalse();
                    verify(mapper, never()).hasEmbedding(anyLong());
                });
    }
}
