package cn.sunline.tss.compare.result;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.Locale;
import java.util.regex.Pattern;

/** One publication window for all difference storage, in the service's time zone. */
public final class DifferenceRetention {
    public static final int DAYS=7;
    private static final Pattern TIMESTAMP=Pattern.compile("[0-9]{14}");
    private static final DateTimeFormatter TIME=DateTimeFormatter.ofPattern("uuuuMMddHHmmss",Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT);
    private DifferenceRetention() {}

    public static String cutoff(Clock clock) {
        return LocalDate.now(clock).minusDays(DAYS-1L).atStartOfDay().format(TIME);
    }

    public static boolean expired(String publishedAt,String cutoff) {
        return publishedAt!=null && publishedAt.compareTo(cutoff)<0;
    }

    public static boolean validTimestamp(String value) {
        if(value==null || !TIMESTAMP.matcher(value).matches())return false;
        try {return LocalDateTime.parse(value,TIME).getYear()>0;}
        catch(DateTimeParseException error){return false;}
    }
}
