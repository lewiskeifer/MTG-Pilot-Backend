package keifer.service;

import keifer.api.model.Card;
import keifer.persistence.VersionRepository;
import keifer.persistence.model.CardEntity;
import keifer.persistence.model.VersionEntity;
import keifer.service.model.CardCondition;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;
import org.springframework.http.HttpStatus;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Pricing by product id, and finding cards and sealed products by name.
 */
@RunWith(MockitoJUnitRunner.Silent.class)
public class TcgServiceImplTest {

    private static final int SET = 77;

    @Mock private TcgCsvClient client;
    @Mock private VersionRepository versionRepository;

    private TcgServiceImpl service;

    @Before
    public void setUp() {
        service = new TcgServiceImpl(client, versionRepository);
        when(client.groups()).thenReturn(Collections.singletonList(new TcgCsvClient.Group(SET, "New Name", "SET")));
    }

    // ---- Prices ----

    @Test
    public void pricesACardByItsProductIdWhateverItIsCalled() {

        prices(price(1, 4.0, "Normal"), price(1, 9.0, "Foil"));

        assertThat(service.fetchMarketPrice(held(1, CardCondition.NEAR_MINT, false))).isEqualTo(4.0);
        assertThat(service.fetchMarketPrice(held(1, CardCondition.NEAR_MINT, true))).isEqualTo(9.0);
        verify(client, times(1)).prices(SET);
    }

    @Test
    public void readsTheProductIdFromTheOlderImageAddresses() {

        prices(price(31705, 4.0, "Normal"));
        CardEntity card = held(1, CardCondition.NEAR_MINT, false);
        card.setUrl("https://6d4be.ssl.cf1.rackcdn.com/31705_200w.jpg");

        assertThat(service.fetchMarketPrice(card)).isEqualTo(4.0);
    }

    @Test
    public void neverGivesAPlayedCardTheNearMintPrice() {

        prices(price(1, 4.0, "Normal"));

        assertThat(service.fetchMarketPrice(held(1, CardCondition.LIGHT_PLAY, false))).isEqualTo(0.0);
    }

    @Test
    public void leavesACardUnpricedRatherThanUseTheOtherFinish() {

        prices(price(1, 4.0, "Normal"), price(2, null, "Foil"));

        assertThat(service.fetchMarketPrice(held(1, CardCondition.NEAR_MINT, true))).isEqualTo(0.0);
        assertThat(service.fetchMarketPrice(held(2, CardCondition.NEAR_MINT, true))).isEqualTo(0.0);
    }

    @Test
    public void asksOnceForASetThatFails() {

        when(client.prices(SET)).thenThrow(new TcgServiceException(HttpStatus.BAD_GATEWAY, "down"));

        for (int i = 0; i < 3; ++i) {
            assertThatThrownBy(() -> service.fetchMarketPrice(held(1, CardCondition.NEAR_MINT, false)))
                    .isInstanceOf(TcgServiceException.class);
        }

        verify(client, times(1)).prices(SET);
    }

    @Test
    public void pricesSealedFromWhicheverSetHoldsTheProduct() {

        products(sealed(5, "Set - Booster Box"));
        prices(price(5, 120.0, "Normal"));

        assertThat(service.fetchMarketPriceByProductId("5", "box")).isEqualTo(120.0);
        assertThat(service.fetchMarketPriceByProductId("6", "unknown")).isEqualTo(0.0);
        verify(client, times(1)).products(SET);
    }

    // ---- Lookups ----

    @Test
    public void findsACardWithoutItsPunctuation() {

        products(card(1, "Omnath, Locus of Mana"), card(2, "Mox Opal (Borderless)"),
                card(3, "Don & Leo, Problem Solvers"), card(4, "Grind // Dust"), card(5, "D\u00e9j\u00e0 Vu"));
        prices(price(1, 1.0, "Normal"), price(2, 1.0, "Normal"), price(3, 1.0, "Normal"), price(4, 1.0, "Normal"), price(5, 1.0, "Normal"));

        assertThat(find("omnath locus of mana", false).get("name")).isEqualTo("Omnath, Locus of Mana");
        assertThat(find("mox opal borderless", false).get("name")).isEqualTo("Mox Opal (Borderless)");
        assertThat(find("Don And Leo, Problem Solvers", false).get("name")).isEqualTo("Don & Leo, Problem Solvers");
        assertThat(find("grind", false).get("name")).isEqualTo("Grind // Dust");
        assertThat(find("deja vu", false).get("name")).isEqualTo("D\u00e9j\u00e0 Vu");
    }

    @Test
    public void prefersThePlainPrintingOverItsVariants() {

        products(card(2, "Doom Blade (Foil Etched)"), card(1, "Doom Blade"));
        prices(price(1, 1.0, "Normal"), price(1, 2.0, "Foil"), price(2, 3.0, "Foil"));

        Map<String, String> found = find("doom blade", true);

        assertThat(found.get("image")).isEqualTo("https://tcgplayer-cdn.tcgplayer.com/product/1_200w.jpg");
        assertThat(found.get("productConditionId")).isEqualTo("1:NEAR_MINT:FOIL");
        assertThat(find("doom blade foil etched", true).get("name")).isEqualTo("Doom Blade (Foil Etched)");
    }

    @Test
    public void refusesACardTheSetDoesNotHold() {

        products(card(1, "Omnath, Locus of Mana"), sealed(2, "Omnath"));

        assertThatThrownBy(() -> find("Omnath", false)).isInstanceOf(TcgServiceException.class)
                .hasMessageContaining("Failed to find card");
    }

    // The card screen selects another set altogether if the name on the card is not offered
    @Test
    public void listsEveryNameASetHasGoneBy() {

        products(card(1, "Doom Blade"));
        when(versionRepository.findAllByGroupId(SET)).thenReturn(Arrays.asList(
                VersionEntity.builder().name("Old Name").build(), VersionEntity.builder().name("New Name").build()));
        service.loadCatalogue();

        assertThat(service.fetchVersions("doom blade")).containsExactly("New Name", "Old Name");
        assertThatThrownBy(() -> service.fetchVersions("Nothing")).isInstanceOf(TcgServiceException.class);
    }

    @Test
    public void saysSoWhileTheCatalogueIsStillLoading() {

        when(client.groups()).thenThrow(new TcgServiceException(HttpStatus.BAD_GATEWAY, "down"));

        assertThatThrownBy(() -> service.fetchVersions("Doom Blade")).isInstanceOfSatisfying(
                TcgServiceException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }

    @Test
    public void findsSealedByExactNameThenByTheClosestHoldingEveryWord() {

        products(sealed(1, "Bloomburrow - Play Booster Display Case"), sealed(2, "Bloomburrow - Play Booster Display"),
                sealed(3, "Bloomburrow - Play Booster Pack"), card(4, "Bloomburrow"));
        service.loadCatalogue();

        assertThat(service.fetchProductIdAndUrl("Bloomburrow - Play Booster Display").get("productId")).isEqualTo("2");
        assertThat(service.fetchProductIdAndUrl("bloomburrow display").get("productId")).isEqualTo("2");
        assertThat(service.fetchProductIdAndUrl("Bloomburrow").get("productId")).isEqualTo("3");
        assertThatThrownBy(() -> service.fetchProductIdAndUrl("Bloomburrow Bundle")).isInstanceOf(TcgServiceException.class);
    }

    // ---- Sets ----

    @Test
    public void syncAddsOnlySetsNotAlreadyListed() {

        when(client.groups()).thenReturn(Arrays.asList(
                new TcgCsvClient.Group(1, "Held", "H"), new TcgCsvClient.Group(2, "New", null)));
        when(versionRepository.findTopByName("Held")).thenReturn(new VersionEntity());

        service.syncVersions();

        verify(versionRepository).save(VersionEntity.builder().groupId(2).name("New").abbreviation("").build());
        verify(versionRepository, times(1)).save(any());
        verify(client, never()).products(anyInt());
    }

    // ---- Helpers ----

    private Map<String, String> find(String name, boolean foil) {
        return service.fetchProductConditionIdAndUrl(Card.builder().name(name).set("New Name").groupId(SET)
                .cardCondition("Near Mint").isFoil(foil).build());
    }

    private void products(TcgCsvClient.Product... products) {
        when(client.products(SET)).thenReturn(Arrays.asList(products));
    }

    private void prices(TcgCsvClient.Price... prices) {
        when(client.prices(SET)).thenReturn(Arrays.asList(prices));
    }

    private static TcgCsvClient.Price price(long productId, Double price, String finish) {
        return new TcgCsvClient.Price(productId, price, finish);
    }

    private static TcgCsvClient.Product card(long productId, String name) {
        List<TcgCsvClient.ExtendedData> data = Collections.singletonList(new TcgCsvClient.ExtendedData("Rarity"));
        return new TcgCsvClient.Product(productId, name, data);
    }

    private static TcgCsvClient.Product sealed(long productId, String name) {
        return new TcgCsvClient.Product(productId, name, Collections.emptyList());
    }

    private static CardEntity held(long productId, CardCondition condition, boolean foil) {
        return CardEntity.builder().name("misspelt").version("Old Name").groupId(SET).cardCondition(condition)
                .isFoil(foil).url(CardProducts.imageUrl(productId)).build();
    }

}
