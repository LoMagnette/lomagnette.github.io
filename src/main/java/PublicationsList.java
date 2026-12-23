import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Named;

import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Groups data/publications.yml by year, newest first, for content/publications.html.
 */
@ApplicationScoped
@Named("publicationsList")
public class PublicationsList {

    private static final DateTimeFormatter DISPLAY = DateTimeFormatter.ofPattern("MMM yyyy", Locale.ENGLISH);

    @Inject
    Publications publications;

    public record Type(String key, String label, String icon) {}

    public record ResolvedPublication(String title, Type type, String outlet, String date, String url,
                                      String language, String description, String related) {}

    public record ResolvedYear(String year, List<ResolvedPublication> publications) {}

    /** Types in the order of the filter buttons. Unknown types in the YAML fall back to "article". */
    public static final List<Type> TYPES = List.of(
            new Type("article", "Article", "fa-solid fa-file-lines"),
            new Type("magazine", "Magazine", "fa-solid fa-book-open"),
            new Type("podcast", "Podcast", "fa-solid fa-podcast"));

    public List<Type> getTypes() {
        // Only offer filters for the types actually present.
        Set<String> present = new HashSet<>();
        for (Publications.Publication p : list()) {
            present.add(type(p.type()).key());
        }
        return TYPES.stream().filter(t -> present.contains(t.key())).toList();
    }

    public List<ResolvedYear> getList() {
        List<Publications.Publication> sorted = new ArrayList<>(list());
        // ISO dates sort lexically; "2026-04" sorts before "2026-04-12", which is fine.
        sorted.sort(Comparator.comparing((Publications.Publication p) -> p.date() == null ? "" : p.date()).reversed());

        Map<String, List<ResolvedPublication>> byYear = new LinkedHashMap<>();
        for (Publications.Publication p : sorted) {
            String year = p.date() != null && p.date().length() >= 4 ? p.date().substring(0, 4) : "Undated";
            byYear.computeIfAbsent(year, y -> new ArrayList<>()).add(new ResolvedPublication(
                    p.title(), type(p.type()), p.outlet(), displayDate(p.date()), p.url(),
                    p.language(), p.description(), p.related()));
        }

        List<ResolvedYear> result = new ArrayList<>();
        byYear.forEach((year, pubs) -> result.add(new ResolvedYear(year, pubs)));
        return result;
    }

    private List<Publications.Publication> list() {
        return publications.list() == null ? List.of() : publications.list();
    }

    private static Type type(String key) {
        return TYPES.stream().filter(t -> t.key().equalsIgnoreCase(key)).findFirst().orElse(TYPES.get(0));
    }

    private static String displayDate(String date) {
        if (date == null || date.length() < 7) {
            return date;
        }
        try {
            return YearMonth.parse(date.substring(0, 7)).format(DISPLAY);
        } catch (RuntimeException e) {
            return date;
        }
    }
}
