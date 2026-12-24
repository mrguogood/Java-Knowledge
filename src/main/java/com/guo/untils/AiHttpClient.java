package com.guo.untils;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * OpenAI 兼容协议的轻量 HTTP 客户端
 * <p>
 * 基于 JDK 8 的 HttpURLConnection 手写实现，不依赖任何厂商 SDK，
 * 统一负责 JSON 请求发送与 SSE 流式响应的逐行读取。
 *
 * @author gcs
 */
@Component
public class AiHttpClient {

    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 120_000;

    private final ObjectMapper objectMapper;

    public AiHttpClient(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * 发送非流式 JSON 请求，返回响应体字符串
     */
    public String postJson(String url, String apiKey, Map<String, Object> body) throws IOException {
        HttpURLConnection conn = openConnection(url, apiKey);
        writeBody(conn, body);
        int code = conn.getResponseCode();
        InputStream is = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
        String resp = readString(is);
        conn.disconnect();
        if (code >= 400) {
            throw new IllegalStateException("模型接口调用失败，HTTP " + code + ": " + resp);
        }
        return resp;
    }

    /**
     * 发送流式 SSE 请求，逐条回调 data 片段内容
     */
    public void streamJson(String url, String apiKey, Map<String, Object> body, SseDataHandler handler) throws Exception {
        HttpURLConnection conn = openConnection(url, apiKey);
        conn.setRequestProperty("Accept", "text/event-stream");
        writeBody(conn, body);
        int code = conn.getResponseCode();
        if (code >= 400) {
            String err = readString(conn.getErrorStream());
            conn.disconnect();
            throw new IllegalStateException("模型流式接口调用失败，HTTP " + code + ": " + err);
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    continue;
                }
                // SSE 格式：data: {...}，结束标记 data: [DONE]
                if (line.startsWith("data:")) {
                    String data = line.substring(5).trim();
                    if ("[DONE]".equals(data)) {
                        break;
                    }
                    if (!data.isEmpty()) {
                        handler.onData(data);
                    }
                }
            }
        } finally {
            conn.disconnect();
        }
    }

    private HttpURLConnection openConnection(String url, String apiKey) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Authorization", "Bearer " + apiKey);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setDoOutput(true);
        return conn;
    }

    private void writeBody(HttpURLConnection conn, Map<String, Object> body) throws IOException {
        String json = objectMapper.writeValueAsString(body);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(json.getBytes(StandardCharsets.UTF_8));
        }
    }

    private String readString(InputStream is) throws IOException {
        if (is == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            char[] buf = new char[8192];
            int n;
            while ((n = reader.read(buf)) != -1) {
                sb.append(buf, 0, n);
            }
        }
        return sb.toString();
    }

    /**
     * SSE data 片段回调
     */
    @FunctionalInterface
    public interface SseDataHandler {
        void onData(String data) throws Exception;
    }
}