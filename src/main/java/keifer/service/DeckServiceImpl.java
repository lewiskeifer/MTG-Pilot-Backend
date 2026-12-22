package keifer.service;

import keifer.api.model.Card;
import keifer.api.model.Deck;
import keifer.converter.CardConverter;
import keifer.converter.DeckConverter;
import keifer.persistence.CardRepository;
import keifer.persistence.DeckRepository;
import keifer.persistence.UserRepository;
import keifer.persistence.VersionRepository;
import keifer.persistence.model.*;
import keifer.service.model.CardCondition;
import keifer.service.model.DeckFormat;
import keifer.service.model.PriceBaselines;
import keifer.service.model.PriceKind;
import lombok.NonNull;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.security.sasl.AuthenticationException;
import javax.servlet.ServletException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@Transactional
public class DeckServiceImpl implements DeckService {

    /*
     * A snapshot belongs to a day in this zone, not in whatever zone the server happens to run
     * in. The deployed server is on UTC, so a plain LocalDate.now() rolls the day over at 8 PM
     * Eastern and a refresh made in the evening lands on tomorrow's date.
     */
    private static final String TIME_ZONE = "America/New_York";
    private static final ZoneId ZONE_ID = ZoneId.of(TIME_ZONE);

    private final UserRepository userRepository;
    private final DeckRepository deckRepository;
    private final VersionRepository versionRepository;
    private final DeckConverter deckConverter;
    private final CardRepository cardRepository;
    private final CardConverter cardConverter;
    private final TcgService tcgService;
    private final PriceHistoryService priceHistoryService;
    private final TokenParsingServiceImpl tokenParsingServiceImpl;

    public DeckServiceImpl(@NonNull UserRepository userRepository,
                           @NonNull DeckRepository deckRepository,
                           @NonNull VersionRepository versionRepository,
                           @NonNull DeckConverter deckConverter,
                           @NonNull CardRepository cardRepository,
                           @NonNull CardConverter cardConverter,
                           @NonNull TcgService tcgService,
                           @NonNull PriceHistoryService priceHistoryService,
                           @NonNull TokenParsingServiceImpl tokenParsingServiceImpl) {
        this.userRepository = userRepository;
        this.deckRepository = deckRepository;
        this.versionRepository = versionRepository;
        this.deckConverter = deckConverter;
        this.cardRepository = cardRepository;
        this.cardConverter = cardConverter;
        this.tcgService = tcgService;
        this.priceHistoryService = priceHistoryService;
        this.tokenParsingServiceImpl = tokenParsingServiceImpl;
    }

    @Override
    public List<Deck> getDecks() {

        return deckRepository.findAll().stream().map(deckConverter::convert).collect(Collectors.toList());
    }

    @Override
    public List<Deck> getDecks(Long userId) {

        checkPermissions(userId);

        /*
         * The only read that carries per-card price history: the dashboard ranks individual cards
         * over the window its range buttons are set to, and gets the figures it needs to do that
         * from the cards it already downloads rather than from a second round trip.
         */
        PriceBaselines baselines = priceHistoryService.baselines(PriceKind.CARD);

        List<Deck> convertedDecks = deckRepository.findByUserEntityIdOrderBySortOrderAsc(userId)
                .stream().map(deckEntity -> deckConverter.convert(deckEntity, baselines.getPrices()))
                .collect(Collectors.toList());

        List<Deck> result = new ArrayList<>();
        result.add(buildDeckOverview(convertedDecks));
        result.addAll(convertedDecks);

        Map<String, String> baselineDates = baselines.datesAsText();
        result.forEach(deck -> deck.setBaselineDates(baselineDates));

        return result;
    }

    @Override
    public Deck getDeck(Long userId, Long deckId) {

        checkPermissions(userId);

        // Deck Overview
        if (deckId == 0) {
            return getDeckOverview(userId);
        }

        DeckEntity deckEntity = fetchDeck(userId, deckId);

        return deckConverter.convert(deckEntity);
    }

    @Override
    public List<String> getVersions() {
        List<String> versions = new ArrayList<>();
        versionRepository.findAll().forEach(versionEntity -> versions.add(versionEntity.getName()));
        Collections.sort(versions, new SortByName());
        return versions;
    }

    @Override
    public String getVersion(Integer groupId) {
        return versionRepository.findTopByGroupId(groupId).getName();
    }

    @Override
    public Card saveCard(Long userId, Long deckId, Card card) {

        checkPermissions(userId);

        checkCard(card);

        DeckEntity deckEntity = fetchDeck(userId, deckId);

        Integer groupId = groupIdOf(card.getSet());
        card.setGroupId(groupId);

        CardEntity held = heldCard(deckEntity, card);

        CardEntity cardEntity = CardEntity.builder()
                .groupId(groupId)
                .name(card.getName())
                .version(card.getSet())
                .isFoil(card.getIsFoil())
                .cardCondition(CardCondition.fromString(card.getCardCondition()))
                .purchasePrice(card.getPurchasePrice())
                .quantity(card.getQuantity())
                .deckEntity(deckEntity)
                .build();

        identify(cardEntity, card, held);

        double marketPrice = tcgService.fetchMarketPrice(cardEntity);
        cardEntity.setMarketPrice(marketPrice != 0.0 ? marketPrice : heldPrice(cardEntity, held));

        // Save new card
        if (card.getId() == null) {
            deckEntity.getCardEntities().add(cardEntity);
            deckRepository.save(deckEntity);
        }
        // Update old card
        else {
            cardEntity.setId(card.getId());
            cardRepository.save(cardEntity);
        }

        return cardConverter.convert(cardEntity);
    }

    @Override
    public Deck saveDeck(Long userId, Deck deck) throws ServletException {

        checkPermissions(userId);

        DeckEntity deckEntity = null;

        // ID with val -1 == new deck
        if (deck.getId() == null || deck.getId() == -1) {
            UserEntity userEntity = userRepository.findOneById(userId);
            if (userEntity == null) {
                throw new ServletException("User with id " + userId + " does not exist.");
            }

            /*
             * After this user's last deck, whatever position was sent. Nothing shifts to make
             * room for a new deck, so honouring one would put it beside an existing deck - and
             * the screen sends whichever position was showing for the deck viewed before. This
             * also used to take the highest position across every user's decks, and to take it
             * rather than the one after it.
             */
            int sortOrder = lastSortOrder(userId) + 1;

            deckEntity = DeckEntity.builder()
                    .name(deck.getName())
                    .deckFormat(DeckFormat.fromString(deck.getFormat()))
                    .userEntity(userEntity)
                    .sortOrder(sortOrder)
                    .build();
        } else {
            deckEntity = fetchDeck(userId, deck.getId());
            deckEntity.setName(deck.getName());
            deckEntity.setDeckFormat(DeckFormat.fromString(deck.getFormat()));

            // A save that names no position leaves the deck where it is
            Integer sortOrder = deck.getSortOrder() == null ? deckEntity.getSortOrder() : deck.getSortOrder();
            cascadeDeckOrdering(userId, deckEntity, sortOrder);
            deckEntity.setSortOrder(sortOrder);
        }

        return deckConverter.convert(deckRepository.save(deckEntity));
    }

    @Deprecated
    @Override
    public Deck saveDeckOrdering(Long userId, Long deckId, Integer order) {

        checkPermissions(userId);

        DeckEntity deckEntity = fetchDeck(userId, deckId);
        deckEntity.setSortOrder(order);

        return deckConverter.convert(deckRepository.save(deckEntity));
    }

    @Override
    public void createDeckSnapshot(Long userId, Long deckId) {

        checkPermissions(userId);

        if (deckId == 0) {
            updateMarketPrices(deckRepository.findByUserEntityIdOrderBySortOrderAsc(userId));
            return;
        }

        updateMarketPrices(Collections.singletonList(fetchDeck(userId, deckId)));
    }

    @Override
    public void deleteCard(Long userId, Long deckId, Long cardId) {

        checkPermissions(userId);

        DeckEntity deckEntity = fetchDeck(userId, deckId);

        // As with sealed: the card must be in the caller's deck, not merely exist somewhere
        CardEntity cardEntity = deckEntity.getCardEntities().stream()
                .filter(candidate -> cardId.equals(candidate.getId()))
                .findFirst()
                .orElseThrow(() -> new NotFoundException("Card with id: " + cardId + " not found in deck " + deckId + "."));

        deckEntity.getCardEntities().remove(cardEntity);
        cardRepository.delete(cardEntity);
    }

    @Override
    public void deleteDeck(Long userId, Long deckId) {

        checkPermissions(userId);

        DeckEntity deckEntity = fetchDeck(userId, deckId);

        // Moved to the end on its way out, which closes the gap it leaves
        cascadeDeckOrdering(userId, deckEntity, lastSortOrder(userId));

        deckRepository.delete(deckEntity);
    }

    private Deck getDeckOverview(Long userId) {

        checkPermissions(userId);

        List<Deck> decks = deckRepository.findByUserEntityIdOrderBySortOrderAsc(userId)
                .stream().map(deckConverter::convert).collect(Collectors.toList());

        return buildDeckOverview(decks);
    }

    private Deck buildDeckOverview(List<Deck> decks) {

        Deck overview = Deck.builder().id(0L).name("Deck Overview").cards(new ArrayList<>()).build();

        long count = 0L;
        for (Deck newDeck : decks) {
            double deckValue = 0;
            double purchasePrice = 0;
            for (Card card : newDeck.getCards()) {
                deckValue += (card.getMarketPrice() * card.getQuantity());
                purchasePrice += card.getPurchasePrice();
            }

            overview.getCards().add(Card.builder()
                    .id(count++)
                    .name(newDeck.getName())
                    .set("")
                    .purchasePrice(purchasePrice)
                    .quantity(1)
                    .url("")
                    .marketPrice(deckValue)
                    .build());
        }

        return overview;
    }

    private DeckEntity fetchDeck(Long userId, Long deckId) {

        DeckEntity deckEntity = deckRepository.findOneByUserEntityIdAndId(userId, deckId);
        if (deckEntity == null) {
            throw new NotFoundException("Deck with id: " + deckId + " not found.");
        }

        return deckEntity;
    }

    private void updateMarketPrices(List<DeckEntity> deckEntities) {

        Map<String, Double> marketPrices = fetchMarketPrices(deckEntities);

        // Today's reading for every printing touched, kept so a card can be measured over a
        // window and not just against what it cost
        priceHistoryService.record(PriceKind.CARD, marketPrices);

        for (DeckEntity deckEntity : deckEntities) {
            updateDeckMarketPrice(deckEntity, marketPrices);
        }
    }

    /*
     * One entry per printing, finish and condition, however many decks hold it. Prices are read a
     * set at a time, so a set that cannot be read costs its own cards today's price and no others:
     * those carry their stored price forward, and still get a reading for today - flat, but present.
     */
    private Map<String, Double> fetchMarketPrices(List<DeckEntity> deckEntities) {

        Map<String, Double> marketPrices = new HashMap<>();
        int failed = 0;

        for (DeckEntity deckEntity : deckEntities) {
            for (CardEntity cardEntity : deckEntity.getCardEntities()) {

                String id = cardEntity.getProductConditionId();

                if (id == null || marketPrices.containsKey(id)) {
                    continue;
                }

                try {
                    marketPrices.put(id, tcgService.fetchMarketPrice(cardEntity));
                } catch (TcgServiceException e) {
                    ++failed;
                    marketPrices.put(id, cardEntity.getMarketPrice() == null ? 0.0 : cardEntity.getMarketPrice());
                }
            }
        }

        long priced = marketPrices.values().stream().filter(price -> price != 0.0).count() - failed;
        log.info("Priced {} of {} printings; {} could not be read and carry their stored price",
                priced, marketPrices.size(), failed);

        return marketPrices;
    }

    /** A set released since the last sync is not on the list yet, so the list is synced before giving up. */
    private Integer groupIdOf(String setName) {

        VersionEntity versionEntity = versionRepository.findTopByName(setName);

        if (versionEntity == null) {
            tcgService.syncVersions();
            versionEntity = versionRepository.findTopByName(setName);
        }

        if (versionEntity == null) {
            throw new TcgServiceException(HttpStatus.BAD_REQUEST, "Failed to find set with name: " + setName);
        }

        return versionEntity.getGroupId();
    }

    /** The card being edited, as it stands; null for a new one. */
    private CardEntity heldCard(DeckEntity deckEntity, Card card) {
        return card.getId() == null ? null : deckEntity.getCardEntities().stream()
                .filter(cardEntity -> card.getId().equals(cardEntity.getId()))
                .findFirst()
                .orElse(null);
    }

    /*
     * Settles which product a card is. Editing a quantity must not look the card up afresh: names
     * are not unique within a set, so that could land on another printing, and it would trade the
     * id the card's price history is filed under for a new one.
     */
    private void identify(CardEntity cardEntity, Card card, CardEntity held) {

        if (held != null
                && cardEntity.getName().equalsIgnoreCase(held.getName())
                && cardEntity.getGroupId().equals(held.getGroupId())
                && Objects.equals(cardEntity.getIsFoil(), held.getIsFoil())
                && cardEntity.getCardCondition() == held.getCardCondition()) {

            cardEntity.setName(held.getName());
            cardEntity.setUrl(held.getUrl());
            cardEntity.setProductConditionId(held.getProductConditionId());
            return;
        }

        Map<String, String> results = tcgService.fetchProductConditionIdAndUrl(card);

        cardEntity.setName(results.getOrDefault("name", toTitleCase(card.getName())));
        cardEntity.setUrl(results.get("image"));

        // Another copy may already have a price history, under an id of TCGplayer's own
        CardEntity twin = twinOf(cardEntity);
        cardEntity.setProductConditionId(twin != null && twin.getProductConditionId() != null
                ? twin.getProductConditionId() : results.get("productConditionId"));
    }

    private CardEntity twinOf(CardEntity cardEntity) {
        return cardRepository.findTopByUrlAndCardConditionAndIsFoilOrderByIdAsc(
                cardEntity.getUrl(), cardEntity.getCardCondition(), cardEntity.getIsFoil());
    }

    /** What to show for a card with no price published: the last known one for the same thing, or zero. */
    private double heldPrice(CardEntity cardEntity, CardEntity held) {

        CardEntity same = held != null
                && Objects.equals(held.getProductConditionId(), cardEntity.getProductConditionId())
                ? held : twinOf(cardEntity);

        return same == null || same.getMarketPrice() == null ? 0.0 : same.getMarketPrice();
    }

    private void updateDeckMarketPrice(DeckEntity deckEntity, Map<String, Double> marketPrices) {

        double aggregatePurchasePrice = 0;
        double aggregateValue = 0;
        List<CardEntity> toUpdate = new ArrayList<>();

        for (CardEntity cardEntity : deckEntity.getCardEntities()) {
            aggregatePurchasePrice += cardEntity.getPurchasePrice();
            double newValue = marketPrices.getOrDefault(cardEntity.getProductConditionId(), 0.0);
            if (newValue != 0.0) {
                cardEntity.setMarketPrice(newValue);
                toUpdate.add(cardEntity);
            }
            aggregateValue += cardEntity.getMarketPrice() * cardEntity.getQuantity();
        }

        if (!toUpdate.isEmpty()) {
            cardRepository.saveAll(toUpdate);
        }

        saveDeckEntitySnapshot(deckEntity, aggregatePurchasePrice, aggregateValue);
    }

    private void saveDeckEntitySnapshot(DeckEntity deckEntity, double aggregatePurchasePrice, double aggregateValue) {

        LocalDate today = LocalDate.now(ZONE_ID);

        /*
         * Search the whole list for today rather than trusting the last element. Comparing only
         * the tail, and by day of year rather than by date, meant a stale or out of order read
         * appended a second row for the day instead of overwriting it, and the dashboard lines up
         * each deck's series by date.
         */
        DeckSnapshotEntity todaysSnapshot = deckEntity.getDeckSnapshotEntities().stream()
                .filter(snapshot -> today.equals(snapshot.getTimestamp().toLocalDate()))
                .findFirst()
                .orElse(null);

        if (todaysSnapshot != null) {

            /*
             * Says which deck, which day, and what the figures were before and after. The reason
             * to read this line at all is to see whether a second refresh actually moved
             * anything, and "snapshot found for today, overwriting" answered none of that.
             */
            log.info("Deck {} ({}): overwriting the snapshot for {} - value {} -> {}, purchase price {} -> {}",
                    deckEntity.getName(), deckEntity.getId(), today,
                    money(todaysSnapshot.getValue()), money(aggregateValue),
                    money(todaysSnapshot.getPurchasePrice()), money(aggregatePurchasePrice));

            todaysSnapshot.setPurchasePrice(aggregatePurchasePrice);
            todaysSnapshot.setValue(aggregateValue);
        } else {

            log.debug("Deck {} ({}): first snapshot for {} - value {}, purchase price {}",
                    deckEntity.getName(), deckEntity.getId(), today,
                    money(aggregateValue), money(aggregatePurchasePrice));

            deckEntity.getDeckSnapshotEntities().add(DeckSnapshotEntity.builder()
                    .purchasePrice(aggregatePurchasePrice)
                    .value(aggregateValue)
                    .timestamp(LocalDateTime.now(ZONE_ID))
                    .deckEntity(deckEntity)
                    .build());
        }

        deckRepository.save(deckEntity);
    }

    /*
     * Makes room for a deck moving to a new position: only the decks it passes shift, one place
     * back toward where it came from. Moving down used to renumber every deck from its old
     * position to the end of the list, leaving two decks at the new position.
     *
     * By position rather than by place in the list, and the moving deck is passed over by id, so
     * this still behaves where an earlier bug has already left two decks sharing a position.
     */
    private void cascadeDeckOrdering(Long userId, DeckEntity moving, Integer newOrder) {

        Integer oldOrder = moving.getSortOrder();

        if (oldOrder == null || newOrder == null || oldOrder.equals(newOrder)) {
            return;
        }

        List<DeckEntity> toUpdate = new ArrayList<>();

        for (DeckEntity deckEntity : deckRepository.findByUserEntityIdOrderBySortOrderAsc(userId)) {

            Integer order = deckEntity.getSortOrder();

            if (order == null || deckEntity.getId().equals(moving.getId())) {
                continue;
            }

            if (newOrder > oldOrder && order > oldOrder && order <= newOrder) {
                deckEntity.setSortOrder(order - 1);
                toUpdate.add(deckEntity);
            } else if (newOrder < oldOrder && order >= newOrder && order < oldOrder) {
                deckEntity.setSortOrder(order + 1);
                toUpdate.add(deckEntity);
            }
        }

        deckRepository.saveAll(toUpdate);
    }

    /** The position of this user's last deck, or 0 where they have none. */
    private int lastSortOrder(Long userId) {

        return deckRepository.findByUserEntityIdOrderBySortOrderAsc(userId).stream()
                .map(DeckEntity::getSortOrder)
                .filter(Objects::nonNull)
                .max(Integer::compare)
                .orElse(0);
    }

    private class SortByName implements Comparator<String> {
        public int compare(String a, String b) {
            return a.compareTo(b);
        }
    }

    @SneakyThrows
    private void checkPermissions(Long id) {

        if (!id.equals(tokenParsingServiceImpl.getUserId())) {
            throw new AuthenticationException("User is not authorized.");
        }
    }

    @SneakyThrows
    private void checkCard(Card card) {

        if (card.getQuantity() < 1) {
            throw new ServletException("Quantity must be greater than 0.");
        }
        if (card.getPurchasePrice() <= 0) {
            throw new ServletException("Purchase Price must be greater than 0.");
        }
    }

    // Fires at 4 AM every day
    private String toTitleCase(String name) {
        if (name == null || name.isEmpty()) {
            return name;
        }
        String[] words = name.split(" ");
        StringBuilder result = new StringBuilder();
        for (String word : words) {
            if (!word.isEmpty()) {
                if (result.length() > 0) {
                    result.append(" ");
                }
                result.append(Character.toUpperCase(word.charAt(0)));
                result.append(word.substring(1).toLowerCase());
            }
        }
        return result.toString();
    }

    @Scheduled(cron="0 0 4 * * *", zone=TIME_ZONE)
    @Override
    public void refreshAllDecks() {

        List<DeckEntity> deckEntities = deckRepository.findAll();
        long start = System.currentTimeMillis();

        // Named, counted and timed: this walks every deck in the database against a rate limited
        // API, and "Scheduled task running." said neither which task nor how it went
        log.info("Nightly deck refresh starting for {} decks", deckEntities.size());

        updateMarketPrices(deckEntities);

        log.info("Nightly deck refresh finished for {} decks in {} ms",
                deckEntities.size(), System.currentTimeMillis() - start);
    }

    /** Money in a log line, without the trailing noise a raw double carries. */
    private static String money(double value) {
        return String.format("%.2f", value);
    }
}
