package com.knightmare.chess;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import com.android.billingclient.api.AcknowledgePurchaseParams;
import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.BillingClientStateListener;
import com.android.billingclient.api.BillingFlowParams;
import com.android.billingclient.api.BillingResult;
import com.android.billingclient.api.PendingPurchasesParams;
import com.android.billingclient.api.ProductDetails;
import com.android.billingclient.api.Purchase;
import com.android.billingclient.api.QueryProductDetailsParams;
import com.android.billingclient.api.QueryPurchasesParams;
import com.google.android.gms.ads.AdError;
import com.google.android.gms.ads.AdRequest;
import com.google.android.gms.ads.FullScreenContentCallback;
import com.google.android.gms.ads.LoadAdError;
import com.google.android.gms.ads.MobileAds;
import com.google.android.gms.ads.interstitial.InterstitialAd;
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback;
import com.google.android.ump.ConsentInformation;
import com.google.android.ump.ConsentRequestParameters;
import com.google.android.ump.UserMessagingPlatform;

import org.json.JSONObject;

import java.util.Collections;
import java.util.List;

/**
 * Ads, and the one-time purchase that removes them. The game page decides when a break is allowed and calls show();
 * this class makes sure nobody who paid sees an ad, and that two ads are never close together.
 * Nothing is loaded, and no consent question is asked, until the page calls prepare().
 */
class Money {
    static final String PRODUCT = "remove_ads";                 // the product id to create in Play Console
    private static final long GAP = 3 * 60 * 1000;              // at least three minutes between two ads
    private static final long STALE = 55 * 60 * 1000;           // a loaded ad expires after an hour

    private final Activity act;
    private final WebView web;
    private final SharedPreferences prefs;
    private final BillingClient billing;
    private volatile ProductDetails product;
    private volatile boolean removed, dead, sdkStarted, loading;
    private volatile InterstitialAd ad;
    private volatile long loadedAt;
    private static volatile long lastShown = -GAP;

    Money(Activity a, WebView w) {
        act = a;
        web = w;
        prefs = a.getSharedPreferences("runic-shop", Context.MODE_PRIVATE);
        removed = prefs.getBoolean("noads", false);             // remembered, so it also holds with no internet
        billing = BillingClient.newBuilder(a)
                .setListener(this::purchased)
                .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
                .enableAutoServiceReconnection()
                .build();
        billing.startConnection(new BillingClientStateListener() {
            @Override public void onBillingSetupFinished(BillingResult r) {
                if (!ok(r)) return;
                owned(false);
                price();
            }
            @Override public void onBillingServiceDisconnected() { }
        });
    }

    void close() {
        dead = true;
        ad = null;
        billing.endConnection();
    }

    private static boolean ok(BillingResult r) { return r.getResponseCode() == BillingClient.BillingResponseCode.OK; }

    private void tell(String what) {
        act.runOnUiThread(() -> { if (!dead) web.evaluateJavascript("window.rcShop&&rcShop('" + what + "')", null); });
    }

    // ---------- the purchase ----------

    private void price() {
        QueryProductDetailsParams q = QueryProductDetailsParams.newBuilder().setProductList(Collections.singletonList(
                QueryProductDetailsParams.Product.newBuilder().setProductId(PRODUCT)
                        .setProductType(BillingClient.ProductType.INAPP).build())).build();
        billing.queryProductDetailsAsync(q, (r, res) -> {
            if (ok(r) && !res.getProductDetailsList().isEmpty()) { product = res.getProductDetailsList().get(0); tell(""); }
        });
    }

    /** Asks Google Play what this account owns. A refund brings the ads back; a failed question changes nothing. */
    private void owned(boolean asked) {
        QueryPurchasesParams q = QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.INAPP).build();
        billing.queryPurchasesAsync(q, (r, list) -> {
            if (!ok(r)) { if (asked) tell("failed"); return; }
            boolean has = false;
            for (Purchase p : list) has |= take(p);
            boolean news = has && !removed;
            set(has);
            tell(news || asked && has ? "bought" : asked ? "none" : "");
        });
    }

    private void set(boolean has) {
        removed = has;
        if (has) ad = null;
        prefs.edit().putBoolean("noads", has).apply();
    }

    /** True if this purchase is paid for. Google refunds a purchase the app never acknowledges, so do that here. */
    private boolean take(Purchase p) {
        if (!p.getProducts().contains(PRODUCT) || p.getPurchaseState() != Purchase.PurchaseState.PURCHASED) return false;
        if (!p.isAcknowledged()) billing.acknowledgePurchase(
                AcknowledgePurchaseParams.newBuilder().setPurchaseToken(p.getPurchaseToken()).build(), r -> { });
        return true;
    }

    private void purchased(BillingResult r, List<Purchase> list) {
        int c = r.getResponseCode();
        if (c == BillingClient.BillingResponseCode.USER_CANCELED) return;
        if (c == BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED) { owned(true); return; }
        if (c != BillingClient.BillingResponseCode.OK || list == null) { tell("failed"); return; }
        boolean has = false;
        for (Purchase p : list) has |= take(p);
        if (has) { set(true); tell("bought"); }
        else tell("pending");
    }

    // ---------- called by the game page ----------

    @JavascriptInterface public String state() {
        try {
            ProductDetails d = product;
            ProductDetails.OneTimePurchaseOfferDetails o = d == null ? null : d.getOneTimePurchaseOfferDetails();
            boolean privacy = UserMessagingPlatform.getConsentInformation(act).getPrivacyOptionsRequirementStatus()
                    == ConsentInformation.PrivacyOptionsRequirementStatus.REQUIRED;
            return new JSONObject().put("removed", removed).put("price", o == null ? "" : o.getFormattedPrice())
                    .put("privacy", privacy).toString();
        } catch (Exception e) { return "{}"; }
    }

    @JavascriptInterface public void buy() {
        act.runOnUiThread(() -> {
            ProductDetails d = product;
            if (d == null || dead) { tell("failed"); return; }
            BillingFlowParams.ProductDetailsParams.Builder b = BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(d);
            ProductDetails.OneTimePurchaseOfferDetails o = d.getOneTimePurchaseOfferDetails();
            if (o != null && o.getOfferToken() != null && !o.getOfferToken().isEmpty()) b.setOfferToken(o.getOfferToken());
            billing.launchBillingFlow(act, BillingFlowParams.newBuilder()
                    .setProductDetailsParamsList(Collections.singletonList(b.build())).build());
        });
    }

    @JavascriptInterface public void restore() { owned(true); }

    @JavascriptInterface public void privacy() {
        act.runOnUiThread(() -> { if (!dead) UserMessagingPlatform.showPrivacyOptionsForm(act, e -> tell("")); });
    }

    /** Asks for consent where the law wants it, then loads the first ad. */
    @JavascriptInterface public void prepare() {
        if (removed) return;
        act.runOnUiThread(() -> {
            if (dead) return;
            ConsentInformation ci = UserMessagingPlatform.getConsentInformation(act);
            ci.requestConsentInfoUpdate(act, new ConsentRequestParameters.Builder().build(),
                    () -> { if (!dead) UserMessagingPlatform.loadAndShowConsentFormIfRequired(act, e -> { tell(""); start(ci); }); },
                    e -> start(ci));   // offline or no answer: the choice made earlier still counts
        });
    }

    private void start(ConsentInformation ci) {
        if (dead || removed || sdkStarted || !ci.canRequestAds()) return;
        sdkStarted = true;
        new Thread(() -> MobileAds.initialize(act.getApplicationContext(), s -> act.runOnUiThread(this::load))).start();
    }

    private void load() {
        if (dead || removed || loading || ad != null) return;
        loading = true;
        InterstitialAd.load(act.getApplicationContext(), act.getString(R.string.ad_interstitial), new AdRequest.Builder().build(),
                new InterstitialAdLoadCallback() {
                    @Override public void onAdLoaded(InterstitialAd a) { loading = false; ad = a; loadedAt = SystemClock.elapsedRealtime(); }
                    @Override public void onAdFailedToLoad(LoadAdError e) { loading = false; ad = null; }
                });
    }

    /** True if an ad is about to open; the page then waits for rcAdDone(). Otherwise the game goes straight on. */
    @JavascriptInterface public boolean show() {
        long now = SystemClock.elapsedRealtime();
        final InterstitialAd a = ad;
        if (a == null || now - loadedAt > STALE) {
            ad = null;
            if (sdkStarted) act.runOnUiThread(this::load);      // ready for the next break
            return false;
        }
        if (removed || dead || now - lastShown < GAP) return false;
        ad = null;
        act.runOnUiThread(() -> {
            if (dead) return;
            a.setFullScreenContentCallback(new FullScreenContentCallback() {
                @Override public void onAdShowedFullScreenContent() { lastShown = SystemClock.elapsedRealtime(); }
                @Override public void onAdDismissedFullScreenContent() { lastShown = SystemClock.elapsedRealtime(); done(); }
                @Override public void onAdFailedToShowFullScreenContent(AdError e) { done(); }
            });
            a.show(act);
        });
        return true;
    }

    private void done() {
        if (dead) return;
        web.evaluateJavascript("window.rcAdDone&&rcAdDone()", null);
        load();
    }
}
