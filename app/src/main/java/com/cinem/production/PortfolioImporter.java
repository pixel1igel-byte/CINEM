package com.cinem.production;

import android.content.Context;
import android.net.Uri;
import android.text.Html;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class PortfolioImporter {
    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 12000;
    private static final int MAX_HTML_BYTES = 2 * 1024 * 1024;

    private PortfolioImporter() {}

    public static JSONObject importProfile(String inputUrl) {
        try {
            URL url = validatePublicUrl(inputUrl);
            String host = url.getHost().toLowerCase(Locale.ROOT);
            String platform = platformFor(host);

            // These platforms prohibit, or tightly limit, automated profile scraping.
            // We save the supplied URL and explain the permitted import route instead.
            if ("upwork".equals(platform)) {
                return restricted(platform, inputUrl,
                    "Upwork запрещает неразрешённый автоматический сбор профилей и портфолио. Нужен одобренный API-доступ; обычный HTML-импорт отключён.");
            }
            if ("fiverr".equals(platform)) {
                return restricted(platform, inputUrl,
                    "Для Fiverr нужен доступ к официальному Public API: зарегистрированное приложение, OAuth 2.0 и разрешённые scopes. CINEM не делает HTML-скрейпинг этой площадки; сейчас можно сохранить ссылку и добавить экспортированные данные.");
            }
            if ("freelancer".equals(platform)) {
                return restricted(platform, inputUrl,
                    "Freelancer.com запрещает автоматизированный сбор без письменного разрешения. Ссылка сохранена, автоматический запрос не выполнялся.");
            }
            if ("dribbble".equals(platform)) {
                return restricted(platform, inputUrl,
                    "Dribbble разрешает использовать данные только через API; для профилей и портфолио требуется подходящее разрешение участника/OAuth. HTML-скрейпинг отключён.");
            }
            if ("linkedin".equals(platform)) {
                return restricted(platform, inputUrl,
                    "LinkedIn запрещает автоматический сбор и копирование профилей. Сохрани ссылку и добавь сведения вручную либо используй разрешённый экспорт.");
            }
            if ("artstation".equals(platform)) return parseArtStationProfile(url);

            Page page = fetchPage(url);
            return parsePage(page, platform);
        } catch (Exception e) {
            JSONObject out = new JSONObject();
            try {
                out.put("ok", false);
                out.put("code", "fetch_error");
                out.put("message", safeMessage(e));
                out.put("media", new JSONArray());
            } catch (Exception ignored) {}
            return out;
        }
    }

    private static JSONObject restricted(String platform, String url, String message) throws Exception {
        JSONObject out = new JSONObject();
        out.put("ok", false);
        out.put("code", "platform_restricted");
        out.put("platform", platform);
        out.put("url", url);
        out.put("message", message);
        out.put("media", new JSONArray());
        return out;
    }

    private static JSONObject parseArtStationProfile(URL profileUrl) throws Exception {
        String username = profileUrl.getHost().toLowerCase(Locale.ROOT).endsWith(".artstation.com") &&
            !profileUrl.getHost().equalsIgnoreCase("www.artstation.com")
            ? profileUrl.getHost().substring(0, profileUrl.getHost().indexOf(".artstation.com"))
            : profileUrl.getPath().replaceAll("^/+", "").split("/")[0];
        if (username.isEmpty() || username.equals("www") || username.equals("artwork") ||
            username.equals("projects") || username.equals("search") || username.equals("users")) {
            throw new Exception("Не удалось определить имя пользователя ArtStation из ссылки.");
        }
        String root = "https://www.artstation.com/users/" + username;
        JSONObject profile;
        try {
            profile = fetchJson(new URL(root + "/quick.json"), profileUrl.toString());
        } catch (Exception apiError) {
            // Respect ArtStation access controls; fall back only to the supplied public HTML page.
            try {
                Page page = fetchPage(profileUrl);
                JSONObject fallback = parsePage(page, "artstation");
                JSONObject meta = extractMeta(page.html);
                String avatar = profileImageFromHtml(page.html, page.url, meta);
                String cover = first(meta, "og:image", "twitter:image");
                fallback.put("profileImage", avatar);
                fallback.put("coverImage", cover);
                JSONArray fallbackMedia = fallback.optJSONArray("media");
                if (fallbackMedia == null) fallbackMedia = new JSONArray();
                Set<String> fallbackSeen = new HashSet<>();
                for (int i = 0; i < fallbackMedia.length(); i++) {
                    JSONObject item = fallbackMedia.optJSONObject(i);
                    if (item != null) fallbackSeen.add(item.optString("url"));
                }
                addMedia(fallbackMedia, fallbackSeen, "image", cover, "", "Обложка профиля", page.url);
                fallback.put("media", fallbackMedia);
                fallback.put("mediaCount", fallbackMedia.length());
                fallback.put("notice", "ArtStation ограничил JSON-запрос. Импортированы только данные и изображения, доступные в HTML страницы; динамические работы могут отсутствовать.");
                return fallback;
            } catch (Exception htmlError) {
                throw new Exception("ArtStation ограничил доступ к данным профиля (JSON: " +
                    safeMessage(apiError) + "; HTML: " + safeMessage(htmlError) +
                    "). Автоматический импорт недоступен. Можно открыть профиль и заполнить карточку вручную или импортировать доступный экспорт.");
            }
        }
        String name = first(profile, "full_name", "name", "username");
        String role = first(profile, "headline", "job_title", "occupation");
        String description = first(profile, "about", "bio", "description", "summary");
        String avatar = first(profile, "large_avatar_url", "avatar_url", "medium_avatar_url", "small_avatar_url");
        String cover = first(profile, "large_cover_url", "cover_url", "cover_image_url", "small_cover_url");
        String website = first(profile, "website_url", "website");
        JSONArray skills = new JSONArray();
        appendValues(skills, profile.opt("skills"));
        appendValues(skills, profile.opt("software"));
        if (role.isEmpty()) role = inferRole(description, name, "", skills);

        JSONArray social = new JSONArray();
        Set<String> seenSocial = new HashSet<>();
        collectArtStationSocial(profile, social, seenSocial);

        JSONArray media = new JSONArray();
        Set<String> used = new HashSet<>();
        if (!cover.isEmpty()) addMedia(media, used, "image", cover, "", "Обложка профиля", profileUrl);
        JSONArray works = new JSONArray();
        String projectsUrl = root + "/projects.json?album_id=all&page=1";
        JSONObject projects = fetchJson(new URL(projectsUrl), profileUrl.toString());
        JSONArray data = projects.optJSONArray("data");
        if (data == null) data = new JSONArray();
        int projectLimit = Math.min(data.length(), 12);
        for (int i = 0; i < projectLimit; i++) {
            JSONObject project = data.optJSONObject(i);
            if (project == null) continue;
            String title = first(project, "title", "name");
            String permalink = first(project, "permalink", "url");
            String projectId = first(project, "hash_id", "id", "slug");
            String projectCover = first(project, "cover_url", "large_image_url", "medium_image_url",
                "small_image_url", "image_url", "cover_image_url");
            JSONObject item = new JSONObject();
            item.put("title", clean(title));
            item.put("description", clean(first(project, "description", "excerpt")));
            item.put("url", permalink);
            if (!projectCover.isEmpty()) item.put("coverImage", resolve(profileUrl.toString(), projectCover));
            works.put(item);
            if (!projectCover.isEmpty()) addMedia(media, used, "image", projectCover, "", title, profileUrl);

            if (!projectId.isEmpty() && media.length() < 28) {
                try {
                    JSONObject detail = fetchJson(new URL("https://www.artstation.com/projects/" + projectId + ".json"),
                        permalink.isEmpty() ? profileUrl.toString() : permalink);
                    JSONArray assets = detail.optJSONArray("assets");
                    if (assets != null) {
                        for (int a = 0; a < assets.length() && media.length() < 30; a++) {
                            JSONObject asset = assets.optJSONObject(a);
                            if (asset == null) continue;
                            String imageUrl = first(asset, "image_url", "url", "content_url");
                            if (!imageUrl.isEmpty()) addMedia(media, used, "image", imageUrl, "",
                                first(asset, "title", "name").isEmpty() ? title : first(asset, "title", "name"), profileUrl);
                        }
                    }
                    JSONObject projectUser = detail.optJSONObject("user");
                    if (avatar.isEmpty() && projectUser != null)
                        avatar = first(projectUser, "large_avatar_url", "medium_avatar_url", "avatar_url");
                } catch (Exception ignored) {
                    // A project may be unavailable or rate-limited; keep its public cover if present.
                }
            }
        }

        JSONObject result = new JSONObject();
        result.put("ok", true);
        result.put("code", "imported");
        result.put("platform", "artstation");
        result.put("url", profileUrl.toString());
        result.put("title", name);
        result.put("name", name);
        result.put("role", role);
        result.put("description", description);
        result.put("website", website);
        result.put("profileImage", avatar);
        result.put("coverImage", cover);
        result.put("skills", skills);
        result.put("socialLinks", social);
        result.put("portfolioItems", works);
        result.put("media", media);
        result.put("mediaCount", media.length());
        result.put("notice", media.length() == 0
            ? "ArtStation не вернул публичные изображения для этого профиля."
            : "Профиль и публичные превью работ получены из данных ArtStation.");
        return result;
    }

    private static JSONObject fetchJson(URL first, String referer) throws Exception {
        URL current = first;
        for (int attempt = 0; attempt < 5; attempt++) {
            validatePublicUrl(current.toString());
            HttpURLConnection connection = (HttpURLConnection) current.openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36");
            connection.setRequestProperty("Accept", "application/json, text/plain, */*");
            connection.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
            connection.setRequestProperty("Referer", referer);
            connection.setRequestProperty("Origin", "https://www.artstation.com");
            int status = connection.getResponseCode();
            if (status >= 300 && status < 400) {
                String location = connection.getHeaderField("Location");
                connection.disconnect();
                if (location == null || attempt == 4) throw new Exception("ArtStation перенаправляет JSON-запрос слишком много раз.");
                current = new URL(current, location);
                continue;
            }
            if (status < 200 || status >= 300) {
                connection.disconnect();
                throw new Exception("ArtStation вернул HTTP " + status + " при получении данных профиля.");
            }
            int length = connection.getContentLength();
            if (length > 4 * 1024 * 1024) {
                connection.disconnect();
                throw new Exception("Ответ ArtStation превышает лимит 4 МБ.");
            }
            try (InputStream input = connection.getInputStream();
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    if (output.size() + read > 4 * 1024 * 1024) throw new Exception("Ответ ArtStation слишком большой.");
                    output.write(buffer, 0, read);
                }
                return new JSONObject(new String(output.toByteArray(), StandardCharsets.UTF_8));
            } finally {
                connection.disconnect();
            }
        }
        throw new Exception("Не удалось получить JSON ArtStation.");
    }

    private static void collectArtStationSocial(Object node, JSONArray out, Set<String> seen) {
        if (node == null || out.length() >= 12) return;
        if (node instanceof JSONObject) {
            JSONObject object = (JSONObject) node;
            java.util.Iterator<String> keys = object.keys();
            while (keys.hasNext() && out.length() < 12) {
                String key = keys.next();
                collectArtStationSocial(object.opt(key), out, seen);
            }
        } else if (node instanceof JSONArray) {
            JSONArray array = (JSONArray) node;
            for (int i = 0; i < array.length() && out.length() < 12; i++)
                collectArtStationSocial(array.opt(i), out, seen);
        } else if (node instanceof String) {
            String raw = ((String) node).trim();
            if (!raw.startsWith("http")) return;
            try {
                URL url = new URL(raw);
                String host = url.getHost().toLowerCase(Locale.ROOT);
                String path = url.getPath().toLowerCase(Locale.ROOT);
                if (isSocialHost(host) && !path.contains("artstationhq") &&
                    !path.contains("/artstation") && seen.add(url.toString())) out.put(url.toString());
            } catch (Exception ignored) {}
        }
    }

    private static Page fetchPage(URL first) throws Exception {
        URL current = first;
        HttpURLConnection connection = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            validatePublicUrl(current.toString());
            connection = (HttpURLConnection) current.openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestProperty("User-Agent", "CINEM-PortfolioImporter/1.0 (on-device; user initiated)");
            connection.setRequestProperty("Accept", "text/html,application/xhtml+xml;q=0.9,*/*;q=0.5");
            connection.setRequestProperty("Accept-Language", "en-US,en;q=0.8,ru;q=0.6");
            connection.setRequestProperty("Cache-Control", "no-cache");
            int status = connection.getResponseCode();
            if (status >= 300 && status < 400) {
                String location = connection.getHeaderField("Location");
                connection.disconnect();
                if (location == null || attempt == 4) throw new Exception("Сайт перенаправляет запрос слишком много раз.");
                current = new URL(current, location);
                continue;
            }
            if (status < 200 || status >= 300) {
                connection.disconnect();
                throw new Exception("Сайт вернул HTTP " + status + ". Возможно, нужна авторизация или доступ ограничен.");
            }
            String type = connection.getContentType();
            if (type != null && !(type.toLowerCase(Locale.ROOT).contains("text/html") ||
                    type.toLowerCase(Locale.ROOT).contains("application/xhtml+xml"))) {
                connection.disconnect();
                throw new Exception("По ссылке находится не HTML-страница профиля.");
            }
            int length = connection.getContentLength();
            if (length > MAX_HTML_BYTES) {
                connection.disconnect();
                throw new Exception("Страница слишком большая для безопасного импорта.");
            }
            try (InputStream input = connection.getInputStream();
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    if (output.size() + read > MAX_HTML_BYTES) throw new Exception("Страница превышает лимит 2 МБ.");
                    output.write(buffer, 0, read);
                }
                return new Page(current, new String(output.toByteArray(), StandardCharsets.UTF_8));
            } finally {
                connection.disconnect();
            }
        }
        throw new Exception("Не удалось открыть страницу.");
    }

    private static JSONObject extractMeta(String html) throws Exception {
        JSONObject meta = new JSONObject();
        Matcher matcher = Pattern.compile("(?is)<meta\\b[^>]*>").matcher(html);
        while (matcher.find()) {
            JSONObject attrs = attributes(matcher.group());
            String key = first(attrs, "property", "name", "itemprop");
            String value = first(attrs, "content");
            if (!key.isEmpty() && !value.isEmpty()) meta.put(key.toLowerCase(Locale.ROOT), clean(value));
        }
        return meta;
    }

    private static JSONObject parsePage(Page page, String platform) throws Exception {
        String html = page.html;
        JSONObject meta = new JSONObject();
        Pattern metaPattern = Pattern.compile("(?is)<meta\\b[^>]*>");
        Matcher metaMatcher = metaPattern.matcher(html);
        while (metaMatcher.find()) {
            JSONObject attrs = attributes(metaMatcher.group());
            String key = first(attrs, "property", "name", "itemprop");
            String value = first(attrs, "content");
            if (!key.isEmpty() && !value.isEmpty()) meta.put(key.toLowerCase(Locale.ROOT), clean(value));
        }

        JSONObject person = null;
        JSONArray sameAs = new JSONArray();
        JSONArray skills = new JSONArray();
        Matcher jsonLd = Pattern.compile("(?is)<script\\b[^>]*type\\s*=\\s*['\\\"]application/ld\\+json['\\\"][^>]*>(.*?)</script>").matcher(html);
        while (jsonLd.find()) {
            String raw = clean(jsonLd.group(1));
            try {
                Object node = new org.json.JSONTokener(raw).nextValue();
                JSONObject found = findPerson(node);
                if (person == null && found != null) person = found;
            } catch (Exception ignored) {}
        }

        String title = first(meta, "og:title", "twitter:title", "title");
        if (title.isEmpty()) title = tagText(html, "title");
        String description = first(meta, "og:description", "description", "twitter:description");
        String email = first(meta, "email", "profile:email");
        String phone = first(meta, "telephone", "phone", "profile:phone_number");
        String location = first(meta, "og:locality", "profile:location", "location");
        String website = first(meta, "profile:website", "website");
        String name = first(meta, "profile:first_name");
        String lastName = first(meta, "profile:last_name");
        if (!lastName.isEmpty()) name = (name + " " + lastName).trim();
        if (person != null) {
            if (name.isEmpty()) name = valueOf(person.opt("name"));
            if (description.isEmpty()) description = valueOf(person.opt("description"));
        }
        if (name.isEmpty()) name = tagText(html, "h1");
        if (name.isEmpty()) name = title;

        String role = "";
        if (person != null) {
            role = valueOf(person.opt("jobTitle"));
            appendValues(skills, person.opt("knowsAbout"));
            appendValues(sameAs, person.opt("sameAs"));
        }
        appendKeywords(skills, first(meta, "keywords"));
        if (role.isEmpty()) role = inferRole(description, title, first(meta, "keywords"), skills);
        String canonical = canonicalUrl(html, page.url.toString());
        JSONArray socialLinks = extractSocialLinks(html, page.url);
        appendSocialValues(socialLinks, person == null ? null : person.opt("sameAs"), page.url);
        appendSocialValues(socialLinks, sameAs, page.url);
        JSONArray portfolioItems = extractPortfolioItems(html, page.url);
        String avatar = person == null ? "" : valueOf(person.opt("image"));
        if (avatar.isEmpty()) avatar = profileImageFromHtml(html, page.url, meta);
        JSONArray media = new JSONArray();
        Set<String> used = new HashSet<>();
        addMedia(media, used, "image", avatar, "", "Обложка / фото профиля", page.url);
        if (person != null) addMediaValue(media, used, "image", person.opt("image"), "Фото профиля", page.url);
        addMedia(media, used, "video", first(meta, "og:video:secure_url", "og:video", "twitter:player"), "", "Видео портфолио", page.url);

        // Only inspect media references on the exact user-provided page; no crawling of linked pages.
        Matcher mediaTag = Pattern.compile("(?is)<(img|video|source|iframe|picture)\\b[^>]*>").matcher(html);
        while (mediaTag.find() && media.length() < 30) {
            String tag = mediaTag.group();
            String kind = mediaTag.group(1).toLowerCase(Locale.ROOT);
            JSONObject attrs = attributes(tag);
            String src = first(attrs, "src", "data-src", "data-lazy-src", "data-original");
            String titleAttr = first(attrs, "alt", "title");
            if ("img".equals(kind)) {
                if (src.isEmpty()) src = firstSrcset(first(attrs, "srcset", "data-srcset"));
                addMedia(media, used, "image", src, "", titleAttr, page.url);
            } else if ("video".equals(kind)) {
                String poster = first(attrs, "poster");
                addMedia(media, used, "video", src, poster, titleAttr, page.url);
                addMedia(media, used, "image", poster, "", titleAttr, page.url);
            } else if ("source".equals(kind)) {
                String type = attrs.optString("type").toLowerCase(Locale.ROOT);
                addMedia(media, used, type.startsWith("video/") ? "video" : "image", src, "", titleAttr, page.url);
            } else if ("iframe".equals(kind) && isVideoEmbed(src)) {
                addMedia(media, used, "embed", src, "", titleAttr, page.url);
            }
        }
        // Public portfolio pages often expose project files as ordinary anchor links.
        Matcher links = Pattern.compile("(?is)<a\\b[^>]*>").matcher(html);
        while (links.find() && media.length() < 30) {
            JSONObject attrs = attributes(links.group());
            String href = first(attrs, "href", "data-href");
            String label = first(attrs, "aria-label", "title");
            if (label.isEmpty()) label = clean(links.group().replaceAll("(?is)<[^>]+>", " "));
            String resolved = resolve(page.url.toString(), href);
            String lower = resolved.toLowerCase(Locale.ROOT);
            if (isDirectMediaUrl(lower)) {
                String kind = isVideoUrl(lower) ? "video" : "image";
                addMedia(media, used, kind, resolved, "", label, page.url);
            }
        }
        // Add media discovered in structured portfolio work objects.
        for (int i = 0; i < portfolioItems.length() && media.length() < 30; i++) {
            JSONObject item = portfolioItems.optJSONObject(i);
            if (item == null) continue;
            addMedia(media, used, item.optString("type", "image"), item.optString("url"), item.optString("poster"), item.optString("title"), page.url);
        }

        JSONObject result = new JSONObject();
        result.put("ok", true);
        result.put("code", "imported");
        result.put("platform", platform);
        result.put("url", canonical);
        result.put("title", clean(title));
        result.put("name", clean(name));
        result.put("role", clean(role));
        result.put("description", clean(description));
        result.put("email", clean(email));
        result.put("phone", clean(phone));
        result.put("location", clean(location));
        result.put("website", clean(website));
        result.put("profileImage", clean(avatar));
        result.put("skills", skills);
        result.put("sameAs", sameAs);
        result.put("socialLinks", socialLinks);
        result.put("portfolioItems", portfolioItems);
        result.put("media", media);
        result.put("mediaCount", media.length());
        result.put("pageTitle", clean(tagText(html, "title")));
        result.put("notice", media.length() == 0
            ? "Сайт отдал только текстовые метаданные. Страница может загружать портфолио динамически."
            : "Найдены публичные превью и ссылки на медиа. Проверь их перед сохранением.");
        return result;
    }

    private static void appendKeywords(JSONArray out, String raw) {
        if (raw == null || raw.trim().isEmpty()) return;
        for (String part : raw.split("[,;|]")) appendValues(out, part.trim());
    }

    private static String firstLink(String html, String prefix) {
        Matcher m = Pattern.compile("(?is)<a\\b[^>]*href\\s*=\\s*['\\\"](" + Pattern.quote(prefix) + "[^'\\\"]+)['\\\"][^>]*>").matcher(html);
        return m.find() ? clean(m.group(1).substring(prefix.length())) : "";
    }

    private static void appendSocialValues(JSONArray out, Object value, URL base) {
        if (value instanceof JSONArray) {
            JSONArray a=(JSONArray)value;
            for(int i=0;i<a.length() && out.length()<20;i++) appendSocialValues(out,a.opt(i),base);
            return;
        }
        String raw=valueOf(value).trim();
        if(raw.isEmpty()) return;
        String resolved=resolve(base.toString(),raw);
        try {
            String host=new URL(resolved).getHost().toLowerCase(Locale.ROOT);
            String baseHost=base.getHost().toLowerCase(Locale.ROOT);
            if(host.isEmpty() || sameSiteHost(host, baseHost) || !isSocialHost(host)) return;
            for(int i=0;i<out.length();i++) if(resolved.equalsIgnoreCase(out.optString(i))) return;
            if(out.length()<20) out.put(resolved);
        } catch(Exception ignored) {}
    }

    private static JSONArray extractSocialLinks(String html, URL base) {
        JSONArray out = new JSONArray();
        Set<String> seen = new HashSet<>();
        Matcher m = Pattern.compile("(?is)<a\\b[^>]*>").matcher(html);
        while (m.find() && out.length() < 20) {
            String href = attributes(m.group()).optString("href");
            String resolved = resolve(base.toString(), href);
            String host;
            try { host = new URL(resolved).getHost().toLowerCase(Locale.ROOT); } catch (Exception e) { continue; }
            if (host.isEmpty() || sameSiteHost(host, base.getHost().toLowerCase(Locale.ROOT))) continue;
            if (isSocialHost(host) && seen.add(resolved)) out.put(resolved);
        }
        return out;
    }

    private static boolean sameSiteHost(String host, String baseHost) {
        if (host.equals(baseHost) || host.endsWith("." + baseHost) || baseHost.endsWith("." + host)) return true;
        String[] a = host.split("\\.");
        String[] b = baseHost.split("\\.");
        if (a.length >= 2 && b.length >= 2) {
            return (a[a.length - 2] + "." + a[a.length - 1]).equals(b[b.length - 2] + "." + b[b.length - 1]);
        }
        return false;
    }

    private static boolean isSocialHost(String host) {
        return host.equals("facebook.com") || host.endsWith(".facebook.com") ||
            host.equals("instagram.com") || host.endsWith(".instagram.com") ||
            host.equals("youtube.com") || host.endsWith(".youtube.com") || host.equals("youtu.be") ||
            host.equals("vimeo.com") || host.endsWith(".vimeo.com") ||
            host.equals("tiktok.com") || host.endsWith(".tiktok.com") ||
            host.equals("x.com") || host.endsWith(".x.com") ||
            host.equals("twitter.com") || host.endsWith(".twitter.com") ||
            host.equals("linkedin.com") || host.endsWith(".linkedin.com") ||
            host.equals("github.com") || host.endsWith(".github.com") ||
            host.equals("threads.net") || host.endsWith(".threads.net") ||
            host.equals("t.me") || host.endsWith(".t.me") ||
            host.equals("telegram.me") || host.endsWith(".telegram.me");
    }

    private static String profileImageFromHtml(String html, URL base, JSONObject meta) {
        String explicit = first(meta, "profile:image");
        if (!explicit.isEmpty()) return resolve(base.toString(), explicit);
        Matcher tags = Pattern.compile("(?is)<img\\b[^>]*>").matcher(html);
        while (tags.find()) {
            JSONObject attrs = attributes(tags.group());
            String marker = (attrs.optString("class") + " " + attrs.optString("id") + " " +
                attrs.optString("alt") + " " + attrs.optString("data-testid")).toLowerCase(Locale.ROOT);
            if (marker.contains("avatar") || marker.contains("profile-photo") ||
                marker.contains("profile_image") || marker.contains("user-image") ||
                marker.contains("user-avatar")) {
                String src = first(attrs, "src", "data-src", "data-lazy-src", "data-original");
                if (src.isEmpty()) src = firstSrcset(first(attrs, "srcset", "data-srcset"));
                String resolved = resolve(base.toString(), src);
                if (!resolved.isEmpty()) return resolved;
            }
        }
        return "";
    }

    private static String inferRole(String description, String title, String keywords, JSONArray skills) {
        String source = ((description == null ? "" : description) + " " + (title == null ? "" : title) +
            " " + (keywords == null ? "" : keywords) + " " + (skills == null ? "" : skills.toString())).toLowerCase(Locale.ROOT);
        StringBuilder role = new StringBuilder();
        String[][] groups = {
            {"filmmaker|film maker|videographer|video production|cinematograph|director of photography|\\bdp\\b", "Filmmaker"},
            {"motion design|motion.{0,30}designer|motion graphics|after effects", "Motion Designer"},
            {"stage design|stage designer|scenograph", "Stage Designer"},
            {"environment artist|environment design|level artist", "Environment Artist"},
            {"3d artist|3d modeling|3d model|blender|maya|cinema 4d", "3D Artist"},
            {"concept artist|concept art", "Concept Artist"},
            {"illustrator|illustration|digital painting", "Illustrator"},
            {"graphic design|graphic designer|visual identity|branding", "Graphic Designer"},
            {"ui/ux|ux designer|ui designer|product designer", "UI/UX Designer"},
            {"photograph|photographer|photography", "Photographer"},
            {"video editor|video editing|post-production|colorist", "Video Editor"},
            {"animator|animation|2d animation|3d animation", "Animator"},
            {"sound designer|audio engineer|composer|music producer", "Sound Designer"},
            {"game designer|game developer|unreal engine|unity", "Game Developer"}
        };
        for (String[] group : groups) {
            if (Pattern.compile("(?i)(?:" + group[0] + ")").matcher(source).find()) {
                if (role.length() > 0) role.append(" · ");
                role.append(group[1]);
                if (role.length() > 100) break;
            }
        }
        return role.toString();
    }

    private static JSONArray extractPortfolioItems(String html, URL base) {
        JSONArray out = new JSONArray();
        Matcher scripts = Pattern.compile("(?is)<script\\b[^>]*type\\s*=\\s*['\\\"]application/ld\\+json['\\\"][^>]*>(.*?)</script>").matcher(html);
        while (scripts.find() && out.length() < 30) {
            try {
                Object root = new org.json.JSONTokener(clean(scripts.group(1))).nextValue();
                collectPortfolioItems(root, out, base);
            } catch (Exception ignored) {}
        }
        return out;
    }

    private static void collectPortfolioItems(Object node, JSONArray out, URL base) {
        if (out.length() >= 30 || node == null) return;
        if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i=0;i<a.length() && out.length()<30;i++) collectPortfolioItems(a.opt(i),out,base);
        } else if (node instanceof JSONObject) {
            JSONObject o=(JSONObject)node;
            String type=valueOf(o.opt("@type")).toLowerCase(Locale.ROOT);
            if (type.contains("creativework") || type.contains("visualartwork") || type.contains("videoobject") || type.contains("imageobject")) {
                String title=first(o,"name","headline");
                String description=first(o,"description","abstract");
                String url=first(o,"contentUrl","url","image");
                String kind=type.contains("video")?"video":"image";
                String poster=valueOf(o.opt("thumbnailUrl"));
                String resolved=resolve(base.toString(),url);
                if (!resolved.isEmpty()) {
                    try {
                        JSONObject item=new JSONObject();
                        item.put("title",clean(title));item.put("description",clean(description));
                        item.put("url",resolved);item.put("type",kind);
                        if(!poster.isEmpty())item.put("poster",resolve(base.toString(),poster));
                        out.put(item);
                    } catch(Exception ignored) {}
                }
            }
            java.util.Iterator<String> keys=o.keys();
            while(keys.hasNext() && out.length()<30) collectPortfolioItems(o.opt(keys.next()),out,base);
        }
    }

    private static boolean isVideoUrl(String url) {
        return url.matches("(?is).*\\.(mp4|mov|m4v|webm|mkv)(?:[?#].*)?$");
    }

    private static boolean isDirectMediaUrl(String url) {
        return url.matches("(?is).*\\.(png|jpe?g|webp|gif|avif|mp4|mov|m4v|webm|mkv)(?:[?#].*)?$");
    }

    private static JSONObject findPerson(Object node) {
        try {
            if (node instanceof JSONObject) {
                JSONObject object = (JSONObject) node;
                String type = valueOf(object.opt("@type")).toLowerCase(Locale.ROOT);
                if (type.contains("person") || type.contains("profilepage")) {
                    if (type.contains("person")) return object;
                    JSONObject main = object.optJSONObject("mainEntity");
                    if (main != null) return main;
                }
                java.util.Iterator<String> keys = object.keys();
                while (keys.hasNext()) {
                    JSONObject found = findPerson(object.opt(keys.next()));
                    if (found != null) return found;
                }
            } else if (node instanceof JSONArray) {
                JSONArray array = (JSONArray) node;
                for (int i = 0; i < array.length(); i++) {
                    JSONObject found = findPerson(array.opt(i));
                    if (found != null) return found;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static JSONObject attributes(String tag) {
        JSONObject out = new JSONObject();
        Matcher matcher = Pattern.compile("([a-zA-Z_:][-a-zA-Z0-9_:.]*)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))").matcher(tag);
        while (matcher.find()) {
            String value = matcher.group(2) != null ? matcher.group(2) :
                (matcher.group(3) != null ? matcher.group(3) : matcher.group(4));
            try { out.put(matcher.group(1).toLowerCase(Locale.ROOT), value); } catch (Exception ignored) {}
        }
        return out;
    }

    private static String tagText(String html, String tag) {
        Matcher m = Pattern.compile("(?is)<" + tag + "\\b[^>]*>(.*?)</" + tag + ">").matcher(html);
        return m.find() ? clean(m.group(1).replaceAll("(?is)<[^>]+>", " ")) : "";
    }

    private static String canonicalUrl(String html, String fallback) {
        Matcher m = Pattern.compile("(?is)<link\\b[^>]*>").matcher(html);
        while (m.find()) {
            JSONObject attrs = attributes(m.group());
            if ("canonical".equalsIgnoreCase(attrs.optString("rel"))) {
                String href = attrs.optString("href");
                if (!href.isEmpty()) return resolve(fallback, href);
            }
        }
        return fallback;
    }

    private static void addMediaValue(JSONArray media, Set<String> used, String kind, Object value, String title, URL base) {
        if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            for (int i = 0; i < array.length() && media.length() < 30; i++) addMediaValue(media, used, kind, array.opt(i), title, base);
        } else if (value instanceof JSONObject) {
            JSONObject obj = (JSONObject) value;
            String url = first(obj, "url", "contentUrl", "thumbnailUrl", "@id");
            addMedia(media, used, kind, url, "", title, base);
        } else {
            addMedia(media, used, kind, valueOf(value), "", title, base);
        }
    }

    private static void appendValues(JSONArray out, Object value) {
        if (value == null) return;
        if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            for (int i = 0; i < array.length() && out.length() < 30; i++) appendValues(out, array.opt(i));
        } else {
            String s = valueOf(value);
            if (!s.isEmpty() && !contains(out, s)) out.put(s);
        }
    }

    private static void addMedia(JSONArray media, Set<String> used, String kind, String rawUrl, String poster, String title, URL base) {
        if (rawUrl == null || rawUrl.trim().isEmpty() || media.length() >= 30) return;
        String resolved = resolve(base.toString(), rawUrl.trim());
        if (resolved.isEmpty() || resolved.startsWith("data:") || resolved.endsWith(".svg")) return;
        if (!(resolved.startsWith("https://") || resolved.startsWith("http://"))) return;
        if (!used.add(resolved)) return;
        try {
            JSONObject item = new JSONObject();
            item.put("id", Integer.toHexString(resolved.hashCode()));
            item.put("type", kind);
            item.put("url", resolved);
            if (poster != null && !poster.isEmpty()) item.put("poster", resolve(base.toString(), poster));
            if (title != null && !title.isEmpty()) item.put("title", clean(title));
            media.put(item);
        } catch (Exception ignored) {}
    }

    private static boolean contains(JSONArray array, String value) {
        for (int i=0;i<array.length();i++) if (value.equals(array.optString(i))) return true;
        return false;
    }

    private static String firstSrcset(String srcset) {
        if (srcset == null || srcset.trim().isEmpty()) return "";
        String[] candidates = srcset.split(",");
        String best = candidates[candidates.length - 1].trim();
        return best.split("\\s+")[0];
    }

    private static String addressOf(Object value) {
        if (value instanceof JSONObject) {
            JSONObject a=(JSONObject)value;
            String[] parts={first(a,"streetAddress"),first(a,"addressLocality"),first(a,"addressRegion"),first(a,"postalCode"),first(a,"addressCountry")};
            StringBuilder out=new StringBuilder();
            for(String part:parts){if(part!=null&&!part.isEmpty()){if(out.length()>0)out.append(", ");out.append(part);}}
            return out.toString();
        }
        return valueOf(value);
    }

    private static boolean isVideoEmbed(String src) {
        String s = src == null ? "" : src.toLowerCase(Locale.ROOT);
        return s.contains("youtube.com/embed") || s.contains("youtu.be/") ||
               s.contains("player.vimeo.com/video") || s.contains("vimeo.com/");
    }

    private static String first(JSONObject object, String... keys) {
        for (String key : keys) {
            String value = object.optString(key, "");
            if (!value.trim().isEmpty() && !"null".equals(value)) return value;
        }
        return "";
    }

    private static String valueOf(Object value) {
        if (value == null || value == JSONObject.NULL) return "";
        if (value instanceof JSONObject) return first((JSONObject)value, "name", "url", "contentUrl", "@id");
        if (value instanceof JSONArray) {
            JSONArray a=(JSONArray)value; StringBuilder b=new StringBuilder();
            for(int i=0;i<a.length();i++){String v=valueOf(a.opt(i));if(!v.isEmpty()){if(b.length()>0)b.append(", ");b.append(v);}}
            return b.toString();
        }
        return clean(String.valueOf(value));
    }

    private static String clean(String value) {
        if (value == null) return "";
        String decoded = Html.fromHtml(value, Html.FROM_HTML_MODE_LEGACY).toString();
        return decoded.replaceAll("\\s+", " ").trim();
    }

    private static String resolve(String base, String candidate) {
        try {
            String decoded = candidate.replace("&amp;", "&").trim();
            return new URL(new URL(base), decoded).toString();
        } catch (Exception e) { return ""; }
    }

    private static String platformFor(String host) {
        if (host.equals("upwork.com") || host.endsWith(".upwork.com")) return "upwork";
        if (host.equals("fiverr.com") || host.endsWith(".fiverr.com")) return "fiverr";
        if (host.equals("freelancer.com") || host.endsWith(".freelancer.com")) return "freelancer";
        if (host.equals("dribbble.com") || host.endsWith(".dribbble.com")) return "dribbble";
        if (host.equals("linkedin.com") || host.endsWith(".linkedin.com")) return "linkedin";
        if (host.equals("behance.net") || host.endsWith(".behance.net")) return "behance";
        if (host.equals("artstation.com") || host.endsWith(".artstation.com")) return "artstation";
        if (host.equals("contra.com") || host.endsWith(".contra.com")) return "contra";
        if (host.equals("99designs.com") || host.endsWith(".99designs.com")) return "99designs";
        if (host.equals("peopleperhour.com") || host.endsWith(".peopleperhour.com")) return "peopleperhour";
        if (host.equals("malt.com") || host.endsWith(".malt.com")) return "malt";
        if (host.equals("guru.com") || host.endsWith(".guru.com")) return "guru";
        if (host.equals("youtube.com") || host.endsWith(".youtube.com") || host.equals("youtu.be")) return "youtube";
        if (host.equals("vimeo.com") || host.endsWith(".vimeo.com")) return "vimeo";
        return "website";
    }

    public static URL validatePublicUrl(String raw) throws Exception {
        if (raw == null || raw.length() > 2048) throw new Exception("Ссылка пустая или слишком длинная.");
        URL url = new URL(raw.trim());
        String protocol = url.getProtocol().toLowerCase(Locale.ROOT);
        if (!protocol.equals("https")) throw new Exception("Для безопасного импорта поддерживаются только HTTPS-ссылки.");
        if (url.getUserInfo() != null) throw new Exception("Ссылка не должна содержать логин или пароль.");
        if (url.getPort() != -1 && url.getPort() != 80 && url.getPort() != 443) throw new Exception("Нестандартные порты не поддерживаются.");
        String host = url.getHost().toLowerCase(Locale.ROOT);
        if (host.isEmpty() || host.equals("localhost") || host.endsWith(".local") || host.endsWith(".internal")) {
            throw new Exception("Можно импортировать только публичные сайты.");
        }
        InetAddress[] addresses = InetAddress.getAllByName(host);
        for (InetAddress address : addresses) {
            if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress() ||
                address.isSiteLocalAddress() || address.isMulticastAddress()) {
                throw new Exception("Локальные и частные адреса не разрешены.");
            }
        }
        return url;
    }

    public static JSONObject saveMedia(Context context, String rawUrl) throws Exception {
        URL url = validatePublicUrl(rawUrl);
        HttpURLConnection connection = null;
        for (int attempt=0;attempt<5;attempt++) {
            validatePublicUrl(url.toString());
            connection = (HttpURLConnection)url.openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestProperty("User-Agent","CINEM-PortfolioImporter/1.0");
            int code=connection.getResponseCode();
            if(code>=300&&code<400){
                String location=connection.getHeaderField("Location");connection.disconnect();
                if(location==null)throw new Exception("Некорректное перенаправление.");
                url=new URL(url,location);continue;
            }
            if(code<200||code>=300){connection.disconnect();throw new Exception("Сервер медиа вернул HTTP "+code);}
            String mime=connection.getContentType();mime=mime==null?"":mime.toLowerCase(Locale.ROOT);
            if(!mime.startsWith("image/")&&!mime.startsWith("video/")){
                connection.disconnect();throw new Exception("Ссылка не ведёт напрямую к изображению или видео.");
            }
            long limit=mime.startsWith("video/")?120L*1024*1024:30L*1024*1024;
            int length=connection.getContentLength();
            if(length>limit){connection.disconnect();throw new Exception("Файл слишком большой для импорта на телефон.");}
            String ext=extensionFor(mime);
            File dir=new File(context.getFilesDir(),"portfolio_media");
            if(!dir.exists()&&!dir.mkdirs())throw new Exception("Не удалось создать папку портфолио.");
            File file=File.createTempFile("cinem_media_",ext,dir);
            long count=0;
            try(InputStream in=connection.getInputStream();FileOutputStream out=new FileOutputStream(file)){
                byte[] buffer=new byte[16384];int read;
                while((read=in.read(buffer))!=-1){count+=read;if(count>limit){file.delete();throw new Exception("Файл превышает лимит размера.");}out.write(buffer,0,read);}
            }catch(Exception e){file.delete();throw e;}
            finally{connection.disconnect();}
            JSONObject result=new JSONObject();result.put("ok",true);result.put("localUrl",Uri.fromFile(file).toString());
            result.put("fileName",file.getName());result.put("bytes",count);result.put("mimeType",mime);return result;
        }
        throw new Exception("Слишком много перенаправлений.");
    }

    private static String extensionFor(String mime) {
        if(mime.contains("jpeg"))return ".jpg";
        if(mime.contains("png"))return ".png";
        if(mime.contains("webp"))return ".webp";
        if(mime.contains("gif"))return ".gif";
        if(mime.contains("avif"))return ".avif";
        if(mime.contains("quicktime"))return ".mov";
        if(mime.contains("webm"))return ".webm";
        if(mime.contains("mpeg"))return ".mpg";
        return mime.startsWith("video/")?".mp4":".jpg";
    }

    private static String safeMessage(Exception e) {
        String s=e.getMessage();
        return s==null||s.trim().isEmpty()?"Не удалось прочитать страницу.":s;
    }

    private static final class Page {
        final URL url; final String html;
        Page(URL url,String html){this.url=url;this.html=html;}
    }
}