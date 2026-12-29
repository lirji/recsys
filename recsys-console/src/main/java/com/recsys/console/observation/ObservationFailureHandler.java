package com.recsys.console.observation;

import com.recsys.common.error.ErrorCode;
import com.recsys.platform.web.ApiError;
import com.recsys.platform.web.PublicHttpException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.HandlerMapping;

/** 拒绝时独立记安全日志，只用路由模板和错误类别，不记录查询、标识或异常正文。 */
@RestControllerAdvice(basePackageClasses = ObservationFailureHandler.class)
@org.springframework.core.annotation.Order(org.springframework.core.Ordered.HIGHEST_PRECEDENCE)
class ObservationFailureHandler {
    @ExceptionHandler({DataAccessException.class, TransactionException.class, PublicHttpException.class})
    public ResponseEntity<ApiError> dependency(Exception cause, HttpServletRequest request) {
        var error = cause instanceof PublicHttpException http ? http.errorCode() : ErrorCode.SERVICE_UNAVAILABLE;
        String template = String.valueOf(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE));
        LoggerFactory.getLogger(ObservationFailureHandler.class)
                .warn("观测访问未成功 route={} code={}", template, error.code());
        return ResponseEntity.status(error.httpStatus()).body(ApiError.of(error,template,null));
    }
}
