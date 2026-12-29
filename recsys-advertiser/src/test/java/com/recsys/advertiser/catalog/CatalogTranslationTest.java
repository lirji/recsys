package com.recsys.advertiser.catalog;

import com.recsys.persistence.spring.PrimaryMybatisConfiguration;
import org.apache.ibatis.exceptions.PersistenceException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;

import javax.sql.DataSource;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.Mockito.*;

/** 数据库不可达时，错误翻译本身不能再尝试连接分片。保留唯一键分类。 */
class CatalogTranslationTest {
    @Test void noAdditionalCheckoutsWhenMappingFirstFailure() throws Exception {
        DataSource dataSource=mock(DataSource.class);
        var primary=new PrimaryMybatisConfiguration();
        var factory=primary.sqlSessionFactory(dataSource);
        var translator=primary.sqlSessionTemplate(factory).getPersistenceExceptionTranslator();
        clearInvocations(dataSource);
        assertInstanceOf(DataAccessResourceFailureException.class, translator.translateExceptionIfPossible(
                new PersistenceException(new SQLException("connection","08001"))));
        assertInstanceOf(DuplicateKeyException.class,translator.translateExceptionIfPossible(
                new PersistenceException(new SQLException("duplicate","23505"))));
        verifyNoInteractions(dataSource);
    }
}
