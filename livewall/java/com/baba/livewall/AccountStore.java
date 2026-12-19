package com.baba.livewall;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 平台账号登录凭据（Cookie）的本机存储。
 *
 * 只存在 App 私有 SharedPreferences 里，不写日志、不上传。
 * 登录本身由 AccountLoginActivity 的 WebView 完成，这里只负责存取。
 */
public final class AccountStore {

    public static final String BILI = "bili";
    public static final String XHS = "xhs";
    public static final String DOUYIN = "douyin";
    public static final String KUAISHOU = "kuaishou";
    public static final String WEIBO = "weibo";

    private static final String PREF = "platform_accounts";
    private static final String KEY_PREFIX = "cookie_";

    private AccountStore() {
    }

    private static SharedPreferences sp(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static void save(Context ctx, String platform, String cookie) {
        if (platform == null) return;
        sp(ctx).edit().putString(KEY_PREFIX + platform, cookie == null ? "" : cookie).apply();
    }

    public static String cookie(Context ctx, String platform) {
        if (platform == null) return null;
        String v = sp(ctx).getString(KEY_PREFIX + platform, "");
        return v == null || v.trim().isEmpty() ? null : v;
    }

    public static boolean has(Context ctx, String platform) {
        return cookie(ctx, platform) != null;
    }

    public static void clear(Context ctx, String platform) {
        if (platform == null) return;
        sp(ctx).edit().remove(KEY_PREFIX + platform).apply();
    }

    public static String label(String platform) {
        if (BILI.equals(platform)) return "B 站";
        if (XHS.equals(platform)) return "小红书";
        if (DOUYIN.equals(platform)) return "抖音";
        if (KUAISHOU.equals(platform)) return "快手";
        if (WEIBO.equals(platform)) return "微博";
        return "平台";
    }

    /** 登录页地址；都走官方网页登录，不碰账号密码。 */
    public static String loginUrl(String platform) {
        if (BILI.equals(platform)) return "https://passport.bilibili.com/login";
        if (XHS.equals(platform)) return "https://www.xiaohongshu.com/login";
        if (DOUYIN.equals(platform)) return "https://www.douyin.com/";
        if (KUAISHOU.equals(platform)) return "https://www.kuaishou.com/";
        if (WEIBO.equals(platform)) return "https://passport.weibo.com/sso/signin";
        return "https://www.bilibili.com/";
    }

    /** 取 Cookie 时使用的站点地址（Cookie 按域存放，必须和登录域一致）。 */
    public static String cookieUrl(String platform) {
        if (BILI.equals(platform)) return "https://www.bilibili.com/";
        if (XHS.equals(platform)) return "https://www.xiaohongshu.com/";
        if (DOUYIN.equals(platform)) return "https://www.douyin.com/";
        if (KUAISHOU.equals(platform)) return "https://www.kuaishou.com/";
        if (WEIBO.equals(platform)) return "https://m.weibo.cn/";
        return "https://www.bilibili.com/";
    }
}
