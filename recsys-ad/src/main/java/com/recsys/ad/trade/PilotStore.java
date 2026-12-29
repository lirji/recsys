package com.recsys.ad.trade;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.security.MessageDigest;
import java.util.HexFormat;

/** 独立广告演练域。限定单个投放库连接，拒绝跨数据源伪事务。 */
public final class PilotStore {
    static final ObjectMapper JSON=new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    final SqlSessionTemplate sessions;
    final TransactionTemplate tx;
    final String scope;

    /** 只绑定显式范围和同源事务管理器，不接管全局事务。 */
    public PilotStore(SqlSessionTemplate sessions,DataSource db,String scope) {
        input(scope!=null && scope.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}")
                && sessions.getConfiguration().getEnvironment().getDataSource()==db);
        this.sessions=sessions;
        this.scope=scope;
        tx=new TransactionTemplate(new JdbcTransactionManager(db));
        tx.setTimeout(6);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    static void input(boolean ok) { if(!ok) throw new PublicErrorException(ErrorCode.BAD_REQUEST); }
    static void require(boolean ok) { if(!ok) throw new PublicErrorException(ErrorCode.FORBIDDEN); }
    static void match(boolean ok) { if(!ok) throw new PublicErrorException(ErrorCode.CONFLICT); }
    static void changed(int n) { match(n==1); }
    static boolean hash(String s) { return s!=null && s.matches("[a-f0-9]{64}"); }
    static boolean key(String s) { return s!=null && s.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"); }

    /** 只对规范化后的命令和版本取摘要，不将源字段写入日志。 */
    static String digest(Object value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(value)));
        } catch(Exception malformed) { throw new PublicErrorException(ErrorCode.BAD_REQUEST); }
    }
}
