package com.baba.livewall;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从分享链接导入素材。
 *
 * 目前接入：
 * - 哔哩哔哩：公开 web 接口取 cid + playurl（fnval=1，单文件 mp4，未登录一般 720p 以内）
 * - 快手：分享页 SSR 里的 window.INIT_STATE，抠 mainMvUrls 里的 mp4 直链
 * - 抖音：移动分享页 SSR 里的 _ROUTER_DATA（需匿名 ttwid），playwm 换 play 去水印
 * - 微博：m.weibo.cn 的 statuses/show，只支持公开视频
 * - 小红书：需要登录 Cookie
 * - 任意 http(s) 视频直链（.mp4/.m4v/.mov/.webm/.mkv）
 *
 * 所有请求都在后台线程；回调切回主线程。
 */
public final class LinkImporter {

    /** 来源声明：链接导入的平台解析思路参考自这个开源项目 */
    public static final String ORIGIN_NAME = "云析 YunX";
    public static final String ORIGIN_URL = "https://github.com/CYQawa/YunX/releases/latest";

    private static final String TAG = "LiveWall";

    private static final String UA_CHROME =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0 Safari/537.36";
    private static final String UA_IPHONE =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 "
                    + "(KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1";

    /** 单条素材上限：素材库本身限制 512MB，这里留一点余量，避免下载完才被拒 */
    private static final long MAX_BYTES = 480L * 1024 * 1024;

    private static final Pattern URL_RE = Pattern.compile("https?://[^\\s]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern BV_RE = Pattern.compile("BV[0-9A-Za-z]{10}");
    private static final Pattern WB_ID_RE = Pattern.compile(
            "weibo\\.(?:cn|com)/(?:detail|status)/(\\d{6,})");
    private static final Pattern XHS_ID_RE = Pattern.compile(
            "(?:explore|discovery/item)/([0-9a-fA-F]{16,})");
    private static final Pattern KS_MV_RE = Pattern.compile(
            "\"mainMvUrls\"\\s*:\\s*\\[\\s*\\{[^}]*\"url\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern KS_CAPTION_RE = Pattern.compile("\"caption\"\\s*:\\s*\"([^\"]*)\"");
    /** 抖音作品 id：/video/ 或 /note/ 后面的 19 位数字 */
    private static final Pattern DY_ID_RE = Pattern.compile("(?:video|note|slides)/(\\d{15,})");
    private static final String TRAILING = "。，,；;)]}\"'、！？…";

    public interface Callback {
        void onProgress(String message);

        void onSuccess(String fileName, String label);

        void onError(String message);
    }

    private LinkImporter() {
    }

    /** 给界面预填剪贴板用：只认能解析的平台链接/直链，别把普通网页也塞进导入框 */
    public static boolean looksSupported(String text) {
        String url = httpsUrl(firstUrl(text));
        String bv = firstBv(text);
        if (url == null && bv == null) return false;
        if (isBilibili(url, bv) || isKuaishou(url) || isWeibo(url) || isXhs(url)) return true;
        if (isDouyin(url)) return true;
        return mediaExt(url) != null;
    }

    public static void importLink(Activity act, String text, Callback cb) {
        final Context app = act.getApplicationContext();
        final String input = text == null ? "" : text.trim();
        new Thread(() -> {
            try {
                String url = httpsUrl(firstUrl(input));
                String bv = firstBv(input);
                if (url == null && bv == null) {
                    fail(cb, "没有识别到链接。粘贴 B 站 / 抖音 / 快手 / 微博 / 小红书分享链接，或视频/音频直链");
                    return;
                }

                String label = null;
                String mediaUrl;
                Map<String, String> headers = new LinkedHashMap<>();
                String ext = "mp4";

                if (isBilibili(url, bv)) {
                    progress(cb, "正在解析 B 站视频…");
                    String biliCookie = AccountStore.cookie(app, AccountStore.BILI);
                    BiliInfo bi = resolveBilibili(url, bv, biliCookie);
                    if (bi == null) {
                        fail(cb, "B 站链接解析失败，可能是视频已删除或需要登录");
                        return;
                    }
                    mediaUrl = bi.mediaUrl;
                    label = bi.title;
                    headers.put("User-Agent", UA_CHROME);
                    headers.put("Referer", "https://www.bilibili.com/");
                    if (biliCookie != null) headers.put("Cookie", biliCookie);
                    if (bi.size > MAX_BYTES) {
                        fail(cb, "这个视频有 " + mb(bi.size) + "，太大了。换短一点的素材再试");
                        return;
                    }
                } else if (isKuaishou(url)) {
                    progress(cb, "正在解析快手视频…");
                    KsInfo ks = resolveKuaishou(url);
                    if (ks == null) {
                        fail(cb, "快手链接解析失败，可能是作品已删除或页面改版");
                        return;
                    }
                    mediaUrl = ks.mediaUrl;
                    label = ks.caption;
                    headers.put("User-Agent", UA_IPHONE);
                    headers.put("Referer", "https://v.kuaishou.com/");
                } else if (isWeibo(url)) {
                    progress(cb, "正在解析微博视频…");
                    WbInfo wb = resolveWeibo(url);
                    if (wb == null) {
                        fail(cb, "微博链接解析失败：只支持公开的视频微博，可能已删除或需要登录");
                        return;
                    }
                    mediaUrl = wb.mediaUrl;
                    label = wb.title;
                    headers.put("User-Agent", UA_IPHONE);
                    headers.put("Referer", "https://m.weibo.cn/");
                } else if (isDouyin(url)) {
                    progress(cb, "正在解析抖音视频…");
                    DyInfo dy = resolveDouyin(url);
                    if (dy == null) {
                        fail(cb, "抖音解析失败：可能是图文作品、作品已删除，或分享页改版。"
                                + "换一条视频链接再试");
                        return;
                    }
                    mediaUrl = dy.mediaUrl;
                    label = dy.title;
                    headers.put("User-Agent", UA_IPHONE);
                    headers.put("Referer", "https://www.douyin.com/");
                    if (dy.size > MAX_BYTES) {
                        fail(cb, "这个视频有 " + mb(dy.size) + "，太大了。换短一点的素材再试");
                        return;
                    }
                } else if (isXhs(url)) {
                    String xhsCookie = AccountStore.cookie(app, AccountStore.XHS);
                    if (xhsCookie == null) {
                        fail(cb, "小红书必须登录：先点导入框里的「平台账号」登录小红书，再回来导入。");
                        return;
                    }
                    progress(cb, "正在解析小红书笔记…");
                    XhsInfo xi = resolveXhs(url, xhsCookie);
                    if (xi == null) {
                        fail(cb, "小红书解析失败：可能未登录、登录已失效，或这条笔记的分享令牌过期。"
                                + "到「平台账号」重新登录后再试。");
                        return;
                    }
                    mediaUrl = xi.mediaUrl;
                    label = xi.title;
                    headers.put("User-Agent", UA_CHROME);
                    headers.put("Referer", "https://www.xiaohongshu.com/");
                    headers.put("Cookie", xhsCookie);
                } else if (isAcfun(url)) {
                    fail(cb, "AcFun 是 m3u8 分片流，当前播放器不支持，暂未接入");
                    return;
                } else {
                    String e = mediaExt(url);
                    if (e == null) {
                        fail(cb, "这条链接不是可识别的视频/音频直链。目前支持 B 站、抖音、快手、微博、小红书和 mp4/mp3 等直链");
                        return;
                    }
                    ext = e;
                    mediaUrl = url;
                    headers.put("User-Agent", UA_CHROME);
                    headers.put("Referer", origin(url));
                    progress(cb, "正在下载视频直链…");
                }

                progress(cb, "开始下载…");
                mediaUrl = httpsUrl(mediaUrl);
                File tmp = download(app, mediaUrl, headers, ext, cb);
                if (tmp == null) {
                    fail(cb, "下载失败，检查网络后重试");
                    return;
                }

                progress(cb, "正在导入素材库…");
                MediaLibrary.Result r = MediaLibrary.addAnyFile(app, tmp, false);
                // addAnyFile 会把内容复制进素材库，临时文件无论如何都清掉
                try {
                    tmp.delete();
                } catch (Throwable ignored) {
                }
                if (r == null || !r.ok) {
                    fail(cb, r == null || r.message == null ? "导入失败" : r.message);
                    return;
                }

                String type = MediaLibrary.typeOf(r.id);
                if (label != null && !label.trim().isEmpty()) {
                    String clean = label.replace('\n', ' ').replace('\r', ' ').trim();
                    if (clean.length() > 24) clean = clean.substring(0, 24);
                    MediaLibrary.setLabel(app, type, r.id, clean);
                }
                success(cb, r.id, label == null ? "" : label);
            } catch (Throwable t) {
                Log.w(TAG, "[link] import failed: " + t);
                fail(cb, "导入失败：" + shortMsg(t));
            }
        }, "link-import").start();
    }

    /* ===================== 平台识别 ===================== */

    private static String firstUrl(String text) {
        Matcher m = URL_RE.matcher(text == null ? "" : text);
        if (!m.find()) return null;
        String u = m.group();
        while (!u.isEmpty() && TRAILING.indexOf(u.charAt(u.length() - 1)) >= 0) {
            u = u.substring(0, u.length() - 1);
        }
        return u.isEmpty() ? null : u;
    }

    private static String firstBv(String text) {
        Matcher m = BV_RE.matcher(text == null ? "" : text);
        return m.find() ? m.group() : null;
    }

    private static boolean isBilibili(String url, String bv) {
        if (bv != null) return true;
        if (url == null) return false;
        String u = url.toLowerCase(Locale.US);
        return u.contains("bilibili.com") || u.contains("b23.tv") || u.contains("bili2233.cn");
    }

    private static boolean isKuaishou(String url) {
        if (url == null) return false;
        String u = url.toLowerCase(Locale.US);
        return u.contains("kuaishou.com") || u.contains("chenzhongtech.com")
                || u.contains("gifshow.com");
    }

    private static boolean isDouyin(String url) {
        if (url == null) return false;
        String u = url.toLowerCase(Locale.US);
        return u.contains("douyin.com") || u.contains("iesdouyin.com");
    }

    private static boolean isXhs(String url) {
        if (url == null) return false;
        String u = url.toLowerCase(Locale.US);
        return u.contains("xiaohongshu.com") || u.contains("xhslink.com") || u.contains("xhslink.cn");
    }

    private static boolean isAcfun(String url) {
        return url != null && url.toLowerCase(Locale.US).contains("acfun.cn");
    }

    /* ===================== 哔哩哔哩 ===================== */

    private static final class BiliInfo {
        String mediaUrl;
        String title;
        long size;
    }

    private static BiliInfo resolveBilibili(String url, String bv0, String cookie) throws Exception {
        String bv = bv0;
        if (bv == null && url != null) {
            String finalUrl = followRedirects(url, UA_CHROME, "https://www.bilibili.com/");
            Matcher m = Pattern.compile("(BV[0-9A-Za-z]{10})").matcher(finalUrl);
            if (m.find()) bv = m.group(1);
            if (bv == null) {
                Matcher av = Pattern.compile("/video/av(\\d+)").matcher(finalUrl);
                if (av.find()) bv = "av" + av.group(1);
            }
            if (bv == null) {
                Matcher any = BV_RE.matcher(finalUrl);
                if (any.find()) bv = any.group();
            }
        }
        if (bv == null) return null;

        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", UA_CHROME);
        h.put("Referer", "https://www.bilibili.com/");
        if (cookie != null) h.put("Cookie", cookie);

        String viewUrl = bv.toLowerCase(Locale.US).startsWith("av")
                ? "https://api.bilibili.com/x/web-interface/view?aid=" + bv.substring(2)
                : "https://api.bilibili.com/x/web-interface/view?bvid=" + bv;
        JSONObject view = new JSONObject(get(viewUrl, h));
        if (view.optInt("code") != 0) return null;
        JSONObject data = view.optJSONObject("data");
        if (data == null) return null;

        long cid = data.optLong("cid");
        JSONArray pages = data.optJSONArray("pages");
        if (pages != null && pages.length() > 0) {
            JSONObject p0 = pages.optJSONObject(0);
            if (p0 != null && p0.optLong("cid") > 0) cid = p0.optLong("cid");
        }
        if (cid <= 0) return null;

        String playUrl = "https://api.bilibili.com/x/player/playurl?avid=" + data.optLong("aid")
                + "&cid=" + cid + "&fnval=1&platform=html5&high_quality=1&qn=80";
        JSONObject play = new JSONObject(get(playUrl, h));
        if (play.optInt("code") != 0) return null;
        JSONObject pd = play.optJSONObject("data");
        if (pd == null) return null;
        JSONArray durl = pd.optJSONArray("durl");
        if (durl == null || durl.length() == 0) return null;
        JSONObject d0 = durl.optJSONObject(0);
        if (d0 == null) return null;
        String media = d0.optString("url");
        if (media == null || media.isEmpty()) return null;

        BiliInfo bi = new BiliInfo();
        bi.mediaUrl = media;
        bi.title = data.optString("title");
        bi.size = d0.optLong("size");
        return bi;
    }

    /* ===================== 快手 ===================== */

    private static final class KsInfo {
        String mediaUrl;
        String caption;
    }

    private static KsInfo resolveKuaishou(String url) throws Exception {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", UA_IPHONE);
        h.put("Referer", "https://v.kuaishou.com/");
        String body = get(url, h);
        if (body == null || body.isEmpty()) return null;

        Matcher mv = KS_MV_RE.matcher(body);
        if (!mv.find()) return null;
        String media = unescapeJsonUrl(mv.group(1));

        KsInfo ks = new KsInfo();
        ks.mediaUrl = media;
        Matcher cap = KS_CAPTION_RE.matcher(body);
        if (cap.find()) ks.caption = unescapeJson(cap.group(1));
        return ks;
    }

    private static boolean isWeibo(String url) {
        if (url == null) return false;
        String u = url.toLowerCase(Locale.US);
        return u.contains("weibo.cn") || u.contains("weibo.com");
    }

    /* ===================== 微博 ===================== */

    private static final class WbInfo {
        String mediaUrl;
        String title;
    }

    private static WbInfo resolveWeibo(String url) throws Exception {
        Matcher m = WB_ID_RE.matcher(url);
        if (!m.find()) return null;
        String id = m.group(1);

        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", UA_IPHONE);
        h.put("Referer", "https://m.weibo.cn/");
        h.put("X-Requested-With", "XMLHttpRequest");
        JSONObject root = new JSONObject(get("https://m.weibo.cn/statuses/show?id=" + id, h));
        if (root.optInt("ok") != 1) return null;
        JSONObject data = root.optJSONObject("data");
        if (data == null) return null;
        JSONObject page = data.optJSONObject("page_info");
        if (page == null) return null;
        if (!"video".equals(page.optString("type"))) return null;

        String media = null;
        JSONObject urls = page.optJSONObject("urls");
        if (urls != null) {
            media = firstNonEmpty(urls.optString("mp4_720p_mp4"), urls.optString("mp4_hd_mp4"),
                    urls.optString("mp4_ld_mp4"));
        }
        if (media == null) {
            JSONObject mi = page.optJSONObject("media_info");
            if (mi != null) {
                media = firstNonEmpty(mi.optString("stream_url_hd"), mi.optString("stream_url"));
            }
        }
        if (media == null || media.isEmpty()) return null;

        WbInfo wb = new WbInfo();
        wb.mediaUrl = media;
        wb.title = firstNonEmpty(page.optString("page_title"), data.optString("text"));
        return wb;
    }

    /* ===================== 小红书 ===================== */

    private static final class XhsInfo {
        String mediaUrl;
        String title;
    }

    /**
     * 小红书走网页笔记页：带登录 Cookie 取 window.__INITIAL_STATE__，
     * 再从 noteDetailMap / noteData 里取视频笔记的 masterUrl。
     * 未登录时页面会被 302 到登录页，拿不到 __INITIAL_STATE__，这里直接返回失败。
     */
    private static XhsInfo resolveXhs(String url, String cookie) throws Exception {
        String finalUrl = followRedirects(url, UA_CHROME, "https://www.xiaohongshu.com/");
        Matcher m = XHS_ID_RE.matcher(finalUrl);
        String id = null;
        if (m.find()) id = m.group(1);
        if (id == null) {
            m = XHS_ID_RE.matcher(url);
            if (m.find()) id = m.group(1);
        }
        if (id == null) return null;

        String token = null;
        try {
            token = android.net.Uri.parse(finalUrl).getQueryParameter("xsec_token");
        } catch (Throwable ignored) {
        }

        String pageUrl = "https://www.xiaohongshu.com/explore/" + id;
        if (token != null && !token.isEmpty()) {
            pageUrl += "?xsec_token=" + token + "&xsec_source=pc_share";
        }

        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", UA_CHROME);
        h.put("Referer", "https://www.xiaohongshu.com/");
        h.put("Cookie", cookie);
        h.put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,"
                + "image/avif,image/webp,*/*;q=0.8");
        h.put("Accept-Language", "zh-CN,zh;q=0.9");

        String html = get(pageUrl, h);
        if (html == null || html.isEmpty()) return null;
        String stateJs = extractJsObject(html, "window.__INITIAL_STATE__");
        if (stateJs == null) return null;

        JSONObject state;
        try {
            state = new JSONObject(stateJs.replaceAll("\\bundefined\\b", "null"));
        } catch (Throwable t) {
            return null;
        }

        JSONObject note = findXhsNote(state, id);
        if (note == null) return null;
        String media = pickXhsVideo(note);
        if (media == null || media.isEmpty()) return null;

        XhsInfo info = new XhsInfo();
        info.mediaUrl = media;
        info.title = firstNonEmpty(note.optString("title"), note.optString("desc"));
        return info;
    }

    private static JSONObject findXhsNote(JSONObject state, String id) {
        JSONObject noteRoot = state.optJSONObject("note");
        if (noteRoot != null) {
            JSONObject map = noteRoot.optJSONObject("noteDetailMap");
            if (map != null) {
                JSONObject entry = map.optJSONObject(id);
                if (entry != null) {
                    JSONObject note = entry.optJSONObject("note");
                    if (note != null) return note;
                }
            }
        }
        JSONObject noteData = state.optJSONObject("noteData");
        if (noteData != null) {
            JSONObject data = noteData.optJSONObject("data");
            if (data != null) {
                JSONObject note = data.optJSONObject("noteData");
                if (note != null) return note;
            }
        }
        return null;
    }

    private static String pickXhsVideo(JSONObject note) {
        JSONObject video = note.optJSONObject("video");
        if (video == null) return null;
        JSONObject media = video.optJSONObject("media");
        if (media == null) return null;
        JSONObject stream = media.optJSONObject("stream");
        if (stream == null) return null;
        String[] codecs = {"h265", "h264", "av1", "h266"};
        for (String codec : codecs) {
            JSONArray arr = stream.optJSONArray(codec);
            if (arr == null || arr.length() == 0) continue;
            JSONObject first = arr.optJSONObject(0);
            if (first == null) continue;
            String u = firstNonEmpty(first.optString("masterUrl"), first.optString("master_url"));
            if (u != null) return u;
        }
        return null;
    }

    /* ===================== 抖音 ===================== */

    private static final class DyInfo {
        String mediaUrl;
        String title;
        long size;
    }

    /**
     * 抖音：走移动分享页的服务端渲染数据。
     *
     * 网页版 www.douyin.com 现在被 JS 虚拟机（_$jsvmprt）接管，静态请求只拿到一层壳；
     * 但移动分享页 www.iesdouyin.com/share/video/{id}/ 仍会把作品数据以
     * window._ROUTER_DATA 的形式直接写在 HTML 里。
     *
     * 前提是带一个 ttwid cookie：没有它返回的 loaderData 是空壳（约 1.4KB），
     * 带上之后才会出现 videoInfoRes（约 9～11KB）。ttwid 不需要账号，
     * 向 ttwid.bytedance.com 匿名注册即可拿到。
     *
     * 拿到的地址是 /playwm/（带水印），换成 /play/ 就是无水印源。
     */
    private static DyInfo resolveDouyin(String url) throws Exception {
        String id = douyinId(url);
        if (id == null) {
            String finalUrl = followRedirects(url, UA_IPHONE, "https://www.douyin.com/");
            id = douyinId(finalUrl);
        }
        if (id == null) return null;

        String ttwid = douyinTtwid();
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", UA_IPHONE);
        h.put("Referer", "https://www.douyin.com/");
        h.put("Accept-Language", "zh-CN,zh;q=0.9");
        if (ttwid != null) h.put("Cookie", ttwid);

        String html = get("https://www.iesdouyin.com/share/video/" + id + "/", h);
        if (html == null || html.isEmpty()) return null;

        String js = extractJsObject(html, "_ROUTER_DATA");
        if (js == null) return null;
        JSONObject root = new JSONObject(js);
        JSONObject loader = root.optJSONObject("loaderData");
        if (loader == null) return null;

        // 键名形如 "video_(id)/page"，不写死，遍历找带 videoInfoRes 的那一页
        JSONObject info = null;
        java.util.Iterator<String> keys = loader.keys();
        while (keys.hasNext()) {
            JSONObject page = loader.optJSONObject(keys.next());
            if (page == null) continue;
            JSONObject vir = page.optJSONObject("videoInfoRes");
            if (vir != null) {
                info = vir;
                break;
            }
        }
        if (info == null) return null;

        JSONArray list = info.optJSONArray("item_list");
        if (list == null || list.length() == 0) return null;
        JSONObject item = list.optJSONObject(0);
        if (item == null) return null;

        JSONObject video = item.optJSONObject("video");
        if (video == null) return null;          // 图文作品没有 video，直接判失败
        JSONObject play = video.optJSONObject("play_addr");
        if (play == null) return null;
        JSONArray urls = play.optJSONArray("url_list");
        if (urls == null || urls.length() == 0) return null;

        String media = null;
        for (int i = 0; i < urls.length(); i++) {
            String u = urls.optString(i);
            if (u != null && !u.isEmpty()) {
                media = u;
                break;
            }
        }
        if (media == null) return null;
        media = unescapeJsonUrl(media).replace("/playwm/", "/play/");

        DyInfo di = new DyInfo();
        di.mediaUrl = media;
        di.title = firstNonEmpty(item.optString("desc"), "抖音视频");
        di.size = 0;   // play_addr 不给文件大小，交给下载时的 Content-Length 判断
        return di;
    }

    private static String douyinId(String url) {
        if (url == null) return null;
        Matcher m = DY_ID_RE.matcher(url);
        return m.find() ? m.group(1) : null;
    }

    /** 匿名领一个 ttwid：不登录、不涉及账号，只是让分享页把作品数据渲染出来 */
    private static String douyinTtwid() {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("https://ttwid.bytedance.com/ttwid/union/register/")
                    .openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("User-Agent", UA_IPHONE);
            String body = "{\"region\":\"cn\",\"aid\":1768,\"needFid\":false,"
                    + "\"service\":\"www.ixigua.com\","
                    + "\"migrate_info\":{\"ticket\":\"\",\"source\":\"node\"},"
                    + "\"cbUrlProtocol\":\"https\",\"union\":true}";
            OutputStream os = c.getOutputStream();
            os.write(body.getBytes("UTF-8"));
            os.flush();
            os.close();
            c.getResponseCode();
            for (Map.Entry<String, java.util.List<String>> e : c.getHeaderFields().entrySet()) {
                if (e.getKey() == null || !e.getKey().equalsIgnoreCase("Set-Cookie")) continue;
                for (String s : e.getValue()) {
                    int at = s.indexOf("ttwid=");
                    if (at < 0) continue;
                    int end = s.indexOf(';', at);
                    return end < 0 ? s.substring(at) : s.substring(at, end);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.disconnect();
        }
        return null;
    }

    /* ===================== 通用 HTTP ===================== */

    private static String get(String url, Map<String, String> headers) throws Exception {
        HttpURLConnection c = open(url, headers);
        try {
            int code = c.getResponseCode();
            if (code < 200 || code >= 400) {
                throw new java.io.IOException("HTTP " + code);
            }
            InputStream in = new BufferedInputStream(c.getInputStream());
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            int total = 0;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                total += n;
                // 分享页/JSON 正常只有几百 KB，超过 12MB 肯定不是我们要的内容
                if (total > 12 * 1024 * 1024) break;
            }
            in.close();
            return new String(bos.toByteArray(), "UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private static String followRedirects(String url, String ua, String referer) throws Exception {
        HttpURLConnection c = open(url, headers(ua, referer));
        try {
            c.getResponseCode();
            URL u = c.getURL();
            return u == null ? url : u.toString();
        } finally {
            c.disconnect();
        }
    }

    private static HttpURLConnection open(String url, Map<String, String> headers) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("Accept-Encoding", "identity");
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                c.setRequestProperty(e.getKey(), e.getValue());
            }
        }
        return c;
    }

    private static Map<String, String> headers(String ua, String referer) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", ua);
        if (referer != null) h.put("Referer", referer);
        return h;
    }

    private static File download(Context ctx, String mediaUrl, Map<String, String> headers,
                                 String ext, Callback cb) throws Exception {
        HttpURLConnection c = open(mediaUrl, headers);
        try {
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new java.io.IOException("HTTP " + code);
            }
            long total = c.getContentLengthLong();
            if (total > MAX_BYTES) {
                progress(cb, "视频有 " + mb(total) + "，超过 " + mb(MAX_BYTES) + "，已停止");
                return null;
            }
            File dir = ctx.getCacheDir();
            File out = new File(dir, "link_" + System.currentTimeMillis() + "." + ext);
            InputStream in = new BufferedInputStream(c.getInputStream());
            FileOutputStream fos = new FileOutputStream(out);
            byte[] buf = new byte[65536];
            long done = 0;
            long last = 0;
            int n;
            try {
                while ((n = in.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                    done += n;
                    if (done > MAX_BYTES) {
                        fos.close();
                        out.delete();
                        progress(cb, "超过 " + mb(MAX_BYTES) + "，已停止");
                        return null;
                    }
                    long now = System.currentTimeMillis();
                    if (now - last > 350) {
                        last = now;
                        if (total > 0) {
                            int pct = (int) Math.min(99, done * 100 / total);
                            progress(cb, "下载中 " + pct + "%  ·  " + mb(done) + " / " + mb(total));
                        } else {
                            progress(cb, "下载中  ·  " + mb(done));
                        }
                    }
                }
            } finally {
                try { fos.close(); } catch (Throwable ignored) {}
                try { in.close(); } catch (Throwable ignored) {}
            }
            if (out.length() <= 0) {
                out.delete();
                return null;
            }
            return out;
        } finally {
            c.disconnect();
        }
    }

    private static String mediaExt(String url) {
        if (url == null) return null;
        String path = url;
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        String lower = path.toLowerCase(Locale.US);
        String[] exts = {".mp4", ".m4v", ".mov", ".webm", ".mkv",
                ".mp3", ".m4a", ".aac", ".wav", ".flac", ".ogg"};
        for (String e : exts) {
            if (lower.endsWith(e)) return e.substring(1);
        }
        return null;
    }

    private static String origin(String url) {
        try {
            URL u = new URL(url);
            return u.getProtocol() + "://" + u.getHost() + "/";
        } catch (Throwable t) {
            return null;
        }
    }

    /** App 禁止明文 HTTP，平台 CDN 都支持 https，统一升级一下 */
    private static String httpsUrl(String url) {
        if (url == null) return null;
        return url.startsWith("http://") ? "https://" + url.substring(7) : url;
    }

    /* ===================== 回调与杂项 ===================== */

    private static final Handler UI = new Handler(Looper.getMainLooper());

    private static void progress(Callback cb, String msg) {
        UI.post(() -> cb.onProgress(msg));
    }

    private static void success(Callback cb, String name, String label) {
        UI.post(() -> cb.onSuccess(name, label));
    }

    private static void fail(Callback cb, String msg) {
        UI.post(() -> cb.onError(msg));
    }

    private static String mb(long bytes) {
        if (bytes <= 0) return "0 MB";
        return String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0);
    }

    private static String shortMsg(Throwable t) {
        String m = t.getMessage();
        return m == null || m.isEmpty() ? t.getClass().getSimpleName() : m;
    }

    private static String firstNonEmpty(String... values) {
        if (values == null) return null;
        for (String v : values) {
            if (v != null && !v.trim().isEmpty()) return v;
        }
        return null;
    }

    /**
     * 从 HTML 里抠出 marker 后面那段 JS 对象字面量（大括号配对，跳过字符串里的括号）。
     * 只用于结构稳定的 window.__INITIAL_STATE__ 这类内嵌 JSON。
     */
    private static String extractJsObject(String html, String marker) {
        if (html == null || marker == null) return null;
        int at = html.indexOf(marker);
        if (at < 0) return null;
        int start = html.indexOf('{', at + marker.length());
        if (start < 0) return null;

        int depth = 0;
        boolean inString = false;
        char quote = 0;
        boolean escaped = false;
        for (int i = start; i < html.length(); i++) {
            char c = html.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == quote) {
                    inString = false;
                }
                continue;
            }
            if (c == '"' || c == '\'') {
                inString = true;
                quote = c;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) return html.substring(start, i + 1);
            }
        }
        return null;
    }

    private static String unescapeJsonUrl(String s) {
        return s.replace("\\/", "/").replace("\\u002F", "/").replace("\\u002f", "/")
                .replace("\\u0026", "&");
    }

    private static String unescapeJson(String s) {
        return s.replace("\\\"", "\"").replace("\\/", "/").replace("\\n", " ");
    }
}
