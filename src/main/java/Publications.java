import io.quarkiverse.roq.data.runtime.annotations.DataMapping;

import java.util.List;

@DataMapping(value = "publications", parentArray = true)
public record Publications(List<Publication> list) {

    /**
     * A piece published outside this blog.
     *
     * @param type article, magazine or podcast
     * @param date YYYY-MM-DD or YYYY-MM
     */
    public record Publication(String title, String type, String outlet, String date, String url,
                              String language, String description, String related) {}
}
