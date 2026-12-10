package com.example.javaimpl;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Currency;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Self-contained Java implementation of PetrolPriceRepository backed by ExecutorService + CompletableFuture:
 * - Zero main-thread blocking
 * - Strict 8-second connect and read timeouts on HttpURLConnection
 * - 24-hour SharedPreferences cache + strict 48-hour staleness expiry cutoff
 * - Returns null on timeout, error, or >48h age so UI elements set View.GONE
 */
public final class PetrolPriceRepository {

    public static final int TIMEOUT_MS = 8_000;
    public static final long CACHE_TTL_MS = 24L * 60L * 60L * 1000L;
    public static final long MAX_STALE_MS = 48L * 60L * 60L * 1000L;

    private static final String PREFS_NAME = "petrol_price_cache_prefs";
    private static final String OILPRICES_PK_URL = "https://oilprices.pk/api/latest";
    private static final String KASHIF_PK_URL = "https://fuel.kashifkhan.dev/api/latest";
    private static final String OPEN_ER_API_URL = "https://open.er-api.com/v6/latest/USD";

    public static final class FuelPriceResult {
        @NonNull public final String countryCode;
        @NonNull public final String cityName;
        @NonNull public final String currencyCode;
        @NonNull public final String currencySymbol;
        public final double petrolPricePerLiter;
        @Nullable public final Double dieselPricePerLiter;
        @NonNull public final String effectiveDate;
        @NonNull public final String source;
        public final long fetchedAtMillis;

        public FuelPriceResult(
                @NonNull String countryCode,
                @NonNull String cityName,
                @NonNull String currencyCode,
                @NonNull String currencySymbol,
                double petrolPricePerLiter,
                @Nullable Double dieselPricePerLiter,
                @NonNull String effectiveDate,
                @NonNull String source,
                long fetchedAtMillis
        ) {
            this.countryCode = countryCode;
            this.cityName = cityName;
            this.currencyCode = currencyCode;
            this.currencySymbol = currencySymbol;
            this.petrolPricePerLiter = petrolPricePerLiter;
            this.dieselPricePerLiter = dieselPricePerLiter;
            this.effectiveDate = effectiveDate;
            this.source = source;
            this.fetchedAtMillis = fetchedAtMillis;
        }

        public boolean isExpired(long nowMillis) {
            return fetchedAtMillis <= 0L || (nowMillis - fetchedAtMillis) > MAX_STALE_MS;
        }

        public boolean isCacheWarm(long nowMillis) {
            return fetchedAtMillis > 0L && (nowMillis - fetchedAtMillis) <= CACHE_TTL_MS;
        }

        @NonNull
        public String formatPetrolPill() {
            int decimals = ("JPY".equals(currencyCode) || "KRW".equals(currencyCode)) ? 0 : 2;
            String val = String.format(Locale.US, "%." + decimals + "f", petrolPricePerLiter);
            String sep = ("$".equals(currencySymbol) || "£".equals(currencySymbol)
                    || "€".equals(currencySymbol) || "¥".equals(currencySymbol)) ? "" : " ";
            return "Petrol: " + currencySymbol + sep + val + "/L";
        }
    }

    public interface FuelPriceCallback {
        void onFuelPriceLoaded(@Nullable FuelPriceResult result);
    }

    private final Context appContext;
    private final ExecutorService executor;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    public PetrolPriceRepository(@NonNull Context context) {
        this(context, Executors.newCachedThreadPool());
    }

    public PetrolPriceRepository(@NonNull Context context, @NonNull ExecutorService executor) {
        this.appContext = context.getApplicationContext();
        this.executor = executor;
    }

    public void getFuelPriceForLocation(
            @Nullable String countryCode,
            @Nullable String cityName,
            @NonNull FuelPriceCallback callback
    ) {
        getFuelPriceForLocationAsync(countryCode, cityName, false)
                .whenComplete((result, err) -> mainHandler.post(() -> {
                    try {
                        callback.onFuelPriceLoaded(err == null ? result : null);
                    } catch (Throwable ignored) {
                    }
                }));
    }

    @NonNull
    public CompletableFuture<FuelPriceResult> getFuelPriceForLocationAsync(
            @Nullable String countryCode,
            @Nullable String cityName,
            boolean forceRefresh
    ) {
        return CompletableFuture.supplyAsync(() -> {
            final long now = System.currentTimeMillis();
            final String resolvedIso = resolveCountryCode(countryCode, cityName);
            final String safeCity = cityName != null ? cityName.trim() : "";

            final FuelPriceResult cached = readCachedQuote(resolvedIso, safeCity);
            if (cached != null && cached.isExpired(now)) {
                clearCachedQuote(resolvedIso);
            } else if (!forceRefresh && cached != null && cached.isCacheWarm(now)) {
                return cached;
            }

            FuelPriceResult fresh = null;
            try {
                if ("PK".equals(resolvedIso)) {
                    fresh = fetchPakistanFuelQuote(safeCity, now);
                } else {
                    fresh = fetchInternationalFuelQuote(resolvedIso, safeCity, now);
                }
            } catch (Throwable ignored) {
            }

            if (fresh != null) {
                saveCachedQuote(fresh);
                return fresh;
            }
            if (cached != null && !cached.isExpired(now)) {
                return cached;
            }
            return null;
        }, executor);
    }

    @Nullable
    private FuelPriceResult fetchPakistanFuelQuote(@NonNull String cityName, long nowMillis) {
        String body = httpGetWithTimeout(OILPRICES_PK_URL);
        if (body != null) {
            FuelPriceResult res = parsePakistanJson(body, cityName, "oilprices.pk", nowMillis);
            if (res != null) return res;
        }
        String fallback = httpGetWithTimeout(KASHIF_PK_URL);
        if (fallback != null) {
            return parsePakistanJson(fallback, cityName, "fuel.kashifkhan.dev", nowMillis);
        }
        return null;
    }

    @Nullable
    private FuelPriceResult fetchInternationalFuelQuote(
            @NonNull String isoCode,
            @NonNull String cityName,
            long nowMillis
    ) {
        String slug = resolveCountrySlug(isoCode);
        String currencyCode = resolveCurrencyCode(isoCode);
        String currencySymbol = resolveCurrencySymbol(currencyCode);
        if (slug == null || currencyCode == null) return null;

        String html = httpGetWithTimeout("https://www.globalpetrolprices.com/" + slug + "/gasoline_prices/");
        if (html == null) return null;

        String plain = html.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ");
        Pattern pattern = Pattern.compile(
                "average value for[^.]{1,60}is\\s+([0-9]+(?:\\.[0-9]+)?)\\s*\\(([^)]+)\\)",
                Pattern.CASE_INSENSITIVE
        );
        Matcher matcher = pattern.matcher(plain);
        if (!matcher.find()) return null;

        double rawVal;
        try {
            rawVal = Double.parseDouble(matcher.group(1));
        } catch (Exception e) {
            return null;
        }
        if (rawVal <= 0.0 || rawVal > 50000.0) return null;

        String unitLabel = matcher.group(2) != null ? matcher.group(2) : "";
        double localPrice = rawVal;
        if (unitLabel.toLowerCase(Locale.US).contains("u.s. dollar")
                || unitLabel.toLowerCase(Locale.US).contains("usd")) {
            if (!"USD".equals(currencyCode)) {
                Map<String, Double> fx = fetchUsdRates();
                Double rate = fx.get(currencyCode);
                if (rate == null || rate <= 0.0) return null;
                localPrice = rawVal * rate;
            }
        }

        Matcher dateMatcher = Pattern.compile("(\\d{2}-[A-Za-z]{3}-\\d{4})").matcher(plain);
        String effectiveDate = dateMatcher.find()
                ? dateMatcher.group(1)
                : new SimpleDateFormat("d MMM yyyy", Locale.US).format(new Date(nowMillis));

        return new FuelPriceResult(
                isoCode,
                cityName.isEmpty() ? isoCode : cityName,
                currencyCode,
                currencySymbol,
                localPrice,
                null,
                effectiveDate,
                "globalpetrolprices.com",
                nowMillis
        );
    }

    @NonNull
    private Map<String, Double> fetchUsdRates() {
        Map<String, Double> map = new HashMap<>();
        String body = httpGetWithTimeout(OPEN_ER_API_URL);
        if (body == null) return map;
        try {
            JSONObject obj = new JSONObject(body);
            JSONObject rates = obj.optJSONObject("rates");
            if (rates != null) {
                Iterator<String> keys = rates.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    double val = rates.optDouble(key, Double.NaN);
                    if (!Double.isNaN(val) && val > 0.0) {
                        map.put(key, val);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return map;
    }

    @Nullable
    private String httpGetWithTimeout(@NonNull String urlString) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlString);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setRequestProperty("Accept", "application/json,text/html;q=0.9,*/*;q=0.8");
            conn.setRequestProperty("User-Agent", "MyWeatherAndroid/1.0");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;

            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    @Nullable
    private FuelPriceResult parsePakistanJson(
            @NonNull String rawBody,
            @NonNull String cityName,
            @NonNull String source,
            long nowMillis
    ) {
        try {
            String trimmed = rawBody.trim();
            Double petrol = null;
            Double diesel = null;
            String effectiveDate = "";
            if (trimmed.startsWith("[")) {
                JSONArray arr = new JSONArray(trimmed);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject item = arr.optJSONObject(i);
                    if (item == null) continue;
                    String prod = item.optString("product", "").toLowerCase(Locale.US);
                    double price = item.optDouble("pricePkr", item.optDouble("price", Double.NaN));
                    if (effectiveDate.isEmpty()) {
                        effectiveDate = item.optString("effectiveDate", item.optString("date", ""));
                    }
                    if (!Double.isNaN(price) && price > 0.0) {
                        if (prod.contains("petrol") || prod.contains("motor spirit")) petrol = price;
                        else if (prod.contains("diesel") || prod.contains("hsd")) diesel = price;
                    }
                }
            } else if (trimmed.startsWith("{")) {
                JSONObject obj = new JSONObject(trimmed);
                JSONArray arr = obj.optJSONArray("data");
                if (arr != null) return parsePakistanJson(arr.toString(), cityName, source, nowMillis);
                double p = obj.optDouble("petrol", Double.NaN);
                if (!Double.isNaN(p) && p > 0.0) petrol = p;
                double d = obj.optDouble("diesel", Double.NaN);
                if (!Double.isNaN(d) && d > 0.0) diesel = d;
                effectiveDate = obj.optString("effectiveDate", "");
            }
            if (petrol == null) return null;
            if (effectiveDate.isEmpty()) {
                effectiveDate = new SimpleDateFormat("d MMM yyyy", Locale.US).format(new Date(nowMillis));
            }
            return new FuelPriceResult(
                    "PK",
                    cityName.isEmpty() ? "Pakistan" : cityName,
                    "PKR",
                    "Rs.",
                    petrol,
                    diesel,
                    effectiveDate,
                    source,
                    nowMillis
            );
        } catch (Exception e) {
            return null;
        }
    }

    @Nullable
    private FuelPriceResult readCachedQuote(@NonNull String isoCode, @NonNull String cityName) {
        SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String raw = prefs.getString("fuel_quote_" + isoCode, null);
        if (raw == null) return null;
        try {
            JSONObject obj = new JSONObject(raw);
            double price = obj.optDouble("petrolPrice", Double.NaN);
            long fetchedAt = obj.optLong("fetchedAtMillis", 0L);
            if (Double.isNaN(price) || price <= 0.0 || fetchedAt <= 0L) return null;
            Double diesel = obj.has("dieselPrice") && !obj.isNull("dieselPrice")
                    ? obj.optDouble("dieselPrice")
                    : null;
            return new FuelPriceResult(
                    obj.optString("countryCode", isoCode),
                    cityName.isEmpty() ? obj.optString("cityName", isoCode) : cityName,
                    obj.optString("currencyCode", "PKR"),
                    obj.optString("currencySymbol", "Rs."),
                    price,
                    diesel,
                    obj.optString("effectiveDate", ""),
                    obj.optString("source", ""),
                    fetchedAt
            );
        } catch (Exception e) {
            return null;
        }
    }

    private void saveCachedQuote(@NonNull FuelPriceResult quote) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("countryCode", quote.countryCode);
            obj.put("cityName", quote.cityName);
            obj.put("currencyCode", quote.currencyCode);
            obj.put("currencySymbol", quote.currencySymbol);
            obj.put("petrolPrice", quote.petrolPricePerLiter);
            obj.put("dieselPrice", quote.dieselPricePerLiter != null ? quote.dieselPricePerLiter : JSONObject.NULL);
            obj.put("effectiveDate", quote.effectiveDate);
            obj.put("source", quote.source);
            obj.put("fetchedAtMillis", quote.fetchedAtMillis);

            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString("fuel_quote_" + quote.countryCode, obj.toString())
                    .apply();
        } catch (Exception ignored) {
        }
    }

    private void clearCachedQuote(@NonNull String isoCode) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove("fuel_quote_" + isoCode)
                .apply();
    }

    @NonNull
    public static String resolveCountryCode(@Nullable String countryCode, @Nullable String cityName) {
        if (countryCode != null && countryCode.trim().length() == 2) {
            String upper = countryCode.trim().toUpperCase(Locale.US);
            return "UK".equals(upper) ? "GB" : upper;
        }
        String city = cityName != null ? cityName.trim().toLowerCase(Locale.US) : "";
        if (city.contains("dubai") || city.contains("abu dhabi") || city.contains("uae")) return "AE";
        if (city.contains("makkah") || city.contains("riyadh") || city.contains("saudi")) return "SA";
        if (city.contains("london") || city.contains("united kingdom")) return "GB";
        if (city.contains("new york") || city.contains("united states")) return "US";
        return "PK";
    }

    @Nullable
    private static String resolveCountrySlug(@NonNull String isoCode) {
        switch (isoCode) {
            case "AE": return "United-Arab-Emirates";
            case "SA": return "Saudi-Arabia";
            case "GB": return "United-Kingdom";
            case "US": return "USA";
            case "PK": return "Pakistan";
            default:
                String name = new Locale("", isoCode).getDisplayCountry(Locale.US).replace(' ', '-');
                return name.isEmpty() ? null : name;
        }
    }

    @Nullable
    private static String resolveCurrencyCode(@NonNull String isoCode) {
        try {
            Currency currency = Currency.getInstance(new Locale("", isoCode));
            return currency != null ? currency.getCurrencyCode() : null;
        } catch (Exception e) {
            return null;
        }
    }

    @NonNull
    private static String resolveCurrencySymbol(@Nullable String currencyCode) {
        if ("PKR".equals(currencyCode)) return "Rs.";
        if ("USD".equals(currencyCode)) return "$";
        if ("GBP".equals(currencyCode)) return "£";
        if ("EUR".equals(currencyCode)) return "€";
        if ("INR".equals(currencyCode)) return "₹";
        if ("JPY".equals(currencyCode)) return "¥";
        return currencyCode != null ? currencyCode : "";
    }
}
