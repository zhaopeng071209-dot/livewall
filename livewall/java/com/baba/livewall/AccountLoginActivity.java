package com.baba.livewall;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 平台账号登录页。
 *
 * 用官方网页登录，App 不接触账号密码；登录完成后只把该域的 Cookie 存进
 * AccountStore（本机私有），供链接导入请求使用。
 */
public class AccountLoginActivity extends Activity {

    public static final String EXTRA_PLATFORM = "platform";

    private WebView web;
    private String platform;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        platform = getIntent().getStringExtra(EXTRA_PLATFORM);
        if (platform == null) platform = AccountStore.BILI;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0B0B12"));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(14), statusBarHeight() + dp(8), dp(14), dp(10));
        bar.setBackgroundColor(Color.parseColor("#15151F"));

        TextView back = new TextView(this);
        back.setText("‹ 返回");
        back.setTextColor(Color.parseColor("#8ECDF7"));
        back.setTextSize(14f);
        back.setPadding(dp(4), dp(8), dp(12), dp(8));
        back.setOnClickListener(v -> finish());
        bar.addView(back);

        TextView title = new TextView(this);
        title.setText(AccountStore.label(platform) + "账号登录");
        title.setTextColor(Color.parseColor("#EAEAF2"));
        title.setTextSize(17f);
        title.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        bar.addView(title, tp);

        Button done = new Button(this);
        done.setText("完成");
        done.setAllCaps(false);
        done.setTextSize(14f);
        done.setOnClickListener(v -> finishLogin());
        bar.addView(done);

        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView hint = new TextView(this);
        hint.setText("在下面网页里登录。登录完回到这里点右上角「完成」；只保存登录凭据，不保存密码。");
        hint.setTextColor(Color.parseColor("#8A8AA6"));
        hint.setTextSize(11f);
        hint.setLineSpacing(dp(3), 1f);
        hint.setPadding(dp(16), dp(8), dp(16), dp(8));
        root.addView(hint);

        web = new WebView(this);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setLoadWithOverviewMode(true);
        ws.setUseWideViewPort(true);
        ws.setSupportZoom(true);
        ws.setBuiltInZoomControls(true);
        ws.setDisplayZoomControls(false);
        ws.setUserAgentString("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                + "(KHTML, like Gecko) Chrome/120.0 Safari/537.36");

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(web, true);

        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());
        web.setInitialScale(70);
        root.addView(web, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        web.loadUrl(AccountStore.loginUrl(platform));
    }

    private void finishLogin() {
        CookieManager cm = CookieManager.getInstance();
        String cookie = cm.getCookie(AccountStore.cookieUrl(platform));
        if (cookie == null || cookie.trim().isEmpty() || !looksLoggedIn(platform, cookie)) {
            Toast.makeText(this,
                    "还没检测到登录成功。请先在网页里完成登录，看到已登录状态后再点「完成」。",
                    Toast.LENGTH_LONG).show();
            return;
        }
        cm.flush();
        AccountStore.save(this, platform, cookie);
        Toast.makeText(this, AccountStore.label(platform) + "账号凭据已保存在本机",
                Toast.LENGTH_SHORT).show();
        setResult(RESULT_OK, new Intent().putExtra(EXTRA_PLATFORM, platform));
        finish();
    }

    private boolean looksLoggedIn(String p, String cookie) {
        if (AccountStore.BILI.equals(p)) {
            return cookie.contains("SESSDATA=") || cookie.contains("DedeUserID=");
        }
        if (AccountStore.XHS.equals(p)) {
            // 小红书会给游客也种 web_session，无法只凭 Cookie 名判断；
            // 这里只拦完全空的凭据，真正是否登录由导入时的页面结果判断。
            return cookie.contains("web_session=") || cookie.contains("a1=");
        }
        if (AccountStore.DOUYIN.equals(p)) {
            return cookie.contains("sessionid=") || cookie.contains("sid_guard=");
        }
        return cookie.length() > 24;
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (web != null) {
            try {
                web.stopLoading();
                web.setWebViewClient(null);
                web.destroy();
            } catch (Throwable ignored) {
            }
            web = null;
        }
        super.onDestroy();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private int statusBarHeight() {
        try {
            int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
            if (id > 0) return getResources().getDimensionPixelSize(id);
        } catch (Throwable ignored) {
        }
        return dp(24);
    }
}
