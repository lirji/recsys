package com.recsys.recengine;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.recsys.common.dto.RecommendItem;
import com.recsys.content.persistence.mapper.BusinessMapper;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.user.persistence.mapper.UserProfileMapper;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.*;

/** 网关之外再验证一次原文，预览只读同一授权快照，交付许可在缓存后复判。 */
class BusinessBoundaryTest {
    private static final String PATH = "/api/debug/preview";
    private static final String BODY =
            """
            {"userId":"7","expectedVersion":"3","categories":["B"]}
            """;

    @Test
    void previewIsReadOnlyAndBounded() throws Exception {
        var db = mock(BusinessMapper.class);
        var users = mock(UserProfileMapper.class);
        var access = mock(ResourceAccess.class);
        var controller = new DebugPreviewController(db, users, access);
        var off =
                MockMvcBuilders.standaloneSetup(controller)
                        .addInterceptors(new DiagnosticBoundary(false))
                        .build();
        off.perform(post(PATH).contentType("application/json").content(BODY))
                .andExpect(status().isForbidden());
        var mvc =
                MockMvcBuilders.standaloneSetup(controller)
                        .addInterceptors(new DiagnosticBoundary(true))
                        .build();
        for (String content :
                List.of(
                        "",
                        " ",
                        "{",
                        "[]",
                        "{\"userId\":\"7\",\"userId\":\"7\"}",
                        "x".repeat(4097),
                        BODY + "{}"))
            mvc.perform(post(PATH).contentType("application/json").content(content))
                    .andExpect(status().isBadRequest());
        mvc.perform(post(PATH + "?mode=recall").contentType("application/json").content(BODY))
                .andExpect(status().isBadRequest());
        mvc.perform(post(PATH).contentType("application/json").content(new byte[] {(byte) 0xff}))
                .andExpect(status().isBadRequest());
        mvc.perform(
                        post(PATH)
                                .header("Content-Encoding", "gzip")
                                .contentType("application/json")
                                .content(BODY))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(db, users);
        when(access.scope()).thenReturn("lab");
        when(db.bound("lab")).thenReturn(true);
        when(users.snapshot(7)).thenReturn("{\"version\":\"3\",\"categories\":[\"A\"]}");
        when(db.batch("lab", "PREVIEW", "interest-v1"))
                .thenReturn(
                        """
                        [{"id":"101","category":"A"},{"id":"102","category":"B"}]
                        """);
        mvc.perform(post(PATH).contentType("application/json").content(BODY))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(jsonPath("$.before[0]").value("101"))
                .andExpect(jsonPath("$.after[0]").value("102"));
        verify(access).require("console_user", "7", "diagnose");
        verify(users).snapshot(7);
        verify(db).bound("lab");
        verify(db).batch("lab", "PREVIEW", "interest-v1");
        verifyNoMoreInteractions(db, users);
    }

    @Test
    void cachedResultsLoseWithdrawnItemsBeforeExposure() {
        var db = mock(BusinessMapper.class);
        var orchestrator = mock(RecommendOrchestrator.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(orchestrator, "guardCatalog", true);
        ReflectionTestUtils.setField(orchestrator, "catalog", db);
        var cached = List.of(new RecommendItem(101, 1, List.of(), "", "old"));
        when(db.allowed(List.of(101L))).thenReturn(List.of(101L)).thenReturn(List.of());
        List<RecommendItem> first =
                ReflectionTestUtils.invokeMethod(orchestrator, "deliveryItems", cached, true, null);
        assertNotEquals("old", first.getFirst().exposureId());
        List<RecommendItem> second =
                ReflectionTestUtils.invokeMethod(orchestrator, "deliveryItems", cached, true, null);
        assertTrue(second.isEmpty());
        List<RecommendItem> search =
                ReflectionTestUtils.invokeMethod(
                        orchestrator, "deliveryItems", cached, false, null);
        assertTrue(search.isEmpty());
    }
}
