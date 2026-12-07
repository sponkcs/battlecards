package dev.sneakycards;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns any skin image link into a Minecraft skin with the MineSkin API (https://mineskin.org), so cards can use
 * skins that no player account is wearing. The result is a textures.minecraft.net link, which is what cards store.
 *
 *  - an image link (Imgur, Discord, NameMC download, ...): POST /v2/generate with the link
 *  - a mineskin.org skin page link: GET /v2/skins/{uuid}
 * Needs an API key from https://account.mineskin.org/keys in config.yml (mineskin-api-key).
 * Requests run off the main thread; the callback runs back on the main thread.
 */
final class MineSkin {
    private static final String API = "https://api.mineskin.org";
    private static final Pattern SKIN_PAGE = Pattern.compile("^https?://(?:www\\.)?mineskin\\.org/(?:skins/)?([0-9a-fA-F-]{32,36})/?(?:\\?.*)?$");

    /** A finished skin: the textures.minecraft.net link plus MineSkin's signed texture data. */
    record Result(String url, String value, String signature) { }

    private final SneakyCardsPlugin plugin;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NORMAL).build();

    MineSkin(SneakyCardsPlugin plugin) { this.plugin = plugin; }

    String apiKey() { return plugin.getConfig().getString("mineskin-api-key", "").trim(); }
    boolean configured() { return !apiKey().isEmpty(); }

    static boolean isMineSkinPage(String s) { return SKIN_PAGE.matcher(s).matches(); }

    /**
     * Gets a skin from a mineskin.org page link or generates one from an image link.
     * Exactly one of onDone / onError runs, on the main thread.
     */
    void fetch(String link, boolean slim, String name, Consumer<Result> onDone, Consumer<String> onError) {
        CompletableFuture.supplyAsync(() -> {
            try {
                Matcher m = SKIN_PAGE.matcher(link);
                HttpResponse<String> r;
                if (m.matches()) {
                    r = http.send(base(API + "/v2/skins/" + m.group(1).replace("-", "")).GET().build(), HttpResponse.BodyHandlers.ofString());
                } else {
                    JsonObject body = new JsonObject();
                    body.addProperty("url", link);
                    body.addProperty("variant", slim ? "slim" : "classic");
                    body.addProperty("visibility", "unlisted");
                    if (name != null && !name.isBlank()) body.addProperty("name", name.length() > 20 ? name.substring(0, 20) : name);
                    r = http.send(base(API + "/v2/generate").header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(body.toString())).timeout(Duration.ofSeconds(60)).build(), HttpResponse.BodyHandlers.ofString());
                }
                return parse(r);
            } catch (Exception e) {
                return new Failure("Couldn't reach MineSkin: " + e.getClass().getSimpleName() + (e.getMessage() == null ? "" : " " + e.getMessage()));
            }
        }).thenAccept(out -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (out instanceof Result res) onDone.accept(res);
            else onError.accept(((Failure) out).message());
        }));
    }

    private record Failure(String message) { }

    private HttpRequest.Builder base(String url) {
        String version = plugin.getPluginMeta().getVersion();
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30))
                .header("User-Agent", "SneakyCards/" + version)
                .header("Accept", "application/json");
        if (configured()) b.header("Authorization", "Bearer " + apiKey());
        return b;
    }

    private static Object parse(HttpResponse<String> r) {
        JsonObject j;
        try { j = JsonParser.parseString(r.body()).getAsJsonObject(); }
        catch (Exception e) { return new Failure("MineSkin sent an unexpected reply (HTTP " + r.statusCode() + ")."); }
        if (r.statusCode() == 429) return new Failure("MineSkin is rate-limiting this server. Wait a minute and try again.");
        if (r.statusCode() == 401 || r.statusCode() == 403) return new Failure("MineSkin refused the API key. Check mineskin-api-key in config.yml.");
        try {
            JsonObject skin = j.getAsJsonObject("skin");
            JsonObject tex = skin.getAsJsonObject("texture");
            JsonObject data = tex.getAsJsonObject("data");
            String url = tex.getAsJsonObject("url").get("skin").getAsString();
            return new Result(url, data.get("value").getAsString(), data.has("signature") ? data.get("signature").getAsString() : "");
        } catch (Exception e) {
            return new Failure("MineSkin couldn't make a skin from that link: " + firstError(j) + " (HTTP " + r.statusCode() + ")");
        }
    }

    private static String firstError(JsonObject j) {
        try {
            if (j.has("errors") && j.getAsJsonArray("errors").size() > 0) return j.getAsJsonArray("errors").get(0).getAsJsonObject().get("message").getAsString();
            if (j.has("error")) return j.get("error").getAsString();
        } catch (Exception ignored) { }
        return "no details";
    }
}
