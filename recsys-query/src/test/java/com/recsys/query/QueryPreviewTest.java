package com.recsys.query;

import com.recsys.common.content.ItemCatalogReader;
import com.recsys.common.embedding.EmbeddingClient;
import com.recsys.common.llm.LlmClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 在配置已启用时验证预览不向模型提供方请求任何客户端。 */
class QueryPreviewTest {
    @Test @SuppressWarnings("unchecked")
    void previewKeepsTermsWithoutRemoteModels() {
        ObjectProvider<EmbeddingClient> vectors = mock(ObjectProvider.class);
        ObjectProvider<LlmClient> chat = mock(ObjectProvider.class);
        var settings = new QueryProperties();
        settings.getLlm().setEnabled(true);
        settings.setEmbeddingEnabled(true);
        var service = new QueryUnderstandingServiceImpl(mock(ItemCatalogReader.class), vectors, chat,
                mock(IdfWeighter.class), settings);
        var preview = service.preview("Space");
        assertFalse(preview.terms().isEmpty());
        assertNull(preview.embedding());
        verifyNoInteractions(vectors, chat);
        assertEquals(preview, service.parse("Space", 1));
        verify(vectors).getIfAvailable();
        verify(chat).getIfAvailable();
        service.evidenceEnabled=true;
        assertNull(service.preview("Space").evidence());
        var evidence=service.parse("Space",1).evidence();
        assertEquals("missing",evidence.vectorState());
        assertNull(evidence.vectorMicros());
        assertEquals(java.util.List.of("normalized"),evidence.sources());
    }
}
