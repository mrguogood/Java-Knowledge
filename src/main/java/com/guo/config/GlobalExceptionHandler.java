package com.guo.config;

import com.guo.common.ResponseResult;
import com.guo.common.ResultCode;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.validation.BindException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

import javax.servlet.http.HttpServletRequest;
import java.util.stream.Collectors;

/**
 * 全局异常处理器
 * <p>
 * Controller 不再逐方法 try/catch，统一在此把异常转成 ResponseResult：
 * <ul>
 *     <li>业务校验异常（IllegalArgumentException）→ PARAM_ERROR，直接返回业务提示</li>
 *     <li>参数校验失败（@Valid / @NotNull）→ PARAM_ERROR</li>
 *     <li>其他未知异常 → SYSTEM_ERROR，记录完整堆栈 + 接口上下文 + traceId，前端只拿到通用提示</li>
 * </ul>
 *
 * @author gcs
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /** Service 层抛出的业务校验异常（如文件类型不合法、记录不存在） */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseResult<Object> handleIllegalArgument(IllegalArgumentException e) {
        log.warn("业务校验失败：{}", e.getMessage());
        return ResponseResult.fail(ResultCode.PARAM_ERROR.getCode(), e.getMessage());
    }

    /** @RequestBody @Valid 校验失败（JSON 请求体） */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseResult<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException e) {
        String msg = e.getBindingResult().getFieldErrors().stream()
                .map(fe -> fe.getDefaultMessage())
                .collect(Collectors.joining("；"));
        return ResponseResult.fail(ResultCode.PARAM_ERROR.getCode(), msg);
    }

    /** @ModelAttribute @Valid 校验失败（multipart/form-data 表单） */
    @ExceptionHandler(BindException.class)
    public ResponseResult<Object> handleBind(BindException e) {
        String msg = e.getBindingResult().getFieldErrors().stream()
                .map(fe -> fe.getDefaultMessage())
                .collect(Collectors.joining("；"));
        return ResponseResult.fail(ResultCode.PARAM_ERROR.getCode(), msg);
    }

    /** 缺少 multipart 必填字段 */
    @ExceptionHandler(MissingServletRequestPartException.class)
    public ResponseResult<Object> handleMissingPart(MissingServletRequestPartException e) {
        return ResponseResult.fail(ResultCode.PARAM_ERROR.getCode(), "缺少必填参数：" + e.getRequestPartName());
    }

    /** 上传文件超过大小限制 */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseResult<Object> handleMaxUploadSize(MaxUploadSizeExceededException e) {
        return ResponseResult.fail(ResultCode.PARAM_ERROR.getCode(), "文件大小超出限制（最大 50MB）");
    }

    /** 未知异常（系统异常）：记录完整堆栈 + 接口上下文 + traceId，返回通用提示 */
    @ExceptionHandler(Exception.class)
    public ResponseResult<Object> handleOther(Exception e, HttpServletRequest request) {
        // 优先从 request attribute 读取（与线程上下文解耦，最可靠），其次退回 MDC
        String traceId = (String) request.getAttribute(TraceIdFilter.TRACE_ID_ATTR);
        if (traceId == null) {
            traceId = MDC.get("traceId");
        }
        if (traceId == null) {
            traceId = "-";
        }
        log.error("[{}] 系统异常 | {} {} | query: {}",
                traceId, request.getMethod(), request.getRequestURI(), request.getQueryString(), e);
        return ResponseResult.fail(ResultCode.SYSTEM_ERROR.getCode(),
                "系统异常，请稍后重试（traceId: " + traceId + "）");
    }
}