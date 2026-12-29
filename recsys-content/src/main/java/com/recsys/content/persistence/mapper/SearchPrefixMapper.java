package com.recsys.content.persistence.mapper;

import com.recsys.content.TitleDictionary.*;
import com.recsys.content.persistence.model.CatalogTable;
import org.apache.ibatis.annotations.Param;
import java.util.List;

/** 内容词典单库。目录表名只允许受控枚举，原始输入与客户端范围都不能成为 SQL 标识符。 */
public interface SearchPrefixMapper {
    /** 读取或锁定权威水位，返回值携带当前是否到期。 */
    Head head(@Param("k") Key key,@Param("writing") boolean writing);
    /** 每次更新一整份文档，空文档只接受删除墓碑。 */
    int document(@Param("k") Key key,@Param("revision") long revision,@Param("d") Document document);
    int clearTerms(@Param("k") Key key,@Param("item") long item);
    int terms(@Param("k") Key key,@Param("item") long item,@Param("terms") List<String> terms);
    /** 新词和原词同键时，更新后不再由旧版本清理。 */
    int words(@Param("k") Key key,@Param("revision") long revision,@Param("item") long item,
              @Param("words") List<Word> words);
    int retire(@Param("k") Key key,@Param("revision") long revision,@Param("item") long item);
    int advance(@Param("k") Key key,@Param("revision") long revision,@Param("digest") String digest);
    /** 关联当前仍在目录的真实物品。只有单独允许展示的词可联想。 */
    List<Match> candidates(@Param("k") Key key,@Param("source") CatalogTable source,
                           @Param("revision") long revision,@Param("norm") String norm,
                           @Param("terms") List<String> terms,@Param("prefix") boolean prefix,
                           @Param("locale") String locale,@Param("limit") int limit);
}
