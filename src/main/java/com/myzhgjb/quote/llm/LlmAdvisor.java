package com.myzhgjb.quote.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DeepSeek 只读顾问：只生成风险提示/处置建议，绝不参与金额、状态流转、审批决策。
 * 密钥仅从环境变量读取；未配置/超时/异常时自动降级为本地规则文本。
 */
@Service
public class LlmAdvisor {
    private final String apiKey;
    private final String baseUrl;
    private final String model;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public LlmAdvisor(
            @Value("${app.deepseek.api-key:${DEEPSEEK_API_KEY:}}") String apiKey,
            @Value("${app.deepseek.base-url:${DEEPSEEK_BASE_URL:https://api.deepseek.com}}") String baseUrl,
            @Value("${app.deepseek.model:${DEEPSEEK_MODEL:deepseek-flash}}") String model) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.model = model;
    }

    public boolean isEnabled() { return !apiKey.isEmpty(); }

    public Map<String, Object> advise(Map<String, Object> snapshot) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", isEnabled());
        out.put("model", model);
        out.put("readonly", true);
        if (!isEnabled()) {
            out.put("source", "local-fallback");
            out.put("text", localAdvice(snapshot));
            out.put("note", "未配置 DEEPSEEK_API_KEY，已降级为本地规则文本，不影响任何确定性流程");
            return out;
        }
        try {
            String prompt = "你是企业风控只读顾问。基于业务快照用中文给出2条风险提示和1条处置建议，每条不超过30字。只做提示，不要修改数字或状态。快照：" + snapshot;
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", model);
            body.put("messages", List.of(Map.of("role", "user", "content", prompt)));
            body.put("max_tokens", 180);
            body.put("temperature", 0.2);
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/chat/completions"))
                    .timeout(Duration.ofSeconds(12))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                out.put("source", "local-fallback");
                out.put("text", localAdvice(snapshot));
                out.put("note", "模型服务返回 HTTP " + resp.statusCode() + "，已降级");
                return out;
            }
            String text = mapper.readTree(resp.body()).path("choices").path(0)
                    .path("message").path("content").asText("");
            out.put("source", "deepseek");
            out.put("text", text.isEmpty() ? localAdvice(snapshot) : text);
            out.put("note", "模型输出仅作参考，未参与任何状态/金额/审批决策");
            return out;
        } catch (Exception e) {
            out.put("source", "local-fallback");
            out.put("text", localAdvice(snapshot));
            out.put("note", "模型调用异常（" + e.getClass().getSimpleName() + "），已降级");
            return out;
        }
    }

    private String localAdvice(Map<String, Object> s) {
        Object state = s.get("state");
        return "【规则提示】当前状态 " + state + "，后续动作受状态机白名单约束；\\n"
             + "【规则提示】金额与审批级数由确定性代码计算，模型不得改写；\\n"
             + "【处置建议】先完成当前状态的必需动作，再推进到下一状态。";
    }
}
