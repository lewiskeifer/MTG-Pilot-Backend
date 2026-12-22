package keifer.service;

import com.google.common.collect.ImmutableMap;
import keifer.api.model.Card;
import keifer.persistence.VersionRepository;
import keifer.persistence.model.CardEntity;
import keifer.persistence.model.VersionEntity;
import keifer.service.model.CardCondition;
import lombok.NonNull;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * Prices and lookups from TCGCSV's daily copy of TCGplayer.
 *
 * Cards are priced by the product id in their image's address, never by name, so how a card is
 * spelled has no bearing on whether it is priced.
 */
@Slf4j
@Service
public class TcgServiceImpl implements TcgService {

    private static final String TIME_ZONE = "America/New_York";

    // Prices are published once a day; this only needs to outlast a refresh
    private static final Duration PRICES_KEPT = Duration.ofHours(6);
    private static final Duration FAILURE_KEPT = Duration.ofMinutes(10);

    private final TcgCsvClient tcgCsvClient;
    private final VersionRepository versionRepository;

    private final Map<Integer, GroupPrices> pricesByGroup = new ConcurrentHashMap<>();
    private final Map<Integer, Instant> failedGroups = new ConcurrentHashMap<>();

    /*
     * Every product of every set. Needed where there is no set to go on: listing the sets a card
     * was printed in, and sealed products, which are stored without one. A file per set makes it
     * a couple of minutes' reading, so it is done in the background and kept.
     */
    private final Map<Integer, List<CatalogueProduct>> catalogue = new ConcurrentHashMap<>();
    private final Map<Long, Integer> groupIdsByProduct = new ConcurrentHashMap<>();
    private volatile boolean catalogueReady;
    private final AtomicBoolean catalogueLoading = new AtomicBoolean();

    public TcgServiceImpl(@NonNull TcgCsvClient tcgCsvClient, @NonNull VersionRepository versionRepository) {
        this.tcgCsvClient = tcgCsvClient;
        this.versionRepository = versionRepository;
    }

    // ---- Prices ----

    @Override
    public double fetchMarketPrice(CardEntity card) {

        // Only near mint is published. A played card keeps the price it has rather than take this one
        if (card.getCardCondition() != CardCondition.NEAR_MINT) {
            return 0;
        }

        Long productId = CardProducts.productIdOf(card.getUrl());

        if (productId == null || card.getGroupId() == null) {
            log.warn("No product id to price {} by; leaving it unpriced", card.describe());
            return 0;
        }

        return price(card.getGroupId(), productId, Boolean.TRUE.equals(card.getIsFoil()), card.describe());
    }

    @Override
    public double fetchMarketPriceByProductId(String productId, String description) {

        if (productId == null || productId.isEmpty()) {
            return 0;
        }

        Long id;
        try {
            id = Long.valueOf(productId);
        } catch (NumberFormatException e) {
            log.warn("{} has an unreadable productId, {}; leaving it unpriced", description, productId);
            return 0;
        }

        if (!groupIdsByProduct.containsKey(id) && !catalogueReady) {
            loadCatalogueOnce();
        }

        Integer groupId = groupIdsByProduct.get(id);

        if (groupId == null) {
            log.warn("The catalogue holds no product for {} [productId {}]; leaving it unpriced", description, productId);
            return 0;
        }

        return price(groupId, id, false, description);
    }

    private double price(int groupId, long productId, boolean foil, String description) {

        Double price = pricesOf(groupId).get(priceKey(productId, foil));

        if (price == null) {
            log.warn("No market price for {} [productId {}]; leaving it unpriced", description, productId);
            return 0;
        }

        return price;
    }

    private Map<String, Double> pricesOf(int groupId) {

        GroupPrices known = pricesByGroup.get(groupId);

        if (known != null && Instant.now().isBefore(known.getReadAt().plus(PRICES_KEPT))) {
            return known.getPrices();
        }

        // A set that has just failed is not asked for again on behalf of its every other card
        Instant failedAt = failedGroups.get(groupId);

        if (failedAt != null && Instant.now().isBefore(failedAt.plus(FAILURE_KEPT))) {
            throw new TcgServiceException(HttpStatus.BAD_GATEWAY, "Prices for set " + groupId + " could not be read.");
        }

        Map<String, Double> prices = new HashMap<>();

        try {
            for (TcgCsvClient.Price price : tcgCsvClient.prices(groupId)) {
                if (price.getMarketPrice() != null && price.getMarketPrice() > 0) {
                    prices.put(priceKey(price.getProductId(), "Foil".equalsIgnoreCase(price.getSubTypeName())),
                            price.getMarketPrice());
                }
            }
        } catch (TcgServiceException e) {
            log.error("Could not read prices for set {}", groupId, e);
            failedGroups.put(groupId, Instant.now());
            throw e;
        }

        failedGroups.remove(groupId);
        pricesByGroup.put(groupId, new GroupPrices(Instant.now(), prices));

        return prices;
    }

    private static String priceKey(long productId, boolean foil) {
        return productId + (foil ? "F" : "N");
    }

    // ---- Lookups ----

    @Override
    public Map<String, String> fetchProductConditionIdAndUrl(Card card) {

        boolean foil = Boolean.TRUE.equals(card.getIsFoil());
        CardCondition condition = CardCondition.fromString(card.getCardCondition());

        if (condition == null) {
            throw new TcgServiceException(HttpStatus.BAD_REQUEST, "Unknown card condition: " + card.getCardCondition());
        }

        List<CatalogueProduct> matches = productsOf(card.getGroupId()).stream()
                .filter(CatalogueProduct::isCard)
                .filter(product -> CardProducts.matchRank(card.getName(), product.getName()) != CardProducts.NO_MATCH)
                .sorted(Comparator.comparing(product -> CardProducts.matchRank(card.getName(), product.getName())))
                .collect(Collectors.toList());

        /*
         * The best named that is known in this finish. An unpriced finish is indistinguishable
         * from one never printed, so where none is priced the best named is taken.
         */
        CatalogueProduct match = matches.stream()
                .filter(product -> pricesOf(card.getGroupId()).containsKey(priceKey(product.getProductId(), foil)))
                .findFirst()
                .orElse(matches.isEmpty() ? null : matches.get(0));

        if (match == null) {
            throw new TcgServiceException(HttpStatus.BAD_REQUEST,
                    "Failed to find card with name: " + card.getName() + " and set: " + card.getSet());
        }

        return ImmutableMap.of(
                "productConditionId", CardProducts.conditionId(match.getProductId(), condition, foil),
                "image", CardProducts.imageUrl(match.getProductId()),
                "name", match.getName());
    }

    @Override
    public List<String> fetchVersions(String cardName) {

        requireCatalogue();

        Set<String> versions = new LinkedHashSet<>();

        for (Map.Entry<Integer, List<CatalogueProduct>> set : catalogue.entrySet()) {

            boolean printedHere = set.getValue().stream().anyMatch(product -> product.isCard()
                    && CardProducts.matchRank(cardName, product.getName()) != CardProducts.NO_MATCH);

            if (printedHere) {
                /*
                 * Every name the set has gone by. Sets get renamed, and the card screen looks for
                 * the name already on the card: finding it missing, it selects another set.
                 */
                versionRepository.findAllByGroupId(set.getKey()).forEach(version -> versions.add(version.getName()));
            }
        }

        if (versions.isEmpty()) {
            throw new TcgServiceException(HttpStatus.BAD_REQUEST, "Failed to find card with name: " + cardName + ".");
        }

        return versions.stream().sorted().collect(Collectors.toList());
    }

    @Override
    public Map<String, String> fetchProductIdAndUrl(String name) {

        requireCatalogue();

        String wanted = CardProducts.flatten(name);
        List<String> words = new ArrayList<>();
        for (String word : name.trim().split("\\s+")) {
            if (!CardProducts.flatten(word).isEmpty()) {
                words.add(CardProducts.flatten(word));
            }
        }

        // The exact name, or else the shortest name with every word asked for in it
        CatalogueProduct match = words.isEmpty() ? null : catalogue.values().stream()
                .flatMap(List::stream)
                .filter(product -> !product.isCard())
                .filter(product -> {
                    String productName = CardProducts.flatten(product.getName());
                    return words.stream().allMatch(productName::contains);
                })
                .min(Comparator
                        .comparing((CatalogueProduct product) -> !wanted.equals(CardProducts.flatten(product.getName())))
                        .thenComparing(product -> product.getName().length())
                        .thenComparing(CatalogueProduct::getProductId))
                .orElse(null);

        if (match == null) {
            throw new TcgServiceException(HttpStatus.BAD_REQUEST, "Failed to find product with name: " + name + ".");
        }

        log.info("Taking {} [productId {}] for the sealed product {}", match.getName(), match.getProductId(), name);

        return ImmutableMap.of("productId", String.valueOf(match.getProductId()),
                "url", CardProducts.imageUrl(match.getProductId()));
    }

    // ---- Catalogue ----

    // Fires at 8 AM every day
    @Scheduled(cron = "0 0 8 * * *", zone = TIME_ZONE)
    @Override
    public void syncVersions() {

        for (TcgCsvClient.Group group : tcgCsvClient.groups()) {
            if (versionRepository.findTopByName(group.getName()) == null) {
                versionRepository.save(VersionEntity.builder()
                        .groupId(group.getGroupId())
                        .name(group.getName())
                        .abbreviation(group.getAbbreviation() != null ? group.getAbbreviation() : "")
                        .build());
            }
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void loadCatalogueInBackground() {

        if (!catalogueLoading.compareAndSet(false, true)) {
            return;
        }

        Thread thread = new Thread(() -> {
            try {
                loadCatalogueOnce();
            } catch (RuntimeException e) {
                log.error("Could not load the catalogue; the next lookup that needs it will try again", e);
            } finally {
                catalogueLoading.set(false);
            }
        }, "catalogue-load");

        thread.setDaemon(true);
        thread.start();
    }

    private synchronized void loadCatalogueOnce() {
        if (!catalogueReady) {
            loadCatalogue();
        }
    }

    // Fires at 5 PM every day, after the day's files are published
    @Scheduled(cron = "0 0 17 * * *", zone = TIME_ZONE)
    public synchronized void loadCatalogue() {

        long start = System.currentTimeMillis();
        List<TcgCsvClient.Group> groups = tcgCsvClient.groups();
        int failed = 0;

        for (TcgCsvClient.Group group : groups) {
            try {
                readProducts(group.getGroupId());
            } catch (TcgServiceException e) {
                // Whatever was read of it before still stands
                ++failed;
                log.warn("Could not read the products of {}: {}", group.getName(), e.getMessage());
            }
        }

        // The odd set missing is no reason to refuse every lookup; most of them missing is
        if (!groups.isEmpty() && failed * 20 <= groups.size()) {
            catalogueReady = true;
        }

        log.info("Read the catalogue: {} products in {} sets, {} sets failed, in {} ms",
                groupIdsByProduct.size(), groups.size(), failed, System.currentTimeMillis() - start);
    }

    private List<CatalogueProduct> productsOf(int groupId) {
        List<CatalogueProduct> known = catalogue.get(groupId);
        return known != null && !known.isEmpty() ? known : readProducts(groupId);
    }

    private List<CatalogueProduct> readProducts(int groupId) {

        List<CatalogueProduct> products = tcgCsvClient.products(groupId).stream()
                .filter(product -> product.getProductId() != null && product.getName() != null)
                .map(product -> new CatalogueProduct(product.getProductId(), product.getName(), product.isCard()))
                .collect(Collectors.toList());

        catalogue.put(groupId, products);
        products.forEach(product -> groupIdsByProduct.put(product.getProductId(), groupId));

        return products;
    }

    private void requireCatalogue() {
        if (!catalogueReady) {
            loadCatalogueInBackground();
            throw new TcgServiceException(HttpStatus.SERVICE_UNAVAILABLE,
                    "The card catalogue is still loading. Try again in a few minutes.");
        }
    }

    /** As much of a product as is worth keeping a hundred thousand of. */
    @Value
    private static class CatalogueProduct {
        private long productId;
        private String name;
        private boolean card;
    }

    @Value
    private static class GroupPrices {
        private Instant readAt;
        private Map<String, Double> prices;
    }

}
