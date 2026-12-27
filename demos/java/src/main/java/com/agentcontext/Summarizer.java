package com.agentcontext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pluggable summarization interface with a zero-cost local deterministic default
 * and an optional OpenAI-compatible HTTP implementation.
 */
public interface Summarizer {
    String summarize(String text, List<String> preserveRefs, List<String> preserveTags, int maxChars);

    final class DeterministicSummarizer implements Summarizer {
        @Override
        public String summarize(String text, List<String> preserveRefs, List<String> preserveTags, int maxChars) {
            int limit = maxChars > 0 ? maxChars : 60;
            String normalized = text.replace("\n", "。");
            String[] rawSegs = normalized.split("。");
            List<String> segs = new ArrayList<>();
            for (String s : rawSegs) {
                String trimmed = s.trim();
                if (!trimmed.isEmpty()) {
                    segs.add(trimmed);
                }
            }
            if (segs.isEmpty()) {
                return "";
            }
            String summary = segs.get(0);
            if (segs.size() > 1 && summary.codePointCount(0, summary.length()) < 40) {
                String chosen = null;
                for (int i = 1; i < segs.size(); i++) {
                    String seg = segs.get(i);
                    boolean hasDigit = seg.codePoints().anyMatch(Character::isDigit);
                    if (hasDigit || seg.contains("ref_")) {
                        chosen = seg;
                        break;
                    }
                }
                if (chosen == null) {
                    chosen = segs.get(1);
                }
                summary = summary + "。" + chosen;
            }
            int cpCount = summary.codePointCount(0, summary.length());
            if (cpCount > limit) {
                int cutIdx = summary.offsetByCodePoints(0, limit - 1);
                return summary.substring(0, cutIdx) + "…";
            }
            if (!summary.endsWith("。") && !summary.endsWith("…")) {
                summary += "。";
            }
            return summary;
        }
    }

    final class OpenAICompatibleSummarizer implements Summarizer {
        private final String baseUrl;
        private final String apiKey;
        private final String model;
        private final DeterministicSummarizer fallback = new DeterministicSummarizer();

        public OpenAICompatibleSummarizer(String baseUrl, String apiKey, String model) {
            String resolvedBase = (baseUrl == null || baseUrl.isBlank())
                    ? System.getenv().getOrDefault("OPENAI_BASE_URL", "https://api.openai.com/v1")
                    : baseUrl;
            this.baseUrl = resolvedBase.replaceAll("/+$", "");
            this.apiKey = (apiKey == null) ? System.getenv().getOrDefault("OPENAI_API_KEY", "") : apiKey;
            this.model = (model == null || model.isBlank())
                    ? System.getenv().getOrDefault("OPENAI_MODEL", "gpt-4o-mini")
                    : model;
        }

        @Override
        @SuppressWarnings("unchecked")
        public String summarize(String text, List<String> preserveRefs, List<String> preserveTags, int maxChars) {
            if (apiKey == null || apiKey.isBlank()) {
                return fallback.summarize(text, preserveRefs, preserveTags, maxChars);
            }
            try {
                String prompt = "请将以下分析结论压缩至不超过 " + maxChars + " 个中文字符，"
                        + "必须保留关键数值、句柄标识(" + String.join(", ", preserveRefs) + ")与业务标签("
                        + String.join(", ", preserveTags) + ")：\n" + text;
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("model", model);
                payload.put("temperature", 0.0);
                payload.put("messages", List.of(
                        Map.of("role", "system", "content", "你是严谨的数据分析摘要器，禁止编造数字或改动标识。"),
                        Map.of("role", "user", "content", prompt)
                ));
                HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(baseUrl + "/chat/completions"))
                        .timeout(Duration.ofSeconds(15))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + apiKey)
                        .POST(HttpRequest.BodyPublishers.ofString(SimpleJson.canonical(payload)))
                        .build();
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                Map<String, Object> body = (Map<String, Object>) SimpleJson.parse(resp.body());
                List<Object> choices = (List<Object>) body.get("choices");
                if (choices != null && !choices.isEmpty()) {
                    Map<String, Object> first = (Map<String, Object>) choices.get(0);
                    Map<String, Object> msg = (Map<String, Object>) first.get("message");
                    String content = String.valueOf(msg.get("content")).trim();
                    if (!content.isEmpty()) {
                        return content;
                    }
                }
            } catch (Exception ignored) {
                // Fall back deterministically
            }
            return fallback.summarize(text, preserveRefs, preserveTags, maxChars);
        }
    }
}
