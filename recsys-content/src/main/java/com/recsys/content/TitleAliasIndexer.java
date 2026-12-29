package com.recsys.content;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.common.query.QueryTokens;
import com.recsys.content.persistence.mapper.ItemCatalogMapper;

import java.text.Normalizer;
import java.util.Set;

/** 只接收内容侧已批准的词条，拼音和多音字由来源词典决定。 */
public final class TitleAliasIndexer {
    private static final Set<String> KINDS = Set.of("title", "translation", "alias", "pinyin", "initials");
    private TitleAliasIndexer() {}

    public record Entry(String scope, String generation, long itemId, String locale, String kind, String norm,
                        String source, long revision, boolean deleted) {}

    /** 写入和读取共用规范化。保留年份数字，未带年份的查询可前缀匹配。 */
    static String normalize(String text) {
        if (text == null || text.length() > 512) return "";
        String key = QueryTokens.normalize(Normalizer.normalize(text, Normalizer.Form.NFKC)).replace(" ", "");
        return key.codePointCount(0, key.length()) > 128 ? "" : key;
    }

    /** 同版本删除优先，迟到的旧事件不覆盖已删除词条。 */
    public static boolean apply(ItemCatalogMapper mapper, Entry input) {
        String key = normalize(input.norm());
        if (key.isEmpty() || input.revision() < 1 || input.itemId() < 1 || input.kind() == null
                || !KINDS.contains(input.kind()) || input.source() == null || input.source().isBlank()
                || input.locale() == null || input.locale().isBlank()) {
            throw new PublicErrorException(ErrorCode.VALIDATION_FAILED);
        }
        return mapper.applyAlias(new Entry(input.scope(), input.generation(), input.itemId(), input.locale(),
                input.kind(), key, input.source(), input.revision(), input.deleted())) == 1;
    }
}
