package keifer.service;

import keifer.service.model.CardCondition;

import java.text.Normalizer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Telling TCGplayer's products apart: by the id in an image's address, and by name. */
final class CardProducts {

    private static final String IMAGE_URL = "https://tcgplayer-cdn.tcgplayer.com/product/%d_200w.jpg";

    // Matches the older addresses too, which sit on another host: .../31705_200w.jpg
    private static final Pattern PRODUCT_ID = Pattern.compile("/(\\d+)_\\d+w\\.");
    private static final Pattern VARIANT = Pattern.compile("(\\s*\\([^)]*\\))+\\s*$");

    static final int NO_MATCH = -1;

    private CardProducts() { }

    /** The product an image is of, which is where a card keeps its product id; null if unreadable. */
    static Long productIdOf(String imageUrl) {
        Matcher matcher = PRODUCT_ID.matcher(imageUrl == null ? "" : imageUrl);
        return matcher.find() ? Long.valueOf(matcher.group(1)) : null;
    }

    static String imageUrl(long productId) {
        return String.format(IMAGE_URL, productId);
    }

    /**
     * Stands in for TCGplayer's product-condition id, which is no longer published anywhere we can
     * read. Price history is filed under it, so it has to be the same for every copy of a printing
     * in one finish and condition. Cards that already hold one of TCGplayer's keep it.
     */
    static String conditionId(long productId, CardCondition condition, boolean foil) {
        return productId + ":" + condition.name() + (foil ? ":FOIL" : "");
    }

    /**
     * How well a product answers to a name, lower being better: its whole name, then its name less
     * the variant in brackets, then the front face alone.
     */
    static int matchRank(String wanted, String productName) {

        String name = flatten(wanted);

        if (name.isEmpty() || productName == null) {
            return NO_MATCH;
        }

        if (name.equals(flatten(productName))) {
            return 0;
        }

        String base = VARIANT.matcher(productName).replaceFirst("");

        if (name.equals(flatten(base))) {
            return 1;
        }

        int faces = base.indexOf("//");

        return faces > 0 && name.equals(flatten(base.substring(0, faces))) ? 2 : NO_MATCH;
    }

    /**
     * Down to letters and digits, so a missing comma, apostrophe, accent or bracket cannot keep a
     * card from being found.
     */
    static String flatten(String text) {
        return text == null ? "" : Normalizer.normalize(text.replace("&", " and "), Normalizer.Form.NFKD)
                .replaceAll("[^\\p{Alnum}]", "")
                .toLowerCase();
    }

}
