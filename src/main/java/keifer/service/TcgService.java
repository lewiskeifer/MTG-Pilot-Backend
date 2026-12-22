package keifer.service;

import keifer.api.model.Card;
import keifer.persistence.model.CardEntity;

import java.util.List;
import java.util.Map;

public interface TcgService {

    /** Finds a card by name, set and finish: its "productConditionId", "image" and official "name". */
    Map<String, String> fetchProductConditionIdAndUrl(Card card);

    List<String> fetchVersions(String cardName);

    Map<String, String> fetchProductIdAndUrl(String name);

    /** Zero where there is no price to be had, which includes every card that is not near mint. */
    double fetchMarketPrice(CardEntity card);

    /** @param description names the product for the log, since a bare id says nothing about which it is. */
    double fetchMarketPriceByProductId(String productId, String description);

    void syncVersions();

}
