package com.cryptoanalysis.sentiment.service;

import com.cryptoanalysis.sentiment.dto.SentimentSignalDTO;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import org.springframework.web.util.UriComponentsBuilder;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;

/**
 * Service for retrieving sentiment-based trading signals from MarketSignalApi
 * Integrates with FastAPI sentiment analysis service
 */
@Service
@Slf4j
public class SentimentSignalService {

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate timescaleJdbc;

    @Value("${ai.signal.base-url:http://localhost:8000}")
    private String aiSignalBaseUrl;

    public SentimentSignalService(RestTemplate restTemplate, ObjectMapper objectMapper,
                                  @Qualifier("timescaleDataSource") DataSource timescaleDataSource) {
        this.restTemplate = restTemplate;
        this.objectMapper = objectMapper;
        this.timescaleJdbc = new JdbcTemplate(timescaleDataSource);
    }

    private boolean useLocalSignal() {
        return aiSignalBaseUrl == null || aiSignalBaseUrl.isBlank() || "none".equalsIgnoreCase(aiSignalBaseUrl.trim());
    }

    /**
     * Get sentiment signal and trading recommendation for a cryptocurrency symbol
     *
     * @param symbol   Cryptocurrency symbol (e.g., "BTC", "ETH")
     * @param windowH  Time window for moving average in hours (default: 4)
     * @return Sentiment signal with recommendation
     * @throws ResponseStatusException if signal service is unavailable or returns error
     */
    public SentimentSignalDTO getSentimentSignal(String symbol, Integer windowH) {
        if (useLocalSignal()) {
            return computeSignalLocally(symbol, windowH != null ? windowH : 4);
        }
        try {
            log.info("Fetching sentiment signal for symbol: {} with window: {}h", symbol, windowH);

            // Build URL with query parameters
            String url = UriComponentsBuilder.fromHttpUrl(aiSignalBaseUrl + "/api/v1/sentiment/signal")
                    .queryParam("symbol", symbol.toUpperCase())
                    .queryParam("window_h", windowH != null ? windowH : 4)
                    .toUriString();

            // Call MarketSignalApi
            ResponseEntity<String> response = restTemplate.exchange(
                    url,
                    HttpMethod.GET,
                    null,
                    String.class
            );

            // Parse response
            SentimentSignalDTO signalDTO = objectMapper.readValue(response.getBody(), SentimentSignalDTO.class);

            // Check for error in response
            if (signalDTO.getError() != null) {
                log.warn("Sentiment signal API returned error: {}", signalDTO.getError());
                throw new ResponseStatusException(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "Insufficient sentiment data: " + signalDTO.getError()
                );
            }

            log.info("Successfully retrieved sentiment signal for {}: {} (MAS: {})",
                    symbol, signalDTO.getRecommendation().getSignal(), signalDTO.getCurrentMas());

            return signalDTO;

        } catch (HttpClientErrorException e) {
            log.error("HTTP error calling sentiment signal API: {} - {}", e.getStatusCode(), e.getMessage());
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Sentiment signal service error: " + e.getMessage()
            );
        } catch (ResponseStatusException e) {
            throw e; // Re-throw our custom exceptions
        } catch (Exception e) {
            log.error("Error retrieving sentiment signal for symbol: {}", symbol, e);
            throw new ResponseStatusException(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    "Failed to retrieve sentiment signal: " + e.getMessage()
            );
        }
    }

    /**
     * Check if sentiment signal service is available
     *
     * @return true if service is healthy
     */
    public boolean isServiceAvailable() {
        if (useLocalSignal()) {
            return true;
        }
        try {
            String healthUrl = aiSignalBaseUrl + "/docs"; // FastAPI auto-generates /docs
            ResponseEntity<String> response = restTemplate.exchange(
                    healthUrl,
                    HttpMethod.GET,
                    null,
                    String.class
            );
            return response.getStatusCode().is2xxSuccessful();
        } catch (Exception e) {
            log.warn("Sentiment signal service health check failed: {}", e.getMessage());
            return false;
        }
    }

    /**
     * Same algorithm as ai_engine/ai_worker/api/MarketSignalApi.py, run directly against
     * the sentiment_hourly_metrics view (used when no Python signal API is deployed).
     */
    private SentimentSignalDTO computeSignalLocally(String symbol, int windowH) {
        String sym = symbol.toUpperCase();
        int preceding = Math.max(0, Math.min(windowH, 168) - 1);
        List<Map<String, Object>> rows;
        if ("ALL".equals(sym)) {
            rows = timescaleJdbc.queryForList("""
                    SELECT bucket,
                           AVG(SUM(weighted_avg_sentiment * article_count) / NULLIF(SUM(article_count), 0)) OVER (
                               ORDER BY bucket ROWS BETWEEN %d PRECEDING AND CURRENT ROW
                           ) AS mas_value,
                           SUM(article_count) AS article_count
                    FROM sentiment_hourly_metrics
                    GROUP BY bucket
                    ORDER BY bucket DESC
                    LIMIT 2
                    """.formatted(preceding));
        } else {
            rows = timescaleJdbc.queryForList("""
                    SELECT bucket,
                           AVG(weighted_avg_sentiment) OVER (
                               ORDER BY bucket ROWS BETWEEN %d PRECEDING AND CURRENT ROW
                           ) AS mas_value,
                           article_count
                    FROM sentiment_hourly_metrics
                    WHERE target_entity = ?
                    ORDER BY bucket DESC
                    LIMIT 2
                    """.formatted(preceding), sym);
        }

        if (rows.isEmpty() || rows.get(0).get("mas_value") == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Insufficient sentiment data: There are not enough data to calculate sentiment signal");
        }

        double currentMas = ((Number) rows.get(0).get("mas_value")).doubleValue();
        Object prevValue = rows.size() > 1 ? rows.get(1).get("mas_value") : null;
        double prevMas = prevValue != null ? ((Number) prevValue).doubleValue() : currentMas;
        Object count = rows.get(0).get("article_count");

        SentimentSignalDTO dto = new SentimentSignalDTO();
        dto.setSymbol(sym);
        dto.setWindow(windowH + "h");
        dto.setCurrentMas(BigDecimal.valueOf(currentMas).setScale(4, RoundingMode.HALF_UP).doubleValue());
        dto.setArticleCountLastHour(count != null ? ((Number) count).intValue() : 0);
        dto.setRecommendation(calculateSignal(currentMas, prevMas));
        return dto;
    }

    private SentimentSignalDTO.RecommendationDTO calculateSignal(double currentMas, double prevMas) {
        if (currentMas >= 0.7) {
            return new SentimentSignalDTO.RecommendationDTO("WARNING", "Gradual profit-taking (Extreme Greed)", "red");
        }
        if (currentMas <= -0.3) {
            return new SentimentSignalDTO.RecommendationDTO("RECOMMEND", "Buy the dip / Monitor closely (Extreme Fear)", "green");
        }
        if (currentMas > prevMas) {
            return new SentimentSignalDTO.RecommendationDTO("HOLD", "Maintain position (Positive momentum)", "blue");
        }
        return new SentimentSignalDTO.RecommendationDTO("NEUTRAL", "Market is range-bound / No clear trend", "gray");
    }
}
