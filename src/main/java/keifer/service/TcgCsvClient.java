package keifer.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * TCGCSV: a free daily copy of TCGplayer's catalogue and market prices, needing no key.
 *
 * It is published as one file of products and one of prices per set, renewed around 20:00 UTC, in
 * TCGplayer's own group and product ids. It carries no SKUs, so it prices a printing and finish
 * but not a condition.
 */
@Slf4j
@Component
public class TcgCsvClient {

    // Category 1 is Magic
    private static final String BASE_URL = "https://tcgcsv.com/tcgplayer/1";
    private static final String USER_AGENT = "card-price-sync/1.0";

    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 15_000;
    private static final long MIN_MS_BETWEEN_REQUESTS = 100;

    /*
     * One file failing says something about that file; several in a row say the site is down, and
     * waiting on every remaining set in turn would hold a refresh for an hour.
     */
    private static final int FAILURES_BEFORE_BACKOFF = 3;
    private static final Duration BACKOFF = Duration.ofMinutes(10);

    private final RestTemplate restTemplate;

    private long lastRequestAt;
    private int consecutiveFailures;
    private Instant unavailableUntil;

    @Autowired
    public TcgCsvClient() {
        this(buildRestTemplate());
    }

    TcgCsvClient(RestTemplate restTemplate) {

        this.restTemplate = restTemplate;

        // Some of the files are labelled text/json, which is otherwise refused as not being JSON
        for (HttpMessageConverter<?> converter : restTemplate.getMessageConverters()) {
            if (converter instanceof MappingJackson2HttpMessageConverter) {
                ((MappingJackson2HttpMessageConverter) converter).setSupportedMediaTypes(Arrays.asList(
                        MediaType.APPLICATION_JSON, new MediaType("application", "*+json"), new MediaType("text", "json")));
            }
        }
    }

    public List<Group> groups() {
        return get("/groups", GroupResponse.class);
    }

    /** Every product in a set, cards and sealed alike; empty where there is no such set. */
    public List<Product> products(int groupId) {
        return get("/" + groupId + "/products", ProductResponse.class);
    }

    public List<Price> prices(int groupId) {
        return get("/" + groupId + "/prices", PriceResponse.class);
    }

    private <T, R extends Response<T>> List<T> get(String path, Class<R> responseType) {

        checkAvailable();

        RestClientException failure = null;

        // Twice, so that a blip does not cost a set its prices for the day
        for (int attempt = 0; attempt < 2; ++attempt) {

            throttle();

            try {
                R response = restTemplate.exchange(BASE_URL + path, HttpMethod.GET,
                        new HttpEntity<>(headers()), responseType).getBody();
                succeeded();
                return response == null || response.getResults() == null
                        ? Collections.emptyList() : response.getResults();
            } catch (HttpClientErrorException.NotFound e) {
                succeeded();
                log.warn("TCGCSV holds nothing at {}", path);
                return Collections.emptyList();
            } catch (RestClientException e) {
                failure = e;
            }
        }

        failed();
        throw new TcgServiceException(HttpStatus.BAD_GATEWAY, "TCGCSV could not be read at " + path + ".", failure);
    }

    private synchronized void checkAvailable() {
        if (unavailableUntil != null && Instant.now().isBefore(unavailableUntil)) {
            throw new TcgServiceException(HttpStatus.BAD_GATEWAY,
                    "TCGCSV is unavailable; not trying again until " + unavailableUntil + ".");
        }
    }

    private synchronized void succeeded() {
        consecutiveFailures = 0;
        unavailableUntil = null;
    }

    private synchronized void failed() {
        if (++consecutiveFailures >= FAILURES_BEFORE_BACKOFF) {
            consecutiveFailures = 0;
            unavailableUntil = Instant.now().plus(BACKOFF);
            log.error("TCGCSV has failed {} times running; leaving it alone until {}",
                    FAILURES_BEFORE_BACKOFF, unavailableUntil);
        }
    }

    private synchronized void throttle() {

        long wait = lastRequestAt + MIN_MS_BETWEEN_REQUESTS - System.currentTimeMillis();

        if (wait > 0) {
            try {
                Thread.sleep(wait);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        lastRequestAt = System.currentTimeMillis();
    }

    private static HttpHeaders headers() {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.USER_AGENT, USER_AGENT);
        return headers;
    }

    private static RestTemplate buildRestTemplate() {

        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(CONNECT_TIMEOUT_MS);
        requestFactory.setReadTimeout(READ_TIMEOUT_MS);

        return new RestTemplate(requestFactory);
    }

    @Data
    @NoArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class Response<T> {
        private List<T> results;
    }

    static class GroupResponse extends Response<Group> { }

    static class ProductResponse extends Response<Product> { }

    static class PriceResponse extends Response<Price> { }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Group {
        private Integer groupId;
        private String name;
        private String abbreviation;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Product {

        private Long productId;
        private String name;
        private List<ExtendedData> extendedData;

        /** Cards carry a rarity or a collector number; sealed products carry neither. */
        boolean isCard() {
            return extendedData != null && extendedData.stream()
                    .anyMatch(data -> "Rarity".equals(data.getName()) || "Number".equals(data.getName()));
        }
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ExtendedData {
        private String name;
    }

    /** What a near mint copy of one finish of a product is worth. */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Price {
        private Long productId;
        private Double marketPrice;
        private String subTypeName;
    }

}
