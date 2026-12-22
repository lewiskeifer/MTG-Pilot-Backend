package keifer.service;

import org.junit.Before;
import org.junit.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** Reading TCGCSV's files, and leaving it alone when it is down. */
public class TcgCsvClientTest {

    private static final String URL = "https://tcgcsv.com/tcgplayer/1";

    private MockRestServiceServer server;
    private TcgCsvClient client;

    @Before
    public void setUp() {
        RestTemplate restTemplate = new RestTemplate();
        server = MockRestServiceServer.createServer(restTemplate);
        client = new TcgCsvClient(restTemplate);
    }

    @Test
    public void readsProductsAndTellsCardsFromSealed() {

        server.expect(requestTo(URL + "/27/products")).andRespond(withSuccess("{\"success\":true,\"results\":["
                + "{\"productId\":1,\"name\":\"Arcbound Ravager\",\"extendedData\":[{\"name\":\"Rarity\",\"value\":\"R\"}]},"
                + "{\"productId\":2,\"name\":\"Darksteel Booster Box\",\"extendedData\":[{\"name\":\"UPC\"}]}]}",
                MediaType.APPLICATION_JSON));

        assertThat(client.products(27)).extracting(TcgCsvClient.Product::isCard).containsExactly(true, false);
    }

    @Test
    public void triesAgainAfterABlip() {

        server.expect(requestTo(URL + "/27/prices")).andRespond(withServerError());
        server.expect(requestTo(URL + "/27/prices")).andRespond(withSuccess(
                "{\"results\":[{\"productId\":1,\"marketPrice\":4.5,\"subTypeName\":\"Foil\"}]}", MediaType.APPLICATION_JSON));

        assertThat(client.prices(27)).containsExactly(new TcgCsvClient.Price(1L, 4.5, "Foil"));
    }

    @Test
    public void readsTheFilesLabelledTextJson() {

        server.expect(requestTo(URL + "/19/products")).andRespond(withSuccess(
                "{\"results\":[{\"productId\":81796,\"name\":\"Multiverse Gift Box\"}]}", MediaType.valueOf("text/json")));

        assertThat(client.products(19)).extracting(TcgCsvClient.Product::getProductId).containsExactly(81796L);
    }

    @Test
    public void takesAMissingSetAsEmpty() {

        server.expect(requestTo(URL + "/27/prices")).andRespond(withStatus(HttpStatus.NOT_FOUND));

        assertThat(client.prices(27)).isEmpty();
    }

    @Test
    public void stopsAskingOnceItIsPlainlyDown() {

        // Three failures of two attempts each, and nothing sent for the fourth
        server.expect(ExpectedCount.times(6), requestTo(URL + "/27/prices")).andRespond(withServerError());

        for (int i = 0; i < 4; ++i) {
            assertThatThrownBy(() -> client.prices(27)).isInstanceOf(TcgServiceException.class);
        }

        server.verify();
    }

}
