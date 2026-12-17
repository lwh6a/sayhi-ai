package dev.sayhi.agent.platform.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

@RestControllerAdvice
public class GatewayErrors {
    private final ObjectMapper json;

    public GatewayErrors(ObjectMapper json) {
        this.json = json;
    }

    @ExceptionHandler(RestClientResponseException.class)
    public ProblemDetail upstream(RestClientResponseException error) {
        var status = error.getStatusCode();
        if (status.value() == 401 || status.value() == 403) {
            return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_GATEWAY, "Hub 拒绝访问，请检查服务令牌");
        }
        if (status.is5xxServerError()) return unavailable();
        String reason = status.value() == 409 ? "请求冲突，请确认项目与任务状态" : "Hub 未接受请求";
        try {
            var body = json.readTree(error.getResponseBodyAsByteArray());
            if (body != null && body.hasNonNull("detail")) reason = body.path("detail").asText();
        } catch (IOException ignored) {
            // 非 JSON 响应仅展示状态，不透传上游页面。
        }
        return ProblemDetail.forStatusAndDetail(status, reason);
    }

    @ExceptionHandler(RestClientException.class)
    public ProblemDetail unavailable() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_GATEWAY, "无法读取 Hub，请检查端口、服务状态和版本");
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ProblemDetail tooLarge() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.PAYLOAD_TOO_LARGE, "单个文件不超过 10 MB，合计不超过 20 MB");
    }
}
