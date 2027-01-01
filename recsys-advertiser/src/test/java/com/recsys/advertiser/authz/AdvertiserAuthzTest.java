package com.recsys.advertiser.authz;

import com.lrj.authz.protocol.AuthzEngine;
import com.lrj.authz.protocol.Consistency;
import com.lrj.authz.protocol.RelationshipUpdate;
import com.lrj.authz.protocol.ResourceRef;
import com.lrj.authz.protocol.SubjectRef;
import com.lrj.authz.protocol.ZedTokenView;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 归属判权守卫的三态矩阵:disabled 零交互 / shadow 只记日志放行 / enforce 403 + 依赖故障 503 fail-closed。 */
class AdvertiserAuthzTest {

    private final AuthzEngine engine = mock(AuthzEngine.class);

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private AdvertiserAuthz authz(String mode) {
        ObjectProvider<AuthzEngine> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(engine);
        return new AdvertiserAuthz(mode, provider);
    }

    private static void loginAs(String subject) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(subject, null, List.of()));
    }

    @Test
    void disabled_neverTouchesEngine() {
        AdvertiserAuthz a = authz("disabled");
        a.requireAdvertiser("edit", 1001);
        a.requirePlatform("administrate");
        a.onAdvertiserCreated(1001);
        assertThat(a.filterViewable(List.of("x"), s -> 1001)).containsExactly("x");
        verifyNoInteractions(engine);
    }

    @Test
    void capabilitySnapshotDistinguishesDenyFromDependencyFailure() {
        loginAs("viewer");
        var a = authz("enforce");
        when(engine.check(any(), eq("view"), any(), any())).thenReturn(true);
        when(engine.check(any(), eq("edit"), any(), any())).thenReturn(false);
        when(engine.check(any(), eq("review"), any(), any())).thenReturn(false);
        assertThat(a.allowsAdvertiser("view", 1001)).isTrue();
        assertThat(a.allowsAdvertiser("edit", 1001)).isFalse();
        assertThat(a.allowsPlatform("review")).isFalse();
        when(engine.check(any(), eq("edit"), any(), any())).thenThrow(new IllegalStateException("private dependency"));
        assertThatThrownBy(() -> a.allowsAdvertiser("edit", 1001)).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }

    @Test
    void capabilitySnapshotDoesNotAuthorizeLaterWriteOrBypassOwnership() {
        loginAs("owner");
        var a = authz("enforce");
        when(engine.check(any(), anyString(), any(), any())).thenReturn(true);
        assertThat(a.allowsAdvertiser("edit", 1001)).isTrue();
        when(engine.check(any(), anyString(), any(), any())).thenReturn(false);
        assertThatThrownBy(() -> a.requireAdvertiser("edit", 1001)).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
        assertThat(a.allowsAdvertiser("edit", 1002)).isFalse();
    }

    @Test
    void capabilitySnapshotPreservesLegacyModes() {
        assertThat(authz("disabled").allowsPlatform("administrate")).isTrue();
        verifyNoInteractions(engine);
        loginAs("legacy");
        when(engine.check(any(), anyString(), any(), any())).thenReturn(false);
        assertThat(authz("shadow").allowsPlatform("review")).isTrue();
    }

    @Test
    void invalidMode_failsFast() {
        assertThatThrownBy(() -> authz("enfoce")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void enforce_denied_throws403() {
        loginAs("u_owner2");
        when(engine.check(any(), anyString(), any(), any())).thenReturn(false);

        assertThatThrownBy(() -> authz("enforce").requireAdvertiser("edit", 1001))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
    }

    @Test
    void enforce_allowed_passes_andUsesSubjectFromSecurityContext() {
        loginAs("u_owner1");
        when(engine.check(any(), anyString(), any(), any())).thenReturn(true);

        assertThatCode(() -> authz("enforce").requireAdvertiser("edit", 1001)).doesNotThrowAnyException();

        verify(engine).check(eq(SubjectRef.user("u_owner1")), eq("edit"),
                eq(ResourceRef.of("advertiser", "1001")), any());
    }

    @Test
    void enforce_anonymous_throws403() {
        assertThatThrownBy(() -> authz("enforce").requireAdvertiser("view", 1001))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
        verifyNoInteractions(engine);
    }

    @Test
    void enforce_engineFailure_throws503_failClosed() {
        loginAs("u_owner1");
        when(engine.check(any(), anyString(), any(), any())).thenThrow(new IllegalStateException("判权响应不可信"));

        assertThatThrownBy(() -> authz("enforce").requireAdvertiser("edit", 1001))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }

    @Test
    void shadow_denied_and_engineFailure_bothPass() {
        loginAs("u_owner2");
        AdvertiserAuthz a = authz("shadow");
        when(engine.check(any(), anyString(), any(), any())).thenReturn(false);
        assertThatCode(() -> a.requireAdvertiser("edit", 1001)).doesNotThrowAnyException();

        when(engine.check(any(), anyString(), any(), any())).thenThrow(new IllegalStateException("boom"));
        assertThatCode(() -> a.requireAdvertiser("edit", 1001)).doesNotThrowAnyException();
    }

    @Test
    void filterViewable_enforce_filters_shadow_passesThrough() {
        loginAs("u_owner1");
        ResourceRef a1 = ResourceRef.of("advertiser", "1001");
        ResourceRef a2 = ResourceRef.of("advertiser", "1002");
        when(engine.checkBulk(any(), eq("view"), anyList(), any()))
                .thenReturn(Map.of(a1, true, a2, false));

        assertThat(authz("enforce").filterViewable(List.of(1001L, 1002L), Long::longValue))
                .containsExactly(1001L);
        assertThat(authz("shadow").filterViewable(List.of(1001L, 1002L), Long::longValue))
                .containsExactly(1001L, 1002L);
    }

    @Test
    void filterViewable_enforce_anonymous_returnsEmpty() {
        assertThat(authz("enforce").filterViewable(List.of(1001L), Long::longValue)).isEmpty();
        verifyNoInteractions(engine);
    }

    @Test
    void onAdvertiserCreated_writesPlatformAndOwnerTuples_andEnforcedChecksAreFullyConsistent() {
        loginAs("u_owner1");
        when(engine.writeRelationships(anyList())).thenReturn(new ZedTokenView("zed-1"));
        when(engine.check(any(), anyString(), any(), any())).thenReturn(true);
        AdvertiserAuthz a = authz("enforce");

        a.onAdvertiserCreated(1001);

        ArgumentCaptor<List<RelationshipUpdate>> updates = ArgumentCaptor.forClass(List.class);
        verify(engine).writeRelationships(updates.capture());
        assertThat(updates.getValue()).hasSize(2);
        assertThat(updates.getValue()).anySatisfy(u -> {
            assertThat(u.relation()).isEqualTo("owner");
            assertThat(u.subject()).isEqualTo(SubjectRef.user("u_owner1"));
        });
        assertThat(updates.getValue()).anySatisfy(u ->
                assertThat(u.relation()).isEqualTo("platform"));

        // 创建者仍可能被即时撤权，强制模式必须检查最新关系。
        a.requireAdvertiser("view", 1001);
        ArgumentCaptor<Consistency> c = ArgumentCaptor.forClass(Consistency.class);
        verify(engine).check(any(), anyString(), any(), c.capture());
        assertThat(c.getValue().mode()).isEqualTo(Consistency.Mode.FULLY_CONSISTENT);
    }

    @Test
    void shadowChecksStillCarryCreationToken() {
        loginAs("u_owner1");
        when(engine.writeRelationships(anyList())).thenReturn(new ZedTokenView("zed-1"));
        when(engine.check(any(), anyString(), any(), any())).thenReturn(true);
        AdvertiserAuthz a = authz("shadow");
        a.onAdvertiserCreated(1001);
        a.requireAdvertiser("view", 1001);
        ArgumentCaptor<Consistency> c = ArgumentCaptor.forClass(Consistency.class);
        verify(engine).check(any(), anyString(), any(), c.capture());
        assertThat(c.getValue().mode()).isEqualTo(Consistency.Mode.AT_LEAST_AS_FRESH);
        assertThat(c.getValue().zedToken()).isEqualTo("zed-1");
    }

    @Test
    void onAdvertiserCreated_enforce_writeFailure_throws503() {
        loginAs("u_owner1");
        when(engine.writeRelationships(anyList())).thenThrow(new IllegalStateException("down"));

        assertThatThrownBy(() -> authz("enforce").onAdvertiserCreated(1001))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }

    /** 17 授权快照必须完整，超上限和畸形末项不能退化为前五千条。 */
    @Test void ownerSnapshotRejectsOverflowBeforeDeduplication() {
        var guard=authz("enforce");
        var login=new UsernamePasswordAuthenticationToken("owner",null,List.of(
                new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADVERTISER")));
        SecurityContextHolder.getContext().setAuthentication(login);
        assertThatThrownBy(()->guard.catalogOwners(5000)).isInstanceOfSatisfying(ResponseStatusException.class,
                ex->assertThat(ex.getStatusCode().value()).isEqualTo(403));
        verifyNoInteractions(engine);
        login.setDetails("edge");
        var ids=java.util.stream.IntStream.rangeClosed(1,5000).mapToObj(i->String.valueOf(5001-i)).toList();
        var overflow=new java.util.ArrayList<>(ids);
        overflow.add("5001");
        var repeated=new java.util.ArrayList<>(ids);
        repeated.add("1");
        var malformed=new java.util.ArrayList<>(ids);
        malformed.set(4999,"01");
        when(engine.lookupResources(any(),eq("view"),eq("advertiser"),any()))
                .thenReturn(ids).thenReturn(overflow).thenReturn(repeated).thenReturn(malformed)
                .thenReturn(List.of("42"));
        assertThat(guard.catalogOwners(5000)).containsExactlyElementsOf(
                java.util.stream.LongStream.rangeClosed(1,5000).boxed().toList());
        for(int i=0;i<3;i++) {
            assertThatThrownBy(()->guard.catalogOwners(5000)).isInstanceOfSatisfying(ResponseStatusException.class,
                    ex->assertThat(ex.getStatusCode().value()).isEqualTo(503));
        }
        assertThat(guard.catalogOwners(5000)).containsExactly(42L);
    }
}
